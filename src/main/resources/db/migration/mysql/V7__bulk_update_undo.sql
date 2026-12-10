ALTER TABLE log_data.update_undo ADD COLUMN row_slot int NOT NULL DEFAULT 0,
    DROP PRIMARY KEY, ADD PRIMARY KEY (actor_id, table_id, row_slot);
