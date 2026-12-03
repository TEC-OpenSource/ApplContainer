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
                    .withEnv("BACKUP_PASSWORD", "test-backup")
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
                "version",
                1,
                "key",
                row.get("key").asString(),
                "revision",
                row.get("revision").asString(),
                "values",
                values);
    }

    @Test
    void dynamicLifecycle() throws Exception {
        var readiness =
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder(url("/actuator/health/readiness"))
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, readiness.statusCode());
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
                        Map.of(
                                "version",
                                1,
                                "values",
                                Map.of("label", "one", "price", "9007199254740993.01")),
                        200);
        assertEquals("new", first.at("/values/notes").asString());
        assertEquals("9007199254740993.01", first.at("/values/price").asString());
        var values = new HashMap<String, String>();
        values.put("label", "two");
        values.put("notes", null);
        var second = admin.api("POST", rows, Map.of("version", 1, "values", values), 200);
        assertTrue(second.at("/values/notes").isNull());
        admin.api("POST", rows, Map.of("version", 1, "values", Map.of("label", "one")), 400);
        admin.api("PATCH", rows, patch(first, Map.of("id", "8")), 400);
        admin.api("PATCH", rows, patch(first, Map.of("label", "long".repeat(8))), 400);
        var updated = admin.api("PATCH", rows, patch(first, Map.of("notes", "")), 200);
        assertEquals("", updated.at("/values/notes").asString());
        admin.api("PATCH", rows, patch(first, Map.of("notes", "stale")), 409);
        admin.api("POST", rows, Map.of("version", 1, "values", Map.of("label", "three")), 200);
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
                        "SELECT * FROM hr_data.users",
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
                Map.of("version", 1, "values", Map.of("body", "text")),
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
        try (var c = bootstrap();
                var p =
                        c.prepareStatement(
                                "INSERT INTO hr_data.user_attributes VALUES"
                                        + " (?,'employee','one')")) {
            p.setLong(1, memberId);
            p.executeUpdate();
        }
        admin.api(
                "PUT",
                "/admin/tables/" + id + "/mappings",
                Map.of("attribute", "employee", "column", "label", "active", true),
                200);
        var page = user.api("GET", rows, null, 200).get("rows");
        assertEquals(3, page.size());
        assertTrue(page.get(0).get("editable").asBoolean());
        assertFalse(page.get(1).get("editable").asBoolean());
        var edit = user.api("PATCH", rows, patch(updated, Map.of("active", "true")), 200);
        user.api("PATCH", rows, patch(second, Map.of("notes", "x")), 403);
        user.api("POST", rows, Map.of("version", 1, "values", Map.of("label", "four")), 403);
        user.api("PATCH", rows, patch(edit, Map.of("label", "other")), 403);
        user.api("POST", "/admin/tables", Map.of("sql", "CREATE TABLE x (id INT)"), 403);
        user.api("POST", "/query", Map.of("sql", "SELECT * FROM qa_notes"), 403);
        user.api("POST", "/query", Map.of("sql", "SELECT count(*) FROM qa_items"), 200);
        user.send(
                HttpRequest.newBuilder(url("/api/query"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                403);
        user.api("DELETE", rows, patch(edit, Map.of()), 204);
        assertEquals(1, admin.api("GET", permissions, null, 200).get("mappings").size());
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
                                "SELECT count(DISTINCT operation) FROM log_data.audit_log WHERE"
                                        + " table_id="
                                        + id)) {
            assertTrue(r.next());
            assertTrue(r.getInt(1) >= 6);
        }
        try (var c = DriverManager.getConnection(postgres.getJdbcUrl(), "app_query", "test-query");
                var s = c.createStatement()) {
            assertThrows(
                    SQLException.class, () -> s.executeQuery("SELECT username FROM hr_data.users"));
            assertThrows(
                    SQLException.class,
                    () -> s.executeUpdate("UPDATE table_data.qa_items SET notes=NULL"));
        }
    }

    @Test
    void whereFiltersRowsByTheColumnType() throws Exception {
        var admin = new Browser("admin", "admin");
        long textId = admin.create("CREATE TABLE software (id VARCHAR(2) PRIMARY KEY)");
        for (String value : List.of("aa", "dd"))
            admin.api(
                    "POST",
                    "/tables/" + textId + "/rows",
                    Map.of("version", 1, "values", Map.of("id", value)),
                    200);
        var match = admin.api("POST", "/query", Map.of("sql", "SELECT * FROM software WHERE id = 'dd';"), 200);
        assertEquals(1, match.get("rows").size());
        assertEquals("dd", match.at("/rows/0/0").asString());

        var pattern =
                admin.api("POST", "/query", Map.of("sql", "SELECT * FROM software WHERE id LIKE '%dd%'"), 200);
        assertEquals(1, pattern.get("rows").size());
        assertEquals("dd", pattern.at("/rows/0/0").asString());
        var missing =
                admin.api("POST", "/query", Map.of("sql", "SELECT * FROM software WHERE id = 'ddd'"), 200);
        assertEquals(0, missing.get("rows").size());

        long numericId =
                admin.create("CREATE TABLE numeric_filter (id BIGINT PRIMARY KEY, amount DECIMAL(4,2))");
        admin.api(
                "POST",
                "/tables/" + numericId + "/rows",
                Map.of("version", 1, "values", Map.of("id", "42", "amount", "12.34")),
                200);
        var numeric =
                admin.api(
                        "POST",
                        "/query",
                        Map.of("sql", "SELECT id FROM numeric_filter WHERE id = 42 AND amount > 12.339"),
                        200);
        assertEquals("42", numeric.at("/rows/0/0").asString());
        var invalid =
                admin.api("POST", "/query", Map.of("sql", "SELECT * FROM numeric_filter WHERE id = 'dd'"), 400);
        assertEquals("WHERE 조건의 id 컬럼(BIGINT)에는 정수 값을 입력하세요.", invalid.get("message").asString());
    }

    @Test
    void auditFailureRollsBackDataAndDdl() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE qa_atomic (k INT PRIMARY KEY, label TEXT)");
        try (var c = bootstrap();
                var s = c.createStatement()) {
            s.execute("REVOKE INSERT ON log_data.audit_log FROM app_crud, app_ddl");
            try {
                admin.api(
                        "POST",
                        "/tables/" + id + "/rows",
                        Map.of("version", 1, "values", Map.of("k", "1")),
                        400);
                admin.api(
                        "POST",
                        "/admin/tables",
                        Map.of("sql", "CREATE TABLE qa_rollback (k INT)"),
                        400);
            } finally {
                s.execute("GRANT INSERT ON log_data.audit_log TO app_crud, app_ddl");
            }
            try (var r =
                    s.executeQuery(
                            "SELECT (SELECT count(*) FROM table_data.qa_atomic),"
                                    + " to_regclass('table_data.qa_rollback') IS NULL, NOT"
                                    + " EXISTS(SELECT 1 FROM table_data.table_registry WHERE"
                                    + " table_name='qa_rollback')")) {
                assertTrue(r.next());
                assertEquals(0, r.getInt(1));
                assertTrue(r.getBoolean(2));
                assertTrue(r.getBoolean(3));
            }
        }
        try (var c = bootstrap();
                var statement = c.createStatement();
                var rows =
                        statement.executeQuery(
                                "SELECT count(*) FROM log_data.audit_log WHERE result='FAILURE' AND"
                                    + " target_name='qa_rollback' AND operation='CREATE_TABLE'")) {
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
                Map.of("version", 1, "values", Map.of("a", "1", "b", "x")),
                400);
        try (var c = bootstrap();
                var s = c.createStatement()) {
            s.execute("SET ROLE app_ddl");
            s.execute("ALTER TABLE table_data.qa_replaced RENAME TO qa_old");
            s.execute("CREATE TABLE table_data.qa_replaced(k text PRIMARY KEY)");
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
                Map.of("version", 1, "values", Map.of("k", "001")),
                200);
    }

    long addUser() throws Exception {
        try (var c = bootstrap();
                var s = c.createStatement();
                var r =
                        s.executeQuery(
                                "INSERT INTO hr_data.users(username,password_hash,role) VALUES"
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
                    "CREATE TABLE table_data.qa_series (k int PRIMARY KEY, v int GENERATED ALWAYS"
                            + " AS (k+1) STORED)");
            s.execute("INSERT INTO table_data.qa_series(k) SELECT generate_series(1,3001)");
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
            s.execute("LOCK TABLE table_data.qa_series IN ACCESS EXCLUSIVE MODE");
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

    long fixture(String name) throws SQLException {
        try (var c = bootstrap();
                var p =
                        c.prepareStatement(
                                """
                                INSERT INTO hr_data.users(username,password_hash,role) VALUES
                                (?,'$2y$10$wkmAGobW7lLPRSbrkvtwMu9oqtEHANb6LFuaLlos8KDS9YnVF8xDC','USER') RETURNING id
                                """)) {
            p.setString(1, name);
            try (var r = p.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    Map<String, Object> account(
            Browser admin, long id, String role, boolean active, Map<String, String> attrs)
            throws Exception {
        for (var user : admin.api("GET", "/admin/users", null, 200))
            if (user.get("id").asLong() == id)
                return Map.of(
                        "role",
                        role,
                        "active",
                        active,
                        "attributes",
                        attrs,
                        "updatedAt",
                        user.get("updatedAt").asString());
        throw new AssertionError("No fixture user");
    }

    @Test
    void explicitGrantsRequireReadAndExpireWhenTheRowDisappears() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("row_editor");
        var user = new Browser("row_editor", "fixture");
        long id = admin.create("CREATE TABLE assigned_assets(code text PRIMARY KEY, holder text, note text)");
        String path = "/admin/tables/" + id, rows = "/tables/" + id + "/rows";
        var grant = Map.of("userId", uid, "key", "001", "version", 1);
        var view = Map.of("userId", uid, "enabled", true);
        var first = Map.of("version", 1, "values", Map.of("code", "001", "holder", "other"));
        var original = admin.api("POST", rows, first, 200);
        var second = admin.api("POST", rows, Map.of("version", 1, "values", Map.of("code", "1", "holder", "matches")), 200);
        admin.api("PUT", path + "/row-grants", grant, 400);
        admin.api("PUT", path + "/permissions", view, 204);
        user.api("PUT", path + "/row-grants", grant, 403);
        admin.api("PUT", path + "/row-grants", Map.of("userId", uid, "key", "missing", "version", 1), 409);
        admin.api("PUT", path + "/row-grants", grant, 200);
        admin.api("PUT", path + "/row-grants", grant, 200);
        assertEquals(1, admin.api("GET", path + "/permissions", null, 200).get("rowGrants").size());
        var edited = user.api("PATCH", rows, patch(original, Map.of("note", "direct")), 200);
        user.api("PATCH", rows, patch(second, Map.of("note", "no")), 403);
        admin.api("PUT", "/admin/users/" + uid, account(admin, uid, "USER", true, Map.of("unit", "matches")), 200);
        admin.api("PUT", path + "/mappings", Map.of("attribute", "unit", "column", "holder", "active", true), 200);
        user.api("PATCH", rows, patch(second, Map.of("note", "mapped")), 200);
        user.api("PATCH", rows, patch(edited, Map.of("holder", "matches")), 403);
        admin.api("DELETE", path + "/row-grants", grant, 200);
        user.api("DELETE", rows, patch(edited, Map.of()), 403);
        admin.api("PUT", path + "/row-grants", grant, 200);
        admin.api("PUT", path + "/permissions", Map.of("userId", uid, "enabled", false), 204);
        user.api("DELETE", rows, patch(edited, Map.of()), 403);
        admin.api("PUT", path + "/visibility", Map.of("enabled", true), 200);
        user.api("DELETE", rows, patch(edited, Map.of()), 204);
        var replacement = admin.api("POST", rows, first, 200);
        user.api("PATCH", rows, patch(replacement, Map.of("note", "no")), 403);
        assertTrue(admin.api("GET", path + "/permissions", null, 200).get("rowGrants").isEmpty());
        admin.api("PUT", path + "/row-grants", grant, 200);
        String sql = "ALTER TABLE assigned_assets RENAME COLUMN code TO asset_key";
        var preview = admin.api("POST", path + "/alter/preview", Map.of("sql", sql), 200);
        assertEquals(1, preview.get("removedRowGrants").asInt());
        admin.api("POST", path + "/alter", Map.of("sql", sql, "token", preview.get("token").asString()), 200);
        assertTrue(admin.api("GET", path + "/permissions", null, 200).get("rowGrants").isEmpty());
        admin.api("PUT", path + "/row-grants", grant, 409);
        var newGrant = Map.of("userId", uid, "key", "001", "version", 2);
        admin.api("PUT", path + "/row-grants", newGrant, 200);
        try (var c = bootstrap(); var st = c.createStatement()) {
            st.executeUpdate("UPDATE table_data.assigned_assets SET asset_key='002' WHERE asset_key='001'");
            assertTrue(admin.api("GET", path + "/permissions", null, 200).get("rowGrants").isEmpty());
            admin.api("PUT", path + "/row-grants", Map.of("userId", uid, "key", "002", "version", 2), 200);
            st.execute("TRUNCATE table_data.assigned_assets");
            assertTrue(admin.api("GET", path + "/permissions", null, 200).get("rowGrants").isEmpty());
        }
        user.api("POST", "/query", Map.of("sql", "SELECT * FROM row_edit_grants"), 403);
    }

    @Test
    void onlyMainAdministratorCanChangeRoles() throws Exception {
        var main = new Browser("admin", "admin");
        long manager = fixture("delegated_manager"), peer = fixture("delegated_peer");
        long member = fixture("ordinary_member");
        String users = "/admin/users/";
        main.api("PUT", users + manager, account(main, manager, "ADMIN", true, Map.of()), 200);
        main.api("PUT", users + peer, account(main, peer, "ADMIN", true, Map.of()), 200);
        var delegated = new Browser("delegated_manager", "fixture");
        delegated.api("PUT", users + member, account(main, member, "ADMIN", true, Map.of()), 403);
        delegated.api("PUT", users + peer, account(main, peer, "USER", true, Map.of()), 403);
        delegated.api("PUT", users + peer, account(main, peer, "ADMIN", false, Map.of()), 403);
        delegated.api("PUT", users + manager, account(main, manager, "USER", true, Map.of()), 403);
        delegated.api("PUT", users + member, account(main, member, "USER", true, Map.of("unit", "A")), 200);
        main.api("PUT", users + manager, account(main, manager, "USER", true, Map.of()), 200);
        delegated.api("GET", "/admin/users", null, 403);
    }

    @Test
    void existingSessionUsesCurrentAccountAndAllMappings() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("policyuser");
        var user = new Browser("policyuser", "fixture");
        long a =
                admin.create(
                        "CREATE TABLE policy_a (id int PRIMARY KEY, owner text, dept varchar(10),"
                                + " note text)");
        long b = admin.create("CREATE TABLE policy_b (id int PRIMARY KEY)");
        String policy = "/admin/tables/" + a,
                rows = "/tables/" + a + "/rows",
                who = "/admin/users/" + uid;
        admin.api(
                "PUT",
                who,
                account(admin, uid, "USER", true, Map.of("code", "001", "unit", "T")),
                200);
        admin.api("PUT", policy + "/permissions", Map.of("userId", uid, "enabled", true), 204);
        admin.api("PUT", policy + "/visibility", Map.of("enabled", true), 200);
        admin.api("PUT", policy + "/visibility", Map.of("enabled", false), 200);
        var row =
                admin.api(
                        "POST",
                        rows,
                        Map.of(
                                "version",
                                1,
                                "values",
                                Map.of("id", "1", "owner", "001", "dept", "T")),
                        200);
        user.api("DELETE", rows, patch(row, Map.of()), 403);
        for (var pair : Map.of("code", "owner", "unit", "dept").entrySet())
            admin.api(
                    "PUT",
                    policy + "/mappings",
                    Map.of("attribute", pair.getKey(), "column", pair.getValue(), "active", true),
                    200);
        user.api("PATCH", rows, patch(row, Map.of("owner", "001")), 403);
        row = user.api("PATCH", rows, patch(row, Map.of("note", "ok")), 200);
        admin.api(
                "PUT",
                who,
                account(admin, uid, "USER", true, Map.of("code", "1", "unit", "T")),
                200);
        user.api("DELETE", rows, patch(row, Map.of()), 403);
        for (String value : List.of("", " ")) {
            admin.api("PUT", who, account(admin, uid, "USER", true, Map.of("code", value)), 200);
            user.api("PATCH", rows, patch(row, Map.of("note", "x")), 403);
        }
        for (String kind : List.of("LEFT", "RIGHT", "FULL OUTER", "INNER", "CROSS")) {
            String sql =
                    "SELECT x.id AS first FROM policy_a AS x "
                            + kind
                            + " JOIN policy_b y"
                            + (kind.equals("CROSS") ? "" : " ON x.id=y.id");
            user.api("POST", "/query", Map.of("sql", sql), 403);
            admin.api("POST", "/query", Map.of("sql", sql), 200);
        }
        user.api(
                "POST",
                "/query",
                Map.of("sql", "SELECT x.id FROM policy_a x JOIN policy_a y ON x.id=y.id"),
                200);
        admin.api("PUT", who, account(admin, uid, "ADMIN", true, Map.of()), 200);
        user.api("GET", "/admin/users", null, 200);
        user.api("GET", "/tables/" + b, null, 200);
        long main = admin.api("GET", "/admin/users", null, 200).get(0).get("id").asLong();
        admin.api(
                "PUT", "/admin/users/" + main, account(admin, main, "USER", false, Map.of()), 403);
        admin.api("PUT", who, account(admin, uid, "USER", true, Map.of()), 200);
        user.api("GET", "/admin/users", null, 403);
        admin.api("PUT", who, account(admin, uid, "USER", false, Map.of()), 200);
        user.api("GET", rows, null, 403);
    }

    @Test
    void alterPreviewBackupAndAtomicRollback() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE alter_fixture (id int PRIMARY KEY, label text)");
        String path = "/admin/tables/" + id + "/alter", rows = "/tables/" + id + "/rows";
        admin.api(
                "POST",
                rows,
                Map.of("version", 1, "values", Map.of("id", "1", "label", "kept")),
                200);
        String sql = "ALTER TABLE alter_fixture DROP COLUMN label";
        var preview = admin.api("POST", path + "/preview", Map.of("sql", sql), 200);
        assertEquals(1, preview.get("count").asInt());
        assertTrue(preview.get("resets").asBoolean());
        assertEquals(1, preview.at("/after/columns").size());
        String token = preview.get("token").asString();
        admin.api(
                "POST", path, Map.of("sql", sql, "token", token, "confirmation", "different"), 400);
        var confirm = Map.of("sql", sql, "token", token, "confirmation", "alter_fixture");
        try (var c = bootstrap();
                var s = c.createStatement()) {
            s.execute("REVOKE INSERT ON log_data.table_backup_rows FROM app_ddl");
            try {
                admin.api("POST", path, confirm, 400);
            } finally {
                s.execute("GRANT INSERT ON log_data.table_backup_rows TO app_ddl");
            }
            assertEquals(
                    "kept",
                    admin.api("GET", rows, null, 200).at("/rows/0/values/label").asString());
            s.execute("REVOKE INSERT ON log_data.audit_log FROM app_ddl");
            try {
                admin.api("POST", path, confirm, 400);
            } finally {
                s.execute("GRANT INSERT ON log_data.audit_log TO app_ddl");
            }
            assertEquals(
                    "kept",
                    admin.api("GET", rows, null, 200).at("/rows/0/values/label").asString());
            admin.api("POST", path, confirm, 200);
            try (var r =
                    s.executeQuery(
                            "SELECT row_data->>'label' FROM log_data.table_backup_rows WHERE"
                                    + " row_data->>'label'='kept'")) {
                assertTrue(r.next());
            }
        }
        admin.api("POST", rows, Map.of("version", 1, "values", Map.of("id", "2")), 409);
        for (String clause :
                List.of(
                        "ADD COLUMN s varchar(30)",
                        "RENAME COLUMN s TO t",
                        "ALTER COLUMN t TYPE varchar(40)",
                        "ALTER COLUMN t SET DEFAULT 'x'",
                        "ALTER COLUMN t SET NOT NULL",
                        "ALTER COLUMN t DROP NOT NULL",
                        "ADD CONSTRAINT alt_unique UNIQUE(t)",
                        "DROP CONSTRAINT alt_unique",
                        "DROP CONSTRAINT alter_fixture_pkey, ADD CONSTRAINT alter_fixture_pkey"
                                + " PRIMARY KEY(t)",
                        "DROP CONSTRAINT alter_fixture_pkey",
                        "ADD PRIMARY KEY(id)")) {
            sql = "ALTER TABLE alter_fixture " + clause;
            var p = admin.api("POST", path + "/preview", Map.of("sql", sql), 200);
            admin.api("POST", path, Map.of("sql", sql, "token", p.get("token").asString()), 200);
        }
    }

    @Test
    void concurrentRowChangesAndPolicyLock() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE races (id int PRIMARY KEY, value text)");
        String rows = "/tables/" + id + "/rows";
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            for (var pair :
                    List.of(
                            List.of("PATCH", "PATCH"),
                            List.of("DELETE", "DELETE"),
                            List.of("PATCH", "DELETE"))) {
                String key = UUID.randomUUID().toString();
                var row =
                        admin.api(
                                "POST",
                                rows,
                                Map.of(
                                        "version",
                                        1,
                                        "values",
                                        Map.of(
                                                "id",
                                                String.valueOf(pair.hashCode()),
                                                "value",
                                                key)),
                                200);
                var gate = new java.util.concurrent.CyclicBarrier(2);
                var calls = new ArrayList<java.util.concurrent.Future<Integer>>();
                for (String method : pair)
                    calls.add(
                            pool.submit(
                                    () -> {
                                        gate.await();
                                        var request =
                                                HttpRequest.newBuilder(url("/api" + rows))
                                                        .header("X-CSRF-TOKEN", admin.csrf)
                                                        .header("Content-Type", "application/json")
                                                        .method(
                                                                method,
                                                                HttpRequest.BodyPublishers.ofString(
                                                                        json.writeValueAsString(
                                                                                patch(
                                                                                        row,
                                                                                        Map.of(
                                                                                                "value",
                                                                                                UUID.randomUUID()
                                                                                                        .toString())))))
                                                        .build();
                                        return admin.http
                                                .send(
                                                        request,
                                                        HttpResponse.BodyHandlers.discarding())
                                                .statusCode();
                                    }));
                var statuses = List.of(calls.get(0).get(), calls.get(1).get());
                assertTrue(
                        statuses.contains(409)
                                && (statuses.contains(200) || statuses.contains(204)),
                        statuses.toString());
            }
            long uid = fixture("racer");
            var user = new Browser("racer", "fixture");
            admin.api("PUT", "/admin/tables/" + id + "/visibility", Map.of("enabled", true), 200);
            try (var c = bootstrap();
                    var s = c.createStatement()) {
                c.setAutoCommit(false);
                s.executeUpdate("UPDATE hr_data.users SET active=false WHERE id=" + uid);
                var future = pool.submit(() -> user.api("GET", rows, null, 403));
                while (!future.isDone()) {
                    try (var r =
                            s.executeQuery(
                                    "SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND"
                                            + " NOT granted")) {
                        r.next();
                        if (r.getInt(1) > 0) break;
                    }
                    Thread.sleep(10);
                }
                c.commit();
                future.get();
            }
        }
    }

    @Test
    void databaseLockTimeoutAndDeadlockRollBackTheRequest() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE lock_events (k int PRIMARY KEY, label text UNIQUE)");
        String rows = "/tables/" + id + "/rows";
        admin.api(
                "POST",
                rows,
                Map.of("version", 1, "values", Map.of("k", "1", "label", "one")),
                200);
        var second =
                admin.api(
                        "POST",
                        rows,
                        Map.of("version", 1, "values", Map.of("k", "2", "label", "two")),
                        200);
        var update = patch(second, Map.of("label", "pending"));
        try (var c = bootstrap();
                var sql = c.createStatement();
                var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            c.setAutoCommit(false);
            sql.execute("SELECT k FROM table_data.lock_events WHERE k=2 FOR UPDATE");
            assertTrue(
                    admin.api("PATCH", rows, update, 409)
                            .get("message")
                            .asString()
                            .contains("사용 중"));
            c.rollback();

            // The API holds row two while it waits for the uncommitted unique value in row one.
            sql.execute("SET LOCAL deadlock_timeout='10s'");
            sql.execute("SET LOCAL statement_timeout='12s'");
            sql.execute("UPDATE table_data.lock_events SET label='pending' WHERE k=1");
            var request = pool.submit(() -> admin.api("PATCH", rows, update, 409));
            awaitBlocked("app_crud", "transactionid");
            sql.execute("SELECT k FROM table_data.lock_events WHERE k=2 FOR UPDATE");
            assertTrue(request.get().get("message").asString().contains("새로고침"));
            c.rollback();
            try (var r =
                    sql.executeQuery(
                            "SELECT string_agg(label, ',' ORDER BY k) FROM"
                                + " table_data.lock_events")) {
                assertTrue(r.next());
                assertEquals("one,two", r.getString(1));
            }
            try (var p =
                    c.prepareStatement(
                            "SELECT count(*) FROM log_data.audit_log WHERE table_id=? AND"
                                + " operation='UPDATE' AND result='SUCCESS'")) {
                p.setLong(1, id);
                try (var r = p.executeQuery()) {
                    assertTrue(r.next());
                    assertEquals(0, r.getInt(1));
                }
            }
        }
    }

    @org.springframework.beans.factory.annotation.Autowired dev.applcontainer.data.DataService data;

    byte[] workbook(String... keys) throws Exception {
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                var out = new java.io.ByteArrayOutputStream()) {
            var sheet = book.createSheet();
            sheet.createRow(0).createCell(0).setCellValue("code");
            for (int i = 0; i < keys.length; i++)
                sheet.createRow(i + 1).createCell(0).setCellValue(keys[i]);
            book.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void workbookImportIsAtomicAndIdempotent() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE sheet_fixture(code text PRIMARY KEY)");
        byte[] good = workbook("0001", "0002"), bad = workbook("0003", "0001");
        UUID request = UUID.randomUUID();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var auth =
                    new org.springframework.security.authentication.TestingAuthenticationToken(
                            "admin", "", "ROLE_ADMIN");
            java.util.concurrent.Callable<Integer> importFile =
                    () -> {
                        var context =
                                org.springframework.security.core.context.SecurityContextHolder
                                        .getContext();
                        context.setAuthentication(auth);
                        try {
                            return data.importExcel(id, 1, request, good);
                        } finally {
                            org.springframework.security.core.context.SecurityContextHolder
                                    .clearContext();
                        }
                    };
            for (var future : pool.invokeAll(List.of(importFile, importFile)))
                assertEquals(2, future.get());
            org.springframework.security.core.context.SecurityContextHolder.getContext()
                    .setAuthentication(auth);
            try {
                assertThrows(
                        dev.applcontainer.web.Problem.class,
                        () -> data.importExcel(id, 1, request, bad));
                assertThrows(
                        dev.applcontainer.data.ExcelRows.Invalid.class,
                        () -> data.importExcel(id, 1, UUID.randomUUID(), bad));
            } finally {
                org.springframework.security.core.context.SecurityContextHolder.clearContext();
            }
        }
        assertEquals(2, admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows").size());
    }

    @Test
    void databaseDumpRestoresInSeparatePostgres(@org.junit.jupiter.api.io.TempDir Path work)
            throws Exception {
        var admin = new Browser("admin", "admin");
        long id =
                admin.create(
                        "CREATE TABLE restore_fixture(k bigint GENERATED ALWAYS AS IDENTITY PRIMARY"
                                + " KEY, note text UNIQUE)");
        admin.api(
                "POST",
                "/tables/" + id + "/rows",
                Map.of("version", 1, "values", Map.of("note", "복구 확인")),
                200);
        long uid = fixture("restoreuser");
        admin.api(
                "PUT",
                "/admin/users/" + uid,
                account(admin, uid, "USER", true, Map.of("code", "009")),
                200);
        admin.api(
                "PUT",
                "/admin/tables/" + id + "/permissions",
                Map.of("userId", uid, "enabled", true),
                204);
        postgres.copyFileToContainer(
                MountableFile.forHostPath(Path.of("scripts/backup.sh").toAbsolutePath()),
                "/tmp/backup.sh");
        var dumped =
                postgres.execInContainer(
                        "env",
                        "PGDATABASE=applcontainer",
                        "PGHOST=127.0.0.1",
                        "PGUSER=app_backup",
                        "PGPASSWORD=test-backup",
                        "BACKUP_DIR=/tmp/acceptance-backups",
                        "sh",
                        "/tmp/backup.sh",
                        "manual");
        assertEquals(0, dumped.getExitCode(), dumped.getStderr());
        String filename =
                dumped.getStdout()
                        .lines()
                        .filter(x -> x.startsWith("backup SUCCESS"))
                        .findFirst()
                        .orElseThrow()
                        .split(" ")[2];
        Path dump = work.resolve("db.dump");
        postgres.copyFileFromContainer("/tmp/acceptance-backups/" + filename, dump.toString());
        // Simulate an expired archive and a failed scheduled dump on a private backup volume.
        String storage = "/tmp/acceptance-backups";
        var seed =
                postgres.execInContainer(
                        "sh",
                        "-ec",
                        "cd "
                                + storage
                                + " && cp "
                                + filename
                                + " applcontainer_20000101_020000.dump && touch -d '45 days ago'"
                                + " applcontainer_20000101_020000.dump");
        assertEquals(0, seed.getExitCode());
        // Use another date in the filename to avoid a same-second collision with the manual dump.
        assertEquals(
                0,
                postgres.execInContainer("mv", storage + "/" + filename, storage + "/manual.dump")
                        .getExitCode());
        var failure =
                postgres.execInContainer(
                        "env",
                        "PGDATABASE=missing",
                        "PGHOST=127.0.0.1",
                        "PGUSER=app_backup",
                        "PGPASSWORD=test-backup",
                        "BACKUP_DIR=" + storage,
                        "sh",
                        "/tmp/backup.sh",
                        "scheduled");
        assertNotEquals(0, failure.getExitCode());
        assertEquals(
                0,
                postgres.execInContainer(
                                "test", "-s", storage + "/applcontainer_20000101_020000.dump")
                        .getExitCode());
        var scheduled =
                postgres.execInContainer(
                        "env",
                        "PGDATABASE=applcontainer",
                        "PGHOST=127.0.0.1",
                        "PGUSER=app_backup",
                        "PGPASSWORD=test-backup",
                        "BACKUP_DIR=" + storage,
                        "sh",
                        "/tmp/backup.sh",
                        "scheduled");
        assertEquals(0, scheduled.getExitCode(), scheduled.getStderr());
        assertEquals(
                1,
                postgres.execInContainer(
                                "test", "-e", storage + "/applcontainer_20000101_020000.dump")
                        .getExitCode());
        try (var target =
                new PostgreSQLContainer("postgres:18.7-trixie")
                        .withDatabaseName("role_setup")
                        .withUsername("bootstrap")
                        .withPassword("test-bootstrap")
                        .withEnv("META_PASSWORD", "test-meta")
                        .withEnv("CRUD_PASSWORD", "test-crud")
                        .withEnv("QUERY_PASSWORD", "test-query")
                        .withEnv("DDL_PASSWORD", "test-ddl")
                        .withEnv("MIGRATION_PASSWORD", "test-migration")
                        .withEnv("BACKUP_PASSWORD", "test-backup")
                        .withCopyFileToContainer(
                                MountableFile.forHostPath(
                                        Path.of("db/init/01-roles.sql").toAbsolutePath()),
                                "/docker-entrypoint-initdb.d/01-roles.sql")) {
            target.start();
            target.copyFileToContainer(MountableFile.forHostPath(dump), "/tmp/db.dump");
            var restore =
                    target.execInContainer(
                            "pg_restore",
                            "-U",
                            "bootstrap",
                            "--exit-on-error",
                            "--create",
                            "-d",
                            "postgres",
                            "/tmp/db.dump");
            assertEquals(0, restore.getExitCode(), restore.getStderr());
            target.copyFileToContainer(
                    MountableFile.forHostPath(Path.of("db/upgrade/rebind.sql").toAbsolutePath()),
                    "/tmp/rebind.sql");
            var rebind =
                    target.execInContainer(
                            "psql",
                            "-U",
                            "bootstrap",
                            "-d",
                            "applcontainer",
                            "-f",
                            "/tmp/rebind.sql");
            assertEquals(0, rebind.getExitCode(), rebind.getStderr());
            try (var c =
                            DriverManager.getConnection(
                                    target.getJdbcUrl().replace("/role_setup", "/applcontainer"),
                                    "bootstrap",
                                    "test-bootstrap");
                    var s = c.createStatement();
                    var r =
                            s.executeQuery(
                                    """
                                    SELECT k,note,u.username,a.attribute_value FROM table_data.restore_fixture
                                    CROSS JOIN table_data.table_registry t JOIN table_data.table_permissions p ON p.table_id=t.id
                                    JOIN hr_data.users u ON u.id=p.user_id JOIN hr_data.user_attributes a ON a.user_id=u.id
                                    WHERE t.relation_id='table_data.restore_fixture'::regclass::oid AND u.username='restoreuser'
                                    AND EXISTS (SELECT 1 FROM log_data.audit_log WHERE table_id=t.id AND operation='INSERT')
                                    AND EXISTS (SELECT 1 FROM log_data.flyway_schema_history WHERE version='3' AND success)
                                    """)) {
                assertTrue(r.next());
                assertEquals("복구 확인", r.getString(2));
                assertEquals("009", r.getString(4));
            }
        }
    }

    void awaitBlocked(String role, String event) throws Exception {
        long until = System.nanoTime() + 3_000_000_000L;
        try (var c = bootstrap();
                var p =
                        c.prepareStatement(
                                "SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE usename=? AND"
                                        + " wait_event_type='Lock' AND (?='' OR wait_event=?))")) {
            p.setString(1, role);
            p.setString(2, event);
            p.setString(3, event);
            do {
                try (var r = p.executeQuery()) {
                    r.next();
                    if (r.getBoolean(1)) return;
                }
                Thread.sleep(10);
            } while (System.nanoTime() < until);
        }
        fail("Expected PostgreSQL lock wait for " + role);
    }

    @Test
    void attributeChangeWaitsForRowWriterAndInvalidatedMappingDeniesDelete() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("attribute_race");
        var user = new Browser("attribute_race", "fixture");
        long id =
                admin.create(
                        "CREATE TABLE attribute_race(code text PRIMARY KEY,owner text,value text)");
        String policy = "/admin/tables/" + id,
                rows = "/tables/" + id + "/rows",
                accountPath = "/admin/users/" + uid;
        admin.api(
                "PUT",
                accountPath,
                account(admin, uid, "USER", true, Map.of("employee", "001")),
                200);
        admin.api("PUT", policy + "/visibility", Map.of("enabled", true), 200);
        var mapping = Map.of("attribute", "employee", "column", "owner", "active", true);
        admin.api("PUT", policy + "/mappings", mapping, 200);
        var row =
                admin.api(
                        "POST",
                        rows,
                        Map.of("version", 1, "values", Map.of("code", "k", "owner", "001")),
                        200);
        var revoke = account(admin, uid, "USER", true, Map.of("employee", "002"));
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
                var c = bootstrap();
                var s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("SELECT * FROM table_data.attribute_race WHERE code='k' FOR UPDATE");
            var write =
                    pool.submit(
                            () -> user.api("PATCH", rows, patch(row, Map.of("value", "ok")), 200));
            awaitBlocked("app_crud", "");
            var change = pool.submit(() -> admin.api("PUT", accountPath, revoke, 200));
            awaitBlocked("app_meta_user", "advisory");
            c.commit();
            write.get();
            change.get();
        }
        var current = user.api("GET", rows, null, 200).at("/rows/0");
        user.api("DELETE", rows, patch(current, Map.of()), 403);
        String sql = "ALTER TABLE attribute_race RENAME COLUMN owner TO holder";
        var preview = admin.api("POST", policy + "/alter/preview", Map.of("sql", sql), 200);
        assertEquals(1, preview.get("invalidated").size());
        admin.api(
                "POST",
                policy + "/alter",
                Map.of("sql", sql, "token", preview.get("token").asString()),
                200);
        assertFalse(
                admin.api("GET", policy + "/permissions", null, 200)
                        .at("/mappings/0/active")
                        .asBoolean());
        assertFalse(user.api("GET", rows, null, 200).at("/rows/0/editable").asBoolean());
    }

    @Test
    void schemaWriterWaitsForWorkbookUploadAndRejectsStalePreview() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE excel_race(code text PRIMARY KEY)");
        String path = "/admin/tables/" + id;
        String sql = "ALTER TABLE excel_race ADD COLUMN note text";
        var preview = admin.api("POST", path + "/alter/preview", Map.of("sql", sql), 200);
        String boundary = "workbook-boundary";
        var out = new java.io.ByteArrayOutputStream();
        out.write(
                ("--"
                                + boundary
                                + "\r\n"
                                + "Content-Disposition: form-data; name=\"file\";"
                                + " filename=\"fixture.xlsx\"\r\n"
                                + "Content-Type:"
                                + " application/vnd.openxmlformats-officedocument.spreadsheetml.sheet\r\n\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        out.write(workbook("001"));
        out.write(
                ("\r\n--" + boundary + "--\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var upload =
                HttpRequest.newBuilder(
                                url(
                                        "/api"
                                                + path
                                                + "/excel?version=1&requestId="
                                                + UUID.randomUUID()))
                        .header("X-CSRF-TOKEN", admin.csrf)
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                        .build();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
                var c = bootstrap();
                var s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("LOCK TABLE table_data.excel_race IN ACCESS EXCLUSIVE MODE");
            var importing = pool.submit(() -> admin.send(upload, 200));
            awaitBlocked("app_crud", "");
            var alter =
                    pool.submit(
                            () ->
                                    admin.api(
                                            "POST",
                                            path + "/alter",
                                            Map.of(
                                                    "sql",
                                                    sql,
                                                    "token",
                                                    preview.get("token").asString()),
                                            409));
            awaitBlocked("app_meta_user", "advisory");
            c.commit();
            importing.get();
            alter.get();
        }
    }

    private JsonNode uploadCsv(Browser browser, long id, String target, String csv, int status)
            throws Exception {
        String body = "--csv-boundary\r\nContent-Disposition: form-data; name=\"file\";"
                + " filename=\"sample.CSV\"\r\nContent-Type: text/csv\r\n\r\n"
                + csv + "\r\n--csv-boundary--\r\n";
        var req = HttpRequest.newBuilder(url("/api/admin/tables/" + id + "/excel" + target))
                .header("X-CSRF-TOKEN", browser.csrf)
                .header("Content-Type", "multipart/form-data; boundary=csv-boundary")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return json.readTree(browser.send(req, status));
    }

    @Test
    void csvPreviewAndAtomicImport() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE csv_assets(code varchar(8) PRIMARY KEY, note text DEFAULT '기본')");
        String csv = "\uFEFFcode,note\r\n001,\"가, \"\"나\"\"\r\n다\"\r\n002,\r\n003,\"\"\r\n004,#NULL\r\n005,##NULL\r\n";
        String preview = "/preview?version=1";
        var sample = uploadCsv(admin, id, preview, csv, 200);
        assertEquals(5, sample.get("count").asInt());
        assertEquals("가, \"나\"\r\n다", sample.at("/sample/0/values/note").asString());
        assertTrue(sample.get("errors").isEmpty());
        String apply = "?version=1&requestId=" + UUID.randomUUID();
        assertEquals(5, uploadCsv(admin, id, apply, csv, 200).get("count").asInt());
        assertEquals(5, uploadCsv(admin, id, apply, csv, 200).get("count").asInt());
        String broken = "code,note\n006,valid\n001,duplicate";
        uploadCsv(admin, id, "?version=1&requestId=" + UUID.randomUUID(), broken, 400);
        var rows = admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows");
        assertEquals(5, rows.size());
        assertEquals("001", rows.at("/0/values/code").asString());
        assertEquals("기본", rows.at("/1/values/note").asString());
        assertEquals("", rows.at("/2/values/note").asString());
        assertTrue(rows.at("/3/values/note").isNull());
        assertEquals("#NULL", rows.at("/4/values/note").asString());
        assertEquals(2, uploadCsv(admin, id, preview, "code,note\n006,x,y", 200).at("/errors/0/row").asInt());
        assertEquals(1, uploadCsv(admin, id, preview, "code,\n006,x", 200).at("/errors/0/row").asInt());
        uploadCsv(admin, id, preview, "code,note\n006,\"open", 400);
    }

    @Test
    void bulkPreviewValidationAndThreeThousandRows() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE bulk_preview(code varchar(12) PRIMARY KEY)");
        var keys =
                java.util.stream.IntStream.rangeClosed(1, 3001)
                        .mapToObj(i -> "K" + i)
                        .toArray(String[]::new);
        byte[] book = workbook(keys);
        var context = org.springframework.security.core.context.SecurityContextHolder.getContext();
        context.setAuthentication(
                new org.springframework.security.authentication.TestingAuthenticationToken(
                        "admin", "", "ROLE_ADMIN"));
        try {
            var preview = data.previewExcel(id, 1, book);
            assertEquals(3001, preview.count());
            assertEquals(20, preview.sample().size());
            assertTrue(preview.errors().isEmpty());
            var failures = data.previewExcel(id, 1, workbook("x".repeat(13), "y".repeat(20)));
            assertEquals(
                    List.of(2, 3),
                    failures.errors().stream()
                            .map(dev.applcontainer.data.ExcelRows.Issue::row)
                            .toList());
            assertEquals("code", failures.errors().getFirst().column());
            assertEquals(3001, data.importExcel(id, 1, UUID.randomUUID(), book));
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
        assertEquals(
                "K999",
                admin.api("GET", "/tables/" + id + "/rows?offset=3000&limit=1", null, 200)
                        .at("/rows/0/values/code")
                        .asString());
    }

    @Test
    void schemaChangeWaitsForRunningSql() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE join_schema_wait(code text PRIMARY KEY)");
        String sql = "ALTER TABLE join_schema_wait ADD COLUMN extra int",
                path = "/admin/tables/" + id + "/alter";
        var preview = admin.api("POST", path + "/preview", Map.of("sql", sql), 200);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
                var c = bootstrap();
                var s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("LOCK TABLE table_data.join_schema_wait IN ACCESS EXCLUSIVE MODE");
            var read =
                    pool.submit(
                            () ->
                                    admin.api(
                                            "POST",
                                            "/query",
                                            Map.of("sql", "SELECT * FROM join_schema_wait"),
                                            200));
            awaitBlocked("app_query", "");
            var alter =
                    pool.submit(
                            () ->
                                    admin.api(
                                            "POST",
                                            path,
                                            Map.of(
                                                    "sql",
                                                    sql,
                                                    "token",
                                                    preview.get("token").asString()),
                                            200));
            awaitBlocked("app_meta_user", "advisory");
            c.commit();
            assertEquals(1, read.get().get("columns").size());
            alter.get();
        }
        assertEquals(
                2,
                admin.api("POST", "/query", Map.of("sql", "SELECT * FROM join_schema_wait"), 200)
                        .get("columns")
                        .size());
    }
}
