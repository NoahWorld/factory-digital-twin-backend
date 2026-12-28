-- Existing completed runs retain their permanent history.
ALTER TABLE plant_runs ADD COLUMN draft_until timestamptz
  CHECK (draft_until IS NULL OR status='ready');
CREATE INDEX plant_result_expiry ON plant_runs(draft_until) WHERE draft_until IS NOT NULL;
