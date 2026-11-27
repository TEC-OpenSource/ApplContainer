\set ON_ERROR_STOP on
-- Run offline after restoring the whole trusted database into an empty cluster.
\if :{?table_schema}
\else
\set table_schema table_data
\endif
BEGIN;
CREATE TEMP VIEW restore_registry AS SELECT * FROM :"table_schema".table_registry;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_temp.restore_registry r
        WHERE NOT EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname=r.schema_name AND c.relname=r.table_name AND c.relkind='r'
            AND c.relowner='app_ddl'::regrole)) THEN
        RAISE EXCEPTION 'Missing registered relation or unexpected owner';
    END IF;
END;
$$;
UPDATE :"table_schema".table_registry r SET relation_id=c.oid,metadata_version=metadata_version+1
FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
WHERE n.nspname=r.schema_name AND c.relname=r.table_name;
COMMIT;
