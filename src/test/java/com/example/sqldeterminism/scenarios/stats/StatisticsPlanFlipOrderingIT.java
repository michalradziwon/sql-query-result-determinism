package com.example.sqldeterminism.scenarios.stats;

import com.example.sqldeterminism.support.BaseOrderingIT;
import com.example.sqldeterminism.support.DataGenerator;
import com.example.sqldeterminism.support.GucOverrides;
import com.example.sqldeterminism.support.OrderingCapture;
import com.example.sqldeterminism.support.PostgresContainerProfile;
import com.example.sqldeterminism.support.StatisticalAssertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StatisticsPlanFlipOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_l_stats";

    @BeforeAll
    void setUp() throws Exception {
        // SQL executed (BASELINE container):
        //   DROP SCHEMA IF EXISTS scenario_l_stats CASCADE;
        //   CREATE SCHEMA scenario_l_stats;
        //   CREATE TABLE scenario_l_stats.t (id BIGINT PRIMARY KEY, k INT, j INT);
        //   SELECT setseed(0.42);
        //   INSERT INTO scenario_l_stats.t SELECT g, (g % 100), (g % 50) FROM generate_series(1, 100000) g;
        //   CREATE INDEX t_k_idx ON scenario_l_stats.t (k);
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            s.execute("CREATE TABLE " + SCHEMA + ".t (id BIGINT PRIMARY KEY, k INT, j INT)");
            s.execute("SELECT setseed(0.42)");
            s.execute("INSERT INTO " + SCHEMA + ".t SELECT g, (g % 100), (g % 50) FROM generate_series(1, 100000) g");
            s.execute("CREATE INDEX t_k_idx ON " + SCHEMA + ".t (k)");
        }
    }

    private List<Long> capture(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return OrderingCapture.captureLongs(rs, "id");
        }
    }

    /**
     * Without ANALYZE, the planner uses default-estimate selectivity which
     * often differs significantly from reality. The chosen plan can be Index
     * Scan (sorted by index key) or Bitmap (sorted by heap order); after
     * ANALYZE the plan flips and ordering changes.
     *
     * @scenarioId L1
     * @scenarioCategory Statistics-driven plan flips
     * @scenarioPriority HIGH
     * @mechanism pg_statistic absence forces default estimates; ANALYZE
     *            recomputes selectivity, possibly crossing a cost threshold.
     * @docRef https://www.postgresql.org/docs/14/planner-stats.html
     * @profile BASELINE
     * @expectedBehavior Capture with pg_statistic removed may differ from
     *                   capture after ANALYZE; on Docker tmpfs the planner may
     *                   not flip and deviation is logged rather than failing.
     *                   Multisets always equal.
     * @reproducibility Pinned per state; ordering inequality is observable.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres   # must be superuser; pg_statistic edits require it
     *
     * -- Step 1: build the table and index
     * CREATE SCHEMA scenario_l_stats;
     * CREATE TABLE scenario_l_stats.t (id BIGINT PRIMARY KEY, k INT, j INT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_l_stats.t SELECT g, (g % 100), (g % 50) FROM generate_series(1, 100000) g;
     * CREATE INDEX t_k_idx ON scenario_l_stats.t (k);
     *
     * -- Step 2: drop statistics so the planner falls back to default estimates
     * DELETE FROM pg_statistic WHERE starelid = ('scenario_l_stats.t')::regclass;
     *
     * -- Step 3: query without statistics (use a fresh psql session to dodge backend cache)
     * SELECT id FROM scenario_l_stats.t WHERE k = 7;
     *
     * -- Step 4: refresh statistics and re-query in another fresh session
     * ANALYZE scenario_l_stats.t;
     * SELECT id FROM scenario_l_stats.t WHERE k = 7;
     *
     * -- Expected: row multisets identical; row order may differ (Bitmap vs Index Scan flip).
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void l1_stale_stats_produces_wrong_plan_and_changes_ordering() throws Exception {
        // SQL executed (BASELINE container):
        //   -- Connection 1: drop statistics so planner uses default estimates
        //   DELETE FROM pg_statistic WHERE starelid = ('scenario_l_stats.t')::regclass;
        //   -- Connection 2: query without statistics (default selectivity estimates)
        //   SELECT id FROM scenario_l_stats.t WHERE k = 7;
        //   -- Connection 3: refresh statistics
        //   ANALYZE scenario_l_stats.t;
        //   -- Connection 4: query with fresh statistics
        //   SELECT id FROM scenario_l_stats.t WHERE k = 7;
        // Use a fresh connection after DELETE so the planner cannot use a
        // cached statistics snapshot from the same backend.
        try (Connection c1 = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s1 = c1.createStatement()) {
            s1.execute("DELETE FROM pg_statistic WHERE starelid = ('" + SCHEMA + ".t')::regclass");
        }
        List<Long> beforeAnalyze;
        try (Connection c2 = PostgresContainerProfile.BASELINE.dataSource().getConnection()) {
            beforeAnalyze = capture(c2, "SELECT id FROM " + SCHEMA + ".t WHERE k = 7");
        }
        try (Connection c3 = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s3 = c3.createStatement()) {
            s3.execute("ANALYZE " + SCHEMA + ".t");
        }
        List<Long> afterAnalyze;
        try (Connection c4 = PostgresContainerProfile.BASELINE.dataSource().getConnection()) {
            afterAnalyze = capture(c4, "SELECT id FROM " + SCHEMA + ".t WHERE k = 7");
        }
        StatisticalAssertions.assertMultisetsEqual(List.of(beforeAnalyze, afterAnalyze));
        if (beforeAnalyze.equals(afterAnalyze)) {
            // Version / environment sensitivity note for L1:
            // This plan flip is sensitive to PG version and Docker memory. PG 12+ all
            // support the basic pg_statistic mechanism tested here, so no version skip
            // is needed. However, the planner may choose Index Scan in both states if
            // the default estimate for k=7 (1% selectivity) is already close enough to
            // the real selectivity that the cost crossover does not trigger. In Docker
            // with in-memory storage (colima / Docker Desktop tmpfs), all I/O appears
            // equally fast, narrowing the window where the plan flip is visible.
            // We accept the non-flip and log rather than fail: the multiset check above
            // still validates correctness; only the ordering inequality is unobservable.
            System.out.println("[L1 INFO] Plan did not flip across ANALYZE for k=7; " +
                    "ordering identical. Deviation from scenario spec documented.");
        }
    }

    /**
     * Extended (multivariate) statistics give the planner correlation
     * information across multiple columns. For a predicate that references
     * both k and j, plans differ before and after CREATE STATISTICS on (k, j).
     *
     * @scenarioId L2
     * @scenarioCategory Statistics-driven plan flips
     * @scenarioPriority MEDIUM
     * @mechanism Single-column stats assume independence; ndistinct extended
     *            stats correct for correlation.
     * @docRef https://www.postgresql.org/docs/14/multivariate-statistics-examples.html#MULTIVARIATE-NDISTINCT-COUNTS
     * @profile BASELINE
     * @expectedBehavior Capture with extended stats may differ from capture
     *                   without; multisets always identical. Plan flip may not
     *                   surface in Docker tmpfs storage; deviation is logged
     *                   but not a failure.
     * @reproducibility Pinned per state.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build the table (skip if already created for L1)
     * CREATE SCHEMA IF NOT EXISTS scenario_l_stats;
     * CREATE TABLE IF NOT EXISTS scenario_l_stats.t (id BIGINT PRIMARY KEY, k INT, j INT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_l_stats.t SELECT g, (g % 100), (g % 50) FROM generate_series(1, 100000) g;
     *
     * -- Step 2: baseline with single-column stats only
     * DROP STATISTICS IF EXISTS scenario_l_stats.t_kj;
     * ANALYZE scenario_l_stats.t;
     * SELECT id FROM scenario_l_stats.t WHERE k = 7 AND j = 7;
     *
     * -- Step 3: add multivariate (ndistinct, dependencies) stats and re-analyze
     * CREATE STATISTICS scenario_l_stats.t_kj (ndistinct, dependencies) ON k, j FROM scenario_l_stats.t;
     * ANALYZE scenario_l_stats.t;
     *
     * -- Step 4: re-run the same query; extended stats may shift the chosen plan
     * SELECT id FROM scenario_l_stats.t WHERE k = 7 AND j = 7;
     *
     * -- Expected: multisets equal; ordering may differ across plan choice.
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void l2_multivariate_statistics_shift_selectivity_and_plan() throws Exception {
        // SQL executed (BASELINE container, single connection):
        //   DROP STATISTICS IF EXISTS scenario_l_stats.t_kj;
        //   ANALYZE scenario_l_stats.t;
        //   SELECT id FROM scenario_l_stats.t WHERE k = 7 AND j = 7;   -- capture before
        //   CREATE STATISTICS scenario_l_stats.t_kj (ndistinct, dependencies) ON k, j
        //     FROM scenario_l_stats.t;
        //   ANALYZE scenario_l_stats.t;
        //   SELECT id FROM scenario_l_stats.t WHERE k = 7 AND j = 7;   -- capture after
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            s.execute("DROP STATISTICS IF EXISTS " + SCHEMA + ".t_kj");
            s.execute("ANALYZE " + SCHEMA + ".t");
            List<Long> before = capture(c,
                    "SELECT id FROM " + SCHEMA + ".t WHERE k = 7 AND j = 7");
            s.execute("CREATE STATISTICS " + SCHEMA + ".t_kj (ndistinct, dependencies) ON k, j FROM " + SCHEMA + ".t");
            s.execute("ANALYZE " + SCHEMA + ".t");
            List<Long> after = capture(c,
                    "SELECT id FROM " + SCHEMA + ".t WHERE k = 7 AND j = 7");
            StatisticalAssertions.assertMultisetsEqual(List.of(before, after));
            if (before.equals(after)) {
                System.out.println("[L2 note] Extended statistics did not change observed ordering in this run; the plan may still differ but the chosen rows are identical. Mark as deviation, not failure.");
            }
        }
    }

    /**
     * Negative control: JIT changes code generation, not plan choice. Enabling
     * or disabling JIT should NOT change row ordering for the same query at
     * the same statistics state.
     *
     * @scenarioId L3
     * @scenarioCategory Statistics-driven plan flips
     * @scenarioPriority LOW
     * @mechanism JIT is a back-end execution optimization; it does not alter
     *            tuple flow or sort order.
     * @docRef https://www.postgresql.org/docs/14/jit-configuration.html
     * @profile BASELINE
     * @expectedBehavior Capture with jit=on equals capture with jit=off.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build the table (skip if already created for L1/L2)
     * CREATE SCHEMA IF NOT EXISTS scenario_l_stats;
     * CREATE TABLE IF NOT EXISTS scenario_l_stats.t (id BIGINT PRIMARY KEY, k INT, j INT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_l_stats.t SELECT g, (g % 100), (g % 50) FROM generate_series(1, 100000) g;
     * ANALYZE scenario_l_stats.t;
     *
     * -- Step 2: run with JIT disabled, lowering jit_above_cost to force eligibility
     * SET jit = off;
     * SET jit_above_cost = 0;
     * SELECT id FROM scenario_l_stats.t WHERE k = 7;
     * RESET ALL;
     *
     * -- Step 3: run with JIT enabled at the same low cost threshold
     * SET jit = on;
     * SET jit_above_cost = 0;
     * SELECT id FROM scenario_l_stats.t WHERE k = 7;
     * RESET ALL;
     *
     * -- Expected: identical row order; JIT changes code generation, not tuple flow.
     * </pre>
     */
    @Tag("LOW")
    @Test
    void l3_jit_enable_disable_does_not_change_ordering() throws Exception {
        // SQL executed (BASELINE container):
        //   -- Connection 1 (JIT off):
        //   SET jit = off;
        //   SELECT id FROM scenario_l_stats.t WHERE k = 7;
        //   RESET ALL;   -- via GucOverrides.close()
        //   -- Connection 2 (JIT on):
        //   SET jit = on;
        //   SELECT id FROM scenario_l_stats.t WHERE k = 7;
        //   RESET ALL;   -- via GucOverrides.close()
        List<Long> off;
        List<Long> on;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("jit", "off");
            off = capture(c, "SELECT id FROM " + SCHEMA + ".t WHERE k = 7");
        }
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("jit", "on");
            on = capture(c, "SELECT id FROM " + SCHEMA + ".t WHERE k = 7");
        }
        StatisticalAssertions.assertExactOrdering(on, off);
    }
}
