package dev.applcontainer.metadata;

import dev.applcontainer.database.Values;
import dev.applcontainer.web.Problem;

import java.util.List;

public record TableInfo(
        String schema,
        String name,
        long relation,
        List<Column> columns,
        List<List<String>> uniqueKeys,
        java.util.Map<String, String> constraints) {
    public TableInfo(
            String schema,
            String name,
            long relation,
            List<Column> columns,
            List<List<String>> uniqueKeys) {
        this(schema, name, relation, columns, uniqueKeys, java.util.Map.of());
    }

    public record Column(
            String name,
            int position,
            Values type,
            int jdbcType,
            String nativeType,
            int length,
            int precision,
            int scale,
            boolean nullable,
            String defaultValue,
            boolean primary,
            boolean generated,
            boolean autoIncrement,
            boolean editable,
            String comment) {
        public Object bind(String value) {
            return type.bind(value, jdbcType, length > 0 ? length : precision, scale, nullable);
        }
    }

    public List<Column> primary() {
        return columns.stream().filter(Column::primary).toList();
    }

    public String readOnlyReason() {
        if (primary().size() != 1) return "단일 Primary Key가 있는 테이블만 수정할 수 있습니다.";
        if (primary().getFirst().type() == Values.OTHER) return "Primary Key 타입이 조회 전용입니다.";
        return "";
    }

    public Column column(String name) {
        return columns.stream()
                .filter(c -> c.name().equals(name))
                .findFirst()
                .orElseThrow(() -> Problem.invalid("등록되지 않은 컬럼입니다."));
    }
}
