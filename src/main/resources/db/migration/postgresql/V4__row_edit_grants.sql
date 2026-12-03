-- New explicit grants are independent of the archived v0.1 row_permissions.
CREATE TABLE "${tables}".row_edit_grants (
    table_id bigint REFERENCES "${tables}".table_registry ON DELETE CASCADE,
    user_id bigint REFERENCES "${users}".users ON DELETE CASCADE,
    key_type text NOT NULL,
    key_name text NOT NULL,
    key_value text NOT NULL,
    db_key jsonb NOT NULL,
    PRIMARY KEY (table_id,user_id,key_type,key_value)
);
GRANT SELECT ON "${tables}".row_edit_grants TO app_meta_user,app_backup;
GRANT SELECT, INSERT, DELETE ON "${tables}".row_edit_grants TO app_ddl;

-- Remove assignments in the same transaction even for writes made outside the application.
CREATE FUNCTION "${tables}".clear_row_grants() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog SET timezone='UTC' AS $$
DECLARE target bigint;
BEGIN
    SELECT id INTO target FROM "${tables}".table_registry WHERE relation_id=TG_RELID::bigint
        AND schema_name=TG_TABLE_SCHEMA AND table_name=TG_TABLE_NAME;
    IF TG_OP='TRUNCATE' THEN
        DELETE FROM "${tables}".row_edit_grants WHERE table_id=target;
    ELSIF TG_OP='DELETE' THEN
        DELETE FROM "${tables}".row_edit_grants WHERE table_id=target AND db_key=(to_jsonb(OLD)->key_name);
    ELSE
        DELETE FROM "${tables}".row_edit_grants WHERE table_id=target AND db_key=(to_jsonb(OLD)->key_name)
            AND db_key IS DISTINCT FROM (to_jsonb(NEW)->key_name);
    END IF;
    RETURN NULL;
END;
$$;
REVOKE ALL ON FUNCTION "${tables}".clear_row_grants() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION "${tables}".clear_row_grants() TO app_ddl;

CREATE FUNCTION "${tables}".attach_row_grant_triggers(target regclass) RETURNS void
LANGUAGE plpgsql SET search_path=pg_catalog AS $$
DECLARE item record;
BEGIN
    FOR item IN SELECT * FROM (VALUES
        ('appl_row_grants_change','DELETE OR UPDATE','ROW'),
        ('appl_row_grants_reset','TRUNCATE','STATEMENT')) AS hooks(name,events,scope)
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid=target AND tgname=item.name
                AND tgfoid='"${tables}".clear_row_grants()'::regprocedure AND tgenabled IN ('O','A')) THEN
            EXECUTE format('CREATE TRIGGER %I AFTER %s ON %s FOR EACH %s EXECUTE FUNCTION "${tables}".clear_row_grants()',
                item.name,item.events,target,item.scope);
        END IF;
    END LOOP;
END;
$$;
REVOKE ALL ON FUNCTION "${tables}".attach_row_grant_triggers(regclass) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION "${tables}".attach_row_grant_triggers(regclass) TO app_ddl;
