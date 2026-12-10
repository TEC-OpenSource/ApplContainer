package dev.applcontainer.im;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import java.sql.*;

@TestConfiguration
public class DirectoryFixture {
    @Bean @Primary
    ImSource fixtureSource(Environment env) {
        return new ImSource() {
            @Override Connection open(Endpoint config, String password) throws SQLException {
                boolean saved = config.equals(new Endpoint("directory.invalid",1521,"fixture","reader"))
                        && password.equals("directory-test");
                boolean draft = config.equals(new Endpoint("draft.invalid",1522,"preview","tester"))
                        && password.equals("draft-only");
                if (!saved && !draft) throw new SQLException("test password mismatch");
                String url = env.getRequiredProperty("DB_URL");
                boolean mysql = url.startsWith("jdbc:mysql:");
                return DriverManager.getConnection(url,mysql ? "root" : "bootstrap",mysql ? "test-root" : "test-bootstrap");
            }
        };
    }
}
