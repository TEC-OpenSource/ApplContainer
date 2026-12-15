CREATE TABLE log_data.bulk_update_previews (
    actor_id bigint NOT NULL, table_id bigint NOT NULL,
    confirmation char(36) NOT NULL, fingerprint char(64) NOT NULL,
    PRIMARY KEY (actor_id,table_id),
    FOREIGN KEY (actor_id) REFERENCES hr_data.users(id) ON DELETE CASCADE,
    FOREIGN KEY (table_id) REFERENCES policy_data.table_registry(id) ON DELETE CASCADE
);
GRANT SELECT,INSERT,UPDATE,DELETE ON log_data.bulk_update_previews TO crud_user;
