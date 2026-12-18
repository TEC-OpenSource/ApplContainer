package dev.applcontainer;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.applcontainer.authorization.Access.EditMode;
import dev.applcontainer.authorization.PermissionService;
import dev.applcontainer.data.DataService;
import dev.applcontainer.data.Records.Change;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.schema.SchemaService;
import dev.applcontainer.sql.QueryService;
import dev.applcontainer.table.TableService;
import dev.applcontainer.web.Problem;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.*;
import java.sql.*;
import java.time.Duration;
import java.util.*;

class MysqlDbaTest {
    @TempDir Path dir;

    private void generate(String folder, String... arguments) throws Exception {
        var args = new ArrayList<>(List.of("python3", "-B", "scripts/configure-db.py", "mysql",
                "--names", dir.resolve("db.properties").toString(), "--output", dir.resolve(folder).toString()));
        args.addAll(List.of(arguments));
        var process = new ProcessBuilder(args).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
    }

    private void install(GenericContainer<?> db, String name, String login) throws Exception {
        db.copyFileToContainer(MountableFile.forHostPath(dir.resolve(name), 0644), "/tmp/install.sql");
        var result = db.execInContainer("sh", "-ec", "MYSQL_PWD=test-pass mysql -u " + login + " < /tmp/install.sql");
        assertEquals(0, result.getExitCode(), name + " " + result.getStderr());
    }

    private Path settings(String accounts) throws Exception {
        Files.writeString(dir.resolve("db.properties"), """
                DB_SCHEMA=LAB01
                users=SiteUsers
                row_edit_grants=RowRules
                update_undo=UndoData
                table_registry=Registry
                """ + accounts);
        var prepare = new ProcessBuilder("python3", "-B", "-c", """
                import sys
                from pathlib import Path
                sys.path.insert(0,'scripts')
                from credentials import native_values, NATIVE_SETTINGS, RUNTIME_FIELDS
                d=Path(sys.argv[1])
                values,_=native_values((d/'db.properties').read_text(), 'mysql', {})
                (d/'native.properties').write_text(values[NATIVE_SETTINGS]+''.join(k+'='+values[k]+'\\n' for k in RUNTIME_FIELDS))
                """, dir.toString()).redirectErrorStream(true).start();
        String output = new String(prepare.getInputStream().readAllBytes());
        assertEquals(0, prepare.waitFor(), output);
        return dir.resolve("native.properties");
    }

    @Test
    void independentLoginsWithExistingMysqlObjects() throws Exception {
        editorSettings("SiteLogin", "SiteOwner", "SiteLogin", "SiteOwner");
        generate("setup", "--existing-accounts");
        generate("item", "--existing-accounts", "--business-table", "ITEMS", "--primary-key", "id");
        generate("logs", "--existing-accounts", "--business-table", "NOTES");
        var settings = settings("DB_OBJECTS_BY_DBA=true\nAPP_USER=SiteLogin\nAPP_PASSWORD=test-pass\n");
        try (var db = new GenericContainer<>("mysql:9.7.4.1")
                .withEnv("MYSQL_ROOT_PASSWORD", "test-root").withEnv("MYSQL_ROOT_HOST", "%")
                .withExposedPorts(3306)
                .withCommand("--innodb-buffer-pool-size=64M", "--log-bin-trust-function-creators=ON")
                .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*\\n", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)))) {
            db.start();
            String url = MysqlPlatformTest.url(db);
            try (var root = DriverManager.getConnection(url, "root", "test-root");
                    var sql = root.createStatement()) {
                sql.execute("CREATE DATABASE LAB01 COLLATE utf8mb4_0900_bin");
                sql.execute("CREATE DATABASE OTHER01");
                sql.execute("CREATE TABLE OTHER01.ITEMS(id int)");
                sql.execute("CREATE USER SiteOwner IDENTIFIED BY 'test-pass', SiteLogin IDENTIFIED BY 'test-pass'");
                sql.execute("CREATE USER SiteBuilder IDENTIFIED BY 'test-pass', SiteReader IDENTIFIED BY 'test-pass'");
                sql.execute("CREATE ROLE SiteRole, BuilderRole");
                sql.execute("GRANT SELECT, EXECUTE ON LAB01.* TO SiteReader");
                sql.execute("GRANT SELECT,INSERT,UPDATE,DELETE,EXECUTE,CREATE,ALTER,DROP,TRIGGER,LOCK TABLES"
                        + " ON LAB01.* TO BuilderRole");
                sql.execute("GRANT BuilderRole TO SiteBuilder");
                sql.execute("SET DEFAULT ROLE BuilderRole TO SiteBuilder");
                sql.execute("GRANT ALL PRIVILEGES ON LAB01.* TO SiteOwner");
                for (String name : List.of("LAB01", "OTHER01"))
                    sql.execute("GRANT SELECT,INSERT,UPDATE,DELETE,EXECUTE ON " + name + ".* TO SiteRole");
                sql.execute("GRANT SiteRole TO SiteLogin");
                sql.execute("SET DEFAULT ROLE SiteRole TO SiteLogin");
            }
            install(db, "setup/02-create.sql", "SiteOwner");
            install(db, "setup/04-insert.sql", "SiteOwner");
            install(db, "setup/05-check.sql", "SiteLogin");
            try (var owner = DriverManager.getConnection(url, "SiteOwner", "test-pass");
                    var sql = owner.createStatement()) {
                sql.execute("CREATE TABLE LAB01.ITEMS(id int primary key, label varchar(40))");
                sql.execute("CREATE TABLE LAB01.NOTES(label varchar(40))");
                sql.execute("CREATE TABLE LAB01.HIDDEN(id int primary key)");
                install(db, "item/triggers.sql", "SiteOwner");
                install(db, "logs/triggers.sql", "SiteOwner");
                try (var service = DriverManager.getConnection(url, "SiteLogin", "test-pass");
                        var stmt = service.createStatement()) {
                    assertThrows(SQLException.class, () -> stmt.execute("CREATE TABLE LAB01.denied(k int)"));
                    assertThrows(SQLException.class, () -> stmt.execute("ALTER TABLE LAB01.ITEMS ADD v int"));
                    stmt.execute("INSERT INTO LAB01.SiteUsers(username,password_hash,role,main_admin) VALUES"
                            + " ('admin','x','ADMIN',true),('staff','x','USER',false)");
                }
                verify(db, url, settings, sql);
                verifyEditor(url, sql, "SiteLogin", "SiteOwner", "SiteLogin", "SiteOwner", "from_role");
                verifyEditor(url, sql, "SiteOwner", "SiteOwner", "SiteOwner", "SiteOwner", "from_direct_grant");
                verifyEditor(url, sql, "SiteLogin", "SiteLogin", "SiteOwner", "SiteOwner", "mixed_accounts");
                verifyEditor(url, sql, "SiteLogin", "SiteOwner", "SiteReader", "SiteBuilder", "role_ddl");
            }
        }
    }

    private void verify(GenericContainer<?> db, String url, Path settings, Statement owner) throws Exception {
        try (var context = new SpringApplicationBuilder(Application.class).profiles("prototype")
                .run("--server.port=0", "--DB_URL=" + url, "--APPL_SITE_CONFIG=" + settings.toUri(),
                        "--DB_POOL_SIZE=3")) {
            for (var store : context.getBeansOfType(Store.class).values()) {
                try (var conn = store.pool().getConnection(); var sql = conn.createStatement();
                        var rs = sql.executeQuery("SELECT CURRENT_USER(),CURRENT_ROLE()")) {
                    assertTrue(rs.next());
                    assertTrue(rs.getString(1).startsWith("SiteLogin@"));
                    assertTrue(rs.getString(2).contains("SiteRole"));
                }
            }
            var mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).apply(springSecurity()).build();
            String html = mvc.perform(get("/tables").servletPath("/tables").with(user("admin"))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertFalse(html.contains("ddl-tab") || html.contains("alter-panel"));
            assertTrue(html.contains("id=\"register\""));
            for (String suffix : List.of("", "/1/alter", "/1/alter/preview"))
                mvc.perform(post("/api/admin/tables" + suffix).with(user("admin")).with(csrf())
                        .contentType("application/json").content("{\"sql\":\"CREATE TABLE blocked (id INT)\"}"))
                        .andExpect(status().isForbidden());
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("admin", null, List.of()));
            var schema = context.getBean(SchemaService.class);
            var tables = context.getBean(TableService.class);
            var data = context.getBean(DataService.class);
            var permissions = context.getBean(PermissionService.class);
            var query = context.getBean(QueryService.class);
            assertEquals(List.of("ITEMS","NOTES"), tables.inventory().stream().map(t -> t.metadata().name()).toList());
            assertThrows(Problem.class, () -> schema.register("HIDDEN"));
            assertThrows(Problem.class, () -> schema.register("SiteUsers"));
            long id = schema.register("ITEMS");
            assertFalse(tables.detail(schema.register("NOTES")).readOnlyReason().isBlank());
            assertThrows(Problem.class, () -> query.run("SELECT * FROM \"OTHER01\".\"ITEMS\""));
            assertThrows(Problem.class, () -> query.run("SELECT * FROM \"LAB01\".\"SiteUsers\""));
            var row = data.change(id, "INSERT", new Change(1, null, null, Map.of("id","1","label","old")));
            assertEquals(List.of(List.of("old")), query.run("SELECT label FROM \"ITEMS\"").rows());
            permissions.change(id, new PermissionService.Grant(2, null, true));
            permissions.editMode(id, new PermissionService.ModeChange(EditMode.ATTRIBUTE, EditMode.ROW));
            permissions.assignRow(id, new PermissionService.RowChange(2, "1", 1), false);
            var update = data.editorUpdate(id, new Change(1, row.key(), row.revision(), Map.of("label","new")));
            var restored = data.undo(id, update.undo());
            assertEquals("old", restored.values().get("label"));
            var again = data.editorUpdate(id, new Change(1, row.key(), restored.revision(), Map.of("label","new")));
            owner.execute("UPDATE LAB01.ITEMS SET label='other' WHERE id=1");
            owner.execute("UPDATE LAB01.ITEMS SET label='new' WHERE id=1");
            assertThrows(Problem.class, () -> data.undo(id, again.undo()));
            assertEquals(1, permissions.permissions(id).rowGrants().size());
            owner.execute("UPDATE LAB01.ITEMS SET id=2 WHERE id=1");
            assertTrue(permissions.permissions(id).rowGrants().isEmpty());
            var current = data.page(id, null, 0).rows().getFirst();
            permissions.assignRow(id, new PermissionService.RowChange(2, "2", 1), false);
            data.change(id, "DELETE", new Change(1, current.key(), current.revision(), Map.of()));
            assertTrue(data.page(id, null, 0).rows().isEmpty());
            assertTrue(permissions.permissions(id).rowGrants().isEmpty());
            try (var audit = owner.executeQuery("SELECT count(distinct operation) FROM LAB01.audit_log"
                    + " WHERE operation IN ('REGISTER','INSERT','UPDATE','DELETE')")) {
                assertTrue(audit.next());
                assertEquals(4, audit.getInt(1));
            }
            String trigger;
            try (var rs = owner.executeQuery("SELECT trigger_name FROM information_schema.triggers"
                    + " WHERE trigger_schema='LAB01' AND event_object_table='ITEMS' AND event_manipulation='DELETE'")) {
                assertTrue(rs.next());
                trigger = rs.getString(1);
            }
            assertTrue(trigger.matches("appl_delete_[0-9a-f_]+"));
            owner.execute("DROP TRIGGER LAB01." + trigger);
            assertThrows(Problem.class, () -> query.run("SELECT * FROM \"ITEMS\""));
            assertThrows(Problem.class, () -> schema.register("ITEMS"));
            assertEquals(1, tables.list().size());
            owner.execute("DROP TABLE LAB01.ITEMS");
            owner.execute("CREATE TABLE LAB01.ITEMS(id int primary key, label varchar(40))");
            assertThrows(Problem.class, () -> data.page(id, null, 0));
            generate("replacement", "--business-table", "ITEMS", "--primary-key", "id");
            install(db, "replacement/triggers.sql", "SiteOwner");
            assertThrows(Problem.class, () -> data.page(id, null, 0));
            assertNotEquals(id, schema.register("ITEMS"));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private JsonNode postSql(MockMvc mvc, String path, Map<String, Object> body) throws Exception {
        var mapper = new ObjectMapper();
        var response = mvc.perform(post("/api/admin/tables" + path).with(user("admin")).with(csrf())
                .contentType("application/json").content(mapper.writeValueAsBytes(body)))
                .andReturn().getResponse();
        assertEquals(200, response.getStatus(), response.getContentAsString());
        return mapper.readTree(response.getContentAsByteArray());
    }

    private void alter(MockMvc mvc, long id, String sql) throws Exception {
        String base = "/" + id + "/alter";
        var preview = postSql(mvc, base + "/preview", Map.of("sql", sql));
        assertFalse(preview.get("resets").asBoolean());
        postSql(mvc, base, Map.of("sql", sql, "token", preview.get("token").asString()));
    }

    private Path editorSettings(String app, String crud, String reader, String ddl) throws Exception {
        return settings("APP_USER=" + app + "\nAPP_PASSWORD=test-pass\nQUERY_USER=" + reader
                + "\nQUERY_PASSWORD=test-pass\nCRUD_USER=" + crud + "\nCRUD_PASSWORD=test-pass\nDDL_USER=" + ddl
                + "\nDDL_PASSWORD=test-pass\n");
    }

    private void verifyEditor(String url, Statement owner, String app, String crud, String reader,
            String ddl, String name) throws Exception {
        var config = editorSettings(app, crud, reader, ddl);
        var accounts = Map.of("app", app, "reader", reader, "crud", crud, "ddl", ddl);
        try (var context = new SpringApplicationBuilder(Application.class).profiles("prototype")
                .run("--server.port=0", "--DB_URL=" + url, "--APPL_SITE_CONFIG=" + config.toUri(), "--DB_POOL_SIZE=3")) {
            for (var pool : accounts.keySet()) {
                String expected = accounts.get(pool);
                var store = context.getBean(pool, Store.class);
                try (var conn = store.pool().getConnection(); var sql = conn.createStatement();
                        var result = sql.executeQuery("SELECT CURRENT_USER(),CURRENT_ROLE()")) {
                    assertTrue(result.next());
                    assertTrue(result.getString(1).startsWith(expected + "@"));
                    assertEquals(Set.of("SiteOwner","SiteReader").contains(expected), result.getString(2).equals("NONE"));
                    assertEquals(pool.equals("reader"), conn.isReadOnly());
                }
            }
            var mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).apply(springSecurity()).build();
            String html = mvc.perform(get("/tables").servletPath("/tables").with(user("admin")))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertTrue(html.contains("ddl-tab") && html.contains("alter-panel"));
            mvc.perform(post("/api/admin/tables").with(user("staff")).with(csrf())
                    .contentType("application/json").content("{\"sql\":\"CREATE TABLE forbidden (id INT)\"}"))
                    .andExpect(status().isForbidden());
            long id = postSql(mvc, "", Map.of("sql", "CREATE TABLE " + name
                    + " (id INT PRIMARY KEY, label VARCHAR(20))")).get("id").asLong();
            owner.execute("INSERT INTO LAB01." + name + " VALUES(7,'original')");
            alter(mvc, id, "ALTER TABLE " + name + " ADD COLUMN note VARCHAR(64)");
            alter(mvc, id, "ALTER TABLE " + name + " RENAME COLUMN id TO item_id");
            var tables = context.getBean(TableService.class);
            var data = context.getBean(DataService.class);
            var query = context.getBean(QueryService.class);
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("admin", null, List.of()));
            var page = data.page(id, null, 0);
            assertEquals(3, page.version());
            assertEquals("item_id", tables.detail(id).metadata().primary().getFirst().name());
            var row = page.rows().getFirst();
            var changed = data.editorUpdate(id, new Change(page.version(), row.key(), row.revision(), Map.of("label","changed")));
            var restored = data.undo(id, changed.undo());
            assertEquals("original", restored.values().get("label"));
            var next = data.editorUpdate(id, new Change(page.version(), restored.key(), restored.revision(), Map.of("label","next")));
            owner.execute("UPDATE LAB01." + name + " SET label='other' WHERE item_id=7");
            owner.execute("UPDATE LAB01." + name + " SET label='next' WHERE item_id=7");
            assertThrows(Problem.class, () -> data.undo(id, next.undo()));
            owner.execute("UPDATE LAB01." + name + " SET label='original' WHERE item_id=7");
            assertEquals(List.of(List.of("7","original")), query.run("SELECT item_id,label FROM " + name).rows());
            assertThrows(Problem.class, () -> query.run("SELECT * FROM \"SiteUsers\""));
            assertThrows(Problem.class, () -> query.run("DELETE FROM " + name));
            var duplicate = assertThrows(DataAccessException.class,
                    () -> context.getBean(SchemaService.class).create("CREATE TABLE " + name + "(a int)"));
            assertEquals("42S01", ((SQLException) duplicate.getMostSpecificCause()).getSQLState());
            var existing = tables.list().stream().filter(e -> e.name().equals("ITEMS")).findFirst().orElseThrow();
            if (name.equals("from_role")) {
                alter(mvc, existing.id(), "ALTER TABLE \"ITEMS\" ADD COLUMN extra INT");
                long archive = postSql(mvc, "", Map.of("sql", "CREATE TABLE archive_rows (label TEXT)")).get("id").asLong();
                alter(mvc, archive, "ALTER TABLE archive_rows ADD COLUMN extra INT");
            }
            try (var rs = owner.executeQuery("SELECT count(*) FROM information_schema.tables WHERE table_schema='LAB01'"
                    + " AND LEFT(table_name,10)='appl_work_'")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
