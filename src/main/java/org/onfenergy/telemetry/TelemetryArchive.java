// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.telemetry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 远端确认后释放本地载荷，保留采样指纹用于去重。 */
@Component
class TelemetryArchive {
    private static final Logger LOG = LoggerFactory.getLogger(TelemetryArchive.class);
    private final JdbcTemplate jdbc;
    private final long tenant;
    private final TdengineClient td;
    private final TransactionTemplate receipts;
    private final AtomicBoolean draining = new AtomicBoolean();
    private static final int BATCH = 500;
    private static final int ACK_CHUNK = 64;
    private static final int COUNT_LIMIT = 10_001;
    private static final long WINDOW = Duration.ofDays(366).toMillis();

    TelemetryArchive(JdbcTemplate jdbc,
                     @Value("${onfenergy.tenant:1}") long tenant,
                     @Value("${onfenergy.telemetry.store:jdbc}") String store,
                     @Value("${onfenergy.telemetry.url:http://tdengine:6041}") String url,
                     @Value("${onfenergy.telemetry.database:onfenergy}") String database,
                     @Value("${onfenergy.telemetry.username:}") String username,
                     @Value("${onfenergy.telemetry.password:}") String password) {
        this.jdbc = jdbc;
        this.receipts = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        this.tenant = tenant;
        td = switch (store.toLowerCase(Locale.ROOT)) {
            case "jdbc" -> null;
            case "tdengine" -> new TdengineClient(url, database, username, password);
            default -> throw new IllegalArgumentException("Unknown telemetry store");
        };
    }

    boolean external() {
        return td != null;
    }

    List<Sample> history(DeviceRef device, String code, long from, long to, int limit) {
        // 先读待投记录。远端写入成功后才能清空本地载荷。
        List<Sample> local = jdbc.query("""
                SELECT payload FROM telemetry_sample
                WHERE tenant_id=? AND station_id=? AND device_id=? AND sample_ms>=? AND sample_ms<?
                  AND has_payload=1
                ORDER BY sample_ms DESC LIMIT ?
                """, (rs, i) -> Payload.read(rs.getString(1)), device.tenantId(), device.stationId(),
                device.deviceId(), from, to, limit);
        if (!external()) {
            Collections.reverse(local);
            return local;
        }
        List<Sample> remote = td.read(device, code, from, to, limit);
        // 纯归档序列已排序。混合查询仍需去重和合并。

        if (local.isEmpty() && remote.size() <= limit && strictlyDescending(remote)) {
            Collections.reverse(remote);
            return remote;
        }
        var merged = new TreeMap<Long, Sample>();
        for (Sample row : remote) merged.put(row.ts(), row);
        for (Sample row : local) merged.put(row.ts(), row);
        while (merged.size() > limit) merged.pollFirstEntry();
        return List.copyOf(merged.values());
    }

    private static boolean strictlyDescending(List<Sample> rows) {
        for (int i = 1; i < rows.size(); i++) {
            if (rows.get(i - 1).ts() <= rows.get(i).ts()) return false;
        }
        return true;
    }

    record Pending(DeviceRef device, Sample sample, long due, int attempts) {}

    @Scheduled(fixedDelayString = "${onfenergy.telemetry.flush-ms:1000}")
    void flush() {
        if (!external() || !draining.compareAndSet(false, true)) return;
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            // 时间用尽或确认失败后停止本轮投递。
            while (flushBatch() == BATCH && System.nanoTime() < deadline && !Thread.currentThread().isInterrupted()) {
                Thread.yield();
            }
        } finally {
            draining.set(false);
        }
    }

    private int flushBatch() {
        // 定时任务没有请求身份，只处理配置的租户。
        List<Pending> rows = jdbc.query("""
                SELECT station_id,device_id,payload,next_attempt_ms,attempts FROM telemetry_sample
                WHERE tenant_id=? AND next_attempt_ms<=?
                ORDER BY next_attempt_ms,station_id,device_id,sample_ms LIMIT ?
                """, (rs, i) -> new Pending(new DeviceRef(tenant, rs.getLong(1), rs.getLong(2)),
                Payload.read(rs.getString(3)), rs.getLong(4), rs.getInt(5)), tenant, System.currentTimeMillis(), BATCH);
        if (rows.isEmpty()) return 0;

        // 远程调用期间不持锁。同一子表、时间戳和内容可安全重投。
        try {
            td.write(rows);
        } catch (ResponseStatusException unavailable) {
            var retry = new ArrayList<Object[]>();
            long now = System.currentTimeMillis();
            for (Pending row : rows) {
                long delay = Math.min(300_000L, 1_000L << Math.min(row.attempts(), 9));
                DeviceRef d = row.device();
                retry.add(new Object[]{now + delay, d.tenantId(), d.stationId(), d.deviceId(), row.sample().ts(), row.due()});
            }
            receipts.executeWithoutResult(tx -> jdbc.batchUpdate("""
                    UPDATE telemetry_sample SET next_attempt_ms=?,attempts=attempts+1
                    WHERE tenant_id=? AND station_id=? AND device_id=? AND sample_ms=? AND next_attempt_ms=?
                    """, retry));
            LOG.warn("TDengine write unconfirmed, {} samples retained for retry", rows.size());
            return 0;
        }
        receipts.executeWithoutResult(tx -> acknowledge(rows));
        return rows.size();
    }

    private void acknowledge(List<Pending> rows) {
        // 分批按主键查询，避免过长的 IN 列表触发全表扫描。
        for (int start = 0; start < rows.size(); start += ACK_CHUNK) {
            int count = Math.min(ACK_CHUNK, rows.size() - start);
            Object[] parameters = new Object[1 + 3 * count];
            parameters[0] = tenant;
            for (int i = 0; i < count; i++) {
                Pending row = rows.get(start + i);
                parameters[1 + 3 * i] = row.device().stationId();
                parameters[2 + 3 * i] = row.device().deviceId();
                parameters[3 + 3 * i] = row.sample().ts();
            }
            String keys = String.join(",", Collections.nCopies(count, "(?,?,?)"));
            jdbc.update("""
                    UPDATE telemetry_sample SET payload=NULL,next_attempt_ms=NULL
                    WHERE tenant_id=? AND next_attempt_ms IS NOT NULL AND (station_id,device_id,sample_ms) IN (
                    """ + keys + ")", parameters);
        }
    }

    record Expired(long count, Long oldestMs) {}

    Expired expired(long cutoff) {
        // 计数达到 COUNT_LIMIT 时只代表下限。
        return jdbc.queryForObject("""
                SELECT COUNT(*), MIN(sample_ms) FROM (
                  SELECT sample_ms FROM telemetry_sample
                  WHERE tenant_id=? AND has_payload=0 AND sample_ms<? AND next_attempt_ms IS NULL
                  ORDER BY sample_ms LIMIT ?
                ) expiring
                """, (rs, n) -> new Expired(rs.getLong(1), rs.getObject(2, Long.class)), tenant, cutoff, COUNT_LIMIT);
    }

    @Scheduled(fixedDelay = 5_000)
    void expireReceipts() {
        if (!external()) return;
        long started = System.nanoTime(), now = System.currentTimeMillis(), cutoff = now - WINDOW;
        Expired before = expired(cutoff);
        if (before.count() == 0) return;
        int deleted = 0;
        while (System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1) && deleted < 10_000) {
            // 按批提交，只清理远端已确认的回执。
            int n = jdbc.update("""
                    DELETE FROM telemetry_sample WHERE tenant_id=? AND has_payload=0 AND sample_ms<?
                    AND payload IS NULL AND next_attempt_ms IS NULL LIMIT ?
                    """, tenant, cutoff, BATCH);
            deleted += n;
            if (n < BATCH || deleted >= before.count()) break;
            try {
                Thread.sleep(10);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        var level = before.count() > deleted || cutoff - before.oldestMs() > 60_000
                ? LOG.atWarn() : LOG.atInfo();
        level.log("Telemetry receipt expiry tenant={} due={} oldest_age_ms={} deleted={} elapsed_ms={}",
                tenant, before.count() == COUNT_LIMIT ? COUNT_LIMIT + "+" : before.count(),
                now - before.oldestMs(), deleted, elapsedMs);
    }
}
