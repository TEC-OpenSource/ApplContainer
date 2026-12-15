-- Preserve relation OIDs, sequence ownership and foreign keys during the v0.1 upgrade.
ALTER SCHEMA init_table_data RENAME TO "${tables}";
CREATE SCHEMA "${users}" AUTHORIZATION migration_user;
CREATE SCHEMA "${logs}" AUTHORIZATION migration_user;
ALTER TABLE init_system_data.users SET SCHEMA "${users}";
ALTER TABLE init_system_data.audit_log SET SCHEMA "${logs}";
ALTER TABLE init_system_data.table_registry SET SCHEMA "${tables}";
ALTER TABLE init_system_data.table_permissions SET SCHEMA "${tables}";
ALTER TABLE init_system_data.row_permissions SET SCHEMA "${tables}";
-- Preserve legacy assignments even when a view grant is subsequently removed.
ALTER TABLE "${tables}".row_permissions DROP CONSTRAINT row_permissions_table_id_user_id_fkey;
REVOKE ALL ON "${tables}".row_permissions FROM app_user,crud_user;
GRANT SELECT ON "${tables}".row_permissions TO app_user;
ALTER TABLE "${tables}".table_registry DROP CONSTRAINT table_registry_schema_name_check;
UPDATE "${tables}".table_registry SET schema_name='${tables}';
ALTER TABLE "${tables}".table_registry ADD CHECK (schema_name='${tables}'),
    ADD COLUMN public_read boolean NOT NULL DEFAULT false,
    ADD COLUMN metadata_version bigint NOT NULL DEFAULT 1;
ALTER TABLE "${users}".users ADD COLUMN main_admin boolean NOT NULL DEFAULT false,
    ADD COLUMN active boolean NOT NULL DEFAULT true,
    ADD COLUMN external_id text UNIQUE,
    ADD COLUMN updated_at timestamptz NOT NULL DEFAULT current_timestamp,
    ADD CHECK (NOT main_admin OR (role='ADMIN' AND active));
UPDATE "${users}".users SET main_admin=true WHERE id=(SELECT min(id) FROM "${users}".users WHERE role='ADMIN');
CREATE UNIQUE INDEX main_admin_unique ON "${users}".users(main_admin) WHERE main_admin;
CREATE TABLE "${users}".user_attributes (
    user_id bigint REFERENCES "${users}".users ON DELETE CASCADE,
    attribute_key text NOT NULL CHECK (length(attribute_key) BETWEEN 1 AND 128),
    attribute_value text,
    PRIMARY KEY (user_id,attribute_key)
);
CREATE TABLE "${tables}".attribute_mappings (
    table_id bigint REFERENCES "${tables}".table_registry ON DELETE CASCADE,
    attribute_key text NOT NULL, column_name text NOT NULL, active boolean NOT NULL,
    created_at timestamptz NOT NULL DEFAULT current_timestamp,
    updated_at timestamptz NOT NULL DEFAULT current_timestamp,
    PRIMARY KEY (table_id,attribute_key,column_name)
);
CREATE TABLE "${tables}".import_requests (
    table_id bigint REFERENCES "${tables}".table_registry ON DELETE CASCADE,
    request_id uuid NOT NULL, fingerprint text NOT NULL, row_count integer NOT NULL,
    PRIMARY KEY (table_id,request_id)
);
ALTER TABLE "${logs}".audit_log ADD COLUMN request_id uuid, ADD COLUMN actor_role text, ADD COLUMN operation_id uuid;
GRANT USAGE ON SCHEMA "${users}","${logs}" TO app_user;
GRANT USAGE ON SCHEMA "${logs}" TO ddl_user,crud_user;
GRANT UPDATE(role,active,external_id,updated_at) ON "${users}".users TO app_user;
GRANT SELECT,INSERT,UPDATE,DELETE ON "${users}".user_attributes,"${tables}".attribute_mappings TO app_user;
GRANT SELECT,INSERT ON "${tables}".import_requests TO crud_user;
GRANT SELECT ON "${tables}".attribute_mappings,"${tables}".table_registry TO ddl_user;
GRANT UPDATE(active,updated_at) ON "${tables}".attribute_mappings TO ddl_user;
GRANT UPDATE(metadata_version) ON "${tables}".table_registry TO ddl_user;
GRANT USAGE ON SCHEMA "${tables}" TO app_user;
ALTER FUNCTION init_system_data.register_table(text,bigint) SET SCHEMA "${tables}";
CREATE OR REPLACE FUNCTION "${tables}".register_table(p_name text,p_relation bigint) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
DECLARE registered bigint;
BEGIN
    IF p_name IN ('table_registry','table_permissions','row_permissions','attribute_mappings','import_requests')
        OR NOT EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
          WHERE n.nspname='${tables}' AND c.relname=p_name AND c.oid=p_relation
          AND c.relkind='r' AND c.relowner='ddl_user'::regrole) THEN
        RAISE EXCEPTION 'Invalid business table';
    END IF;
    DELETE FROM "${tables}".table_registry WHERE table_name=p_name AND relation_id<>p_relation;
    INSERT INTO "${tables}".table_registry(schema_name,table_name,relation_id)
    VALUES ('${tables}',p_name,p_relation)
    ON CONFLICT (schema_name,table_name) DO UPDATE SET relation_id=excluded.relation_id
    RETURNING id INTO registered;
    RETURN registered;
END;
$$;


CREATE FUNCTION "${users}".lock_policy() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(204126,2);
    RETURN NULL;
END;
$$;
CREATE TRIGGER account_policy BEFORE INSERT OR UPDATE OR DELETE ON "${users}".users
    FOR EACH STATEMENT EXECUTE FUNCTION "${users}".lock_policy();
CREATE TRIGGER attribute_policy BEFORE INSERT OR UPDATE OR DELETE ON "${users}".user_attributes
    FOR EACH STATEMENT EXECUTE FUNCTION "${users}".lock_policy();
CREATE FUNCTION "${users}".protect_main_admin() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.main_admin AND (TG_OP='DELETE' OR NOT NEW.main_admin) THEN
        RAISE EXCEPTION 'Protected administrator';
    END IF;
    IF TG_OP='DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER protect_main_admin BEFORE UPDATE OR DELETE ON "${users}".users
    FOR EACH ROW EXECUTE FUNCTION "${users}".protect_main_admin();
