\set ON_ERROR_STOP on
\getenv db POSTGRES_DB
BEGIN;
GRANT CREATE ON DATABASE :"db" TO app_migration;
GRANT app_ddl TO app_migration;
COMMIT;
