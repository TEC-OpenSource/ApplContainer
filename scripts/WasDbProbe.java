import org.springframework.boot.loader.launch.Archive;
import org.springframework.boot.loader.net.protocol.Handlers;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.Base64;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/** Standalone login check using the JDBC drivers in the installed WAS. */
public class WasDbProbe {
    private static String field(BufferedReader input) throws Exception {
        return new String(Base64.getDecoder().decode(input.readLine()), StandardCharsets.UTF_8);
    }

    private static void checkUrl(String url, String engine) {
        String scheme = engine.equals("postgres") ? "postgresql" : "mysql";
        if (!url.startsWith("jdbc:" + scheme + "://")) throw new IllegalArgumentException();
        URI uri = URI.create(url.substring(5));
        String authority = uri.getAuthority();
        if (authority == null || authority.isBlank() || authority.contains("@") || authority.contains("="))
            throw new IllegalArgumentException();
        // URL credentials can override the candidate passed to Driver.connect.
        if (uri.getRawQuery() != null) {
            for (String option : uri.getRawQuery().split("&")) {
                String name = URLDecoder.decode(option.split("=", 2)[0], StandardCharsets.UTF_8);
                if (Set.of("user", "username", "password", "password1", "password2", "password3")
                        .contains(name.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException();
            }
        }
    }

    private static String endpoint(String encryptedUrl) throws Exception {
        String override = System.getProperty("spring.flyway.url", System.getenv("SPRING_FLYWAY_URL"));
        if (override != null) return override;
        if (!encryptedUrl.isEmpty()) return encryptedUrl;
        Path site = Path.of("/etc/appl-db/application.properties");
        if (Files.isRegularFile(site)) {
            var settings = new Properties();
            try (var reader = Files.newBufferedReader(site)) {
                settings.load(reader);
            }
            String url = settings.getProperty("spring.flyway.url");
            if (url != null && !url.equals("${DB_URL}")) return url;
        }
        return System.getenv("DB_URL");
    }

    public static void main(String[] args) {
        try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII))) {
            String url = endpoint(field(input));
            String engine = args[0];
            checkUrl(url, engine);
            var properties = new Properties();
            properties.setProperty("user", field(input));
            properties.setProperty("password", field(input));
            Handlers.register();
            try (var archive = Archive.create(new File("/opt/application/app.jar"));
                    var loader = new URLClassLoader(archive.getClassPathUrls(entry ->
                            entry.name().startsWith("BOOT-INF/lib/") && entry.name().endsWith(".jar"))
                            .toArray(URL[]::new))) {
                Thread.currentThread().setContextClassLoader(loader);
                String name = engine.equals("postgres") ? "org.postgresql.Driver" : "com.mysql.cj.jdbc.Driver";
                var driver = (Driver) loader.loadClass(name).getConstructor().newInstance();
                try (var connection = driver.connect(url, properties)) {
                    connection.setReadOnly(true);
                    try (var query = connection.createStatement()) {
                        query.setQueryTimeout(5);
                        try (var result = query.executeQuery("SELECT 1")) {
                            if (!result.next() || result.getInt(1) != 1) throw new SQLException();
                        }
                    }
                }
            }
        } catch (SQLException failure) {
            System.exit(failure.getSQLState() != null && failure.getSQLState().startsWith("28") ? 21 : 22);
        } catch (Exception failure) {
            System.exit(23);
        }
    }
}
