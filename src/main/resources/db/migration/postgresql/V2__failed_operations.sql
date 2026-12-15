-- A CREATE failure can occur before a registry ID exists.
ALTER TABLE init_system_data.audit_log ALTER COLUMN table_id DROP NOT NULL;
ALTER TABLE init_system_data.audit_log ADD COLUMN target_name text;
