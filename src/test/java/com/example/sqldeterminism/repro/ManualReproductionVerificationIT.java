package com.example.sqldeterminism.repro;

import com.example.sqldeterminism.report.JavadocExtractor;
import com.example.sqldeterminism.report.ScenarioDoc;
import com.example.sqldeterminism.support.PgVersion;
import com.example.sqldeterminism.support.PostgresContainerProfile;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.Map;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * For every PG scenario, execute the {@code @reproduce} recipe end-to-end
 * against a real Postgres container. Asserts the recipe is syntactically and
 * semantically valid SQL by replaying it; does not check the row-ordering
 * property (the regular IT classes already do that).
 *
 * <p>Each scenario is one {@link DynamicTest}. Scenarios that require
 * multiple psql sessions are skipped via {@link Assumptions#assumeFalse}
 * because the recipe cannot be replayed on a single JDBC connection.
 *
 * <p>State from one scenario does not bleed into the next: before every run
 * we drop all non-system schemas, restoring the database to a clean slate.
 */
@Tag("repro")
class ManualReproductionVerificationIT {

    /**
     * Minimum PG major version required for a scenario whose @reproduce SQL
     * uses GUCs or syntax introduced in a specific release. Scenarios outside
     * this map run on every supported PG major version.
     *
     * Mirrors the version gates the production IT classes apply via
     * {@link Assumptions#assumeTrue(boolean, String)}.
     */
    private static final Map<String, Integer> MIN_PG_VERSION = Map.of(
            "M2", 13,   // hash_mem_multiplier GUC, commit b0ab9fb
            "D1", 13    // HashAgg disk-spill change, commit 1f39bce
    );

    /** Scenarios that target one specific PG major version only. */
    private static final Map<String, Integer> EXACT_PG_VERSION = Map.of(
            "C5", 14    // consecutive-blocks parallel seqscan allocator, commit 56788d215
    );

    @TestFactory
    Stream<DynamicTest> verifyEveryPgReproduce() throws Exception {
        List<ScenarioDoc> pgDocs = new JavadocExtractor()
                .extractFromDirectory(Path.of("src/test/java/com/example/sqldeterminism/scenarios"));
        return pgDocs.stream().map(d -> DynamicTest.dynamicTest(
                d.scenarioId() + " - " + firstLine(d.summary()),
                () -> verifyOne(d)));
    }

    private void verifyOne(ScenarioDoc d) throws Exception {
        Assumptions.assumeFalse(d.reproduce() == null || d.reproduce().isBlank(),
                "no @reproduce content");
        Assumptions.assumeFalse(ReproSqlParser.requiresMultipleSessions(d.reproduce()),
                "scenario " + d.scenarioId() + " requires multiple psql sessions; skipping");
        // Version-gating: skip scenarios whose @reproduce SQL relies on PG features
        // not available in the currently-running PG major version. Mirrors the
        // assumeTrue gates the production IT methods apply.
        int currentPgMajor = PgVersion.current();
        Integer minPg = MIN_PG_VERSION.get(d.scenarioId());
        if (minPg != null) {
            Assumptions.assumeTrue(currentPgMajor >= minPg,
                    d.scenarioId() + " requires PG " + minPg + "+; running on PG " + currentPgMajor);
        }
        Integer exactPg = EXACT_PG_VERSION.get(d.scenarioId());
        if (exactPg != null) {
            Assumptions.assumeTrue(currentPgMajor == exactPg,
                    d.scenarioId() + " applies to PG " + exactPg + " only; running on PG " + currentPgMajor);
        }
        List<String> stmts = ReproSqlParser.parse(d.reproduce());
        Assumptions.assumeFalse(stmts.isEmpty(), "no executable SQL");

        cleanAllNonSystemSchemas();

        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            for (String sql : stmts) {
                s.execute(sql);
            }
        }
    }

    /**
     * Drop every schema that is not part of the PG system catalog set. The
     * regular IT scenarios share the BASELINE container; if a previous scenario
     * left a schema behind, the next scenario's {@code CREATE SCHEMA} would
     * fail. We do this before each scenario rather than after so the very
     * first run still gets a clean slate.
     */
    private void cleanAllNonSystemSchemas() throws SQLException {
        List<String> schemas = new ArrayList<>();
        String q = "SELECT nspname FROM pg_namespace "
                + "WHERE nspname NOT IN ('pg_toast','pg_catalog','information_schema','public','pg_temp_1','pg_toast_temp_1') "
                + "  AND nspname NOT LIKE 'pg_temp_%' "
                + "  AND nspname NOT LIKE 'pg_toast_temp_%'";
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(q)) {
            while (rs.next()) schemas.add(rs.getString(1));
        }
        if (schemas.isEmpty()) return;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            for (String n : schemas) {
                try {
                    s.execute("DROP SCHEMA \"" + n + "\" CASCADE");
                } catch (SQLException ignore) {
                    // Best-effort cleanup; an extension-owned schema may resist.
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
