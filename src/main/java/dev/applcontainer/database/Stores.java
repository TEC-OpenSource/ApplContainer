package dev.applcontainer.database;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.Map;

@Configuration
public class Stores {
    public static final class MissingInitialData extends org.springframework.dao.EmptyResultDataAccessException {
        public MissingInitialData() {
            super(1);
        }
    }

    public record Store(
            HikariDataSource pool, JdbcClient sql, TransactionTemplate tx, SchemaNames names) {
        Store(HikariDataSource pool, SchemaNames names) {
            this(
                    pool,
                    JdbcClient.create(pool),
                    new TransactionTemplate(new JdbcTransactionManager(pool)),
                    names);
        }

        public JdbcClient.StatementSpec statement(String template) {
            return sql.sql(names.sql(template));
        }

        public <T> T transaction(ConnectionCallback<T> work) {
            return tx.execute(status -> Jdbc.connection(pool, work));
        }

        public void close() {
            pool.close();
        }
    }

    private final Environment env;

    public Stores(Environment env) {
        this.env = env;
    }

    private String credential(String key) {
        if (!env.getProperty("APPL_ENCRYPTED", Boolean.class, false))
            return env.getRequiredProperty(key);
        // Keep literal password characters, including Spring placeholder syntax.
        try {
            return java.nio.file.Files.readString(java.nio.file.Path.of("/run/appl-private/config", key));
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Cannot read WAS credential " + key, failure);
        }
    }

    @Bean
    SchemaNames schemas() {
        var names = new HashMap<>(Binder.get(env)
                .bind("appl.db.names", Bindable.mapOf(String.class, String.class))
                .orElse(Map.of()));
        names.putIfAbsent("policy_data", env.getProperty("DB_POLICY_SCHEMA", "policy_data"));
        String url = env.getRequiredProperty("spring.flyway.url");
        boolean mysql = url.startsWith("jdbc:mysql:");
        if (!mysql && !url.startsWith("jdbc:postgresql:"))
            throw new IllegalArgumentException("Expected a MySQL or PostgreSQL JDBC URL");
        String engine = env.getProperty("appl.db.engine", mysql ? "mysql" : "postgres");
        if (!engine.equals(mysql ? "mysql" : "postgres"))
            throw new IllegalArgumentException("Database configuration and JDBC driver do not match");
        return new SchemaNames(
                names.getOrDefault("table_data", env.getProperty("DB_TABLE_SCHEMA", "table_data")),
                names.getOrDefault("hr_data", env.getProperty("DB_USER_SCHEMA", "hr_data")),
                names.getOrDefault("log_data", env.getProperty("DB_LOG_SCHEMA", "log_data")),
                mysql, names);
    }

    @Bean
    org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer migrationSchemas(
            SchemaNames names) {
        return config -> {
            config.placeholders(names.placeholders()).table(names.physical("flyway_schema_history"));
            if (names.mysql() || names.single())
                config.schemas(names.logs()).defaultSchema(names.logs());
            String location = env.getProperty("appl.db.migrations");
            if (location != null) config.locations(location);
            else if (names.mysql()) config.locations("classpath:db/migration/mysql");
        };
    }

    @Bean
    Dialect dialect(SchemaNames names, Store ddl) {
        boolean was = !env.getProperty("appl.db.use-triggers", Boolean.class, true);
        boolean external = env.getProperty("appl.db.existing", Boolean.class, false);
        if (was && (!external || !names.mysql() || !names.single() || objectsByDba()
                || env.getProperty("spring.flyway.enabled", Boolean.class, true)))
            throw new IllegalArgumentException("DB_USE_TRIGGERS=false requires a single MySQL Application schema");
        if (objectsByDba() && (!names.mysql() || !names.single()
                || !env.getProperty("appl.db.existing", Boolean.class, false)
                || env.getProperty("spring.flyway.enabled", Boolean.class, true)))
            throw new IllegalArgumentException("DBA-managed objects require an existing single MySQL schema");
        if (!names.mysql()) return new Postgres(names);
        if (external && names.single()) return Mysql.external(ddl, objectsByDba(), was);
        return new Mysql(names);
    }

    private boolean objectsByDba() {
        return env.getProperty("appl.db.objects-by-dba", Boolean.class, false);
    }

    private Store store(String role, String password, boolean readOnly) {
        var config = new HikariConfig();
        config.setJdbcUrl(env.getRequiredProperty("spring.flyway.url"));
        String key = password.replace("PASSWORD", "USER");
        config.setUsername(env.getProperty("APPL_ENCRYPTED", Boolean.class, false)
                ? credential(key)
                : env.getProperty(key, schemas().names().getOrDefault(role, role)));
        config.setPassword(credential(password));
        config.setPoolName(role);
        config.setMaximumPoolSize(env.getProperty("DB_POOL_SIZE", Integer.class, 8));
        config.setConnectionTimeout(
                env.getProperty("DB_CONNECTION_TIMEOUT_MS", Long.class, 10000L));
        config.setMinimumIdle(0);
        config.setInitializationFailTimeout(-1);
        config.setReadOnly(readOnly);
        if (schemas().mysql()) {
            config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
            // Connector/J reads the escape mode at connect time and can add STRICT_TRANS_TABLES
            // afterwards. Keep its string binding and the final session mode in sync.
            String mode = "sql_mode='STRICT_ALL_TABLES,NO_BACKSLASH_ESCAPES,ANSI_QUOTES,ONLY_FULL_GROUP_BY'";
            config.addDataSourceProperty("sessionVariables", mode);
            config.setConnectionInitSql(
                    "SET SESSION " + mode
                            + ", time_zone='+00:00', innodb_lock_wait_timeout=5, lock_wait_timeout=5,"
                            + " information_schema_stats_expiry=0");
        } else {
            // A managed table can change shape between SELECT * or RETURNING * calls.
            // Keep parameter binding, but don't reuse named PostgreSQL plans across DDL.
            if (role.equals("crud_user") || role.equals("query_user"))
                config.addDataSourceProperty("prepareThreshold", "0");
            config.setConnectionInitSql("SET search_path TO pg_catalog; SET lock_timeout TO '5s'");
        }
        return new Store(new HikariDataSource(config), schemas());
    }

    @Bean(destroyMethod = "close")
    Store app() {
        return store("app_user", "APP_PASSWORD", false);
    }

    @Bean(destroyMethod = "close")
    Store crud() {
        return store("crud_user", "CRUD_PASSWORD", false);
    }

    @Bean(destroyMethod = "close")
    Store reader() {
        return store("query_user", "QUERY_PASSWORD", true);
    }

    @Bean(destroyMethod = "close")
    Store ddl() {
        return store("ddl_user", "DDL_PASSWORD", false);
    }

    @Bean
    JdbcTransactionManager policyTransactions(Store app) {
        return new JdbcTransactionManager(app.pool());
    }

    @Bean(destroyMethod = "")
    @Primary
    javax.sql.DataSource dataSource(Store app) {
        return app.pool();
    }
}
