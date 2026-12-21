CREATE TABLE fixture_join_groups (
    group_code VARCHAR(12) PRIMARY KEY,
    group_label VARCHAR(40) NOT NULL,
    parent_code VARCHAR(12)
);
