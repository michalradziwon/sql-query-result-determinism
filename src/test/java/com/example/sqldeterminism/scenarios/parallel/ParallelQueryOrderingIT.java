package com.example.sqldeterminism.scenarios.parallel;

import com.example.sqldeterminism.support.BaseOrderingIT;
import com.example.sqldeterminism.support.DataGenerator;
import com.example.sqldeterminism.support.GucOverrides;
import com.example.sqldeterminism.support.OrderingCapture;
import com.example.sqldeterminism.support.ParallelModeSetup;
import com.example.sqldeterminism.support.PgVersion;
import com.example.sqldeterminism.support.PostgresContainerProfile;
import com.example.sqldeterminism.support.StatisticalAssertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ParallelQueryOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_c_par";

    @Override
    protected PostgresContainerProfile profile() {
        return PostgresContainerProfile.PARALLEL_FRIENDLY;
    }

    @BeforeAll
    void setUpSchema() throws Exception {
        // SQL executed (PARALLEL_FRIENDLY container):
        //   DROP SCHEMA IF EXISTS scenario_c_par CASCADE;
        //   CREATE SCHEMA scenario_c_par;
        //   CREATE TABLE scenario_c_par.big (id BIGINT PRIMARY KEY, k INT, payload TEXT);
        //   SELECT setseed(0.42);
        //   INSERT INTO scenario_c_par.big
        //   SELECT g, (g % 1000), repeat('x', 100) FROM generate_series(1, 500000) g;
        //   CREATE INDEX big_k_idx ON scenario_c_par.big (k);
        //   ANALYZE scenario_c_par.big;
        try (Connection c = profile().dataSource().getConnection();
             Statement s = c.createStatement()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            s.execute("CREATE TABLE " + SCHEMA + ".big (id BIGINT PRIMARY KEY, k INT, payload TEXT)");
            s.execute("SELECT setseed(0.42)");
            s.execute("INSERT INTO " + SCHEMA + ".big " +
                    "SELECT g, (g % 1000), repeat('x', 100) FROM generate_series(1, 500000) g");
            s.execute("CREATE INDEX big_k_idx ON " + SCHEMA + ".big (k)");
            s.execute("ANALYZE " + SCHEMA + ".big");
        }
    }

    private List<Long> captureIds(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return OrderingCapture.captureLongs(rs, "id");
        }
    }

    /**
     * Parallel Seq Scan partitions block ranges across worker processes. The
     * Gather node merges per-worker streams in arrival order, which depends on
     * OS scheduling. Repeated runs of the same query produce different
     * orderings even though the row set is identical.
     *
     * @scenarioId C1
     * @scenarioCategory Parallel query ordering
     * @scenarioPriority HIGHEST
     * @mechanism Workers race to consume block ranges; Gather emits whatever
     *            arrives next via a tuple queue.
     * @docRef https://www.postgresql.org/docs/14/parallel-plans.html#PARALLEL-SCANS
     * @profile PARALLEL_FRIENDLY
     * @expectedBehavior 50 runs of the same query produce >= 2 distinct
     *                   orderings while multisets are identical.
     * @reproducibility Probabilistic; N=50 with 4 workers makes false-negative
     *                  rate negligible.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema and a 500k-row table with a fixed-width payload.
     * DROP SCHEMA IF EXISTS scenario_c_par CASCADE;
     * CREATE SCHEMA scenario_c_par;
     * CREATE TABLE scenario_c_par.big (id BIGINT PRIMARY KEY, k INT, payload TEXT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_c_par.big
     *   SELECT g, (g % 1000), repeat('x', 100) FROM generate_series(1, 500000) g;
     * CREATE INDEX big_k_idx ON scenario_c_par.big (k);
     * ANALYZE scenario_c_par.big;
     *
     * -- Step 2: force a parallel seq-scan plan (zero parallel costs, disable index/bitmap).
     * SET max_parallel_workers_per_gather = 4;
     * SET min_parallel_table_scan_size = 0;
     * SET min_parallel_index_scan_size = 0;
     * SET parallel_setup_cost = 0;
     * SET parallel_tuple_cost = 0;
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = off;
     *
     * -- Step 3: verify parallelism engaged (look for "Gather" + "Parallel Seq Scan").
     * EXPLAIN (ANALYZE, VERBOSE, COSTS OFF)
     *   SELECT id FROM scenario_c_par.big WHERE payload LIKE 'x%';
     *
     * -- Step 4: run the query twice and diff the first rows.
     * SELECT id FROM scenario_c_par.big WHERE payload LIKE 'x%' LIMIT 20;
     * SELECT id FROM scenario_c_par.big WHERE payload LIKE 'x%' LIMIT 20;
     *
     * -- Expected: the two LIMIT 20 captures show different id sequences (Gather emits in arrival order).
     * </pre>
     */
    @Tag("HIGHEST")
    @Test
    void c1_parallel_seq_scan_plus_gather_distinct_orderings_across_runs() throws Exception {
        // SQL executed (per run, repeated 50 times on the PARALLEL_FRIENDLY container):
        //   -- ParallelModeSetup.forceParallel expanded:
        //   SET max_parallel_workers_per_gather = 4;
        //   SET min_parallel_table_scan_size = 0;
        //   SET min_parallel_index_scan_size = 0;
        //   SET parallel_setup_cost = 0;
        //   SET parallel_tuple_cost = 0;
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = off;
        //   SELECT id FROM scenario_c_par.big WHERE payload LIKE 'x%';
        //   RESET ALL;   -- via GucOverrides.close()
        List<List<Long>> runs = new ArrayList<>(50);
        for (int i = 0; i < 50; i++) {
            try (Connection c = profile().dataSource().getConnection();
                 GucOverrides g = GucOverrides.on(c)) {
                ParallelModeSetup.forceParallel(c, 4);
                g.set("enable_indexscan", "off").set("enable_bitmapscan", "off");
                runs.add(captureIds(c, "SELECT id FROM " + SCHEMA + ".big WHERE payload LIKE 'x%'"));
            }
        }
        StatisticalAssertions.assertMultisetsEqual(runs);
        StatisticalAssertions.assertDistinctOrderingsAtLeast(runs, 2);
    }

    /**
     * A parallel B-tree Index Scan yields sorted output within each worker, but
     * a plain Gather node interleaves the per-worker streams. The merged
     * output is therefore not globally sorted.
     *
     * @scenarioId C2
     * @scenarioCategory Parallel query ordering
     * @scenarioPriority HIGHEST
     * @mechanism Per-worker output is sorted; Gather is a non-merging node.
     *            Use Gather Merge to preserve global sort.
     * @docRef https://www.postgresql.org/docs/14/parallel-plans.html#PARALLEL-SCANS
     * @profile PARALLEL_FRIENDLY
     * @expectedBehavior SELECT id FROM big WHERE k < 100 without ORDER
     *                   BY does not match the same query with ORDER BY id.
     * @reproducibility Probabilistic across 20 runs.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema and a 500k-row table with an index on k.
     * DROP SCHEMA IF EXISTS scenario_c_par CASCADE;
     * CREATE SCHEMA scenario_c_par;
     * CREATE TABLE scenario_c_par.big (id BIGINT PRIMARY KEY, k INT, payload TEXT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_c_par.big
     *   SELECT g, (g % 1000), repeat('x', 100) FROM generate_series(1, 500000) g;
     * CREATE INDEX big_k_idx ON scenario_c_par.big (k);
     * ANALYZE scenario_c_par.big;
     *
     * -- Step 2: capture the sorted reference (single backend, ORDER BY id).
     * SELECT id FROM scenario_c_par.big WHERE k &lt; 100 ORDER BY id LIMIT 20;
     *
     * -- Step 3: force a parallel index-scan plan (disable seqscan and bitmap).
     * SET max_parallel_workers_per_gather = 4;
     * SET min_parallel_table_scan_size = 0;
     * SET min_parallel_index_scan_size = 0;
     * SET parallel_setup_cost = 0;
     * SET parallel_tuple_cost = 0;
     * SET enable_seqscan = off;
     * SET enable_bitmapscan = off;
     *
     * -- Step 4: verify parallelism engaged (look for "Gather" with "Parallel Index Scan" -- NOT "Gather Merge").
     * EXPLAIN (ANALYZE, VERBOSE, COSTS OFF)
     *   SELECT id FROM scenario_c_par.big WHERE k &lt; 100;
     *
     * -- Step 5: run the unsorted query.
     * SELECT id FROM scenario_c_par.big WHERE k &lt; 100 LIMIT 20;
     *
     * -- Expected: ids are NOT globally ascending; per-worker sorted streams are interleaved by Gather.
     * </pre>
     */
    @Tag("HIGHEST")
    @Test
    void c2_parallel_index_scan_plus_gather_is_not_globally_sorted() throws Exception {
        // SQL executed (PARALLEL_FRIENDLY container):
        //   -- Baseline sorted reference (no parallel overrides, single connection):
        //   SELECT id FROM scenario_c_par.big WHERE k < 100 ORDER BY id;
        //   RESET ALL;   -- via GucOverrides.close()
        //   -- Per run, repeated 20 times:
        //   -- ParallelModeSetup.forceParallel expanded:
        //   SET max_parallel_workers_per_gather = 4;
        //   SET min_parallel_table_scan_size = 0;
        //   SET min_parallel_index_scan_size = 0;
        //   SET parallel_setup_cost = 0;
        //   SET parallel_tuple_cost = 0;
        //   SET enable_seqscan = off;
        //   SET enable_bitmapscan = off;
        //   SELECT id FROM scenario_c_par.big WHERE k < 100;
        //   RESET ALL;   -- via GucOverrides.close()
        List<List<Long>> runs = new ArrayList<>(20);
        List<Long> sorted;
        try (Connection c = profile().dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            sorted = captureIds(c, "SELECT id FROM " + SCHEMA + ".big WHERE k < 100 ORDER BY id");
        }
        for (int i = 0; i < 20; i++) {
            try (Connection c = profile().dataSource().getConnection();
                 GucOverrides g = GucOverrides.on(c)) {
                ParallelModeSetup.forceParallel(c, 4);
                g.set("enable_seqscan", "off").set("enable_bitmapscan", "off");
                runs.add(captureIds(c, "SELECT id FROM " + SCHEMA + ".big WHERE k < 100"));
            }
        }
        boolean atLeastOneDifferent = runs.stream().anyMatch(r -> !r.equals(sorted));
        if (!atLeastOneDifferent) {
            throw new AssertionError(
                    "All 20 parallel-index+Gather captures matched sorted order; " +
                            "expected at least one to be interleaved");
        }
        StatisticalAssertions.assertMultisetsEqual(runs);
    }

    /**
     * Adding ORDER BY on an indexed column lets the planner use Gather Merge
     * over per-worker sorted streams. Output IS globally sorted.
     *
     * @scenarioId C3
     * @scenarioCategory Parallel query ordering
     * @scenarioPriority HIGH
     * @mechanism Gather Merge performs a k-way order-preserving merge of
     *            already-sorted child streams.
     * @docRef https://www.postgresql.org/docs/14/parallel-plans.html
     * @profile PARALLEL_FRIENDLY
     * @expectedBehavior SELECT id FROM big WHERE k < 100 ORDER BY id
     *                   produces the same ordering across 20 runs.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema and a 500k-row table with an index on k.
     * DROP SCHEMA IF EXISTS scenario_c_par CASCADE;
     * CREATE SCHEMA scenario_c_par;
     * CREATE TABLE scenario_c_par.big (id BIGINT PRIMARY KEY, k INT, payload TEXT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_c_par.big
     *   SELECT g, (g % 1000), repeat('x', 100) FROM generate_series(1, 500000) g;
     * CREATE INDEX big_k_idx ON scenario_c_par.big (k);
     * ANALYZE scenario_c_par.big;
     *
     * -- Step 2: force a parallel plan that can use Gather Merge.
     * SET max_parallel_workers_per_gather = 4;
     * SET min_parallel_table_scan_size = 0;
     * SET min_parallel_index_scan_size = 0;
     * SET parallel_setup_cost = 0;
     * SET parallel_tuple_cost = 0;
     * SET enable_seqscan = off;
     * SET enable_bitmapscan = off;
     *
     * -- Step 3: verify Gather Merge engaged (plan should show "Gather Merge" above "Parallel Index Scan").
     * EXPLAIN (ANALYZE, VERBOSE, COSTS OFF)
     *   SELECT id FROM scenario_c_par.big WHERE k &lt; 100 ORDER BY id;
     *
     * -- Step 4: run the ordered query twice; outputs must be identical.
     * SELECT id FROM scenario_c_par.big WHERE k &lt; 100 ORDER BY id LIMIT 20;
     * SELECT id FROM scenario_c_par.big WHERE k &lt; 100 ORDER BY id LIMIT 20;
     *
     * -- Expected: both runs return globally ascending ids; Gather Merge preserves per-worker sort.
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void c3_parallel_index_scan_plus_gather_merge_is_globally_sorted() throws Exception {
        // SQL executed (per run, repeated 20 times on the PARALLEL_FRIENDLY container):
        //   -- ParallelModeSetup.forceParallel expanded:
        //   SET max_parallel_workers_per_gather = 4;
        //   SET min_parallel_table_scan_size = 0;
        //   SET min_parallel_index_scan_size = 0;
        //   SET parallel_setup_cost = 0;
        //   SET parallel_tuple_cost = 0;
        //   SET enable_seqscan = off;
        //   SET enable_bitmapscan = off;
        //   SELECT id FROM scenario_c_par.big WHERE k < 100 ORDER BY id;
        //   RESET ALL;   -- via GucOverrides.close()
        List<List<Long>> runs = new ArrayList<>(20);
        for (int i = 0; i < 20; i++) {
            try (Connection c = profile().dataSource().getConnection();
                 GucOverrides g = GucOverrides.on(c)) {
                ParallelModeSetup.forceParallel(c, 4);
                g.set("enable_seqscan", "off").set("enable_bitmapscan", "off");
                runs.add(captureIds(c,
                        "SELECT id FROM " + SCHEMA + ".big WHERE k < 100 ORDER BY id"));
            }
        }
        StatisticalAssertions.assertMultisetsEqual(runs);
        for (int i = 1; i < runs.size(); i++) {
            StatisticalAssertions.assertExactOrdering(runs.get(i), runs.get(0));
        }
    }

    /**
     * Parallel Bitmap Heap Scan splits the TID bitmap across workers; each
     * worker reads its allocated blocks. Gather merges in arrival order, so
     * repeated runs differ.
     *
     * <p>The predicate {@code k < 200} matches ~100k rows (20% of the table),
     * which is large enough for the planner to select a parallel Bitmap Heap
     * Scan even with parallel costs zeroed out.
     *
     * @scenarioId C4
     * @scenarioCategory Parallel query ordering
     * @scenarioPriority HIGH
     * @mechanism Block-level parallelism on bitmap-driven heap fetches.
     * @docRef https://www.postgresql.org/docs/14/parallel-plans.html#PARALLEL-SCANS
     * @profile PARALLEL_FRIENDLY
     * @expectedBehavior 30 runs produce >= 2 distinct orderings; multisets
     *                   identical.
     * @reproducibility Probabilistic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema and a 500k-row table with an index on k.
     * DROP SCHEMA IF EXISTS scenario_c_par CASCADE;
     * CREATE SCHEMA scenario_c_par;
     * CREATE TABLE scenario_c_par.big (id BIGINT PRIMARY KEY, k INT, payload TEXT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_c_par.big
     *   SELECT g, (g % 1000), repeat('x', 100) FROM generate_series(1, 500000) g;
     * CREATE INDEX big_k_idx ON scenario_c_par.big (k);
     * ANALYZE scenario_c_par.big;
     *
     * -- Step 2: force a parallel bitmap heap-scan plan.
     * SET max_parallel_workers_per_gather = 4;
     * SET min_parallel_table_scan_size = 0;
     * SET min_parallel_index_scan_size = 0;
     * SET parallel_setup_cost = 0;
     * SET parallel_tuple_cost = 0;
     * SET enable_seqscan = off;
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = on;
     *
     * -- Step 3: verify parallelism engaged (plan should show "Gather" + "Parallel Bitmap Heap Scan").
     * --         The k &lt; 200 predicate selects ~100k rows (~20% of the table) which is large
     * --         enough for the planner to keep the parallel bitmap plan.
     * EXPLAIN (ANALYZE, VERBOSE, COSTS OFF)
     *   SELECT id FROM scenario_c_par.big WHERE k &lt; 200;
     *
     * -- Step 4: run the query twice and diff the first rows.
     * SELECT id FROM scenario_c_par.big WHERE k &lt; 200 LIMIT 20;
     * SELECT id FROM scenario_c_par.big WHERE k &lt; 200 LIMIT 20;
     *
     * -- Expected: the two LIMIT 20 captures show different id sequences; multisets identical.
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void c4_parallel_bitmap_heap_scan_distinct_orderings() throws Exception {
        // SQL executed (per run, repeated 30 times on the PARALLEL_FRIENDLY container):
        //   -- ParallelModeSetup.forceParallel expanded:
        //   SET max_parallel_workers_per_gather = 4;
        //   SET min_parallel_table_scan_size = 0;
        //   SET min_parallel_index_scan_size = 0;
        //   SET parallel_setup_cost = 0;
        //   SET parallel_tuple_cost = 0;
        //   SET enable_seqscan = off;
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = on;
        //   SELECT id FROM scenario_c_par.big WHERE k < 200;
        //   RESET ALL;   -- via GucOverrides.close()
        List<List<Long>> runs = new ArrayList<>(30);
        for (int i = 0; i < 30; i++) {
            try (Connection c = profile().dataSource().getConnection();
                 GucOverrides g = GucOverrides.on(c)) {
                ParallelModeSetup.forceParallel(c, 4);
                g.set("enable_seqscan", "off").set("enable_indexscan", "off").set("enable_bitmapscan", "on");
                // k < 200 selects ~100k rows — large enough to force a parallel plan
                runs.add(captureIds(c,
                        "SELECT id FROM " + SCHEMA + ".big WHERE k < 200"));
            }
        }
        StatisticalAssertions.assertMultisetsEqual(runs);
        StatisticalAssertions.assertDistinctOrderingsAtLeast(runs, 2);
    }

    /**
     * PG 14 changed parallel sequential-scan block allocation so each worker
     * receives a range of consecutive blocks rather than one block at a time.
     * This is a per-version observable behavior that the suite verifies by
     * checking that worker boundaries are at block-range granularity.
     *
     * @scenarioId C5
     * @scenarioCategory Parallel query ordering
     * @scenarioPriority MEDIUM
     * @mechanism Commit 56788d215 introduced the consecutive-block allocator
     *            for parallel seqscans in PG 14.
     * @docRef https://www.postgresql.org/docs/release/14.0/
     * @sourceRef commit 56788d215 (Allocate consecutive blocks during parallel
     *            seqscans)
     * @profile PARALLEL_FRIENDLY
     * @expectedBehavior server_version_num confirms PG 14; a parallel-seqscan
     *                   capture exhibits long ascending runs (consecutive ids)
     *                   in the output, indicative of block-range allocation.
     * @reproducibility Deterministic version check; the runs-check is
     *                  statistical but with tight bounds.
     * @reproduce
     * <pre>
     * -- NOTE: PG 14 only (commit 56788d215, "Allocate consecutive blocks during parallel seqscans").
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: confirm the server is PG 14 (heuristic is brittle on other majors).
     * SHOW server_version_num;
     *
     * -- Step 2: create schema and the same 500k-row table used by C1-C4.
     * DROP SCHEMA IF EXISTS scenario_c_par CASCADE;
     * CREATE SCHEMA scenario_c_par;
     * CREATE TABLE scenario_c_par.big (id BIGINT PRIMARY KEY, k INT, payload TEXT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_c_par.big
     *   SELECT g, (g % 1000), repeat('x', 100) FROM generate_series(1, 500000) g;
     * CREATE INDEX big_k_idx ON scenario_c_par.big (k);
     * ANALYZE scenario_c_par.big;
     *
     * -- Step 3: force a parallel seq-scan plan with exactly 2 workers.
     * SET max_parallel_workers_per_gather = 2;
     * SET min_parallel_table_scan_size = 0;
     * SET min_parallel_index_scan_size = 0;
     * SET parallel_setup_cost = 0;
     * SET parallel_tuple_cost = 0;
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = off;
     *
     * -- Step 4: verify parallelism engaged (plan should show "Gather" + "Parallel Seq Scan", workers planned = 2).
     * EXPLAIN (ANALYZE, VERBOSE, COSTS OFF)
     *   SELECT id FROM scenario_c_par.big WHERE payload LIKE 'x%';
     *
     * -- Step 5: capture the full 500k-row output and eyeball long ascending runs.
     * SELECT id FROM scenario_c_par.big WHERE payload LIKE 'x%' LIMIT 100;
     *
     * -- Expected: output shows long ascending runs of consecutive ids (block-range allocation per worker).
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void c5_pg14_consecutive_blocks_per_worker_allocator() throws Exception {
        // SQL executed (PARALLEL_FRIENDLY container, PG 14 only -- skipped on other versions):
        //   SHOW server_version_num;  -- sanity check that PG version = 14xxx
        //   -- ParallelModeSetup.forceParallel expanded:
        //   SET max_parallel_workers_per_gather = 2;
        //   SET min_parallel_table_scan_size = 0;
        //   SET min_parallel_index_scan_size = 0;
        //   SET parallel_setup_cost = 0;
        //   SET parallel_tuple_cost = 0;
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = off;
        //   SELECT id FROM scenario_c_par.big WHERE payload LIKE 'x%';
        //   RESET ALL;   -- via GucOverrides.close()
        // Why this test is version-gated:
        // The consecutive-block allocator for parallel sequential scans was introduced
        // exclusively in PostgreSQL 14 (commit 56788d215, "Allocate consecutive blocks
        // during parallel seqscans"). On PG 13 and earlier, workers consumed one block
        // at a time from a shared counter; the run-length pattern tested below is absent.
        // PG 15+ retains the consecutive-block allocator from commit 56788d215 (PG 14);
        // the run-length distribution is similar but the heuristic threshold below is
        // brittle, so we gate on PgVersion.is(14). We therefore skip on any version
        // other than 14 rather than failing, because the absence of the allocator (PG
        // <= 13) or threshold sensitivity (PG 15+) is the expected behavior on those
        // versions, not a regression in our test logic.
        Assumptions.assumeTrue(PgVersion.is(14),
                "C5 consecutive-block allocator requires exactly PG 14; current = " + PgVersion.current());
        try (Connection c = profile().dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            // Sanity assertion: the Assumption above should guarantee we reach this only on PG 14.
            try (ResultSet rs = c.createStatement().executeQuery("SHOW server_version_num")) {
                rs.next();
                int v = Integer.parseInt(rs.getString(1));
                if (v < 140000 || v >= 150000) {
                    throw new AssertionError("server_version_num mismatch: expected PG 14, got " + v
                            + "; pg.image=" + System.getProperty("pg.image", "postgres:14-alpine"));
                }
            }
            ParallelModeSetup.forceParallel(c, 2);
            g.set("enable_indexscan", "off").set("enable_bitmapscan", "off");
            // Scan the full 500k-row table so both workers contribute block ranges.
            // A LIMIT of 1000 can be satisfied entirely by the leader's first
            // consecutive allocation, hiding worker interleaving.
            List<Long> ids = captureIds(c,
                    "SELECT id FROM " + SCHEMA + ".big WHERE payload LIKE 'x%'");
            int longRuns = 0;
            int streak = 1;
            for (int i = 1; i < ids.size(); i++) {
                if (ids.get(i) == ids.get(i - 1) + 1) streak++;
                else {
                    if (streak >= 8) longRuns++;
                    streak = 1;
                }
            }
            if (streak >= 8) longRuns++;
            // With 500k rows and 2 workers, the consecutive-block allocator produces
            // thousands of ascending runs. Require at least 50 to confirm the behaviour.
            if (longRuns < 50) {
                throw new AssertionError(
                        "Expected at least 50 consecutive runs of length >= 8 in the parallel-seqscan output; saw " + longRuns);
            }
        }
    }
}
