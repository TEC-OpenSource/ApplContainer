package dev.applcontainer;

import static org.junit.jupiter.api.Assertions.*;

import dev.applcontainer.im.ImLogCapture;

import org.junit.jupiter.api.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.*;

import tools.jackson.databind.*;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

@org.springframework.context.annotation.Import({dev.applcontainer.authentication.EaiFixture.class, dev.applcontainer.im.DirectoryFixture.class})
@org.springframework.test.context.TestPropertySource(properties = {"IM_DB_PASSWORD=directory-test",
        "IM_SETTINGS_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="})
abstract class DatabaseContract {
    @org.springframework.beans.factory.annotation.Autowired dev.applcontainer.authentication.EaiFixture eai;

    void enableTestEai() throws SQLException {
        try (var c = bootstrap(); var p = c.prepareStatement("UPDATE hr_data.eai_settings SET enabled=true,endpoint=?,"
                + "system_id='test',login_id='login',logout_id='logout' WHERE id=1")) {
            p.setString(1,eai.url()); p.executeUpdate();
        }
    }

    abstract Connection bootstrap() throws SQLException;

    abstract void awaitRowLock() throws Exception;

    abstract long fixture(String name) throws SQLException;

    @org.springframework.beans.factory.annotation.Value("${app.query-limit}") int queryLimit;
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

        List<Long> visibleTables() throws Exception {
            return api("GET", "/tables", null, 200).valueStream().map(t -> t.get("id").asLong()).toList();
        }
    }

    HttpResponse<String> login(HttpClient client, String name, String password) throws Exception {
        var page = client.send(HttpRequest.newBuilder(url("/login")).GET().build(),HttpResponse.BodyHandlers.ofString());
        var csrf = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(page.body());
        assertTrue(csrf.find());
        return client.send(HttpRequest.newBuilder(url("/login")).header("Accept", "text/html")
                .header("Content-Type","application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("username="+name+"&password="+password+"&_csrf="+csrf.group(1)))
                .build(),HttpResponse.BodyHandlers.ofString());
    }

    private String refusedLogin(String name, String password) throws Exception {
        try (var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build()) {
            var result = login(client, name, password);
            assertEquals(302,result.statusCode());
            return result.headers().firstValue("location").orElseThrow();
        }
    }

    void errorPage(HttpResponse<String> response, int status, String title) {
        assertEquals(status, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/html"));
        assertTrue(response.body().contains("HTTP " + status));
        assertTrue(response.body().contains("<h1>" + title + "</h1>"));
        assertTrue(response.body().contains(response.headers().firstValue("X-Request-ID").orElseThrow()));
        assertFalse(response.body().contains("Exception"));
        assertFalse(response.body().contains("Whitelabel"));
        assertFalse(response.body().toLowerCase(java.util.Locale.ROOT).contains(";jsessionid="));
        assertFalse(response.body().contains("dev.applcontainer"));
    }

    @Test
    void dropRequiresFreshAdminPreviewAndRemovesOnlyTheSelectedTable() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("drop_reader");
        var member = new Browser("drop_reader", "fixture");
        String name = "drop_sample";
        long id = admin.create("CREATE TABLE drop_sample (id INT PRIMARY KEY, label VARCHAR(40))");
        long other = admin.create("CREATE TABLE drop_keep (id INT PRIMARY KEY)");
        String target = "/admin/tables/" + id, drop = target + "/drop", rows = "/tables/" + id + "/rows";
        var row = admin.api("POST", rows, Map.of("version", 1, "values", Map.of("id", "1", "label", "first")), 200);
        var first = admin.api("POST", drop + "/preview", null, 200);
        assertEquals(1, first.get("count").asLong());
        assertEquals(name, first.get("table").asString());
        String token = first.get("token").asString();
        admin.api("POST", drop, Map.of("confirmation", name.toUpperCase(), "token", token), 400);
        admin.api("POST", drop, Map.of("confirmation", name), 409);
        admin.api("POST", "/admin/tables/" + other + "/drop", Map.of("confirmation", "drop_keep", "token", token), 409);
        admin.api("POST", "/admin/tables", Map.of("sql", "DROP TABLE drop_sample"), 400);
        admin.api("POST", "/query", Map.of("sql", "DROP TABLE drop_sample"), 400);
        admin.api("POST", rows + "/sql/preview", Map.of("version", 1, "sql", "DROP TABLE drop_sample"), 400);
        admin.api("PATCH", rows + "?undoable=true", patch(row, Map.of("label", "updated")), 200);
        admin.api("POST", drop, Map.of("confirmation", name, "token", token), 409);
        var second = admin.api("POST", drop + "/preview", null, 200);
        admin.api("PUT", target + "/permissions", Map.of("userId", uid, "enabled", true), 204);
        admin.api("POST", drop, Map.of("confirmation", name, "token", second.get("token")), 409);
        admin.api("PUT", target + "/edit-mode", Map.of("previous", "ATTRIBUTE", "mode", "ROW"), 200);
        admin.api("PUT", target + "/row-grants", Map.of("userId", uid, "key", "1", "version", 1), 200);
        var preview = admin.api("POST", drop + "/preview", null, 200);
        assertEquals(1, preview.get("readers").asInt());
        assertEquals(1, preview.get("rowGrants").asInt());
        var body = Map.of("confirmation", name, "token", preview.get("token"));
        member.api("POST", drop + "/preview", null, 403);
        member.api("POST", drop, body, 403);
        assertTrue(member.visibleTables().contains(id));
        admin.api("POST", drop, body, 204);
        admin.api("POST", drop, body, 403);
        assertFalse(admin.visibleTables().contains(id));
        assertTrue(admin.visibleTables().contains(other));
        assertFalse(member.visibleTables().contains(id));
        assertFalse(admin.api("GET", "/admin/tables", null, 200).valueStream()
                .anyMatch(t -> t.at("/metadata/name").asString().equals(name)));
        var events = admin.api("GET", "/admin/history?table=" + name, null, 200).get("events");
        for (String action : List.of("INSERT", "UPDATE", "DROP_TABLE"))
            assertTrue(events.valueStream().anyMatch(e -> e.get("operation").asString().equals(action)
                    && e.get("result").asString().equals("SUCCESS")), action);
        try (var c = bootstrap(); var sql = c.createStatement()) {
            for (String table : List.of("policy_data.table_permissions", "policy_data.row_edit_grants",
                    "policy_data.attribute_mappings", "log_data.update_undo"))
                try (var r = sql.executeQuery("SELECT count(*) FROM " + table + " WHERE table_id=" + id)) {
                    assertTrue(r.next());
                    assertEquals(0, r.getInt(1), table);
                }
        }
        long fresh = admin.create("CREATE TABLE drop_sample (id INT PRIMARY KEY)");
        assertNotEquals(id, fresh);
        assertFalse(member.visibleTables().contains(fresh));
        admin.api("POST", "/admin/tables/" + fresh + "/drop", body, 409);
    }

    @Test
    void browserErrorsHaveRecoveryLinksAndApiErrorsStayJson() throws Exception {
        try (var guest = HttpClient.newHttpClient()) {
            var missing = guest.send(HttpRequest.newBuilder(url("/unknown/guest-page"))
                    .header("Accept", "text/html, */*").build(), HttpResponse.BodyHandlers.ofString());
            errorPage(missing, 404, "페이지를 찾을 수 없습니다");
            var login = guest.send(HttpRequest.newBuilder(url("/tables")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(302, login.statusCode());
            assertTrue(login.headers().firstValue("Location").orElseThrow().endsWith("/login"));
        }
        fixture("page_reader");
        var user = new Browser("page_reader", "fixture");
        for (var path : List.of("/users", "/missing-page", "/error")) {
            var response = user.http.send(HttpRequest.newBuilder(url(path)).header("Accept", "text/html").build(),
                    HttpResponse.BodyHandlers.ofString());
            switch (path) {
                case "/users" -> errorPage(response, 403, "접근 권한이 없습니다");
                case "/missing-page" -> errorPage(response, 404, "페이지를 찾을 수 없습니다");
                default -> errorPage(response, 500, "서버 오류가 발생했습니다");
            }
            assertTrue(response.body().contains("href=\"/\""));
        }
        for (var path : List.of("/not/here", "/missing.html", "/css/no-such-file.css")) {
            var missing = user.http.send(HttpRequest.newBuilder(url(path)).build(), HttpResponse.BodyHandlers.ofString());
            errorPage(missing, 404, "페이지를 찾을 수 없습니다");
        }
        var unknown = user.http.send(HttpRequest.newBuilder(url("/api/no-such-route")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, unknown.statusCode());
        assertTrue(unknown.headers().firstValue("content-type").orElse("").contains("application/json"));
        assertTrue(unknown.body().contains("requestId"));
        user.api("GET", "/admin/history/recovery", null, 403);
        user.api("POST", "/admin/history/recovery/" + java.util.UUID.randomUUID(), Map.of(), 403);
        var api = user.http.send(HttpRequest.newBuilder(url("/api/admin/tables"))
                .header("Accept", "application/json").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, api.statusCode());
        assertEquals(403, json.readTree(api.body()).get("status").asInt());
    }

    @Test
    void missingLoginSettingsExplainInitialDataWithoutExposingDatabaseDetails() throws Exception {
        fixture("page_settings");
        try (var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
                var db = bootstrap(); var sql = db.createStatement()) {
            assertEquals(1, sql.executeUpdate("UPDATE hr_data.eai_settings SET id=2 WHERE id=1"));
            try {
                var response = login(client, "page_settings", "fixture");
                errorPage(response, 503, "필수 초기 데이터가 없습니다");
                assertTrue(response.body().contains("href=\"/login"));
                assertFalse(response.body().contains("eai_settings"));
            } finally {
                sql.executeUpdate("UPDATE hr_data.eai_settings SET id=1 WHERE id=2");
            }
        }
    }

    @Test
    void browserReusesVersionedAssetsButChecksPagesAndPermissionsOnEveryRequest() throws Exception {
        var admin = new Browser("admin", "admin");
        String prefix = null;
        for (String path : List.of("/", "/query", "/crud", "/tables", "/users", "/history", "/api/tables")) {
            var response = admin.http.send(HttpRequest.newBuilder(url(path)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), path);
            assertTrue(response.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"), path);
            if (path.startsWith("/api/")) continue;
            var script = Pattern.compile("src=\"(/assets/[0-9a-f]{64})/js/app[.]js\"").matcher(response.body());
            assertTrue(script.find(), path);
            if (prefix == null) prefix = script.group(1);
            assertEquals(prefix, script.group(1));
            assertTrue(response.body().contains(prefix + "/css/workspace.css"));
        }
        for (String file : List.of("/css/workspace.css", "/js/app.js", "/js/query-screen.js",
                "/vendor/grid/ag-grid-community.min.js", "/vendor/grid/main.esm.min.mjs", "/vendor/monaco/min/vs/loader.js")) {
            var response = admin.http.send(HttpRequest.newBuilder(url(prefix + file)).build(), HttpResponse.BodyHandlers.discarding());
            assertEquals(200, response.statusCode(), file);
            String policy = response.headers().firstValue("Cache-Control").orElseThrow();
            assertTrue(policy.contains("private") && policy.contains("immutable") && policy.contains("max-age="), file);
            assertFalse(policy.contains("no-store"), file);
        }
        try (var guest = HttpClient.newHttpClient()) {
            var response = guest.send(HttpRequest.newBuilder(url(prefix + "/js/app.js")).build(), HttpResponse.BodyHandlers.discarding());
            assertEquals(404, response.statusCode());
            assertTrue(response.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
        }
    }

    @Test
    void faviconIsAvailableBeforeAndAfterLogin() throws Exception {
        var icon = HttpRequest.newBuilder(url("/favicon.ico")).GET().build();
        try (var guest = HttpClient.newHttpClient()) {
            var login = guest.send(HttpRequest.newBuilder(url("/login")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(login.body().contains("rel=\"icon\" href=\"/favicon.ico"));
            var response = guest.send(icon, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, response.statusCode());
            assertTrue(response.headers().firstValue("Cache-Control").orElseThrow().contains("max-age=3600"));
            assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("image/"));
            assertArrayEquals(new byte[] {0, 0, 1, 0}, Arrays.copyOf(response.body(), 4));

            var admin = new Browser("admin", "admin");
            assertTrue(admin.send(HttpRequest.newBuilder(url("/")).GET().build(), 200)
                    .contains("rel=\"icon\" href=\"/favicon.ico"));
            var authenticated = admin.http.send(icon, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, authenticated.statusCode());
            assertArrayEquals(response.body(), authenticated.body());
        }
    }

    @Test
    void onlyMainAdministratorControlsEaiAndUnbindingNotifiesTheGateway() throws Exception {
        var admin = new Browser("admin","admin");
        long uid = fixture("eai_manager");
        admin.api("PUT","/admin/users/"+uid,account(admin,uid,"ADMIN",true,Map.of()),200);
        var employee = new Browser("eai_manager","fixture");
        String base = "/admin/users/integrations";
        employee.api("GET",base+"/eai",null,403);
        employee.api("GET",base+"/im",null,403);
        employee.api("PUT",base+"/im/connection",Map.of("revision",0),403);
        employee.api("PUT",base+"/im/query",Map.of("revision",0),403);
        employee.api("PUT",base+"/im/daily",Map.of("revision",0,"scheduled",false),403);
        employee.api("POST",base+"/im/test",Map.of("connection",Map.of()),403);
        employee.api("POST",base+"/im/run",Map.of("mode","FULL"),403);
        assertTrue(refusedLogin("eai_manager","wrong").endsWith("/login?error"));
        var config = admin.api("GET",base+"/eai",null,200);
        var disabled = (tools.jackson.databind.node.ObjectNode)config.deepCopy();
        disabled.put("enabled",false);
        employee.api("PUT",base+"/eai",disabled,403);
        admin.api("PUT",base+"/eai",disabled,200);
        employee.api("GET","/tables",null,403);
        assertTrue(refusedLogin("eai_manager","fixture").endsWith("/login?error"));
        new Browser("admin","admin");
        int before = eai.logouts("eai_manager");
        var release = eai.holdLogoutReply("eai_manager");
        try {
            var logout = HttpRequest.newBuilder(url("/logout")).header("X-CSRF-TOKEN",employee.csrf)
                    .timeout(java.time.Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.noBody()).build();
            var response = employee.http.send(logout,HttpResponse.BodyHandlers.discarding());
            assertEquals(302,response.statusCode());
            assertTrue(response.headers().firstValue("location").orElseThrow().endsWith("/login?logout"));
            for (int i=0; i<100 && eai.logouts("eai_manager")==before; i++) Thread.sleep(20);
            assertEquals(before+1,eai.logouts("eai_manager"));
            employee.send(HttpRequest.newBuilder(url("/api/tables")).GET().build(),401);
        } finally {
            release.countDown();
        }
        var invalid = (tools.jackson.databind.node.ObjectNode)admin.api("GET",base+"/eai",null,200);
        invalid.put("enabled",true).put("loginId","");
        admin.api("PUT",base+"/eai",invalid,400);
    }

    @org.springframework.beans.factory.annotation.Autowired dev.applcontainer.im.ImSync imSync;

    @Test
    void imSettingsFailureAndRecoveryAreLoggedOnceEvenWithTheBatchOff() throws Exception {
        try (var c = bootstrap(); var sql = c.createStatement(); var logs = new ImLogCapture()) {
            String database = c.getMetaData().getDatabaseProductName();
            boolean mysql = database.equals("MySQL");
            sql.executeUpdate(mysql ? "RENAME TABLE hr_data.im_settings TO hr_data.im_settings_offline"
                    : "ALTER TABLE hr_data.im_settings RENAME TO im_settings_offline");
            try {
                imSync.daily();
                imSync.daily();
                assertEquals(1,logs.messages().size());
                assertTrue(logs.messages().getFirst().contains("result=FAILURE stage=IM_SETTINGS_READ database="+database));
            } finally {
                sql.executeUpdate(mysql ? "RENAME TABLE hr_data.im_settings_offline TO hr_data.im_settings"
                        : "ALTER TABLE hr_data.im_settings_offline RENAME TO im_settings");
            }
            imSync.daily();
            imSync.daily();
            assertEquals(2,logs.messages().size());
            assertTrue(logs.messages().getLast().contains("result=RECOVERED stage=IM_SETTINGS_READ database="+database));
            assertTrue(logs.messages().getLast().contains("failures=2"));
        }
    }

    private long failedImAttempts(Statement sql) throws SQLException {
        try (var r = sql.executeQuery("SELECT count(DISTINCT request_id) FROM log_data.audit_log"
                + " WHERE actor_id=0 AND operation='IM_SYNC' AND result='FAILURE'")) {
            assertTrue(r.next());
            return r.getLong(1);
        }
    }

    @Test
    void imSettingsSaveIndependentlyAndWaitForRequiredSections() throws Exception {
        var admin = new Browser("admin","admin");
        String base = "/admin/users/integrations/im";
        String clear = "UPDATE hr_data.im_settings SET revision=revision+1,configuration=NULL,sealed_password=NULL,"
                + "watermark=NULL,last_success=NULL,last_attempt=NULL,last_failure=NULL WHERE id=1";
        try (var c = bootstrap(); var sql = c.createStatement()) {
            sql.executeUpdate(clear);
            try {
                var initial = admin.api("GET",base,null,200);
                assertFalse(initial.get("passwordSaved").asBoolean());
                assertTrue(initial.get("passwordFromEnvironment").asBoolean());
                assertFalse(initial.toString().contains("directory-test"));
                String source = "SELECT '001' AS emp,'Y' AS employed,CURRENT_TIMESTAMP AS changed_at WHERE 1=0";
                var batch = new LinkedHashMap<String,Object>();
                batch.put("revision",initial.get("revision"));
                batch.put("scheduled",true);
                batch.put("time","25:10");
                batch.put("dailyQuery",source);
                batch.put("updatedColumn","changed_at");
                admin.api("PUT",base+"/daily",batch,400);
                batch.put("time","00:00");
                var daily = admin.api("PUT",base+"/daily",batch,200);
                assertTrue(daily.at("/config/scheduled").asBoolean());
                assertFalse(daily.get("dailyReady").asBoolean());
                imSync.daily();
                admin.api("POST",base+"/run",Map.of("mode","DAILY"),400);
                assertEquals(daily,admin.api("GET",base,null,200));

                var query = new LinkedHashMap<String,Object>();
                query.put("revision",daily.get("revision"));
                query.put("query",source);
                query.put("idColumn","emp");
                query.put("employmentColumn","employed");
                query.put("attributes",Map.of("사번","other"));
                admin.api("PUT",base+"/query",query,400);
                query.put("attributes",Map.of("사번","emp"));
                query.put("query","DELETE FROM example");
                admin.api("PUT",base+"/query",query,400);
                query.put("query",source);
                var mapped = admin.api("PUT",base+"/query",query,200);
                assertFalse(mapped.get("ready").asBoolean());
                assertEquals(source,mapped.at("/config/dailyQuery").asString());
                admin.api("PUT",base+"/daily",batch,409);
                assertEquals(mapped,admin.api("GET",base,null,200));

                var endpoint = Map.of("host","directory.invalid","port",1521,"service","fixture","username","reader");
                var connected = admin.api("PUT",base+"/connection",Map.of("revision",mapped.get("revision"),
                        "connection",endpoint,"password","directory-test"),200);
                assertTrue(connected.get("ready").asBoolean());
                assertTrue(connected.get("dailyReady").asBoolean());
                assertTrue(connected.get("passwordSaved").asBoolean());
                assertFalse(connected.get("passwordFromEnvironment").asBoolean());
                assertFalse(connected.toString().contains("directory-test"));
                assertEquals("emp",connected.at("/config/attributes/사번").asString());
                var other = Map.of("host","other.invalid","port",1521,"service","fixture","username","reader");
                admin.api("PUT",base+"/connection",Map.of("revision",connected.get("revision"),"connection",other),400);
                imSync.daily();
                var synced = admin.api("GET",base,null,200);
                assertTrue(synced.hasNonNull("watermark"));
                assertFalse(synced.hasNonNull("lastFailure"));
                batch.put("revision",synced.get("revision"));
                batch.put("scheduled",false);
                var off = admin.api("PUT",base+"/daily",batch,200);
                assertEquals(synced.get("watermark"),off.get("watermark"));
                assertEquals(source,off.at("/config/query").asString());
                query.put("revision",off.get("revision"));
                query.put("attributes",Map.of("사번","emp","팀","team"));
                var changed = admin.api("PUT",base+"/query",query,200);
                assertFalse(changed.hasNonNull("watermark"));
                assertFalse(changed.at("/config/scheduled").asBoolean());
                admin.api("POST",base+"/test",null,200);

                sql.executeUpdate(clear);
                var fresh = admin.api("GET",base,null,200);
                var only = admin.api("PUT",base+"/connection",Map.of("revision",fresh.get("revision"),
                        "connection",endpoint,"password","directory-test"),200);
                assertFalse(only.get("ready").asBoolean());
                assertTrue(only.at("/config/query").isNull());
                admin.api("POST",base+"/test",null,200);
                admin.api("POST",base+"/run",Map.of("mode","FULL"),400);
            } finally {
                sql.executeUpdate(clear);
            }
        }
    }

    private void assertDailyRecovery(Browser admin, String base, Statement sql, boolean manual) throws Exception {
        String watermark = admin.api("GET",base,null,200).get("watermark").asString();
        assertFalse(watermark.isBlank());
        sql.executeUpdate("UPDATE hr_data.im_settings SET last_success=NULL,last_attempt=NULL");
        boolean mysql = sql.getConnection().getMetaData().getDatabaseProductName().equals("MySQL");
        try (var logs = new ImLogCapture()) {
            long before = failedImAttempts(sql);
            sql.executeUpdate(mysql ? "RENAME TABLE hr_data.im_fixture TO hr_data.im_unavailable"
                    : "ALTER TABLE hr_data.im_fixture RENAME TO im_unavailable");
            try {
                imSync.daily();
                var failed = admin.api("GET",base,null,200);
                assertTrue(failed.hasNonNull("lastFailure"));
                assertEquals(watermark,failed.get("watermark").asString());
                imSync.daily();
                assertEquals(failed.get("lastFailure"),admin.api("GET",base,null,200).get("lastFailure"));
                assertEquals(before+1,failedImAttempts(sql));
                sql.executeUpdate("UPDATE hr_data.im_settings SET last_attempt=NULL");
                imSync.daily();
                assertEquals(before+2,failedImAttempts(sql));
            } finally {
                sql.executeUpdate(mysql ? "RENAME TABLE hr_data.im_unavailable TO hr_data.im_fixture"
                        : "ALTER TABLE hr_data.im_unavailable RENAME TO im_fixture");
            }
            imSync.daily();
            assertEquals(watermark,admin.api("GET",base,null,200).get("watermark").asString());
            assertEquals(1,logs.messages().size());
            assertTrue(logs.messages().getFirst().contains("result=FAILURE stage=IM_QUERY database=Oracle"));
            admin.api("POST",base+"/test",null,200);
            assertEquals(1,logs.messages().size());
            if (manual) {
                admin.api("POST",base+"/run",Map.of("mode","DAILY"),200);
            } else {
                sql.executeUpdate("UPDATE hr_data.im_settings SET last_attempt=NULL");
                imSync.daily();
            }
            imSync.daily();
            assertTrue(admin.api("GET",base,null,200).hasNonNull("lastSuccess"));
            assertEquals(2,logs.messages().size());
            assertTrue(logs.messages().getLast().contains("result=RECOVERED stage=IM_QUERY database=Oracle"));
            assertTrue(logs.messages().getLast().contains("failures=2"));
        }
    }

    @Test
    void syncUsesBoundEmployeeAndTimeFiltersAndPreservesRolesAndAudit() throws Exception {
        var admin = new Browser("admin","admin");
        enableTestEai();
        String base = "/admin/users/integrations/im";
        try (var c = bootstrap(); var sql = c.createStatement()) {
            sql.execute("CREATE TABLE hr_data.im_fixture(emp varchar(50), label varchar(50), team varchar(12),"
                    +"employed varchar(4),changed_at timestamp)");
            sql.executeUpdate("INSERT INTO hr_data.im_fixture VALUES('00123','Employee','OPS','Y','2025-01-01'),"
                    +"('00456','Second','DEV','Y','2025-01-01'),('admin','Untrusted','DEV','Y','2025-01-01')");
            String query = "-- full and single ; ?\r\nSELECT\r\n  emp,\tlabel, team, employed, changed_at"
                    + "\\nFROM/**/hr_data.im_fixture;\\n/* end */";
            String dailyQuery = "/* daily */ SELECT\\r\\n  * /* \"staff\" */\nFROM hr_data.im_fixture; -- end";
            var config = new LinkedHashMap<String,Object>();
            config.putAll(Map.of("host","directory.invalid","port",1521,"service","fixture","username","reader","query",query,
                    "dailyQuery",dailyQuery,"idColumn","emp","employmentColumn","employed","updatedColumn","changed_at"));
            config.put("attributes",Map.of("사번","emp","이름","label","팀","team"));
            config.put("time","00:00"); config.put("scheduled",true);
            var settings = admin.api("GET",base,null,200);
            var draft = Map.of("host","draft.invalid","port",1522,"service","preview","username","tester");
            var saved = Map.of("host","directory.invalid","port",1521,"service","fixture","username","reader");
            admin.api("POST",base+"/test",Map.of("connection",draft,"password","draft-only"),200);
            admin.api("POST",base+"/test",Map.of("connection",draft,"password","wrong"),400);
            assertEquals(settings,admin.api("GET",base,null,200));
            config.put("scheduled",false);
            for (var mapping : List.of(Map.of("팀","team"), Map.of("사번","label"))) {
                config.put("attributes",mapping);
                admin.api("PUT",base,Map.of("revision",settings.get("revision"),"config",config,"password","directory-test"),400);
            }
            config.put("attributes",Map.of("사번","EMP","이름","label","팀","team"));
            config.put("scheduled",true);
            admin.api("PUT",base,Map.of("revision",settings.get("revision"),"config",config,"password","directory-test"),200);
            settings = admin.api("GET",base,null,200);
            assertFalse(settings.toString().contains("directory-test"));
            assertEquals(query,settings.at("/config/query").asString());
            assertEquals(dailyQuery,settings.at("/config/dailyQuery").asString());
            try (var r = sql.executeQuery("SELECT sealed_password FROM hr_data.im_settings WHERE id=1")) {
                assertTrue(r.next()); assertFalse(r.getString(1).contains("directory-test"));
            }
            admin.api("POST",base+"/test",Map.of("connection",draft,"password","draft-only"),200);
            admin.api("POST",base+"/test",Map.of("connection",draft,"password",""),400);
            admin.api("POST",base+"/test",Map.of("connection",saved,"password","wrong"),400);
            admin.api("POST",base+"/test",Map.of("connection",saved,"password",""),200);
            assertEquals(settings,admin.api("GET",base,null,200));
            admin.api("POST",base+"/test",null,200);
            var single = admin.api("POST",base+"/run",Map.of("mode","SINGLE","target","00123"),200);
            assertEquals(1,single.get("updated").asInt());
            var employee = new Browser("00123","fixture");
            long uid;
            try (var r = sql.executeQuery("SELECT id FROM hr_data.users WHERE username='00123'")) {
                assertTrue(r.next()); uid=r.getLong(1);
            }
            admin.api("PUT","/admin/users/"+uid,account(admin,uid,"ADMIN",true,
                    Map.of("사번","00123","이름","Employee","팀","OPS","manual","keep")),200);
            sql.executeUpdate("UPDATE hr_data.im_fixture SET team='SEC' WHERE emp='00123'");
            var full = admin.api("POST",base+"/run",Map.of("mode","FULL"),200);
            assertEquals(2,full.get("updated").asInt());
            var list = employee.api("GET","/admin/users",null,200);
            for (var user : list) {
                if ("00123".equals(user.get("username").asString())) {
                    assertEquals("SEC",user.at("/attributes/팀").asString());
                    assertEquals("keep",user.at("/attributes/manual").asString());
                    assertEquals("ADMIN",user.get("role").asString());
                }
                if (user.get("mainAdmin").asBoolean()) assertFalse(user.get("imManaged").asBoolean());
            }
            config.put("attributes",Map.of("사번","emp"));
            admin.api("PUT",base,Map.of("revision",settings.get("revision"),"config",config),200);
            settings = admin.api("GET",base,null,200);
            assertEquals(json.valueToTree(List.of("사번")),employee.api("GET",base+"/attribute-keys",null,200));
            admin.api("POST",base+"/run",Map.of("mode","SINGLE","target","00123"),200);
            var attrs = admin.api("GET","/admin/users",null,200).valueStream()
                    .filter(u -> u.get("id").asLong()==uid).findFirst().orElseThrow().get("attributes");
            assertEquals("00123",attrs.get("사번").asString());
            assertFalse(attrs.has("팀"));
            assertFalse(attrs.has("이름"));
            assertEquals("keep",attrs.get("manual").asString());
            imSync.daily();
            assertDailyRecovery(admin,base,sql,false);
            assertDailyRecovery(admin,base,sql,true);
            sql.executeUpdate("INSERT INTO hr_data.im_fixture VALUES('00123','Duplicate','SEC','Y','2025-01-01')");
            admin.api("POST",base+"/run",Map.of("mode","FULL"),400);
            sql.executeUpdate("DELETE FROM hr_data.im_fixture WHERE label='Duplicate'");
            sql.executeUpdate("DELETE FROM hr_data.im_fixture WHERE emp='00456'");
            sql.executeUpdate("INSERT INTO hr_data.im_fixture VALUES('00789','Unknown','DEV','N','2025-01-01')");
            sql.executeUpdate("UPDATE hr_data.im_fixture SET employed=' n ' WHERE emp='00123'");
            assertEquals(2,admin.api("POST",base+"/run",Map.of("mode","FULL"),200).get("blocked").asInt());
            var users = admin.api("GET","/admin/users",null,200);
            assertFalse(users.valueStream().anyMatch(u -> u.get("username").asString().equals("00789")));
            assertTrue(imUser(admin,"00123").get("imRetired").asBoolean());
            assertFalse(imUser(admin,"00123").get("imEmployed").asBoolean());
            admin.api("PUT","/admin/users/"+uid,account(admin,uid,"ADMIN",false,Map.of()),400);
            assertFalse(imUser(admin,"00456").get("imRetired").asBoolean());
            assertFalse(imUser(admin,"00456").get("imEmployed").asBoolean());
            employee.api("GET","/admin/users",null,403);
            assertTrue(refusedLogin("00456","fixture").endsWith("/login?error"));
            sql.executeUpdate("DELETE FROM hr_data.im_fixture WHERE emp='00123'");
            sql.executeUpdate("INSERT INTO hr_data.im_fixture VALUES('00456','Second','DEV','Y','2025-01-01')");
            assertEquals(0,admin.api("POST",base+"/run",Map.of("mode","FULL"),200).get("blocked").asInt());
            assertTrue(imUser(admin,"00123").get("imRetired").asBoolean());
            assertTrue(imUser(admin,"00456").get("imEmployed").asBoolean());
            new Browser("00456","fixture");
            sql.executeUpdate("INSERT INTO hr_data.im_fixture VALUES('00123','Reused','DEV','Y','2025-01-01')");
            assertEquals(0,admin.api("POST",base+"/run",Map.of("mode","SINGLE","target","00123"),200).get("updated").asInt());
            admin.api("POST",base+"/run",Map.of("mode","FULL"),200);
            var retired = imUser(admin,"00123");
            assertTrue(retired.get("imRetired").asBoolean());
            assertFalse(retired.get("imEmployed").asBoolean());
            assertEquals("ADMIN",retired.get("role").asString());
            assertEquals("keep",retired.at("/attributes/manual").asString());
            employee.api("GET","/admin/users",null,403);
            assertTrue(refusedLogin("00123","fixture").endsWith("/login?error"));
            var history = admin.api("GET","/admin/history?operation=IM_BLOCK",null,200);
            assertTrue(history.get("events").size()>=2);
            sql.executeUpdate("UPDATE hr_data.im_fixture SET employed=NULL WHERE emp='00456'");
            admin.api("POST",base+"/run",Map.of("mode","SINGLE","target","00456"),200);
            assertFalse(imUser(admin,"00456").get("imRetired").asBoolean());
            assertFalse(imUser(admin,"00456").get("imEmployed").asBoolean());
            sql.executeUpdate("UPDATE hr_data.im_fixture SET employed='N' WHERE emp='00456'");
            admin.api("POST",base+"/run",Map.of("mode","SINGLE","target","00456"),200);
            assertTrue(imUser(admin,"00456").get("imRetired").asBoolean());
            sql.executeUpdate("DELETE FROM hr_data.im_fixture");
            admin.api("POST",base+"/run",Map.of("mode","FULL"),400);
            assertTrue(imUser(admin,"00123").get("imRetired").asBoolean());
            config.put("scheduled",false);
            admin.api("PUT",base,Map.of("revision",settings.get("revision"),"config",config),200);
        }
    }

    private JsonNode imUser(Browser admin, String name) throws Exception {
        return admin.api("GET","/admin/users",null,200).valueStream()
                .filter(u -> name.equals(u.get("username").asString())).findFirst().orElseThrow();
    }

    @Test
    void inactiveUsersCannotReceiveNewGrantsButExistingGrantsCanBeRevoked() throws Exception {
        var admin = new Browser("admin","admin");
        long user = fixture("grant_target");
        long table = admin.create("CREATE TABLE grant_status (id INT PRIMARY KEY, note VARCHAR(20))");
        String policy = "/admin/tables/" + table;
        admin.api("POST","/tables/"+table+"/rows",Map.of("version",1,"values",Map.of("id","1")),200);
        admin.api("PUT",policy+"/edit-mode",Map.of("previous","ATTRIBUTE","mode","ROW"),200);
        var grant = Map.of("userId",user,"enabled",true);
        var row = Map.of("userId",user,"key","1","version",1);
        admin.api("PUT",policy+"/permissions",grant,204);
        admin.api("PUT",policy+"/row-grants",row,200);
        try (var db = bootstrap(); var sql = db.createStatement()) {
            sql.executeUpdate("UPDATE hr_data.users SET im_employed=false WHERE id="+user);
            var state = admin.api("GET",policy+"/permissions",null,200);
            var target = state.get("users").valueStream().filter(u -> u.get("id").asLong()==user).findFirst().orElseThrow();
            assertFalse(target.get("active").asBoolean());
            assertTrue(imUser(admin,"grant_target").get("active").asBoolean());
            assertEquals(user,state.at("/tableUsers/0").asLong());
            admin.api("DELETE",policy+"/row-grants",row,200);
            admin.api("PUT",policy+"/row-grants",row,400);
            admin.api("PUT",policy+"/permissions",Map.of("userId",user,"enabled",false),204);
            admin.api("PUT",policy+"/permissions",grant,400);
            sql.executeUpdate("UPDATE hr_data.users SET active=false WHERE id="+user);
            admin.api("PUT","/admin/users/"+user,account(admin,user,"USER",true,Map.of()),400);
            sql.executeUpdate("UPDATE hr_data.users SET im_employed=true WHERE id="+user);
            admin.api("PUT",policy+"/permissions",grant,400);
            sql.executeUpdate("UPDATE hr_data.users SET active=true WHERE id="+user);
            admin.api("PUT",policy+"/permissions",grant,204);
        }
    }

    @Test
    void historyUsesCurrentAdminRoleForPageListAndDetail() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("history_reader");
        var member = new Browser("history_reader", "fixture");
        var page = HttpRequest.newBuilder(url("/history")).GET().build();
        assertFalse(member.send(HttpRequest.newBuilder(url("/")).GET().build(), 200).contains("History Management"));
        member.send(page, 403);
        member.api("GET", "/admin/history", null, 403);
        member.api("GET", "/admin/history?requestId=" + UUID.randomUUID(), null, 403);
        member.api("GET", "/admin/history/1", null, 403);
        member.api("GET", "/admin/history/tables", null, 403);
        String user = "/admin/users/" + uid;
        admin.api("PUT", user, account(admin, uid, "ADMIN", true, Map.of()), 200);
        assertTrue(member.send(page, 200).contains("History Management"));
        var grants = member.api("GET", "/admin/history?operation=GRANT_ADMIN", null, 200).get("events");
        var grant = grants.get(0);
        assertEquals(String.valueOf(uid), grant.get("rowKey").asString());
        String item = "/admin/history/" + grant.get("id").asString();
        assertEquals("ADMIN", json.readTree(member.api("GET", item, null, 200)
                .get("afterValue").asString()).get("role").asString());
        admin.api("PUT", user, account(admin, uid, "USER", true, Map.of()), 200);
        member.send(page, 403);
        member.api("GET", "/admin/history", null, 403);
        member.api("GET", item, null, 403);
        try (var root = bootstrap(); var app = DriverManager.getConnection(
                root.getMetaData().getURL(), "app_user", "test-app"); var sql = app.createStatement()) {
            assertThrows(SQLException.class, () -> sql.executeUpdate("DELETE FROM log_data.audit_log WHERE 1=0"));
            assertThrows(SQLException.class, () -> sql.executeUpdate("UPDATE log_data.audit_log SET result='SUCCESS' WHERE 1=0"));
        }
    }

    @Test
    void historyTableSearchFindsPartialAndHistoricalNames() throws Exception {
        var admin = new Browser("admin", "admin");
        String history = "/admin/history";
        long table = admin.create("CREATE TABLE picker_logs(k int PRIMARY KEY)");
        admin.create("CREATE TABLE picker_logs_archive(k int PRIMARY KEY)");
        try (var root = bootstrap(); var insert = root.prepareStatement(
                "INSERT INTO log_data.audit_log(actor_id,target_name,operation,result) VALUES (1,?,'CREATE_TABLE','FAILURE')")) {
            insert.setString(1, "picker_retired");
            insert.executeUpdate();
        }
        var names = admin.api("GET", history + "/tables", null, 200);
        for (String name : List.of("picker_logs", "picker_logs_archive", "picker_retired"))
            assertEquals(1, names.valueStream().filter(n -> n.asString().equals(name)).count());
        var exact = admin.api("GET", history + "?table=picker_logs&operation=REGISTER", null, 200).get("events");
        assertEquals(1, exact.size());
        assertEquals(String.valueOf(table), exact.get(0).get("tableId").asString());
        String partial = history + "?partialTable=true&table=";
        assertEquals(2, admin.api("GET", partial + "KER_LOG&operation=REGISTER", null, 200).get("events").size());
        assertEquals(1, admin.api("GET", partial + "RETIR&result=FAILURE", null, 200).get("events").size());
        for (String literal : List.of("pick_r", "pick%25r"))
            assertEquals(0, admin.api("GET", partial + literal, null, 200).get("events").size());
    }

    @Test
    void historySearchMatchesOneRequestAcrossOperationsAndPages() throws Exception {
        var admin = new Browser("admin", "admin");
        admin.create("CREATE TABLE request_history(k int PRIMARY KEY)");
        String history = "/admin/history?";
        var created = admin.api("GET", history + "table=request_history&operation=CREATE_TABLE", null, 200)
                .at("/events/0");
        String requestId = created.get("requestId").asString();
        String search = history + "requestId=" + requestId;
        var events = admin.api("GET", history + "requestId=%20" + requestId.toUpperCase(Locale.ROOT) + "%20", null, 200)
                .get("events");
        assertEquals(2, events.size());
        assertEquals("REGISTER", events.get(0).get("operation").asString());
        assertEquals(created, events.get(1));
        for (var event : events) assertEquals(requestId, event.get("requestId").asString());
        var first = admin.api("GET", search + "&limit=1", null, 200);
        var second = admin.api("GET", search + "&limit=1&beforeId=" + first.get("nextBeforeId").asString(), null, 200);
        assertEquals(created, second.at("/events/0"));
        assertFalse(second.hasNonNull("nextBeforeId"));
        assertEquals(1, admin.api("GET", search + "&table=request_history&operation=REGISTER&result=SUCCESS", null, 200)
                .get("events").size());
        assertEquals(0, admin.api("GET", search + "&result=FAILURE", null, 200).get("events").size());
        assertEquals(0, admin.api("GET", history + "requestId=" + UUID.randomUUID(), null, 200).get("events").size());
        for (String invalid : List.of(requestId.substring(0, 8), "1-1-1-1-1", requestId + "%27"))
            assertTrue(admin.api("GET", history + "requestId=" + invalid, null, 400).get("message").asString().contains("요청 ID"));
    }

    @Test
    void firstGridAndQueryAfterAlterUseTheNewResultShape() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE grid_shape (id INT PRIMARY KEY)");
        String table = "/tables/" + id, alter = "/admin" + table + "/alter";
        admin.api("POST", table + "/rows", Map.of("version", 1, "values", Map.of("id", "1")), 200);
        var sql = Map.of("sql", "SELECT * FROM grid_shape");
        // Exercise the same statement beyond pgJDBC's default server preparation threshold.
        for (int i = 0; i < 10; i++) {
            admin.api("GET", table + "/grid?refresh=true", null, 200);
            admin.api("POST", "/query", sql, 200);
        }
        String add = "ALTER TABLE grid_shape ADD COLUMN note VARCHAR(20)";
        var plan = admin.api("POST", alter + "/preview", Map.of("sql", add), 200);
        admin.api("POST", alter, Map.of("sql", add, "token", plan.get("token")), 200);
        var grid = admin.api("GET", table + "/grid", null, 200);
        assertEquals(2, grid.at("/details/metadata/columns").size());
        assertTrue(grid.at("/page/rows/0/values/note").isNull());
        assertEquals(2, admin.api("POST", "/query", sql, 200).get("columns").size());
    }

    @Test
    void columnCommentsAreStoredAndReturnedInExplorerMetadata() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("""
                CREATE TABLE comment_probe (
                    id INT PRIMARY KEY COMMENT '번호',
                    label VARCHAR(60) COMMENT '표시명(국문, 영문) ''예시''',
                    note TEXT
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
                """);
        String description = "표시명(국문, 영문) '예시'";
        var columns = admin.api("GET", "/tables/" + id, null, 200).at("/metadata/columns");
        assertEquals(3, columns.size());
        assertEquals("번호", columns.at("/0/comment").asString());
        assertEquals(description, columns.at("/1/comment").asString());

        // 같은 컬럼을 여러 번 조회해도 AS는 해당 결과 열에만 적용
        var titles = admin.api("POST", "/query", Map.of("sql",
                "SELECT id AS \"관리 번호\", id, label, label AS title, note FROM comment_probe"), 200)
                .get("columns").valueStream().map(c -> c.get("name").asString()).toList();
        assertEquals(List.of("관리 번호", "번호", description, "title", "note"), titles);

        try (var c = bootstrap(); var sql = c.createStatement()) {
            boolean mysql = c.getMetaData().getDatabaseProductName().equals("MySQL");
            try (var r = sql.executeQuery(mysql
                    ? "SELECT column_comment, collation_name FROM information_schema.columns"
                            + " WHERE table_schema='table_data' AND table_name='comment_probe' AND column_name='label'"
                    : "SELECT col_description('table_data.comment_probe'::regclass, 2)")) {
                assertTrue(r.next());
                assertEquals(description, r.getString(1));
                if (mysql) assertEquals("utf8mb4_unicode_ci", r.getString(2));
            }
        }
    }

    @Test
    void failedDdlHasSafeCorrelatedDiagnostics() throws Exception {
        var admin = new Browser("admin", "admin");
        String ddl = "CREATE TABLE diagnostic_probe (k INT PRIMARY KEY, note VARCHAR(60) DEFAULT 'hidden-literal')";
        admin.create(ddl);
        var failure = admin.api("POST", "/admin/tables", Map.of("sql", ddl), 400);
        assertEquals("DB_TABLE_EXISTS", failure.get("code").asString());
        assertEquals("CREATE_TABLE", failure.get("stage").asString());
        assertTrue(failure.get("elapsedMs").asLong() >= 0);
        assertFalse(failure.toString().contains("hidden-literal"));
        if ("MySQL".equals(failure.get("database").asString())) {
            assertEquals(1050, failure.get("vendorCode").asInt());
            assertEquals("42S01", failure.get("sqlState").asString());
        } else {
            assertEquals("PostgreSQL", failure.get("database").asString());
            assertEquals("42P07", failure.get("sqlState").asString());
        }
        var item = admin.api("GET", "/admin/history?operation=CREATE_TABLE&result=FAILURE&table=diagnostic_probe", null, 200)
                .at("/events/0");
        assertEquals(failure.get("requestId"), item.get("requestId"));
        var byRequest = admin.api("GET", "/admin/history?requestId=" + failure.get("requestId").asString(), null, 200);
        assertEquals(1, byRequest.get("events").size());
        assertEquals(item, byRequest.at("/events/0"));
        var detail = admin.api("GET", "/admin/history/" + item.get("id").asString(), null, 200);
        assertEquals(failure.get("code"), detail.at("/failure/code"));
        assertFalse(detail.toString().contains("hidden-literal"));
        var invalid = admin.api("POST", "/admin/tables", Map.of("sql", "CREATE TABLE\n" + ddl), 400);
        assertEquals("INVALID_SQL", invalid.get("code").asString());
        assertEquals("SQL_VALIDATION", invalid.get("stage").asString());
        assertEquals(2, invalid.get("line").asInt());
        assertFalse(invalid.has("sqlState"));
        assertFalse(invalid.toString().contains("hidden-literal"));
        var malformed = admin.api("POST", "/admin/tables", Map.of("sql", "CREATE TABLE probe (k unknown_secret)"), 400);
        assertEquals(23, malformed.get("column").asInt());
        assertTrue(malformed.get("message").asString().contains("자료형"));
        assertFalse(malformed.toString().contains("unknown_secret"));
    }

    @Test
    void historyFiltersAndPagesWithoutExposingStoredSecrets() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE history_filter(k int PRIMARY KEY, note varchar(40))");
        String url = "/admin/history?table=history_filter";
        String rows = "/tables/" + id + "/rows";
        var start = java.time.Instant.now().minusSeconds(2);
        var change = Map.of("version", 1, "values", Map.of("k", "1", "note", "<example>"));
        admin.api("POST", rows, change, 200);
        var failure = admin.api("POST", rows, change, 400);
        assertEquals("DB_DUPLICATE_KEY", failure.get("code").asString());
        assertTrue(failure.hasNonNull("hint"));
        assertFalse(failure.toString().contains("<example>"));
        var page = admin.api("GET", url + "&operation=INSERT&limit=1", null, 200);
        var failed = page.at("/events/0");
        var failedAt = java.time.Instant.parse(failed.get("occurredAt").asString());
        assertTrue(failedAt.isAfter(start) && failedAt.isBefore(java.time.Instant.now().plusSeconds(2)));
        assertEquals("FAILURE", failed.get("result").asString());
        assertEquals("admin", failed.get("username").asString());
        assertEquals("history_filter", failed.get("tableName").asString());
        assertFalse(failed.has("beforeValue"));
        var diagnostic = admin.api("GET", "/admin/history/" + failed.get("id").asString(), null, 200);
        assertEquals(failure.get("requestId"), failed.get("requestId"));
        assertEquals(failure.get("sqlState"), diagnostic.at("/failure/sqlState"));
        assertEquals("DB_DUPLICATE_KEY", diagnostic.at("/failure/code").asString());
        assertFalse(diagnostic.hasNonNull("afterValue"));
        assertFalse(diagnostic.toString().contains("<example>"));
        var next = admin.api("GET", url + "&operation=INSERT&limit=1&beforeId=" + page.get("nextBeforeId").asString(), null, 200);
        assertEquals("SUCCESS", next.at("/events/0/result").asString());
        assertTrue(Long.parseLong(next.at("/events/0/id").asString()) < Long.parseLong(failed.get("id").asString()));
        assertFalse(next.hasNonNull("nextBeforeId"));
        assertEquals(1, admin.api("GET", url + "&result=FAILURE", null, 200).get("events").size());
        assertEquals(0, admin.api("GET", url + "&operation=DELETE", null, 200).get("events").size());
        assertEquals("<example>", json.readTree(admin.api("GET", "/admin/history/" + next.at("/events/0/id").asString(), null, 200)
                .get("afterValue").asString()).get("note").asString());
        admin.api("GET", "/admin/history/9223372036854775807", null, 404);
        for (String invalid : List.of("limit=101", "limit=0", "beforeId=-1", "tableId=1", "result=UNKNOWN"))
            admin.api("GET", url + "&" + invalid, null, 400);

        try (var root = bootstrap(); var insert = root.prepareStatement(
                "INSERT INTO log_data.audit_log(actor_id,table_id,row_key,operation,before_value,after_value)"
                        + " VALUES (?,?,'old-secret-value','LEGACY_EVENT',?,?)")) {
            insert.setLong(1, Long.parseLong(failed.get("actorId").asString()));
            insert.setLong(2, id);
            insert.setString(3, "unreadable-secret-value");
            insert.setString(4, json.writeValueAsString(Map.of("entries", List.of(Map.of(
                    "note", "public-value", "private_key", "old-secret-value")))));
            insert.executeUpdate();
        }
        var legacyList = admin.api("GET", url + "&operation=LEGACY_EVENT", null, 200);
        assertFalse(legacyList.toString().contains("secret-value"));
        var legacy = legacyList.at("/events/0/id").asString();
        var detail = admin.api("GET", "/admin/history/" + legacy, null, 200);
        assertTrue(detail.toString().contains("public-value"));
        assertFalse(detail.toString().contains("secret-value"));
        assertFalse(detail.toString().contains("private_key"));
    }

    private Map<String, Object> confirmBulk(Browser user, String path, String sql) throws Exception {
        var bulk = user.api("POST", path + "/preview", Map.of("version", 1, "sql", sql), 200).get("bulk");
        return Map.of("version", 1, "sql", sql, "confirmation", bulk.get("confirmation").asString());
    }

    @Test
    void conditionalUpdatePreviewsAndCommits990RowsWithLinkedAudit() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE bulk_assets (id int PRIMARY KEY, team_code varchar(8), note varchar(50))");
        try (var c = bootstrap(); var p = c.prepareStatement("INSERT INTO table_data.bulk_assets VALUES (?,?,?)")) {
            c.setAutoCommit(false);
            for (int i = 1; i <= 991; i++) {
                p.setInt(1, i);
                p.setString(2, i == 991 ? "DEV" : "OPS");
                p.setString(3, "untouched");
                p.addBatch();
            }
            p.executeBatch();
            c.commit();
        }
        String path = "/tables/" + id + "/rows/sql";
        String sql = "UPDATE bulk_assets SET team_code='OOPS' WHERE team_code='OPS';";
        var bulk = admin.api("POST", path + "/preview", Map.of("version", 1, "sql", sql), 200).get("bulk");
        assertEquals(990, bulk.get("count").asInt());
        assertEquals(990, bulk.get("rows").size());
        assertEquals("1", bulk.at("/rows/0/id").asString());
        assertEquals("990", bulk.at("/rows/989/id").asString());
        assertEquals("OPS", bulk.at("/rows/989/team_code").asString());
        assertFalse(bulk.at("/rows/0").has("note"));
        assertEquals("OOPS", bulk.at("/values/team_code").asString());
        String token = bulk.get("confirmation").asString();
        var apply = Map.of("version", 1, "sql", sql, "confirmation", token);
        admin.api("POST", path + "/apply", Map.of("version", 1, "sql", sql.replace("OOPS", "NO"), "confirmation", token), 409);
        var result = admin.api("POST", path + "/apply", apply, 200);
        assertEquals(990, result.get("count").asInt());
        admin.api("POST", path + "/apply", apply, 409);
        var empty = admin.api("POST", path + "/preview", Map.of("version", 1, "sql", sql), 200).get("bulk");
        assertEquals(0, empty.get("count").asInt());
        assertFalse(empty.hasNonNull("confirmation"));
        try (var c = bootstrap(); var check = c.createStatement()) {
            try (var r = check.executeQuery("SELECT team_code,count(*) FROM table_data.bulk_assets GROUP BY team_code ORDER BY team_code")) {
                assertTrue(r.next()); assertEquals("DEV", r.getString(1)); assertEquals(1, r.getInt(2));
                assertTrue(r.next()); assertEquals("OOPS", r.getString(1)); assertEquals(990, r.getInt(2));
                assertFalse(r.next());
            }
            try (var p = c.prepareStatement("SELECT operation,count(*) FROM log_data.audit_log"
                    + " WHERE table_id=? AND CAST(operation_id AS CHAR(36))=? GROUP BY operation ORDER BY operation")) {
                p.setLong(1, id); p.setString(2, token);
                try (var r = p.executeQuery()) {
                    assertTrue(r.next()); assertEquals("BULK_UPDATE", r.getString(1)); assertEquals(1, r.getInt(2));
                    assertTrue(r.next()); assertEquals("BULK_UPDATE_ROW", r.getString(1)); assertEquals(990, r.getInt(2));
                    assertFalse(r.next());
                }
            }
            check.executeUpdate("INSERT INTO table_data.bulk_assets VALUES (992,'OOPS','late arrival')");
            var receipt = result.get("undo");
            assertEquals(990, admin.api("POST", path + "/undo", receipt, 200).get("count").asInt());
            admin.api("POST", path + "/undo", receipt, 409);
            try (var r = check.executeQuery("SELECT count(*) FROM table_data.bulk_assets WHERE team_code='OPS'")) {
                assertTrue(r.next()); assertEquals(990, r.getInt(1));
            }
            try (var r = check.executeQuery("SELECT team_code FROM table_data.bulk_assets WHERE id=992")) {
                assertTrue(r.next()); assertEquals("OOPS", r.getString(1));
            }
            try (var p = c.prepareStatement("SELECT operation,count(*) FROM log_data.audit_log WHERE table_id=?"
                    + " AND CAST(operation_id AS CHAR(36))=? AND operation LIKE 'UNDO%' GROUP BY operation ORDER BY operation")) {
                p.setLong(1, id); p.setString(2, token);
                try (var r = p.executeQuery()) {
                    assertTrue(r.next()); assertEquals("UNDO_BULK_UPDATE", r.getString(1)); assertEquals(1, r.getInt(2));
                    assertTrue(r.next()); assertEquals("UNDO_BULK_UPDATE_ROW", r.getString(1)); assertEquals(990, r.getInt(2));
                    assertFalse(r.next());
                }
            }
        }
    }

    @Test
    void conditionalUpdateRejectsChangedSelectionOrValuesAndRollsBackEveryRow() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE bulk_conflict(k int PRIMARY KEY, grp int, note varchar(20) UNIQUE)");
        String path = "/tables/" + id + "/rows/sql", sql = "UPDATE bulk_conflict SET grp=2 WHERE grp=1";
        try (var c = bootstrap(); var s = c.createStatement()) {
            s.executeUpdate("INSERT INTO table_data.bulk_conflict VALUES (1,1,'one'),(2,1,'two')");
            var stale = confirmBulk(admin, path, sql);
            s.executeUpdate("UPDATE table_data.bulk_conflict SET note='changed' WHERE k=2");
            admin.api("POST", path + "/apply", stale, 409);
            var added = confirmBulk(admin, path, sql);
            s.executeUpdate("INSERT INTO table_data.bulk_conflict VALUES (3,1,'three')");
            admin.api("POST", path + "/apply", added, 409);
            var removed = confirmBulk(admin, path, sql);
            s.executeUpdate("DELETE FROM table_data.bulk_conflict WHERE k=3");
            admin.api("POST", path + "/apply", removed, 409);
            var duplicate = confirmBulk(admin, path, "UPDATE bulk_conflict SET note='same' WHERE grp=1");
            admin.api("POST", path + "/apply", duplicate, 400);
            try (var r = s.executeQuery("SELECT count(*) FROM table_data.bulk_conflict WHERE grp=1 AND note IN ('one','changed')")) {
                assertTrue(r.next()); assertEquals(2, r.getInt(1));
            }
            try (var p = c.prepareStatement("SELECT count(*) FROM log_data.audit_log WHERE table_id=? AND operation='BULK_UPDATE_ROW'")) {
                p.setLong(1, id);
                try (var r = p.executeQuery()) { assertTrue(r.next()); assertEquals(0, r.getInt(1)); }
            }
            var retry = confirmBulk(admin, path, sql);
            s.execute("REVOKE INSERT ON log_data.audit_log FROM crud_user");
            try {
                admin.api("POST", path + "/apply", retry, 400);
                try (var r = s.executeQuery("SELECT count(*) FROM table_data.bulk_conflict WHERE grp=1")) {
                    assertTrue(r.next()); assertEquals(2, r.getInt(1));
                }
            } finally {
                s.execute("GRANT INSERT ON log_data.audit_log TO crud_user");
            }
            assertEquals(2, admin.api("POST", path + "/apply", retry, 200).get("count").asInt());
        }
        for (String invalid : List.of("UPDATE bulk_conflict SET grp=2", "UPDATE bulk_conflict SET k=4 WHERE grp=1",
                "UPDATE bulk_conflict SET grp=2 WHERE grp=1 OR grp=2", "UPDATE bulk_conflict SET grp=2 WHERE missing=1",
                "DELETE FROM bulk_conflict WHERE grp=1 OR grp=2"))
            admin.api("POST", path + "/preview", Map.of("version", 1, "sql", invalid), 400);
    }

    @Test
    void conditionalUpdateWaitsForConcurrentChangesBeforeAcceptingThePreview() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE bulk_wait(k int PRIMARY KEY, grp int, n int)");
        String path = "/tables/" + id + "/rows/sql";
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
                var c = bootstrap(); var s = c.createStatement()) {
            s.executeUpdate("INSERT INTO table_data.bulk_wait VALUES (1,1,0),(2,1,0)");
            var preview = confirmBulk(admin, path, "UPDATE bulk_wait SET n=1 WHERE grp=1");
            c.setAutoCommit(false);
            s.executeUpdate("UPDATE table_data.bulk_wait SET n=2 WHERE k=2");
            var applying = pool.submit(() -> admin.api("POST", path + "/apply", preview, 409));
            awaitRowLock();
            assertFalse(applying.isDone());
            c.commit();
            applying.get(10, java.util.concurrent.TimeUnit.SECONDS);
            try (var r = s.executeQuery("SELECT n FROM table_data.bulk_wait ORDER BY k")) {
                assertTrue(r.next()); assertEquals(0, r.getInt(1));
                assertTrue(r.next()); assertEquals(2, r.getInt(1));
            }
        }
    }

    @Test
    void conditionalUpdateNeverAppliesATruncatedPreview() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE bulk_limit(k int PRIMARY KEY, grp int)");
        String path = "/tables/" + id + "/rows/sql";
        try (var c = bootstrap(); var p = c.prepareStatement("INSERT INTO table_data.bulk_limit VALUES (?,1)")) {
            c.setAutoCommit(false);
            for (int i = 1; i <= 3000; i++) {
                p.setInt(1, i);
                p.addBatch();
            }
            p.executeBatch();
            c.commit();
            String sql = "UPDATE bulk_limit SET grp=2 WHERE grp=1";
            var preview = confirmBulk(admin, path, sql);
            p.setInt(1, 3001);
            p.executeUpdate();
            c.commit();
            admin.api("POST", path + "/apply", preview, 409);
            admin.api("POST", path + "/preview", Map.of("version", 1, "sql", sql), 400);
            try (var s = c.createStatement(); var r = s.executeQuery("SELECT count(*) FROM table_data.bulk_limit WHERE grp=1")) {
                assertTrue(r.next()); assertEquals(3001, r.getInt(1));
            }
        }
    }

    @Test
    void conditionalUpdateRechecksEveryRowAndMappedColumnForTheCurrentUser() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("bulk_member");
        var member = new Browser("bulk_member", "fixture");
        long id = admin.create("CREATE TABLE bulk_policy(k int PRIMARY KEY, grp int, holder varchar(16), note varchar(32))");
        String path = "/tables/" + id + "/rows/sql", table = "/admin/tables/" + id;
        String sql = "UPDATE bulk_policy SET note='new' WHERE grp=1";
        var request = Map.of("version", 1, "sql", sql);
        admin.api("PUT", "/admin/users/" + uid, account(admin, uid, "USER", true, Map.of("unit", "A")), 200);
        admin.api("PUT", table + "/mappings", Map.of("attribute", "unit", "column", "holder", "active", true), 200);
        try (var c = bootstrap(); var s = c.createStatement()) {
            s.executeUpdate("INSERT INTO table_data.bulk_policy VALUES (1,1,'A','old'),(2,1,'B','old')");
            member.api("POST", path + "/preview", request, 403);
            admin.api("PUT", table + "/permissions", Map.of("userId", uid, "enabled", true), 204);
            member.api("POST", path + "/preview", request, 403);
            s.executeUpdate("UPDATE table_data.bulk_policy SET holder='A' WHERE k=2");
            member.api("POST", path + "/preview", Map.of("version", 1, "sql", "UPDATE bulk_policy SET holder='B' WHERE grp=1"), 403);
            var guarded = confirmBulk(member, path, sql);
            admin.api("POST", path + "/apply", guarded, 409);
            s.executeUpdate("UPDATE table_data.bulk_policy SET holder='B' WHERE k=2");
            member.api("POST", path + "/apply", guarded, 403);
            s.executeUpdate("UPDATE table_data.bulk_policy SET holder='A' WHERE k=2");
            admin.api("PUT", table + "/permissions", Map.of("userId", uid, "enabled", false), 204);
            member.api("POST", path + "/apply", guarded, 403);
            try (var r = s.executeQuery("SELECT count(*) FROM table_data.bulk_policy WHERE note='old'")) {
                assertTrue(r.next()); assertEquals(2,r.getInt(1));
            }
            admin.api("PUT", table + "/permissions", Map.of("userId", uid, "enabled", true), 204);
            var fresh = confirmBulk(member, path, sql);
            var receipt = member.api("POST", path + "/apply", fresh, 200).get("undo");
            admin.api("POST", path + "/undo", receipt, 409);
            admin.api("PUT", table + "/permissions", Map.of("userId", uid, "enabled", false), 204);
            member.api("POST", path + "/undo", receipt, 403);
            admin.api("PUT", table + "/permissions", Map.of("userId", uid, "enabled", true), 204);
            s.executeUpdate("UPDATE table_data.bulk_policy SET holder='B' WHERE k=2");
            member.api("POST", path + "/undo", receipt, 403);
            try (var r = s.executeQuery("SELECT count(*) FROM table_data.bulk_policy WHERE note='new'")) {
                assertTrue(r.next()); assertEquals(2, r.getInt(1));
            }
        }
    }

    @Test
    void cachedRowsAndBulkDeleteUndoUseCurrentPermissions() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("grid_member");
        var member = new Browser("grid_member", "fixture");
        long id = admin.create("CREATE TABLE grid_policy (k INT PRIMARY KEY, holder VARCHAR(12), grp INT)");
        String table = "/tables/" + id, grid = table + "/grid", policy = "/admin" + table;
        String path = table + "/rows/sql", undo = table + "/rows/delete/undo";
        String sql = "DELETE FROM grid_policy WHERE grp=1";
        for (String k : List.of("1", "2"))
            admin.api("POST", table + "/rows",
                    Map.of("version", 1, "values", Map.of("k", k, "holder", "001", "grp", "1")), 200);
        assertTrue(admin.api("GET", grid, null, 200).at("/page/rows/0/editable").asBoolean());
        member.api("GET", grid, null, 403);
        var allow = Map.of("userId", uid, "enabled", true);
        admin.api("PUT", policy + "/permissions", allow, 204);
        assertFalse(member.api("GET", grid, null, 200).at("/page/rows/0/editable").asBoolean());
        String account = "/admin/users/" + uid;
        admin.api("PUT", account, account(admin, uid, "USER", true, Map.of("unit", "001")), 200);
        admin.api("PUT", policy + "/mappings", Map.of("attribute", "unit", "column", "holder", "active", true), 200);
        assertTrue(member.api("GET", grid, null, 200).at("/page/rows/0/editable").asBoolean());
        var confirm = confirmBulk(member, path, sql);
        admin.api("PUT", account, account(admin, uid, "USER", true, Map.of("unit", "1")), 200);
        assertFalse(member.api("GET", grid, null, 200).at("/page/rows/0/editable").asBoolean());
        member.api("POST", path + "/apply", confirm, 403);
        assertEquals(2, admin.api("GET", grid, null, 200).at("/page/rows").size());
        admin.api("PUT", account, account(admin, uid, "USER", true, Map.of("unit", "001")), 200);
        var receipt = member.api("POST", path + "/apply", confirmBulk(member, path, sql), 200).get("undo");
        assertEquals(0, admin.api("GET", grid, null, 200).at("/page/rows").size());
        admin.api("PUT", policy + "/permissions", Map.of("userId", uid, "enabled", false), 204);
        member.api("GET", grid, null, 403);
        member.api("POST", undo, receipt, 403);
        admin.api("PUT", policy + "/permissions", allow, 204);
        admin.api("PUT", account, account(admin, uid, "USER", true, Map.of("unit", "1")), 200);
        member.api("POST", undo, receipt, 403);
        assertEquals(0, admin.api("GET", grid, null, 200).at("/page/rows").size());
        admin.api("PUT", account, account(admin, uid, "USER", true, Map.of("unit", "001")), 200);
        assertEquals(2, member.api("POST", undo, receipt, 200).get("count").asInt());
        assertEquals(2, admin.api("GET", grid, null, 200).at("/page/rows").size());
        member.api("POST", undo, receipt, 409);
    }

    @Test
    void bulkUndoRejectsPartialReceiptsAndConcurrentChangesToTheLastRow() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE undo_batch(k int PRIMARY KEY, grp int, note varchar(12))");
        String path = "/tables/" + id + "/rows/sql";
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
                var c = bootstrap(); var s = c.createStatement()) {
            s.executeUpdate("INSERT INTO table_data.undo_batch VALUES(1,1,NULL),(2,1,'')");
            var apply = confirmBulk(admin, path, "UPDATE undo_batch SET note='new' WHERE grp=1");
            var receipt = admin.api("POST", path + "/apply", apply, 200).get("undo");
            var first = receipt.at("/rows/0");
            admin.api("POST", path + "/undo", Map.of("version", 1, "operationId", receipt.get("operationId"),
                    "rows", List.of(first)), 409);
            admin.api("POST", "/tables/" + id + "/rows/undo", first, 409);
            s.execute("REVOKE INSERT ON log_data.audit_log FROM crud_user");
            try {
                admin.api("POST", path + "/undo", receipt, 400);
            } finally {
                s.execute("GRANT INSERT ON log_data.audit_log TO crud_user");
            }
            admin.api("POST", path + "/undo", receipt, 200);
            try (var r = s.executeQuery("SELECT note FROM table_data.undo_batch ORDER BY k")) {
                assertTrue(r.next()); assertNull(r.getString(1)); assertTrue(r.next()); assertEquals("", r.getString(1));
            }

            apply = confirmBulk(admin, path, "UPDATE undo_batch SET note='new' WHERE grp=1");
            var second = admin.api("POST", path + "/apply", apply, 200).get("undo");
            c.setAutoCommit(false);
            s.executeUpdate("UPDATE table_data.undo_batch SET note='other' WHERE k=2");
            s.executeUpdate("UPDATE table_data.undo_batch SET note='new' WHERE k=2");
            var pending = pool.submit(() -> admin.api("POST", path + "/undo", second, 409));
            try {
                awaitRowLock();
            } finally {
                c.commit();
            }
            assertEquals("UNDO_STALE", pending.get(10, java.util.concurrent.TimeUnit.SECONDS).get("code").asString());
            try (var r = s.executeQuery("SELECT count(*) FROM table_data.undo_batch WHERE note='new'")) {
                assertTrue(r.next()); assertEquals(2, r.getInt(1));
            }
            try (var p = c.prepareStatement("SELECT count(*) FROM log_data.audit_log WHERE CAST(operation_id AS CHAR(36))=?"
                    + " AND operation='UNDO_BULK_UPDATE_ROW'")) {
                p.setString(1, second.get("operationId").asString());
                try (var r = p.executeQuery()) { assertTrue(r.next()); assertEquals(0, r.getInt(1)); }
            }
        }
    }

    @Test
    void replacingOneBulkRowWithIdenticalValuesPreventsTheEntireUndo() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE bulk_replace(k int PRIMARY KEY, grp int, note varchar(12))");
        String path = "/tables/" + id + "/rows/sql";
        try (var c = bootstrap(); var s = c.createStatement()) {
            s.executeUpdate("INSERT INTO table_data.bulk_replace VALUES(1,1,'a'),(2,1,'b')");
            var apply = confirmBulk(admin, path, "UPDATE bulk_replace SET note='new' WHERE grp=1");
            var receipt = admin.api("POST", path + "/apply", apply, 200).get("undo");
            s.executeUpdate("DELETE FROM table_data.bulk_replace WHERE k=2");
            admin.api("POST", path + "/undo", receipt, 409);
            s.executeUpdate("INSERT INTO table_data.bulk_replace VALUES(2,1,'new')");
            admin.api("POST", path + "/undo", receipt, 409);
            try (var r = s.executeQuery("SELECT count(*) FROM table_data.bulk_replace WHERE note='new'")) {
                assertTrue(r.next()); assertEquals(2, r.getInt(1));
            }
        }
    }

    @Test
    void editorUndoRestoresTheOriginalValuesOnceAndLinksTheAudit() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE undo_audit(k int PRIMARY KEY, note varchar(32), api_token varchar(32))");
        String rows = "/tables/" + id + "/rows";
        admin.api("POST", rows, Map.of("version", 1, "values", Map.of("k", "1", "api_token", "private-old")), 200);
        var preview = admin.api("POST", rows + "/sql/preview", Map.of("version", 1, "sql",
                "UPDATE undo_audit SET note = '', api_token = 'private-new' WHERE k = 1"), 200);
        var saved = admin.api("PATCH", rows + "?undoable=true", preview.get("change"), 200);
        var receipt = saved.get("undo");
        String history = "/admin/history?tableId=" + id + "&operationId=" + receipt.get("operationId").asString();
        var single = admin.api("GET", history, null, 200).at("/events/0/id").asString();
        assertFalse(admin.api("GET", "/admin/history/" + single, null, 200).get("hasRelated").asBoolean());
        assertEquals("", saved.at("/values/note").asString());
        assertTrue(receipt.at("/change/values/note").isNull());
        var changedReceipt = (tools.jackson.databind.node.ObjectNode) receipt.deepCopy();
        ((tools.jackson.databind.node.ObjectNode) changedReceipt.at("/change/values")).put("api_token", "fake");
        admin.api("POST", rows + "/undo", changedReceipt, 409);
        var restored = admin.api("POST", rows + "/undo", receipt, 200);
        assertTrue(restored.at("/values/note").isNull());
        assertEquals("private-old", restored.at("/values/api_token").asString());
        assertFalse(restored.has("undo"));
        admin.api("POST", rows + "/undo", receipt, 409);
        var events = admin.api("GET", history, null, 200).get("events");
        assertEquals(2, events.size());
        assertEquals("UNDO_UPDATE", events.get(0).get("operation").asString());
        assertEquals("UPDATE", events.get(1).get("operation").asString());
        assertEquals(0, admin.api("GET", history.replace("tableId=" + id, "tableId=" + (id + 1)), null, 200)
                .get("events").size());
        var detail = admin.api("GET", "/admin/history/" + events.get(0).get("id").asString(), null, 200);
        assertTrue(detail.get("hasRelated").asBoolean());
        assertEquals("", json.readTree(detail.get("beforeValue").asString()).get("note").asString());
        assertTrue(json.readTree(detail.get("afterValue").asString()).get("note").isNull());
        assertFalse(detail.toString().contains("private-"));
        try (var c = bootstrap(); var p = c.prepareStatement(
                "SELECT operation,operation_id,before_value,after_value,actor_id FROM log_data.audit_log"
                        + " WHERE table_id=? AND operation IN ('UPDATE','UNDO_UPDATE') AND result='SUCCESS' ORDER BY id")) {
            p.setLong(1, id);
            try (var r = p.executeQuery()) {
                for (String action : List.of("UPDATE", "UNDO_UPDATE")) {
                    assertTrue(r.next());
                    assertEquals(action, r.getString(1));
                    assertEquals(receipt.get("operationId").asString(), r.getString(2));
                    assertTrue(r.getLong(5) > 0);
                    for (int col : List.of(3, 4)) assertFalse(json.readTree(r.getString(col)).has("api_token"));
                    assertEquals(action.equals("UNDO_UPDATE"), json.readTree(r.getString(4)).get("note").isNull());
                }
                assertFalse(r.next());
            }
        }
    }

    @Test
    void editorUndoRechecksOwnershipVisibilityRowGrantAndProtectedColumns() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("undo_member");
        var member = new Browser("undo_member", "fixture");
        long id = admin.create("CREATE TABLE undo_access(k int PRIMARY KEY, owner_code varchar(16))");
        String rows = "/tables/" + id + "/rows", policy = "/admin/tables/" + id;
        var original = admin.api("POST", rows, Map.of("version", 1, "values", Map.of("k", "1", "owner_code", "A")), 200);
        admin.api("PUT", policy + "/edit-mode", Map.of("previous", "ATTRIBUTE", "mode", "ROW"), 200);
        var grant = Map.of("userId", uid, "key", "1", "version", 1);
        admin.api("PUT", policy + "/permissions", Map.of("userId", uid, "enabled", true), 204);
        admin.api("PUT", policy + "/row-grants", grant, 200);
        var receipt = member.api("PATCH", rows + "?undoable=true", patch(original, Map.of("owner_code", "B")), 200).get("undo");
        admin.api("POST", rows + "/undo", receipt, 409);
        admin.api("DELETE", policy + "/row-grants", grant, 200);
        member.api("POST", rows + "/undo", receipt, 403);
        admin.api("PUT", policy + "/row-grants", grant, 200);
        admin.api("PUT", policy + "/permissions", Map.of("userId", uid, "enabled", false), 204);
        member.api("POST", rows + "/undo", receipt, 403);
        admin.api("PUT", policy + "/permissions", Map.of("userId", uid, "enabled", true), 204);
        admin.api("PUT", "/admin/users/" + uid, account(admin, uid, "USER", true, Map.of("code", "B")), 200);
        admin.api("PUT", policy + "/edit-mode", Map.of("previous", "ROW", "mode", "ATTRIBUTE"), 200);
        admin.api("PUT", policy + "/mappings", Map.of("attribute", "code", "column", "owner_code", "active", true), 200);
        member.api("POST", rows + "/undo", receipt, 403);
        assertEquals("B", admin.api("GET", rows, null, 200).at("/rows/0/values/owner_code").asString());
    }

    @Test
    void editorUndoRejectsInterveningWritesEvenWhenValuesMatchAgain() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE undo_changes(k int PRIMARY KEY, label varchar(20))");
        String rows = "/tables/" + id + "/rows";
        var first = admin.api("POST", rows, Map.of("version", 1, "values", Map.of("k", "1", "label", "A")), 200);
        admin.api("POST", rows, Map.of("version", 1, "values", Map.of("k", "2", "label", "X")), 200);
        var saved = admin.api("PATCH", rows + "?undoable=true", patch(first, Map.of("label", "B")), 200);
        try (var c = bootstrap(); var sql = c.createStatement()) {
            sql.executeUpdate("UPDATE table_data.undo_changes SET label='Y' WHERE k=2");
            var reverted = admin.api("POST", rows + "/undo", saved.get("undo"), 200);
            saved = admin.api("PATCH", rows + "?undoable=true", patch(reverted, Map.of("label", "B")), 200);
            c.setAutoCommit(false);
            sql.executeUpdate("UPDATE table_data.undo_changes SET label='C' WHERE k=1");
            sql.executeUpdate("UPDATE table_data.undo_changes SET label='B' WHERE k=1");
            c.commit();
            admin.api("POST", rows + "/undo", saved.get("undo"), 409);
            saved = admin.api("PATCH", rows + "?undoable=true", patch(saved, Map.of("label", "C")), 200);
            sql.executeUpdate("DELETE FROM table_data.undo_changes WHERE k=1");
            sql.executeUpdate("INSERT INTO table_data.undo_changes(k,label) VALUES (1,'C')");
            c.commit();
            admin.api("POST", rows + "/undo", saved.get("undo"), 409);
            assertEquals("C", admin.api("GET", rows, null, 200).at("/rows/0/values/label").asString());
        }
    }

    @Test
    void editorUndoAndItsReceiptRollBackWhenAuditFails() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE undo_atomic(k int PRIMARY KEY, n int)");
        String rows = "/tables/" + id + "/rows";
        var original = admin.api("POST", rows, Map.of("version", 1, "values", Map.of("k", "1", "n", "7")), 200);
        var saved = admin.api("PATCH", rows + "?undoable=true", patch(original, Map.of("n", "9")), 200);
        try (var c = bootstrap(); var sql = c.createStatement()) {
            sql.execute("REVOKE INSERT ON log_data.audit_log FROM crud_user");
            try {
                var error = admin.api("POST", rows + "/undo", saved.get("undo"), 400);
                assertEquals("DB_PRIVILEGE", error.get("code").asString());
                assertEquals("AUDIT_INSERT", error.get("stage").asString());
            } finally {
                sql.execute("GRANT INSERT ON log_data.audit_log TO crud_user");
            }
        }
        assertEquals("9", admin.api("GET", rows, null, 200).at("/rows/0/values/n").asString());
        assertEquals("7", admin.api("POST", rows + "/undo", saved.get("undo"), 200).at("/values/n").asString());
    }

    @Test
    void twoUndoRequestsCannotBothCommit() throws Exception {
        var admin = new Browser("admin", "admin");
        var second = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE undo_race(k int PRIMARY KEY, n int)");
        String rows = "/tables/" + id + "/rows";
        var row = admin.api("POST", rows, Map.of("version", 1, "values", Map.of("k", "1", "n", "0")), 200);
        var receipt = admin.api("PATCH", rows + "?undoable=true", patch(row, Map.of("n", "1")), 200).get("undo");
        var start = new java.util.concurrent.CyclicBarrier(2);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var results = List.of(admin, second).stream().map(client -> pool.submit(() -> {
                var req = HttpRequest.newBuilder(url("/api" + rows + "/undo"))
                        .header("X-CSRF-TOKEN", client.csrf).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(receipt))).build();
                start.await(10, java.util.concurrent.TimeUnit.SECONDS);
                return client.http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
            })).toList();
            var codes = new ArrayList<Integer>();
            for (var result : results) codes.add(result.get(15, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(List.of(200, 409), codes.stream().sorted().toList());
        }
        assertEquals("0", admin.api("GET", rows, null, 200).at("/rows/0/values/n").asString());
    }

    @Test
    void editorUndoWaitsForTheCurrentWriterAndRejectsItsCommittedChange() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE undo_wait(k int PRIMARY KEY, n int)");
        String rows = "/tables/" + id + "/rows";
        var row = admin.api("POST", rows, Map.of("version", 1, "values", Map.of("k", "1", "n", "0")), 200);
        var receipt = admin.api("PATCH", rows + "?undoable=true", patch(row, Map.of("n", "1")), 200).get("undo");
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
                var c = bootstrap(); var sql = c.createStatement()) {
            c.setAutoCommit(false);
            sql.executeUpdate("UPDATE table_data.undo_wait SET n=2 WHERE k=1");
            var pending = pool.submit(() -> admin.api("POST", rows + "/undo", receipt, 409));
            awaitRowLock();
            c.commit();
            assertEquals("UNDO_STALE", pending.get(10, java.util.concurrent.TimeUnit.SECONDS).get("code").asString());
        }
        assertEquals("2", admin.api("GET", rows, null, 200).at("/rows/0/values/n").asString());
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
    void whereFiltersRowsByTheColumnType() throws Exception {
        var admin = new Browser("admin", "admin");
        long textId = admin.create("CREATE TABLE software (id VARCHAR(2) PRIMARY KEY)");
        for (String value : List.of("aa", "dd"))
            admin.api(
                    "POST",
                    "/tables/" + textId + "/rows",
                    Map.of("version", 1, "values", Map.of("id", value)),
                    200);
        var match =
                admin.api(
                        "POST",
                        "/query",
                        Map.of("sql", "SELECT * FROM software WHERE id = 'dd';"),
                        200);
        assertEquals(1, match.get("rows").size());
        assertEquals("dd", match.at("/rows/0/0").asString());

        var pattern =
                admin.api(
                        "POST",
                        "/query",
                        Map.of("sql", "SELECT * FROM software WHERE id LIKE '%dd%'"),
                        200);
        assertEquals(1, pattern.get("rows").size());
        assertEquals("dd", pattern.at("/rows/0/0").asString());
        var missing =
                admin.api(
                        "POST",
                        "/query",
                        Map.of("sql", "SELECT * FROM software WHERE id = 'ddd'"),
                        200);
        assertEquals(0, missing.get("rows").size());

        long numericId =
                admin.create(
                        "CREATE TABLE numeric_filter (id BIGINT PRIMARY KEY, amount DECIMAL(4,2))");
        admin.api(
                "POST",
                "/tables/" + numericId + "/rows",
                Map.of("version", 1, "values", Map.of("id", "42", "amount", "12.34")),
                200);
        var numeric =
                admin.api(
                        "POST",
                        "/query",
                        Map.of(
                                "sql",
                                "SELECT id FROM numeric_filter WHERE id = 42 AND amount > 12.339"),
                        200);
        assertEquals("42", numeric.at("/rows/0/0").asString());
        var invalid =
                admin.api(
                        "POST",
                        "/query",
                        Map.of("sql", "SELECT * FROM numeric_filter WHERE id = 'dd'"),
                        400);
        assertEquals("WHERE 조건의 id 컬럼(BIGINT)에는 정수 값을 입력하세요.", invalid.get("message").asString());
    }

    @Test
    void commentsAndSpacingPreserveSqlResultsAndPermissions() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("spacing_reader");
        var member = new Browser("spacing_reader", "fixture");
        long id = admin.create("-- test table\r\n CREATE/**/TABLE\tsql_spacing (\n"
                + "  id INT PRIMARY KEY -- identifier\n); /* done */");
        String policy = "/admin/tables/" + id;
        String alter = "/* add */ ALTER TABLE sql_spacing\r\nADD\tCOLUMN note VARCHAR(80); -- end";
        var plan = admin.api("POST", policy + "/alter/preview", Map.of("sql", alter), 200);
        admin.api("POST", policy + "/alter", Map.of("sql", alter, "token", plan.get("token")), 200);

        String table = "/tables/" + id;
        long version = admin.api("GET", table, null, 200).get("version").asLong();
        String literal = "'O''Brien  -- text\t/* keep */\n  next'";
        String insert = "-- one row\nINSERT/**/INTO sql_spacing (id, note)\r\nVALUES (1, " + literal + ");";
        String preview = table + "/rows/sql/preview";
        var change = admin.api("POST", preview, Map.of("version", version, "sql", insert), 200).get("change");
        admin.api("POST", table + "/rows", change, 200);

        String select = "-- lookup\r\nSELECT/**/note\tFROM table_data.sql_spacing -- condition\r\n"
                + " WHERE id /* key */ = 1 AND note = " + literal;
        var request = Map.of("sql", select + "; /* done */");
        member.api("POST", "/query", request, 403);
        admin.api("PUT", policy + "/permissions", Map.of("userId", uid, "enabled", true), 204);
        var rows = member.api("POST", "/query", request, 200).get("rows");
        assertEquals(1, rows.size());
        try (var c = bootstrap(); var sql = c.createStatement(); var direct = sql.executeQuery(select)) {
            assertTrue(direct.next());
            assertEquals("O'Brien  -- text\t/* keep */\n  next", direct.getString(1));
            assertEquals(direct.getString(1), rows.at("/0/0").asString());
            assertFalse(direct.next());
        }
        member.api("POST", preview, Map.of("version", version, "sql", insert), 403);
        member.api("POST", "/query", Map.of("sql", select + "; /* done */\nSELECT id FROM sql_spacing"), 400);
        admin.api("POST", preview, Map.of("version", version, "sql",
                insert + " -- another statement\nDELETE FROM sql_spacing WHERE id=1"), 400);
    }

    @Test
    void groupedWhereFiltersBindTypedValuesAndCheckEveryJoinedTable() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("filter_reader");
        var member = new Browser("filter_reader", "fixture");
        long id = admin.create("CREATE TABLE filter_items (id INT PRIMARY KEY, code VARCHAR(8),"
                + " label VARCHAR(12), event_day DATE)");
        long other = admin.create("CREATE TABLE filter_details (id INT PRIMARY KEY)");
        try (var c = bootstrap(); var sql = c.createStatement()) {
            sql.executeUpdate("""
                    INSERT INTO table_data.filter_items (id, code, label, event_day) VALUES
                    (1, '001', 'OPS', '2026-01-31'),
                    (2, '1', 'TMP-A', '2026-02-01'),
                    (3, '003', 'DEV', '2026-02-28'),
                    (4, '001', 'OPS', '2026-03-01'),
                    (5, NULL, NULL, '2026-02-10')
                    """);
        }
        var grant = Map.of("userId", uid, "enabled", true);
        admin.api("PUT", "/admin/tables/" + id + "/permissions", grant, 204);
        String select = "SELECT id FROM filter_items WHERE ";
        var cases = Map.of(
                "((code IN ('001', '1') OR code = '003') AND label NOT LIKE 'TMP%')"
                        + " AND event_day BETWEEN '2026-01-31' AND '2026-02-28'", List.of("1", "3"),
                "id = 1 OR id BETWEEN 2 AND 4 AND code NOT IN ('001', '1')", List.of("1", "3"),
                "(id = 1 OR id BETWEEN 2 AND 4) AND code NOT IN ('001', '1')", List.of("3"),
                "code NOT LIKE '0%'", List.of("2"),
                "id IN (NULL, 3)", List.of("3"),
                "id NOT IN (NULL, 3)", List.<String>of());
        for (var test : cases.entrySet()) {
            var result = member.api("POST", "/query", Map.of("sql", select + test.getKey() + " ORDER BY id"), 200);
            assertFalse(result.get("limited").asBoolean(), test.getKey());
            assertEquals(test.getValue(), result.get("rows").valueStream()
                    .map(row -> row.get(0).asString()).toList(), test.getKey());
        }
        // Escaped newlines are data inside a SQL string, including on a NO_BACKSLASH_ESCAPES session.
        admin.api("POST", "/tables/" + id + "/rows",
                Map.of("version", 1, "values", Map.of("id", "6", "label", "O'Brien\\n")), 200);
        var literal = member.api("POST", "/query", Map.of("sql",
                "SELECT label FROM filter_items WHERE label IN ('O''Brien\\n', 'other')"), 200);
        assertEquals("O'Brien\\n", literal.at("/rows/0/0").asString());
        for (String invalid : List.of("id IN (1, 'bad')", "event_day BETWEEN '2026-02-01' AND 'bad'",
                "(id BETWEEN 1 AND 2", "id NOT IN ()", "id IN (SELECT id FROM filter_details)"))
            member.api("POST", "/query", Map.of("sql", select + invalid), 400);

        var join = Map.of("sql", "SELECT i.id FROM filter_items i LEFT JOIN filter_details d ON i.id=d.id"
                + " WHERE (i.id IN (1, 2) OR d.id BETWEEN 3 AND 4) AND i.label NOT LIKE 'TMP%'");
        member.api("POST", "/query", join, 403);
        admin.api("PUT", "/admin/tables/" + other + "/permissions", grant, 204);
        var rows = member.api("POST", "/query", join, 200).get("rows");
        assertEquals(1, rows.size());
        assertEquals("1", rows.at("/0/0").asString());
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
    void sqlMutationsUseTheSameRowPermissionsAndRevisionAsForms() throws Exception {
        var admin = new Browser("admin", "admin");
        long uid = fixture("mutation_user");
        var user = new Browser("mutation_user", "fixture");
        long id =
                admin.create(
                        "CREATE TABLE mutation_test(code varchar(64) PRIMARY KEY, holder text, note"
                                + " text)");
        String rows = "/tables/" + id + "/rows", preview = rows + "/sql/preview";
        String policy = "/admin/tables/" + id;
        var insert =
                Map.of(
                        "version",
                        1,
                        "sql",
                        "INSERT INTO table_data.mutation_test (code, holder, note) VALUES"
                                + " ('001','A','it''s ready');");
        var update =
                Map.of("version", 1, "sql", "UPDATE mutation_test SET note=NULL WHERE code='001'");
        var delete = Map.of("version", 1, "sql", "DELETE FROM mutation_test WHERE code='001'");
        var newRow = admin.api("POST", preview, insert, 200).get("change");
        assertEquals(
                "it's ready", admin.api("POST", rows, newRow, 200).at("/values/note").asString());
        var deletion = admin.api("POST", preview,
                Map.of("version", 1, "sql", "DELETE FROM mutation_test WHERE holder='A'"), 200);
        assertEquals("BULK_DELETE", deletion.get("operation").asString());
        assertEquals("it's ready", deletion.at("/bulk/rows/0/note").asString());
        for (String invalid :
                List.of(
                        "DELETE FROM mutation_test",
                        "DELETE FROM mutation_test WHERE holder=NULL",
                        "UPDATE mutation_test SET note='x' WHERE code='001'; DELETE FROM"
                                + " mutation_test",
                        "DELETE FROM other_table WHERE code='001'",
                        "UPDATE mutation_test SET note=upper(note) WHERE code='001'",
                        "DELETE FROM hr_data.users WHERE code='001'",
                        "INSERT INTO mutation_test(code,code) VALUES ('1','2')"))
            admin.api("POST", preview, Map.of("version", 1, "sql", invalid), 400);

        user.api("POST", preview, update, 403);
        admin.api("PUT", policy + "/permissions", Map.of("userId", uid, "enabled", true), 204);
        user.api("POST", preview, insert, 403);
        user.api("POST", preview, update, 403);
        admin.api(
                "PUT",
                "/admin/users/" + uid,
                account(admin, uid, "USER", true, Map.of("unit", "A")),
                200);
        admin.api(
                "PUT",
                policy + "/mappings",
                Map.of("attribute", "unit", "column", "holder", "active", true),
                200);
        user.api(
                "POST",
                preview,
                Map.of("version", 1, "sql", "UPDATE mutation_test SET holder='B' WHERE code='001'"),
                403);
        var change = user.api("POST", preview, update, 200).get("change");
        assertTrue(user.api("PATCH", rows, change, 200).at("/values/note").isNull());
        user.api("PATCH", rows, change, 409);
        var removal = user.api("POST", preview, delete, 200).get("change");
        admin.api(
                "PUT", policy + "/edit-mode", Map.of("previous", "ATTRIBUTE", "mode", "ROW"), 200);
        user.api("DELETE", rows, removal, 403);
        user.api("POST", preview, delete, 403);
        admin.api(
                "PUT",
                policy + "/row-grants",
                Map.of("userId", uid, "key", "001", "version", 1),
                200);
        removal = user.api("POST", preview, delete, 200).get("change");
        user.api("DELETE", rows, removal, 204);
        assertTrue(admin.api("GET", rows, null, 200).get("rows").isEmpty());
    }

    @Test
    void attributeColumnsAreGlobalAndKeepAccountValues() throws Exception {
        var admin = new Browser("admin", "admin");
        long member = fixture("columns_member");
        var user = new Browser("columns_member", "fixture");
        String path = "/admin/user-attribute-columns";
        var initial = List.of("사번", "이름", "팀");
        var revised = List.of("팀", "사번", "직무");
        var change = Map.of("previous", initial, "columns", revised);
        assertEquals(json.valueToTree(initial), admin.api("GET", path, null, 200));
        user.api("GET", path, null, 403);
        user.api("PUT", path, change, 403);
        admin.api("PUT", path, Map.of("previous", initial, "columns", List.of("팀")), 400);
        assertEquals(json.valueToTree(initial), admin.api("GET", path, null, 200));
        admin.api("PUT", path, Map.of("previous", initial, "columns", List.of("팀", "팀")), 400);
        admin.api(
                "PUT",
                "/admin/users/" + member,
                account(admin, member, "USER", true, Map.of("사번", "001")),
                200);
        admin.api("PUT", path, change, 200);
        assertEquals(
                json.valueToTree(revised),
                new Browser("admin", "admin").api("GET", path, null, 200));
        admin.api("PUT", path, change, 409);
        admin.api("PUT", path, Map.of("previous", revised, "columns", initial), 200);
        assertEquals(
                "001",
                admin.api("GET", "/admin/users", null, 200)
                        .valueStream()
                        .filter(a -> a.get("id").asLong() == member)
                        .findFirst()
                        .orElseThrow()
                        .at("/attributes/사번")
                        .asString());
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
        delegated.api(
                "PUT",
                users + member,
                account(main, member, "USER", true, Map.of("unit", "A")),
                200);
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
        var visible = user.visibleTables();
        assertTrue(visible.contains(a));
        assertFalse(visible.contains(b));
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
        assertTrue(user.visibleTables().contains(b));
        long main = admin.api("GET", "/admin/users", null, 200).get(0).get("id").asLong();
        admin.api(
                "PUT", "/admin/users/" + main, account(admin, main, "USER", false, Map.of()), 403);
        admin.api("PUT", who, account(admin, uid, "USER", true, Map.of()), 200);
        user.api("GET", "/admin/users", null, 403);
        assertFalse(user.visibleTables().contains(b));
        admin.api("PUT", who, account(admin, uid, "USER", false, Map.of()), 200);
        user.api("GET", rows, null, 403);
    }

    private JsonNode uploadCsv(Browser browser, long id, String target, String csv, int status)
            throws Exception {
        return uploadCsv(browser, id, target, csv.getBytes(StandardCharsets.UTF_8), status);
    }

    private JsonNode uploadCsv(Browser browser, long id, String target, byte[] csv, int status)
            throws Exception {
        return uploadFile(browser, id, target, "sample.CSV", "text/csv", csv, status);
    }

    private JsonNode uploadExcel(Browser browser, long id, String target, byte[] workbook, int status)
            throws Exception {
        return uploadFile(browser, id, target, "sample.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", workbook, status);
    }

    private JsonNode uploadFile(Browser browser, long id, String target, String filename,
            String type, byte[] file, int status) throws Exception {
        String header =
                "--file-boundary\r\nContent-Disposition: form-data; name=\"file\";"
                        + " filename=\"" + filename + "\"\r\nContent-Type: " + type + "\r\n\r\n";
        var req =
                HttpRequest.newBuilder(url("/api/admin/tables/" + id + "/excel" + target))
                        .header("X-CSRF-TOKEN", browser.csrf)
                        .header("Content-Type", "multipart/form-data; boundary=file-boundary")
                        .POST(HttpRequest.BodyPublishers.concat(
                                HttpRequest.BodyPublishers.ofString(header),
                                HttpRequest.BodyPublishers.ofByteArray(file),
                                HttpRequest.BodyPublishers.ofString("\r\n--file-boundary--\r\n")))
                        .build();
        return json.readTree(browser.send(req, status));
    }

    private JsonNode exampleQuery(Browser browser, Path file) throws Exception {
        return browser.api("POST", "/query", Map.of("sql", Files.readString(file)), 200);
    }

    private void insertExamples(Browser browser, long id, Path file) throws Exception {
        String rows = "/tables/" + id + "/rows";
        long version = browser.api("GET", "/tables/" + id, null, 200).get("version").longValue();
        for (String sql : Files.readAllLines(file)) {
            var preview = browser.api("POST", rows + "/sql/preview", Map.of("version", version, "sql", sql), 200);
            assertEquals("INSERT", preview.get("operation").asString());
            browser.api("POST", rows, preview.get("change"), 200);
        }
    }

    @Test
    void firstTableAndExcelSqlExamples() throws Exception {
        var admin = new Browser("admin", "admin");
        var basic = Path.of("example", "first-table");
        long id = admin.create(Files.readString(basic.resolve("create.sql")));
        insertExamples(admin, id, basic.resolve("insert.sql"));
        var row = exampleQuery(admin, basic.resolve("select.sql")).at("/rows/0");
        assertEquals("ABC", row.get(1).asString());
        assertEquals("1.25", row.get(2).asString());
        var invalid = Map.of("sql", Files.readString(basic.resolve("invalid-id.sql")));
        assertTrue(admin.api("POST", "/query", invalid, 400).get("message").asString().contains("정수"));

        var excel = Path.of("example", "excel");
        long sheet = admin.create(Files.readString(excel.resolve("create.sql")));
        insertExamples(admin, sheet, excel.resolve("insert.sql"));
        insertExamples(admin, sheet, excel.resolve("insert-rows.sql"));
        var result = exampleQuery(admin, excel.resolve("select.sql"));
        assertEquals(Math.min(3, queryLimit), result.get("rows").size());
        assertEquals("2024-02-29", result.at("/rows/1/4").asString());
        assertEquals(3, admin.api("GET", "/tables/" + sheet + "/rows", null, 200).get("rows").size());
    }

    @Test
    void standaloneJoinExamples() throws Exception {
        var admin = new Browser("admin", "admin");
        var folder = Path.of("example", "join");
        for (String table : List.of("groups", "rows")) {
            long id = admin.create(Files.readString(folder.resolve("create-" + table + ".sql")));
            insertExamples(admin, id, folder.resolve("insert-" + table + ".sql"));
        }
        var counts = Map.of("inner", 2, "left", 3, "right", 3, "full-outer", 4, "cross", 9, "self", 2);
        for (var entry : counts.entrySet()) {
            var query = exampleQuery(admin, folder.resolve(entry.getKey() + ".sql"));
            assertEquals(Math.min(queryLimit, entry.getValue()), query.get("rows").size(), entry.getKey());
            assertEquals(entry.getValue() > queryLimit, query.get("limited").asBoolean());
        }
    }

    @Test
    void alterTableExamplesPreserveExistingRows() throws Exception {
        var admin = new Browser("admin", "admin");
        var folder = Path.of("example", "alter-table");
        long id = admin.create(Files.readString(folder.resolve("create.sql")));
        insertExamples(admin, id, folder.resolve("insert.sql"));
        String path = "/admin/tables/" + id + "/alter";
        for (String step : List.of("add", "rename", "type", "required", "default", "unique")) {
            var sql = Files.readString(folder.resolve(step + ".sql"));
            var preview = admin.api("POST", path + "/preview", Map.of("sql", sql), 200);
            assertFalse(preview.get("requiresConfirmation").asBoolean());
            admin.api("POST", path, Map.of("sql", sql, "token", preview.get("token").asString()), 200);
        }
        insertExamples(admin, id, folder.resolve("insert-after.sql"));
        var rows = exampleQuery(admin, folder.resolve("select.sql")).get("rows");
        assertEquals("변경 전", rows.at("/0/1").asString());
        assertEquals("NEW", rows.at("/0/2").asString());
        assertEquals("READY", rows.at("/1/2").asString());
    }

    @Test
    void dataEditorCsvAndInsertExamples() throws Exception {
        var admin = new Browser("admin", "admin");
        var example = Path.of("example", "data-editor");
        long id = admin.create(Files.readString(example.resolve("create.sql")));
        String rows = "/tables/" + id + "/rows";
        String preview = "/preview?version=1";
        byte[] broken = "code,note\r\nC000,정상\r\nC001,비공개".getBytes(StandardCharsets.UTF_8);
        broken[broken.length - 1] = (byte) 0xff;
        var error = uploadCsv(admin, id, preview, broken, 400).get("message").asString();
        assertTrue(error.contains("3번째 줄") && error.contains((broken.length - 2) + "번째 바이트"));
        assertFalse(error.contains("C001"));
        uploadCsv(admin, id, "?version=1&requestId=" + UUID.randomUUID(), broken, 400);
        assertTrue(admin.api("GET", rows, null, 200).get("rows").isEmpty());

        for (String file : List.of("ascii.csv", "korean.csv")) {
            byte[] csv = Files.readAllBytes(example.resolve(file));
            var sample = uploadCsv(admin, id, preview, csv, 200);
            assertTrue(sample.get("errors").isEmpty());
            assertEquals(2, sample.get("count").asInt());
            var result = uploadCsv(admin, id, "?version=1&requestId=" + UUID.randomUUID(), csv, 200);
            assertEquals(2, result.get("count").asInt());
        }
        insertExamples(admin, id, example.resolve("insert.sql"));
        var saved = admin.api("GET", rows, null, 200).get("rows");
        assertEquals(5, saved.size());
        assertEquals("한글 테스트", saved.at("/2/values/note").asString());
        assertEquals("쉼표, \"큰따옴표\"", saved.at("/3/values/note").asString());
        assertEquals("SQL 입력", saved.at("/4/values/note").asString());
        var result = exampleQuery(admin, example.resolve("select.sql"));
        assertEquals(Math.min(5, queryLimit), result.get("rows").size());
        assertEquals("A, B", result.at("/rows/1/1").asString());
        assertTrue(result.at("/rows/1/2").isNull());

        var single = example.resolve("select-one.sql");
        var update = Map.of("version", 1, "sql", Files.readString(example.resolve("update.sql")));
        var change = admin.api("POST", rows + "/sql/preview", update, 200).get("change");
        var receipt = admin.api("PATCH", rows + "?undoable=true", change, 200).get("undo");
        assertEquals("수정 확인", exampleQuery(admin, single).at("/rows/0/1").asString());
        admin.api("POST", rows + "/undo", receipt, 200);
        assertEquals("SQL 입력", exampleQuery(admin, single).at("/rows/0/1").asString());
        var delete = Map.of("version", 1, "sql", Files.readString(example.resolve("delete.sql")));
        var removal = admin.api("POST", rows + "/sql/preview", delete, 200);
        admin.api("DELETE", rows, removal.get("change"), 204);
        assertTrue(exampleQuery(admin, single).get("rows").isEmpty());
    }

    @Test
    void exampleFilesAndJoinPermissions() throws Exception {
        var admin = new Browser("admin", "admin");
        var reader = fixture("example_reader");
        var example = Path.of("example", "bulk");
        var ids = new ArrayList<Long>();
        for (String name : List.of("test_groups", "test_rows")) {
            String ddl = Files.readString(example.resolve(name + ".sql"));
            var invalid = admin.api("POST", "/admin/tables", Map.of("sql", "CREATE TABLE " + ddl), 400);
            assertTrue(invalid.get("message").asString().contains("두 번"));
            long id = admin.create(ddl);
            ids.add(id);
            var csv = Files.readAllBytes(example.resolve(name + ".csv"));
            assertEquals(
                    name.equals("test_groups") ? 4 : 3000,
                    uploadCsv(admin, id, "?version=1&requestId=" + UUID.randomUUID(), csv, 200)
                            .get("count")
                            .asInt());
        }
        var member = new Browser("example_reader", "fixture");
        String join =
                "SELECT COUNT(*) FROM test_rows r LEFT JOIN test_groups g ON"
                        + " r.group_code=g.group_code WHERE g.group_code IS NULL";
        admin.api(
                "PUT",
                "/admin/tables/" + ids.getFirst() + "/permissions",
                Map.of("userId", reader, "enabled", true),
                204);
        member.api("POST", "/query", Map.of("sql", join), 403);
        admin.api(
                "PUT",
                "/admin/tables/" + ids.getLast() + "/permissions",
                Map.of("userId", reader, "enabled", true),
                204);
        assertEquals(
                "30",
                member.api("POST", "/query", Map.of("sql", join), 200).at("/rows/0/0").asString());
        var filtered = exampleQuery(member, example.resolve("where-conditions.sql"));
        assertFalse(filtered.get("limited").asBoolean());
        assertEquals(List.of("R0001", "R0003"),
                filtered.get("rows").valueStream().map(row -> row.get(0).asString()).toList());
        int total = 0;
        for (String file : List.of("count", "where", "inner-join", "missing-group", "group-count", "self-join")) {
            var result = exampleQuery(member, example.resolve(file + ".sql"));
            int expected = List.of(1, 1, 10, 30, 4, 3).get(total);
            assertEquals(Math.min(expected, queryLimit), result.get("rows").size());
            assertEquals(expected > queryLimit, result.get("limited").asBoolean());
            switch (total++) {
                case 0 -> assertEquals("3000", result.at("/rows/0/0").asString());
                case 1 -> assertEquals("-0.25", result.at("/rows/0/3").asString());
                case 2 -> assertEquals("테스트, 0002", result.at("/rows/1/1").asString());
                case 3 -> assertEquals("R0100", result.at("/rows/0/0").asString());
                case 4 -> {
                    for (int i = 0; i < result.get("rows").size(); i++)
                        assertEquals(i == 3 ? "0" : "990", result.at("/rows/" + i + "/2").asString());
                }
                case 5 -> assertEquals("그룹 A", result.at("/rows/0/1").asString());
            }
        }
        String path = "/tables/" + ids.getLast() + "/rows/sql";
        String sql = Files.readString(example.resolve("update.sql"));
        var apply = confirmBulk(admin, path, sql);
        var applied = admin.api("POST", path + "/apply", apply, 200);
        assertEquals(990, applied.get("count").asInt());
        var undone = admin.api("POST", path + "/undo", applied.get("undo"), 200);
        assertEquals(990, undone.get("count").asInt());
        var quoted = member.api("POST", "/query", Map.of("sql",
                "SELECT text_value, date_value FROM test_rows WHERE row_code = 'R0003'"), 200);
        assertEquals("테스트 \"0003\"", quoted.at("/rows/0/0").asString());
        assertEquals("2024-02-29", quoted.at("/rows/0/1").asString());
        admin.api(
                "PUT",
                "/admin/tables/" + ids.getFirst() + "/permissions",
                Map.of("userId", reader, "enabled", false),
                204);
        member.api("POST", "/query", Map.of("sql", join), 403);
    }

    @Test
    void csvPreviewAndAtomicImport() throws Exception {
        var admin = new Browser("admin", "admin");
        long id =
                admin.create(
                        "CREATE TABLE csv_assets(code varchar(8) PRIMARY KEY, note varchar(100)"
                                + " DEFAULT '기본')");
        String csv =
                "\uFEFFcode,note\r\n"
                        + "001,\"가, \"\"나\"\"\r\n"
                        + "다\"\r\n"
                        + "002,\r\n"
                        + "003,\"\"\r\n"
                        + "004,#NULL\r\n"
                        + "005,##NULL\r\n";
        String preview = "/preview?version=1";
        var sample = uploadCsv(admin, id, preview, csv, 200);
        assertEquals(5, sample.get("count").asInt());
        assertEquals(0, sample.get("formulaCount").asInt());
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
        assertEquals(
                2,
                uploadCsv(admin, id, preview, "code,note\n006,x,y", 200)
                        .at("/errors/0/row")
                        .asInt());
        assertEquals(
                1, uploadCsv(admin, id, preview, "code,\n006,x", 200).at("/errors/0/row").asInt());
        uploadCsv(admin, id, preview, "code,note\n006,\"open", 400);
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
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "APPL_TEST_LARGE_EXCEL", matches = "true")
    void importsTwentyThousandRowsInOneWorkbook() throws Exception {
        var admin = new Browser("admin", "admin");
        var ddl = new StringBuilder("CREATE TABLE sheet_large (id INT PRIMARY KEY, units INT, total INT, starts DATE, ends DATE");
        ddl.append(", item_code VARCHAR(6) COMMENT '품목 번호'");
        for (int col = 6; col < 39; col++) ddl.append(", field_").append(col).append(" VARCHAR(64)");
        long id = admin.create(ddl.append(')').toString());
        byte[] file;
        try (var book = new org.apache.poi.xssf.streaming.SXSSFWorkbook(100);
                var out = new java.io.ByteArrayOutputStream()) {
            book.setZip64Mode(org.apache.commons.compress.archivers.zip.Zip64Mode.AsNeeded);
            book.setCompressTempFiles(true);
            var sheet = book.createSheet();
            var header = sheet.createRow(0);
            for (var name : List.of("id", "units", "total", "starts", "ends", "품목 번호"))
                header.createCell(header.getPhysicalNumberOfCells()).setCellValue(name);
            for (int col = 6; col < 39; col++) header.createCell(col).setCellValue("field_" + col);
            var padded = book.createCellStyle();
            padded.setDataFormat(book.createDataFormat().getFormat("000000"));
            for (int i = 1; i <= 20_000; i++) {
                var row = sheet.createRow(i);
                row.createCell(0).setCellValue(i);
                row.createCell(1).setCellValue(i % 100);
                row.createCell(2).setCellValue(2 * i);
                row.createCell(3).setCellValue("2024-02-29");
                row.createCell(4).setCellValue("2026-12-31");
                row.createCell(5).setCellValue(i);
                row.getCell(5).setCellStyle(padded);
                for (int col = 6; col < 39; col++)
                    row.createCell(col).setCellValue("항목-" + i + "-" + col);
            }
            book.write(out);
            file = out.toByteArray();
        }
        long expanded = 0;
        try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(file))) {
            while (zip.getNextEntry() != null) expanded += zip.transferTo(java.io.OutputStream.nullOutputStream());
        }
        assertTrue(expanded > 16L * 1024 * 1024);
        var request = UUID.randomUUID();
        long start = System.nanoTime();
        var preview = uploadExcel(admin, id, "/preview?version=1", file, 200);
        assertTrue(preview.get("errors").isEmpty(), preview.get("errors").toString());
        assertEquals(20_000, preview.get("count").asInt());
        assertEquals(39, preview.at("/sample/0/values").size());
        assertEquals("item_code", preview.at("/headerMappings/0/column").asString());
        assertEquals(20_000, preview.get("conversionCount").asInt());
        assertEquals(20, preview.get("conversions").size());
        assertEquals("000020", preview.at("/conversions/19/value").asString());
        long confirmed = System.nanoTime();
        var applied = uploadExcel(admin, id, "?version=1&requestId=" + request, file, 200);
        assertEquals(20_000, applied.get("count").asInt());
        long finished = System.nanoTime();
        try (var c = bootstrap(); var sql = c.createStatement()) {
            System.out.printf("Excel 20000 x 39, %s %s, bytes=%d, uncompressed=%d, preview=%d ms, import=%d ms%n",
                    c.getMetaData().getDatabaseProductName(), c.getMetaData().getDatabaseProductVersion(),
                    file.length, expanded, (confirmed - start) / 1_000_000, (finished - confirmed) / 1_000_000);
            try (var rows = sql.executeQuery("SELECT * FROM table_data.sheet_large ORDER BY id")) {
                assertEquals(39, rows.getMetaData().getColumnCount());
                for (int i = 1; i <= 20_000; i++) {
                    assertTrue(rows.next());
                    assertEquals(i, rows.getInt(1));
                    assertEquals(i % 100, rows.getInt(2));
                    assertEquals(2 * i, rows.getInt(3));
                    assertEquals("2024-02-29", rows.getString(4));
                    assertEquals("2026-12-31", rows.getString(5));
                    assertEquals(String.format(Locale.ROOT, "%06d", i), rows.getString(6));
                    for (int col = 6; col < 39; col++)
                        assertEquals("항목-" + i + "-" + col, rows.getString(col + 1));
                }
                assertFalse(rows.next());
            }
            try (var p = c.prepareStatement("SELECT operation,count(*) FROM log_data.audit_log"
                    + " WHERE table_id=? AND CAST(operation_id AS CHAR(36))=? GROUP BY operation")) {
                p.setLong(1, id);
                p.setString(2, request.toString());
                var counts = new HashMap<String, Integer>();
                try (var rows = p.executeQuery()) {
                    while (rows.next()) counts.put(rows.getString(1), rows.getInt(2));
                }
                assertEquals(Map.of("INSERT", 20_000, "EXCEL_IMPORT", 1), counts);
            }
        }
    }

    @Test
    void workbookUsesSavedFormulaResultsWithoutRecalculation() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE sheet_calculated(code varchar(12) PRIMARY KEY,"
                + " amount decimal(10,2), flag boolean, sale_date date)");
        byte[] file;
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                var out = new java.io.ByteArrayOutputStream()) {
            var sheet = book.createSheet("Data");
            var header = sheet.createRow(0);
            for (var name : List.of("code", "amount", "flag", "sale_date"))
                header.createCell(header.getPhysicalNumberOfCells()).setCellValue(name);
            var source = book.createSheet("Source").createRow(0);
            source.createCell(0).setCellValue("0007");
            source.createCell(1).setCellValue(12.75);
            var row = sheet.createRow(1);
            row.createCell(0).setCellFormula("Source!A1");
            row.createCell(1).setCellFormula("Source!B1*2");
            row.createCell(2).setCellFormula("B2>0");
            var date = row.createCell(3);
            date.setCellFormula("DATE(2024,2,29)");
            var style = book.createCellStyle();
            style.setDataFormat(book.createDataFormat().getFormat("yyyy-mm-dd"));
            date.setCellStyle(style);
            book.getCreationHelper().createFormulaEvaluator().evaluateAll();
            // The saved result is 25.50. Recalculating after this edit would produce -20.
            source.getCell(1).setCellValue(-10);
            book.write(out);
            file = out.toByteArray();
        }
        var preview = uploadExcel(admin, id, "/preview?version=1", file, 200);
        assertTrue(preview.get("errors").isEmpty());
        assertEquals(1, preview.get("count").asInt());
        assertEquals(4, preview.get("formulaCount").asInt());
        var values = preview.at("/sample/0/values");
        assertEquals("0007", values.get("code").asString());
        assertEquals(25.5, Double.parseDouble(values.get("amount").asString()));
        assertEquals("true", values.get("flag").asString());
        assertEquals("2024-02-29", values.get("sale_date").asString());
        String apply = "?version=1&requestId=" + UUID.randomUUID();
        assertEquals(1, uploadExcel(admin, id, apply, file, 200).get("count").asInt());
        assertEquals(1, uploadExcel(admin, id, apply, file, 200).get("count").asInt());
        var rows = admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows");
        assertEquals(1, rows.size());
        assertEquals("0007", rows.at("/0/values/code").asString());
        assertEquals("25.50", rows.at("/0/values/amount").asString());
        assertEquals("true", rows.at("/0/values/flag").asString());
        assertEquals("2024-02-29", rows.at("/0/values/sale_date").asString());
    }

    @Test
    void workbookMapsColumnCommentsAndStoresThePreviewedText() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("""
                CREATE TABLE sheet_labels (
                    code VARCHAR(12) PRIMARY KEY COMMENT '품목 번호',
                    model_no VARCHAR(20) COMMENT '모델 번호',
                    zone_code VARCHAR(12) COMMENT '구역 코드',
                    label VARCHAR(30) COMMENT '표시명'
                )
                """);
        byte[] file;
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                var out = new java.io.ByteArrayOutputStream()) {
            var sheet = book.createSheet();
            var header = sheet.createRow(0);
            for (var name : List.of("품목 번호", "model_no", "구역 코드", "표시명"))
                header.createCell(header.getPhysicalNumberOfCells()).setCellValue(name);
            var padded = book.createCellStyle();
            padded.setDataFormat(book.createDataFormat().getFormat("000000"));
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue(42);
            row.getCell(0).setCellStyle(padded);
            row.createCell(1).setCellValue(8.25);
            row.createCell(2).setCellFormula("A2+1");
            row.getCell(2).setCellStyle(padded);
            row.createCell(3).setCellFormula("\"00\"&A2");
            book.getCreationHelper().createFormulaEvaluator().evaluateAll();
            // Change the source without recalculating either cached result.
            row.getCell(0).setCellValue(17);
            book.write(out);
            file = out.toByteArray();
        }
        var preview = uploadExcel(admin, id, "/preview?version=1", file, 200);
        assertTrue(preview.get("errors").isEmpty(), preview.get("errors").toString());
        assertEquals(2, preview.get("formulaCount").asInt());
        assertEquals(3, preview.get("headerMappings").size());
        assertEquals("품목 번호", preview.at("/headerMappings/0/header").asString());
        assertEquals("code", preview.at("/headerMappings/0/column").asString());
        assertEquals(4, preview.get("conversionCount").asInt());
        assertEquals(4, preview.get("conversions").size());
        assertEquals("17", preview.at("/conversions/0/original").asString());
        assertEquals("43", preview.at("/conversions/2/original").asString());
        var values = preview.at("/sample/0/values");
        assertEquals("000017", values.get("code").asString());
        assertEquals("8.25", values.get("model_no").asString());
        assertEquals("000043", values.get("zone_code").asString());
        assertEquals("0042", values.get("label").asString());
        for (var conversion : preview.get("conversions")) {
            assertEquals(2, conversion.get("row").asInt());
            assertEquals(values.get(conversion.get("column").asString()), conversion.get("value"));
        }
        var applied = uploadExcel(admin, id, "?version=1&requestId=" + UUID.randomUUID(), file, 200);
        assertEquals(1, applied.get("count").asInt());
        var rows = admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows");
        assertEquals(1, rows.size());
        assertEquals(values, rows.at("/0/values"));
    }

    @Test
    void workbookConvertsCellsByDatabaseTypeBeforePreviewAndInsert() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("""
                CREATE TABLE sheet_typed (
                    units INT PRIMARY KEY, ref_text VARCHAR(16), ref_number BIGINT, amount DECIMAL(10,2),
                    enabled BOOLEAN, archived BOOLEAN, sale_date DATE, serial_no INT, observed TIMESTAMP
                )
                """);
        byte[] file;
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                var out = new java.io.ByteArrayOutputStream()) {
            var sheet = book.createSheet();
            var header = sheet.createRow(0);
            for (var name : List.of("units", "ref_text", "ref_number", "amount", "enabled", "archived",
                    "sale_date", "serial_no", "observed"))
                header.createCell(header.getPhysicalNumberOfCells()).setCellValue(name);
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue(" 1,234.00 ");
            // Store the exact XML number, which would lose the last digit as a double.
            for (int col : List.of(1, 2)) {
                var cell = row.createCell(col);
                cell.setCellValue(0);
                cell.getCTCell().setV("9007199254740993");
            }
            row.createCell(3).setCellFormula("\"2,345.67\"");
            book.getCreationHelper().createFormulaEvaluator().evaluateFormulaCell(row.getCell(3));
            row.createCell(4).setCellValue("Y");
            row.createCell(5).setCellValue(0);
            row.createCell(6).setCellValue(45351);
            row.createCell(7).setCellValue(45351);
            var date = book.createCellStyle();
            date.setDataFormat(book.createDataFormat().getFormat("yyyy-mm-dd"));
            row.getCell(7).setCellStyle(date);
            row.createCell(8).setCellValue("2024/02/29 16:45:23");
            book.write(out);
            file = out.toByteArray();
        }
        var preview = uploadExcel(admin, id, "/preview?version=1", file, 200);
        assertTrue(preview.get("errors").isEmpty(), preview.get("errors").toString());
        assertEquals(1, preview.get("formulaCount").asInt());
        var values = preview.at("/sample/0/values");
        assertEquals("1234", values.get("units").asString());
        assertEquals("9007199254740993", values.get("ref_text").asString());
        assertEquals("9007199254740993", values.get("ref_number").asString());
        assertEquals("2345.67", values.get("amount").asString());
        assertEquals("true", values.get("enabled").asString());
        assertEquals("false", values.get("archived").asString());
        assertEquals("2024-02-29", values.get("sale_date").asString());
        assertEquals("45351", values.get("serial_no").asString());
        assertEquals("2024-02-29T16:45:23", values.get("observed").asString());
        var applied = uploadExcel(admin, id, "?version=1&requestId=" + UUID.randomUUID(), file, 200);
        assertEquals(1, applied.get("count").asInt());
        var rows = admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows");
        assertEquals(1, rows.size());
        assertEquals(values, rows.at("/0/values"));
    }

    @Test
    void workbookStoresUnparseableDatesAndIntegersAsExplicitNulls() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("""
                CREATE TABLE sheet_nullable (
                    code INT PRIMARY KEY, end_date DATE DEFAULT '2030-01-01' COMMENT '종료일',
                    units INT DEFAULT 7 COMMENT '수량', note TEXT
                )
                """);
        byte[] file = workbookWithUnknownValues();
        var preview = uploadExcel(admin, id, "/preview?version=1", file, 200);
        assertTrue(preview.get("errors").isEmpty(), preview.get("errors").toString());
        assertEquals(3, preview.get("count").asInt());
        assertEquals(3, preview.get("nullConversionCount").asInt());
        var changes = preview.get("nullConversions");
        assertEquals(3, changes.size());
        assertEquals(3, changes.at("/0/row").asInt());
        assertEquals("end_date", changes.at("/0/column").asString());
        assertEquals("DATE", changes.at("/0/target").asString());
        assertEquals("미정", changes.at("/0/original").asString());
        assertEquals(3, changes.at("/1/row").asInt());
        assertEquals("units", changes.at("/1/column").asString());
        assertEquals("INTEGER", changes.at("/1/target").asString());
        assertEquals("해당없음", changes.at("/1/original").asString());
        assertEquals(4, changes.at("/2/row").asInt());
        assertEquals("영구", changes.at("/2/original").asString());
        var sample = preview.get("sample");
        assertEquals("2024-02-29", sample.at("/0/values/end_date").asString());
        assertEquals("12", sample.at("/0/values/units").asString());
        assertTrue(sample.at("/1/values/end_date").isNull());
        assertTrue(sample.at("/1/values/units").isNull());
        assertEquals("해당없음", sample.at("/1/values/note").asString());
        assertTrue(sample.at("/2/values/end_date").isNull());
        assertEquals("0", sample.at("/2/values/units").asString());
        var applied = uploadExcel(admin, id, "?version=1&requestId=" + UUID.randomUUID(), file, 200);
        assertEquals(3, applied.get("count").asInt());
        var rows = admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows");
        assertEquals(3, rows.size());
        for (int i = 0; i < rows.size(); i++)
            assertEquals(sample.get(i).get("values"), rows.get(i).get("values"));
    }

    @Test
    void workbookRejectsUnparseableRequiredColumnsEvenWithDefaults() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("""
                CREATE TABLE sheet_required (
                    code INT PRIMARY KEY, end_date DATE NOT NULL DEFAULT '2030-01-01' COMMENT '종료일',
                    units INT NOT NULL DEFAULT 7 COMMENT '수량', note TEXT
                )
                """);
        byte[] file = workbookWithUnknownValues();
        var preview = uploadExcel(admin, id, "/preview?version=1", file, 200);
        assertEquals(0, preview.get("nullConversionCount").asInt());
        var errors = preview.get("errors");
        assertEquals(3, errors.size(), errors.toString());
        for (var error : errors) assertTrue(error.get("reason").asString().contains("NOT NULL"));
        assertEquals(3, errors.at("/0/row").asInt());
        assertEquals("end_date", errors.at("/0/column").asString());
        assertEquals(3, errors.at("/1/row").asInt());
        assertEquals("units", errors.at("/1/column").asString());
        assertEquals(4, errors.at("/2/row").asInt());
        assertEquals("end_date", errors.at("/2/column").asString());
        var failure = uploadExcel(admin, id, "?version=1&requestId=" + UUID.randomUUID(), file, 400);
        assertEquals(errors, failure.get("errors"));
        assertTrue(admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows").isEmpty());
    }

    private byte[] workbookWithUnknownValues() throws Exception {
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                var out = new java.io.ByteArrayOutputStream()) {
            var sheet = book.createSheet();
            var header = sheet.createRow(0);
            for (var name : List.of("code", "종료일", "수량", "note"))
                header.createCell(header.getPhysicalNumberOfCells()).setCellValue(name);
            var first = sheet.createRow(1);
            first.createCell(0).setCellValue(1);
            first.createCell(1).setCellValue("20240229");
            first.createCell(2).setCellValue("12");
            first.createCell(3).setCellValue("정상");
            var second = sheet.createRow(2);
            second.createCell(0).setCellValue(2);
            second.createCell(1).setCellValue("미정");
            second.createCell(2).setCellValue("해당없음");
            second.createCell(3).setCellValue("해당없음");
            var third = sheet.createRow(3);
            third.createCell(0).setCellValue(3);
            third.createCell(1).setCellFormula("\"영구\"");
            third.createCell(2).setCellValue(0);
            third.createCell(3).setCellValue("영구");
            book.getCreationHelper().createFormulaEvaluator().evaluateAll();
            book.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void workbookStoresCellAndFormulaErrorsAsExplicitNulls() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("""
                CREATE TABLE sheet_cell_errors (
                    code INT PRIMARY KEY, note VARCHAR(30) DEFAULT 'none' COMMENT '비고',
                    flag BOOLEAN DEFAULT TRUE, units INT DEFAULT 7
                )
                """);
        byte[] file = workbookWithCellErrors();
        var preview = uploadExcel(admin, id, "/preview?version=1", file, 200);
        assertTrue(preview.get("errors").isEmpty(), preview.get("errors").toString());
        assertEquals(1, preview.get("formulaCount").asInt());
        assertEquals(3, preview.get("nullConversionCount").asInt());
        var changes = preview.get("nullConversions");
        assertEquals(3, changes.size());
        assertEquals("#N/A", changes.at("/0/original").asString());
        assertEquals("#REF!", changes.at("/1/original").asString());
        assertEquals("#DIV/0!", changes.at("/2/original").asString());
        var sample = preview.get("sample");
        assertEquals("#N/A", sample.at("/0/values/note").asString());
        var columns = List.of("note", "flag", "units");
        for (int i = 0; i < columns.size(); i++) {
            assertEquals(3, changes.get(i).get("row").asInt());
            assertEquals(columns.get(i), changes.get(i).get("column").asString());
            assertTrue(sample.at("/1/values/" + columns.get(i)).isNull());
        }
        var applied = uploadExcel(admin, id, "?version=1&requestId=" + UUID.randomUUID(), file, 200);
        assertEquals(2, applied.get("count").asInt());
        var rows = admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows");
        assertEquals(2, rows.size());
        for (int i = 0; i < rows.size(); i++)
            assertEquals(sample.get(i).get("values"), rows.get(i).get("values"));
    }

    @Test
    void workbookRejectsCellAndFormulaErrorsInRequiredColumns() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("""
                CREATE TABLE sheet_required_errors (
                    code INT PRIMARY KEY, note VARCHAR(30) NOT NULL DEFAULT 'none' COMMENT '비고',
                    flag BOOLEAN DEFAULT TRUE, units INT NOT NULL DEFAULT 7
                )
                """);
        byte[] file = workbookWithCellErrors();
        var preview = uploadExcel(admin, id, "/preview?version=1", file, 200);
        assertEquals(1, preview.get("nullConversionCount").asInt());
        assertEquals("flag", preview.at("/nullConversions/0/column").asString());
        assertEquals("#REF!", preview.at("/nullConversions/0/original").asString());
        var errors = preview.get("errors");
        assertEquals(2, errors.size(), errors.toString());
        for (var error : errors) {
            assertEquals(3, error.get("row").asInt());
            assertTrue(error.get("reason").asString().contains("NOT NULL"));
        }
        assertEquals("note", errors.at("/0/column").asString());
        assertEquals("#N/A", errors.at("/0/value").asString());
        assertEquals("units", errors.at("/1/column").asString());
        assertEquals("#DIV/0!", errors.at("/1/value").asString());
        var failure = uploadExcel(admin, id, "?version=1&requestId=" + UUID.randomUUID(), file, 400);
        assertEquals(errors, failure.get("errors"));
        assertTrue(admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows").isEmpty());
    }

    private byte[] workbookWithCellErrors() throws Exception {
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                var out = new java.io.ByteArrayOutputStream()) {
            var sheet = book.createSheet();
            var header = sheet.createRow(0);
            for (var name : List.of("code", "비고", "flag", "units"))
                header.createCell(header.getPhysicalNumberOfCells()).setCellValue(name);
            var first = sheet.createRow(1);
            first.createCell(0).setCellValue(1);
            first.createCell(1).setCellValue("#N/A");
            first.createCell(2).setCellValue(false);
            first.createCell(3).setCellValue(12);
            var second = sheet.createRow(2);
            second.createCell(0).setCellValue(2);
            second.createCell(1).setCellErrorValue(org.apache.poi.ss.usermodel.FormulaError.NA);
            second.createCell(2).setCellErrorValue(org.apache.poi.ss.usermodel.FormulaError.REF);
            second.createCell(3).setCellFormula("1/0");
            book.getCreationHelper().createFormulaEvaluator().evaluateAll();
            book.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void workbookRejectsLossyConversionsAndOverlongValuesAsOneUpload() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE sheet_bounds (code VARCHAR(3) PRIMARY KEY, units INT)");
        byte[] file;
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                var out = new java.io.ByteArrayOutputStream()) {
            var sheet = book.createSheet();
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("code");
            header.createCell(1).setCellValue("units");
            var valid = sheet.createRow(1);
            valid.createCell(0).setCellValue(12);
            valid.createCell(1).setCellValue("10.00");
            var invalid = sheet.createRow(2);
            invalid.createCell(0).setCellValue(1234);
            invalid.createCell(1).setCellValue("3.25");
            book.write(out);
            file = out.toByteArray();
        }
        var preview = uploadExcel(admin, id, "/preview?version=1", file, 200);
        var errors = preview.get("errors");
        assertEquals(2, errors.size(), errors.toString());
        assertEquals(3, errors.at("/0/row").asInt());
        assertEquals("code", errors.at("/0/column").asString());
        assertEquals(3, errors.at("/1/row").asInt());
        assertEquals("units", errors.at("/1/column").asString());
        var failure = uploadExcel(admin, id, "?version=1&requestId=" + UUID.randomUUID(), file, 400);
        assertEquals(errors, failure.get("errors"));
        assertTrue(admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows").isEmpty());
    }

    @Test
    void workbookRejectsAmbiguousCommentsAndDuplicateTargetsBeforeInsert() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("""
                CREATE TABLE sheet_ambiguous (
                    code VARCHAR(12) PRIMARY KEY COMMENT '품목 번호',
                    first_note VARCHAR(30) COMMENT '비고',
                    other_note VARCHAR(30) COMMENT '비고'
                )
                """);
        for (String name : List.of("비고", "품목 번호")) {
            try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                    var out = new java.io.ByteArrayOutputStream()) {
                var sheet = book.createSheet();
                var header = sheet.createRow(0);
                header.createCell(0).setCellValue("code");
                header.createCell(1).setCellValue(name);
                var row = sheet.createRow(1);
                row.createCell(0).setCellValue("001");
                row.createCell(1).setCellValue("002");
                book.write(out);
                var file = out.toByteArray();
                var preview = uploadExcel(admin, id, "/preview?version=1", file, 200);
                assertEquals(1, preview.at("/errors/0/row").asInt());
                assertEquals(name, preview.at("/errors/0/header").asString());
                var failure = uploadExcel(admin, id, "?version=1&requestId=" + UUID.randomUUID(), file, 400);
                assertEquals(preview.get("errors"), failure.get("errors"));
                assertTrue(admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows").isEmpty());
            }
        }
    }

    @Test
    void workbookDistinguishesMissingResultsFromSavedFormulaErrors() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE sheet_invalid(code varchar(12) PRIMARY KEY, amount decimal(10,2))");
        for (String formula : List.of("B2*2", "B2/0")) {
            try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                    var out = new java.io.ByteArrayOutputStream()) {
                var sheet = book.createSheet();
                var header = sheet.createRow(0);
                header.createCell(0).setCellValue("code");
                header.createCell(1).setCellValue("amount");
                var first = sheet.createRow(1);
                first.createCell(0).setCellValue("valid");
                first.createCell(1).setCellValue(10);
                var second = sheet.createRow(2);
                second.createCell(0).setCellValue("formula");
                second.createCell(1).setCellFormula(formula);
                if (formula.equals("B2/0")) book.getCreationHelper().createFormulaEvaluator().evaluateAll();
                book.write(out);
                byte[] file = out.toByteArray();
                var preview = uploadExcel(admin, id, "/preview?version=1", file, 200);
                String apply = "?version=1&requestId=" + UUID.randomUUID();
                if (formula.equals("B2*2")) {
                    assertEquals(3, preview.at("/errors/0/row").asInt());
                    assertEquals("amount", preview.at("/errors/0/column").asString());
                    assertTrue(preview.at("/errors/0/reason").asString().contains("저장된 계산 결과"));
                    var failure = uploadExcel(admin, id, apply, file, 400);
                    assertEquals(preview.get("errors"), failure.get("errors"));
                    assertTrue(admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows").isEmpty());
                } else {
                    assertTrue(preview.get("errors").isEmpty());
                    assertEquals(3, preview.at("/nullConversions/0/row").asInt());
                    assertEquals("amount", preview.at("/nullConversions/0/column").asString());
                    assertEquals("#DIV/0!", preview.at("/nullConversions/0/original").asString());
                    assertEquals(2, uploadExcel(admin, id, apply, file, 200).get("count").asInt());
                    var rows = admin.api("GET", "/tables/" + id + "/rows", null, 200).get("rows");
                    assertEquals(2, rows.size());
                    for (var row : rows) {
                        var amount = row.at("/values/amount");
                        if (row.at("/values/code").asString().equals("formula")) assertTrue(amount.isNull());
                        else assertEquals("10.00", amount.asString());
                    }
                }
            }
        }
    }

    @Test
    void workbookImportIsAtomicAndIdempotent() throws Exception {
        var admin = new Browser("admin", "admin");
        long id = admin.create("CREATE TABLE sheet_fixture(code varchar(64) PRIMARY KEY)");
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
}
