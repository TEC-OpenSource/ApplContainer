\set ON_ERROR_STOP on
-- Run offline on a verified, migrated database before connecting clients.
\if :{?policy_schema}
\else
\set policy_schema policy_data
\endif
BEGIN;
CREATE TEMP VIEW migrated_registry AS SELECT * FROM :"policy_schema".table_registry;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_temp.migrated_registry r
        WHERE NOT EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname=r.schema_name AND c.relname=r.table_name AND c.relkind='r'
            AND c.relowner='ddl_user'::regrole)) THEN
        RAISE EXCEPTION 'Missing registered relation or unexpected owner';
    END IF;
END;
$$;
UPDATE :"policy_schema".table_registry r SET relation_id=c.oid,metadata_version=metadata_version+1
FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
WHERE n.nspname=r.schema_name AND c.relname=r.table_name;
COMMIT;
