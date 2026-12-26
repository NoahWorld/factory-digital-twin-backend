-- Older demo frames may have no operator information.
ALTER TABLE plant_monitor_samples ADD COLUMN captured_by text;
ALTER TABLE plant_monitor_samples ADD COLUMN received_at timestamptz;
