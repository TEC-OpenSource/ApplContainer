package dev.applcontainer;

import static org.junit.jupiter.api.Assertions.*;

import dev.applcontainer.data.DataService;
import dev.applcontainer.data.Records.Change;
import dev.applcontainer.schema.SchemaService;
import dev.applcontainer.schema.SchemaService.AlterRequest;
import dev.applcontainer.sql.QueryService;
import dev.applcontainer.table.TableService;
import dev.applcontainer.web.Problem;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.nio.file.*;
import java.sql.*;
import java.time.Duration;
import java.util.List;
import java.util.Map;

class SharedSchemaTest {
    @TempDir Path dir;

    @ParameterizedTest(name = "Flyway={0}, single schema={1}")
    @CsvSource({"false,true", "true,true", "false,false", "true,false"})
    void postgres(boolean flyway, boolean single) throws Exception {
        try (var db = new GenericContainer<>("postgres:18.7-trixie")
                .withEnv("POSTGRES_PASSWORD", "test-root")
                .withEnv("POSTGRES_DB", "work")
                .withEnv("DDL_PASSWORD", "test-pass")
                .withEnv("APP_PASSWORD", "test-pass")
                .withEnv("QUERY_PASSWORD", "test-pass")
                .withEnv("CRUD_PASSWORD", "test-pass")
                .withEnv("MIGRATION_PASSWORD", "test-pass")
                .withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2))) {
            db.start();
            check(db, "jdbc:postgresql://" + db.getHost() + ":" + db.getMappedPort(5432) + "/work", false, flyway, single);
        }
    }

    @ParameterizedTest(name = "Flyway={0}, single schema={1}")
    @CsvSource({"false,true", "true,true", "false,false", "true,false"})
    void mysql(boolean flyway, boolean single) throws Exception {
        try (var db = new GenericContainer<>(System.getProperty("appl.test.mysql", "mysql:9.7.4.1"))
                .withEnv("MYSQL_ROOT_PASSWORD", "test-root")
                .withEnv("MYSQL_ROOT_HOST", "%")
                .withExposedPorts(3306)
                .withCommand("--innodb-buffer-pool-size=64M", "--log-bin-trust-function-creators=ON")
                .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*\\n", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)))) {
            db.start();
            check(db, MysqlPlatformTest.url(db), true, flyway, single);
        }
    }

    private void install(GenericContainer<?> db, boolean mysql, String name) throws Exception {
        db.copyFileToContainer(MountableFile.forHostPath(dir.resolve("sql").resolve(name), 0644), "/tmp/install.sql");
        var result = db.execInContainer("sh", "-ec", (mysql
                ? "MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot < "
                : "psql -X -v ON_ERROR_STOP=1 -U postgres -d work -f ") + "/tmp/install.sql");
        assertEquals(0, result.getExitCode(), result.getStderr());
    }

    private void check(GenericContainer<?> db, String url, boolean mysql, boolean flyway, boolean single) throws Exception {
        String engine = mysql ? "mysql" : "postgres";
        Path settings = prepare(engine, flyway, single);
        initialize(db, url, mysql, flyway, single);
        verify(url, mysql, single, settings, flyway ? "app_user" : "TESTDB");
    }

    private Path prepare(String engine, boolean flyway, boolean single) throws Exception {
        Path settings = dir.resolve("application.properties");
        StringBuilder mappings = new StringBuilder(single ? "DB_SCHEMA=TEST_DB\n" : "DB_SCHEMA=\n");
        for (String line : Files.readAllLines(Path.of("db.properties.example"))) {
            if (!line.matches("[a-z_]+=.*")) continue;
            String key = line.split("=")[0];
            String value = switch (key) {
                case "hr_data", "policy_data", "log_data" -> single ? key : key.toUpperCase(java.util.Locale.ROOT);
                case "table_data" -> single ? key : "TEST_DB";
                case "users" -> "TABLE";
                case "table_registry" -> "Registry";
                default -> key.toUpperCase(java.util.Locale.ROOT);
            };
            mappings.append(key).append('=').append(value).append('\n');
        }
        if (!flyway)
            mappings.append("APP_USER=TESTDB\nCRUD_USER=crud_user\nQUERY_USER=query_user\nDDL_USER=ddl_user\n");
        var config = Files.writeString(dir.resolve("names"), mappings);
        var process = new ProcessBuilder("python3", "-B", "-c", """
                import runpy, sys
                from pathlib import Path
                sys.path.insert(0, 'scripts')
                from credentials import native_mapping
                engine, config, output, settings, flyway = sys.argv[1:]
                setup = runpy.run_path('scripts/configure-db.py')
                if flyway == 'true':
                    site = Path(settings).parent / 'site'
                    setup['configure'](engine, Path(config), Path(output), 'dba')
                    setup['configure'](engine, Path(config), site, 'application')
                    for path in (site/'templates').glob('V*.sql'):
                        text = path.read_text()
                        for key, role in setup['LOGINS'].items():
                            text = text.replace('@' + key + '@', role)
                        path.write_text(text)
                    Path(settings).write_text((site/'application.properties').read_text())
                    sys.exit(0)
                setup['configure'](engine, Path(config), Path(output), 'native')
                names = dict(line.split('=') for line in Path(config).read_text().splitlines()
                             if line.split("=")[0] not in setup["LOGINS"])
                Path(settings).write_text(native_mapping(engine, names))
                """, engine, config.toString(), dir.resolve("sql").toString(), settings.toString(), Boolean.toString(flyway))
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
        return settings;
    }

    private String users(boolean mysql, boolean single) {
        String quote = mysql ? "`" : "\"";
        return quote + (single ? "TEST_DB" : "HR_DATA") + quote + "." + quote + "TABLE" + quote;
    }

    private void initialize(GenericContainer<?> db, String url, boolean mysql, boolean flyway, boolean single)
            throws Exception {
        try (var conn = DriverManager.getConnection(url, mysql ? "root" : "postgres", "test-root");
                var sql = conn.createStatement()) {
            if (single) sql.execute(mysql ? "CREATE DATABASE TEST_DB COLLATE utf8mb4_0900_bin" : "CREATE SCHEMA \"TEST_DB\"");
            if (flyway) {
                if (mysql)
                    for (String user : List.of("app_user", "ddl_user", "query_user", "crud_user", "migration_user"))
                        sql.execute("CREATE USER '" + user + "'@'%' IDENTIFIED BY 'test-pass'");
                install(db, mysql, mysql ? "dba/mysql.sql" : "init/01-roles.sql");
            } else {
                install(db, mysql, "01-accounts.sql");
                for (String user : List.of("TESTDB", "ddl_user", "query_user", "crud_user"))
                    sql.execute(mysql ? "ALTER USER '" + user + "'@'%' IDENTIFIED BY 'test-pass'"
                            : "ALTER ROLE \"" + user + "\" PASSWORD 'test-pass'");
                install(db, mysql, "02-create.sql");
                install(db, mysql, "03-grant.sql");
                String hr = single ? "TEST_DB" : "HR_DATA";
                String policy = single ? "TEST_DB" : "POLICY_DATA";
                String[] required = mysql
                        ? new String[]{hr + ".EAI_SETTINGS", hr + ".IM_SETTINGS", policy + ".POLICY_LOCK"}
                        : new String[]{"\"" + hr + "\".\"EAI_SETTINGS\"", "\"" + hr + "\".\"IM_SETTINGS\""};
                for (String table : required) {
                    try (var rs = sql.executeQuery("SELECT count(*) FROM " + table)) {
                        assertTrue(rs.next());
                        assertEquals(0, rs.getInt(1));
                    }
                }
                install(db, mysql, "04-insert.sql");
                install(db, mysql, "05-check.sql");
                for (String table : required) {
                    try (var rs = sql.executeQuery("SELECT count(*) FROM " + table + " WHERE id=1")) {
                        assertTrue(rs.next());
                        assertEquals(1, rs.getInt(1));
                    }
                }
                sql.execute("INSERT INTO " + users(mysql, single) + "(username,password_hash,role,main_admin) VALUES ('admin','x','ADMIN',true)");
            }
            if (single) {
                try (var rs = sql.executeQuery("SELECT schema_name FROM information_schema.schemata WHERE schema_name"
                        + " IN ('table_data','hr_data','log_data','policy_data','init_system_data','init_table_data')")) {
                    assertFalse(rs.next());
                }
            }
        }
    }

    private void verify(String url, boolean mysql, boolean single, Path settings, String appLogin)
            throws Exception {
        try (var context = new SpringApplicationBuilder(Application.class).profiles("prototype")
                .run("--server.port=0", "--DB_URL=" + url, "--APPL_SITE_CONFIG=" + settings.toUri(),
                        "--APP_USER=" + appLogin, "--DDL_USER=ddl_user", "--QUERY_USER=query_user",
                        "--CRUD_USER=crud_user", "--MIGRATION_USER=migration_user", "--MIGRATION_PASSWORD=test-pass",
                        "--appl.db.migrations=filesystem:" + dir.resolve("site/templates"),
                        "--APP_PASSWORD=test-pass", "--DDL_PASSWORD=test-pass",
                        "--QUERY_PASSWORD=test-pass", "--CRUD_PASSWORD=test-pass", "--DB_POOL_SIZE=3")) {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("admin", null, List.of()));
            var service = context.getBean(SchemaService.class);
            var tables = context.getBean(TableService.class);
            var query = context.getBean(QueryService.class);
            assertTrue(tables.inventory().isEmpty());
            if (single) assertThrows(Problem.class, () -> service.register("TABLE"));
            assertThrows(Problem.class, () -> service.register("Registry"));
            assertThrows(Problem.class, () -> query.run("SELECT * FROM \"TEST_DB\".\"TABLE\""));
            String table = "\"TEST_DB\".\"ASSETS\"";
            long id = service.create("CREATE TABLE " + table + " (id INT PRIMARY KEY, label VARCHAR(30))");
            assertEquals(1, tables.inventory().size());
            if (mysql && single) {
                // Even a stale public registry record must not expose a system or work table.
                try (var conn = DriverManager.getConnection(url, "root", "test-root");
                        var sql = conn.createStatement()) {
                    sql.execute("INSERT INTO TEST_DB.Registry(table_name,relation_id,public_read)"
                            + " VALUES ('TABLE',TEST_DB.physical_id('TABLE'),true), ('appl_work_stage',1,true)");
                    try (var row = sql.executeQuery("SELECT id FROM TEST_DB.Registry WHERE table_name='TABLE'")) {
                        assertTrue(row.next());
                        long systemId = row.getLong(1);
                        assertThrows(Problem.class, () -> service.previewDrop(systemId));
                        assertThrows(Problem.class, () -> service.drop(systemId, new SchemaService.DropRequest("TABLE", "invalid")));
                        assertThrows(Problem.class, () -> tables.detail(systemId));
                        var data = context.getBean(DataService.class);
                        assertThrows(Problem.class, () -> data.page(systemId, null, 0));
                        assertThrows(Problem.class, () -> data.change(systemId, "INSERT",
                                new Change(1L, null, null, Map.of("username", "blocked"))));
                    }
                    assertEquals(1, tables.list().size());
                    assertThrows(Problem.class, () -> query.run("SELECT * FROM \"TEST_DB\".\"TABLE\""));
                    sql.execute("DELETE FROM TEST_DB.Registry WHERE table_name IN ('TABLE','appl_work_stage')");
                }
                for (String system : List.of("TABLE", "Registry", "AUDIT_LOG", "IM_SETTINGS", "USER_ATTRIBUTES",
                        "appl_work_stage", "appl_saved_old")) {
                    assertThrows(Problem.class, () -> service.register(system));
                    assertThrows(Problem.class, () -> service.create("CREATE TABLE " + system + " (id INT)"));
                    assertThrows(Problem.class, () -> query.run("SELECT * FROM \"TEST_DB\".\"" + system + "\""));
                    assertThrows(Problem.class, () -> query.run("SELECT a.* FROM ASSETS a LEFT JOIN \"TEST_DB\".\""
                            + system + "\" s ON a.id=s.id"));
                }
                assertThrows(Problem.class, () -> query.run("SELECT * FROM information_schema.tables"));
            }
            String change = "ALTER TABLE " + table + " ADD COLUMN amount INT";
            var preview = service.alter(id, new AlterRequest(change, false, null, null), false);
            service.alter(id, new AlterRequest(change, false, null, preview.token()), true);
            var data = context.getBean(DataService.class);
            long version = data.page(id, null, 0).version();
            var row = data.change(id, "INSERT", new Change(version, null, null,
                    Map.of("id", "1", "label", "ok", "amount", "42")));
            assertEquals(List.of(List.of("ok", "42")), query.run("SELECT label,amount FROM " + table).rows());
            if (mysql && single) {
                String addition = "ALTER TABLE " + table + " ADD COLUMN note VARCHAR(10)";
                var next = service.alter(id, new AlterRequest(addition, false, null, null), false);
                service.alter(id, new AlterRequest(addition, false, null, next.token()), true);
                assertEquals(List.of(List.of("ok", "42")), query.run("SELECT label,amount FROM " + table).rows());
                var page = data.page(id, null, 0);
                version = page.version();
                row = page.rows().getFirst();
            }
            var updated = data.editorUpdate(id, new Change(version, row.key(), row.revision(), Map.of("amount", "43")));
            var restored = data.undo(id, updated.undo());
            assertEquals("42", restored.values().get("amount"));
            data.change(id, "DELETE", new Change(version, restored.key(), restored.revision(), Map.of()));
            assertTrue(data.page(id, null, 0).rows().isEmpty());
            String quote = mysql ? "`" : "\"";
            String policy = single ? "TEST_DB" : "POLICY_DATA";
            String registry = quote + policy + quote + "." + quote + "Registry" + quote;
            try (var conn = DriverManager.getConnection(url, appLogin, "test-pass");
                    var sql = conn.createStatement();
                    var rs = sql.executeQuery("SELECT table_name FROM " + registry)) {
                assertTrue(rs.next());
                assertEquals("ASSETS", rs.getString(1));
                assertFalse(rs.next());
            }
            for (String example : List.of("test_groups.sql", "test_rows.sql")) {
                service.create(Files.readString(Path.of("example", "bulk", example)));
            }
            assertEquals(3, tables.inventory().size());
            assertTrue(query.run("SELECT * FROM test_rows").rows().isEmpty());
            if (!mysql) {
                var drop = service.previewDrop(id);
                assertEquals("ASSETS", drop.table());
                service.drop(id, new SchemaService.DropRequest(drop.table(), drop.token()));
                assertEquals(2, tables.inventory().size());
            }
            for (String role : List.of("ddl_user", "query_user", "crud_user"))
                try (var conn = DriverManager.getConnection(url, role, "test-pass");
                        var sql = conn.createStatement()) {
                    if (mysql) {
                        try (var grants = sql.executeQuery("SHOW GRANTS")) {
                            while (grants.next()) assertFalse(grants.getString(1).contains("GRANT OPTION"));
                        }
                        if (role.equals("ddl_user"))
                            assertThrows(SQLException.class, () ->
                                    sql.execute("GRANT SELECT ON TEST_DB.ASSETS TO query_user"));
                        if (role.equals("query_user"))
                            assertThrows(SQLException.class, () -> sql.execute("DELETE FROM TEST_DB.ASSETS WHERE FALSE"));
                    }
                    if (single && mysql) {
                        try (var active = sql.executeQuery("SELECT CURRENT_ROLE()")) {
                            assertTrue(active.next());
                            assertTrue(active.getString(1).contains(role.replace("_user", "_role")));
                        }
                        // A schema-wide SELECT allows direct reads. The WAS must deny the same tables.
                        sql.executeQuery("SELECT * FROM " + users(true, true) + " LIMIT 0").close();
                        try (var rs = sql.executeQuery("SELECT count(*) FROM information_schema.routines WHERE"
                                + " routine_schema='TEST_DB' AND routine_name='appl_table_access'")) {
                            assertTrue(rs.next());
                            assertEquals(0, rs.getInt(1));
                        }
                    } else {
                        if (role.equals("query_user"))
                            assertThrows(SQLException.class, () -> sql.execute("SELECT * FROM " + registry));
                        assertThrows(SQLException.class, () -> sql.execute("SELECT * FROM " + users(mysql, single)));
                    }
                }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
