-- Existing calculations stay offline. Only explicitly requested jobs publish transient snapshots.
ALTER TABLE plant_runs ADD COLUMN live boolean NOT NULL DEFAULT false;
