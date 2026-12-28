// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.demo;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.onfenergy.telemetry.Sample;
import org.onfenergy.telemetry.TelemetryService;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {"spring.profiles.active=demo",
        "spring.datasource.url=jdbc:h2:mem:demo_times;MODE=MySQL;DATABASE_TO_LOWER=TRUE"})
class DemoIncidentTimeTest {
    @Autowired TelemetryService telemetry;
    @Autowired JdbcTemplate db;

    private void coolerReading(long time) {
        telemetry.seed(1, 1, List.of(new Sample("BMS-01", time, null, null, 40.0, null, null, null)));
    }

    @Test
    @Transactional
    void replayAndRecoveryUseSampleTimeRegardlessOfTheServerClock() {
        long midnight = LocalDate.of(2026, 8, 22).atStartOfDay(ZoneId.of("Asia/Shanghai"))
                .toInstant().toEpochMilli();
        String incident = " FROM incident WHERE tenant_id=1 AND station_id=1 AND rule_code='HIGH_TEMP'";
        assertThat(db.queryForObject("SELECT opened_ms" + incident, Long.class)).isEqualTo(midnight - 900_000);
        coolerReading(midnight - 900_001);
        assertThat(db.queryForObject("SELECT recovered_ms" + incident, Long.class)).isNull();
        coolerReading(midnight);
        assertThat(db.queryForObject("SELECT recovered_ms" + incident, Long.class)).isEqualTo(midnight);
    }
}
