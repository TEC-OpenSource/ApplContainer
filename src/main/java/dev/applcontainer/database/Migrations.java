package dev.applcontainer.database;

import dev.applcontainer.audit.EventContext;
import dev.applcontainer.audit.FailureDetail;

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

    private void failed(Throwable failure, long start) {
        var detail = FailureDetail.describe(failure, "MIGRATION", schemas.mysql() ? "MySQL" : "PostgreSQL",
                (System.nanoTime() - start) / 1_000_000);
        EventContext.logFailure(failure, detail, "MIGRATION", null, null, null);
    }

    @Override
    public void migrate(Flyway legacy) {
        long start = System.nanoTime();
        if (schemas.mysql() || schemas.single()) {
            try {
                if (schemas.mysql() && schemas.single() && bootstrapOnly(legacy)) {
                    // The DBA installs the access routines first. Version zero keeps V1 in the plan.
                    Flyway.configure()
                            .configuration(legacy.getConfiguration())
                            .baselineVersion("0")
                            .load()
                            .baseline();
                }
                legacy.migrate();
                EventContext.event("MIGRATION", "SUCCESS", 0, 0);
            } catch (RuntimeException failure) {
                failed(failure, start);
                throw failure;
            }
            return;
        }
        try (var c = legacy.getConfiguration().getDataSource().getConnection();
                var sql = c.createStatement()) {
            sql.execute("SET lock_timeout='10s'");
            sql.execute("SELECT pg_advisory_lock(204126,1)");
            try {
                String history = "\"" + schemas.physical("flyway_schema_history") + "\"";
                boolean moved = exists(c, "\"" + schemas.logs() + "\"." + history);
                if (moved && exists(c, "init_system_data." + history))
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
                                        "ALTER TABLE init_system_data." + history + " SET SCHEMA"
                                                + " {logs}"));
                        sql.execute("DROP SCHEMA init_system_data RESTRICT");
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
            failed(failure, start);
            throw new IllegalStateException("Database migration failed", failure);
        }
    }

    private boolean bootstrapOnly(Flyway flyway) {
        String sql = """
                SELECT count(*)=2 AND count(DISTINCT routine_name)=2
                    AND count(CASE WHEN routine_type='FUNCTION' AND routine_name IN ('physical_id','has_foreign_keys')
                        THEN 1 END)=2
                FROM information_schema.routines WHERE routine_schema=?
                    AND NOT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=?)
                    AND NOT EXISTS (SELECT 1 FROM information_schema.events WHERE event_schema=?)
                """;
        try (var c = flyway.getConfiguration().getDataSource().getConnection();
                var p = c.prepareStatement(sql)) {
            for (int i = 1; i <= 3; i++) p.setString(i, schemas.tables());
            try (var r = p.executeQuery()) {
                return r.next() && r.getBoolean(1);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot verify database installation", failure);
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
