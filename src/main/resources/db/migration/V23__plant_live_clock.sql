ALTER TABLE plant_runs
  ADD COLUMN live_speed double precision NOT NULL DEFAULT 1 CHECK (live_speed IN (0.5,1,2,4,8,16,60,240)),
  ADD COLUMN live_paused boolean NOT NULL DEFAULT false,
  ADD COLUMN clock_revision integer NOT NULL DEFAULT 0,
  ADD COLUMN clock_applied integer NOT NULL DEFAULT -1;
