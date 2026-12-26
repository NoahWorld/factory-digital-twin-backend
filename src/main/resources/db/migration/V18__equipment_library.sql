CREATE TABLE equipment_panels (
  id text PRIMARY KEY, tenant_id text NOT NULL REFERENCES tenants(id), name text NOT NULL,
  revision integer NOT NULL DEFAULT 1, items jsonb NOT NULL CHECK (jsonb_typeof(items)='array'),
  updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE(tenant_id,id), UNIQUE(tenant_id,name)
);
CREATE TABLE equipment_products (
  id text PRIMARY KEY, tenant_id text NOT NULL REFERENCES tenants(id), name text NOT NULL,
  revision integer NOT NULL DEFAULT 1, model_id text NOT NULL, panel_id text,
  attributes jsonb NOT NULL CHECK (jsonb_typeof(attributes)='array'),
  updated_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY(tenant_id,panel_id) REFERENCES equipment_panels(tenant_id,id),
  UNIQUE(tenant_id,id), UNIQUE(tenant_id,name)
);
CREATE TABLE equipment_instances (
  tenant_id text NOT NULL, project_id text NOT NULL, asset_id text PRIMARY KEY, product_id text NOT NULL,
  FOREIGN KEY(tenant_id,project_id,asset_id) REFERENCES assets(tenant_id,project_id,id) ON DELETE CASCADE,
  FOREIGN KEY(tenant_id,product_id) REFERENCES equipment_products(tenant_id,id)
);
CREATE INDEX equipment_project ON equipment_instances(tenant_id,project_id);
CREATE INDEX equipment_usage ON equipment_instances(tenant_id,product_id);
