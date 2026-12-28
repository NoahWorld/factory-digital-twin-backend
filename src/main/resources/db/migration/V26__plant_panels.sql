CREATE TABLE plant_panels (
    id text PRIMARY KEY,
    run_id text NOT NULL REFERENCES plant_runs(id) ON DELETE CASCADE,
    name text NOT NULL,
    frame_id text NOT NULL,
    animation boolean NOT NULL,
    metric_id text NOT NULL,
    metric_kind text NOT NULL CHECK(metric_kind IN ('count','display','variable','')),
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK (animation OR metric_id <> '')
);
CREATE INDEX plant_panels_run ON plant_panels(run_id);
