package dev.applcontainer.schema;

import dev.applcontainer.web.Problem;

import java.util.*;

public record TableDefinition(
        String name, List<ColumnDefinition> columns, List<ConstraintDefinition> constraints) {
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
        void validate() {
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
            String defaultValue) {}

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
}
