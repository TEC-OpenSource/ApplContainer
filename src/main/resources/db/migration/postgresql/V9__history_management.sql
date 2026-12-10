GRANT SELECT ON "${logs}".audit_log TO app_meta_user;
CREATE INDEX audit_log_operation_id_idx ON "${logs}".audit_log(operation_id,table_id,id)
    WHERE operation_id IS NOT NULL;
