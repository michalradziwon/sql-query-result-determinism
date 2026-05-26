package com.example.sqldeterminism.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Type-safe {@code SET} helper with reset-on-close semantics. Use in a
 * try-with-resources block so any GUCs set during a scenario do not leak.
 */
public final class GucOverrides implements AutoCloseable {

    private final Connection connection;
    private boolean dirty;

    private GucOverrides(Connection connection) {
        this.connection = connection;
    }

    public static GucOverrides on(Connection connection) {
        return new GucOverrides(connection);
    }

    public GucOverrides set(String name, String value) throws SQLException {
        try (Statement s = connection.createStatement()) {
            s.execute("SET " + name + " = " + quote(value));
        }
        dirty = true;
        return this;
    }

    public GucOverrides setInt(String name, int value) throws SQLException {
        try (Statement s = connection.createStatement()) {
            s.execute("SET " + name + " = " + value);
        }
        dirty = true;
        return this;
    }

    private static String quote(String v) {
        if (v.equalsIgnoreCase("on") || v.equalsIgnoreCase("off")
                || v.matches("-?\\d+(\\.\\d+)?")) {
            return v;
        }
        return "'" + v.replace("'", "''") + "'";
    }

    @Override
    public void close() throws SQLException {
        if (!dirty) return;
        try (Statement s = connection.createStatement()) {
            s.execute("RESET ALL");
        }
    }
}
