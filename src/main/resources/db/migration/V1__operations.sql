CREATE TABLE station (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    name VARCHAR(100) NOT NULL,
    zone VARCHAR(64) NOT NULL,
    power_kw DECIMAL(14,3) NOT NULL,
    capacity_kwh DECIMAL(14,3) NOT NULL,
    UNIQUE(tenant_id, name),
    UNIQUE(tenant_id, id),
    CHECK(power_kw > 0 AND capacity_kwh > 0)
);

CREATE TABLE device (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    station_id BIGINT NOT NULL,
    code VARCHAR(64) NOT NULL,
    name VARCHAR(100) NOT NULL,
    kind VARCHAR(32) NOT NULL,
    UNIQUE(tenant_id, station_id, code),
    UNIQUE(tenant_id, station_id, id),
    FOREIGN KEY(tenant_id, station_id) REFERENCES station(tenant_id, id)
);

CREATE TABLE incident (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    station_id BIGINT NOT NULL,
    device_id BIGINT NOT NULL,
    rule_code VARCHAR(32) NOT NULL,
    reading DOUBLE NOT NULL,
    opened_ms BIGINT NOT NULL,
    recovered_ms BIGINT,
    ack_ms BIGINT,
    ack_by VARCHAR(64),
    note VARCHAR(300),
    active_flag SMALLINT,
    UNIQUE(tenant_id, station_id, device_id, rule_code, active_flag),
    FOREIGN KEY(tenant_id, station_id, device_id) REFERENCES device(tenant_id, station_id, id)
);
CREATE INDEX ix_events ON incident(tenant_id, station_id, opened_ms);

CREATE TABLE activity (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    station_id BIGINT NOT NULL,
    who VARCHAR(64) NOT NULL,
    action_name VARCHAR(64) NOT NULL,
    detail VARCHAR(512) NOT NULL,
    ts BIGINT NOT NULL,
    FOREIGN KEY(tenant_id, station_id) REFERENCES station(tenant_id, id)
);
CREATE INDEX ix_activity ON activity(tenant_id, station_id, id);
