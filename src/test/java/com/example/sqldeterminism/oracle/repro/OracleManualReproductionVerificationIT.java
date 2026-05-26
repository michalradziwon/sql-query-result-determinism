package com.example.sqldeterminism.oracle.repro;

import com.example.sqldeterminism.oracle.support.OracleContainerProfile;
import com.example.sqldeterminism.repro.ReproSqlParser;
import com.example.sqldeterminism.report.JavadocExtractor;
import com.example.sqldeterminism.report.ScenarioDoc;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * For every Oracle scenario, execute the {@code @reproduce} recipe against a
 * real Oracle Free container. Mirror of the PG verification IT but tailored
 * to Oracle: drops all user tables and sequences between scenarios (no
 * concept of throw-away schemas in this image) and additionally skips
 * recipes that contain {@code ALTER SYSTEM} because the test user lacks
 * sysdba privileges in the container.
 */
@Tag("repro")
class OracleManualReproductionVerificationIT {

    @TestFactory
    Stream<DynamicTest> verifyEveryOracleReproduce() throws Exception {
        List<ScenarioDoc> docs = new JavadocExtractor()
                .extractFromDirectory(Path.of("src/test/java/com/example/sqldeterminism/oracle/scenarios"));
        return docs.stream().map(d -> DynamicTest.dynamicTest(
                d.scenarioId() + " - " + firstLine(d.summary()),
                () -> verifyOne(d)));
    }

    private void verifyOne(ScenarioDoc d) throws Exception {
        Assumptions.assumeFalse(d.reproduce() == null || d.reproduce().isBlank(),
                "no @reproduce content");
        Assumptions.assumeFalse(ReproSqlParser.requiresMultipleSessions(d.reproduce()),
                "scenario " + d.scenarioId() + " requires multiple sqlplus sessions; skipping");
        Assumptions.assumeFalse(d.reproduce().contains("ALTER SYSTEM"),
                "scenario " + d.scenarioId() + " requires ALTER SYSTEM; skipping");
        List<String> stmts = ReproSqlParser.parse(d.reproduce());
        Assumptions.assumeFalse(stmts.isEmpty(), "no executable SQL");

        dropAllUserObjects();

        try (Connection c = OracleContainerProfile.INSTANCE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            for (String sql : stmts) {
                try {
                    s.execute(sql);
                } catch (SQLException e) {
                    // Diagnostic: include the offending SQL in the error so we can
                    // tell which statement of the @reproduce recipe actually broke.
                    String diag = "[" + d.scenarioId() + "] statement failed:\n---\n" + sql + "\n---";
                    // The @reproduce recipes are written for a fresh sqlplus session
                    // and routinely begin with DROP TABLE foo PURGE to wipe any prior
                    // state. On the very first run the table does not exist, so the
                    // DROP raises ORA-00942 ("table or view does not exist"). That is
                    // not a recipe bug - tolerate it for DROP statements only.
                    int code = e.getErrorCode();
                    boolean isDrop = sql.stripLeading().regionMatches(true, 0, "DROP ", 0, 5);
                    if (isDrop && (code == 942 || code == 4080 || code == 2289 || code == 1418)) {
                        // 942 table/view missing; 4080 trigger missing; 2289 sequence missing;
                        // 1418 specified index does not exist.
                        continue;
                    }
                    System.err.println(diag);
                    throw new SQLException(diag, e);
                }
            }
        }
    }

    /**
     * Drop every table and sequence owned by the test user. The Oracle image
     * has a single PDB and the IT scenarios all share one user, so leftover
     * objects from a prior scenario would collide with the next
     * {@code CREATE TABLE}.
     */
    private void dropAllUserObjects() throws SQLException {
        try (Connection c = OracleContainerProfile.INSTANCE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            // Tables (drop with CASCADE CONSTRAINTS PURGE to bypass recycle bin).
            List<String> tables = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("SELECT table_name FROM user_tables")) {
                while (rs.next()) tables.add(rs.getString(1));
            }
            for (String n : tables) {
                try {
                    s.execute("DROP TABLE \"" + n + "\" CASCADE CONSTRAINTS PURGE");
                } catch (SQLException ignore) {
                    // Best-effort cleanup.
                }
            }
            // Sequences.
            List<String> seqs = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("SELECT sequence_name FROM user_sequences")) {
                while (rs.next()) seqs.add(rs.getString(1));
            }
            for (String n : seqs) {
                try {
                    s.execute("DROP SEQUENCE \"" + n + "\"");
                } catch (SQLException ignore) {
                    // Best-effort.
                }
            }
        }
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }
}
