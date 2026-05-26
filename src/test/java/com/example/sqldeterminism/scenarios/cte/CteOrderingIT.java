package com.example.sqldeterminism.scenarios.cte;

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
class CteOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_g_cte";

    @BeforeAll
    void setUp() throws Exception {
        // SQL executed (BASELINE container):
        //   DROP SCHEMA IF EXISTS scenario_g_cte CASCADE;
        //   CREATE SCHEMA scenario_g_cte;
        //   CREATE TABLE scenario_g_cte.t (id BIGINT PRIMARY KEY, k INT);
        //   INSERT INTO scenario_g_cte.t SELECT g, g % 100 FROM generate_series(1, 50000) g;
        //   CREATE INDEX t_k_idx ON scenario_g_cte.t (k);
        //   ANALYZE scenario_g_cte.t;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            s.execute("CREATE TABLE " + SCHEMA + ".t (id BIGINT PRIMARY KEY, k INT)");
            s.execute("INSERT INTO " + SCHEMA + ".t SELECT g, g % 100 FROM generate_series(1, 50000) g");
            s.execute("CREATE INDEX t_k_idx ON " + SCHEMA + ".t (k)");
            s.execute("ANALYZE " + SCHEMA + ".t");
        }
    }

    private List<Long> capture(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return OrderingCapture.captureLongs(rs, "id");
        }
    }

    /**
     * In PG 12+ (default in 14), a single-reference CTE is inlined into the
     * outer query, removing the optimization fence and letting the planner
     * pick the best plan for the combined query. The MATERIALIZED keyword
     * forces the old behavior (always-materialize), pinning the access path.
     * The two forms produce different orderings.
     * <p>
     * A multi-key predicate ({@code k IN (3, 4, 5)}) is used so that the
     * inlined form's Index Scan returns rows grouped by k value (all k=3 rows
     * first, then k=4, then k=5, each sub-group in TID order), while the
     * MATERIALIZED form's Seq Scan returns rows interleaved by id ascending
     * (k values alternate as the heap is walked linearly). The two orderings
     * are structurally different and will not coincide.
     *
     * @scenarioId G1
     * @scenarioCategory CTE and subquery handling
     * @scenarioPriority HIGH
     * @mechanism Inlined CTE uses Index Scan (k-grouped order); MATERIALIZED
     *            CTE forces Seq Scan into tuple store then CTE Scan walks it
     *            in heap order (id-ascending, k-interleaved). The planner
     *            cannot inline past MATERIALIZED, so it must materialize before
     *            the outer query runs.
     * @docRef https://www.postgresql.org/docs/release/12.0/
     * @profile BASELINE
     * @expectedBehavior Inlined and MATERIALIZED captures share multiset but
     *                   not order.
     * @reproducibility Pinned per form; ordering inequality is the observable.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build a 50k-row table with an indexed low-cardinality key column.
     * DROP SCHEMA IF EXISTS scenario_g_cte CASCADE;
     * CREATE SCHEMA scenario_g_cte;
     * CREATE TABLE scenario_g_cte.t (id BIGINT PRIMARY KEY, k INT);
     * INSERT INTO scenario_g_cte.t SELECT g, g % 100 FROM generate_series(1, 50000) g;
     * CREATE INDEX t_k_idx ON scenario_g_cte.t (k);
     * ANALYZE scenario_g_cte.t;
     *
     * -- Step 2: run the inlined CTE (PG 12+ default); planner picks Index Scan, output is k-grouped.
     * SET enable_seqscan = off;
     * SET enable_bitmapscan = off;
     * SET enable_indexscan = on;
     * WITH c AS (SELECT id FROM scenario_g_cte.t WHERE k IN (3, 4, 5))
     * SELECT id FROM c;
     * RESET ALL;
     *
     * -- Step 3: run the MATERIALIZED CTE; planner forces Seq Scan into tuple store, output is heap-order.
     * SET enable_seqscan = on;
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = off;
     * WITH c AS MATERIALIZED (SELECT id FROM scenario_g_cte.t WHERE k IN (3, 4, 5))
     * SELECT id FROM c;
     *
     * -- Expected: same multiset of ids but different orderings (inlined = k-grouped, materialized = id-ascending).
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void g1_cte_inlining_default_flips_plan_vs_materialized() throws Exception {
        // SQL executed (BASELINE container):
        //   -- Connection 1 (inlined CTE -- Index Scan, k-grouped output):
        //   SET enable_seqscan = off;
        //   SET enable_bitmapscan = off;
        //   SET enable_indexscan = on;
        //   WITH c AS (SELECT id FROM scenario_g_cte.t WHERE k IN (3, 4, 5))
        //   SELECT id FROM c;
        //   RESET ALL;   -- via GucOverrides.close()
        //   -- Connection 2 (MATERIALIZED CTE -- Seq Scan, heap-order output):
        //   SET enable_seqscan = on;
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = off;
        //   WITH c AS MATERIALIZED (SELECT id FROM scenario_g_cte.t WHERE k IN (3, 4, 5))
        //   SELECT id FROM c;
        //   RESET ALL;   -- via GucOverrides.close()
        List<Long> inlined;
        List<Long> materialized;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            // Inlined CTE with Index Scan: rows returned grouped by k (3s, 4s, 5s).
            g.set("enable_seqscan", "off").set("enable_bitmapscan", "off").set("enable_indexscan", "on");
            inlined = capture(c,
                    "WITH c AS (SELECT id FROM " + SCHEMA + ".t WHERE k IN (3, 4, 5)) " +
                            "SELECT id FROM c");
        }
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            // MATERIALIZED CTE with Seq Scan: tuple store filled in heap order
            // (ids ascending, k values interleaved); CTE Scan returns same order.
            g.set("enable_seqscan", "on").set("enable_indexscan", "off").set("enable_bitmapscan", "off");
            materialized = capture(c,
                    "WITH c AS MATERIALIZED (SELECT id FROM " + SCHEMA + ".t WHERE k IN (3, 4, 5)) " +
                            "SELECT id FROM c");
        }
        StatisticalAssertions.assertMultisetsEqual(List.of(inlined, materialized));
        if (inlined.equals(materialized)) {
            throw new AssertionError(
                    "CTE inlined (IndexScan, k-grouped) and MATERIALIZED (SeqScan, heap-order) " +
                            "captures matched; plan did not flip");
        }
    }

    /**
     * WITH ... AS MATERIALIZED forces a CTE Scan reading from a materialized
     * result. Repeated executions return the same materialization-order rows.
     *
     * @scenarioId G2
     * @scenarioCategory CTE and subquery handling
     * @scenarioPriority HIGH
     * @mechanism Materialized CTE is computed once into a tuple store; the
     *            CTE Scan walks it in stored order.
     * @docRef https://www.postgresql.org/docs/14/queries-with.html
     * @profile BASELINE
     * @expectedBehavior Same MATERIALIZED CTE query returns byte-identical
     *                   captures across 3 runs.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build a 50k-row table with an indexed low-cardinality key column.
     * DROP SCHEMA IF EXISTS scenario_g_cte CASCADE;
     * CREATE SCHEMA scenario_g_cte;
     * CREATE TABLE scenario_g_cte.t (id BIGINT PRIMARY KEY, k INT);
     * INSERT INTO scenario_g_cte.t SELECT g, g % 100 FROM generate_series(1, 50000) g;
     * CREATE INDEX t_k_idx ON scenario_g_cte.t (k);
     * ANALYZE scenario_g_cte.t;
     *
     * -- Step 2: disable synchronize_seqscans so seqscan always starts at block 0.
     * SET synchronize_seqscans = off;
     *
     * -- Step 3: run the MATERIALIZED CTE three times; captures must be byte-identical.
     * WITH c AS MATERIALIZED (SELECT id FROM scenario_g_cte.t WHERE k = 7) SELECT id FROM c;
     * WITH c AS MATERIALIZED (SELECT id FROM scenario_g_cte.t WHERE k = 7) SELECT id FROM c;
     * WITH c AS MATERIALIZED (SELECT id FROM scenario_g_cte.t WHERE k = 7) SELECT id FROM c;
     *
     * -- Expected: all three captures return the same id sequence in the same order.
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void g2_with_materialized_forces_stable_cte_scan_order() throws Exception {
        // SQL executed (per run, repeated 3 times on the BASELINE container):
        //   SET synchronize_seqscans = off;
        //   WITH c AS MATERIALIZED (SELECT id FROM scenario_g_cte.t WHERE k = 7)
        //   SELECT id FROM c;
        //   RESET ALL;   -- via GucOverrides.close()
        java.util.ArrayList<List<Long>> runs = new java.util.ArrayList<>(3);
        for (int i = 0; i < 3; i++) {
            try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
                 GucOverrides g = GucOverrides.on(c)) {
                g.set("synchronize_seqscans", "off");
                runs.add(capture(c,
                        "WITH c AS MATERIALIZED (SELECT id FROM " + SCHEMA + ".t WHERE k = 7) " +
                                "SELECT id FROM c"));
            }
        }
        StatisticalAssertions.assertExactOrdering(runs.get(1), runs.get(0));
        StatisticalAssertions.assertExactOrdering(runs.get(2), runs.get(0));
    }
}
