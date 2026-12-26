-- Immutable telemetry frames per imported model. Demo frames never replace measured data.
CREATE TABLE plant_monitor_samples (
  version_id text NOT NULL REFERENCES plant_versions(id) ON DELETE CASCADE,
  source text NOT NULL CHECK (source IN ('monitor','demo')),
  captured_at timestamptz NOT NULL,
  points jsonb NOT NULL CHECK (jsonb_typeof(points)='array' AND jsonb_array_length(points) BETWEEN 1 AND 3000),
  payload_bytes integer NOT NULL CHECK (payload_bytes > 0),
  PRIMARY KEY(version_id,source,captured_at)
);
CREATE INDEX plant_monitor_latest ON plant_monitor_samples(version_id,captured_at DESC);
