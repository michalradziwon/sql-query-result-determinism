package com.example.sqldeterminism.oracle.support;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Random;

/** Seeded deterministic test data for Oracle scenarios. */
public final class OracleDataGenerator {
    private OracleDataGenerator() {}

    /** Heap table: NUMBER PK + NUMBER v + VARCHAR2(payloadBytes) payload. */
    public static void createHeapTable(Connection c, String name, int payloadBytes, int pctfree) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TABLE " + name + " ("
                    + "id NUMBER PRIMARY KEY, "
                    + "v NUMBER, "
                    + "payload VARCHAR2(" + payloadBytes + ")"
                    + ") PCTFREE " + pctfree);
        }
    }

    /** Index-Organized Table with NUMBER PK + NUMBER v + VARCHAR2 payload. */
    public static void createIotTable(Connection c, String name, int payloadBytes) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TABLE " + name + " ("
                    + "id NUMBER, "
                    + "v NUMBER, "
                    + "payload VARCHAR2(" + payloadBytes + "), "
                    + "CONSTRAINT pk_" + name + " PRIMARY KEY(id)"
                    + ") ORGANIZATION INDEX");
        }
    }

    /** Insert n rows with deterministic seeded random v. id = 1..n. */
    public static void insertConventional(Connection c, String name, int n, int vBuckets, long seed) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO " + name + " (id, v, payload) VALUES (?, ?, ?)")) {
            Random r = new Random(seed);
            for (int i = 1; i <= n; i++) {
                ps.setInt(1, i);
                ps.setInt(2, r.nextInt(vBuckets));
                ps.setString(3, "p" + i);
                ps.addBatch();
                if (i % 1000 == 0) ps.executeBatch();
            }
            ps.executeBatch();
        }
    }

    /** GATHER_TABLE_STATS with 100% sample, no histograms. */
    public static void analyze(Connection c, String name) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("BEGIN DBMS_STATS.GATHER_TABLE_STATS("
                    + "ownname => USER, "
                    + "tabname => '" + name.toUpperCase() + "', "
                    + "estimate_percent => 100, "
                    + "method_opt => 'FOR ALL COLUMNS SIZE 1'); END;");
        }
    }

    /** Wipe statistics so the optimizer falls back to dynamic sampling. */
    public static void clearStats(Connection c, String name) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("BEGIN DBMS_STATS.DELETE_TABLE_STATS("
                    + "ownname => USER, "
                    + "tabname => '" + name.toUpperCase() + "'); END;");
        }
    }
}
