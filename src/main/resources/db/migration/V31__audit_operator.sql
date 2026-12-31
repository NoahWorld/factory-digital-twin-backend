-- Only new events have an authenticated display-name snapshot. Never rewrite past evidence.
ALTER TABLE audit_events ADD COLUMN operator_name text;
