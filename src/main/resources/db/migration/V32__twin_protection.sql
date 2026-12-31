-- Retain old frames until an authorized migration. No duplicated plaintext on protected rows.
ALTER TABLE plant_monitor_samples
  ALTER COLUMN points DROP NOT NULL,
  ADD COLUMN sealed_points bytea,
  ADD COLUMN key_id text,
  ADD CONSTRAINT monitor_payload_exclusive CHECK (
    (points IS NOT NULL AND sealed_points IS NULL AND key_id IS NULL) OR
    (points IS NULL AND sealed_points IS NOT NULL AND octet_length(sealed_points)>28 AND key_id IS NOT NULL)
  );
ALTER TABLE plant_orders
  ADD COLUMN sealed_note bytea,
  ADD COLUMN note_key_id text,
  ADD CONSTRAINT order_note_exclusive CHECK (
    (sealed_note IS NULL AND note_key_id IS NULL) OR
    (note IS NULL AND sealed_note IS NOT NULL AND octet_length(sealed_note)>28 AND note_key_id IS NOT NULL)
  );
INSERT INTO audit_dictionary(action,module,verb,description) VALUES
 ('GET /plant-projects/{}/monitor/protection','仿真监控','查询','查看孪生数据保护状态'),
 ('POST /plant-projects/{}/monitor/protection/migrate','仿真监控','修改','加密存量孪生数据'),
 ('plant.protection.migrate','仿真监控','修改','加密存量孪生数据');
CREATE INDEX monitor_unsealed ON plant_monitor_samples(version_id, captured_at) WHERE points IS NOT NULL;
