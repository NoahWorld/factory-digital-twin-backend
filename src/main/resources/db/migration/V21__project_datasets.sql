-- Mapping definitions only. Runtime API responses never enter project documents or this table.
CREATE TABLE project_datasets (
  id text PRIMARY KEY,
  tenant_id text NOT NULL,
  project_id text NOT NULL,
  source_id text NOT NULL,
  body jsonb NOT NULL CHECK (body->>'dataSourceId' = source_id),
  revision bigint NOT NULL DEFAULT 1 CHECK (revision > 0),
  updated_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (tenant_id, project_id, source_id)
    REFERENCES data_sources(tenant_id, project_id, id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX project_datasets_name
  ON project_datasets (tenant_id, project_id, lower(body->>'name'));
