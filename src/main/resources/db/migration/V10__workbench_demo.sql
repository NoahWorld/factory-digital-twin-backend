CREATE TABLE workbench_demo_clients (
  issuer text NOT NULL,
  client_id text NOT NULL,
  tenant_id text NOT NULL UNIQUE,
  user_id text NOT NULL,
  PRIMARY KEY (issuer, client_id),
  FOREIGN KEY (tenant_id,user_id) REFERENCES users(tenant_id,id)
);

ALTER TABLE sessions
  ADD COLUMN workbench_subject text,
  ADD COLUMN workbench_checked_at timestamptz,
  ADD CHECK ((workbench_subject IS NULL) = (workbench_checked_at IS NULL));
