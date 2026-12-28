-- No payload copy or queue backfill. Existing and new rows use the same expression.
ALTER TABLE telemetry_sample ADD COLUMN has_payload SMALLINT GENERATED ALWAYS AS
    (CASE WHEN payload IS NULL THEN 0 ELSE 1 END);
CREATE INDEX ix_history ON telemetry_sample (tenant_id, station_id, device_id, has_payload, sample_ms);
CREATE INDEX ix_expiry ON telemetry_sample (tenant_id, has_payload, sample_ms);
