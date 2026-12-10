package dev.applcontainer.database;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
public class Stores {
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

    @Bean
    SchemaNames schemas() {
        return new SchemaNames(
                env.getProperty("DB_TABLE_SCHEMA", "table_data"),
                env.getProperty("DB_USER_SCHEMA", "hr_data"),
                env.getProperty("DB_LOG_SCHEMA", "log_data"),
                env.getRequiredProperty("spring.flyway.url").startsWith("jdbc:mysql:"));
    }

    @Bean
    org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer migrationSchemas(
            SchemaNames names) {
        return config -> {
            config.placeholders(names.placeholders());
            if (names.mysql())
                config.locations("classpath:db/migration/mysql")
                        .schemas(names.logs())
                        .defaultSchema(names.logs());
        };
    }

    @Bean
    Dialect dialect(SchemaNames names) {
        return names.mysql() ? new Mysql(names) : new Postgres(names);
    }

    private Store store(String role, String password, boolean readOnly) {
        var config = new HikariConfig();
        config.setJdbcUrl(env.getRequiredProperty("spring.flyway.url"));
        config.setUsername(env.getProperty(password.replace("PASSWORD", "USER"), role));
        config.setPassword(env.getRequiredProperty(password));
        config.setPoolName(role);
        config.setMaximumPoolSize(env.getProperty("DB_POOL_SIZE", Integer.class, 8));
        config.setConnectionTimeout(
                env.getProperty("DB_CONNECTION_TIMEOUT_MS", Long.class, 10000L));
        config.setMinimumIdle(0);
        config.setInitializationFailTimeout(-1);
        config.setReadOnly(readOnly);
        if (schemas().mysql()) {
            config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
            config.setConnectionInitSql(
                    "SET SESSION"
                        + " sql_mode='STRICT_ALL_TABLES,NO_BACKSLASH_ESCAPES,ANSI_QUOTES,ONLY_FULL_GROUP_BY',"
                        + " time_zone='+00:00', innodb_lock_wait_timeout=5, lock_wait_timeout=5,"
                        + " information_schema_stats_expiry=0");
        } else
            config.setConnectionInitSql("SET search_path TO pg_catalog; SET lock_timeout TO '5s'");
        return new Store(new HikariDataSource(config), schemas());
    }

    @Bean(destroyMethod = "close")
    Store meta() {
        return store("app_meta_user", "META_PASSWORD", false);
    }

    @Bean(destroyMethod = "close")
    Store crud() {
        return store("app_crud", "CRUD_PASSWORD", false);
    }

    @Bean(destroyMethod = "close")
    Store reader() {
        return store("app_query", "QUERY_PASSWORD", true);
    }

    @Bean(destroyMethod = "close")
    Store ddl() {
        return store("app_ddl", "DDL_PASSWORD", false);
    }

    @Bean
    JdbcTransactionManager policyTransactions(Store meta) {
        return new JdbcTransactionManager(meta.pool());
    }

    @Bean(destroyMethod = "")
    @Primary
    javax.sql.DataSource dataSource(Store meta) {
        return meta.pool();
    }
}
