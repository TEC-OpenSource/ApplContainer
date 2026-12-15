package dev.applcontainer.database;

import dev.applcontainer.audit.EventContext;

import org.flywaydb.core.Flyway;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.stereotype.Component;

import java.sql.*;

@Component
public class Migrations implements FlywayMigrationStrategy {
    private final SchemaNames schemas;

    public Migrations(SchemaNames schemas) {
        this.schemas = schemas;
    }

    @Override
    public void migrate(Flyway legacy) {
        if (schemas.mysql()) {
            try {
                legacy.migrate();
                EventContext.event("MIGRATION", "SUCCESS", 0, 0);
            } catch (RuntimeException failure) {
                EventContext.event("MIGRATION", "FAILURE", 0, 0);
                throw failure;
            }
            return;
        }
        try (var c = legacy.getConfiguration().getDataSource().getConnection();
                var sql = c.createStatement()) {
            sql.execute("SET lock_timeout='10s'");
            sql.execute("SELECT pg_advisory_lock(204126,1)");
            try {
                String history = schemas.physical("flyway_schema_history");
                boolean moved = exists(c, schemas.logs() + "." + history);
                if (moved && exists(c, "app_meta." + history))
                    throw new IllegalStateException("Two migration histories found");
                if (moved) {
                    Flyway.configure()
                            .configuration(legacy.getConfiguration())
                            .schemas(schemas.logs())
                            .defaultSchema(schemas.logs())
                            .load()
                            .migrate();
                } else {
                    legacy.migrate();
                    c.setAutoCommit(false);
                    try {
                        sql.execute(
                                schemas.sql(
                                        "ALTER TABLE app_meta." + history + " SET SCHEMA"
                                                + " {logs}"));
                        sql.execute("DROP SCHEMA app_meta RESTRICT");
                        c.commit();
                    } catch (SQLException failure) {
                        c.rollback();
                        throw failure;
                    } finally {
                        c.setAutoCommit(true);
                    }
                }
                EventContext.event("MIGRATION", "SUCCESS", 0, 0);
            } finally {
                sql.execute("SELECT pg_advisory_unlock(204126,1)");
            }
        } catch (SQLException | RuntimeException failure) {
            EventContext.event("MIGRATION", "FAILURE", 0, 0);
            throw new IllegalStateException("Database migration failed", failure);
        }
    }

    private boolean exists(Connection c, String name) throws SQLException {
        try (var p = c.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            p.setString(1, name);
            try (var r = p.executeQuery()) {
                r.next();
                return r.getBoolean(1);
            }
        }
    }
}
