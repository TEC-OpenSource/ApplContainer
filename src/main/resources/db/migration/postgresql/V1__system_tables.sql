CREATE TABLE app_meta.users (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    username varchar(100) NOT NULL UNIQUE,
    password_hash varchar(100) NOT NULL,
    role varchar(10) NOT NULL CHECK (role IN ('ADMIN','USER'))
);
CREATE TABLE app_meta.table_registry (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    schema_name text NOT NULL CHECK (schema_name = 'managed_data'),
    table_name text NOT NULL,
    relation_id bigint NOT NULL,
    UNIQUE (schema_name, table_name)
);
CREATE TABLE app_meta.table_permissions (
    table_id bigint REFERENCES app_meta.table_registry ON DELETE CASCADE,
    user_id bigint REFERENCES app_meta.users ON DELETE CASCADE,
    PRIMARY KEY (table_id, user_id)
);
CREATE TABLE app_meta.row_permissions (
    table_id bigint NOT NULL,
    user_id bigint NOT NULL,
    row_key text NOT NULL,
    PRIMARY KEY (table_id, user_id, row_key),
    FOREIGN KEY (table_id, user_id) REFERENCES app_meta.table_permissions ON DELETE CASCADE
);
CREATE TABLE app_meta.audit_log (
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

GRANT USAGE ON SCHEMA app_meta TO app_meta_user, app_crud, app_ddl;
GRANT SELECT, INSERT ON app_meta.users TO app_meta_user;
GRANT SELECT, INSERT, UPDATE, DELETE ON app_meta.table_registry, app_meta.table_permissions,
    app_meta.row_permissions TO app_meta_user;
GRANT INSERT ON app_meta.audit_log TO app_meta_user, app_crud, app_ddl;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA app_meta TO app_meta_user;
GRANT SELECT, DELETE ON app_meta.row_permissions TO app_crud;

-- Register the physical relation and discard grants belonging to a replaced table.
CREATE FUNCTION app_meta.register_table(p_name text, p_relation bigint) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE registered bigint;
BEGIN
    DELETE FROM app_meta.table_registry WHERE schema_name = 'managed_data'
      AND table_name = p_name AND relation_id <> p_relation;
    INSERT INTO app_meta.table_registry(schema_name, table_name, relation_id)
    VALUES ('managed_data', p_name, p_relation)
    ON CONFLICT (schema_name, table_name) DO UPDATE SET relation_id = EXCLUDED.relation_id
    RETURNING id INTO registered;
    RETURN registered;
END;
$$;
REVOKE ALL ON FUNCTION app_meta.register_table(text,bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION app_meta.register_table(text,bigint) TO app_ddl;
