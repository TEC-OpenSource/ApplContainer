package dev.applcontainer.database;

import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.schema.TableDefinition;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

public interface Dialect {
    String schema();

    default boolean mysql() {
        return false;
    }

    default boolean objectsByDba() {
        return false;
    }

    default boolean wasManaged() {
        return false;
    }

    default String exact(String column) {
        return column + " COLLATE \"C\" = ?";
    }

    String catalog(Connection connection) throws SQLException;

    String quote(String identifier);

    String literal(String value);

    String table(String name);

    String rows(String name);

    void readOnly(Connection c, int seconds) throws SQLException;

    String page();

    String lock();

    String undoStamp(TableInfo.Column key);

    String returning();

    String type(TableDefinition.DataTypeDefinition type);

    default String defaultValue(TableDefinition.DataTypeDefinition type, String value) {
        return literal(value);
    }

    String create(TableDefinition table);

    void createBusinessTable(Connection connection, TableDefinition definition) throws SQLException;

    Map<String, String> constraints(Connection connection, String name)
            throws SQLException;

    long relation(Connection connection, String name) throws SQLException;

    Map<String, Long> relations(JdbcClient sql, List<String> tables);

    void lockRegistration(Connection connection, String name) throws SQLException;

    long register(Connection connection, String name, long relation) throws SQLException;

    void verifyAccess(Connection connection, String name, Stores.Store crud, Stores.Store reader) throws SQLException;
}
