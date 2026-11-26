package dev.applcontainer.database;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.*;

import javax.sql.DataSource;

public final class Jdbc {
    private Jdbc() {}

    public static <T> T connection(DataSource pool, ConnectionCallback<T> work) {
        return new JdbcTemplate(pool).execute(work);
    }
}
