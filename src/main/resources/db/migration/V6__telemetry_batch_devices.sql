-- SPDX-FileCopyrightText: 2026 object not found
-- SPDX-License-Identifier: MIT

CREATE TABLE telemetry_batch_device (
    tenant_id BIGINT NOT NULL,
    station_id BIGINT NOT NULL,
    batch_id CHAR(36) NOT NULL,
    device_code VARCHAR(64) NOT NULL,
    sample_count INT NOT NULL,
    from_ms BIGINT NOT NULL,
    to_ms BIGINT NOT NULL,
    PRIMARY KEY(tenant_id, station_id, batch_id, device_code),
    FOREIGN KEY(tenant_id, station_id) REFERENCES station(tenant_id, id)
);
