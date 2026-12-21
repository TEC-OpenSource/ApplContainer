package dev.applcontainer.sql;

import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import java.util.*;

/** Restricted literal DML. Only UPDATE accepts a non-primary-key equality predicate. */
public class MutationParser extends Tokens {
    public record Mutation(String operation, String conditionColumn, String conditionValue, Map<String, String> values) {}

    public MutationParser(String sql) {
        this(sql, false);
    }

    public MutationParser(String sql, boolean mysql) {
        super(sql, mysql);
    }

    public Mutation parse(TableInfo target) {
        String operation;
        if (take("INSERT")) {
            operation = "INSERT";
            expect("INTO");
        } else if (take("UPDATE")) {
            operation = "UPDATE";
        } else {
            expect("DELETE");
            expect("FROM");
            operation = "DELETE";
        }
        if (!table(target.schema()).equals(target.name()))
            throw Problem.invalid("선택한 테이블 이름을 입력하세요.");
        var values = new LinkedHashMap<String, String>();
        String conditionColumn = null, conditionValue = null;
        if (operation.equals("INSERT")) {
            insert(values);
        } else {
            if (operation.equals("UPDATE")) {
                expect("SET");
                do {
                    String column = name();
                    if (values.containsKey(column)) throw error();
                    expect("=");
                    values.put(column, literal());
                } while (take(","));
            }
            if (!take("WHERE")) throw Problem.invalid("변경할 행을 WHERE 컬럼 = 값으로 지정하세요.");
            conditionColumn = target.column(name()).name();
            if (operation.equals("DELETE") && !conditionColumn.equals(target.primary().getFirst().name()))
                throw Problem.invalid("삭제할 행은 기본 키로 지정하세요.");
            expect("=");
            conditionValue = literal();
            if (conditionValue == null) throw Problem.invalid("WHERE 조건에 NULL이 아닌 값을 입력하세요.");
        }
        end();
        return new Mutation(operation, conditionColumn, conditionValue, values);
    }

    private void insert(Map<String, String> values) {
        if (take("DEFAULT")) {
            expect("VALUES");
            return;
        }
        var columns = new LinkedHashSet<String>();
        expect("(");
        do {
            if (!columns.add(name())) throw error();
        } while (take(","));
        expect(")");
        expect("VALUES");
        expect("(");
        for (String column : columns) {
            if (!values.isEmpty()) expect(",");
            values.put(column, literal());
        }
        expect(")");
    }
}
