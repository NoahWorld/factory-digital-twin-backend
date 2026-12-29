ALTER TABLE plant_panels ADD COLUMN charts jsonb NOT NULL DEFAULT '[]'::jsonb;
UPDATE plant_panels SET charts=jsonb_build_array(jsonb_build_object(
    'type','line','title','','metricId',metric_id,'metricKind',metric_kind
)) WHERE metric_id <> '';
ALTER TABLE plant_panels DROP CONSTRAINT plant_panels_check;
ALTER TABLE plant_panels ADD CONSTRAINT plant_panel_parts CHECK (
    jsonb_typeof(charts)='array' AND jsonb_array_length(charts)<=24 AND
    (animation OR jsonb_array_length(charts)>0)
);
