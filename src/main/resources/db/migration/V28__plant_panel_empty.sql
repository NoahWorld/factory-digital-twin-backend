-- A named panel can be created before any components are added.
ALTER TABLE plant_panels DROP CONSTRAINT plant_panel_parts;
ALTER TABLE plant_panels ADD CONSTRAINT plant_panel_parts CHECK (
    jsonb_typeof(charts)='array' AND jsonb_array_length(charts)<=24
);
