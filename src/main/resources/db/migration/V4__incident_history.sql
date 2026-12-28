-- A late sample is evidence only. Keep actual recoveries distinct from the watermark.
ALTER TABLE incident ADD COLUMN detected_through_ms BIGINT;
ALTER TABLE incident ADD COLUMN historical BOOLEAN NOT NULL DEFAULT FALSE;
