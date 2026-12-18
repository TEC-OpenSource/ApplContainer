\set ON_ERROR_STOP on
\getenv db POSTGRES_DB
\getenv app_password APP_PASSWORD
\if :{?app_password}
\else
\set app_password `cat /run/appl-private/config/APP_PASSWORD`
\endif
\if :{?app_password}
\else
\set app_password `cat /run/appl-private/config/APP_PASSWORD`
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
CREATE ROLE app_user LOGIN PASSWORD :'app_password';
CREATE ROLE crud_user LOGIN PASSWORD :'crud_password';
CREATE ROLE query_user LOGIN PASSWORD :'query_password';
CREATE ROLE ddl_user LOGIN PASSWORD :'ddl_password';
CREATE ROLE migration_user LOGIN PASSWORD :'migration_password';

REVOKE ALL ON DATABASE :"db" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"db" TO app_user, crud_user, query_user, ddl_user, migration_user;
REVOKE ALL ON SCHEMA public FROM PUBLIC;

CREATE SCHEMA init_system_data AUTHORIZATION migration_user;
CREATE SCHEMA init_table_data AUTHORIZATION ddl_user;
GRANT USAGE ON SCHEMA init_system_data TO app_user, crud_user, ddl_user;
GRANT USAGE ON SCHEMA init_table_data TO crud_user, query_user;
ALTER DEFAULT PRIVILEGES FOR ROLE ddl_user IN SCHEMA init_table_data
    GRANT USAGE ON SEQUENCES TO crud_user;

ALTER DEFAULT PRIVILEGES FOR ROLE ddl_user IN SCHEMA init_table_data
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO crud_user;
ALTER DEFAULT PRIVILEGES FOR ROLE ddl_user IN SCHEMA init_table_data
    GRANT SELECT ON TABLES TO query_user;
ALTER ROLE query_user SET default_transaction_read_only = on;
ALTER ROLE query_user SET search_path = pg_catalog;
GRANT CREATE ON DATABASE :"db" TO migration_user;
GRANT ddl_user TO migration_user;
COMMIT;
