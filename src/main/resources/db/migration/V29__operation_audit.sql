ALTER TABLE audit_events ADD COLUMN account text, ADD COLUMN category text,
 ADD COLUMN target text, ADD COLUMN route text, ADD COLUMN http_status int,
 ADD COLUMN peer text, ADD COLUMN elapsed_ms bigint;
CREATE INDEX audit_request ON audit_events(tenant_id,request_id);
CREATE INDEX audit_history ON audit_events(tenant_id,id DESC);
CREATE INDEX audit_time ON audit_events(tenant_id,created_at);
CREATE TABLE audit_policy (
 tenant_id text PRIMARY KEY REFERENCES tenants(id),
 months int NOT NULL DEFAULT 6 CHECK(months BETWEEN 6 AND 120),
 include_polling boolean NOT NULL DEFAULT false
);
-- No automatic expiry. Guard future maintenance jobs as well as manual DELETE.
CREATE FUNCTION audit_protect() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP = 'TRUNCATE' THEN RAISE EXCEPTION 'Audit truncation prohibited'; END IF;
 IF OLD.created_at + make_interval(months => coalesce(
    (SELECT months FROM audit_policy WHERE tenant_id=OLD.tenant_id),6)) > now() THEN
   RAISE EXCEPTION 'Audit retention period active';
 END IF;
 RETURN OLD;
END $$;
CREATE TRIGGER audit_retention BEFORE DELETE ON audit_events FOR EACH ROW EXECUTE FUNCTION audit_protect();
CREATE TRIGGER audit_no_truncate BEFORE TRUNCATE ON audit_events FOR EACH STATEMENT EXECUTE FUNCTION audit_protect();
