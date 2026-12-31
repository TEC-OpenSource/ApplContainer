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

    public record Query(String sql, List<Object> parameters, List<String> labels) {}

    private record Field(String owner, String name) {
        boolean wildcard() { return name == null; }
    }

    private record Join(String kind, Source source, Field left, Field right) {}

    private record Item(Field field, String aggregate, String alias) {}

    private record Source(String alias, TableInfo table) {}

    private final Dialect d;
    private final Function<String, TableInfo> lookup;
    private final Map<String, Source> sources = new LinkedHashMap<>();
    private final Map<Field, String> projected = new LinkedHashMap<>();
    private final List<Object> args = new ArrayList<>();

    public SelectParser(String sql, Dialect d, Function<String, TableInfo> lookup) {
        super(sql, d.mysql(), true);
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
        var labels = new ArrayList<String>();
        for (var i : items) {
            Field resolved = resolve(i.field());
            appendLabels(labels, i, resolved);
            if (!projected.isEmpty() && i.aggregate() == null && resolved.wildcard()) {
                for (var col : projected.entrySet())
                    if (resolved.owner() == null || col.getKey().owner().equals(resolved.owner()))
                        selected.add(col.getValue() + " AS " + d.quote(col.getKey().name()));
                continue;
            }
            String field = render(resolved);
            if (i.aggregate() != null) field = i.aggregate() + "(" + field + ")";
            String label = i.alias();
            if (label == null && !projected.isEmpty() && i.aggregate() == null)
                label = resolved.name();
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
                fields.add(render(resolve(field())));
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
                                : render(resolve(f));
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
        return new Query(prefix + sql, args, labels);
    }

    // Keep display text out of SQL. Comments may repeat or exceed the DB identifier limit.
    private void appendLabels(List<String> labels, Item item, Field field) {
        if (field.wildcard() && item.aggregate() == null) {
            for (var source : sources.values()) {
                if (field.owner() != null && !field.owner().equals(source.alias())) continue;
                for (var column : source.table().columns()) labels.add(displayName(column));
            }
        } else if (item.alias() != null || field.wildcard()) {
            labels.add(item.alias());
        } else {
            String name = displayName(sources.get(field.owner()).table().column(field.name()));
            labels.add(item.aggregate() == null ? name : item.aggregate() + "(" + name + ")");
        }
    }

    private String displayName(TableInfo.Column column) {
        String comment = column.comment();
        return comment == null || comment.isBlank() ? column.name() : comment.strip();
    }

    private Field boundField() {
        Field f = field();
        if (f.wildcard()) throw error();
        return resolve(f);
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
        Field field = boundField();
        var col = sources.get(field.owner()).table().column(field.name());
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
        if (take("AS")) return fallback == null ? columnReference() : name();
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
        if (take("*")) f = new Field(null, null);
        else {
            String name = columnReference();
            if (take("(")) {
                agg = name.toUpperCase(Locale.ROOT);
                if (!Set.of("COUNT", "MIN", "MAX", "SUM", "AVG").contains(agg)) throw error();
                if (take("*")) {
                    if (!agg.equals("COUNT")) throw error();
                    f = new Field(null, null);
                } else f = field();
                expect(")");
            } else f = qualified(name);
        }
        String alias = alias(null);
        return new Item(f, agg, alias);
    }

    private Field field() {
        return qualified(columnReference());
    }

    private Field qualified(String name) {
        return take(".") ? new Field(name, take("*") ? null : columnReference()) : new Field(null, name);
    }

    private Field resolve(Field f) {
        Collection<Source> candidates = sources.values();
        if (f.owner() != null) {
            var source = sources.get(f.owner());
            if (source == null) throw error();
            candidates = List.of(source);
        }
        if (f.wildcard()) return f;

        // A physical name in any visible source takes precedence over all comments.
        Field actual = null;
        Field comment = null;
        boolean duplicate = false;
        for (var source : candidates) {
            for (var column : source.table().columns()) {
                if (column.name().equals(f.name())) {
                    if (actual != null) throw Problem.invalid("컬럼 이름이 중복됩니다. 테이블 별칭을 지정하세요.");
                    actual = new Field(source.alias(), column.name());
                } else if (column.comment() != null && column.comment().strip().equals(f.name())) {
                    if (comment != null) duplicate = true;
                    comment = new Field(source.alias(), column.name());
                }
            }
        }
        if (actual != null) return actual;
        if (duplicate) throw Problem.invalid("컬럼 설명(COMMENT)이 중복됩니다. 실제 컬럼명을 입력하세요.");
        if (comment != null) return comment;
        throw Problem.invalid("컬럼 이름이나 설명, 테이블 별칭을 확인하세요.");
    }

    private String render(Field f) {
        if (f.wildcard()) return f.owner() == null ? "*" : d.quote(f.owner()) + ".*";
        if (!projected.isEmpty()) return projected.get(f);
        return d.quote(f.owner()) + "." + d.quote(f.name());
    }
}
