package dev.applcontainer.im;

import static org.junit.jupiter.api.Assertions.*;

import dev.applcontainer.web.Problem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

class ImSourceTest {
    private ImSource.Config config(String query, String daily) {
        return new ImSource.Config("directory.invalid",1521,"fixture","reader",query,daily,
                "emp","employed","changed_at",Map.of("사번","emp"),false,null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n", "\\n", "\\r\\n", "\\r"})
    void readsMultilineQueriesForEverySyncMode(String line) {
        String query = line + "SELECT" + line + "emp, employed" + line + "FROM people;" + line;
        String daily = "WITH staff AS (" + line + "SELECT * FROM people)" + line + "SELECT * FROM staff";
        var settings = config(query,daily);
        for (var mode : ImSource.Mode.values()) {
            settings.check(mode);
            String inner = mode == ImSource.Mode.DAILY ? "WITH staff AS ( SELECT * FROM people) SELECT * FROM staff"
                    : "SELECT emp, employed FROM people";
            assertEquals("SELECT * FROM (\n" + inner + "\n) im_source",settings.sql(mode));
        }
    }

    @Test
    void removesCommentsButPreservesValuesQuotedIdentifiersAndOracleQuotes() {
        String fields = "'O''Brien\\n -- /* ; ? */', \"id\"\"\\n\", q'[it's\\n -- ?]', NQ'!a'\\r\\nb!'";
        String tail = "-- don't split\\nthis comment\nFROM people";
        var settings = config("\ufeff-- ; ?\r\nSELECT\\n" + fields + ", /* '\\n */ emp\\r\\n" + tail + "; -- end",null);
        assertEquals("SELECT * FROM (\nSELECT " + fields + ", emp FROM people\n) im_source",
                settings.sql(ImSource.Mode.FULL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\r\\n", "SELECT emp FROM staff;\\nSELECT emp FROM staff",
            "SELECT emp\\nFROM staff WHERE emp=?", "\\nDELETE FROM staff", "/* */ -- empty",
            "SELECT * FROM staff; /* end */ SELECT * FROM staff", "SELECT * FROM staff /* not closed",
            "-- ?\nSELECT * FROM staff WHERE id = /* bind */ ?", "SELECT 'open FROM staff"})
    void rejectsInvalidQueriesAfterRestoringLineBreaks(String query) {
        var settings = config(query,query);
        for (var mode : ImSource.Mode.values()) assertThrows(Problem.class, () -> settings.check(mode));
    }
}
