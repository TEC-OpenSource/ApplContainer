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
    public record Store(HikariDataSource pool, JdbcClient sql, TransactionTemplate tx) {
        Store(HikariDataSource pool) {
            this(
                    pool,
                    JdbcClient.create(pool),
                    new TransactionTemplate(new JdbcTransactionManager(pool)));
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

    private Store store(String role, String password, boolean readOnly) {
        var config = new HikariConfig();
        config.setJdbcUrl(env.getRequiredProperty("spring.flyway.url"));
        config.setUsername(role);
        config.setPassword(env.getRequiredProperty(password));
        config.setPoolName(role);
        config.setMaximumPoolSize(8);
        config.setMinimumIdle(0);
        config.setInitializationFailTimeout(-1);
        config.setReadOnly(readOnly);
        config.setConnectionInitSql("SET search_path TO pg_catalog");
        return new Store(new HikariDataSource(config));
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

    @Bean(destroyMethod = "")
    @Primary
    javax.sql.DataSource dataSource(Store meta) {
        return meta.pool();
    }
}
