\set ON_ERROR_STOP on
\getenv db POSTGRES_DB
BEGIN;
GRANT CREATE ON DATABASE :"db" TO migration_user;
GRANT ddl_user TO migration_user;
-- Only fingerprints of the previous distribution may be translated. Flyway
-- subsequently validates every migration, including the new fingerprints.
\if :{?log_schema}
\else
\set log_schema log_data
\endif
SELECT to_regclass(format('%I.flyway_schema_history', :'log_schema')) IS NOT NULL AS has_history \gset
\if :has_history
UPDATE :"log_schema".flyway_schema_history h SET checksum=v.current_checksum
FROM (VALUES
    ('3','V3__users_and_policies.sql',539655823,-1795711613),
    ('4','V4__row_edit_grants.sql',2034664085,-300501812),
    ('5','V5__user_attribute_columns.sql',-1398075847,445148843)
) AS v(version,script,previous_checksum,current_checksum)
WHERE h.success AND h.type='SQL' AND h.version=v.version AND h.script=v.script
  AND h.checksum=v.previous_checksum;
\endif
-- This account belonged to the former DB service on dedicated installations.
SELECT 'ALTER ROLE app_backup NOLOGIN' WHERE EXISTS
    (SELECT 1 FROM pg_roles WHERE rolname='app_backup' AND rolcanlogin) \gexec
COMMIT;
