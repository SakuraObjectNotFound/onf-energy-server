// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.market;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.onfenergy.core.Access;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static java.math.BigDecimal.ZERO;
import static java.math.BigDecimal.valueOf;
import static org.assertj.core.api.Assertions.*;
import static org.onfenergy.market.MarketMath.*;

class MarketControllerTest {
    private final LocalDate date = LocalDate.of(2026, 8, 21);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private MarketController controller;
    private JdbcTemplate db;
    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V1__operations.sql"),
                new ClassPathResource("db/migration/V3__market.sql")).execute(ds);
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        db.update("""
                INSERT INTO station(id, tenant_id, name, zone, power_kw, capacity_kwh)
                VALUES (1, 1, '模拟', 'Asia/Shanghai', 300, 500), (2, 2, '模拟', 'UTC', 300, 500)
                """);
        request.setAttribute("principal", new Access.Identity(1, "demo", "operator", true));
        controller = new MarketController(new Access(db, request), db, new ObjectMapper());
    }

    @AfterEach
    void close() {
        db.execute("SHUTDOWN");
    }

    @Test
    void latestOnlyCanBeConfirmedAndSettledAndRetriesAddNoSecondAuditEntry() {
        assertThat(controller.day(1, date).latest()).isNull();
        assertThat(controller.summary(1, date).latest()).isNull();
        assertThatThrownBy(() -> controller.summary(2, date)).isInstanceOf(ResponseStatusException.class);
        Draft draft = controller.example(1, date);
        var first = controller.save(1, date, draft);
        assertThatIllegalStateException().isThrownBy(() -> controller.save(1, date, draft));
        controller.save(1, date, new Draft(1, draft.battery(), draft.bids()));
        assertThat(controller.day(1, date).versions()).hasSize(2);
        assertThat(controller.version(1, date, 1)).isEqualTo(first);
        assertThatIllegalStateException().isThrownBy(() -> controller.confirm(1, date, 1));
        List<Meter> meters = new ArrayList<>(IntStream.rangeClosed(1, 96)
                .mapToObj(i -> new Meter(i, ZERO, valueOf(0.6))).toList());
        var data = new Readings(meters);
        assertThatIllegalStateException().isThrownBy(() -> controller.settleVersion(1, date, 2, data));
        var confirmed = controller.confirm(1, date, 2);
        assertThat(controller.confirm(1, date, 2)).isEqualTo(confirmed);
        assertThat(controller.summary(1, date).latest().settlement()).isNull();
        assertThatIllegalStateException().isThrownBy(() ->
                controller.save(1, date, new Draft(2, draft.battery(), draft.bids())));
        var preview = controller.preview(1, date, 2, data);
        var result = controller.settleVersion(1, date, 2, data);
        assertThat(result.settlement()).isEqualTo(preview);
        meters.set(0, new Meter(1, valueOf(0.000), valueOf(0.60)));
        assertThat(controller.settleVersion(1, date, 2, data)).isEqualTo(result);
        assertThat(controller.day(1, date).latest()).isEqualTo(result);
        var snapshot = controller.summary(1, date).latest();
        assertThat(snapshot.meta().version()).isEqualTo(2);
        assertThat(snapshot.meta().settledAt()).isEqualTo(result.meta().settledAt());
        assertThat(snapshot.plan()).isEqualTo(new MarketController.Totals(result.plan().chargeKwh(),
                result.plan().dischargeKwh(), result.plan().amount()));
        assertThat(snapshot.settlement()).isEqualTo(new MarketController.Bill(preview.deviationKwh(),
                preview.adjustment(), preview.amount()));
        // Even an unchanged amount may not conceal different meter input.
        meters.set(0, new Meter(1, ZERO, valueOf(0.61)));
        assertThatIllegalStateException().isThrownBy(() -> controller.settleVersion(1, date, 2, data));
        assertThat(controller.history(1,date)).isEmpty();
        assertThat(controller.history(1,date.plusDays(1))).hasSize(1);
        assertThat(controller.history(1)).containsExactly(new MarketController.History(date, 2));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM activity", Integer.class)).isEqualTo(4);
    }

    @Test
    void tenantAndRoleApplyToEveryWrite() {
        var draft = controller.example(1, date);
        assertThatThrownBy(() -> controller.history(2)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> controller.save(2, date, draft)).isInstanceOf(ResponseStatusException.class);
        for (String role : List.of("viewer", "inspector", "ingest")) {
            request.setAttribute("principal", new Access.Identity(1, "readonly", role, true));
            assertThatThrownBy(() -> controller.save(1, date, draft)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> controller.confirm(1, date, 1)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> controller.preview(1, date, 1, new Readings(List.of())))
                    .isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> controller.settleVersion(1, date, 1, new Readings(List.of())))
                    .isInstanceOf(ResponseStatusException.class);
        }
    }

    @Test
    void meterOriginSurvivesReloadAndCannotBeReplacedByAnotherPreviewOrSettlement() {
        db.update("INSERT INTO device(tenant_id,station_id,code,name,kind) VALUES (1,1,'ESS-02','二号表','ESS')");
        controller.save(1, date, controller.example(1, date));
        controller.confirm(1, date, 1);
        var meters = IntStream.rangeClosed(1, 96).mapToObj(i -> new Meter(i, ZERO, valueOf(-0.6))).toList();
        var data = new Readings(meters, new Origin("DEVICE", "ESS-02", false, true));
        var missing = new Readings(meters, new Origin("DEVICE", "ESS-03", false, true));
        assertThatIllegalArgumentException().isThrownBy(() -> controller.preview(1, date, 1, missing));
        assertThatIllegalArgumentException().isThrownBy(() -> controller.settleVersion(1, date, 1, missing));
        var bill = controller.settleVersion(1, date, 1, data);
        assertThat(controller.day(1, date).latest().settlement().origin()).isEqualTo(data.origin());
        assertThat(controller.preview(1, date, 1, data)).isEqualTo(bill.settlement());
        assertThat(controller.settleVersion(1, date, 1, data)).isEqualTo(bill);
        var replaced = new Readings(meters, new Origin("MANUAL", null, true, true));
        assertThatIllegalStateException().isThrownBy(() -> controller.preview(1, date, 1, replaced));
        assertThatIllegalStateException().isThrownBy(() -> controller.settleVersion(1, date, 1, replaced));
        assertThat(controller.day(1, date).latest()).isEqualTo(bill);
    }

    @Test
    void concurrentInitialSavesProduceOneRevision() throws Exception {
        var draft = controller.example(1, date);
        Callable<Boolean> save = () -> {
            try {
                tx.execute(status -> controller.save(1, date, draft));
                return true;
            } catch (IllegalStateException e) {
                assertThat(e.getMessage()).contains("版本已变化");
                return false;
            }
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var outcomes = pool.invokeAll(List.of(save, save), 10, TimeUnit.SECONDS);
            assertThat(List.of(outcomes.get(0).get(), outcomes.get(1).get())).containsExactlyInAnyOrder(true, false);
            assertThat(controller.day(1, date).versions()).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }
}
