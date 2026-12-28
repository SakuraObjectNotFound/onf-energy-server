-- One immutable declaration per revision. Confirmation and settlement are write-once.
CREATE TABLE market_plan (
    tenant_id BIGINT NOT NULL,
    station_id BIGINT NOT NULL,
    delivery_day DATE NOT NULL,
    revision INT NOT NULL,
    created_at BIGINT NOT NULL,
    created_by VARCHAR(160) NOT NULL,
    confirmed_at BIGINT,
    confirmed_by VARCHAR(160),
    settled_at BIGINT,
    settled_by VARCHAR(160),
    plan_json TEXT NOT NULL,
    settlement_json TEXT,
    PRIMARY KEY (tenant_id, station_id, delivery_day, revision),
    CONSTRAINT fk_market_station FOREIGN KEY (tenant_id, station_id) REFERENCES station(tenant_id, id),
    CONSTRAINT ck_market_revision CHECK (revision > 0),
    CONSTRAINT ck_market_confirmation CHECK (settled_at IS NULL OR confirmed_at IS NOT NULL)
);
