-- A CREATE failure can occur before a registry ID exists.
ALTER TABLE app_meta.audit_log ALTER COLUMN table_id DROP NOT NULL;
ALTER TABLE app_meta.audit_log ADD COLUMN target_name text;
