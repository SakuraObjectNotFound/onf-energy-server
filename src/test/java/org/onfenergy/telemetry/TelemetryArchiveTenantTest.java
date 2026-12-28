// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.telemetry;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TelemetryArchiveTenantTest {
    private final List<String> commands = new CopyOnWriteArrayList<>();
    private JdbcTemplate db;
    private HttpServer server;
    private volatile int acknowledged = 1;

    @BeforeEach
    void setUp() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__operations.sql"),
                new ClassPathResource("db/migration/V2__telemetry.sql"),
                new ClassPathResource("db/migration/V5__telemetry_lookup.sql")).execute(source);
        db = new JdbcTemplate(source);
        db.update("""
                INSERT INTO station (id,tenant_id,name,zone,power_kw,capacity_kwh)
                VALUES (11,1,'Site','UTC',100,200),(22,2,'Site','UTC',100,200)
                """);
        db.update("""
                INSERT INTO device (id,tenant_id,station_id,code,name,kind)
                VALUES (111,1,11,'ESS-01','A','ESS'),(222,2,22,'ESS-01','B','ESS')
                """);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            var path = exchange.getRequestURI().getPath();
            commands.add(path + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            var result = ("{\"code\":0,\"data\":[[" + acknowledged + "]]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(path.startsWith("/down/") ? 503 : 200, result.length);
            exchange.getResponseBody().write(result);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void close() {
        if (server != null) server.stop(0);
        if (db != null) db.execute("SHUTDOWN");
    }

    private TelemetryArchive archive(long tenant, String path) {
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/" + path;
        return new TelemetryArchive(db, tenant, "tdengine", url, "onfenergy", "test", UUID.randomUUID().toString());
    }

    private void sample(long tenant, long time, boolean pending) {
        var json = Payload.write(new Sample("ESS-01", time, 10.0, null, null, null, null, null));
        db.update("""
                INSERT INTO telemetry_sample (tenant_id,station_id,device_id,sample_ms,fingerprint,payload,next_attempt_ms)
                VALUES (?,?,?,?,?,?,?)
                """, tenant, tenant * 11, tenant * 111, time, Payload.fingerprint(json),
                pending ? json : null, pending ? 0L : null);
    }

    @Test
    void eachEndpointOnlyReceivesAndAcknowledgesItsOwnTenant() {
        long time = System.currentTimeMillis();
        sample(1, time, true);
        sample(2, time, true);
        archive(2, "down").flush();
        assertThat(commands).hasSize(1);
        assertThat(commands.get(0)).contains("/down/rest/sql", "TAGS (2,22,222)").doesNotContain("TAGS (1,11,111)");
        assertThat(db.queryForList("SELECT attempts FROM telemetry_sample ORDER BY tenant_id", Integer.class))
                .containsExactly(0, 1);
        db.update("UPDATE telemetry_sample SET next_attempt_ms=0 WHERE tenant_id=2");
        archive(1, "first").flush();
        assertThat(commands.get(1)).contains("/first/rest/sql", "TAGS (1,11,111)").doesNotContain("TAGS (2,22,222)");
        assertThat(db.queryForList("SELECT tenant_id FROM telemetry_sample WHERE payload IS NOT NULL", Long.class))
                .containsExactly(2L);
        archive(2, "second").flush();
        assertThat(commands.get(2)).contains("/second/rest/sql", "TAGS (2,22,222)").doesNotContain("TAGS (1,11,111)");
        assertThat(db.queryForObject("SELECT COUNT(payload) FROM telemetry_sample", Integer.class)).isZero();
    }

    @Test
    void failedLastChunkKeepsAllPayloadsAndRetryOnlyClearsTheAcknowledgedKeys() {
        for (int i = 1; i <= 66; i++) sample(1, i, true);
        sample(2, 1, true);
        db.update("UPDATE telemetry_sample SET next_attempt_ms=? WHERE sample_ms=66", Long.MAX_VALUE);
        db.update("ALTER TABLE telemetry_sample ADD CONSTRAINT reject_last CHECK (sample_ms<>65 OR payload IS NOT NULL)");
        var first = archive(1, "first");
        acknowledged = 65;
        assertThatThrownBy(first::flush).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(db.queryForObject("SELECT COUNT(payload) FROM telemetry_sample", Integer.class)).isEqualTo(67);
        db.update("ALTER TABLE telemetry_sample DROP CONSTRAINT reject_last");
        first.flush();
        assertThat(commands).hasSize(2);
        assertThat(commands.get(0)).isEqualTo(commands.get(1));
        assertThat(db.queryForList("SELECT sample_ms FROM telemetry_sample WHERE payload IS NOT NULL ORDER BY tenant_id",
                Long.class)).containsExactly(66L, 1L);
        assertThat(db.queryForObject("SELECT COUNT(fingerprint) FROM telemetry_sample", Integer.class)).isEqualTo(67);
    }

    @Test
    void expiryPreservesOtherTenantsAndOldUnconfirmedRows() {
        long now = System.currentTimeMillis();
        long old = now - Duration.ofDays(367).toMillis();
        sample(1, old, false);
        sample(2, old, false);
        sample(2, old + 1, true);
        sample(2, now, false);
        var second = archive(2, "second");
        long cutoff = now - Duration.ofDays(366).toMillis();
        assertThat(second.expired(cutoff)).isEqualTo(new TelemetryArchive.Expired(1, old));
        assertThat(second.expired(old).count()).isZero();
        second.expireReceipts();
        assertThat(second.expired(cutoff)).isEqualTo(new TelemetryArchive.Expired(0, null));
        assertThat(db.queryForList("SELECT sample_ms FROM telemetry_sample WHERE tenant_id=2 ORDER BY sample_ms",
                Long.class)).containsExactly(old + 1, now);
        assertThat(db.queryForList("SELECT sample_ms FROM telemetry_sample WHERE tenant_id=1", Long.class))
                .containsExactly(old);
    }
}
