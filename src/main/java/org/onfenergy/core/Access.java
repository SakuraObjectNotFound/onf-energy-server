// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.core;

import jakarta.servlet.http.HttpServletRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** 租户和角色取自请求过滤器校验过的身份。 */
@Component
public class Access {
    private final JdbcTemplate db;
    private final HttpServletRequest request;

    public Access(JdbcTemplate db, HttpServletRequest request) {
        this.db = db;
        this.request = request;
    }

    public record Identity(long tenant, String actor, String role, boolean demo) {}
    public Identity identity() {
        if (request.getAttribute("principal") instanceof Identity p) return p;
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
    public long tenant() { return identity().tenant(); }
    public String actor() { return identity().actor(); }
    public void requireOperator() {
        if (!"operator".equals(identity().role())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    static Station map(ResultSet rs, int n) throws SQLException {
        return new Station(rs.getLong("id"), rs.getString("name"), rs.getString("zone"),
                rs.getDouble("power_kw"), rs.getDouble("capacity_kwh"));
    }

    public Station station(long stationId, boolean write) {
        if (write && !"ingest".equals(identity().role())) requireOperator();
        return findStation(stationId, false);
    }

    public Station lockOperatorStation(long stationId) {
        requireOperator();
        return findStation(stationId, true);
    }

    private Station findStation(long stationId, boolean lock) {
        List<Station> found = db.query("select * from station where tenant_id=? and id=?" + (lock ? " for update" : ""),
                Access::map, tenant(), stationId);
        if (found.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return found.get(0);
    }

    public void audit(long stationId, String action, String detail) {
        db.update("insert into activity (tenant_id, station_id, who, action_name, detail, ts) values (?,?,?,?,?,?)",
                tenant(), stationId, actor(), action, detail, System.currentTimeMillis());
    }
}
