CREATE TABLE init_system_data.users (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    username varchar(100) NOT NULL UNIQUE,
    password_hash varchar(100) NOT NULL,
    role varchar(10) NOT NULL CHECK (role IN ('ADMIN','USER'))
);
CREATE TABLE init_system_data.table_registry (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    schema_name text NOT NULL CHECK (schema_name = 'init_table_data'),
    table_name text NOT NULL,
    relation_id bigint NOT NULL,
    UNIQUE (schema_name, table_name)
);
CREATE TABLE init_system_data.table_permissions (
    table_id bigint REFERENCES init_system_data.table_registry ON DELETE CASCADE,
    user_id bigint REFERENCES init_system_data.users ON DELETE CASCADE,
    PRIMARY KEY (table_id, user_id)
);
CREATE TABLE init_system_data.row_permissions (
    table_id bigint NOT NULL,
    user_id bigint NOT NULL,
    row_key text NOT NULL,
    PRIMARY KEY (table_id, user_id, row_key),
    FOREIGN KEY (table_id, user_id) REFERENCES init_system_data.table_permissions ON DELETE CASCADE
);
CREATE TABLE init_system_data.audit_log (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    actor_id bigint NOT NULL,
    table_id bigint NOT NULL,
    row_key text,
    operation text NOT NULL,
    before_value text,
    after_value text,
    occurred_at timestamptz NOT NULL DEFAULT current_timestamp,
    result text NOT NULL DEFAULT 'SUCCESS'
);

GRANT USAGE ON SCHEMA init_system_data TO app_user, crud_user, ddl_user;
GRANT SELECT, INSERT ON init_system_data.users TO app_user;
GRANT SELECT, INSERT, UPDATE, DELETE ON init_system_data.table_registry, init_system_data.table_permissions,
    init_system_data.row_permissions TO app_user;
GRANT INSERT ON init_system_data.audit_log TO app_user, crud_user, ddl_user;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA init_system_data TO app_user;
GRANT SELECT, DELETE ON init_system_data.row_permissions TO crud_user;

-- Register the physical relation and discard grants belonging to a replaced table.
CREATE FUNCTION init_system_data.register_table(p_name text, p_relation bigint) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE registered bigint;
BEGIN
    DELETE FROM init_system_data.table_registry WHERE schema_name = 'init_table_data'
      AND table_name = p_name AND relation_id <> p_relation;
    INSERT INTO init_system_data.table_registry(schema_name, table_name, relation_id)
    VALUES ('init_table_data', p_name, p_relation)
    ON CONFLICT (schema_name, table_name) DO UPDATE SET relation_id = EXCLUDED.relation_id
    RETURNING id INTO registered;
    RETURN registered;
END;
$$;
REVOKE ALL ON FUNCTION init_system_data.register_table(text,bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION init_system_data.register_table(text,bigint) TO ddl_user;
