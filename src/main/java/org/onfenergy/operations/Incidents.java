// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.operations;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.onfenergy.core.Access;
import org.onfenergy.telemetry.SamplesAccepted;

/** 软件告警仅用于提示，不能代替保护联锁。 */
@RestController
@RequestMapping("/api/stations/{stationId}/incidents")
public class Incidents {
    private final Access auth;
    private final JdbcTemplate db;

    public Incidents(Access auth, JdbcTemplate db) {
        this.auth = auth;
        this.db = db;
    }

    @EventListener
    public void onSamples(SamplesAccepted event) {
        if (event.samples().stream().noneMatch(s -> s.temperatureC() != null || s.soc() != null)) return;
        // 已持有设备锁，只锁两个告警规则键，跳过历史记录。

        var active = new HashSet<>(db.queryForList("""
            select rule_code from incident where tenant_id=? and station_id=? and device_id=?
            and rule_code in ('HIGH_TEMP','LOW_SOC') and active_flag=1 for update
            """, String.class, event.tenantId(), event.stationId(), event.deviceId()));
        for (var s : event.samples()) {
            if (s.temperatureC()!=null)
                evaluate(active, event, s.ts(), "HIGH_TEMP", s.temperatureC(), s.temperatureC()>=45, s.temperatureC()<42);
            if (s.soc()!=null)
                evaluate(active, event, s.ts(), "LOW_SOC", s.soc(), s.soc()<15, s.soc()>=20);
        }
    }

    // 同设备串行处理，恢复时以 NULL 释放活动告警的唯一键。
    private void evaluate(Set<String> active, SamplesAccepted event, long ts, String rule, double value,
                          boolean open, boolean recover) {
        long tenant = event.tenantId(), station = event.stationId(), device = event.deviceId();
        if (event.previousLatest()!=null && ts<=event.previousLatest()) {
            // 迟到样本只留痕，不改变当前状态。
            if (open) db.update("""
                insert into incident(tenant_id,station_id,device_id,rule_code,reading,opened_ms,
                    historical,detected_through_ms,active_flag) values(?,?,?,?,?,?,true,?,null)
                """, tenant,station,device,rule,value,ts,event.previousLatest());
            return;
        }
        if (open && active.add(rule)) {
            db.update("""
                insert into incident(tenant_id,station_id,device_id,rule_code,reading,opened_ms,active_flag)
                values(?,?,?,?,?,?,1)
                """, tenant,station,device,rule,value,ts);
        } else if (recover && active.remove(rule)) {
            db.update("""
                update incident set recovered_ms=?,active_flag=null
                where tenant_id=? and station_id=? and device_id=? and rule_code=? and active_flag=1
                """,ts,tenant,station,device,rule);
        }
    }

    public record Incident(long id,String deviceCode,String rule,double reading,long openedMs,
                           Long recoveredMs,Long ackMs,String ackBy,String note,boolean historical,Long detectedThroughMs) {}
    public record Note(@NotBlank @Size(max=300) String note, Long expectedRecoveredMs) {}

    private static final String SELECT_INCIDENT = """
            select i.id,d.code,i.rule_code,i.reading,i.opened_ms,i.recovered_ms,i.ack_ms,i.ack_by,i.note,i.historical,i.detected_through_ms
            from incident i join device d on d.id=i.device_id and i.station_id=d.station_id and i.tenant_id=d.tenant_id
            where i.tenant_id=? and i.station_id=?
            """;
    private static final RowMapper<Incident> MAP_INCIDENT = (r,n) -> new Incident(
            r.getLong(1), r.getString(2), r.getString(3), r.getDouble(4), r.getLong(5),
            r.getObject(6,Long.class), r.getObject(7,Long.class), r.getString(8), r.getString(9),
            r.getBoolean(10), r.getObject(11,Long.class));

    @GetMapping
    public List<Incident> list(@PathVariable long stationId) {
        auth.station(stationId,false);
        return db.query(SELECT_INCIDENT + """
            order by case when i.active_flag=1 then 0 else 1 end, i.opened_ms desc, i.id desc limit 500
            """, MAP_INCIDENT, auth.tenant(), stationId);
    }

    public record Page(List<Incident> items, long total, long pending, long active, int page, int size,
                       long maxId, long latestId, boolean hasMore) {}

    // 首次固定编号上限，续读从上一条的时间和编号开始，不受插入、确认引起的行号变化影响。
    @GetMapping("/page")
    @Transactional(readOnly = true)
    public Page page(@PathVariable long stationId,
                     @RequestParam(defaultValue="1") int page,
                     @RequestParam(defaultValue="30") int size,
                     @RequestParam(defaultValue="all") String filter,
                     @RequestParam(required=false) String deviceCode,
                     @RequestParam(required=false) Long fromMs,
                     @RequestParam(required=false) Long toMs,
                     @RequestParam(required=false) Long maxId,
                     @RequestParam(required=false) Long beforeMs,
                     @RequestParam(required=false) Long beforeId) {
        auth.station(stationId, false);
        if (page < 1 || size < 1 || size > 100) throw new IllegalArgumentException("告警页码或条数无效");
        if ((beforeMs == null) != (beforeId == null) || (beforeMs != null && (beforeMs < 0 || beforeId < 1))
                || (maxId != null && maxId < 0)) throw new IllegalArgumentException("告警位置无效");
        if ((fromMs != null && fromMs < 0) || (toMs != null && toMs < 0)
                || (fromMs != null && toMs != null && fromMs > toMs))
            throw new IllegalArgumentException("告警时间范围无效");
        String condition = switch (filter) {
            case "all" -> "1=1";
            case "pending" -> "i.ack_ms is null";
            case "active" -> "i.active_flag=1";
            case "historical" -> "i.historical=true";
            default -> throw new IllegalArgumentException("告警筛选条件无效");
        };
        var args = new ArrayList<Object>();
        if (deviceCode != null) {
            if (!deviceCode.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}"))
                throw new IllegalArgumentException("设备编码无效");
            condition += " and d.code=?";
            args.add(deviceCode);
        }
        if (fromMs != null) { condition += " and i.opened_ms>=?"; args.add(fromMs); }
        if (toMs != null) { condition += " and i.opened_ms<=?"; args.add(toMs); }
        long tenant = auth.tenant();
        args.add(tenant);
        args.add(stationId);
        String totals = """
                select count(case when %s then 1 end),
                       count(case when i.ack_ms is null then 1 end),
                       count(case when i.active_flag=1 then 1 end), coalesce(max(i.id),0)
                from incident i join device d on d.id=i.device_id and d.station_id=i.station_id and d.tenant_id=i.tenant_id
                where i.tenant_id=? and i.station_id=?
                """.formatted(condition);
        long[] counts = db.queryForObject(totals,
                (r,n) -> new long[]{r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4)}, args.toArray());
        long ceiling = maxId == null ? counts[3] : Math.min(counts[3], maxId);
        var params = new ArrayList<Object>();
        params.add(tenant);
        params.add(stationId);
        params.add(ceiling);
        params.addAll(args.subList(0, args.size()-2));
        if (beforeMs != null) {
            condition += " and (i.opened_ms<? or (i.opened_ms=? and i.id<?))";
            params.add(beforeMs);
            params.add(beforeMs);
            params.add(beforeId);
        }
        params.add(size+1);
        params.add(beforeMs == null ? (long)(page-1)*size : 0L);
        var rows = db.query(SELECT_INCIDENT + " and i.id<=? and " + condition +
                " order by i.opened_ms desc, i.id desc limit ? offset ?", MAP_INCIDENT, params.toArray());
        boolean more = rows.size() > size;
        return new Page(more ? rows.subList(0,size) : rows, counts[0], counts[1], counts[2], page, size,
                ceiling, counts[3], more);
    }

    // 审计中的告警可能已不在最近 500 条内。按原站点和租户读取，禁止跨站回查。
    @GetMapping("/{id}")
    public Incident find(@PathVariable long stationId, @PathVariable long id) {
        auth.station(stationId, false);
        return db.query(SELECT_INCIDENT + " and i.id=?", MAP_INCIDENT, auth.tenant(), stationId, id)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @Transactional
    @PostMapping("/{id}/ack")
    public void acknowledge(@PathVariable long stationId,@PathVariable long id,@Valid @RequestBody Note input) {
        auth.station(stationId,!"inspector".equals(auth.identity().role()));
        // 以用户核对过的恢复时间为条件，在同一条更新中处理状态变化和并发确认。
        Long expected = input.expectedRecoveredMs();
        if (expected != null && expected < 0) throw new IllegalArgumentException("恢复时间无效");
        int written = db.update("""
            update incident set ack_ms=?,ack_by=?,note=?
            where tenant_id=? and station_id=? and id=? and ack_ms is null
              and (? = 0 or coalesce(recovered_ms,0)=?)
            """,System.currentTimeMillis(),auth.actor(),input.note().strip(),auth.tenant(),stationId,id,
                expected==null?0:1, expected==null?0L:expected);
        if (written!=1) throw new IllegalStateException("告警状态已变化或记录不可用，请重新核对");
        auth.audit(stationId,"INCIDENT_ACK",Long.toString(id));
    }
}
