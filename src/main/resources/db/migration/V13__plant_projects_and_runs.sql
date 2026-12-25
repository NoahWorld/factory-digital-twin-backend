-- Preserve V12 uploads, versions and model keys, but split their authorization from scene projects.
ALTER TABLE plant_lines RENAME TO plant_projects;
ALTER TABLE plant_projects ADD CONSTRAINT plant_projects_tenant_fk FOREIGN KEY(tenant_id) REFERENCES tenants(id);
ALTER TABLE plant_projects ADD CONSTRAINT plant_projects_tenant_id UNIQUE(tenant_id,id);
CREATE TABLE plant_project_members (
    tenant_id text NOT NULL, project_id text NOT NULL, user_id text NOT NULL,
    role text NOT NULL CHECK(role IN ('owner','editor','viewer')),
    PRIMARY KEY (tenant_id,project_id,user_id),
    FOREIGN KEY(tenant_id,project_id) REFERENCES plant_projects(tenant_id,id) ON DELETE CASCADE,
    FOREIGN KEY(tenant_id,user_id) REFERENCES users(tenant_id,id) ON DELETE CASCADE
);
INSERT INTO plant_project_members(tenant_id, project_id, user_id, role)
SELECT p.tenant_id,p.id,m.user_id,m.role FROM plant_projects p
JOIN project_members m ON m.tenant_id=p.tenant_id AND m.project_id=p.project_id;

-- The source project can now be deleted without deleting imported SPP projects.
ALTER TABLE plant_projects DROP COLUMN project_id;
ALTER TABLE plant_versions RENAME COLUMN line_id TO project_id;

-- The source, metadata and model belong to the immutable version, never the latest draft.
CREATE TABLE plant_runs (
    id text PRIMARY KEY,
    version_id text NOT NULL REFERENCES plant_versions(id) ON DELETE CASCADE,
    frame_id text NOT NULL,
    seconds integer NOT NULL CHECK(seconds BETWEEN 1 AND 86400),
    changes jsonb NOT NULL CHECK(jsonb_typeof(changes)='array'),
    status text NOT NULL DEFAULT 'queued' CHECK(status IN ('queued','processing','ready','failed')),
    stage text NOT NULL DEFAULT 'queued',
    message text NOT NULL DEFAULT '等待 Plant 计算节点领取任务',
    attempts integer NOT NULL DEFAULT 0,
    lease_owner text,
    lease_until timestamptz,
    result jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((status='processing') = (lease_owner IS NOT NULL AND lease_until IS NOT NULL)),
    CHECK ((status='ready') = (result IS NOT NULL))
);
CREATE INDEX plant_run_queue ON plant_runs(status,created_at);
CREATE INDEX plant_run_history ON plant_runs(version_id,created_at DESC);
