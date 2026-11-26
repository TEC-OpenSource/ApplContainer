package dev.applcontainer;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import tools.jackson.databind.*;

import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.query-limit=2", "app.query-timeout=1", "app.query-concurrency=1"})
@ActiveProfiles("prototype")
@Testcontainers
class PlatformTest {
    @Container
    static final PostgreSQLContainer postgres =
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
                            "/docker-entrypoint-initdb.d/01-roles.sql");

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry props) {
        props.add("DB_URL", postgres::getJdbcUrl);
        Map.of(
                        "META_PASSWORD",
                        "test-meta",
                        "CRUD_PASSWORD",
                        "test-crud",
                        "QUERY_PASSWORD",
                        "test-query",
                        "DDL_PASSWORD",
                        "test-ddl",
                        "MIGRATION_PASSWORD",
                        "test-migration")
                .forEach((k, v) -> props.add(k, () -> v));
    }

    @LocalServerPort int port;
    final ObjectMapper json = new ObjectMapper();

    URI url(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    class Browser {
        final HttpClient http =
                HttpClient.newBuilder()
                        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                        .build();
        String csrf;

        Browser(String name, String password) throws Exception {
            String login = send(HttpRequest.newBuilder(url("/login")).GET().build(), 200);
            var field = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(login);
            assertTrue(field.find(), "login CSRF field");
            var post =
                    HttpRequest.newBuilder(url("/login"))
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                            "username="
                                                    + name
                                                    + "&password="
                                                    + password
                                                    + "&_csrf="
                                                    + field.group(1)))
                            .build();
            send(post, 302);
            String page = send(HttpRequest.newBuilder(url("/")).GET().build(), 200);
            var token =
                    Pattern.compile("name=\"csrf-token\"[^>]*content=\"([^\"]+)\"").matcher(page);
            assertTrue(token.find(), "page CSRF token");
            csrf = token.group(1);
        }

        String send(HttpRequest req, int status) throws Exception {
            var res = http.send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(
                    status,
                    res.statusCode(),
                    () ->
                            req.method()
                                    + " "
                                    + req.uri()
                                    + " "
                                    + res.body().substring(0, Math.min(250, res.body().length())));
            return res.body();
        }

        JsonNode api(String method, String path, Object body, int expected) throws Exception {
            var request =
                    HttpRequest.newBuilder(url("/api" + path))
                            .timeout(java.time.Duration.ofSeconds(15))
                            .header("X-CSRF-TOKEN", csrf)
                            .header("Content-Type", "application/json");
            request.method(
                    method,
                    body == null
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            String response = send(request.build(), expected);
            return response.isBlank() ? null : json.readTree(response);
        }

        long create(String ddl) throws Exception {
            return api("POST", "/admin/tables", Map.of("sql", ddl), 200).get("id").longValue();
        }
    }

    Connection bootstrap() throws SQLException {
        return DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    static Map<String, Object> patch(JsonNode row, Map<String, String> values) {
        return Map.of(
                "key",
                row.get("key").asString(),
                "revision",
                row.get("revision").asString(),
                "values",
                values);
    }

    @Test
    void dynamicLifecycle() throws Exception {
        var admin = new Browser("admin", "admin");
        long id =
                admin.create(
                        "CREATE TABLE qa_items (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY"
                            + " KEY, label VARCHAR(20) NOT NULL UNIQUE, notes TEXT DEFAULT 'new',"
                            + " price DECIMAL(20,2), active BOOLEAN, sale_date DATE, observed"
                            + " TIMESTAMP)");
        String rows = "/tables/" + id + "/rows",
                permissions = "/admin/tables/" + id + "/permissions";
        var info = admin.api("GET", "/tables/" + id, null, 200);
        assertEquals(7, info.at("/metadata/columns").size());
        assertTrue(info.at("/metadata/columns/0/autoIncrement").asBoolean());
        var first =
                admin.api(
                        "POST",
                        rows,
                        Map.of("values", Map.of("label", "one", "price", "9007199254740993.01")),
                        200);
        assertEquals("new", first.at("/values/notes").asString());
        assertEquals("9007199254740993.01", first.at("/values/price").asString());
        var values = new HashMap<String, String>();
        values.put("label", "two");
        values.put("notes", null);
        var second = admin.api("POST", rows, Map.of("values", values), 200);
        assertTrue(second.at("/values/notes").isNull());
        admin.api("POST", rows, Map.of("values", Map.of("label", "one")), 400);
        admin.api("PATCH", rows, patch(first, Map.of("id", "8")), 400);
        admin.api("PATCH", rows, patch(first, Map.of("label", "long".repeat(8))), 400);
        var updated = admin.api("PATCH", rows, patch(first, Map.of("notes", "")), 200);
        assertEquals("", updated.at("/values/notes").asString());
        admin.api("PATCH", rows, patch(first, Map.of("notes", "stale")), 409);
        admin.api("POST", rows, Map.of("values", Map.of("label", "three")), 200);
        var result =
                admin.api(
                        "POST",
                        "/query",
                        Map.of(
                                "sql",
                                "SELECT label AS same, notes AS same FROM qa_items ORDER BY id"),
                        200);
        assertEquals("same", result.at("/columns/1/name").asString());
        assertEquals(2, result.get("rows").size());
        assertTrue(result.get("limited").asBoolean());
        assertTrue(result.at("/rows/1/1").isNull());
        var empty =
                admin.api(
                        "POST",
                        "/query",
                        Map.of("sql", "SELECT id FROM qa_items WHERE label='missing'"),
                        200);
        assertEquals(0, empty.get("rows").size());
        assertEquals(1, empty.get("columns").size());
        for (String sql :
                List.of(
                        "SELECT * FROM app_meta.users",
                        "DELETE FROM qa_items",
                        "SELECT unknown_fn(id) FROM qa_items",
                        "SELECT * FROM qa_items; SELECT * FROM qa_items"))
            admin.api("POST", "/query", Map.of("sql", sql), 400);
        admin.api(
                "POST",
                "/admin/tables",
                Map.of("sql", "CREATE TABLE other AS SELECT * FROM qa_items"),
                400);
        long readonly = admin.create("CREATE TABLE qa_notes (body TEXT)");
        admin.api(
                "POST",
                "/tables/" + readonly + "/rows",
                Map.of("values", Map.of("body", "text")),
                400);
        assertFalse(
                admin.api("GET", "/tables/" + readonly, null, 200)
                        .get("readOnlyReason")
                        .asString()
                        .isEmpty());
        var memberId = addUser();
        var user = new Browser("qauser", "fixture");
        user.api("GET", rows, null, 403);
        admin.api("PUT", permissions, Map.of("userId", memberId, "enabled", true), 204);
        admin.api(
                "PUT",
                permissions,
                Map.of("userId", memberId, "key", first.get("key").asString(), "enabled", true),
                204);
        var page = user.api("GET", rows, null, 200).get("rows");
        assertEquals(3, page.size());
        assertTrue(page.get(0).get("editable").asBoolean());
        assertFalse(page.get(1).get("editable").asBoolean());
        var edit = user.api("PATCH", rows, patch(updated, Map.of("active", "true")), 200);
        user.api("PATCH", rows, patch(second, Map.of("notes", "x")), 403);
        user.api("POST", rows, Map.of("values", Map.of("label", "four")), 403);
        user.api("DELETE", rows, patch(edit, Map.of()), 403);
        user.api("POST", "/admin/tables", Map.of("sql", "CREATE TABLE x (id INT)"), 403);
        user.api("POST", "/query", Map.of("sql", "SELECT * FROM qa_notes"), 403);
        user.api("POST", "/query", Map.of("sql", "SELECT count(*) FROM qa_items"), 200);
        user.send(
                HttpRequest.newBuilder(url("/api/query"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                403);
        admin.api("DELETE", rows, patch(edit, Map.of()), 204);
        assertEquals(0, admin.api("GET", permissions, null, 200).get("assignments").size());
        admin.api("PUT", permissions, Map.of("userId", memberId, "enabled", false), 204);
        user.api("GET", rows, null, 403);
        var logout =
                HttpRequest.newBuilder(url("/logout"))
                        .header("X-CSRF-TOKEN", user.csrf)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build();
        user.send(logout, 302);
        user.send(HttpRequest.newBuilder(url("/api/tables")).GET().build(), 401);
        try (var c = bootstrap();
                var s = c.createStatement();
                var r =
                        s.executeQuery(
                                "SELECT count(DISTINCT operation) FROM app_meta.audit_log WHERE"
                                    + " table_id="
                                        + id)) {
            assertTrue(r.next());
            assertTrue(r.getInt(1) >= 6);
        }
        try (var c = DriverManager.getConnection(postgres.getJdbcUrl(), "app_query", "test-query");
                var s = c.createStatement()) {
            assertThrows(
                    SQLException.class,
                    () -> s.executeQuery("SELECT username FROM app_meta.users"));
            assertThrows(
                    SQLException.class,
                    () -> s.executeUpdate("UPDATE managed_data.qa_items SET notes=NULL"));
        }
    }

    @Test
    void auditFailureRollsBackDataAndDdl() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE qa_atomic (k INT PRIMARY KEY, label TEXT)");
        try (var c = bootstrap();
                var s = c.createStatement()) {
            s.execute("REVOKE INSERT ON app_meta.audit_log FROM app_crud, app_ddl");
            try {
                admin.api(
                        "POST", "/tables/" + id + "/rows", Map.of("values", Map.of("k", "1")), 400);
                admin.api(
                        "POST",
                        "/admin/tables",
                        Map.of("sql", "CREATE TABLE qa_rollback (k INT)"),
                        400);
            } finally {
                s.execute("GRANT INSERT ON app_meta.audit_log TO app_crud, app_ddl");
            }
            try (var r =
                    s.executeQuery(
                            "SELECT (SELECT count(*) FROM managed_data.qa_atomic),"
                                + " to_regclass('managed_data.qa_rollback') IS NULL, NOT"
                                + " EXISTS(SELECT 1 FROM app_meta.table_registry WHERE"
                                + " table_name='qa_rollback')")) {
                assertTrue(r.next());
                assertEquals(0, r.getInt(1));
                assertTrue(r.getBoolean(2));
                assertTrue(r.getBoolean(3));
            }
        }
        try (var c = bootstrap(); var statement = c.createStatement();
             var rows = statement.executeQuery("SELECT count(*) FROM app_meta.audit_log WHERE result='FAILURE' AND target_name='qa_rollback' AND operation='CREATE_TABLE'")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt(1));
        }
    }

    @Test
    void replacingPhysicalTableInvalidatesPreviousRegistryId() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE qa_replaced (a INT,b TEXT,PRIMARY KEY(a,b))");
        assertFalse(
                admin.api("GET", "/tables/" + id, null, 200)
                        .get("readOnlyReason")
                        .asString()
                        .isEmpty());
        admin.api(
                "POST",
                "/tables/" + id + "/rows",
                Map.of("values", Map.of("a", "1", "b", "x")),
                400);
        try (var c = bootstrap();
                var s = c.createStatement()) {
            s.execute("SET ROLE app_ddl");
            s.execute("ALTER TABLE managed_data.qa_replaced RENAME TO qa_old");
            s.execute("CREATE TABLE managed_data.qa_replaced(k text PRIMARY KEY)");
        }
        admin.api("GET", "/tables/" + id, null, 409);
        long replacement =
                admin.api("POST", "/admin/register", Map.of("name", "qa_replaced"), 200)
                        .get("id")
                        .longValue();
        assertNotEquals(id, replacement);
        admin.api("GET", "/tables/" + id, null, 403);
        admin.api(
                "POST",
                "/tables/" + replacement + "/rows",
                Map.of("values", Map.of("k", "001")),
                200);
    }

    long addUser() throws Exception {
        try (var c = bootstrap();
                var s = c.createStatement();
                var r =
                        s.executeQuery(
                                "INSERT INTO app_meta.users(username,password_hash,role) VALUES"
                                    + " ('qauser','$2y$10$wkmAGobW7lLPRSbrkvtwMu9oqtEHANb6LFuaLlos8KDS9YnVF8xDC','USER')"
                                    + " RETURNING id")) {
            r.next();
            return r.getLong(1);
        }
    }

    @Test
    void externalRegistrationAndLimits() throws Exception {
        var admin = new Browser("admin", "admin");
        try (var c = bootstrap();
                var s = c.createStatement()) {
            s.execute("SET ROLE app_ddl");
            s.execute(
                    "CREATE TABLE managed_data.qa_series (k int PRIMARY KEY, v int GENERATED ALWAYS"
                        + " AS (k+1) STORED)");
            s.execute("INSERT INTO managed_data.qa_series(k) SELECT generate_series(1,3001)");
        }
        long id =
                admin.api("POST", "/admin/register", Map.of("name", "qa_series"), 200)
                        .get("id")
                        .longValue();
        var page = admin.api("GET", "/tables/" + id + "/rows", null, 200);
        assertTrue(page.get("limited").asBoolean());
        assertEquals(3000, page.get("rows").size());
        var last = admin.api("GET", "/tables/" + id + "/rows?offset=3000&limit=5", null, 200);
        assertEquals("3001", last.at("/rows/0/key").asString());
        admin.api(
                "PATCH",
                "/tables/" + id + "/rows",
                patch(page.at("/rows/0"), Map.of("v", "20")),
                400);
        try (var c = bootstrap();
                var s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("LOCK TABLE managed_data.qa_series IN ACCESS EXCLUSIVE MODE");
            long start = System.nanoTime();
            try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
                var blocked =
                        executor.submit(
                                () ->
                                        admin.api(
                                                "POST",
                                                "/query",
                                                Map.of("sql", "SELECT * FROM qa_series"),
                                                400));
                // Confirm that the reader is waiting on our relation lock before submitting a
                // second request.
                try (var observer = bootstrap();
                        var probe = observer.createStatement()) {
                    boolean waiting = false;
                    while (!waiting && System.nanoTime() - start < 4_000_000_000L) {
                        try (var r =
                                probe.executeQuery(
                                        "SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE"
                                            + " usename='app_query' AND wait_event_type='Lock')")) {
                            r.next();
                            waiting = r.getBoolean(1);
                        }
                        if (!waiting) Thread.sleep(10);
                    }
                    assertTrue(waiting);
                }
                admin.api("POST", "/query", Map.of("sql", "SELECT * FROM qa_series"), 429);
                assertTrue(blocked.get().get("message").asString().contains("제한 시간"));
            }
            assertTrue(System.nanoTime() - start < 8_000_000_000L);
            c.rollback();
        }
    }
}
