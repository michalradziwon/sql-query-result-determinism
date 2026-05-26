package com.example.sqldeterminism.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Deterministic data generation helpers. Every method that uses {@code random()}
 * issues {@code SELECT setseed(...)} first so the generated data is byte-identical
 * across runs.
 *
 * <p>SQL emitted by each method:
 *
 * <p>{@link #recreateSchema(Connection, String)}:
 * <pre>
 *   DROP SCHEMA IF EXISTS &lt;schema&gt; CASCADE;
 *   CREATE SCHEMA &lt;schema&gt;;
 * </pre>
 *
 * <p>{@link #createSimpleNumericTable(Connection, String, int, double)}:
 * <pre>
 *   DROP TABLE IF EXISTS &lt;qualifiedTable&gt;;
 *   CREATE TABLE &lt;qualifiedTable&gt; (
 *     id BIGINT PRIMARY KEY, grp INT NOT NULL, payload TEXT NOT NULL
 *   ) WITH (fillfactor = 100);
 *   SELECT setseed(&lt;seed&gt;);
 *   INSERT INTO &lt;qualifiedTable&gt; (id, grp, payload)
 *   SELECT g, (g * 13) % 1000, repeat(chr(65 + ((g * 7) % 26)), 40)
 *   FROM generate_series(1, &lt;rowCount&gt;) g;
 *   ANALYZE &lt;qualifiedTable&gt;;
 * </pre>
 *
 * <p>{@link #createWidePayloadTable(Connection, String, int, int, double)}:
 * <pre>
 *   DROP TABLE IF EXISTS &lt;qualifiedTable&gt;;
 *   CREATE TABLE &lt;qualifiedTable&gt; (
 *     id BIGINT PRIMARY KEY, payload TEXT NOT NULL
 *   ) WITH (fillfactor = 100);
 *   SELECT setseed(&lt;seed&gt;);
 *   INSERT INTO &lt;qualifiedTable&gt; (id, payload)
 *   SELECT g, repeat('x', &lt;payloadBytes&gt;) FROM generate_series(1, &lt;rowCount&gt;) g;
 *   ANALYZE &lt;qualifiedTable&gt;;
 * </pre>
 */
public final class DataGenerator {

    private DataGenerator() {}

    /**
     * Create a table with columns {@code (id BIGINT PRIMARY KEY, grp INT, payload TEXT)}
     * and insert {@code rowCount} rows of seeded data. Payload is fixed-width so
     * row sizes are predictable for the synchronize_seqscans NBuffers/4 threshold.
     */
    public static void createSimpleNumericTable(Connection c, String qualifiedTable,
                                                int rowCount, double seed) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS " + qualifiedTable);
            s.execute(
                    "CREATE TABLE " + qualifiedTable + " (" +
                            "  id BIGINT PRIMARY KEY, " +
                            "  grp INT NOT NULL, " +
                            "  payload TEXT NOT NULL" +
                            ") WITH (fillfactor = 100)");
            s.execute("SELECT setseed(" + seed + ")");
            s.execute(
                    "INSERT INTO " + qualifiedTable + " (id, grp, payload) " +
                            "SELECT g, (g * 13) % 1000, repeat(chr(65 + ((g * 7) % 26)), 40) " +
                            "FROM generate_series(1, " + rowCount + ") g");
            s.execute("ANALYZE " + qualifiedTable);
        }
    }

    /**
     * Create a wide table (much larger payload) to push past NBuffers/4 with
     * fewer rows. Useful for scenarios that need a big-table trigger without
     * a million-row INSERT.
     */
    public static void createWidePayloadTable(Connection c, String qualifiedTable,
                                              int rowCount, int payloadBytes, double seed) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS " + qualifiedTable);
            s.execute(
                    "CREATE TABLE " + qualifiedTable + " (" +
                            "  id BIGINT PRIMARY KEY, " +
                            "  payload TEXT NOT NULL" +
                            ") WITH (fillfactor = 100)");
            s.execute("SELECT setseed(" + seed + ")");
            s.execute(
                    "INSERT INTO " + qualifiedTable + " (id, payload) " +
                            "SELECT g, repeat('x', " + payloadBytes + ") " +
                            "FROM generate_series(1, " + rowCount + ") g");
            s.execute("ANALYZE " + qualifiedTable);
        }
    }

    /** Drop and recreate a schema used by one scenario class. */
    public static void recreateSchema(Connection c, String schema) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            s.execute("CREATE SCHEMA " + schema);
        }
    }
}
