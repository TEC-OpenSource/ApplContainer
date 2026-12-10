package dev.applcontainer;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Path;
import java.sql.*;

class UpgradeTest {
    @Test
    void upgradePreservesExistingTablesAccountsAndLegacyGrants() throws Exception {
        try (var db =
                new PostgreSQLContainer("postgres:18.7-trixie")
                        .withDatabaseName("applcontainer")
                        .withUsername("bootstrap")
                        .withPassword("test-bootstrap")
                        .withEnv("META_PASSWORD", "test-meta")
                        .withEnv("CRUD_PASSWORD", "test-crud")
                        .withEnv("QUERY_PASSWORD", "test-query")
                        .withEnv("DDL_PASSWORD", "test-ddl")
                        .withEnv("MIGRATION_PASSWORD", "test-migration")
                        .withCopyFileToContainer(
                                MountableFile.forHostPath(
                                        Path.of("db/init/01-roles.sql").toAbsolutePath()),
                                "/docker-entrypoint-initdb.d/01-roles.sql")) {
            db.start();
            var config =
                    Flyway.configure()
                            .dataSource(db.getJdbcUrl(), "app_migration", "test-migration")
                            .placeholders(
                                    new dev.applcontainer.database.SchemaNames(
                                                    "business", "people", "events")
                                            .placeholders())
                            .schemas("app_meta")
                            .locations("classpath:db/migration/postgresql");
            config.target("2").load().migrate();
            try (var c =
                            DriverManager.getConnection(
                                    db.getJdbcUrl(), "bootstrap", "test-bootstrap");
                    var s = c.createStatement()) {
                s.execute("SET ROLE app_ddl");
                s.execute("CREATE TABLE managed_data.upgrade_test(k text PRIMARY KEY)");
                s.execute("INSERT INTO managed_data.upgrade_test VALUES ('001')");
                s.execute(
                        "SELECT"
                            + " app_meta.register_table('upgrade_test','managed_data.upgrade_test'::regclass::oid::bigint)");
                s.execute("RESET ROLE");
                s.execute(
                        "INSERT INTO app_meta.users(username,password_hash,role) VALUES"
                                + " ('root','fixture','ADMIN'),('reader','fixture','USER')");
                s.execute("INSERT INTO app_meta.table_permissions VALUES (1,2)");
                s.execute("INSERT INTO app_meta.row_permissions VALUES (1,2,'legacy-key')");
                s.execute(
                        "INSERT INTO app_meta.audit_log(actor_id,table_id,operation) VALUES"
                                + " (1,1,'REGISTER')");
                var migration =
                        new dev.applcontainer.database.Migrations(
                                new dev.applcontainer.database.SchemaNames(
                                        "business", "people", "events"));
                migration.migrate(config.target("5").load());
                for (String name : new String[]{"row_only", "both_modes"}) {
                    s.execute("SET ROLE app_ddl");
                    s.execute("CREATE TABLE business." + name + "(id text PRIMARY KEY)");
                    s.execute("SELECT business.register_table('" + name + "','business." + name + "'::regclass::oid::bigint)");
                    s.execute("RESET ROLE");
                }
                s.execute("""
                        INSERT INTO business.row_edit_grants(table_id,user_id,key_type,key_name,key_value,db_key)
                        SELECT id,2,'TEXT','id','001','"001"'::jsonb FROM business.table_registry
                        WHERE table_name IN ('row_only','both_modes')
                        """);
                s.execute("""
                        INSERT INTO business.attribute_mappings(table_id,attribute_key,column_name,active)
                        SELECT id,'unit','id',true FROM business.table_registry WHERE table_name='both_modes'
                        """);
                migration.migrate(config.target("latest").load());
                try (var modes = s.executeQuery("SELECT table_name,edit_mode FROM business.table_registry ORDER BY table_name")) {
                    for (String expected : new String[]{"ATTRIBUTE", "ROW", "ATTRIBUTE"}) {
                        assertTrue(modes.next());
                        assertEquals(expected, modes.getString("edit_mode"));
                    }
                }
                migration.migrate(config.load());
                try (var r =
                        s.executeQuery(
                                """
                                SELECT k FROM business.upgrade_test WHERE EXISTS
                                (SELECT 1 FROM business.table_registry WHERE relation_id='business.upgrade_test'::regclass::oid AND NOT public_read)
                                AND EXISTS (SELECT 1 FROM business.table_permissions WHERE user_id=2)
                                AND EXISTS (SELECT 1 FROM business.row_permissions WHERE row_key='legacy-key')
                                AND (SELECT count(*) FROM business.attribute_mappings)=1
                                AND (SELECT count(*) FROM business.row_edit_grants)=2
                                AND EXISTS (SELECT 1 FROM people.users WHERE username='root' AND main_admin)
                                AND EXISTS (SELECT 1 FROM events.audit_log WHERE operation='REGISTER')
                                """)) {
                    assertTrue(r.next());
                    assertEquals("001", r.getString(1));
                }
                s.execute("DELETE FROM business.table_permissions WHERE user_id=2");
                try (var r = s.executeQuery("SELECT count(*) FROM business.row_permissions")) {
                    r.next();
                    assertEquals(1, r.getInt(1));
                }
            }
        }
    }
}
