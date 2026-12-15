-- Keep object IDs, grants, foreign keys and attached triggers intact.
CREATE SCHEMA "${policies}" AUTHORIZATION migration_user;
GRANT USAGE ON SCHEMA "${policies}" TO app_user, crud_user, ddl_user;

ALTER TABLE "${tables}".table_registry SET SCHEMA "${policies}";
ALTER TABLE "${tables}".table_permissions SET SCHEMA "${policies}";
ALTER TABLE "${tables}".row_permissions SET SCHEMA "${policies}";
ALTER TABLE "${tables}".attribute_mappings SET SCHEMA "${policies}";
ALTER TABLE "${tables}".import_requests SET SCHEMA "${policies}";
ALTER TABLE "${tables}".row_edit_grants SET SCHEMA "${policies}";
ALTER FUNCTION "${tables}".register_table(text,bigint) SET SCHEMA "${policies}";
ALTER FUNCTION "${tables}".clear_row_grants() SET SCHEMA "${policies}";
ALTER FUNCTION "${tables}".attach_row_grant_triggers(regclass) SET SCHEMA "${policies}";

-- PL/pgSQL resolves the qualified references in these bodies when called.
CREATE OR REPLACE FUNCTION "${policies}".register_table(p_name text,p_relation bigint) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
DECLARE registered bigint;
BEGIN
    IF p_name IN ('table_registry','table_permissions','row_permissions','attribute_mappings','import_requests')
        OR NOT EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
          WHERE n.nspname='${tables}' AND c.relname=p_name AND c.oid=p_relation
          AND c.relkind='r' AND c.relowner='ddl_user'::regrole) THEN
        RAISE EXCEPTION 'Invalid business table';
    END IF;
    DELETE FROM "${policies}".table_registry WHERE table_name=p_name AND relation_id<>p_relation;
    INSERT INTO "${policies}".table_registry(schema_name,table_name,relation_id)
    VALUES ('${tables}',p_name,p_relation)
    ON CONFLICT (schema_name,table_name) DO UPDATE SET relation_id=excluded.relation_id
    RETURNING id INTO registered;
    RETURN registered;
END;
$$;

-- Remove assignments in the same transaction even for writes made outside the application.
CREATE OR REPLACE FUNCTION "${policies}".clear_row_grants() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog SET timezone='UTC' AS $$
DECLARE target bigint;
BEGIN
    SELECT id INTO target FROM "${policies}".table_registry WHERE relation_id=TG_RELID::bigint
        AND schema_name=TG_TABLE_SCHEMA AND table_name=TG_TABLE_NAME;
    IF TG_OP='TRUNCATE' THEN
        DELETE FROM "${policies}".row_edit_grants WHERE table_id=target;
    ELSIF TG_OP='DELETE' THEN
        DELETE FROM "${policies}".row_edit_grants WHERE table_id=target AND db_key=(to_jsonb(OLD)->key_name);
    ELSE
        DELETE FROM "${policies}".row_edit_grants WHERE table_id=target AND db_key=(to_jsonb(OLD)->key_name)
            AND db_key IS DISTINCT FROM (to_jsonb(NEW)->key_name);
    END IF;
    RETURN NULL;
END;
$$;
REVOKE ALL ON FUNCTION "${policies}".clear_row_grants() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION "${policies}".clear_row_grants() TO ddl_user;

CREATE OR REPLACE FUNCTION "${policies}".attach_row_grant_triggers(target regclass) RETURNS void
LANGUAGE plpgsql SET search_path=pg_catalog AS $$
DECLARE item record;
BEGIN
    FOR item IN SELECT * FROM (VALUES
        ('appl_row_grants_change','DELETE OR UPDATE','ROW'),
        ('appl_row_grants_reset','TRUNCATE','STATEMENT')) AS hooks(name,events,scope)
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid=target AND tgname=item.name
                AND tgfoid='"${policies}".clear_row_grants()'::regprocedure AND tgenabled IN ('O','A')) THEN
            EXECUTE format('CREATE TRIGGER %I AFTER %s ON %s FOR EACH %s EXECUTE FUNCTION "${policies}".clear_row_grants()',
                item.name,item.events,target,item.scope);
        END IF;
    END LOOP;
END;
$$;
REVOKE ALL ON FUNCTION "${policies}".attach_row_grant_triggers(regclass) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION "${policies}".attach_row_grant_triggers(regclass) TO ddl_user;
