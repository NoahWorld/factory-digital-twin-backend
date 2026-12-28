-- Personal snapshots, isolated even for shared workbench logins.
CREATE TABLE project_templates (
  tenant_id text NOT NULL,
  owner_id text NOT NULL,
  owner_scope text NOT NULL DEFAULT '',
  id text PRIMARY KEY,
  name text NOT NULL,
  project_type text NOT NULL CHECK (project_type IN ('2d','3d')),
  revision bigint NOT NULL DEFAULT 1 CHECK (revision > 0),
  archive jsonb NOT NULL CHECK (jsonb_typeof(archive) = 'object' AND archive->>'projectType' = project_type),
  updated_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (tenant_id,owner_id) REFERENCES users(tenant_id,id) ON DELETE CASCADE
);
CREATE INDEX project_templates_list ON project_templates(tenant_id,owner_id,owner_scope,updated_at DESC);
ALTER TABLE data_sources ADD COLUMN needs_review boolean NOT NULL DEFAULT false;
