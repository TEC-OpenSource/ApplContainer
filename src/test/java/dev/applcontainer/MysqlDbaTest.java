package dev.applcontainer;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.applcontainer.audit.EventContext;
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
                audit_log=SiteLog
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
    void webTablesWithoutTriggersOrRoutinePrivileges() throws Exception {
        var config = settings("""
                DB_USE_TRIGGERS=false
                APP_USER=SiteLogin
                APP_PASSWORD=test-pass
                CRUD_USER=SiteWriter
                CRUD_PASSWORD=test-pass
                QUERY_USER=SiteReader
                QUERY_PASSWORD=test-pass
                DDL_USER=SiteBuilder
                DDL_PASSWORD=test-pass
                """);
        generate("setup", "--existing-accounts");
        try (var db = new GenericContainer<>(System.getProperty("appl.test.mysql", "mysql:9.7.4.1"))
                .withEnv("MYSQL_ROOT_PASSWORD", "test-root").withEnv("MYSQL_ROOT_HOST", "%")
                .withExposedPorts(3306)
                .withCommand("--innodb-buffer-pool-size=64M", "--log-bin-trust-function-creators=OFF")
                .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*\\n", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)))) {
            db.start();
            String url = MysqlPlatformTest.url(db);
            try (var root = DriverManager.getConnection(url, "root", "test-root");
                    var sql = root.createStatement()) {
                sql.execute("CREATE DATABASE LAB01 COLLATE utf8mb4_0900_bin");
                sql.execute("CREATE USER SiteBuilder IDENTIFIED BY 'test-pass', SiteLogin IDENTIFIED BY 'test-pass',"
                        + " SiteWriter IDENTIFIED BY 'test-pass', SiteReader IDENTIFIED BY 'test-pass'");
                sql.execute("GRANT SELECT,INSERT,UPDATE,DELETE,CREATE,ALTER,REFERENCES,INDEX ON LAB01.* TO SiteBuilder");
                sql.execute("GRANT SELECT,INSERT,UPDATE,DELETE ON LAB01.* TO SiteLogin,SiteWriter");
                sql.execute("GRANT SELECT ON LAB01.* TO SiteReader");
                install(db, "setup/02-create.sql", "SiteBuilder");
                install(db, "setup/04-insert.sql", "SiteBuilder");
                install(db, "setup/05-check.sql", "SiteLogin");
                sql.execute("REVOKE REFERENCES,INDEX ON LAB01.* FROM SiteBuilder");
                sql.execute("INSERT INTO LAB01.SiteUsers(username,password_hash,role,main_admin) VALUES"
                        + " ('admin','x','ADMIN',true),('staff','x','USER',false)");
                sql.execute("CREATE TABLE LAB01.Existing(id INT PRIMARY KEY) COMMENT='Keep this'");
                sql.execute("CREATE TABLE LAB01.NonTransactional(id INT PRIMARY KEY) ENGINE=MEMORY");
                try (var context = new SpringApplicationBuilder(Application.class).profiles("prototype")
                        .run("--server.port=0", "--DB_URL=" + url, "--APPL_SITE_CONFIG=" + config.toUri(), "--DB_POOL_SIZE=3")) {
                    var mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                            .addFilters(context.getBean(EventContext.class)).apply(springSecurity()).build();
                    var html = mvc.perform(get("/tables").servletPath("/tables").with(user("admin")))
                            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
                    assertTrue(html.contains("ddl-tab") && html.contains("alter-tab") && html.contains("WAS에서만"));
                    long id = postSql(mvc, "", Map.of("sql",
                            "CREATE TABLE LAB01.Lots (id INT PRIMARY KEY, label VARCHAR(40))")).get("id").asLong();
                    var data = context.getBean(DataService.class);
                    var schema = context.getBean(SchemaService.class);
                    var permissions = context.getBean(PermissionService.class);
                    SecurityContextHolder.getContext().setAuthentication(
                            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
                    var inventory = context.getBean(TableService.class).inventory();
                    assertEquals(List.of("Existing", "Lots"), inventory.stream().map(t -> t.metadata().name()).toList());
                    assertThrows(Problem.class, () -> schema.register("NonTransactional"));
                    assertTrue(schema.register("Existing") > 0);
                    assertEquals(List.of("Existing", "Lots"), context.getBean(TableService.class).list().stream()
                            .map(e -> e.name()).toList());
                    try (var r = sql.executeQuery("SELECT table_comment FROM information_schema.tables"
                            + " WHERE table_schema='LAB01' AND table_name='Existing'")) {
                        assertTrue(r.next());
                        assertEquals("Keep this", r.getString(1));
                    }
                    assertThrows(Problem.class, () -> schema.register("SiteUsers"));
                    long scratch = schema.create("CREATE TABLE LAB01.DropCheck(id INT PRIMARY KEY)");
                    var drop = schema.previewDrop(scratch);
                    assertEquals("DROP TABLE `LAB01`.`DropCheck`;", drop.sql());
                    var confirm = new SchemaService.DropRequest(drop.table(), drop.token());
                    assertThrows(DataAccessException.class, () -> schema.drop(scratch, confirm));
                    sql.execute("GRANT DROP ON LAB01.DropCheck TO SiteBuilder");
                    schema.drop(scratch, confirm);
                    assertThrows(Problem.class, () -> schema.previewDrop(scratch));
                    var row = data.change(id, "INSERT", new Change(1, null, null, Map.of("id","1","label","old")));
                    permissions.change(id, new PermissionService.Grant(2, null, true));
                    permissions.editMode(id, new PermissionService.ModeChange(EditMode.ATTRIBUTE, EditMode.ROW));
                    permissions.assignRow(id, new PermissionService.RowChange(2, "1", 1), false);
                    var changed = data.editorUpdate(id, new Change(1, row.key(), row.revision(), Map.of("label","new")));
                    var restored = data.undo(id, changed.undo());
                    assertEquals("old", restored.values().get("label"));
                    var again = data.editorUpdate(id, new Change(1, row.key(), restored.revision(), Map.of("label","new")));
                    var other = data.change(id, "UPDATE", new Change(1, row.key(), again.revision(), Map.of("label","other")));
                    var current = data.change(id, "UPDATE", new Change(1, row.key(), other.revision(), Map.of("label","new")));
                    assertThrows(Problem.class, () -> data.undo(id, again.undo()));
                    assertEquals(1, permissions.permissions(id).rowGrants().size());
                    sql.execute("REVOKE INSERT ON LAB01.* FROM SiteWriter");
                    try {
                        assertThrows(DataAccessException.class, () -> data.change(id, "DELETE",
                                new Change(1, row.key(), current.revision(), Map.of())));
                        assertEquals(1, permissions.permissions(id).rowGrants().size());
                        assertEquals(1, data.page(id, null, 0).rows().size());
                    } finally {
                        sql.execute("GRANT INSERT ON LAB01.* TO SiteWriter");
                    }
                    data.change(id, "DELETE", new Change(1, row.key(), current.revision(), Map.of()));
                    for (String key : List.of("1", "2"))
                        data.change(id, "INSERT", new Change(1, null, null, Map.of("id",key,"label","old")));
                    assertTrue(permissions.permissions(id).rowGrants().isEmpty());
                    String update = "UPDATE Lots SET label='new' WHERE label='old'";
                    var preview = data.previewSql(id, new DataService.SqlInput(1, update));
                    var bulk = data.applyBulk(id, new DataService.BulkApply(1, update, preview.bulk().confirmation()));
                    assertEquals(2, data.undoBulk(id, bulk.undo()));
                    var repeated = data.previewSql(id, new DataService.SqlInput(1, update));
                    var stale = data.applyBulk(id, new DataService.BulkApply(1, update, repeated.bulk().confirmation()));
                    var second = data.page(id, null, 0).rows().getLast();
                    var temp = data.change(id, "UPDATE", new Change(1, second.key(), second.revision(), Map.of("label","temp")));
                    data.change(id, "UPDATE", new Change(1, second.key(), temp.revision(), Map.of("label","new")));
                    assertThrows(Problem.class, () -> data.undoBulk(id, stale.undo()));
                    assertEquals(List.of(List.of("new"), List.of("new")),
                            context.getBean(QueryService.class).run("SELECT label FROM Lots").rows());
                    alter(mvc, id, "ALTER TABLE Lots ADD COLUMN note VARCHAR(64)");
                    SecurityContextHolder.getContext().setAuthentication(
                            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
                    permissions.assignRow(id, new PermissionService.RowChange(2, "1", 2), false);
                    String change = "ALTER TABLE Lots RENAME COLUMN id TO lot_id";
                    var plan = schema.alter(id, new SchemaService.AlterRequest(change, false, null, null), false);
                    var apply = new SchemaService.AlterRequest(change, false, null, plan.token());
                    sql.execute("REVOKE ALTER ON LAB01.* FROM SiteBuilder");
                    try {
                        assertThrows(DataAccessException.class, () -> schema.alter(id, apply, true));
                        assertEquals(2, data.page(id, null, 0).version());
                        assertEquals(1, permissions.permissions(id).rowGrants().size());
                    } finally {
                        sql.execute("GRANT ALTER ON LAB01.* TO SiteBuilder");
                    }
                    sql.execute("REVOKE DELETE ON LAB01.* FROM SiteBuilder");
                    try {
                        assertThrows(DataAccessException.class, () -> schema.alter(id, apply, true));
                        assertThrows(Problem.class, () -> data.page(id, null, 0));
                        try (var r = sql.executeQuery("SELECT lot_id FROM LAB01.Lots ORDER BY lot_id")) {
                            assertTrue(r.next());
                            assertEquals(1, r.getInt(1));
                        }
                    } finally {
                        sql.execute("GRANT DELETE ON LAB01.* TO SiteBuilder");
                    }
                    long archive = postSql(mvc, "", Map.of("sql", "CREATE TABLE Notes (label TEXT)")).get("id").asLong();
                    alter(mvc, archive, "ALTER TABLE Notes ADD COLUMN extra INT");
                    long sample = postSql(mvc, "", Map.of("sql",
                            "CREATE TABLE Samples (ID INT PRIMARY KEY, NOTE VARCHAR(20), CODE INT)")).get("id").asLong();
                    ownerlessAlterChecks(mvc, sql, sample);
                } finally {
                    SecurityContextHolder.clearContext();
                }
                try (var context = new SpringApplicationBuilder(Application.class).profiles("prototype")
                        .run("--server.port=0", "--DB_URL=" + url, "--APPL_SITE_CONFIG=" + config.toUri(), "--DB_POOL_SIZE=3")) {
                    SecurityContextHolder.getContext().setAuthentication(
                            new UsernamePasswordAuthenticationToken("admin", null, List.of()));
                    var query = context.getBean(QueryService.class);
                    assertEquals(List.of(List.of("1","new"), List.of("2","new")),
                            query.run("SELECT lot_id,label FROM LAB01.Lots ORDER BY lot_id").rows());
                    assertThrows(Problem.class, () -> query.run("SELECT * FROM LAB01.SiteUsers"));
                    try (var r = sql.executeQuery("SELECT metadata_version,(SELECT COUNT(*) FROM LAB01.RowRules)"
                            + " FROM LAB01.Registry WHERE table_name='Lots'")) {
                        assertTrue(r.next());
                        assertEquals(3, r.getInt(1));
                        assertEquals(0, r.getInt(2));
                    }
                    try (var r = sql.executeQuery("SELECT COUNT(*) FROM LAB01.SiteLog WHERE result='RECOVERED'"
                            + " AND target_name='Lots' AND actor_role='SYSTEM'")) {
                        assertTrue(r.next());
                        assertEquals(1, r.getInt(1));
                    }
                    var tables = context.getBean(TableService.class);
                    assertTrue(tables.list().stream().anyMatch(e -> e.name().equals("Lots")));
                    sql.execute("DROP TABLE LAB01.Lots");
                    sql.execute("CREATE TABLE LAB01.Lots(lot_id INT PRIMARY KEY, label VARCHAR(41), note VARCHAR(64))");
                    assertFalse(tables.list().stream().anyMatch(e -> e.name().equals("Lots")));
                    assertThrows(Problem.class, () -> query.run("SELECT * FROM Lots"));
                } finally {
                    SecurityContextHolder.clearContext();
                }
                for (String check : List.of("information_schema.triggers WHERE trigger_schema='LAB01'",
                        "information_schema.routines WHERE routine_schema='LAB01'",
                        "information_schema.tables WHERE table_schema='LAB01' AND LEFT(table_name,10)='appl_work_'")) {
                    try (var r = sql.executeQuery("SELECT count(*) FROM " + check)) {
                        assertTrue(r.next());
                        assertEquals(0, r.getInt(1));
                    }
                }
            }
        }
    }

    private void ownerlessAlterChecks(MockMvc mvc, Statement sql, long id) throws Exception {
        sql.execute("INSERT INTO LAB01.Samples VALUES (1,'alpha',9),(2,NULL,9)");
        var path = "/" + id + "/alter";
        for (String clause : List.of("ALTER COLUMN NOTE TYPE VARCHAR(3)", "ALTER COLUMN NOTE SET NOT NULL",
                "ADD CONSTRAINT unique_code UNIQUE(CODE)", "ADD COLUMN required_code INT NOT NULL")) {
            mvc.perform(post("/api/admin/tables" + path + "/preview").with(user("admin")).with(csrf())
                    .contentType("application/json").content(new ObjectMapper().writeValueAsBytes(
                            Map.of("sql", "ALTER TABLE Samples " + clause)))).andExpect(status().isBadRequest());
        }
        alter(mvc, id, "ALTER TABLE Samples ALTER COLUMN NOTE TYPE VARCHAR(12)");
        alter(mvc, id, "ALTER TABLE Samples ADD CONSTRAINT unique_note UNIQUE(NOTE)");
        alter(mvc, id, "ALTER TABLE Samples DROP CONSTRAINT unique_note");
        String drop = "ALTER TABLE Samples DROP COLUMN NOTE";
        var plan = postSql(mvc, path + "/preview", Map.of("sql", drop));
        assertTrue(plan.get("requiresConfirmation").asBoolean());
        assertEquals(1, plan.get("discardedValues").asLong());
        postSql(mvc, path, Map.of("sql", drop, "confirmation", "Samples", "token", plan.get("token").asString()));
        try (var r = sql.executeQuery("SELECT COUNT(*),SUM(CODE) FROM LAB01.Samples")) {
            assertTrue(r.next());
            assertEquals(2, r.getInt(1));
            assertEquals(18, r.getInt(2));
        }
    }

    @Test
    void independentLoginsWithExistingMysqlObjects() throws Exception {
        editorSettings("SiteLogin", "SiteOwner", "SiteLogin", "SiteOwner");
        generate("setup", "--existing-accounts");
        generate("item", "--existing-accounts", "--business-table", "ITEMS", "--primary-key", "id");
        generate("logs", "--existing-accounts", "--business-table", "NOTES");
        var settings = settings("DB_OBJECTS_BY_DBA=true\nAPP_USER=SiteLogin\nAPP_PASSWORD=test-pass\n");
        try (var db = new GenericContainer<>(System.getProperty("appl.test.mysql", "mysql:9.7.4.1"))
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
                sql.execute("GRANT SELECT,INSERT,UPDATE,DELETE,EXECUTE,CREATE,ALTER,TRIGGER"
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
                generate("prepared", "--existing-accounts", "--business-table", "HIDDEN", "--primary-key", "id");
                install(db, "prepared/triggers.sql", "SiteOwner");
                verifyEditor(url, sql, "SiteLogin", "SiteOwner", "SiteLogin", "SiteOwner", "from_role");
                verifyEditor(url.replace("/?", "/LAB01?"), sql, "SiteOwner", "SiteOwner", "SiteOwner", "SiteOwner", "Lot_42");
                verifyEditor(url, sql, "SiteLogin", "SiteLogin", "SiteOwner", "SiteOwner", "mixed_accounts");
                verifyEditor(url, sql, "SiteLogin", "SiteOwner", "SiteReader", "SiteBuilder", "role_ddl");
                verifyWasSwitch(url, sql);
            }
        }
    }

    private void verifyWasSwitch(String url, Statement owner) throws Exception {
        var config = settings("""
                DB_USE_TRIGGERS=false
                APP_USER=SiteLogin
                APP_PASSWORD=test-pass
                CRUD_USER=SiteOwner
                CRUD_PASSWORD=test-pass
                QUERY_USER=SiteReader
                QUERY_PASSWORD=test-pass
                DDL_USER=SiteOwner
                DDL_PASSWORD=test-pass
                """);
        try (var root = DriverManager.getConnection(url, "root", "test-root")) {
            root.createStatement().execute("SET GLOBAL log_bin_trust_function_creators=OFF");
        }
        try (var context = new SpringApplicationBuilder(Application.class).profiles("prototype")
                .run("--server.port=0", "--DB_URL=" + url, "--APPL_SITE_CONFIG=" + config.toUri(), "--DB_POOL_SIZE=3")) {
            var mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).apply(springSecurity()).build();
            long id = postSql(mvc, "", Map.of("sql", "CREATE TABLE NewTable (id INT PRIMARY KEY)")).get("id").asLong();
            alter(mvc, id, "ALTER TABLE NewTable ADD COLUMN note TEXT");
            long original;
            try (var result = owner.executeQuery("SELECT id FROM LAB01.Registry WHERE table_name='Lot_42'")) {
                assertTrue(result.next());
                original = result.getLong(1);
            }
            alter(mvc, original, "ALTER TABLE Lot_42 ADD COLUMN extra INT");
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("admin", null, List.of()));
            var query = context.getBean(QueryService.class);
            assertEquals(List.of(List.of("original")), query.run("SELECT label FROM Lot_42").rows());
            assertEquals(List.of(List.of("original")), query.run("SELECT label FROM role_ddl").rows());
            assertTrue(query.run("SELECT note FROM NewTable").rows().isEmpty());
            assertEquals(4, context.getBean(TableService.class).detail(original).version());
            try (var result = owner.executeQuery("SELECT COUNT(*) FROM information_schema.triggers WHERE"
                    + " trigger_schema='LAB01' AND event_object_table IN ('Lot_42','NewTable')")) {
                assertTrue(result.next());
                assertEquals(2, result.getInt(1));
            }
        } finally {
            SecurityContextHolder.clearContext();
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
            assertFalse(html.contains("ddl-tab") || html.contains("alter-panel") || html.contains("drop-table"));
            assertTrue(html.contains("id=\"register\""));
            for (String suffix : List.of("", "/1/alter", "/1/alter/preview", "/1/drop", "/1/drop/preview"))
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
            try (var audit = owner.executeQuery("SELECT count(distinct operation) FROM LAB01.SiteLog"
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

    private void verifyBinlogPolicy(MockMvc mvc, String url, Statement owner) throws Exception {
        try (var root = DriverManager.getConnection(url, "root", "test-root");
                var sql = root.createStatement()) {
            sql.execute("SET GLOBAL log_bin_trust_function_creators=OFF");
            try {
                var response = mvc.perform(post("/api/admin/register").with(user("admin")).with(csrf())
                        .contentType("application/json").content("{\"name\":\"HIDDEN\"}"))
                        .andExpect(status().isOk()).andReturn().getResponse();
                long id = new ObjectMapper().readTree(response.getContentAsByteArray()).get("id").asLong();
                assertTriggerFailure(mvc, owner, "", "CREATE TABLE blocked (id INT PRIMARY KEY)");
                assertTriggerFailure(mvc, owner, "", "CREATE TABLE blocked2 (label TEXT)");
                alter(mvc, id, "ALTER TABLE \"HIDDEN\" ADD note INT");
                try (var rs = owner.executeQuery("SELECT count(*) FROM information_schema.tables WHERE table_schema='LAB01'"
                        + " AND LEFT(table_name,10)='appl_work_'")) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1));
                }
            } finally {
                sql.execute("SET GLOBAL log_bin_trust_function_creators=ON");
            }
        }
    }

    private void verifyReaderDenied(MockMvc mvc, String url, Statement owner) throws Exception {
        try (var root = DriverManager.getConnection(url, "root", "test-root");
                var sql = root.createStatement()) {
            sql.execute("REVOKE SELECT ON LAB01.* FROM SiteReader");
            try {
                var response = mvc.perform(post("/api/admin/tables").with(user("admin")).with(csrf())
                        .contentType("application/json").content("{\"sql\":\"CREATE TABLE unreadable (id INT PRIMARY KEY)\"}"))
                        .andExpect(status().isBadRequest()).andReturn().getResponse();
                var result = new ObjectMapper().readTree(response.getContentAsByteArray());
                assertEquals("DB_PRIVILEGE", result.get("code").asString());
                assertEquals("TABLE_ACCESS_QUERY", result.get("stage").asString());
                assertEquals(1142, result.get("vendorCode").asInt());
                assertTrue(result.get("hint").asString().contains("QUERY_USER"));
                try (var rs = owner.executeQuery("SELECT count(*) FROM information_schema.tables"
                        + " WHERE table_schema='LAB01' AND table_name='unreadable'")) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1));
                }
            } finally {
                sql.execute("GRANT SELECT ON LAB01.* TO SiteReader");
            }
        }
    }

    private void assertTriggerFailure(MockMvc mvc, Statement owner, String path, String sql) throws Exception {
        var mapper = new ObjectMapper();
        var response = mvc.perform(post("/api/admin/tables" + path).with(user("admin")).with(csrf())
                .contentType("application/json").content(mapper.writeValueAsBytes(Map.of("sql", sql))))
                .andExpect(status().isBadRequest()).andReturn().getResponse();
        var result = mapper.readTree(response.getContentAsByteArray());
        assertEquals("DB_BINLOG_POLICY", result.path("code").asString(), result.toString());
        assertEquals("ROW_TRIGGERS", result.get("stage").asString());
        assertEquals(1419, result.get("vendorCode").asInt());
        assertTrue(result.get("hint").asString().contains("log_bin_trust_function_creators"));
        assertFalse(result.toString().contains("SiteOwner"));
        var request = UUID.fromString(result.get("requestId").asString());
        try (var audit = owner.executeQuery("SELECT after_value FROM LAB01.SiteLog WHERE result='FAILURE'"
                + " AND request_id='" + request + "'")) {
            assertTrue(audit.next());
            var detail = mapper.readTree(audit.getString(1));
            assertEquals(result.get("stage"), detail.get("stage"));
            assertEquals(1419, detail.get("vendorCode").asInt());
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
        assertFalse(preview.get("requiresConfirmation").asBoolean());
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
            var mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                    .addFilters(context.getBean(EventContext.class)).apply(springSecurity()).build();
            if (name.equals("Lot_42")) verifyBinlogPolicy(mvc, url, owner);
            if (reader.equals("SiteReader")) verifyReaderDenied(mvc, url, owner);
            String html = mvc.perform(get("/tables").servletPath("/tables").with(user("admin")))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertTrue(html.contains("ddl-tab") && html.contains("alter-panel"));
            mvc.perform(post("/api/admin/tables").with(user("staff")).with(csrf())
                    .contentType("application/json").content("{\"sql\":\"CREATE TABLE forbidden (id INT)\"}"))
                    .andExpect(status().isForbidden());
            String target = name.equals("Lot_42") ? "`LAB01`.`Lot_42`" : name;
            long id = postSql(mvc, "", Map.of("sql", "CREATE TABLE " + target
                    + " (id INT PRIMARY KEY, label VARCHAR(20))")).get("id").asLong();
            owner.execute("INSERT INTO LAB01." + name + " VALUES(7,'original')");
            alter(mvc, id, "ALTER TABLE " + target + " ADD COLUMN note VARCHAR(64)");
            alter(mvc, id, "ALTER TABLE " + name + " RENAME COLUMN note TO remarks");
            var tables = context.getBean(TableService.class);
            var data = context.getBean(DataService.class);
            var query = context.getBean(QueryService.class);
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("admin", null, List.of()));
            var page = data.page(id, null, 0);
            assertEquals(3, page.version());
            assertEquals("id", tables.detail(id).metadata().primary().getFirst().name());
            var row = page.rows().getFirst();
            var changed = data.editorUpdate(id, new Change(page.version(), row.key(), row.revision(), Map.of("label","changed")));
            var restored = data.undo(id, changed.undo());
            assertEquals("original", restored.values().get("label"));
            var next = data.editorUpdate(id, new Change(page.version(), restored.key(), restored.revision(), Map.of("label","next")));
            owner.execute("UPDATE LAB01." + name + " SET label='other' WHERE id=7");
            owner.execute("UPDATE LAB01." + name + " SET label='next' WHERE id=7");
            assertThrows(Problem.class, () -> data.undo(id, next.undo()));
            owner.execute("UPDATE LAB01." + name + " SET label='original' WHERE id=7");
            assertEquals(List.of(List.of("7","original")), query.run("SELECT id,label FROM " + name).rows());
            if (name.equals("Lot_42")) {
                assertEquals(List.of(List.of("original")), query.run(
                        "SELECT `G`.`label` AS `Label` FROM LAB01.Lot_42 `G`").rows());
                var preview = data.previewSql(id, new DataService.SqlInput(page.version(),
                        "UPDATE `LAB01`.`Lot_42` SET `label`='ok' WHERE `id`=7"));
                assertEquals("ok", preview.change().values().get("label"));
                assertThrows(Problem.class, () -> query.run("SELECT * FROM `LAB01`.`SiteLog`"));
                assertThrows(Problem.class, () -> query.run("SELECT * FROM `OTHER01`.`ITEMS`"));
                assertThrows(Problem.class, () -> context.getBean(SchemaService.class)
                        .create("CREATE TABLE LAB01.`SiteUsers` (id INT)"));
            }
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
