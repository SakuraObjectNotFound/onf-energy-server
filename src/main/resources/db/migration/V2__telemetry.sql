-- Local mode retains payloads. In TDengine mode payloads are cleared only after acknowledgement.
CREATE TABLE telemetry_sample (
    tenant_id BIGINT NOT NULL,
    station_id BIGINT NOT NULL,
    device_id BIGINT NOT NULL,
    sample_ms BIGINT NOT NULL,
    fingerprint BINARY(32) NOT NULL,
    payload TEXT,
    next_attempt_ms BIGINT,
    attempts INT NOT NULL DEFAULT 0,
    PRIMARY KEY (tenant_id, station_id, device_id, sample_ms),
    FOREIGN KEY (tenant_id, station_id, device_id) REFERENCES device(tenant_id, station_id, id)
);
CREATE INDEX ix_telemetry_due ON telemetry_sample (next_attempt_ms);
CREATE INDEX ix_telemetry_retention ON telemetry_sample (sample_ms);

CREATE TABLE telemetry_latest (
    tenant_id BIGINT NOT NULL,
    station_id BIGINT NOT NULL,
    device_id BIGINT NOT NULL,
    sample_ms BIGINT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (tenant_id, station_id, device_id),
    FOREIGN KEY (tenant_id, station_id, device_id) REFERENCES device(tenant_id, station_id, id)
);
