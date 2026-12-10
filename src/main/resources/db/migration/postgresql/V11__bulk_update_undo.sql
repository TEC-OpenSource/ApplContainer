ALTER TABLE "${logs}".update_undo ADD COLUMN row_slot integer NOT NULL DEFAULT 0;
ALTER TABLE "${logs}".update_undo DROP CONSTRAINT update_undo_pkey,
    ADD PRIMARY KEY (actor_id, table_id, row_slot);
