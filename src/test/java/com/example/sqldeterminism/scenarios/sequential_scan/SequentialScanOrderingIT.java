package com.example.sqldeterminism.scenarios.sequential_scan;

import com.example.sqldeterminism.support.BaseOrderingIT;
import com.example.sqldeterminism.support.ConcurrentSessionRunner;
import com.example.sqldeterminism.support.DataGenerator;
import com.example.sqldeterminism.support.GucOverrides;
import com.example.sqldeterminism.support.OrderingCapture;
import com.example.sqldeterminism.support.PostgresContainerProfile;
import com.example.sqldeterminism.support.StatisticalAssertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SequentialScanOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_a_seqscan";

    @BeforeAll
    void setUpSchemas() throws Exception {
        // SQL executed (BASELINE container):
        //   DROP SCHEMA IF EXISTS scenario_a_seqscan CASCADE;
        //   CREATE SCHEMA scenario_a_seqscan;
        //   DROP TABLE IF EXISTS scenario_a_seqscan.small;
        //   CREATE TABLE scenario_a_seqscan.small (
        //     id BIGINT PRIMARY KEY, grp INT NOT NULL, payload TEXT NOT NULL
        //   ) WITH (fillfactor = 100);
        //   SELECT setseed(0.42);
        //   INSERT INTO scenario_a_seqscan.small (id, grp, payload)
        //   SELECT g, (g * 13) % 1000, repeat(chr(65 + ((g * 7) % 26)), 40)
        //   FROM generate_series(1, 1000) g;
        //   ANALYZE scenario_a_seqscan.small;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            DataGenerator.createSimpleNumericTable(c, SCHEMA + ".small", 1000, 0.42);
        }
        // SQL executed (SYNC_SEQSCANS_TRIGGER container):
        //   DROP SCHEMA IF EXISTS scenario_a_seqscan CASCADE;
        //   CREATE SCHEMA scenario_a_seqscan;
        //   DROP TABLE IF EXISTS scenario_a_seqscan.big;
        //   CREATE TABLE scenario_a_seqscan.big (
        //     id BIGINT PRIMARY KEY, payload TEXT NOT NULL
        //   ) WITH (fillfactor = 100);
        //   SELECT setseed(0.42);
        //   INSERT INTO scenario_a_seqscan.big (id, payload)
        //   SELECT g, repeat('x', 1200) FROM generate_series(1, 50000) g;
        //   ANALYZE scenario_a_seqscan.big;
        // 50000 rows * 1200 bytes = ~60 MB heap, well past NBuffers/4 (~4 MB on 16 MB
        // shared_buffers). Full-table scans run long enough that 2 concurrent threads
        // reliably produce overlapping scans, satisfying the sync_seqscans trigger.
        try (Connection c = PostgresContainerProfile.SYNC_SEQSCANS_TRIGGER.dataSource().getConnection()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            DataGenerator.createWidePayloadTable(c, SCHEMA + ".big", 50000, 1200, 0.42);
        }
    }

    private List<Long> captureAll(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return OrderingCapture.captureLongs(rs, "id");
        }
    }

    /**
     * Disabling {@code synchronize_seqscans} returns the heap in canonical
     * block-then-line-pointer order across repeated runs, regardless of any
     * concurrent activity from other sessions. This is the pinned-plan
     * deterministic baseline for category A.
     *
     * @scenarioId A1
     * @scenarioCategory Sequential scan ordering and synchronize_seqscans
     * @scenarioPriority HIGHEST
     * @mechanism With synchronize_seqscans=off a sequential scan always begins
     *            at block 0 and proceeds in ctid (block, line-pointer) order.
     *            See heap_beginscan in src/backend/access/heap/heapam.c.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-compatible.html#GUC-SYNCHRONIZE-SEQSCANS
     * @sourceRef src/backend/access/heap/heapam.c (heap_beginscan)
     * @profile BASELINE
     * @expectedBehavior Three consecutive runs of the same unordered SELECT return
     *                   byte-identical orderings.
     * @reproducibility Pinned-plan mode: synchronize_seqscans=off forces start at
     *                  block 0 every time. Test outcome is deterministic by
     *                  construction.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema and small table
     * CREATE SCHEMA scenario_a_seqscan;
     * CREATE TABLE scenario_a_seqscan.small (
     *   id BIGINT PRIMARY KEY, grp INT NOT NULL, payload TEXT NOT NULL
     * ) WITH (fillfactor = 100);
     *
     * -- Step 2: load 1000 deterministic rows
     * SELECT setseed(0.42);
     * INSERT INTO scenario_a_seqscan.small (id, grp, payload)
     *   SELECT g, (g * 13) % 1000, repeat(chr(65 + ((g * 7) % 26)), 40)
     *   FROM generate_series(1, 1000) g;
     * ANALYZE scenario_a_seqscan.small;
     *
     * -- Step 3: pin a Seq Scan with deterministic start block
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = off;
     * SET synchronize_seqscans = off;
     *
     * -- Step 4: run the same query 3 times and compare
     * SELECT id FROM scenario_a_seqscan.small;
     * SELECT id FROM scenario_a_seqscan.small;
     * SELECT id FROM scenario_a_seqscan.small;
     *
     * -- Expected: all three runs return the same id sequence, byte-identical.
     * </pre>
     */
    @Tag("HIGHEST")
    @Test
    void a1_synchronize_seqscans_off_produces_stable_heap_order_across_runs() throws Exception {
        // SQL executed (per run, repeated 3 times on the BASELINE container):
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = off;
        //   SET synchronize_seqscans = off;
        //   SELECT id FROM scenario_a_seqscan.small;
        //   RESET ALL;   -- via GucOverrides.close()
        DataSource ds = PostgresContainerProfile.BASELINE.dataSource();
        List<List<Long>> runs = new ArrayList<>(3);
        for (int i = 0; i < 3; i++) {
            try (Connection c = ds.getConnection();
                 GucOverrides g = GucOverrides.on(c)) {
                g.set("enable_indexscan", "off")
                 .set("enable_bitmapscan", "off")
                 .set("synchronize_seqscans", "off");
                runs.add(captureAll(c, "SELECT id FROM " + SCHEMA + ".small"));
            }
        }
        StatisticalAssertions.assertMultisetsEqual(runs);
        StatisticalAssertions.assertExactOrdering(runs.get(1), runs.get(0));
        StatisticalAssertions.assertExactOrdering(runs.get(2), runs.get(0));
    }

    /**
     * With {@code synchronize_seqscans=on} and a table large enough to exceed
     * {@code NBuffers/4}, two concurrent sequential scans report their current
     * block position to each other via shared memory. A new scan jumps in at
     * another backend's current block and wraps around, producing different
     * starting tuples across runs. This is the canonical demonstration of the
     * single biggest source of non-determinism in PG seq-scan workloads.
     *
     * @scenarioId A2
     * @scenarioCategory Sequential scan ordering and synchronize_seqscans
     * @scenarioPriority HIGHEST
     * @mechanism ss_get_location looks up another backend's current block in
     *            shared memory and seeds the new scan at that position when the
     *            table size exceeds NBuffers/4. The new scan wraps around the
     *            end of the heap.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-compatible.html#GUC-SYNCHRONIZE-SEQSCANS
     * @sourceRef src/backend/access/heap/heapam.c (ss_get_location, ss_report_location)
     * @profile SYNC_SEQSCANS_TRIGGER
     * @expectedBehavior Two concurrent sessions doing full-table scans, repeated
     *                   N=20 times, observe >=2 distinct orderings across runs.
     * @reproducibility Probabilistic mode: full-table scans on a ~60 MB table
     *                  with 2 threads guarantee scan overlap; N=20 makes
     *                  false-negative probability negligible in practice.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 \
     *     -c shared_buffers=16MB -c synchronize_seqscans=on postgres:14-alpine
     *
     * -- Open TWO psql sessions side by side (call them session A and session B).
     * $ psql -h localhost -U postgres   # session A
     * $ psql -h localhost -U postgres   # session B
     *
     * -- Step 1 (run once, in session A): create schema and wide table (~60 MB)
     * CREATE SCHEMA scenario_a_seqscan;
     * CREATE TABLE scenario_a_seqscan.big (
     *   id BIGINT PRIMARY KEY, payload TEXT NOT NULL
     * ) WITH (fillfactor = 100);
     *
     * -- Step 2 (session A): load 50000 wide rows so heap exceeds NBuffers/4
     * SELECT setseed(0.42);
     * INSERT INTO scenario_a_seqscan.big (id, payload)
     *   SELECT g, repeat('x', 1200) FROM generate_series(1, 50000) g;
     * ANALYZE scenario_a_seqscan.big;
     *
     * -- Step 3 (both sessions): confirm synchronize_seqscans is on server-side
     * SHOW synchronize_seqscans;   -- expect: on
     *
     * -- Step 4: run the same full-table scan repeatedly and concurrently
     * --   In session A, press Up-arrow + Enter ~20 times:
     * SELECT id FROM scenario_a_seqscan.big;
     * --   In session B simultaneously, repeat the same:
     * SELECT id FROM scenario_a_seqscan.big;
     * -- Alternative: use \watch 0.1 in both sessions for a few seconds.
     *
     * -- Step 5: capture the first id printed by each run (head -1) and compare
     * -- Expected: the first id varies across runs (e.g. 1, 17234, 42001, ...)
     * -- because each new scan jumps to another session's current block via
     * -- shared memory and wraps around the heap end.
     * </pre>
     */
    @Tag("HIGHEST")
    @Test
    void a2_synchronize_seqscans_on_concurrent_sessions_produce_different_starting_tuples() throws Exception {
        // SQL executed from 2 concurrent sessions, 20 iterations each, against the
        // SYNC_SEQSCANS_TRIGGER container (synchronize_seqscans=on at the server
        // level; no per-session GUC overrides):
        //   SELECT id FROM scenario_a_seqscan.big;
        // The 40 total query executions race for shared-memory current-block state;
        // pairwise distinct starting tuples emerge across the captures.
        DataSource ds = PostgresContainerProfile.SYNC_SEQSCANS_TRIGGER.dataSource();
        ConcurrentSessionRunner runner = new ConcurrentSessionRunner(ds, 2);

        // Full-table scan (no LIMIT) so each scan traverses the whole heap and
        // registers its position in shared memory for the duration of the scan.
        // With 2 threads and a ~60 MB table, scans reliably overlap, causing
        // new scans to start mid-heap rather than at block 0.
        List<List<Long>> captures = runner.runQueryNTimes(
                "SELECT id FROM " + SCHEMA + ".big", "id", 20);

        StatisticalAssertions.assertDistinctOrderingsAtLeast(captures, 2);
    }

    /**
     * On a freshly populated table with no concurrent activity and
     * {@code synchronize_seqscans=off}, a sequential scan returns rows in the
     * exact order of their physical {@code ctid (block, line-pointer)}.
     * Verifies the canonical "Seq Scan == heap order" claim.
     *
     * @scenarioId A3
     * @scenarioCategory Sequential scan ordering and synchronize_seqscans
     * @scenarioPriority HIGH
     * @mechanism heap_getnext walks pages from 0 upward, returning each live
     *            tuple in line-pointer order within the page.
     * @docRef https://www.postgresql.org/docs/14/storage-page-layout.html
     * @sourceRef src/backend/access/heap/heapam.c (heap_getnext)
     * @profile BASELINE
     * @expectedBehavior The id column captured from SELECT id FROM small
     *                   matches the id column captured from
     *                   SELECT id FROM small ORDER BY ctid.
     * @reproducibility Pinned-plan: same Seq Scan plan in both queries; identical
     *                  order required by definition.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema and table
     * CREATE SCHEMA scenario_a_seqscan;
     * CREATE TABLE scenario_a_seqscan.small (
     *   id BIGINT PRIMARY KEY, grp INT NOT NULL, payload TEXT NOT NULL
     * ) WITH (fillfactor = 100);
     *
     * -- Step 2: load 1000 rows deterministically
     * SELECT setseed(0.42);
     * INSERT INTO scenario_a_seqscan.small (id, grp, payload)
     *   SELECT g, (g * 13) % 1000, repeat(chr(65 + ((g * 7) % 26)), 40)
     *   FROM generate_series(1, 1000) g;
     * ANALYZE scenario_a_seqscan.small;
     *
     * -- Step 3: pin a Seq Scan with deterministic start block
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = off;
     * SET synchronize_seqscans = off;
     *
     * -- Step 4: compare bare scan order vs explicit ORDER BY ctid
     * SELECT id FROM scenario_a_seqscan.small;
     * SELECT id FROM scenario_a_seqscan.small ORDER BY ctid;
     *
     * -- Expected: both queries return ids in the exact same order.
     * -- Seq Scan IS the ctid traversal.
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void a3_heap_order_equals_ctid_traversal_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = off;
        //   SET synchronize_seqscans = off;
        //   SELECT id FROM scenario_a_seqscan.small;
        //   SELECT id FROM scenario_a_seqscan.small ORDER BY ctid;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_indexscan", "off")
             .set("enable_bitmapscan", "off")
             .set("synchronize_seqscans", "off");
            List<Long> heapOrder = captureAll(c, "SELECT id FROM " + SCHEMA + ".small");
            List<Long> ctidOrder = captureAll(c, "SELECT id FROM " + SCHEMA + ".small ORDER BY ctid");
            StatisticalAssertions.assertExactOrdering(heapOrder, ctidOrder);
        }
    }

    /**
     * Deleting a chunk of rows from the middle of a table and re-inserting fresh
     * rows shows that the new rows land in pages reclaimed via the Free Space
     * Map (FSM), not appended past the high-water mark. The post-INSERT
     * sequential-scan ordering therefore mixes original ids with new ids in
     * positions that match the freed slots.
     *
     * @scenarioId A4
     * @scenarioCategory Sequential scan ordering and synchronize_seqscans
     * @scenarioPriority MEDIUM
     * @mechanism After VACUUM, freed line pointers are reported to the FSM. The
     *            next INSERT consults the FSM and lands in the nearest page with
     *            adequate space, which is typically one of the recently emptied
     *            pages near the start of the heap.
     * @docRef https://www.postgresql.org/docs/14/storage-fsm.html
     * @profile BASELINE
     * @expectedBehavior After DELETE id BETWEEN 100 AND 200 + VACUUM + INSERT of
     *                   100 new rows with id > 1000, the new ids appear interleaved
     *                   in the sequential-scan output rather than at the end.
     * @reproducibility Pinned-plan; deterministic by construction.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create a fresh table
     * CREATE SCHEMA scenario_a_seqscan;
     * CREATE TABLE scenario_a_seqscan.a4 (id BIGINT PRIMARY KEY, payload TEXT);
     *
     * -- Step 2: load 500 rows densely packed at the front of the heap
     * INSERT INTO scenario_a_seqscan.a4
     *   SELECT g, repeat('y', 80) FROM generate_series(1, 500) g;
     *
     * -- Step 3: delete a chunk in the middle to free slots
     * DELETE FROM scenario_a_seqscan.a4 WHERE id BETWEEN 100 AND 200;
     *
     * -- Step 4: VACUUM to publish freed space to the Free Space Map
     * VACUUM scenario_a_seqscan.a4;
     *
     * -- Step 5: insert 100 NEW rows (ids 1001..1100) into the same table
     * INSERT INTO scenario_a_seqscan.a4
     *   SELECT g, repeat('y', 80) FROM generate_series(1001, 1100) g;
     *
     * -- Step 6: pin a Seq Scan and observe physical order
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = off;
     * SET synchronize_seqscans = off;
     * SELECT id FROM scenario_a_seqscan.a4;
     *
     * -- Expected: the new ids 1001..1100 appear INTERLEAVED in the early part of
     * -- the output (near where ids 100..200 used to live), not at the end. The
     * -- first id >= 1001 shows up well before position 399, proving FSM reuse.
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void a4_delete_then_insert_reuses_freed_slots_breaking_insertion_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = off;
        //   SET synchronize_seqscans = off;
        //   DROP TABLE IF EXISTS scenario_a_seqscan.a4;
        //   CREATE TABLE scenario_a_seqscan.a4 (id BIGINT PRIMARY KEY, payload TEXT);
        //   INSERT INTO scenario_a_seqscan.a4 SELECT g, repeat('y', 80) FROM generate_series(1, 500) g;
        //   DELETE FROM scenario_a_seqscan.a4 WHERE id BETWEEN 100 AND 200;
        //   VACUUM scenario_a_seqscan.a4;
        //   INSERT INTO scenario_a_seqscan.a4 SELECT g, repeat('y', 80) FROM generate_series(1001, 1100) g;
        //   SELECT id FROM scenario_a_seqscan.a4;
        //   RESET ALL;   -- via GucOverrides.close()
        DataSource ds = PostgresContainerProfile.BASELINE.dataSource();
        try (Connection c = ds.getConnection();
             Statement s = c.createStatement();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_indexscan", "off")
             .set("enable_bitmapscan", "off")
             .set("synchronize_seqscans", "off");
            s.execute("DROP TABLE IF EXISTS " + SCHEMA + ".a4");
            s.execute("CREATE TABLE " + SCHEMA + ".a4 (id BIGINT PRIMARY KEY, payload TEXT)");
            s.execute("INSERT INTO " + SCHEMA + ".a4 SELECT g, repeat('y', 80) " +
                    "FROM generate_series(1, 500) g");
            s.execute("DELETE FROM " + SCHEMA + ".a4 WHERE id BETWEEN 100 AND 200");
            s.execute("VACUUM " + SCHEMA + ".a4");
            s.execute("INSERT INTO " + SCHEMA + ".a4 SELECT g, repeat('y', 80) " +
                    "FROM generate_series(1001, 1100) g");

            List<Long> scan = captureAll(c, "SELECT id FROM " + SCHEMA + ".a4");
            int firstNewPos = -1;
            for (int i = 0; i < scan.size(); i++) {
                if (scan.get(i) >= 1001L) { firstNewPos = i; break; }
            }
            if (firstNewPos == -1) {
                throw new AssertionError("No new rows found in scan output");
            }
            if (firstNewPos >= 399) {
                throw new AssertionError(
                        "FSM did not reuse freed slots: firstNewPos=" + firstNewPos);
            }
        }
    }
}
