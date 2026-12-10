package dev.applcontainer.schema;

import static dev.applcontainer.schema.TableDefinition.*;

import dev.applcontainer.sql.Tokens;

import java.util.*;

public class CreateParser extends Tokens {
    public CreateParser(String input) {
        super(input);
    }

    public TableDefinition parse(String schema) {
        expect("CREATE");
        expect("TABLE");
        String table = table(schema);
        var columns = new ArrayList<ColumnDefinition>();
        var constraints = new ArrayList<ConstraintDefinition>();
        expect("(");
        do {
            if (at("PRIMARY") || at("UNIQUE")) {
                boolean primary = primaryOrUnique();
                expect("(");
                var names = new ArrayList<String>();
                do {
                    names.add(name());
                } while (take(","));
                expect(")");
                constraints.add(new ConstraintDefinition(primary, names));
            } else {
                String name = name();
                var type = type();
                boolean nullable = true, identity = false, always = false, hasDefault = false;
                String value = null;
                while (!at(",") && !at(")")) {
                    if (take("NOT")) {
                        expect("NULL");
                        nullable = false;
                    } else if (take("NULL")) {
                        nullable = true;
                    } else if (at("PRIMARY") || at("UNIQUE"))
                        constraints.add(new ConstraintDefinition(primaryOrUnique(), List.of(name)));
                    else if (!identity && take("AUTO_INCREMENT")) identity = true;
                    else if (take("GENERATED") && !identity) {
                        identity = true;
                        always = take("ALWAYS");
                        if (!always) {
                            expect("BY");
                            expect("DEFAULT");
                        }
                        expect("AS");
                        expect("IDENTITY");
                    } else if (take("DEFAULT") && !hasDefault) {
                        hasDefault = true;
                        value = literal();
                    } else throw error();
                }
                columns.add(
                        new ColumnDefinition(
                                name, type, nullable, identity, always, hasDefault, value));
            }
        } while (take(","));
        expect(")");
        end();
        return new TableDefinition(table, columns, constraints);
    }

    private boolean primaryOrUnique() {
        if (take("PRIMARY")) {
            expect("KEY");
            return true;
        }
        expect("UNIQUE");
        return false;
    }

    protected DataTypeDefinition type() {
        String token = next().toUpperCase(Locale.ROOT);
        Kind kind =
                switch (token) {
                    case "INT" -> Kind.INTEGER;
                    case "NUMERIC" -> Kind.DECIMAL;
                    case "DOUBLE" -> {
                        expect("PRECISION");
                        yield Kind.DOUBLE_PRECISION;
                    }
                    default -> {
                        try {
                            yield Kind.valueOf(token);
                        } catch (IllegalArgumentException ex) {
                            throw error();
                        }
                    }
                };
        var args = new ArrayList<Integer>();
        if (take("(")) {
            args.add(number(10485760));
            if (take(",")) args.add(number(1000));
            expect(")");
        }
        return new DataTypeDefinition(kind, args);
    }
}
