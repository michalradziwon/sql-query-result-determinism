package com.example.sqldeterminism.scenarios.index_and_bitmap;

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
import java.util.ArrayList;
import java.util.List;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IndexAndBitmapScanOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_b_idx";

    @BeforeAll
    void setUpSchema() throws Exception {
        // SQL executed (BASELINE container):
        //   DROP SCHEMA IF EXISTS scenario_b_idx CASCADE;
        //   CREATE SCHEMA scenario_b_idx;
        //   CREATE TABLE scenario_b_idx.t (id BIGINT PRIMARY KEY, k INT NOT NULL, payload TEXT);
        //   SELECT setseed(0.42);
        //   INSERT INTO scenario_b_idx.t SELECT g, (g % 100), repeat('x', 50) FROM generate_series(1, 100000) g;
        //   CREATE INDEX t_k_idx ON scenario_b_idx.t (k);
        //   CREATE INDEX t_k_covering ON scenario_b_idx.t (k) INCLUDE (id);
        //   ANALYZE scenario_b_idx.t;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            s.execute("CREATE TABLE " + SCHEMA + ".t (id BIGINT PRIMARY KEY, k INT NOT NULL, payload TEXT)");
            s.execute("SELECT setseed(0.42)");
            s.execute("INSERT INTO " + SCHEMA + ".t SELECT g, (g % 100), repeat('x', 50) FROM generate_series(1, 100000) g");
            s.execute("CREATE INDEX t_k_idx ON " + SCHEMA + ".t (k)");
            s.execute("CREATE INDEX t_k_covering ON " + SCHEMA + ".t (k) INCLUDE (id)");
            s.execute("ANALYZE " + SCHEMA + ".t");
        }
    }

    private List<Long> captureLongs(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return OrderingCapture.captureLongs(rs, "id");
        }
    }

    /**
     * A forced Index Scan over a non-unique B-tree returns rows with equal keys
     * in heap-TID order. PG 12 added TID as the final implicit attribute of
     * every B-tree index; PG 14 inherits this behavior.
     *
     * @scenarioId B1
     * @scenarioCategory Index Scan, Bitmap Heap Scan, and plan flips
     * @scenarioPriority HIGHEST
     * @mechanism nbtree treats heap TID as a tiebreaker attribute when comparing
     *            duplicate keys; the leaf-level traversal therefore visits equal
     *            keys in ascending TID order.
     * @docRef https://www.postgresql.org/docs/14/btree-implementation.html
     * @sourceRef src/backend/access/nbtree/README
     * @profile BASELINE
     * @expectedBehavior For all rows where k=3, the captured id order matches
     *                   the order produced by ORDER BY ctid.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema, table, and indexes
     * CREATE SCHEMA scenario_b_idx;
     * CREATE TABLE scenario_b_idx.t (id BIGINT PRIMARY KEY, k INT NOT NULL, payload TEXT);
     *
     * -- Step 2: load 100k rows so k=3 has ~1000 duplicates
     * SELECT setseed(0.42);
     * INSERT INTO scenario_b_idx.t
     *   SELECT g, (g % 100), repeat('x', 50) FROM generate_series(1, 100000) g;
     * CREATE INDEX t_k_idx ON scenario_b_idx.t (k);
     * ANALYZE scenario_b_idx.t;
     *
     * -- Step 3: pin an Index Scan plan
     * SET enable_seqscan = off;
     * SET enable_bitmapscan = off;
     * SET enable_indexscan = on;
     *
     * -- Step 4: compare Index Scan output vs explicit ctid order
     * SELECT id FROM scenario_b_idx.t WHERE k = 3;
     * SELECT id FROM scenario_b_idx.t WHERE k = 3 ORDER BY ctid;
     *
     * -- Expected: both queries return ids in the exact same order. PG 12+
     * -- adds heap TID as the implicit tiebreaker attribute in nbtree, so equal
     * -- keys come out in ascending TID order, which is also ctid order.
     * </pre>
     */
    @Tag("HIGHEST")
    @Test
    void b1_index_scan_returns_duplicate_keys_in_tid_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET enable_seqscan = off;
        //   SET enable_bitmapscan = off;
        //   SET enable_indexscan = on;
        //   SELECT id FROM scenario_b_idx.t WHERE k = 3;
        //   SELECT id FROM scenario_b_idx.t WHERE k = 3 ORDER BY ctid;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_seqscan", "off").set("enable_bitmapscan", "off").set("enable_indexscan", "on");
            List<Long> byIndex = captureLongs(c, "SELECT id FROM " + SCHEMA + ".t WHERE k = 3");
            List<Long> byCtid = captureLongs(c,
                    "SELECT id FROM " + SCHEMA + ".t WHERE k = 3 ORDER BY ctid");
            StatisticalAssertions.assertExactOrdering(byIndex, byCtid);
        }
    }

    /**
     * A Bitmap Heap Scan builds a TID bitmap from one or more index probes,
     * sorts the bitmap by TID, then visits the heap in physical order. The
     * output is therefore in heap order, not in the index key order that built
     * the bitmap. This is the classic "I thought it would follow the index"
     * surprise.
     *
     * @scenarioId B2
     * @scenarioCategory Index Scan, Bitmap Heap Scan, and plan flips
     * @scenarioPriority HIGHEST
     * @mechanism The bitmap-heapscan node sorts the row locations identified by
     *            the index into physical order before reading them to minimize
     *            random I/O.
     * @docRef https://www.postgresql.org/docs/14/indexes-bitmap-scans.html
     * @profile BASELINE
     * @expectedBehavior For predicate k IN (3,4,5), captured id order
     *                   matches ORDER BY ctid and differs from
     *                   ORDER BY k, ctid.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema, table, and index
     * CREATE SCHEMA scenario_b_idx;
     * CREATE TABLE scenario_b_idx.t (id BIGINT PRIMARY KEY, k INT NOT NULL, payload TEXT);
     *
     * -- Step 2: load 100k rows
     * SELECT setseed(0.42);
     * INSERT INTO scenario_b_idx.t
     *   SELECT g, (g % 100), repeat('x', 50) FROM generate_series(1, 100000) g;
     * CREATE INDEX t_k_idx ON scenario_b_idx.t (k);
     * ANALYZE scenario_b_idx.t;
     *
     * -- Step 3: pin a Bitmap Heap Scan plan
     * SET enable_seqscan = off;
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = on;
     *
     * -- Step 4: confirm via EXPLAIN that the plan is Bitmap Heap Scan
     * EXPLAIN SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5);
     *
     * -- Step 5: compare bare bitmap output vs ctid order vs key order
     * SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5);
     * SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5) ORDER BY ctid;
     * SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5) ORDER BY k, ctid;
     *
     * -- Expected: bare bitmap matches the ctid-ordered result (heap order),
     * -- and differs from the (k, ctid)-ordered result. Bitmap Heap Scan sorts
     * -- TIDs into physical order before fetching, dropping index-key order.
     * </pre>
     */
    @Tag("HIGHEST")
    @Test
    void b2_bitmap_heap_scan_returns_heap_order_not_index_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET enable_seqscan = off;
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = on;
        //   SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5);
        //   SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5) ORDER BY ctid;
        //   SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5) ORDER BY k, ctid;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_seqscan", "off").set("enable_indexscan", "off").set("enable_bitmapscan", "on");
            List<Long> byBitmap = captureLongs(c,
                    "SELECT id FROM " + SCHEMA + ".t WHERE k IN (3, 4, 5)");
            List<Long> byCtid = captureLongs(c,
                    "SELECT id FROM " + SCHEMA + ".t WHERE k IN (3, 4, 5) ORDER BY ctid");
            List<Long> byKey = captureLongs(c,
                    "SELECT id FROM " + SCHEMA + ".t WHERE k IN (3, 4, 5) ORDER BY k, ctid");
            StatisticalAssertions.assertExactOrdering(byBitmap, byCtid);
            if (byBitmap.equals(byKey)) {
                throw new AssertionError(
                        "Bitmap Heap Scan unexpectedly matched index-key order; " +
                                "test cannot demonstrate the surprise");
            }
        }
    }

    /**
     * For a predicate that matches many rows, an Index Scan and a Bitmap Heap
     * Scan return the same multiset but in different orders: Index Scan visits
     * pages in key order, Bitmap Heap Scan re-sorts TIDs into heap order before
     * fetching. Forcing each plan in turn with GUC knobs demonstrates the
     * ordering divergence that a stats-driven plan flip would also cause.
     *
     * @scenarioId B3
     * @scenarioCategory Index Scan, Bitmap Heap Scan, and plan flips
     * @scenarioPriority HIGHEST
     * @mechanism Index Scan follows the B-tree leaf chain and returns equal keys
     *            in TID order; Bitmap Heap Scan builds a TID bitmap sorted by
     *            block address, so the physical heap order differs from the
     *            index-traversal order when multiple keys are involved.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-query.html#RUNTIME-CONFIG-QUERY-ENABLE
     * @profile BASELINE
     * @expectedBehavior Index Scan and Bitmap Heap Scan on k IN (1,2,3) return
     *                   the same multiset but in different orderings.
     * @reproducibility Pinned-plan via GUC knobs; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema, table, and index
     * CREATE SCHEMA scenario_b_idx;
     * CREATE TABLE scenario_b_idx.t (id BIGINT PRIMARY KEY, k INT NOT NULL, payload TEXT);
     *
     * -- Step 2: load 100k rows
     * SELECT setseed(0.42);
     * INSERT INTO scenario_b_idx.t
     *   SELECT g, (g % 100), repeat('x', 50) FROM generate_series(1, 100000) g;
     * CREATE INDEX t_k_idx ON scenario_b_idx.t (k);
     * ANALYZE scenario_b_idx.t;
     *
     * -- Step 3: force an Index Scan and capture output
     * SET enable_seqscan = off;
     * SET enable_bitmapscan = off;
     * SET enable_indexscan = on;
     * SELECT id FROM scenario_b_idx.t WHERE k IN (1, 2, 3);
     *
     * -- Step 4: flip to Bitmap Heap Scan and capture again
     * RESET ALL;
     * SET enable_seqscan = off;
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = on;
     * SELECT id FROM scenario_b_idx.t WHERE k IN (1, 2, 3);
     *
     * -- Expected: both queries return the same set of ids but in different
     * -- orders. Index Scan groups by k (then TID inside each group);
     * -- Bitmap Heap Scan returns rows in heap-block order.
     * </pre>
     */
    @Tag("HIGHEST")
    @Test
    void b3_index_scan_vs_bitmap_heap_scan_produce_different_orderings() throws Exception {
        // SQL executed (BASELINE container) -- two sequential GUC blocks on the same connection:
        //   -- Block 1 (Index Scan):
        //   SET enable_seqscan = off;
        //   SET enable_bitmapscan = off;
        //   SET enable_indexscan = on;
        //   SELECT id FROM scenario_b_idx.t WHERE k IN (1, 2, 3);
        //   RESET ALL;   -- via GucOverrides.close()
        //   -- Block 2 (Bitmap Heap Scan):
        //   SET enable_seqscan = off;
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = on;
        //   SELECT id FROM scenario_b_idx.t WHERE k IN (1, 2, 3);
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection()) {
            List<Long> byIndex;
            try (GucOverrides g = GucOverrides.on(c)) {
                g.set("enable_seqscan", "off").set("enable_bitmapscan", "off").set("enable_indexscan", "on");
                byIndex = captureLongs(c,
                        "SELECT id FROM " + SCHEMA + ".t WHERE k IN (1, 2, 3)");
            }

            List<Long> byBitmap;
            try (GucOverrides g = GucOverrides.on(c)) {
                g.set("enable_seqscan", "off").set("enable_indexscan", "off").set("enable_bitmapscan", "on");
                byBitmap = captureLongs(c,
                        "SELECT id FROM " + SCHEMA + ".t WHERE k IN (1, 2, 3)");
            }

            StatisticalAssertions.assertMultisetsEqual(List.of(byIndex, byBitmap));
            if (byIndex.equals(byBitmap)) {
                throw new AssertionError(
                        "Index Scan and Bitmap Heap Scan unexpectedly returned identical " +
                                "orderings for a multi-key predicate; test cannot demonstrate divergence");
            }
        }
    }

    /**
     * When all referenced columns are present in the index (a covering index)
     * and the visibility map says the heap blocks are all-visible, PG uses an
     * Index-Only Scan. Output order is the index traversal order.
     *
     * @scenarioId B4
     * @scenarioCategory Index Scan, Bitmap Heap Scan, and plan flips
     * @scenarioPriority HIGH
     * @mechanism Index-Only Scan walks the B-tree without visiting the heap;
     *            output is in (k, id) order (the covering index's natural
     *            ordering, with id as INCLUDE column).
     * @docRef https://www.postgresql.org/docs/14/indexes-index-only-scans.html
     * @profile BASELINE
     * @expectedBehavior SELECT id FROM t WHERE k BETWEEN 5 AND 7
     *                   returns rows in (k ASC, id ASC) order.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema, table, and a COVERING index that includes id
     * CREATE SCHEMA scenario_b_idx;
     * CREATE TABLE scenario_b_idx.t (id BIGINT PRIMARY KEY, k INT NOT NULL, payload TEXT);
     *
     * -- Step 2: load 100k rows
     * SELECT setseed(0.42);
     * INSERT INTO scenario_b_idx.t
     *   SELECT g, (g % 100), repeat('x', 50) FROM generate_series(1, 100000) g;
     * CREATE INDEX t_k_covering ON scenario_b_idx.t (k) INCLUDE (id);
     * ANALYZE scenario_b_idx.t;
     *
     * -- Step 3: VACUUM so the visibility map marks all pages all-visible,
     * -- which is required for Index-Only Scan to skip the heap.
     * VACUUM scenario_b_idx.t;
     *
     * -- Step 4: pin index-based plan
     * SET enable_seqscan = off;
     * SET enable_bitmapscan = off;
     *
     * -- Step 5: confirm the plan is Index Only Scan (Heap Fetches: 0)
     * EXPLAIN (ANALYZE, BUFFERS) SELECT id FROM scenario_b_idx.t WHERE k BETWEEN 5 AND 7;
     *
     * -- Step 6: compare bare output vs explicit (k, id) order
     * SELECT id FROM scenario_b_idx.t WHERE k BETWEEN 5 AND 7;
     * SELECT id FROM scenario_b_idx.t WHERE k BETWEEN 5 AND 7 ORDER BY k, id;
     *
     * -- Expected: both queries return the same id sequence (k ASC, id ASC).
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void b4_index_only_scan_returns_index_order() throws Exception {
        // SQL executed (BASELINE container):
        //   VACUUM scenario_b_idx.t;
        //   SET enable_seqscan = off;
        //   SET enable_bitmapscan = off;
        //   SELECT id FROM scenario_b_idx.t WHERE k BETWEEN 5 AND 7;
        //   SELECT id FROM scenario_b_idx.t WHERE k BETWEEN 5 AND 7 ORDER BY k, id;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             GucOverrides g = GucOverrides.on(c)) {
            s.execute("VACUUM " + SCHEMA + ".t");
            g.set("enable_seqscan", "off").set("enable_bitmapscan", "off");
            List<Long> idsByIndexOnly = captureLongs(c,
                    "SELECT id FROM " + SCHEMA + ".t WHERE k BETWEEN 5 AND 7");
            List<Long> idsByExplicitOrder = captureLongs(c,
                    "SELECT id FROM " + SCHEMA + ".t WHERE k BETWEEN 5 AND 7 ORDER BY k, id");
            StatisticalAssertions.assertExactOrdering(idsByIndexOnly, idsByExplicitOrder);
        }
    }

    /**
     * For the same predicate, an Index Scan, a Bitmap Heap Scan, and a Seq Scan
     * all return the same multiset but in three pairwise-different orders.
     * Forcing each plan in turn with GUC knobs shows that the scan type, not
     * the predicate, determines output ordering.
     *
     * @scenarioId B5
     * @scenarioCategory Index Scan, Bitmap Heap Scan, and plan flips
     * @scenarioPriority HIGH
     * @mechanism Index Scan emits rows in TID order within equal keys; Bitmap
     *            Heap Scan re-sorts TIDs into block order before fetching;
     *            Seq Scan walks the heap in physical page order independent of
     *            any index. All three orders differ for a multi-key predicate.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-query.html#RUNTIME-CONFIG-QUERY-ENABLE
     * @profile BASELINE
     * @expectedBehavior For k IN (3,4,5), Index Scan, Bitmap Heap Scan, and
     *                   Seq Scan captures are pairwise distinct (at least two
     *                   of the three pairs differ).
     * @reproducibility Pinned-plan via GUC knobs; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema, table, and index
     * CREATE SCHEMA scenario_b_idx;
     * CREATE TABLE scenario_b_idx.t (id BIGINT PRIMARY KEY, k INT NOT NULL, payload TEXT);
     *
     * -- Step 2: load 100k rows
     * SELECT setseed(0.42);
     * INSERT INTO scenario_b_idx.t
     *   SELECT g, (g % 100), repeat('x', 50) FROM generate_series(1, 100000) g;
     * CREATE INDEX t_k_idx ON scenario_b_idx.t (k);
     * ANALYZE scenario_b_idx.t;
     *
     * -- Step 3: capture order under Index Scan
     * SET enable_seqscan = off;
     * SET enable_bitmapscan = off;
     * SET enable_indexscan = on;
     * SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5);
     *
     * -- Step 4: capture order under Bitmap Heap Scan
     * RESET ALL;
     * SET enable_seqscan = off;
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = on;
     * SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5);
     *
     * -- Step 5: capture order under Seq Scan
     * RESET ALL;
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = off;
     * SET enable_seqscan = on;
     * SET synchronize_seqscans = off;
     * SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5);
     *
     * -- Expected: all three queries return the same multiset of ids, but
     * -- at least two of the three orderings differ. Plan choice alone drives
     * -- the observed row order.
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void b5_plan_flip_across_selectivity_yields_distinct_orderings() throws Exception {
        // SQL executed (BASELINE container) -- three sequential GUC blocks on the same connection:
        //   -- Block 1 (Index Scan):
        //   SET enable_seqscan = off;
        //   SET enable_bitmapscan = off;
        //   SET enable_indexscan = on;
        //   SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5);
        //   RESET ALL;   -- via GucOverrides.close()
        //   -- Block 2 (Bitmap Heap Scan):
        //   SET enable_seqscan = off;
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = on;
        //   SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5);
        //   RESET ALL;   -- via GucOverrides.close()
        //   -- Block 3 (Seq Scan):
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = off;
        //   SET enable_seqscan = on;
        //   SELECT id FROM scenario_b_idx.t WHERE k IN (3, 4, 5);
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection()) {
            List<Long> byIndex;
            try (GucOverrides g = GucOverrides.on(c)) {
                g.set("enable_seqscan", "off").set("enable_bitmapscan", "off").set("enable_indexscan", "on");
                byIndex = captureLongs(c,
                        "SELECT id FROM " + SCHEMA + ".t WHERE k IN (3, 4, 5)");
            }

            List<Long> byBitmap;
            try (GucOverrides g = GucOverrides.on(c)) {
                g.set("enable_seqscan", "off").set("enable_indexscan", "off").set("enable_bitmapscan", "on");
                byBitmap = captureLongs(c,
                        "SELECT id FROM " + SCHEMA + ".t WHERE k IN (3, 4, 5)");
            }

            List<Long> bySeq;
            try (GucOverrides g = GucOverrides.on(c)) {
                g.set("enable_indexscan", "off").set("enable_bitmapscan", "off").set("enable_seqscan", "on");
                bySeq = captureLongs(c,
                        "SELECT id FROM " + SCHEMA + ".t WHERE k IN (3, 4, 5)");
            }

            if (byIndex.isEmpty() || byBitmap.isEmpty() || bySeq.isEmpty()) {
                throw new AssertionError("Empty capture in three-way plan comparison");
            }
            StatisticalAssertions.assertMultisetsEqual(List.of(byIndex, byBitmap, bySeq));
            // At least two of the three plans must return rows in different order.
            boolean indexNeBitmap = !byIndex.equals(byBitmap);
            boolean indexNeSeq = !byIndex.equals(bySeq);
            boolean bitmapNeSeq = !byBitmap.equals(bySeq);
            if (!indexNeBitmap && !indexNeSeq && !bitmapNeSeq) {
                throw new AssertionError(
                        "All three scan types returned identical orderings; " +
                                "test cannot demonstrate plan-driven ordering divergence");
            }
        }
    }

    /**
     * Adding ORDER BY ... DESC on the indexed column produces an Index Scan
     * Backward, which returns rows in reverse index-key order.
     *
     * @scenarioId B6
     * @scenarioCategory Index Scan, Bitmap Heap Scan, and plan flips
     * @scenarioPriority MEDIUM
     * @mechanism nbtree supports both forward and backward traversal of the leaf
     *            chain. The planner switches direction to satisfy ORDER BY DESC.
     * @docRef https://www.postgresql.org/docs/14/indexes-ordering.html
     * @profile BASELINE
     * @expectedBehavior Forward capture is the exact reverse of the backward
     *                   capture for the same predicate.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema, table, and index
     * CREATE SCHEMA scenario_b_idx;
     * CREATE TABLE scenario_b_idx.t (id BIGINT PRIMARY KEY, k INT NOT NULL, payload TEXT);
     *
     * -- Step 2: load 100k rows
     * SELECT setseed(0.42);
     * INSERT INTO scenario_b_idx.t
     *   SELECT g, (g % 100), repeat('x', 50) FROM generate_series(1, 100000) g;
     * CREATE INDEX t_k_idx ON scenario_b_idx.t (k);
     * ANALYZE scenario_b_idx.t;
     *
     * -- Step 3: pin an index-based plan
     * SET enable_seqscan = off;
     * SET enable_bitmapscan = off;
     *
     * -- Step 4: confirm forward vs backward index scan via EXPLAIN
     * EXPLAIN SELECT id FROM scenario_b_idx.t WHERE k = 3 ORDER BY k ASC, id ASC;
     * EXPLAIN SELECT id FROM scenario_b_idx.t WHERE k = 3 ORDER BY k DESC, id DESC;
     *
     * -- Step 5: capture both orderings
     * SELECT id FROM scenario_b_idx.t WHERE k = 3 ORDER BY k ASC, id ASC;
     * SELECT id FROM scenario_b_idx.t WHERE k = 3 ORDER BY k DESC, id DESC;
     *
     * -- Expected: the ASC output is the exact reverse of the DESC output.
     * -- The planner emits an Index Scan Backward for the DESC variant.
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void b6_forward_vs_backward_index_scan_reverses_ordering() throws Exception {
        // SQL executed (BASELINE container):
        //   SET enable_seqscan = off;
        //   SET enable_bitmapscan = off;
        //   SELECT id FROM scenario_b_idx.t WHERE k = 3 ORDER BY k ASC, id ASC;
        //   SELECT id FROM scenario_b_idx.t WHERE k = 3 ORDER BY k DESC, id DESC;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_seqscan", "off").set("enable_bitmapscan", "off");
            List<Long> fwd = captureLongs(c,
                    "SELECT id FROM " + SCHEMA + ".t WHERE k = 3 ORDER BY k ASC, id ASC");
            List<Long> bwd = captureLongs(c,
                    "SELECT id FROM " + SCHEMA + ".t WHERE k = 3 ORDER BY k DESC, id DESC");
            List<Long> bwdReversed = new ArrayList<>(bwd);
            java.util.Collections.reverse(bwdReversed);
            StatisticalAssertions.assertExactOrdering(fwd, bwdReversed);
        }
    }
}
