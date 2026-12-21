package dev.applcontainer.schema;

import static dev.applcontainer.schema.TableDefinition.*;

import java.util.*;

public class AlterParser extends CreateParser {
    public AlterParser(String sql) {
        this(sql, false);
    }

    public AlterParser(String sql, boolean mysql) {
        super(sql, mysql);
    }

    public Change change(String schema) {
        expect("ALTER");
        expect("TABLE");
        String table = table(schema), column = null, target = null, value = null;
        boolean required = false, hasDefault = false;
        Action action;
        DataTypeDefinition type = null;
        var columns = new ArrayList<String>();
        if (take("ADD")) {
            if (at("CONSTRAINT") || at("PRIMARY") || at("UNIQUE")) {
                return addKey(table, null);
            } else {
                take("COLUMN");
                column = name();
                type = type();
                action = Action.ADD;
                while (at("NOT") || at("NULL") || at("DEFAULT")) {
                    if (take("NOT")) {
                        expect("NULL");
                        required = true;
                    } else if (take("NULL")) required = false;
                    else {
                        expect("DEFAULT");
                        hasDefault = true;
                        value = literal();
                    }
                }
            }
        } else if (take("DROP")) {
            if (take("CONSTRAINT")) {
                action = Action.DROP_KEY;
                target = name();
                if (take(",")) {
                    expect("ADD");
                    return addKey(table, target);
                }
            } else {
                take("COLUMN");
                column = name();
                action = Action.DROP;
            }
        } else if (take("RENAME")) {
            take("COLUMN");
            column = name();
            expect("TO");
            target = name();
            action = Action.RENAME;
        } else {
            expect("ALTER");
            take("COLUMN");
            column = name();
            if (take("TYPE")) {
                type = type();
                action = Action.TYPE;
            } else if (take("SET")) {
                if (take("DATA")) {
                    expect("TYPE");
                    type = type();
                    action = Action.TYPE;
                } else if (take("NOT")) {
                    expect("NULL");
                    action = Action.REQUIRED;
                } else {
                    expect("DEFAULT");
                    value = literal();
                    action = Action.DEFAULT;
                }
            } else {
                expect("DROP");
                if (take("NOT")) {
                    expect("NULL");
                    action = Action.NULLABLE;
                } else {
                    expect("DEFAULT");
                    action = Action.DROP_DEFAULT;
                }
            }
        }
        end();
        if (type != null) type.validate();
        return new Change(
                table, action, column, target, type, columns, required, hasDefault, value, null);
    }

    private Change addKey(String table, String replaced) {
        String target = take("CONSTRAINT") ? name() : null;
        boolean primary = take("PRIMARY");
        expect(primary ? "KEY" : "UNIQUE");
        expect("(");
        var fields = new ArrayList<String>();
        do {
            fields.add(name());
        } while (take(","));
        expect(")");
        end();
        return new Change(
                table,
                primary ? Action.PRIMARY : Action.UNIQUE,
                null,
                target,
                null,
                fields,
                false,
                false,
                null,
                replaced);
    }
}
