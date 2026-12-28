// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.core;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.ZoneId;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class PlantApi {
    private final Access auth;
    private final JdbcTemplate db;

    public PlantApi(Access auth, JdbcTemplate db) {
        this.auth = auth;
        this.db = db;
    }

    public record NewStation(@NotBlank @Size(max=100) String name, @NotBlank @Size(max=64) String zone,
            @NotNull @DecimalMin("0.001") @Max(100000000) BigDecimal powerKw,
            @NotNull @DecimalMin("0.001") @Max(100000000) BigDecimal capacityKwh) {}
    public record Device(long id, String code, String name, String kind) {}
    public record NewDevice(@NotNull @Pattern(regexp="[A-Z0-9][A-Z0-9._:-]{0,63}") String code,
            @NotBlank @Size(max=100) String name, @NotNull @Pattern(regexp="ESS|BMS|PCS|PV|METER|EMS") String kind) {}
    public record Audit(long id, String who, String action, String detail, long ts) {}

    @GetMapping("/me")
    public Access.Identity me() { return auth.identity(); }

    @GetMapping("/stations")
    public List<Station> list() {
        return db.query("select * from station where tenant_id=? order by id", Access::map, auth.tenant());
    }

    @Transactional
    @PostMapping("/stations")
    public Station create(@Valid @RequestBody NewStation s) {
        auth.requireOperator();
        if (!ZoneId.getAvailableZoneIds().contains(s.zone())
                || !(s.zone().contains("/") || "UTC".equals(s.zone())))
            throw new IllegalArgumentException("请使用 IANA 地区时区，例如 Asia/Shanghai，或 UTC");
        // 写库前拒绝超出三位小数的值，避免交易上限被悄悄舍入。
        if (s.powerKw().stripTrailingZeros().scale() > 3)
            throw new IllegalArgumentException("额定功率（kW）最多允许 3 位小数");
        if (s.capacityKwh().stripTrailingZeros().scale() > 3)
            throw new IllegalArgumentException("额定容量（kWh）最多允许 3 位小数");
        db.update("insert into station (tenant_id,name,zone,power_kw,capacity_kwh) values(?,?,?,?,?)",
                auth.tenant(), s.name().strip(), s.zone(), s.powerKw(), s.capacityKwh());
        Station result = db.queryForObject("select * from station where tenant_id=? and name=?",
                Access::map, auth.tenant(), s.name().strip());
        auth.audit(result.id(), "STATION_CREATE", result.name());
        return result;
    }

    @GetMapping("/stations/{stationId}/devices")
    public List<Device> devices(@PathVariable long stationId) {
        auth.station(stationId, false);
        return db.query("select id,code,name,kind from device where tenant_id=? and station_id=? order by id",
                (r,n) -> new Device(r.getLong(1),r.getString(2),r.getString(3),r.getString(4)),
                auth.tenant(), stationId);
    }

    @Transactional
    @PostMapping("/stations/{stationId}/devices")
    public Device createDevice(@PathVariable long stationId, @Valid @RequestBody NewDevice device) {
        auth.station(stationId, true);
        db.update("insert into device(tenant_id,station_id,code,name,kind) values(?,?,?,?,?)",
                auth.tenant(),stationId,device.code(),device.name().strip(),device.kind());
        auth.audit(stationId,"DEVICE_CREATE",device.code());
        return db.queryForObject("select id,code,name,kind from device where tenant_id=? and station_id=? and code=?",
                (r,n) -> new Device(r.getLong(1),r.getString(2),r.getString(3),r.getString(4)),
                auth.tenant(),stationId,device.code());
    }

    @GetMapping("/stations/{stationId}/activity")
    public List<Audit> activity(@PathVariable long stationId) {
        auth.station(stationId, false);
        return db.query("select id,who,action_name,detail,ts from activity where tenant_id=? and station_id=? order by id desc limit 200",
                (r,n) -> new Audit(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5)),
                auth.tenant(),stationId);
    }
}
