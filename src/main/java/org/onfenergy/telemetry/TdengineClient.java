// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.telemetry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class TdengineClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http;
    private final URI endpoint;
    private final String authorization;
    private final String database;

    TdengineClient(String url, String database, String username, String password) {
        URI base = URI.create(url);
        if (!Set.of("http", "https").contains(base.getScheme()) || base.getHost() == null
                || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null
                || !database.matches("[A-Za-z][A-Za-z0-9_]{0,63}") || username.isBlank()
                || username.contains(":") || password.isBlank()) {
            throw new IllegalArgumentException("Invalid TDengine connection settings");
        }
        endpoint = URI.create(url.replaceFirst("/+$", "") + "/rest/sql");
        this.database = database;
        authorization = "Basic " + Base64.getEncoder().encodeToString(
                (username + ":" + password).getBytes(StandardCharsets.UTF_8));
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    void write(List<TelemetryArchive.Pending> rows) {
        var groups = new LinkedHashMap<DeviceRef, List<Sample>>();
        rows.forEach(row -> groups.computeIfAbsent(row.device(), k -> new ArrayList<>()).add(row.sample()));
        var sql = new StringBuilder("INSERT INTO");
        for (Map.Entry<DeviceRef, List<Sample>> entry : groups.entrySet()) {
            DeviceRef d = entry.getKey();
            sql.append(" ").append(database).append(".d_").append(d.tenantId()).append("_")
                    .append(d.stationId()).append("_").append(d.deviceId())
                    .append(" USING ").append(database).append(".samples TAGS (")
                    .append(d.tenantId()).append(",").append(d.stationId()).append(",")
                    .append(d.deviceId()).append(") VALUES");
            for (Sample row : entry.getValue()) {
                sql.append(" (").append(row.ts()).append(",").append(row.powerKw()).append(",")
                        .append(row.soc()).append(",").append(row.temperatureC()).append(",")
                        .append(row.loadKw()).append(",").append(row.pvKw()).append(",")
                        .append(row.gridKw()).append(")");
            }
        }
        JsonNode affected = execute(sql.toString()).path(0).path(0);
        if (!affected.isIntegralNumber() || affected.longValue() != rows.size()) throw unavailable();
    }

    List<Sample> read(DeviceRef d, String code, long from, long to, int limit) {
        // 表名只使用已验证的配置和数据库数字主键。
        String sql = "SELECT CAST(ts AS BIGINT),power_kw,soc,temperature_c,load_kw,pv_kw,grid_kw FROM "
                + database + ".samples WHERE tenant_id=" + d.tenantId() + " AND station_id=" + d.stationId()
                + " AND device_id=" + d.deviceId() + " AND ts>=" + from + " AND ts<" + to
                + " ORDER BY ts DESC LIMIT " + limit;
        List<Sample> result = new ArrayList<>();
        for (JsonNode row : execute(sql)) {
            JsonNode time = row.path(0);
            if (row.size() != 7 || !time.isIntegralNumber() || !time.canConvertToLong()
                    || time.longValue() < from || time.longValue() >= to) throw unavailable();
            result.add(new Sample(code, time.longValue(), number(row.get(1)), number(row.get(2)),
                    number(row.get(3)), number(row.get(4)), number(row.get(5)), number(row.get(6))));
        }
        return result;
    }

    private static Double number(JsonNode value) {
        if (value.isNull()) return null;
        if (!value.isNumber() || !Double.isFinite(value.doubleValue())) throw unavailable();
        return value.doubleValue();
    }

    private JsonNode execute(String sql) {
        HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(8))
                .header("Authorization", authorization).header("Content-Type", "text/plain; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(sql)).build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) throw unavailable();
            JsonNode body = JSON.readTree(response.body());
            if (body == null || !body.path("code").isIntegralNumber() || body.get("code").longValue() != 0
                    || !body.path("data").isArray()) throw unavailable();
            return body.get("data");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException e) {
            throw unavailable();
        }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Telemetry archive unavailable");
    }
}
