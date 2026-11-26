\set ON_ERROR_STOP on
\getenv db POSTGRES_DB
\getenv meta_password META_PASSWORD
\getenv crud_password CRUD_PASSWORD
\getenv query_password QUERY_PASSWORD
\getenv ddl_password DDL_PASSWORD
\getenv migration_password MIGRATION_PASSWORD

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
ALTER ROLE app_query SET search_path = pg_catalog, managed_data;
COMMIT;
