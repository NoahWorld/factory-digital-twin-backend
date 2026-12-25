-- Bind rendering choices to the import version, never to a particular simulation or later upload.
CREATE TABLE plant_version_bindings (
    version_id text PRIMARY KEY REFERENCES plant_versions(id) ON DELETE CASCADE,
    revision bigint NOT NULL CHECK (revision > 0),
    bindings jsonb NOT NULL CHECK (jsonb_typeof(bindings)='array' AND jsonb_array_length(bindings) <= 128),
    updated_at timestamptz NOT NULL DEFAULT now()
);
