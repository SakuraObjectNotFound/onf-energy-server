// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.telemetry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.onfenergy.core.Access;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@Service
public class TelemetryService {
    public record Receipt(int accepted, int duplicates) {}
    private static final int INSERT_CHUNK = 100;

    private final JdbcTemplate jdbc;
    private final Access access;
    private final TelemetryArchive archive;
    private final ApplicationEventPublisher events;

    public TelemetryService(JdbcTemplate jdbc, Access access, TelemetryArchive archive,
                            ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.access = access;
        this.archive = archive;
        this.events = events;
    }

    @Transactional
    public Receipt ingest(long stationId, List<Sample> samples) {
        access.station(stationId, true);
        long now = System.currentTimeMillis();
        Receipt receipt = save(access.tenant(), stationId, samples,
                now - Duration.ofDays(365).toMillis(), now + Duration.ofMinutes(5).toMillis());
        access.audit(stationId, "TELEMETRY_INGEST",
                "accepted=" + receipt.accepted() + ", duplicates=" + receipt.duplicates());
        return receipt;
    }

    // 手工批次与采集回执分开记录，沿用活动表事务，旧网关接口不变。
    public record BatchDevice(String deviceCode, long count, long fromMs, long toMs) {}
    public record BatchReceipt(String batchId, int accepted, int duplicates, List<String> devices,
                               int deviceCount, long fromMs, long toMs, long ts, List<BatchDevice> details) {}
    private static final ObjectMapper JSON = new ObjectMapper();

    private String batchDetail(long stationId, String batchId) {
        if (!batchId.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw new IllegalArgumentException("批次号无效");
        return jdbc.query("""
                select detail from activity where tenant_id=? and station_id=? and action_name='TELEMETRY_BATCH'
                and detail like ? order by id desc limit 1
                """,(r,n)->r.getString(1), access.tenant(),stationId,"%\"batchId\":\""+batchId+"\"%")
                .stream().findFirst().orElse(null);
    }

    @Transactional
    public Receipt ingestBatch(long stationId, List<Sample> samples, String batchId) {
        access.lockOperatorStation(stationId);
        if (batchDetail(stationId,batchId)!=null)
            throw new IllegalStateException("该批次已写入，请核对回执");
        long now = System.currentTimeMillis();
        Receipt result = save(access.tenant(), stationId, samples,
                now - Duration.ofDays(365).toMillis(), now + Duration.ofMinutes(5).toMillis());
        // 明细与写入同一事务。审计摘要只留前三台，旧批次不推算缺失的设备。
        var groups = new java.util.LinkedHashMap<String,java.util.LongSummaryStatistics>();
        for (Sample s : samples)
            groups.computeIfAbsent(s.deviceCode(), k -> new java.util.LongSummaryStatistics()).accept(s.ts());
        var devices = new ArrayList<>(groups.keySet());
        long tenant = access.tenant();
        jdbc.batchUpdate("""
                insert into telemetry_batch_device(tenant_id,station_id,batch_id,device_code,sample_count,from_ms,to_ms)
                values(?,?,?,?,?,?,?)
                """, groups.entrySet().stream().map(e -> new Object[]{tenant,stationId,batchId,e.getKey(),
                e.getValue().getCount(),e.getValue().getMin(),e.getValue().getMax()}).toList());
        var times = samples.stream().mapToLong(Sample::ts).summaryStatistics();
        BatchReceipt batch = new BatchReceipt(batchId, result.accepted(), result.duplicates(),
                devices.stream().limit(3).toList(), devices.size(), times.getMin(),times.getMax(),now,null);
        try {
            access.audit(stationId,"TELEMETRY_BATCH",JSON.writeValueAsString(batch));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("批次回执保存失败，整批未写入",e);
        }
        return result;
    }

    public BatchReceipt receipt(long stationId, String batchId) {
        access.station(stationId,false);
        String detail = batchDetail(stationId,batchId);
        if (detail==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        try {
            var batch = JSON.readValue(detail,BatchReceipt.class);
            var rows = jdbc.query("""
                    select device_code,sample_count,from_ms,to_ms from telemetry_batch_device
                    where tenant_id=? and station_id=? and batch_id=? order by device_code
                    """, (r,n)->new BatchDevice(r.getString(1),r.getLong(2),r.getLong(3),r.getLong(4)),
                    access.tenant(),stationId,batchId);
            return new BatchReceipt(batchId,batch.accepted(),batch.duplicates(),batch.devices(),batch.deviceCount(),
                    batch.fromMs(),batch.toMs(),batch.ts(),rows.isEmpty() ? null : rows);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("批次回执暂不可读",e);
        }
    }

    /** 仅供演示初始化复现固定日期的数据。 */
    @Transactional
    public Receipt seed(long tenantId, long stationId, List<Sample> samples) {
        return save(tenantId, stationId, samples, 1, 4_102_444_799_999L);
    }

    public List<Sample> latest(long stationId) {
        access.station(stationId, false);
        return jdbc.query("""
                SELECT l.payload FROM telemetry_latest l JOIN device d
                ON d.id=l.device_id AND d.tenant_id=l.tenant_id AND d.station_id=l.station_id
                WHERE l.tenant_id=? AND l.station_id=? ORDER BY d.code
                """, (rs, i) -> Payload.read(rs.getString(1)), access.tenant(), stationId);
    }

    public List<Sample> history(long stationId, String deviceCode, long from, long to, int limit) {
        access.station(stationId, false);
        Sample.checkCode(deviceCode);
        if (from < 0 || to <= from || to > 4_102_444_800_000L || limit < 1 || limit > 2000) {
            throw new IllegalArgumentException("Invalid time window or limit");
        }
        DeviceRef device = resolve(access.tenant(), stationId, deviceCode, false);
        return archive.history(device, deviceCode, from, to, limit);
    }

    private DeviceRef resolve(long tenantId, long stationId, String code, boolean lock) {
        var devices = jdbc.query("""
                SELECT id,code FROM device WHERE tenant_id=? AND station_id=? AND code=?
                """ + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> Map.entry(rs.getLong("id"), rs.getString("code")), tenantId, stationId, code);
        // 数据库可能忽略大小写，设备编码须逐字匹配。
        if (devices.size() != 1 || !code.equals(devices.get(0).getValue())) {
            throw new IllegalArgumentException("deviceCode 未在本站登记，请核对设备编码和大小写");
        }
        return new DeviceRef(tenantId, stationId, devices.get(0).getKey());
    }

    /** 同设备同一时刻的数据若冲突，整批回滚。告警与最新值在同一事务内更新。 */
    private Receipt save(long tenantId, long stationId, List<Sample> samples, long earliest, long latest) {
        if (samples == null || samples.isEmpty() || samples.size() > 500) {
            throw new IllegalArgumentException("请提交 1 到 500 条遥测记录，整批未写入。");
        }
        // 按设备编码依次加锁，再按采样时间去重。
        var groups = new TreeMap<String, TreeMap<Long, Sample>>();
        int row = 0;
        for (Sample sample : samples) {
            row++;
            if (sample == null) throw invalid(row, null, "记录不能为空");
            try {
                sample.validate(earliest, latest);
            } catch (IllegalArgumentException error) {
                throw invalid(row, sample.deviceCode(), error.getMessage());
            }
            var group = groups.computeIfAbsent(sample.deviceCode(), k -> new TreeMap<>());
            Sample prior = group.putIfAbsent(sample.ts(), sample);
            if (prior != null && !sample.equals(prior)) throw conflict(row, sample);
        }
        int accepted = 0;
        var changes = new ArrayList<Object>();
        for (var entry : groups.entrySet()) {
            DeviceRef device;
            try {
                device = resolve(tenantId, stationId, entry.getKey(), true);
            } catch (IllegalArgumentException error) {
                int first = 0;
                for (Sample sample : samples) {
                    if (sample.deviceCode().equals(entry.getKey())) break;
                    first++;
                }
                throw invalid(first + 1, entry.getKey(), error.getMessage());
            }
            accepted += append(device, entry.getValue(), changes, samples);
        }
        changes.forEach(events::publishEvent);
        return new Receipt(accepted, samples.size() - accepted);
    }

    private int append(DeviceRef device, TreeMap<Long, Sample> batch, List<Object> changes,
                       List<Sample> original) {
        long tenant = device.tenantId(), station = device.stationId(), id = device.deviceId();
        var known = new HashMap<Long, byte[]>();
        var keys = new ArrayList<>(List.of(tenant, station, id));
        keys.addAll(batch.keySet());
        String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
        jdbc.query("""
                SELECT sample_ms,fingerprint FROM telemetry_sample
                WHERE tenant_id=? AND station_id=? AND device_id=? AND sample_ms IN (
                """ + placeholders + ") FOR UPDATE", (RowCallbackHandler) rs ->
                known.put(rs.getLong("sample_ms"), rs.getBytes("fingerprint")), keys.toArray());

        var accepted = new ArrayList<Sample>(batch.size());
        var parameters = new ArrayList<Object>(7 * Math.min(batch.size(), INSERT_CHUNK));
        Long due = archive.external() ? System.currentTimeMillis() : null;
        String newestPayload = null;
        for (Sample sample : batch.values()) {
            String payload = Payload.write(sample);
            newestPayload = payload;
            byte[] fingerprint = Payload.fingerprint(payload);
            byte[] existing = known.get(sample.ts());
            if (existing == null) {
                accepted.add(sample);
                Collections.addAll(parameters, tenant, station, id, sample.ts(), fingerprint, payload, due);
                if (parameters.size() == 7 * INSERT_CHUNK) insert(parameters);
            } else if (!Arrays.equals(fingerprint, existing)) {
                // 仅在冲突时回查原始顺序，避免按设备、时间排序后报错行号偏移。
                throw conflict(original.indexOf(sample) + 1, sample);
            }
        }
        if (accepted.isEmpty()) return 0;
        if (!parameters.isEmpty()) insert(parameters);
        Sample newest = batch.lastEntry().getValue();
        List<Long> current = jdbc.queryForList("""
                SELECT sample_ms FROM telemetry_latest WHERE tenant_id=? AND station_id=? AND device_id=?
                FOR UPDATE
                """, Long.class, tenant, station, id);
        changes.add(new SamplesAccepted(tenant, station, id, current.isEmpty() ? null : current.get(0),
                List.copyOf(accepted)));
        if (current.isEmpty()) {
            jdbc.update("""
                    INSERT INTO telemetry_latest (tenant_id,station_id,device_id,sample_ms,payload)
                    VALUES (?,?,?,?,?)
                    """, tenant, station, id, newest.ts(), newestPayload);
        } else if (newest.ts() > current.get(0)) {
            jdbc.update("""
                    UPDATE telemetry_latest SET sample_ms=?,payload=?
                    WHERE tenant_id=? AND station_id=? AND device_id=?
                    """, newest.ts(), newestPayload, tenant, station, id);
        } else {
            return accepted.size();
        }
        changes.add(new LatestChanged(tenant, station, id, newest));
        return accepted.size();
    }

    // 所有分批写入共用事务，SQL 仅拼接占位符。
    private void insert(List<Object> parameters) {
        int count = parameters.size() / 7;
        String tuples = String.join(",", Collections.nCopies(count, "(?,?,?,?,?,?,?)"));
        jdbc.update("""
                INSERT INTO telemetry_sample
                    (tenant_id,station_id,device_id,sample_ms,fingerprint,payload,next_attempt_ms)
                VALUES
                """ + tuples, parameters.toArray());
        parameters.clear();
    }

    static IllegalArgumentException invalid(int row, String code, String reason) {
        String label = Sample.validCode(code) ? "（" + code + "）" : "";
        return new IllegalArgumentException("第 " + row + " 条" + label + "，" + reason + "。整批未写入。");
    }

    private static IllegalStateException conflict(int row, Sample sample) {
        return new IllegalStateException("第 " + row + " 条（" + sample.deviceCode() + "），ts=" + sample.ts()
                + " 毫秒，与同设备同一时刻的数值不一致。请核对原记录，整批未写入。");
    }
}
