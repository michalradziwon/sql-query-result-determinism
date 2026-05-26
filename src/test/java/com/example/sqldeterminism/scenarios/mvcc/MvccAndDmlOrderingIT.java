package com.example.sqldeterminism.scenarios.mvcc;

import com.example.sqldeterminism.support.BaseOrderingIT;
import com.example.sqldeterminism.support.DataGenerator;
import com.example.sqldeterminism.support.GucOverrides;
import com.example.sqldeterminism.support.HotPruneTrigger;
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
class MvccAndDmlOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_i_mvcc";

    @BeforeAll
    void setUp() throws Exception {
        // SQL executed (BASELINE container):
        //   DROP SCHEMA IF EXISTS scenario_i_mvcc CASCADE;
        //   CREATE SCHEMA scenario_i_mvcc;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection()) {
            DataGenerator.recreateSchema(c, SCHEMA);
        }
    }

    private List<Long> captureIds(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return OrderingCapture.captureLongs(rs, "id");
        }
    }

    /**
     * Updating a non-indexed column on a row, when there is free space in the
     * page (fillfactor < 100 helps), creates a HOT chain in-page. A subsequent
     * SELECT visits the page and triggers heap_page_prune_opt, which can
     * rearrange line pointers. The ctid of the live tuple may change.
     *
     * @scenarioId I1
     * @scenarioCategory MVCC, DML, and storage effects
     * @scenarioPriority HIGH
     * @mechanism HOT update keeps the new tuple version on the same page;
     *            heap_page_prune_opt fires opportunistically from SELECTs.
     * @docRef https://www.postgresql.org/docs/14/storage-hot.html
     * @profile BASELINE
     * @expectedBehavior The ctid of a specific id changes after an UPDATE +
     *                   prune-triggering SELECT.
     * @reproducibility Pinned-plan; deterministic by construction.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create a table with fillfactor=60 so each page has free space for HOT
     * CREATE SCHEMA scenario_i_mvcc;
     * CREATE TABLE scenario_i_mvcc.i1 (id BIGINT PRIMARY KEY, payload TEXT) WITH (fillfactor = 60);
     * INSERT INTO scenario_i_mvcc.i1 SELECT g, repeat('a', 200) FROM generate_series(1, 50) g;
     *
     * -- Step 2: capture the original ctid of a representative row
     * SELECT ctid FROM scenario_i_mvcc.i1 WHERE id = 25;
     *
     * -- Step 3: UPDATE non-indexed payload twice; each followed by a SELECT to provoke
     * -- heap_page_prune_opt and rearrange line pointers
     * UPDATE scenario_i_mvcc.i1 SET payload = payload || 'x' WHERE id BETWEEN 10 AND 40;
     * SELECT count(*) FROM scenario_i_mvcc.i1;
     * UPDATE scenario_i_mvcc.i1 SET payload = payload || 'x' WHERE id BETWEEN 10 AND 40;
     * SELECT count(*) FROM scenario_i_mvcc.i1;
     *
     * -- Step 4: re-check ctid for the same id
     * SELECT ctid FROM scenario_i_mvcc.i1 WHERE id = 25;
     *
     * -- Expected: the ctid value in step 4 differs from step 2 (line pointer moved)
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void i1_hot_update_with_pruning_shifts_line_pointers() throws Exception {
        // SQL executed (BASELINE container):
        //   SET synchronize_seqscans = off;
        //   DROP TABLE IF EXISTS scenario_i_mvcc.i1;
        //   CREATE TABLE scenario_i_mvcc.i1 (id BIGINT PRIMARY KEY, payload TEXT) WITH (fillfactor = 60);
        //   INSERT INTO scenario_i_mvcc.i1 SELECT g, repeat('a', 200) FROM generate_series(1, 50) g;
        //   SELECT ctid FROM scenario_i_mvcc.i1 WHERE id = 25;   -- capture beforeCtid
        //   -- HotPruneTrigger.triggerHotPruneCycle (run 1):
        //   UPDATE scenario_i_mvcc.i1 SET payload = payload || 'x' WHERE id BETWEEN 10 AND 40;
        //   SELECT count(*) FROM scenario_i_mvcc.i1;  -- provokes heap_page_prune_opt
        //   -- HotPruneTrigger.triggerHotPruneCycle (run 2):
        //   UPDATE scenario_i_mvcc.i1 SET payload = payload || 'x' WHERE id BETWEEN 10 AND 40;
        //   SELECT count(*) FROM scenario_i_mvcc.i1;  -- provokes heap_page_prune_opt
        //   SELECT ctid FROM scenario_i_mvcc.i1 WHERE id = 25;   -- capture afterCtid
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("synchronize_seqscans", "off");
            s.execute("DROP TABLE IF EXISTS " + SCHEMA + ".i1");
            s.execute("CREATE TABLE " + SCHEMA + ".i1 (id BIGINT PRIMARY KEY, payload TEXT) WITH (fillfactor = 60)");
            s.execute("INSERT INTO " + SCHEMA + ".i1 SELECT g, repeat('a', 200) FROM generate_series(1, 50) g");

            String beforeCtid;
            try (ResultSet rs = s.executeQuery("SELECT ctid FROM " + SCHEMA + ".i1 WHERE id = 25")) {
                rs.next();
                beforeCtid = rs.getString("ctid");
            }

            HotPruneTrigger.triggerHotPruneCycle(c, SCHEMA + ".i1", "id BETWEEN 10 AND 40");
            HotPruneTrigger.triggerHotPruneCycle(c, SCHEMA + ".i1", "id BETWEEN 10 AND 40");

            String afterCtid;
            try (ResultSet rs = s.executeQuery("SELECT ctid FROM " + SCHEMA + ".i1 WHERE id = 25")) {
                rs.next();
                afterCtid = rs.getString("ctid");
            }

            if (beforeCtid.equals(afterCtid)) {
                throw new AssertionError(
                        "Expected ctid to change after HOT update + prune; both = " + beforeCtid);
            }
        }
    }

    /**
     * After DELETE + VACUUM, the freed line pointers are returned to the FSM.
     * The next INSERT lands in those freed slots, breaking the intuitive
     * "INSERT appends to end" assumption.
     *
     * @scenarioId I2
     * @scenarioCategory MVCC, DML, and storage effects
     * @scenarioPriority HIGH
     * @mechanism VACUUM marks line pointers as LP_UNUSED and updates the FSM.
     *            The next INSERT consults FSM for an adequately-sized page.
     * @docRef https://www.postgresql.org/docs/14/storage-fsm.html
     * @profile BASELINE
     * @expectedBehavior New ids after DELETE+VACUUM+INSERT appear in the
     *                   middle of the heap, not at the end.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create a plain table and load 1000 rows in id order
     * CREATE SCHEMA scenario_i_mvcc;
     * CREATE TABLE scenario_i_mvcc.i2 (id BIGINT PRIMARY KEY, payload TEXT);
     * INSERT INTO scenario_i_mvcc.i2 SELECT g, repeat('b', 50) FROM generate_series(1, 1000) g;
     *
     * -- Step 2: punch a hole by deleting a mid-range block of rows
     * DELETE FROM scenario_i_mvcc.i2 WHERE id BETWEEN 100 AND 300;
     *
     * -- Step 3: VACUUM so freed line pointers are returned to the FSM
     * VACUUM scenario_i_mvcc.i2;
     *
     * -- Step 4: insert new rows with much-higher ids; the FSM directs them into the hole
     * INSERT INTO scenario_i_mvcc.i2 SELECT g, repeat('b', 50) FROM generate_series(10001, 10200) g;
     *
     * -- Step 5: scan the heap and find where the first new id (>= 10001) appears
     * SELECT id FROM scenario_i_mvcc.i2;
     *
     * -- Expected: ids >= 10001 appear in the middle of the scan (FSM reused freed slots), not at the end
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void i2_vacuum_then_insert_reuses_freed_slots() throws Exception {
        // SQL executed (BASELINE container):
        //   SET synchronize_seqscans = off;
        //   DROP TABLE IF EXISTS scenario_i_mvcc.i2;
        //   CREATE TABLE scenario_i_mvcc.i2 (id BIGINT PRIMARY KEY, payload TEXT);
        //   INSERT INTO scenario_i_mvcc.i2 SELECT g, repeat('b', 50) FROM generate_series(1, 1000) g;
        //   DELETE FROM scenario_i_mvcc.i2 WHERE id BETWEEN 100 AND 300;
        //   VACUUM scenario_i_mvcc.i2;
        //   INSERT INTO scenario_i_mvcc.i2 SELECT g, repeat('b', 50) FROM generate_series(10001, 10200) g;
        //   SELECT id FROM scenario_i_mvcc.i2;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("synchronize_seqscans", "off");
            s.execute("DROP TABLE IF EXISTS " + SCHEMA + ".i2");
            s.execute("CREATE TABLE " + SCHEMA + ".i2 (id BIGINT PRIMARY KEY, payload TEXT)");
            s.execute("INSERT INTO " + SCHEMA + ".i2 SELECT g, repeat('b', 50) FROM generate_series(1, 1000) g");
            s.execute("DELETE FROM " + SCHEMA + ".i2 WHERE id BETWEEN 100 AND 300");
            s.execute("VACUUM " + SCHEMA + ".i2");
            s.execute("INSERT INTO " + SCHEMA + ".i2 SELECT g, repeat('b', 50) FROM generate_series(10001, 10200) g");

            List<Long> ids = captureIds(c, "SELECT id FROM " + SCHEMA + ".i2");
            int firstNewIdx = -1;
            for (int i = 0; i < ids.size(); i++) {
                if (ids.get(i) >= 10001) { firstNewIdx = i; break; }
            }
            if (firstNewIdx == -1 || firstNewIdx >= 799) {
                throw new AssertionError(
                        "FSM reuse not observed; firstNewIdx=" + firstNewIdx);
            }
        }
    }

    /**
     * CLUSTER physically rewrites the heap in index order; immediately after
     * CLUSTER an unordered scan returns rows in id order. Subsequent UPDATEs
     * to non-indexed columns can create HOT chains that decay this property.
     *
     * @scenarioId I3
     * @scenarioCategory MVCC, DML, and storage effects
     * @scenarioPriority HIGH
     * @mechanism CLUSTER is a one-shot operation. New tuple versions land
     *            wherever the FSM directs.
     * @docRef https://www.postgresql.org/docs/14/sql-cluster.html
     * @profile BASELINE
     * @expectedBehavior Capture immediately after CLUSTER is sorted by id;
     *                   capture after many UPDATEs is not.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create a table with a primary key index (needed for CLUSTER)
     * CREATE SCHEMA scenario_i_mvcc;
     * CREATE TABLE scenario_i_mvcc.i3 (id BIGINT PRIMARY KEY, payload TEXT);
     * INSERT INTO scenario_i_mvcc.i3 SELECT g, repeat('c', 40) FROM generate_series(1, 1000) g;
     *
     * -- Step 2: physically rewrite the heap in primary-key order
     * CLUSTER scenario_i_mvcc.i3 USING i3_pkey;
     * ANALYZE scenario_i_mvcc.i3;
     *
     * -- Step 3: confirm the unordered scan now returns rows in id order
     * SELECT id FROM scenario_i_mvcc.i3;
     *
     * -- Step 4: force later UPDATEs to be non-HOT (no in-page slack) and bloat with wider payload
     * ALTER TABLE scenario_i_mvcc.i3 SET (fillfactor = 100);
     * UPDATE scenario_i_mvcc.i3 SET payload = repeat('d', 400) WHERE id % 3 = 0;
     * VACUUM scenario_i_mvcc.i3;
     *
     * -- Step 5: re-scan and observe order decay
     * SELECT id FROM scenario_i_mvcc.i3;
     *
     * -- Expected: step 3 is ascending; step 5 is fragmented (CLUSTER order is not maintained)
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void i3_cluster_orders_heap_then_updates_decay_the_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET synchronize_seqscans = off;
        //   DROP TABLE IF EXISTS scenario_i_mvcc.i3;
        //   CREATE TABLE scenario_i_mvcc.i3 (id BIGINT PRIMARY KEY, payload TEXT);
        //   INSERT INTO scenario_i_mvcc.i3 SELECT g, repeat('c', 40) FROM generate_series(1, 1000) g;
        //   CLUSTER scenario_i_mvcc.i3 USING i3_pkey;
        //   ANALYZE scenario_i_mvcc.i3;
        //   SELECT id FROM scenario_i_mvcc.i3;   -- capture afterCluster (expect ascending id)
        //   ALTER TABLE scenario_i_mvcc.i3 SET (fillfactor = 100);
        //   UPDATE scenario_i_mvcc.i3 SET payload = repeat('d', 400) WHERE id % 3 = 0;
        //   VACUUM scenario_i_mvcc.i3;
        //   SELECT id FROM scenario_i_mvcc.i3;   -- capture afterUpdates (expect fragmented)
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("synchronize_seqscans", "off");
            s.execute("DROP TABLE IF EXISTS " + SCHEMA + ".i3");
            s.execute("CREATE TABLE " + SCHEMA + ".i3 (id BIGINT PRIMARY KEY, payload TEXT)");
            s.execute("INSERT INTO " + SCHEMA + ".i3 SELECT g, repeat('c', 40) FROM generate_series(1, 1000) g");
            s.execute("CLUSTER " + SCHEMA + ".i3 USING i3_pkey");
            s.execute("ANALYZE " + SCHEMA + ".i3");

            List<Long> afterCluster = captureIds(c, "SELECT id FROM " + SCHEMA + ".i3");
            List<Long> sorted = new ArrayList<>(afterCluster);
            sorted.sort(null);
            StatisticalAssertions.assertExactOrdering(afterCluster, sorted);

            s.execute("ALTER TABLE " + SCHEMA + ".i3 SET (fillfactor = 100)");
            s.execute("UPDATE " + SCHEMA + ".i3 SET payload = repeat('d', 400) WHERE id % 3 = 0");
            s.execute("VACUUM " + SCHEMA + ".i3");

            List<Long> afterUpdates = captureIds(c, "SELECT id FROM " + SCHEMA + ".i3");
            if (afterUpdates.equals(sorted)) {
                throw new AssertionError("UPDATE storm did not decay CLUSTER order");
            }
        }
    }

    /**
     * Non-HOT updates (fillfactor=100, no in-page slack) write the new tuple
     * version to a fresh page. After a bulk UPDATE of many rows the new live
     * versions are appended at the end of the heap, so a sequential scan
     * returns them AFTER the rows that were not updated — regardless of id
     * order. This demonstrates that UPDATE reorders the physical heap when
     * it cannot do HOT.
     *
     * @scenarioId I4
     * @scenarioCategory MVCC, DML, and storage effects
     * @scenarioPriority MEDIUM
     * @mechanism Non-HOT update writes a new tuple to the first available page
     *            (via FSM). The original slot becomes LP_DEAD. After regular
     *            VACUUM the dead versions are removed but the live versions
     *            remain on the new pages, breaking the original insertion order.
     * @docRef https://www.postgresql.org/docs/14/storage-hot.html
     * @profile BASELINE
     * @expectedBehavior Initial scan is in ascending-id insertion order.
     *                   After non-HOT bulk UPDATE + VACUUM the scan interleaves
     *                   un-updated rows with the relocated updated rows, so the
     *                   id sequence is no longer monotonically ascending.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build a fillfactor=100 table; no per-page slack, so every UPDATE must be non-HOT
     * CREATE SCHEMA scenario_i_mvcc;
     * CREATE TABLE scenario_i_mvcc.i4 (id BIGINT, payload TEXT) WITH (fillfactor = 100);
     * INSERT INTO scenario_i_mvcc.i4 SELECT g, repeat('e', 400) FROM generate_series(1, 500) g;
     * ANALYZE scenario_i_mvcc.i4;
     *
     * -- Step 2: scan in insertion order (ascending id)
     * SELECT id FROM scenario_i_mvcc.i4;
     *
     * -- Step 3: UPDATE every other row on a non-indexed column; new versions land on fresh pages
     * UPDATE scenario_i_mvcc.i4 SET payload = repeat('f', 420) WHERE id % 2 = 0;
     * VACUUM scenario_i_mvcc.i4;
     *
     * -- Step 4: re-scan; odd ids (un-updated) precede even ids (relocated by non-HOT UPDATE)
     * SELECT id FROM scenario_i_mvcc.i4;
     *
     * -- Expected: step 2 is ascending; step 4 is no longer ascending (heap fragmented by non-HOT)
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void i4_non_hot_update_fragments_heap_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET synchronize_seqscans = off;
        //   DROP TABLE IF EXISTS scenario_i_mvcc.i4;
        //   CREATE TABLE scenario_i_mvcc.i4 (id BIGINT, payload TEXT) WITH (fillfactor = 100);
        //   INSERT INTO scenario_i_mvcc.i4 SELECT g, repeat('e', 400) FROM generate_series(1, 500) g;
        //   ANALYZE scenario_i_mvcc.i4;
        //   SELECT id FROM scenario_i_mvcc.i4;   -- capture before (expect ascending id)
        //   UPDATE scenario_i_mvcc.i4 SET payload = repeat('f', 420) WHERE id % 2 = 0;
        //   VACUUM scenario_i_mvcc.i4;
        //   SELECT id FROM scenario_i_mvcc.i4;   -- capture after (expect odd ids first, then even)
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("synchronize_seqscans", "off");
            s.execute("DROP TABLE IF EXISTS " + SCHEMA + ".i4");
            // fillfactor=100 guarantees no in-page free space — every UPDATE is non-HOT.
            s.execute("CREATE TABLE " + SCHEMA + ".i4 (id BIGINT, payload TEXT) WITH (fillfactor = 100)");
            s.execute("INSERT INTO " + SCHEMA + ".i4 SELECT g, repeat('e', 400) FROM generate_series(1, 500) g");
            s.execute("ANALYZE " + SCHEMA + ".i4");

            // Capture the initial insertion-order scan.
            List<Long> before = captureIds(c, "SELECT id FROM " + SCHEMA + ".i4");
            List<Long> sortedBefore = new ArrayList<>(before);
            sortedBefore.sort(null);
            StatisticalAssertions.assertExactOrdering(before, sortedBefore);

            // Bulk UPDATE on every other row — new tuple versions land on new pages
            // appended after the original heap extent (non-HOT, no in-page slack).
            s.execute("UPDATE " + SCHEMA + ".i4 SET payload = repeat('f', 420) WHERE id % 2 = 0");
            // Regular VACUUM removes dead versions; live updated rows stay on new pages.
            s.execute("VACUUM " + SCHEMA + ".i4");

            List<Long> after = captureIds(c, "SELECT id FROM " + SCHEMA + ".i4");

            // Row multiset must be identical; only order may differ.
            StatisticalAssertions.assertMultisetsEqual(List.of(before, after));

            // The scan order must now differ from ascending id order because the
            // updated rows (even ids) are physically later in the heap than the
            // un-updated rows (odd ids).
            List<Long> sortedAfter = new ArrayList<>(after);
            sortedAfter.sort(null);
            if (after.equals(sortedAfter)) {
                throw new AssertionError(
                        "Expected non-HOT updates to fragment heap order; scan is still ascending");
            }
        }
    }

    /**
     * A table with fillfactor=60 reserves 40% of each page for HOT updates,
     * so updates to non-indexed columns keep the new tuple version on the same
     * page (HOT). A fillfactor=100 table has no per-page slack: any update must
     * write the new version to a different page (non-HOT), fragmenting the heap.
     * The ctid block number of a live tuple after UPDATE reveals which table
     * benefited from HOT locality.
     *
     * @scenarioId I5
     * @scenarioCategory MVCC, DML, and storage effects
     * @scenarioPriority MEDIUM
     * @mechanism Lower fillfactor reserves per-page free space; HOT update keeps
     *            old and new versions on the same block. fillfactor=100 forces
     *            the new version to a fresh page, changing the block component
     *            of ctid.
     * @docRef https://www.postgresql.org/docs/14/sql-createtable.html#SQL-CREATETABLE-STORAGE-PARAMETERS
     * @profile BASELINE
     * @expectedBehavior After UPDATE on non-indexed payload: fillfactor=60 tuples
     *                   keep their original block number (HOT, same page);
     *                   fillfactor=100 tuples move to a new block.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create two tables, one with fillfactor=60 (HOT-friendly), one with 100 (no slack)
     * CREATE SCHEMA scenario_i_mvcc;
     * CREATE TABLE scenario_i_mvcc.i5_low  (id BIGINT PRIMARY KEY, payload TEXT) WITH (fillfactor = 60);
     * CREATE TABLE scenario_i_mvcc.i5_high (id BIGINT PRIMARY KEY, payload TEXT) WITH (fillfactor = 100);
     * INSERT INTO scenario_i_mvcc.i5_low  SELECT g, repeat('a', 400) FROM generate_series(1, 500) g;
     * INSERT INTO scenario_i_mvcc.i5_high SELECT g, repeat('a', 400) FROM generate_series(1, 500) g;
     *
     * -- Step 2: record the heap block of one representative row in each table
     * SELECT split_part(ctid::text, ',', 1) AS blk FROM scenario_i_mvcc.i5_low  WHERE id = 50;
     * SELECT split_part(ctid::text, ',', 1) AS blk FROM scenario_i_mvcc.i5_high WHERE id = 50;
     *
     * -- Step 3: UPDATE the non-indexed payload on that row in both tables
     * UPDATE scenario_i_mvcc.i5_low  SET payload = repeat('b', 450) WHERE id = 50;
     * UPDATE scenario_i_mvcc.i5_high SET payload = repeat('b', 450) WHERE id = 50;
     *
     * -- Step 4: read the block again for both
     * SELECT split_part(ctid::text, ',', 1) AS blk FROM scenario_i_mvcc.i5_low  WHERE id = 50;
     * SELECT split_part(ctid::text, ',', 1) AS blk FROM scenario_i_mvcc.i5_high WHERE id = 50;
     *
     * -- Expected: i5_low block unchanged (HOT, same page); i5_high block moved (non-HOT)
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void i5_fillfactor_below_100_keeps_hot_updates_on_same_page() throws Exception {
        // SQL executed (BASELINE container):
        //   SET synchronize_seqscans = off;
        //   DROP TABLE IF EXISTS scenario_i_mvcc.i5_low;
        //   DROP TABLE IF EXISTS scenario_i_mvcc.i5_high;
        //   CREATE TABLE scenario_i_mvcc.i5_low  (id BIGINT PRIMARY KEY, payload TEXT) WITH (fillfactor = 60);
        //   CREATE TABLE scenario_i_mvcc.i5_high (id BIGINT PRIMARY KEY, payload TEXT) WITH (fillfactor = 100);
        //   INSERT INTO scenario_i_mvcc.i5_low  SELECT g, repeat('a', 400) FROM generate_series(1, 500) g;
        //   INSERT INTO scenario_i_mvcc.i5_high SELECT g, repeat('a', 400) FROM generate_series(1, 500) g;
        //   SELECT split_part(ctid::text, ',', 1) AS blk FROM scenario_i_mvcc.i5_low  WHERE id = 50;
        //   SELECT split_part(ctid::text, ',', 1) AS blk FROM scenario_i_mvcc.i5_high WHERE id = 50;
        //   UPDATE scenario_i_mvcc.i5_low  SET payload = repeat('b', 450) WHERE id = 50;
        //   UPDATE scenario_i_mvcc.i5_high SET payload = repeat('b', 450) WHERE id = 50;
        //   SELECT split_part(ctid::text, ',', 1) AS blk FROM scenario_i_mvcc.i5_low  WHERE id = 50;
        //   SELECT split_part(ctid::text, ',', 1) AS blk FROM scenario_i_mvcc.i5_high WHERE id = 50;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("synchronize_seqscans", "off");
            for (String suffix : List.of("low", "high")) {
                s.execute("DROP TABLE IF EXISTS " + SCHEMA + ".i5_" + suffix);
            }
            s.execute("CREATE TABLE " + SCHEMA + ".i5_low  (id BIGINT PRIMARY KEY, payload TEXT) WITH (fillfactor = 60)");
            s.execute("CREATE TABLE " + SCHEMA + ".i5_high (id BIGINT PRIMARY KEY, payload TEXT) WITH (fillfactor = 100)");
            // Use a large payload so each page holds few rows, making the block-change
            // distinction between HOT and non-HOT obvious.
            for (String suffix : List.of("low", "high")) {
                s.execute("INSERT INTO " + SCHEMA + ".i5_" + suffix +
                        " SELECT g, repeat('a', 400) FROM generate_series(1, 500) g");
            }

            // Capture the block number of one representative tuple in each table.
            int sampleId = 50;
            String blockQuery = "SELECT split_part(ctid::text, ',', 1) AS blk FROM " +
                    SCHEMA + ".i5_%s WHERE id = " + sampleId;

            String lowBlkBefore  = fetchString(c, String.format(blockQuery, "low"));
            String highBlkBefore = fetchString(c, String.format(blockQuery, "high"));

            // UPDATE the non-indexed payload column on the sampled row.
            // For i5_low (ff=60) this must be HOT; for i5_high (ff=100) it cannot be HOT.
            s.execute("UPDATE " + SCHEMA + ".i5_low  SET payload = repeat('b', 450) WHERE id = " + sampleId);
            s.execute("UPDATE " + SCHEMA + ".i5_high SET payload = repeat('b', 450) WHERE id = " + sampleId);

            String lowBlkAfter  = fetchString(c, String.format(blockQuery, "low"));
            String highBlkAfter = fetchString(c, String.format(blockQuery, "high"));

            // ff=60: new tuple version should stay on the same page (HOT).
            if (!lowBlkBefore.equals(lowBlkAfter)) {
                throw new AssertionError(
                        "Expected HOT update to keep id=" + sampleId + " on block " +
                        lowBlkBefore + " (fillfactor=60) but it moved to " + lowBlkAfter);
            }
            // ff=100: new tuple version must move to a different page (non-HOT).
            if (highBlkBefore.equals(highBlkAfter)) {
                throw new AssertionError(
                        "Expected non-HOT update to move id=" + sampleId + " to a new block" +
                        " (fillfactor=100) but it stayed on " + highBlkBefore);
            }
        }
    }

    /** Fetch a single string value from the first row of a query. */
    private String fetchString(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getString(1);
        }
    }
}
