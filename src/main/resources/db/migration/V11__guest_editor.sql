ALTER TABLE users
  DROP CONSTRAINT users_role_check,
  ADD CONSTRAINT users_role_check CHECK (role IN ('platform_admin', 'delivery_manager', 'viewer', 'guest_editor'));
