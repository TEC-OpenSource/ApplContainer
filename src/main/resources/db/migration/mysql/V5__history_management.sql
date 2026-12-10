GRANT SELECT ON log_data.audit_log TO app_meta_user;
CREATE INDEX audit_log_operation_id_idx ON log_data.audit_log(operation_id,table_id,id);
