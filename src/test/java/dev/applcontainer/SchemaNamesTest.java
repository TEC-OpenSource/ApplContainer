package dev.applcontainer;

import static org.junit.jupiter.api.Assertions.*;

import dev.applcontainer.database.SchemaNames;

import org.junit.jupiter.api.Test;

import java.util.Map;

class SchemaNamesTest {
    @Test
    void postgresUsesConfiguredTablesWithoutChangingColumnsOrBusinessSql() {
        var names = new SchemaNames("business", "corp_hr", "events", false,
                Map.of("users", "app_meta", "audit_log", "corp_audit"));
        assertEquals(
                "SELECT users FROM \"corp_hr\".\"app_meta\" JOIN \"events\".\"corp_audit\" ON true",
                names.sql("SELECT users FROM {users}.users JOIN {logs}.audit_log ON true"));
        assertEquals("SELECT * FROM users", names.sql("SELECT * FROM users"));
        assertEquals("SELECT \"business\".\"register_table\"(?,?)", names.sql("SELECT {tables}.register_table(?,?)"));
    }

    @Test
    void mysqlUsesTheSameMappingForPolicyQueriesAndTriggers() {
        var names = new SchemaNames("business", "corp_hr", "events", true,
                Map.of("app_policy", "policies", "table_registry", "registry", "update_undo", "undo_data"));
        assertEquals("SELECT * FROM `policies`.`registry`", names.sql("SELECT * FROM {tables}.table_registry"));
        assertEquals("policies.registry", names.qualified("app_policy", "table_registry"));
        assertEquals("events.undo_data", names.qualified("log_data", "update_undo"));
    }

    @Test
    void invalidPhysicalTableNamesAreRejectedBeforeBuildingSql() {
        assertThrows(IllegalArgumentException.class, () ->
                new SchemaNames("business", "corp_hr", "events", false, Map.of("users", "other.users")));
    }
}
