package dev.applcontainer;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Path;
import java.sql.*;
import java.time.Duration;
import java.util.List;
import java.util.Map;

// JUnit closes extensions in reverse order. Stop Spring's scheduler before the database.
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.query-limit=12", "app.query-timeout=2", "app.query-concurrency=1"})
@ActiveProfiles("prototype")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MysqlPlatformTest extends DatabaseContract {
    static GenericContainer<?> server() {
        return new GenericContainer<>(System.getProperty("appl.test.mysql", "mysql:9.7.4.1"))
                .withExposedPorts(3306)
                .withEnv("MYSQL_ROOT_PASSWORD", "test-root")
                .withEnv("MYSQL_ROOT_HOST", "%")
                .withEnv("DDL_PASSWORD", "test-ddl")
                .withEnv("APP_PASSWORD", "test-app")
                .withEnv("CRUD_PASSWORD", "test-crud")
                .withEnv("QUERY_PASSWORD", "test-query")
                .withEnv("MIGRATION_PASSWORD", "test-migration")
                .withCopyFileToContainer(
                        MountableFile.forHostPath(
                                Path.of("db/mysql/01-bootstrap.sh").toAbsolutePath(), 0644),
                        "/docker-entrypoint-initdb.d/01-bootstrap.sh")
                .withCommand(
                        "--innodb-buffer-pool-size=64M", "--log-bin-trust-function-creators=ON")
                .waitingFor(
                        Wait.forLogMessage(".*ready for connections.*port: 3306.*\\n", 1)
                                .withStartupTimeout(Duration.ofMinutes(3)));
    }

    @Container static final GenericContainer<?> mysql = server();

    static String url(GenericContainer<?> db) {
        return "jdbc:mysql://" + db.getHost() + ":" + db.getMappedPort(3306) + "/?sslMode=REQUIRED";
    }

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry props) {
        props.add("DB_URL", () -> url(mysql));
        for (var name : new String[] {"app", "ddl", "crud", "query", "migration"})
            props.add(name.toUpperCase() + "_PASSWORD", () -> "test-" + name);
    }

    @Override
    Connection bootstrap() throws SQLException {
        return DriverManager.getConnection(url(mysql), "root", "test-root");
    }

    @Override
    void awaitRowLock() throws Exception {
        awaitWaiters(1);
    }

    long fixture(String name) throws SQLException {
        enableTestEai();
        try (var c = DriverManager.getConnection(url(mysql), "root", "test-root");
                var p =
                        c.prepareStatement(
                                "INSERT INTO hr_data.users(username,password_hash,role,im_managed,im_employed) VALUES"
                                        + " (?,?,'USER',true,true)",
                                Statement.RETURN_GENERATED_KEYS)) {
            p.setString(1, name);
            p.setString(2, "$2y$10$wkmAGobW7lLPRSbrkvtwMu9oqtEHANb6LFuaLlos8KDS9YnVF8xDC");
            p.executeUpdate();
            try (var r = p.getGeneratedKeys()) {
                assertTrue(r.next());
                return r.getLong(1);
            }
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    dev.applcontainer.schema.SchemaService schemas;

    @Test
    void missingPolicyRowDoesNotLeaveAnAuthenticatedSession() throws Exception {
        try (var db = bootstrap(); var sql = db.createStatement();
                var client = java.net.http.HttpClient.newBuilder()
                        .cookieHandler(new java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL)).build()) {
            var admin = new Browser("admin", "admin");
            assertEquals(1, sql.executeUpdate("DELETE FROM policy_data.policy_lock WHERE id=1"));
            try {
                var response = login(client, "admin", "admin");
                errorPage(response, 503, "필수 초기 데이터가 없습니다");
                assertFalse(response.body().contains("policy_lock"));
                var page = admin.http.send(java.net.http.HttpRequest.newBuilder(url("/"))
                        .header("Accept", "text/html").build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                errorPage(page, 503, "필수 초기 데이터가 없습니다");
            } finally {
                sql.executeUpdate("INSERT INTO policy_data.policy_lock VALUES(1)");
            }
            var home = java.net.http.HttpRequest.newBuilder(url("/")).header("Accept", "text/html").build();
            assertEquals(302, client.send(home, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(302, login(client, "admin", "admin").statusCode());
            assertEquals(200, client.send(home, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    @Test
    void startupInstallsUndoGuardsOnPreviouslyRegisteredTables() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE undo_legacy(k int PRIMARY KEY, n int)");
        String rows = "/tables/" + id + "/rows";
        var original = admin.api("POST", rows, Map.of("version", 1, "values", Map.of("k", "1", "n", "3")), 200);
        try (var c = bootstrap(); var sql = c.createStatement()) {
            var names = new java.util.ArrayList<String>();
            try (var r = sql.executeQuery("SELECT trigger_name FROM information_schema.triggers WHERE"
                    + " event_object_schema='table_data' AND event_object_table='undo_legacy'"
                    + " AND action_statement LIKE 'DELETE FROM log_data.update_undo%'")) {
                while (r.next()) names.add(r.getString(1));
            }
            assertEquals(2, names.size());
            for (String name : names) {
                assertTrue(name.matches("appl_(delete|update)_[a-f0-9]{32}"));
                sql.execute("DROP TRIGGER table_data." + name);
            }
            schemas.afterSingletonsInstantiated();
            schemas.afterSingletonsInstantiated();
            var result = admin.api("PATCH", rows + "?undoable=true", patch(original, Map.of("n", "5")), 200);
            sql.executeUpdate("UPDATE table_data.undo_legacy SET n=4 WHERE k=1");
            sql.executeUpdate("UPDATE table_data.undo_legacy SET n=5 WHERE k=1");
            admin.api("POST", rows + "/undo", result.get("undo"), 409);
            try (var r = sql.executeQuery("SELECT count(*) FROM information_schema.triggers WHERE"
                    + " event_object_schema='table_data' AND event_object_table='undo_legacy'")) {
                assertTrue(r.next());
                assertEquals(4, r.getInt(1));
            }
        }
    }

    @Test
    void directAlterBlocksAccessUntilPermissionsAreRecovered() throws Exception {
        var admin = new Browser("admin", "admin");
        long id =
                admin.create(
                        "CREATE TABLE mysql_alter(id int PRIMARY KEY, owner varchar(12), note"
                                + " text)");
        String base = "/admin/tables/" + id, rows = "/tables/" + id + "/rows";
        admin.api(
                "POST",
                rows,
                Map.of("version", 1, "values", Map.of("id", "1", "owner", "0001")),
                200);
        String sql = "ALTER TABLE mysql_alter RENAME COLUMN owner TO holder";
        var preview = admin.api("POST", base + "/alter/preview", Map.of("sql", sql), 200);
        admin.api(
                "POST",
                base + "/alter",
                Map.of("sql", sql, "token", preview.get("token").asString()),
                200);
        assertEquals(
                "0001", admin.api("GET", rows, null, 200).at("/rows/0/values/holder").asString());
        sql = "ALTER TABLE mysql_alter ALTER COLUMN holder TYPE INTEGER";
        admin.api("POST", base + "/alter/preview", Map.of("sql", sql), 400);
        admin.api("POST", base + "/alter/preview", Map.of("sql",
                "ALTER TABLE mysql_alter ALTER COLUMN holder TYPE VARCHAR(3)"), 400);
        try (var c = DriverManager.getConnection(url(mysql), "root", "test-root");
                var st = c.createStatement()) {
            st.execute("INSERT INTO policy_data.attribute_mappings(table_id,attribute_key,column_name,active)"
                    + " VALUES(" + id + ",'code','holder',true)");
            sql = "ALTER TABLE mysql_alter RENAME COLUMN holder TO assigned";
            preview = admin.api("POST", base + "/alter/preview", Map.of("sql", sql), 200);
            var apply = Map.of("sql", sql, "token", preview.get("token").asString());
            st.execute("REVOKE INSERT ON log_data.audit_log FROM ddl_user");
            try {
                admin.api("POST", base + "/alter", apply, 400);
            } finally {
                st.execute("GRANT INSERT ON log_data.audit_log TO ddl_user");
            }
            assertEquals("0001", admin.api("GET", rows, null, 200).at("/rows/0/values/holder").asString());
            st.execute("REVOKE UPDATE ON policy_data.attribute_mappings FROM ddl_user");
            try {
                admin.api("POST", base + "/alter", apply, 400);
                try (var r = st.executeQuery("SELECT assigned FROM table_data.mysql_alter")) {
                    assertTrue(r.next());
                    assertEquals("0001", r.getString(1));
                }
                admin.api("GET", rows, null, 403);
                admin.api("POST", "/query", Map.of("sql", "SELECT * FROM mysql_alter"), 403);
                admin.api("POST", "/admin/register", Map.of("name", "mysql_alter"), 409);
            } finally {
                st.execute("GRANT UPDATE ON policy_data.attribute_mappings TO ddl_user");
            }
            var pending = admin.api("GET", "/admin/history/recovery", null, 200);
            assertEquals(1, pending.size());
            assertEquals("assigned", pending.at("/0/actual/columns/1/name").asString());
            var retry = "/admin/history/recovery/" + pending.at("/0/id").asString();
            st.execute("ALTER TABLE table_data.mysql_alter ADD unexpected INT");
            admin.api("POST", retry, Map.of(), 409);
            admin.api("GET", rows, null, 403);
            st.execute("ALTER TABLE table_data.mysql_alter DROP unexpected");
            admin.api("POST", retry, Map.of(), 204);
            admin.api("POST", retry, Map.of(), 409);
            assertTrue(admin.api("GET", "/admin/history/recovery", null, 200).isEmpty());
            assertEquals("0001", admin.api("GET", rows, null, 200).at("/rows/0/values/assigned").asString());
            try (var r = st.executeQuery("SELECT active FROM policy_data.attribute_mappings WHERE table_id=" + id)) {
                assertTrue(r.next());
                assertFalse(r.getBoolean(1));
            }
            for (var result : List.of("PENDING", "RECOVERY_REQUIRED", "RECOVERED")) {
                var events = admin.api("GET", "/admin/history?result=" + result + "&table=mysql_alter", null, 200);
                assertFalse(events.get("events").isEmpty());
            }
        }
    }

    @Test
    void typedRowsAndIdentitySurviveSchemaChanges() throws Exception {
        var admin = new Browser("admin", "admin");
        long id =
                admin.create(
                        """
                        CREATE TABLE mysql_types (id BIGINT AUTO_INCREMENT PRIMARY KEY, label VARCHAR(24) UNIQUE,
                        amount DECIMAL(8,2), checked BOOLEAN DEFAULT TRUE, due DATE, seen TIMESTAMP)
                        """);
        String rows = "/tables/" + id + "/rows", base = "/admin/tables/" + id;
        var values =
                Map.of(
                        "label",
                        "A'B",
                        "amount",
                        "120.50",
                        "due",
                        "2026-11-30",
                        "seen",
                        "2026-11-30T12:23:45.123456");
        var first = admin.api("POST", rows, Map.of("version", 1, "values", values), 200);
        assertEquals("true", first.at("/values/checked").asString());
        assertEquals("120.50", first.at("/values/amount").asString());
        assertEquals(values.get("seen"), first.at("/values/seen").asString());
        assertEquals(values.get("due"), first.at("/values/due").asString());
        admin.api("POST", rows, Map.of("version", 1, "values", values), 400);
        admin.api("POST", rows, Map.of("version", 1, "values", Map.of("amount", "0.123")), 400);
        var second =
                admin.api("POST", rows, Map.of("version", 1, "values", Map.of("label", "")), 200);
        assertEquals("", second.at("/values/label").asString());
        assertTrue(second.at("/values/due").isNull());
        admin.api("DELETE", rows, patch(second, Map.of()), 204);
        long version = 1;
        for (String clause :
                new String[] {
                    "ADD COLUMN category VARCHAR(8) DEFAULT 'test'",
                    "ALTER COLUMN category SET NOT NULL",
                    "ALTER COLUMN category DROP NOT NULL",
                    "ALTER COLUMN category SET DEFAULT 'new'",
                    "ALTER COLUMN checked SET DEFAULT FALSE",
                    "ADD CONSTRAINT one_category UNIQUE(category)",
                    "DROP CONSTRAINT one_category",
                    "ALTER COLUMN category TYPE VARCHAR(16)",
                    "ALTER COLUMN category DROP DEFAULT",
                    "ALTER COLUMN category SET DEFAULT 'new'",
                    "ADD COLUMN delivery DATE DEFAULT '2025-01-01'",
                    "ADD COLUMN units DECIMAL(8,2) DEFAULT 12.34",
                    "ADD COLUMN flag BOOLEAN DEFAULT TRUE",
                    "ADD COLUMN description TEXT DEFAULT 'memo'",
                    "ADD COLUMN start_at TIMESTAMP DEFAULT '2025-01-01 12:34:56'"
                }) {
            String sql = "ALTER TABLE mysql_types " + clause;
            var preview = admin.api("POST", base + "/alter/preview", Map.of("sql", sql), 200);
            admin.api("POST", base + "/alter",
                    Map.of("sql", sql, "token", preview.get("token").asString()), 200);
            version++;
        }
        var last =
                admin.api(
                        "POST",
                        rows,
                        Map.of("version", version, "values", Map.of("label", "last")),
                        200);
        assertTrue(last.at("/values/id").asLong() > second.at("/values/id").asLong());
        assertEquals("new", last.at("/values/category").asString());
        assertEquals("memo", last.at("/values/description").asString());
        assertEquals("12.34", last.at("/values/units").asString());
        assertTrue(last.at("/values/flag").asBoolean());
        assertEquals("false", last.at("/values/checked").asString());
        admin.api("PATCH", rows, patch(first, Map.of("label", "stale")), 409);
    }

    @Test
    void failedRegistrationRetainsUnregisteredTable() throws Exception {
        var admin = new Browser("admin", "admin");
        try (var c = DriverManager.getConnection(url(mysql), "root", "test-root");
                var st = c.createStatement()) {
            st.execute("REVOKE INSERT ON log_data.audit_log FROM ddl_user");
            try {
                admin.api(
                        "POST",
                        "/admin/tables",
                        Map.of("sql", "CREATE TABLE failed_registration(id int PRIMARY KEY)"),
                        400);
            } finally {
                st.execute("GRANT INSERT ON log_data.audit_log TO ddl_user");
            }
            admin.api("POST", "/query", Map.of("sql", "SELECT * FROM failed_registration"), 403);
            admin.api("POST", "/admin/register", Map.of("name", "failed_registration"), 200);
            admin.api("POST", "/query", Map.of("sql", "SELECT * FROM failed_registration"), 200);
        }
    }

    @Test
    void fullJoinPreservesDuplicatesAndUnmatchedNulls() throws Exception {
        var admin = new Browser("admin", "admin");
        long a = admin.create("CREATE TABLE join_a(id int PRIMARY KEY, code varchar(8))");
        long b = admin.create("CREATE TABLE join_b(id int PRIMARY KEY, code varchar(8))");
        for (long id : new long[] {a, b}) {
            for (int key = 1; key <= 3; key++)
                admin.api(
                        "POST",
                        "/tables/" + id + "/rows",
                        Map.of(
                                "version",
                                1,
                                "values",
                                key == 3
                                        ? Map.of("id", "3")
                                        : Map.of("id", Integer.toString(key), "code", "same")),
                        200);
        }
        String from = " FROM join_a a FULL OUTER JOIN join_b b ON a.code=b.code";
        var all = admin.api("POST", "/query", Map.of("sql", "SELECT *" + from), 200);
        assertEquals(6, all.get("rows").size());
        assertEquals(4, all.get("columns").size());
        var missing =
                admin.api(
                        "POST",
                        "/query",
                        Map.of("sql", "SELECT b.id AS b_id" + from + " WHERE a.id IS NULL"),
                        200);
        assertEquals("3", missing.at("/rows/0/0").asString());
        assertEquals(
                "6",
                admin.api("POST", "/query", Map.of("sql", "SELECT COUNT(*)" + from), 200)
                        .at("/rows/0/0")
                        .asString());
    }

    @Test
    void dropFailureRestoresAccessOrReconcilesCommittedDdlWithoutReplayingIt() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE drop_reconcile(id INT PRIMARY KEY)");
        String path = "/admin/tables/" + id + "/drop";
        var token = admin.api("POST", path + "/preview", null, 200).get("token");
        var body = Map.of("confirmation", "drop_reconcile", "token", token);
        try (var c = bootstrap(); var sql = c.createStatement()) {
            sql.execute("REVOKE DROP ON `table\\_data`.* FROM ddl_user");
            try {
                assertEquals("DROP_TABLE", admin.api("POST", path, body, 400).get("stage").asString());
                assertTrue(admin.visibleTables().contains(id));
            } finally {
                sql.execute("GRANT DROP ON `table\\_data`.* TO ddl_user");
            }
            sql.execute("REVOKE DELETE ON policy_data.table_registry FROM ddl_user");
            try {
                assertEquals("DROP_REGISTRY", admin.api("POST", path, body, 400).get("stage").asString());
                assertFalse(admin.visibleTables().contains(id));
            } finally {
                sql.execute("GRANT DELETE ON policy_data.table_registry TO ddl_user");
            }
            String recovery = "/admin/history/recovery";
            var pending = admin.api("GET", recovery, null, 200).valueStream()
                    .filter(e -> e.get("table").asString().equals("drop_reconcile")).findFirst().orElseThrow();
            assertEquals("DROP_TABLE", pending.get("operation").asString());
            String retry = recovery + "/" + pending.get("id").asString();
            sql.execute("CREATE TABLE table_data.drop_reconcile(new_id INT PRIMARY KEY)");
            admin.api("POST", retry, null, 409);
            sql.executeQuery("SELECT new_id FROM table_data.drop_reconcile").close();
            sql.execute("DROP TABLE table_data.drop_reconcile");
            admin.api("POST", retry, null, 204);
            admin.api("POST", retry, null, 409);
            assertEquals(1, admin.api("GET", "/admin/history?table=drop_reconcile&operation=DROP_TABLE&result=RECOVERED",
                    null, 200).get("events").size());
            assertNotEquals(id, admin.create("CREATE TABLE drop_reconcile(id INT PRIMARY KEY)"));
        }
    }

    @Test
    void unregisteredReplacementDoesNotInheritGrants() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE physical_guard(id int PRIMARY KEY)");
        assertTrue(admin.visibleTables().contains(id));
        admin.api("PUT", "/admin/tables/" + id + "/visibility", Map.of("enabled", true), 200);
        try (var c = DriverManager.getConnection(url(mysql), "root", "test-root");
                var s = c.createStatement()) {
            s.execute("DROP TABLE table_data.physical_guard");
            s.execute("CREATE TABLE table_data.physical_guard(id int PRIMARY KEY)");
        }
        assertFalse(admin.visibleTables().contains(id));
        admin.api("GET", "/tables/" + id, null, 409);
        admin.api("POST", "/query", Map.of("sql", "SELECT * FROM physical_guard"), 409);
        long fresh =
                admin.api("POST", "/admin/register", Map.of("name", "physical_guard"), 200)
                        .get("id")
                        .asLong();
        assertNotEquals(id, fresh);
        assertFalse(
                admin.api("GET", "/admin/tables/" + fresh + "/permissions", null, 200)
                        .get("publicRead")
                        .asBoolean());
    }

    @Test
    void externalAttributeUpdateWaitsForAuthorizedWrite() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("parallel_member");
        var member = new Browser("parallel_member", "fixture");
        long id =
                admin.create(
                        "CREATE TABLE fenced_mysql(id int PRIMARY KEY, owner varchar(10),note"
                                + " varchar(10))");
        String base = "/admin/tables/" + id, rows = "/tables/" + id + "/rows";
        admin.api("PUT", base + "/visibility", Map.of("enabled", true), 200);
        admin.api(
                "PUT",
                "/admin/users/" + uid,
                account(admin, uid, "USER", true, Map.of("staff", "001")),
                200);
        admin.api(
                "PUT",
                base + "/mappings",
                Map.of("attribute", "staff", "column", "owner", "active", true),
                200);
        var original =
                admin.api(
                        "POST",
                        rows,
                        Map.of("version", 1, "values", Map.of("id", "1", "owner", "001")),
                        200);
        try (var blocker = DriverManager.getConnection(url(mysql), "root", "test-root");
                var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.createStatement()) {
                lock.executeQuery("SELECT * FROM table_data.fenced_mysql FOR UPDATE").close();
            }
            var edit =
                    pool.submit(
                            () ->
                                    member.api(
                                            "PATCH",
                                            rows,
                                            patch(original, Map.of("note", "first")),
                                            200));
            try {
                awaitWaiters(1);
                var revoke =
                        pool.submit(
                                () -> {
                                    try (var c =
                                                    DriverManager.getConnection(
                                                            url(mysql), "root", "test-root");
                                            var st = c.createStatement()) {
                                        return st.executeUpdate(
                                                "UPDATE hr_data.user_attributes SET"
                                                        + " attribute_value='1' WHERE user_id="
                                                        + uid);
                                    }
                                });
                awaitWaiters(2);
                blocker.commit();
                var updated = edit.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(1, revoke.get(10, java.util.concurrent.TimeUnit.SECONDS));
                member.api("DELETE", rows, patch(updated, Map.of()), 403);
            } finally {
                blocker.rollback();
            }
        }
    }

    private void awaitWaiters(int minimum) throws Exception {
        try (var c = DriverManager.getConnection(url(mysql), "root", "test-root");
                var st = c.createStatement()) {
            long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
            do {
                try (var r =
                        st.executeQuery(
                                "SELECT count(*) FROM performance_schema.data_lock_waits")) {
                    if (r.next() && r.getInt(1) >= minimum) return;
                }
                Thread.sleep(20);
            } while (System.nanoTime() < end);
        }
        fail("Expected blocked InnoDB transactions: " + minimum);
    }

    @Test
    void queryLimitAndTimeoutReleaseTheReader() throws Exception {
        var admin = new Browser("admin", "admin");
        admin.create("CREATE TABLE mysql_query_limit(id int PRIMARY KEY)");
        try (var c = DriverManager.getConnection(url(mysql), "root", "test-root");
                var insert =
                        c.prepareStatement("INSERT INTO table_data.mysql_query_limit VALUES(?)")) {
            c.setAutoCommit(false);
            for (int i = 0; i < 350; i++) {
                insert.setInt(1, i);
                insert.addBatch();
            }
            insert.executeBatch();
            c.commit();
        }
        var limited =
                admin.api(
                        "POST",
                        "/query",
                        Map.of("sql", "SELECT id FROM mysql_query_limit ORDER BY id"),
                        200);
        assertEquals(12, limited.get("rows").size());
        assertTrue(limited.get("limited").asBoolean());
        String expensive =
                "SELECT SUM(a.id) FROM mysql_query_limit a CROSS JOIN mysql_query_limit b CROSS"
                        + " JOIN mysql_query_limit c CROSS JOIN mysql_query_limit d";
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
                var c = DriverManager.getConnection(url(mysql), "root", "test-root");
                var probe = c.createStatement()) {
            var running =
                    pool.submit(() -> admin.api("POST", "/query", Map.of("sql", expensive), 400));
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            boolean executing = false;
            while (!executing && System.nanoTime() < deadline) {
                try (var r =
                        probe.executeQuery(
                                "SELECT EXISTS(SELECT 1 FROM performance_schema.threads WHERE"
                                        + " processlist_user='query_user' AND processlist_info LIKE"
                                        + " '%CROSS JOIN%')")) {
                    r.next();
                    executing = r.getBoolean(1);
                }
                if (!executing) Thread.sleep(10);
            }
            assertTrue(executing);
            admin.api("POST", "/query", Map.of("sql", "SELECT id FROM mysql_query_limit"), 429);
            var timeout = running.get(6, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(timeout.get("message").asString().contains("제한 시간"));
            assertEquals("DB_TIMEOUT", timeout.get("code").asString());
            assertEquals("QUERY_EXECUTE", timeout.get("stage").asString());
        }
        admin.api("POST", "/query", Map.of("sql", "SELECT id FROM mysql_query_limit LIMIT 1"), 200);
    }

    @Test
    void databaseRolesAreSeparated() throws Exception {
        try (var c = DriverManager.getConnection(url(mysql), "query_user", "test-query");
                var s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.executeQuery("SELECT * FROM hr_data.users"));
            assertThrows(
                    SQLException.class, () -> s.executeQuery("SELECT * FROM log_data.audit_log"));
            assertThrows(
                    SQLException.class,
                    () -> s.executeQuery("SELECT * FROM policy_data.table_permissions"));
            assertThrows(
                    SQLException.class,
                    () -> s.execute("CREATE TABLE table_data.forbidden(id int)"));
        }
    }
}
