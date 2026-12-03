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
    public record Query(String sql, List<Object> parameters) {}

    private record Field(String owner, String name) {}

    private record Item(Field field, String aggregate, String alias) {}

    private record Source(String alias, TableInfo table) {}

    private final Dialect d;
    private final Function<String, TableInfo> lookup;
    private final Map<String, Source> sources = new LinkedHashMap<>();
    private final List<Object> args = new ArrayList<>();

    public SelectParser(String sql, Dialect d, Function<String, TableInfo> lookup) {
        super(sql);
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
            if (kind.equals("CROSS")) continue;
            expect("ON");
            String left = render(field());
            expect("=");
            from.append(" ON ").append(left).append(" = ").append(render(field()));
        }
        var selected = new ArrayList<String>();
        for (var i : items) {
            String field = render(i.field());
            if (i.aggregate() != null) field = i.aggregate() + "(" + field + ")";
            selected.add(field + (i.alias() == null ? "" : " AS " + d.quote(i.alias())));
        }
        StringBuilder sql =
                new StringBuilder("SELECT ")
                        .append(distinct ? "DISTINCT " : "")
                        .append(String.join(", ", selected))
                        .append(" FROM ")
                        .append(from);
        if (take("WHERE")) {
            sql.append(" WHERE ").append(predicate());
            while (at("AND") || at("OR"))
                sql.append(take("AND") ? " AND " : consumeOr()).append(predicate());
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
        if (take("LIMIT")) {
            sql.append(" LIMIT ?");
            args.add(number(999999999));
        }
        if (take("OFFSET")) {
            sql.append(" OFFSET ?");
            args.add(number(999999999));
        }
        end();
        return new Query(sql.toString(), args);
    }

    private String consumeOr() {
        expect("OR");
        return " OR ";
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
        String op = next().toUpperCase(Locale.ROOT);
        if (!Set.of("=", "!=", "<>", "<", ">", "<=", ">=", "LIKE").contains(op)) throw error();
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
        return sql + " " + op + " ?";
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
        if ((token.startsWith("\"") || token.matches("[A-Za-z_][A-Za-z_0-9]*"))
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
        return d.quote(source.alias()) + "." + (f.name().equals("*") ? "*" : d.quote(f.name()));
    }
}
