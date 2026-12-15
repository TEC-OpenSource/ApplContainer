-- Keep pre-existing records under DBA ownership, with no application write access.
DO $$
BEGIN
    IF to_regclass('"${logs}".table_backups') IS NOT NULL THEN
        REVOKE ALL ON "${logs}".table_backups,"${logs}".table_backup_rows FROM ddl_user;
        IF NOT EXISTS (SELECT FROM "${logs}".table_backups) THEN
            DROP TABLE "${logs}".table_backup_rows, "${logs}".table_backups;
        END IF;
    END IF;
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='app_backup') THEN
        ALTER DEFAULT PRIVILEGES FOR ROLE ddl_user IN SCHEMA "${tables}" REVOKE SELECT ON TABLES FROM app_backup;
        ALTER DEFAULT PRIVILEGES FOR ROLE ddl_user IN SCHEMA "${tables}" REVOKE SELECT ON SEQUENCES FROM app_backup;
        ALTER DEFAULT PRIVILEGES FOR ROLE migration_user REVOKE SELECT ON TABLES FROM app_backup;
        ALTER DEFAULT PRIVILEGES FOR ROLE migration_user REVOKE SELECT ON SEQUENCES FROM app_backup;
        REVOKE SELECT ON ALL TABLES IN SCHEMA "${tables}","${users}","${logs}" FROM app_backup;
        REVOKE SELECT ON ALL SEQUENCES IN SCHEMA "${tables}","${users}","${logs}" FROM app_backup;
        REVOKE USAGE ON SCHEMA "${tables}","${users}","${logs}" FROM app_backup;
    END IF;
END;
$$;
