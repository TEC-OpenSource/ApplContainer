package dev.applcontainer.database;

import dev.applcontainer.schema.TableDefinition;

import java.sql.Connection;
import java.sql.SQLException;

public interface Dialect {
    String schema();

    String catalog(Connection connection) throws SQLException;

    String quote(String identifier);

    String literal(String value);

    String table(String name);

    String rows(String name);

    void readOnly(Connection c, int seconds) throws SQLException;

    String page();

    String lock();

    String returning();

    String type(TableDefinition.DataTypeDefinition type);

    String create(TableDefinition table);

    java.util.Map<String, String> constraints(Connection connection, String name)
            throws SQLException;

    long relation(Connection connection, String name) throws SQLException;

    void lockRegistration(Connection connection, String name) throws SQLException;

    long register(Connection connection, String name, long relation) throws SQLException;

    void grant(Connection connection, String name) throws SQLException;
}
