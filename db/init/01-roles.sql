\set ON_ERROR_STOP on
\getenv db POSTGRES_DB
\getenv meta_password META_PASSWORD
\if :{?meta_password}
\else
\set meta_password `cat /run/appl-private/config/META_PASSWORD`
\endif
\if :{?meta_password}
\else
\set meta_password `cat /run/appl-private/config/META_PASSWORD`
\endif
\getenv crud_password CRUD_PASSWORD
\if :{?crud_password}
\else
\set crud_password `cat /run/appl-private/config/CRUD_PASSWORD`
\endif
\if :{?crud_password}
\else
\set crud_password `cat /run/appl-private/config/CRUD_PASSWORD`
\endif
\getenv query_password QUERY_PASSWORD
\if :{?query_password}
\else
\set query_password `cat /run/appl-private/config/QUERY_PASSWORD`
\endif
\if :{?query_password}
\else
\set query_password `cat /run/appl-private/config/QUERY_PASSWORD`
\endif
\getenv ddl_password DDL_PASSWORD
\if :{?ddl_password}
\else
\set ddl_password `cat /run/appl-private/config/DDL_PASSWORD`
\endif
\if :{?ddl_password}
\else
\set ddl_password `cat /run/appl-private/config/DDL_PASSWORD`
\endif
\getenv migration_password MIGRATION_PASSWORD
\if :{?migration_password}
\else
\set migration_password `cat /run/appl-private/config/MIGRATION_PASSWORD`
\endif
\if :{?migration_password}
\else
\set migration_password `cat /run/appl-private/config/MIGRATION_PASSWORD`
\endif

BEGIN;
CREATE ROLE app_meta_user LOGIN PASSWORD :'meta_password';
CREATE ROLE app_crud LOGIN PASSWORD :'crud_password';
CREATE ROLE app_query LOGIN PASSWORD :'query_password';
CREATE ROLE app_ddl LOGIN PASSWORD :'ddl_password';
CREATE ROLE app_migration LOGIN PASSWORD :'migration_password';

REVOKE ALL ON DATABASE :"db" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"db" TO app_meta_user, app_crud, app_query, app_ddl, app_migration;
REVOKE ALL ON SCHEMA public FROM PUBLIC;

CREATE SCHEMA app_meta AUTHORIZATION app_migration;
CREATE SCHEMA managed_data AUTHORIZATION app_ddl;
GRANT USAGE ON SCHEMA app_meta TO app_meta_user, app_crud, app_ddl;
GRANT USAGE ON SCHEMA managed_data TO app_crud, app_query;
ALTER DEFAULT PRIVILEGES FOR ROLE app_ddl IN SCHEMA managed_data
    GRANT USAGE ON SEQUENCES TO app_crud;

ALTER ROLE app_query SET default_transaction_read_only = on;
ALTER ROLE app_query SET search_path = pg_catalog;
GRANT CREATE ON DATABASE :"db" TO app_migration;
GRANT app_ddl TO app_migration;
COMMIT;
\set ON_ERROR_STOP on
\getenv backup_password BACKUP_PASSWORD
\if :{?backup_password}
\else
\set backup_password `cat /run/appl-private/config/BACKUP_PASSWORD`
\endif
\if :{?backup_password}
\else
\set backup_password `cat /run/appl-private/config/BACKUP_PASSWORD`
\endif
\getenv db POSTGRES_DB
BEGIN;
SELECT format('CREATE ROLE app_backup LOGIN PASSWORD %L', :'backup_password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='app_backup') \gexec
GRANT CONNECT ON DATABASE :"db" TO app_backup;
ALTER ROLE app_backup SET default_transaction_read_only=on;
COMMIT;
