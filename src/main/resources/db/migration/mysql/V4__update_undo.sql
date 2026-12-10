CREATE TABLE log_data.update_undo (
    actor_id bigint NOT NULL, table_id bigint NOT NULL, operation_id char(36) NOT NULL,
    fingerprint char(64) NOT NULL, row_stamp char(64) NOT NULL,
    PRIMARY KEY (actor_id,table_id), INDEX (table_id,row_stamp),
    FOREIGN KEY (actor_id) REFERENCES hr_data.users(id) ON DELETE CASCADE,
    FOREIGN KEY (table_id) REFERENCES app_policy.table_registry(id) ON DELETE CASCADE
);
GRANT SELECT,INSERT,UPDATE,DELETE ON log_data.update_undo TO app_crud;
GRANT SELECT(table_id,row_stamp),DELETE ON log_data.update_undo TO app_ddl;
