package dev.applcontainer.sql;

import dev.applcontainer.database.Dialect;
import dev.applcontainer.database.Values;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import java.sql.JDBCType;
import java.util.*;
import java.util.function.Function;

/** Parse a bounded SELECT grammar; render only validated relations, fields and operators. */
public class SelectParser extends Tokens {
    private static final int MAX_CONDITION_DEPTH = 32;

    public record Query(String sql, List<Object> parameters) {}

    private record Field(String owner, String name) {}

    private record Join(String kind, Source source, Field left, Field right) {}

    private record Item(Field field, String aggregate, String alias) {}

    private record Source(String alias, TableInfo table) {}

    private final Dialect d;
    private final Function<String, TableInfo> lookup;
    private final Map<String, Source> sources = new LinkedHashMap<>();
    private final Map<Field, String> projected = new LinkedHashMap<>();
    private final List<Object> args = new ArrayList<>();

    public SelectParser(String sql, Dialect d, Function<String, TableInfo> lookup) {
        super(sql, d.mysql());
        this.d = d;
        this.lookup = lookup;
    }

    public Query parse() {
        expect("SELECT");
        boolean distinct = take("DISTINCT");
        var items = new ArrayList<Item>();
        do {
            items.add(item());
        } while (take(","));
        expect("FROM");
        var from = new StringBuilder(source());
        var joins = new ArrayList<Join>();
        while (at("JOIN")
                || at("INNER")
                || at("LEFT")
                || at("RIGHT")
                || at("FULL")
                || at("CROSS")) {
            if (sources.size() >= 8) throw Problem.invalid("최대 8개 테이블을 조회할 수 있습니다.");
            String kind = at("JOIN") ? "INNER" : next().toUpperCase(Locale.ROOT);
            if (Set.of("LEFT", "RIGHT", "FULL").contains(kind)) take("OUTER");
            expect("JOIN");
            from.append(" ").append(kind).append(" JOIN ").append(source());
            var joined = sources.values().stream().reduce((a, b) -> b).orElseThrow();
            if (kind.equals("CROSS")) {
                joins.add(new Join(kind, joined, null, null));
                continue;
            }
            expect("ON");
            Field left = boundField();
            expect("=");
            Field right = boundField();
            from.append(" ON ").append(render(left)).append(" = ").append(render(right));
            joins.add(new Join(kind, joined, left, right));
        }
        String prefix = "";
        if (d.mysql() && joins.stream().anyMatch(j -> j.kind().equals("FULL"))) {
            prefix = fullJoins(joins);
            from = new StringBuilder("j" + joins.size());
        }
        var selected = new ArrayList<String>();
        for (var i : items) {
            if (!projected.isEmpty() && i.aggregate() == null && i.field().name().equals("*")) {
                if (i.field().owner() != null) resolve(i.field());
                for (var col : projected.entrySet())
                    if (i.field().owner() == null || col.getKey().owner().equals(i.field().owner()))
                        selected.add(col.getValue() + " AS " + d.quote(col.getKey().name()));
                continue;
            }
            String field = render(i.field());
            if (i.aggregate() != null) field = i.aggregate() + "(" + field + ")";
            String label = i.alias();
            if (label == null && !projected.isEmpty() && i.aggregate() == null)
                label = i.field().name();
            selected.add(field + (label == null ? "" : " AS " + d.quote(label)));
        }
        StringBuilder sql =
                new StringBuilder("SELECT ")
                        .append(distinct ? "DISTINCT " : "")
                        .append(String.join(", ", selected))
                        .append(" FROM ")
                        .append(from);
        if (take("WHERE")) {
            sql.append(" WHERE ");
            conditions(sql, 0);
        }
        if (take("GROUP")) {
            expect("BY");
            var fields = new ArrayList<String>();
            do {
                fields.add(render(field()));
            } while (take(","));
            sql.append(" GROUP BY ").append(String.join(",", fields));
        }
        if (take("ORDER")) {
            expect("BY");
            var fields = new ArrayList<String>();
            do {
                Field f = field();
                String name =
                        f.owner() == null
                                        && items.stream().anyMatch(i -> f.name().equals(i.alias()))
                                ? d.quote(f.name())
                                : render(f);
                boolean desc = take("DESC");
                if (!desc) take("ASC");
                fields.add(name + (desc ? " DESC" : " ASC"));
            } while (take(","));
            sql.append(" ORDER BY ").append(String.join(",", fields));
        }
        boolean hasLimit = take("LIMIT");
        if (hasLimit) {
            sql.append(" LIMIT ?");
            args.add(number(999999999));
        }
        if (take("OFFSET")) {
            if (d.mysql() && !hasLimit) sql.append(" LIMIT 18446744073709551615");
            sql.append(" OFFSET ?");
            args.add(number(999999999));
        }
        end();
        return new Query(prefix + sql, args);
    }

    private Field boundField() {
        Field f = field();
        if (f.name().equals("*")) throw error();
        return new Field(resolve(f).alias(), f.name());
    }

    // Each stage exposes unique column names and a non-null marker, including all-null rows.
    private String fullJoins(List<Join> joins) {
        var stages = new ArrayList<String>();
        var first = sources.values().iterator().next();
        var fields = new ArrayList<String>();
        appendProjection(first, fields);
        stages.add(
                "j0 AS (SELECT 1 AS matched,"
                        + String.join(",", fields)
                        + " FROM "
                        + d.rows(first.table().name())
                        + " r)");
        for (var join : joins) {
            int n = stages.size();
            fields.clear();
            for (String col : projected.values()) fields.add("l." + col);
            appendProjection(join.source(), fields);
            String select =
                    "SELECT 1 AS matched," + String.join(",", fields) + " FROM j" + (n - 1) + " l ";
            String right = " JOIN " + d.rows(join.source().table().name()) + " r";
            String on =
                    join.left() == null
                            ? ""
                            : " ON "
                                    + joinField(join, join.left())
                                    + "="
                                    + joinField(join, join.right());
            String query =
                    select + (join.kind().equals("FULL") ? "LEFT" : join.kind()) + right + on;
            if (join.kind().equals("FULL"))
                query += " UNION ALL " + select + "RIGHT" + right + on + " WHERE l.matched IS NULL";
            stages.add("j" + n + " AS (" + query + ")");
        }
        projected.replaceAll((field, alias) -> "j" + joins.size() + "." + alias);
        return "WITH " + String.join(",", stages) + " ";
    }

    private void appendProjection(Source source, List<String> fields) {
        for (var column : source.table().columns()) {
            String alias = "f" + projected.size();
            projected.put(new Field(source.alias(), column.name()), alias);
            fields.add("r." + d.quote(column.name()) + " AS " + alias);
        }
    }

    private String joinField(Join join, Field field) {
        return field.owner().equals(join.source().alias())
                ? "r." + d.quote(field.name())
                : "l." + projected.get(field);
    }

    private void conditions(StringBuilder sql, int depth) {
        // Preserve grouping and let SQL apply AND before OR. BETWEEN consumes its own AND.
        while (true) {
            if (take("(")) {
                if (depth >= MAX_CONDITION_DEPTH)
                    throw previousError("WHERE 조건의 괄호는 " + MAX_CONDITION_DEPTH + "단계까지 중첩할 수 있습니다.");
                conditions(sql.append("("), depth + 1);
                expect(")");
                sql.append(")");
            } else sql.append(predicate());
            if (take("AND")) sql.append(" AND ");
            else if (take("OR")) sql.append(" OR ");
            else return;
        }
    }

    private String predicate() {
        Field field = field();
        var col = resolve(field).table().column(field.name());
        String sql = render(field);
        if (take("IS")) {
            boolean neg = take("NOT");
            expect("NULL");
            return sql + (neg ? " IS NOT NULL" : " IS NULL");
        }
        if (take("BETWEEN")) {
            String lower = parameter(col);
            expect("AND");
            return sql + " BETWEEN " + lower + " AND " + parameter(col);
        }
        boolean negated = take("NOT");
        if (take("IN")) {
            expect("(");
            var values = new StringJoiner(", ");
            do {
                values.add(parameter(col));
            } while (take(","));
            expect(")");
            return sql + (negated ? " NOT IN (" : " IN (") + values + ")";
        }
        if (take("LIKE")) return sql + (negated ? " NOT LIKE " : " LIKE ") + parameter(col);
        if (negated) throw error("NOT 뒤에는 IN 또는 LIKE를 입력하세요.");
        if (!Set.of("=", "!=", "<>", "<", ">", "<=", ">=").contains(peek())) throw error();
        return sql + " " + next() + " " + parameter(col);
    }

    private String parameter(TableInfo.Column col) {
        String val = literal();
        try {
            // A comparison needs a typed parameter, even if it exceeds the column's storage size.
            args.add(col.type().bind(val, col.jdbcType(), 0, 0, true));
        } catch (Problem invalid) {
            if (col.type() == Values.INTEGER)
                throw Problem.invalid(
                        "WHERE 조건의 %s 컬럼(%s)에는 정수 값을 입력하세요."
                                .formatted(col.name(), JDBCType.valueOf(col.jdbcType()).getName()));
            throw Problem.invalid(
                    "WHERE 조건의 %s 컬럼(%s) 값을 확인하세요. %s"
                            .formatted(col.name(), col.nativeType(), invalid.getMessage()));
        }
        return "?";
    }

    private String source() {
        String table = table(d.schema());
        var t = lookup.apply(table);
        String alias = alias(table);
        if (sources.putIfAbsent(alias, new Source(alias, t)) != null) throw error();
        return d.rows(t.name()) + " AS " + d.quote(alias);
    }

    private String alias(String fallback) {
        if (take("AS")) return name();
        String token = peek();
        if ((token.startsWith("\"") || token.startsWith("`") || token.matches("[A-Za-z_][A-Za-z_0-9]*"))
                && !Set.of(
                                "FROM", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "ON",
                                "WHERE", "GROUP", "ORDER", "LIMIT", "OFFSET")
                        .contains(token.toUpperCase(Locale.ROOT))) return name();
        return fallback;
    }

    private Item item() {
        Field f;
        String agg = null;
        if (take("*")) f = new Field(null, "*");
        else {
            String name = name();
            if (take("(")) {
                agg = name.toUpperCase(Locale.ROOT);
                if (!Set.of("COUNT", "MIN", "MAX", "SUM", "AVG").contains(agg)) throw error();
                if (take("*")) {
                    if (!agg.equals("COUNT")) throw error();
                    f = new Field(null, "*");
                } else f = field();
                expect(")");
            } else f = qualified(name);
        }
        String alias = alias(null);
        return new Item(f, agg, alias);
    }

    private Field field() {
        return qualified(name());
    }

    private Field qualified(String name) {
        return take(".") ? new Field(name, take("*") ? "*" : name()) : new Field(null, name);
    }

    private Source resolve(Field f) {
        if (f.owner() != null) {
            var source = sources.get(f.owner());
            if (source == null) throw error();
            if (!f.name().equals("*")) source.table().column(f.name());
            return source;
        }
        var matches =
                sources.values().stream()
                        .filter(
                                s ->
                                        s.table().columns().stream()
                                                .anyMatch(c -> c.name().equals(f.name())))
                        .toList();
        if (matches.size() != 1) throw Problem.invalid("컬럼 이름 또는 테이블 별칭을 확인하세요.");
        return matches.getFirst();
    }

    private String render(Field f) {
        if (f.name().equals("*") && f.owner() == null) return "*";
        var source = resolve(f);
        if (!projected.isEmpty()) return projected.get(new Field(source.alias(), f.name()));
        return d.quote(source.alias()) + "." + (f.name().equals("*") ? "*" : d.quote(f.name()));
    }
}
