package dev.applcontainer.database;

import dev.applcontainer.schema.TableDefinition;

import java.util.ArrayList;
import java.util.stream.Collectors;

abstract class SqlDialect implements Dialect {
    protected final SchemaNames names;

    SqlDialect(SchemaNames names) {
        this.names = names;
    }

    public String schema() {
        return names.tables();
    }

    public String table(String name) {
        return quote(schema()) + "." + quote(name);
    }

    abstract String identity(boolean always);

    String inlineComment(String value) {
        return "";
    }

    public String page() {
        return " LIMIT ? OFFSET ?";
    }

    public String lock() {
        return " FOR UPDATE";
    }

    public String type(TableDefinition.DataTypeDefinition type) {
        type.validate();
        String name = type.kind().name().replace('_', ' ');
        return type.args().isEmpty()
                ? name
                : name
                        + "("
                        + type.args().stream()
                                .map(Object::toString)
                                .collect(Collectors.joining(","))
                        + ")";
    }

    public String create(TableDefinition t) {
        t.validate();
        var parts = new ArrayList<String>();
        for (var column : t.columns()) {
            var type = column.type();
            String sql = quote(column.name()) + " " + type(type);
            if (column.identity()) sql += identity(column.always());
            if (!column.nullable()) sql += " NOT NULL";
            if (column.hasDefault()) sql += " DEFAULT " + defaultValue(type, column.defaultValue());
            if (column.comment() != null) sql += inlineComment(column.comment());
            parts.add(sql);
        }
        for (var key : t.constraints())
            parts.add(
                    (key.primary() ? "PRIMARY KEY" : "UNIQUE")
                            + " ("
                            + key.columns().stream()
                                    .map(this::quote)
                                    .collect(Collectors.joining(","))
                            + ")");
        return "CREATE TABLE " + table(t.name()) + " (" + String.join(", ", parts) + ")";
    }
}
