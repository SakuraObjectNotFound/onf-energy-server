// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.market;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.onfenergy.core.Station;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static java.math.BigDecimal.ZERO;
import static java.math.BigDecimal.valueOf;
import static org.assertj.core.api.Assertions.*;
import static org.onfenergy.market.MarketMath.*;

class MarketMathTest {
    private final Station site = new Station(1, "示例", "Asia/Shanghai", 100, 100);
    private final Battery battery = new Battery(valueOf(50), valueOf(10), valueOf(90), valueOf(80), valueOf(90));

    private List<Bid> idle() {
        return new ArrayList<>(IntStream.rangeClosed(1, 96).mapToObj(i -> new Bid(i, ZERO, ZERO)).toList());
    }

    @Test
    void chargeAndDischargeUseAcPowerAndIndependentLosses() {
        var bids = idle();
        bids.set(0, new Bid(1, valueOf(-100), valueOf(0.4)));
        bids.set(1, new Bid(2, valueOf(72), valueOf(1.1)));
        var plan = plan(site, new Draft(0, battery, bids));
        assertThat(plan.points().get(0).endSoc()).isEqualByComparingTo("70");
        assertThat(plan.points().get(1).endSoc()).isEqualByComparingTo("50");
        assertThat(plan.chargeKwh()).isEqualByComparingTo("25");
        assertThat(plan.dischargeKwh()).isEqualByComparingTo("18");
        assertThat(plan.amount()).isEqualByComparingTo("9.80");
    }

    @Test
    void exactBoundaryAllowedButIntermediateBreachRejected() {
        var bids = idle();
        bids.set(0, new Bid(1, valueOf(72), ZERO));
        bids.set(1, new Bid(2, valueOf(72), ZERO));
        bids.set(2, new Bid(3, valueOf(-40), ZERO));
        Draft draft = new Draft(0, battery, bids);
        assertThat(plan(site, draft).points().get(1).endSoc()).isEqualByComparingTo("10");
        bids.set(1, new Bid(2, valueOf(72.001), ZERO));
        assertThatIllegalArgumentException().isThrownBy(() -> plan(site, draft)).withMessageContaining("第 2 段");
        bids.set(0, new Bid(1, valueOf(-100), ZERO));
        bids.set(1, new Bid(2, valueOf(-100), ZERO));
        assertThatIllegalArgumentException().isThrownBy(() -> plan(site, draft)).withMessageContaining("第 3 段");
    }

    @Test
    void missingSlotsBadDecimalsAndInvalidBatteryCannotBeSaved() {
        var bids = idle();
        var draft = new Draft(0, battery, bids);
        for (Bid bad : List.of(new Bid(1, ZERO, ZERO), new Bid(96, valueOf(-100.001), ZERO),
                new Bid(96, valueOf(0.0001), ZERO), new Bid(96, ZERO, valueOf(0.00001)), new Bid(96, ZERO, null))) {
            bids.set(95, bad);
            assertThatIllegalArgumentException().isThrownBy(() -> plan(site, draft)).withMessageContaining("96");
        }
        bids.remove(95);
        assertThatIllegalArgumentException().isThrownBy(() -> plan(site, draft));
        var invalid = new Battery(ZERO, ZERO, valueOf(80), ZERO, valueOf(95));
        assertThatIllegalArgumentException().isThrownBy(() -> plan(site, new Draft(0, invalid, idle())));
        assertThatIllegalArgumentException().isThrownBy(() -> checkDay("Europe/Berlin", LocalDate.of(2026, 3, 29)));
        assertThatIllegalArgumentException().isThrownBy(() -> checkDay("Europe/Berlin", LocalDate.of(2026, 10, 25)));
    }

    @Test
    void deviationIsPricedPerIntervalWithSignedAmountsAndHalfUpRounding() {
        var bids = idle();
        bids.set(0, new Bid(1, valueOf(-2), valueOf(0.01)));
        bids.set(1, new Bid(2, valueOf(2), valueOf(-0.01)));
        Plan plan = plan(site, new Draft(0, battery, bids));
        assertThat(plan.amount()).isEqualByComparingTo("-0.02");
        var meters = new ArrayList<>(bids.stream().map(b -> new Meter(b.slot(), ZERO, valueOf(0.2))).toList());
        meters.set(0, new Meter(1, ZERO, valueOf(0.8)));
        var result = settle(plan, new Readings(meters));
        assertThat(result.deviationKwh()).isEqualByComparingTo("0");
        assertThat(result.adjustment()).isEqualByComparingTo("0.30");
        assertThat(result.amount()).isEqualByComparingTo("0.28");
        meters.set(3, new Meter(4, valueOf(101), ZERO));
        assertThatIllegalArgumentException().isThrownBy(() -> settle(plan, new Readings(meters)));
        meters.remove(3);
        assertThatIllegalArgumentException().isThrownBy(() -> settle(plan, new Readings(meters)));
    }

    @Test
    void demoRespectsRatedPowerAndCapacity() {
        for (double capacity : new double[]{1, 100, 10000}) {
            var station = new Station(1, "示例", "Asia/Shanghai", 100, capacity);
            assertThat(plan(station, demo(station)).points()).hasSize(96);
        }
    }

    @Test
    void oldBillsHaveNoDeclaredOriginAndTextIsNotAValidNumericInput() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String old = """
                {"lines":[],"deviationKwh":0,"adjustment":0,"amount":0}
                """;
        assertThat(mapper.readValue(old, Settlement.class).origin()).isNull();
        for (String invalid : List.of(
                "{\"slot\":\"1\",\"powerKw\":1,\"price\":0}",
                "{\"slot\":1,\"powerKw\":\"1\",\"price\":0}",
                "{\"slot\":1,\"powerKw\":1,\"price\":\"0\"}")) {
            assertThatThrownBy(() -> mapper.readValue(invalid, Bid.class)).isInstanceOf(JsonProcessingException.class);
        }
    }

    @Test
    void uneditedSimulationMustMatchTheDeclaredPlan() {
        var plan = plan(site, demo(site));
        var meters = new ArrayList<>(plan.points().stream().map(p ->
                new Meter(p.slot(), p.powerKw().multiply(valueOf(98, 2)), valueOf(-0.0001))).toList());
        var origin = new Origin("SIMULATION", null, false, true);
        assertThat(settle(plan, new Readings(meters, origin)).origin()).isEqualTo(origin);
        meters.set(0, new Meter(1, valueOf(0.000001), ZERO));
        assertThatIllegalArgumentException().isThrownBy(() -> settle(plan, new Readings(meters, origin)));
        assertThatIllegalArgumentException().isThrownBy(() -> new Origin("DEVICE", null, false, false));
        assertThatIllegalArgumentException().isThrownBy(() -> new Origin("PASTE", "ESS-01", false, false));
    }
}
