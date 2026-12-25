-- Each order stores the exact trial inputs and just one explicitly selected
-- outlet. Changing or deleting a target never alters its simulation records.
CREATE TABLE plant_orders (
    id text PRIMARY KEY,
    version_id text NOT NULL REFERENCES plant_versions(id) ON DELETE CASCADE,
    number text NOT NULL CHECK (char_length(number) BETWEEN 1 AND 64),
    quantity integer NOT NULL CHECK (quantity BETWEEN 1 AND 1000000000),
    due_at timestamptz,
    plan_name text NOT NULL CHECK (char_length(plan_name) BETWEEN 1 AND 64),
    frame_id text NOT NULL,
    seconds integer NOT NULL CHECK (seconds BETWEEN 1 AND 86400),
    changes jsonb NOT NULL CHECK (jsonb_typeof(changes)='array' AND jsonb_array_length(changes)<=500),
    outlet_frame text NOT NULL,
    outlet_object text NOT NULL,
    note text CHECK (char_length(note)<=500),
    revision bigint NOT NULL DEFAULT 1 CHECK (revision>0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(version_id,number)
);
CREATE INDEX plant_order_runs ON plant_runs(version_id,frame_id,seconds,created_at DESC,id DESC);

-- A successful scan with no candidates differs from a version imported before scanning.
ALTER TABLE plant_versions
    ADD COLUMN order_sources jsonb NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN order_sources_scanned boolean NOT NULL DEFAULT false;
