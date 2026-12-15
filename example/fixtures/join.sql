\set ON_ERROR_STOP on
-- Optional JOIN examples for a development database.
BEGIN;
SET LOCAL ROLE ddl_user;
CREATE TABLE IF NOT EXISTS table_data.fixture_join_groups (
    group_code varchar(12) PRIMARY KEY,
    group_label varchar(40) NOT NULL,
    parent_code varchar(12)
);
CREATE TABLE IF NOT EXISTS table_data.fixture_join_rows (
    row_code varchar(12) PRIMARY KEY,
    group_code varchar(12)
);
INSERT INTO table_data.fixture_join_groups(group_code,group_label,parent_code) VALUES
    ('G01','그룹 A',NULL), ('G02','그룹 B','G01'), ('G03','그룹 C','G01')
ON CONFLICT (group_code) DO NOTHING;
INSERT INTO table_data.fixture_join_rows(row_code,group_code) VALUES
    ('R001','G01'), ('R002','G02'), ('R003',NULL)
ON CONFLICT (row_code) DO NOTHING;
GRANT SELECT, INSERT, UPDATE, DELETE ON table_data.fixture_join_rows,table_data.fixture_join_groups TO crud_user;
GRANT SELECT ON table_data.fixture_join_rows,table_data.fixture_join_groups TO query_user;
SELECT policy_data.register_table('fixture_join_rows','table_data.fixture_join_rows'::regclass::oid::bigint),
       policy_data.register_table('fixture_join_groups','table_data.fixture_join_groups'::regclass::oid::bigint);
COMMIT;
