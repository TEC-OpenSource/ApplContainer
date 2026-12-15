CREATE TABLE "${logs}".bulk_update_previews (
    actor_id bigint REFERENCES "${users}".users ON DELETE CASCADE,
    table_id bigint REFERENCES "${tables}".table_registry ON DELETE CASCADE,
    confirmation uuid NOT NULL, fingerprint char(64) NOT NULL,
    PRIMARY KEY (actor_id,table_id)
);
GRANT SELECT,INSERT,UPDATE,DELETE ON "${logs}".bulk_update_previews TO crud_user;
