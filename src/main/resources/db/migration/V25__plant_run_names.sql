ALTER TABLE plant_runs
  ADD COLUMN display_name varchar(64),
  ADD COLUMN record_revision bigint NOT NULL DEFAULT 1;
