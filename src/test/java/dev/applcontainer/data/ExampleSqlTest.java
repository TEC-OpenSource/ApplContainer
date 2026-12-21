package dev.applcontainer.data;

import static org.junit.jupiter.api.Assertions.*;

import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.sql.MutationParser;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

class ExampleSqlTest {
    @ParameterizedTest
    @CsvSource({
        "data-editor, test_input, ascii.csv, insert-ascii.sql, 2",
        "data-editor, test_input, korean.csv, insert-korean.sql, 2",
        "excel, test_excel, rows.tsv, insert-rows.sql, 2",
        "bulk, test_groups, test_groups.csv, insert-groups.sql, 4",
        "bulk, test_rows, test_rows.csv, insert-rows.sql, 3000"
    })
    void insertsMatchFileValues(String folder, String table, String input, String sql, int count)
            throws Exception {
        Path dir = Path.of("example", folder);
        var rows = new ArrayList<List<String>>();
        if (input.endsWith(".tsv")) {
            for (String line : Files.readAllLines(dir.resolve(input))) rows.add(List.of(line.split("\t")));
        } else {
            var csv = new CsvReader(Files.readAllBytes(dir.resolve(input)));
            List<String> row;
            while ((row = csv.next()) != null) rows.add(row);
        }
        var header = rows.removeFirst();
        var statements = Files.readAllLines(dir.resolve(sql));
        assertEquals(count, rows.size());
        assertEquals(count, statements.size());
        var target = new TableInfo("table_data", table, 1, List.of(), List.of());
        for (int i = 0; i < count; i++) {
            var expected = new LinkedHashMap<String, String>();
            for (int j = 0; j < header.size(); j++) {
                String value = rows.get(i).get(j);
                expected.put(header.get(j), "#NULL".equals(value) ? null : value);
            }
            for (boolean mysql : List.of(false, true)) {
                var command = new MutationParser(statements.get(i), mysql).parse(target);
                assertEquals("INSERT", command.operation());
                assertEquals(expected, command.values(), sql + " line " + (i + 1));
            }
        }
    }
}
