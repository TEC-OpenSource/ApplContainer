ALTER TABLE "${tables}".table_registry
    ADD COLUMN edit_mode text NOT NULL DEFAULT 'ATTRIBUTE' CHECK (edit_mode IN ('ATTRIBUTE','ROW'));

UPDATE "${tables}".table_registry r SET edit_mode='ROW'
WHERE EXISTS (SELECT 1 FROM "${tables}".row_edit_grants g WHERE g.table_id=r.id)
  AND NOT EXISTS (SELECT 1 FROM "${tables}".attribute_mappings m WHERE m.table_id=r.id);
