\set ON_ERROR_STOP on
\getenv backup_password BACKUP_PASSWORD
\getenv db POSTGRES_DB
BEGIN;
SELECT format('CREATE ROLE app_backup LOGIN PASSWORD %L', :'backup_password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='app_backup') \gexec
GRANT CONNECT ON DATABASE :"db" TO app_backup;
ALTER ROLE app_backup SET default_transaction_read_only=on;
COMMIT;
