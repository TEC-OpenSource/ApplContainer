\set ON_ERROR_STOP on
-- Optional JOIN examples for a development database.
BEGIN;
SET LOCAL ROLE app_ddl;
CREATE TABLE IF NOT EXISTS table_data.fixture_join_teams (
    team_code varchar(12) PRIMARY KEY,
    team_name varchar(40) NOT NULL,
    parent_code varchar(12)
);
CREATE TABLE IF NOT EXISTS table_data.fixture_join_assets (
    asset_code varchar(12) PRIMARY KEY,
    team_code varchar(12)
);
INSERT INTO table_data.fixture_join_teams(team_code,team_name,parent_code) VALUES
    ('OPS','운영팀',NULL), ('DB','DB팀','OPS'), ('QA','검증팀','OPS')
ON CONFLICT (team_code) DO NOTHING;
INSERT INTO table_data.fixture_join_assets(asset_code,team_code) VALUES
    ('LAB-A','OPS'), ('LAB-B','DB'), ('LAB-C',NULL)
ON CONFLICT (asset_code) DO NOTHING;
GRANT SELECT, INSERT, UPDATE, DELETE ON table_data.fixture_join_assets,table_data.fixture_join_teams TO app_crud;
GRANT SELECT ON table_data.fixture_join_assets,table_data.fixture_join_teams TO app_query;
SELECT table_data.register_table('fixture_join_assets','table_data.fixture_join_assets'::regclass::oid::bigint),
       table_data.register_table('fixture_join_teams','table_data.fixture_join_teams'::regclass::oid::bigint);
COMMIT;
