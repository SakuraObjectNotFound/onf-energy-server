// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.market;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.onfenergy.core.Access;
import org.onfenergy.core.Station;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.onfenergy.market.MarketMath.*;

@RestController
@RequestMapping("/api/stations/{stationId}/market")
public class MarketController {
    private static final String BY_DAY = " FROM market_plan WHERE tenant_id=? AND station_id=? AND delivery_day=?";
    private static final String BY_VERSION = " WHERE tenant_id=? AND station_id=? AND delivery_day=? AND revision=?";
    private final Access access;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;

    public MarketController(Access access, JdbcTemplate db, ObjectMapper mapper) {
        this.access = access;
        this.db = db;
        this.mapper = mapper;
    }

    public record History(LocalDate day, int version) {}
    public record Meta(int version, long createdAt, String createdBy, Long confirmedAt, String confirmedBy,
                       Long settledAt, String settledBy) {}
    public record Version(Meta meta, Plan plan, Settlement settlement) {}
    public record Day(long startMs, List<Meta> versions, Version latest) {}
    public record SummaryMeta(int version, long createdAt, Long confirmedAt, Long settledAt) {}
    public record Totals(BigDecimal chargeKwh, BigDecimal dischargeKwh, BigDecimal amount) {}
    public record Bill(BigDecimal deviationKwh, BigDecimal adjustment, BigDecimal amount) {}
    public record Snapshot(SummaryMeta meta, Totals plan, Bill settlement) {}
    public record Summary(Snapshot latest) {}

    @GetMapping("/{day}/summary")
    @Transactional(readOnly = true)
    public Summary summary(@PathVariable long stationId, @PathVariable LocalDate day) {
        Station station = access.station(stationId, false);
        validateDay(day);
        Version latest = db.query("SELECT *" + BY_DAY + " ORDER BY revision DESC LIMIT 1",
                (rs, n) -> row(rs), access.tenant(), stationId, day).stream().findFirst().orElse(null);
        checkDay(latest == null ? station.zone() : latest.plan().zone(), day);
        if (latest == null) return new Summary(null);
        Meta m = latest.meta();
        Plan p = latest.plan();
        Settlement s = latest.settlement();
        return new Summary(new Snapshot(new SummaryMeta(m.version(), m.createdAt(), m.confirmedAt(), m.settledAt()),
                new Totals(p.chargeKwh(), p.dischargeKwh(), p.amount()),
                s == null ? null : new Bill(s.deviationKwh(), s.adjustment(), s.amount())));
    }

    public List<History> history(long stationId) {
        return history(stationId, null);
    }

    @GetMapping("/history")
    public List<History> history(@PathVariable long stationId, @RequestParam(required=false) LocalDate before) {
        access.station(stationId, false);
        return db.query("""
                        SELECT delivery_day, MAX(revision) FROM market_plan WHERE tenant_id=? AND station_id=?
                        AND (? = 0 OR delivery_day < ?)
                        GROUP BY delivery_day ORDER BY delivery_day DESC LIMIT 100
                        """, (rs, n) -> new History(rs.getDate(1).toLocalDate(), rs.getInt(2)),
                access.tenant(), stationId, before==null?0:1, before);
    }

    @GetMapping("/{day}")
    @Transactional(readOnly = true)
    public Day day(@PathVariable long stationId, @PathVariable LocalDate day) {
        Station station = access.station(stationId, false);
        validateDay(day);
        List<Meta> versions = db.query("""
                        SELECT revision, created_at, created_by, confirmed_at, confirmed_by, settled_at, settled_by
                        """ + BY_DAY + " ORDER BY revision DESC", (rs, n) -> meta(rs), access.tenant(), stationId, day);
        Version latest = versions.isEmpty() ? null : load(stationId, day, versions.get(0).version());
        String zone = latest == null ? station.zone() : latest.plan().zone();
        checkDay(zone, day);
        return new Day(day.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli(), versions, latest);
    }

    @GetMapping("/{day}/demo")
    public Draft example(@PathVariable long stationId, @PathVariable LocalDate day) {
        Station station = access.station(stationId, false);
        validateDay(day);
        checkDay(station.zone(), day);
        return demo(station);
    }

    @GetMapping("/{day}/versions/{version}")
    public Version version(@PathVariable long stationId, @PathVariable LocalDate day, @PathVariable int version) {
        access.station(stationId, false);
        validateDay(day);
        return load(stationId, day, version);
    }

    @PostMapping("/{day}/versions")
    @Transactional
    public Version save(@PathVariable long stationId, @PathVariable LocalDate day, @RequestBody Draft draft) {
        Station station = lock(stationId, day);
        checkDay(station.zone(), day);
        // 保存草稿只读锁定版本和确认状态，跳过 96 点快照。
        Meta latest = db.query("""
                        SELECT revision, created_at, created_by, confirmed_at, confirmed_by, settled_at, settled_by
                        """ + BY_DAY + " ORDER BY revision DESC LIMIT 1 FOR UPDATE",
                (rs, n) -> meta(rs), access.tenant(), stationId, day).stream().findFirst().orElse(null);
        int base = latest == null ? 0 : latest.version();
        if (draft.baseVersion() == null || draft.baseVersion() < 0) {
            throw new IllegalArgumentException("请提供当前版本号，首次保存使用 0");
        }
        if (base != draft.baseVersion()) throw stale();
        if (latest != null && latest.confirmedAt() != null) {
            throw new IllegalStateException("该日申报已确认，不能追加版本");
        }
        Plan plan = plan(station, draft);
        Meta meta = new Meta(base + 1, System.currentTimeMillis(), access.actor(), null, null, null, null);
        db.update("""
                INSERT INTO market_plan(tenant_id, station_id, delivery_day, revision, created_at, created_by, plan_json)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, access.tenant(), stationId, day, meta.version(), meta.createdAt(), meta.createdBy(), json(plan));
        access.audit(stationId, "MARKET_SAVE", day + " v" + meta.version());
        return new Version(meta, plan, null);
    }

    @PostMapping("/{day}/versions/{version}/confirm")
    @Transactional
    public Version confirm(@PathVariable long stationId, @PathVariable LocalDate day, @PathVariable int version) {
        Station station = lock(stationId, day);
        Version latest = requireCurrent(stationId, day, version);
        Meta old = latest.meta();
        if (old.confirmedAt() != null) return latest;
        Plan plan = latest.plan();
        if (!station.zone().equals(plan.zone()) || station.powerKw() != plan.powerKw().doubleValue()
                || station.capacityKwh() != plan.capacityKwh().doubleValue()) {
            throw new IllegalStateException("站点参数已更改，请重新保存并检查申报");
        }
        Meta meta = new Meta(version, old.createdAt(), old.createdBy(), System.currentTimeMillis(), access.actor(), null, null);
        db.update("UPDATE market_plan SET confirmed_at=?, confirmed_by=?" + BY_VERSION,
                meta.confirmedAt(), meta.confirmedBy(), access.tenant(), stationId, day, version);
        access.audit(stationId, "MARKET_CONFIRM", day + " v" + version);
        return new Version(meta, plan, null);
    }

    @PostMapping("/{day}/versions/{version}/preview")
    public Settlement preview(@PathVariable long stationId, @PathVariable LocalDate day, @PathVariable int version,
                              @RequestBody Readings data) {
        access.requireOperator();
        Version declaration = version(stationId, day, version);
        if (declaration.meta().confirmedAt() == null) throw new IllegalStateException("请先确认最新申报版本");
        return checkedSettlement(stationId, declaration, data);
    }

    @PostMapping("/{day}/versions/{version}/settle")
    @Transactional
    public Version settleVersion(@PathVariable long stationId, @PathVariable LocalDate day, @PathVariable int version,
                                 @RequestBody Readings data) {
        lock(stationId, day);
        Version latest = requireCurrent(stationId, day, version);
        Meta old = latest.meta();
        if (old.confirmedAt() == null) throw new IllegalStateException("请先确认最新申报版本");
        Settlement settlement = checkedSettlement(stationId, latest, data);
        if (latest.settlement() != null) return latest;
        Meta meta = new Meta(version, old.createdAt(), old.createdBy(), old.confirmedAt(), old.confirmedBy(),
                System.currentTimeMillis(), access.actor());
        db.update("UPDATE market_plan SET settled_at=?, settled_by=?, settlement_json=?" + BY_VERSION,
                meta.settledAt(), meta.settledBy(), json(settlement), access.tenant(), stationId, day, version);
        access.audit(stationId, "MARKET_SETTLE", day + " v" + version + " CNY " + settlement.amount());
        return new Version(meta, latest.plan(), settlement);
    }

    // 重试结算须核对计量、价格和来源，仅金额相同还不够。
    private Settlement checkedSettlement(long stationId, Version version, Readings data) {
        Settlement result = settle(version.plan(), data);
        if (version.settlement() != null) {
            if (version.settlement().equals(result)) return version.settlement();
            throw new IllegalStateException("该版本已结算，计量、偏差单价或来源与原账单不同，请刷新查看原账单");
        }
        Origin origin = data.origin();
        if (origin != null && "DEVICE".equals(origin.kind())) {
            List<String> codes = db.queryForList("""
                    SELECT code FROM device WHERE tenant_id=? AND station_id=? AND code=? AND kind='ESS'
                    """, String.class, access.tenant(), stationId, origin.deviceCode());
            if (!codes.contains(origin.deviceCode())) throw new IllegalArgumentException("该站点未登记此储能计量设备");
        }
        return result;
    }

    private Station lock(long stationId, LocalDate day) {
        // 先锁定站点，避免并发首次保存使用不同参数。
        Station station = access.lockOperatorStation(stationId);
        validateDay(day);
        return station;
    }

    private Version requireCurrent(long stationId, LocalDate day, int version) {
        Version latest = current(stationId, day);
        if (latest == null || latest.meta().version() != version) throw stale();
        return latest;
    }

    private Version current(long stationId, LocalDate day) {
        // MySQL 可重复读下，锁定读能看到最近提交的版本。
        return db.query("SELECT *" + BY_DAY + " ORDER BY revision DESC LIMIT 1 FOR UPDATE",
                (rs, n) -> row(rs), access.tenant(), stationId, day).stream().findFirst().orElse(null);
    }

    private Version load(long stationId, LocalDate day, int version) {
        return db.query("SELECT * FROM market_plan" + BY_VERSION, (rs, n) -> row(rs),
                access.tenant(), stationId, day, version).stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未找到该日申报版本"));
    }

    private Meta meta(ResultSet rs) throws SQLException {
        return new Meta(rs.getInt("revision"), rs.getLong("created_at"), rs.getString("created_by"),
                rs.getObject("confirmed_at", Long.class), rs.getString("confirmed_by"),
                rs.getObject("settled_at", Long.class), rs.getString("settled_by"));
    }

    private Version row(ResultSet rs) throws SQLException {
        try {
            String data = rs.getString("settlement_json");
            return new Version(meta(rs), mapper.readValue(rs.getString("plan_json"), Plan.class),
                    data == null ? null : mapper.readValue(data, Settlement.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取历史申报快照", e);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存申报快照", e);
        }
    }

    private static void validateDay(LocalDate day) {
        if (day.getYear() < 1000 || day.getYear() > 9999) {
            throw new IllegalArgumentException("交割日期超出范围");
        }
    }

    private static IllegalStateException stale() {
        return new IllegalStateException("版本已变化，请刷新后核对最新申报");
    }
}
