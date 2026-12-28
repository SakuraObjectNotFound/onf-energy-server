// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.telemetry;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.server.ResponseStatusException;
import org.onfenergy.core.Access;
import org.onfenergy.core.Errors;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TelemetryServiceTest {
    @EnableTransactionManagement
    static class Transactions {}

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final List<LatestChanged> changes = new CopyOnWriteArrayList<>();
    private final long now = System.currentTimeMillis() - 60_000;
    private JdbcTemplate jdbc;
    private TelemetryService service;
    private HttpServer server;

    private void start(String url) {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__operations.sql"),
                new ClassPathResource("db/migration/V2__telemetry.sql"),
                new ClassPathResource("db/migration/V5__telemetry_lookup.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        jdbc.update("""
                INSERT INTO station (id,tenant_id,name,zone,power_kw,capacity_kwh)
                VALUES (1,2,'Site 1','UTC',100,200),(2,2,'Site 2','UTC',100,200),(3,3,'Site 3','UTC',100,200)
                """);
        jdbc.update("""
                INSERT INTO device (id,tenant_id,station_id,code,name,kind)
                VALUES (11,2,1,'ESS-01','A','ESS'),(12,2,1,'ESS-02','B','ESS'),
                       (21,2,2,'ESS-01','A','ESS'),(22,2,2,'ESS-03','C','ESS'),(31,3,3,'ESS-01','A','ESS')
                """);
        request.setAttribute("principal", new Access.Identity(2, "tester", "operator", false));
        context.register(Transactions.class, TelemetryService.class);
        context.registerBean(JdbcTemplate.class, () -> jdbc);
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(ds));
        context.registerBean(Access.class, () -> new Access(jdbc, request));
        context.registerBean(TelemetryArchive.class, () -> archive(url));
        context.addApplicationListener(event -> {
            if (event instanceof PayloadApplicationEvent<?> p && p.getPayload() instanceof LatestChanged change) {
                changes.add(change);
            }
        });
        context.refresh();
        service = context.getBean(TelemetryService.class);
    }

    private TelemetryArchive archive(String url) {
        return new TelemetryArchive(jdbc, 2, url == null ? "jdbc" : "tdengine", url,
                "onfenergy", "test", UUID.randomUUID().toString());
    }

    @AfterEach
    void close() {
        context.close();
        if (server != null) server.stop(0);
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    private static Sample point(long ts) {
        return new Sample("ESS-01", ts, -5.0, 64.0, 25.0, 20.0, 5.0, 20.0);
    }

    @Test
    void ninetySixPointsAreOrderedIdempotentAndOutOfOrderSafe() {
        start(null);
        var rows = new ArrayList<Sample>();
        for (int i = 0; i < 96; i++) rows.add(point(now - i * 900_000L));
        rows.add(point(now));
        assertThat(service.ingest(1, rows)).isEqualTo(new TelemetryService.Receipt(96, 1));
        assertThat(service.ingest(1, rows)).isEqualTo(new TelemetryService.Receipt(0, 97));
        service.ingest(1, List.of(point(now - 96 * 900_000L)));
        assertThat(service.latest(1)).containsExactly(point(now));
        assertThat(changes).containsExactly(new LatestChanged(2, 1, 11, point(now)));
        assertThat(service.history(1, "ESS-01", 0, now + 1, 96))
                .hasSize(96).first().isEqualTo(point(now - 95 * 900_000L));
        assertThat(service.history(1, "ESS-01", now - 1_800_000, now, 3))
                .containsExactly(point(now - 1_800_000), point(now - 900_000));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM activity", Integer.class)).isEqualTo(3);
    }

    @Test
    void lateConflictRollsBackEarlierInsertChunksAndAFullBatchCanBeRetried() {
        start(null);
        service.ingest(1, List.of(point(now)));
        var values = new ArrayList<Sample>();
        for (int i = 499; i > 0; i--) values.add(point(now - i));
        values.add(new Sample("ESS-01", now, 1.0, null, null, null, null, null));
        assertThatIllegalStateException().isThrownBy(() -> service.ingest(1, values));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM telemetry_sample", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM activity", Integer.class)).isOne();
        values.set(499, point(now + 1));
        assertThat(service.ingest(1, values)).isEqualTo(new TelemetryService.Receipt(500, 0));
        assertThat(service.ingest(1, values)).isEqualTo(new TelemetryService.Receipt(0, 500));
        assertThat(service.latest(1)).containsExactly(point(now + 1));
        assertThat(changes).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM telemetry_sample", Integer.class)).isEqualTo(501);
    }

    @Test
    void deviceAndTenantScopeAndWholeBatchRollback() {
        start(null);
        var foreign = new Sample("ESS-03", now, 1.0, null, null, null, null, null);
        assertThatIllegalArgumentException().isThrownBy(() -> service.ingest(1, List.of(point(now), foreign)));
        assertThat(service.latest(1)).isEmpty();
        assertThat(changes).isEmpty();
        service.ingest(1, List.of(point(now)));
        assertThat(service.history(2, "ESS-01", 0, now + 1, 1)).isEmpty();
        assertThatThrownBy(() -> service.latest(3)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.ingest(3, List.of(point(now)))).isInstanceOf(ResponseStatusException.class);
        assertThatIllegalArgumentException().isThrownBy(() -> service.history(1, "ess-01", 0, now, 1));
        assertThatIllegalArgumentException().isThrownBy(() -> service.seed(3, 1, List.of(point(now))));
        var changed = new Sample("ESS-01", now, 8.0, null, null, null, null, null);
        assertThatIllegalStateException().isThrownBy(() -> service.ingest(1, List.of(changed, point(now + 1))));
        assertThatIllegalStateException().isThrownBy(() -> service.ingest(2, List.of(point(now), changed)));
        assertThat(service.latest(1)).containsExactly(point(now));
        assertThat(service.latest(2)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM activity", Integer.class)).isEqualTo(1);
    }

    @Test
    void batchErrorsPointToOriginalRowsAfterGroupingAndRollBack() {
        start(null);
        var unknown = new Sample("A-UNKNOWN", now, 0.0, null, null, null, null, null);
        var prior = new Sample("A-UNKNOWN", now - 1, 0.0, null, null, null, null, null);
        var invalid = new Sample("ESS-02", now, null, 105.0, null, null, null, null);
        assertThatIllegalArgumentException().isThrownBy(() -> service.ingest(1, List.of(point(now), unknown, prior)))
                .withMessageContaining("第 2 条（A-UNKNOWN）").withMessageContaining("未在本站登记");
        assertThatIllegalArgumentException().isThrownBy(() -> service.ingest(1, List.of(point(now), invalid)))
                .withMessageContaining("第 2 条（ESS-02）").withMessageContaining("soc 须为 0 到 100");
        assertThatIllegalArgumentException().isThrownBy(() -> service.ingest(1, List.of(point(now), point(now / 1000))))
                .withMessageContaining("第 2 条（ESS-01）").withMessageContaining("毫秒");
        var changed = new Sample("ESS-01", now, 1.0, null, null, null, null, null);
        assertThatIllegalStateException().isThrownBy(() -> service.ingest(1, List.of(point(now), changed)))
                .withMessageContaining("第 2 条（ESS-01）").withMessageContaining("整批未写入");
        assertThat(service.latest(1)).isEmpty();

        service.ingest(1, List.of(point(now)));
        assertThatIllegalStateException().isThrownBy(() -> service.ingest(1, List.of(point(now + 1), changed)))
                .withMessageContaining("第 2 条（ESS-01）").withMessageContaining("ts=" + now);
        assertThat(service.latest(1)).containsExactly(point(now));
    }

    @Test
    void boundsAndFixedSeedDoNotDependOnTheCalendar() {
        start(null);
        long past = 1_500_000_000_000L;
        service.seed(2, 1, List.of(point(past)));
        assertThat(service.latest(1)).containsExactly(point(past));
        for (Sample invalid : List.of(point(0), point(now - 366L * 86_400_000), point(now + 600_000),
                new Sample("ESS-01", now, null, -0.01, null, null, null, null),
                new Sample("ESS-01", now, null, 100.01, null, null, null, null),
                new Sample("ESS-01", now, null, null, null, null, null, null),
                new Sample("ESS-01", now, Double.NaN, null, null, null, null, null),
                new Sample("ESS-01", now, null, null, 251.0, null, null, null),
                new Sample("ESS-01", now, null, null, null, 1.0, -1.0, null))) {
            assertThatIllegalArgumentException().isThrownBy(() -> service.ingest(1, List.of(invalid)));
        }
        assertThatIllegalArgumentException().isThrownBy(() -> service.ingest(1, List.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> service.ingest(1, Collections.nCopies(501, point(now))));
        assertThatIllegalArgumentException().isThrownBy(() -> service.history(1, "ESS-01", now, now, 1));
        assertThatIllegalArgumentException().isThrownBy(() -> service.history(1, "ESS-01", 0, now, 2001));
        assertThat(service.ingest(1, Collections.nCopies(500, point(now)))).isEqualTo(new TelemetryService.Receipt(1, 499));
    }

    @Test
    void duplicateKeysInRawJsonRejectTheWholeBatch() throws Exception {
        start(null);
        var mvc = MockMvcBuilders.standaloneSetup(new TelemetryController(service)).setControllerAdvice(new Errors()).build();
        String api = "/api/stations/1/telemetry";
        String first = "{\"deviceCode\":\"ESS-01\",\"ts\":" + now + ",\"temperatureC\":26}";
        String second = "{\"temperatureC\":26,\"ts\":" + (now + 1) + ",\"deviceCode\":\"ESS-01\"}";
        for (String repeated : List.of("\"temperatureC\":61", "\"temperature\\u0043\":26",
                "\"\\u0074s\":" + now, "\"deviceCode\":\"ESS-02\"")) {
            String key = repeated.split("\"")[1].replace("\\u0043", "C").replace("\\u0074", "t");
            String duplicate = key.equals("temperatureC") ? second.replace(",\"ts\"", "," + repeated + ",\"ts\"")
                    : second.replace("}", "," + repeated + "}");
            mvc.perform(post(api).contentType("application/json").content("[" + first + "," + duplicate + "]"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message")
                            .value("第 2 条（ESS-01），字段 " + key + " 重复，请仅保留一个值。整批未写入。"));
        }
        for (String malformed : List.of("[" + first + ",", "[" + first + "]{}", "{}", "[{\"ts\":[]}]")) {
            mvc.perform(post(api).contentType("application/json").content(malformed)).andExpect(status().isBadRequest());
        }
        assertThat(service.latest(1)).isEmpty();
        assertThat(changes).isEmpty();
        mvc.perform(post(api).contentType("application/json").content("[" + first + "," + second + "]"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(2));
    }

    @Test
    void strictHttpDtoAndDefaultHistory() throws Exception {
        start(null);
        var mvc = MockMvcBuilders.standaloneSetup(new TelemetryController(service)).setControllerAdvice(new Errors()).build();
        String api = "/api/stations/1/telemetry";
        String valid = "[{\"deviceCode\":\"ESS-01\",\"soc\":0,\"ts\":" + now + "}]";
        for (String bad : List.of(valid.replace("0,", "\"0\","), valid.replace("}]", ".5}]"),
                valid.replace("}]", ",\"stationId\":2}]"), "[null]")) {
            mvc.perform(post(api).contentType("application/json").content(bad)).andExpect(status().isBadRequest());
        }
        mvc.perform(post(api).contentType("application/json").content(valid))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(1));
        mvc.perform(get(api).param("deviceCode", "ESS-01")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].soc").value(0.0)).andExpect(jsonPath("$[0].ts").value(now));
        mvc.perform(get(api + "/latest")).andExpect(jsonPath("$[0].deviceCode").value("ESS-01"));
    }

    @Test
    void concurrentRetriesEmitOneLatestEvent() throws Exception {
        start(null);
        var pool = Executors.newFixedThreadPool(4);
        try {
            Callable<TelemetryService.Receipt> task = () -> service.ingest(1, List.of(point(now)));
            int accepted = 0;
            for (var result : pool.invokeAll(Collections.nCopies(4, task))) accepted += result.get().accepted();
            assertThat(accepted).isEqualTo(1);
            assertThat(changes).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void archiveRetriesAfterRestartVerifiesAcknowledgementAndMergesPendingSamples() throws Exception {
        var response = new AtomicReference<>("{\"code\":1234}");
        var commands = new CopyOnWriteArrayList<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rest/sql", exchange -> {
            commands.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] data = response.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        start(url);
        service.ingest(1, List.of(point(now), point(now - 1)));
        context.getBean(TelemetryArchive.class).flush();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM telemetry_sample WHERE attempts=1", Integer.class)).isEqualTo(2);
        assertThat(commands.get(0)).contains("d_2_1_11 USING onfenergy.samples TAGS (2,1,11)").doesNotContain("ESS-01");
        assertThatThrownBy(() -> service.history(1, "ESS-01", 0, now + 5, 2))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(503));
        assertThat(service.latest(1)).containsExactly(point(now));
        var restarted = archive(url);
        jdbc.update("UPDATE telemetry_sample SET next_attempt_ms=0");
        response.set("{\"code\":0,\"data\":[[1]]}");
        restarted.flush();
        assertThat(jdbc.queryForObject("SELECT COUNT(payload) FROM telemetry_sample", Integer.class)).isEqualTo(2);
        jdbc.update("UPDATE telemetry_sample SET next_attempt_ms=0");
        response.set("{\"code\":0,\"data\":[[2]]}");
        restarted.flush();
        assertThat(jdbc.queryForObject("SELECT COUNT(payload) FROM telemetry_sample", Integer.class)).isZero();
        assertThat(service.ingest(1, List.of(point(now))).duplicates()).isEqualTo(1);
        var changed = new Sample("ESS-01", now, 99.0, null, null, null, null, null);
        assertThatIllegalStateException().isThrownBy(() -> service.ingest(1, List.of(changed)));
        response.set("{\"code\":0,\"data\":[[" + now + ",-5,64,25,20,5,20]]}");
        service.ingest(1, List.of(point(now + 1)));
        assertThat(service.history(1, "ESS-01", 0, now + 5, 2)).containsExactly(point(now), point(now + 1));
        assertThat(commands.get(commands.size() - 1)).contains("tenant_id=2 AND station_id=1 AND device_id=11");
        restarted.expireReceipts();
    }
}
