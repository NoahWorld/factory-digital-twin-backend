-- Personal, reusable drafts only. Subtree and monitoring references live in the document.
CREATE TABLE behavior_trees (
  tenant_id text NOT NULL,
  owner_id text NOT NULL,
  -- Empty for named accounts, hashed provider/client/subject for shared workbench accounts.
  owner_scope text NOT NULL DEFAULT '',
  id text NOT NULL,
  revision bigint NOT NULL DEFAULT 1 CHECK (revision > 0),
  document jsonb NOT NULL CHECK (jsonb_typeof(document) = 'object' AND document ? 'id' AND document->>'id' = id),
  updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, owner_id, owner_scope, id),
  FOREIGN KEY (tenant_id, owner_id) REFERENCES users(tenant_id, id) ON DELETE CASCADE
);
