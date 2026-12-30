package dev.applcontainer.schema;

import dev.applcontainer.database.Dialect;
import dev.applcontainer.web.Problem;

import java.util.*;

public record TableDefinition(
        String name, List<ColumnDefinition> columns, List<ConstraintDefinition> constraints,
        Set<TableOption> options) {
    public enum TableOption {
        INNODB,
        UTF8MB4,
        UTF8MB4_UNICODE_CI
    }

    public enum Kind {
        SMALLINT,
        INTEGER,
        BIGINT,
        VARCHAR,
        CHAR,
        TEXT,
        DECIMAL,
        REAL,
        DOUBLE_PRECISION,
        BOOLEAN,
        DATE,
        TIMESTAMP
    }

    public record DataTypeDefinition(Kind kind, List<Integer> args) {
        public void validate() {
            if (!args.isEmpty()) {
                int max = kind == Kind.DECIMAL ? 1000 : 10485760;
                if (!Set.of(Kind.CHAR, Kind.VARCHAR, Kind.DECIMAL).contains(kind)
                        || args.getFirst() < 1
                        || args.getFirst() > max
                        || args.size() > (kind == Kind.DECIMAL ? 2 : 1)
                        || args.size() == 2 && (args.get(1) < 0 || args.get(1) > args.getFirst()))
                    throw Problem.invalid("타입 크기를 확인하세요.");
            }
        }
    }

    public record ColumnDefinition(
            String name,
            DataTypeDefinition type,
            boolean nullable,
            boolean identity,
            boolean always,
            boolean hasDefault,
            String defaultValue,
            String comment) {}

    public record ConstraintDefinition(boolean primary, List<String> columns) {}

    public void validate() {
        if (columns.isEmpty() || columns.size() > 256) throw Problem.invalid("컬럼 수를 확인하세요.");
        var names = new HashSet<String>();
        for (var c : columns) {
            if (!names.add(c.name())) throw Problem.invalid("컬럼 이름이 중복됩니다.");
            c.type().validate();
            if (c.identity()
                    && (c.hasDefault()
                            || !Set.of(Kind.INTEGER, Kind.BIGINT, Kind.SMALLINT)
                                    .contains(c.type().kind())))
                throw Problem.invalid("Identity는 정수 컬럼에서만 사용할 수 있습니다.");
        }
        boolean pk = false;
        for (var key : constraints) {
            if (key.columns().isEmpty()
                    || !names.containsAll(key.columns())
                    || new HashSet<>(key.columns()).size() != key.columns().size()
                    || key.primary() && pk) throw Problem.invalid("키 정의를 확인하세요.");
            pk |= key.primary();
        }
    }

    public enum Action {
        ADD,
        DROP,
        RENAME,
        TYPE,
        NULLABLE,
        REQUIRED,
        DEFAULT,
        DROP_DEFAULT,
        PRIMARY,
        UNIQUE,
        DROP_KEY
    }

    public record Change(
            String table,
            Action action,
            String column,
            String target,
            DataTypeDefinition type,
            List<String> columns,
            boolean required,
            boolean hasDefault,
            String value,
            String replacedConstraint) {
        public String clause(Dialect d, String constraint) {
            String col = column == null ? "" : d.quote(column);
            return switch (action) {
                case ADD ->
                        "ADD COLUMN "
                                + col
                                + " "
                                + d.type(type)
                                + (required ? " NOT NULL" : "")
                                + (hasDefault ? " DEFAULT " + d.defaultValue(type,value) : "");
                case DROP -> "DROP COLUMN " + col + " RESTRICT";
                case RENAME -> "RENAME COLUMN " + col + " TO " + d.quote(target);
                case TYPE ->
                        "ALTER COLUMN "
                                + col
                                + " TYPE "
                                + d.type(type);
                case REQUIRED, NULLABLE ->
                        "ALTER COLUMN "
                                + col
                                + (action == Action.REQUIRED ? " SET" : " DROP")
                                + " NOT NULL";
                case DEFAULT -> "ALTER COLUMN " + col + " SET DEFAULT " + d.literal(value);
                case DROP_DEFAULT -> "ALTER COLUMN " + col + " DROP DEFAULT";
                case DROP_KEY -> "DROP CONSTRAINT " + d.quote(constraint) + " RESTRICT";
                case PRIMARY, UNIQUE ->
                        (replacedConstraint == null
                                        ? ""
                                        : "DROP CONSTRAINT " + d.quote(constraint) + " RESTRICT, ")
                                + "ADD "
                                + (target == null
                                        ? ""
                                        : "CONSTRAINT " + d.quote(target) + " ")
                                + (action == Action.PRIMARY ? "PRIMARY KEY" : "UNIQUE")
                                + " ("
                                + String.join(",", columns.stream().map(d::quote).toList())
                                + ")";
            };
        }

        public boolean invalidates(String name) {
            return (action == Action.DROP || action == Action.RENAME || action == Action.TYPE)
                    && name.equals(column);
        }
    }
}
