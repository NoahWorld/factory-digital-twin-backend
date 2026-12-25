-- A line belongs to one authorized 3D project. Each version is its own immutable source/job.
CREATE TABLE plant_lines (
    id text PRIMARY KEY,
    tenant_id text NOT NULL,
    project_id text NOT NULL,
    name text NOT NULL,
    FOREIGN KEY (tenant_id,project_id) REFERENCES projects(tenant_id,id) ON DELETE CASCADE
);
CREATE INDEX plant_lines_by_project ON plant_lines(tenant_id,project_id);

CREATE TABLE plant_versions (
    id text PRIMARY KEY,
    line_id text NOT NULL REFERENCES plant_lines(id) ON DELETE CASCADE,
    version integer NOT NULL CHECK (version > 0),
    filename text NOT NULL,
    object_key text NOT NULL UNIQUE,
    source_bytes bigint NOT NULL CHECK (source_bytes > 0),
    status text NOT NULL DEFAULT 'queued' CHECK (status IN ('queued','processing','ready','failed')),
    stage text NOT NULL DEFAULT 'queued',
    message text NOT NULL DEFAULT '等待 Plant 解析节点领取任务',
    frames jsonb,
    attempts integer NOT NULL DEFAULT 0,
    lease_owner text,
    lease_until timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (line_id,version),
    CHECK ((status='processing') = (lease_owner IS NOT NULL AND lease_until IS NOT NULL)),
    CHECK ((status='ready') = (frames IS NOT NULL))
);
CREATE INDEX plant_version_queue ON plant_versions(status,created_at);
CREATE UNIQUE INDEX plant_active_version ON plant_versions(line_id) WHERE status IN ('queued','processing');

-- Staged frame payloads are visible to the browser only once the whole manifest commits.
CREATE TABLE plant_frame_models (
    version_id text NOT NULL REFERENCES plant_versions(id) ON DELETE CASCADE,
    frame_id text NOT NULL,
    object_key text NOT NULL UNIQUE,
    model_bytes bigint NOT NULL CHECK (model_bytes > 0),
    PRIMARY KEY (version_id,frame_id)
);

-- S3 is not transactional. Register writes before PUT, clear the marker only when
-- their owner row commits, and enqueue deletion in the same transaction as its owner.
CREATE TABLE plant_object_cleanup (
    object_key text PRIMARY KEY,
    not_before timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX plant_cleanup_pending ON plant_object_cleanup(not_before);

CREATE FUNCTION enqueue_plant_object_cleanup() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO plant_object_cleanup(object_key) VALUES (OLD.object_key) ON CONFLICT DO NOTHING;
    RETURN OLD;
END;
$$;
CREATE TRIGGER plant_source_cleanup AFTER DELETE ON plant_versions
    FOR EACH ROW EXECUTE FUNCTION enqueue_plant_object_cleanup();
CREATE TRIGGER plant_model_cleanup AFTER DELETE ON plant_frame_models
    FOR EACH ROW EXECUTE FUNCTION enqueue_plant_object_cleanup();