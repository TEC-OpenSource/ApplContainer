CREATE TABLE "${logs}".update_undo (
    actor_id bigint REFERENCES "${users}".users ON DELETE CASCADE,
    table_id bigint REFERENCES "${tables}".table_registry ON DELETE CASCADE,
    operation_id uuid NOT NULL, fingerprint char(64) NOT NULL, row_stamp text NOT NULL,
    PRIMARY KEY (actor_id, table_id)
);
GRANT SELECT,INSERT,UPDATE,DELETE ON "${logs}".update_undo TO crud_user;
