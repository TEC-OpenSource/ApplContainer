package dev.applcontainer;

import static org.junit.jupiter.api.Assertions.*;

import dev.applcontainer.database.SchemaNames;

import org.junit.jupiter.api.Test;

import java.util.Map;

class SchemaNamesTest {
    @Test
    void postgresUsesConfiguredTablesWithoutChangingColumnsOrBusinessSql() {
        var names = new SchemaNames("business", "corp_hr", "events", false,
                Map.of("users", "corp_users", "audit_log", "corp_audit"));
        assertEquals(
                "SELECT users FROM \"corp_hr\".\"corp_users\" JOIN \"events\".\"corp_audit\" ON true",
                names.sql("SELECT users FROM {users}.users JOIN {logs}.audit_log ON true"));
        assertEquals("SELECT * FROM users", names.sql("SELECT * FROM users"));
        assertEquals("SELECT \"policy_data\".\"register_table\"(?,?)", names.sql("SELECT {policies}.register_table(?,?)"));
    }

    @Test
    void mysqlUsesTheSameMappingForPolicyQueriesAndTriggers() {
        var names = new SchemaNames("business", "corp_hr", "events", true,
                Map.of("policy_data", "policies", "table_registry", "registry", "update_undo", "undo_data"));
        assertEquals("SELECT * FROM `policies`.`registry`", names.sql("SELECT * FROM {policies}.table_registry"));
        assertEquals("`policies`.`registry`", names.qualified("policy_data", "table_registry"));
        assertEquals("`events`.`undo_data`", names.qualified("log_data", "update_undo"));
    }

    @Test
    void sharedSchemaReservesAllPhysicalSystemNames() {
        var names = new SchemaNames("TEST", "TEST", "TEST", true,
                Map.of("policy_data", "TEST", "users", "TABLE", "audit_log", "History"));
        assertTrue(names.single());
        assertTrue(names.systemTable("table"));
        assertTrue(names.systemTable("History"));
        assertTrue(names.systemTable("flyway_schema_history"));
        assertFalse(names.systemTable("assets"));
        assertThrows(IllegalArgumentException.class, () -> new SchemaNames("TEST", "Test", "Other"));
        assertThrows(IllegalArgumentException.class, () -> new SchemaNames("TEST", "TEST", "Other"));
        assertThrows(IllegalArgumentException.class, () ->
                new SchemaNames("TEST", "TEST", "TEST", false, Map.of("users", "AUDIT_LOG")));
    }

    @Test
    void invalidPhysicalTableNamesAreRejectedBeforeBuildingSql() {
        assertThrows(IllegalArgumentException.class, () ->
                new SchemaNames("business", "corp_hr", "events", false, Map.of("users", "other.users")));
    }
}
