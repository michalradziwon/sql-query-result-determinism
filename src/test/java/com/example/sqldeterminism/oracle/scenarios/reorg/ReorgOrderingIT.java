package com.example.sqldeterminism.oracle.scenarios.reorg;

import com.example.sqldeterminism.oracle.support.*;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReorgOrderingIT extends OracleBaseIT {

    private static final String TABLE = "oe_heap";

    @BeforeEach
    void freshTable() throws SQLException {
        try (Connection c = newConnection()) {
            dropIfExists(c, TABLE);
            // Bigger row + bigger payload + interleaved DELETEs so that a small
            // ALTER MOVE on a single-extent segment doesn't trivially preserve order.
            OracleDataGenerator.createHeapTable(c, TABLE, 400, 10);
            OracleDataGenerator.insertConventional(c, TABLE, 20000, 7, 13L);
            // Two interleaved DELETE waves create sparse blocks that ALTER MOVE compacts.
            try (Statement s = c.createStatement()) {
                s.execute("DELETE FROM " + TABLE + " WHERE MOD(id, 3) = 0");
                s.execute("DELETE FROM " + TABLE + " WHERE MOD(id, 5) = 0");
                s.execute("COMMIT");
            }
            OracleDataGenerator.analyze(c, TABLE);
        }
    }

    @AfterAll
    void teardown() throws SQLException {
        try (Connection c = newConnection()) { dropIfExists(c, TABLE); }
    }

    /**
     * ALTER TABLE ... MOVE rebuilds the segment and assigns new rowids to
     * every row. The provable structural change is the ROWID set: every
     * pre-MOVE rowid is gone, every row has a fresh one. Scan-order change
     * is a consequence on most segments but not guaranteed on small,
     * single-extent tablespaces (e.g. Oracle Free's default SYSTEM tablespace),
     * where MOVE may rewrite the segment in the same FTS order. We therefore
     * assert the structural invariant (rowid set fully replaced).
     *
     * SQL executed:
     * <pre>
     *   SELECT ROWID FROM oe_heap                          -- before
     *   ALTER TABLE oe_heap MOVE
     *   SELECT ROWID FROM oe_heap                          -- after
     * </pre>
     *
     * @scenarioId OE1
     * @scenarioCategory O-E Reorganization
     * @scenarioPriority HIGH
     * @engine oracle
     * @mechanism ALTER TABLE MOVE rebuilds the segment; all rowids change.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/admin/managing-tables.html#GUID-E84FFA18-5D0D-4012-A7C1-42A50207F48B
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior No pre-MOVE rowid survives in the post-MOVE rowid set.
     * @reproducibility Mode 1 (pinned-plan).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait ~15-30s for "DATABASE IS READY TO USE!" in: docker logs oracle-free
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: build a sparsified heap (bigger payload + interleaved DELETEs leave
     * --         holes in many blocks, so ALTER MOVE has real compaction work to do).
     * DROP TABLE oe_heap PURGE;
     * CREATE TABLE oe_heap (
     *   id NUMBER PRIMARY KEY,
     *   v  NUMBER,
     *   payload VARCHAR2(400)
     * ) PCTFREE 10;
     * INSERT INTO oe_heap (id, v, payload)
     *   SELECT level, MOD(level, 7), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 20000;
     * DELETE FROM oe_heap WHERE MOD(id, 3) = 0;
     * DELETE FROM oe_heap WHERE MOD(id, 5) = 0;
     * COMMIT;
     * BEGIN
     *   DBMS_STATS.GATHER_TABLE_STATS(
     *     ownname =&gt; USER, tabname =&gt; 'OE_HEAP',
     *     estimate_percent =&gt; 100, method_opt =&gt; 'FOR ALL COLUMNS SIZE 1');
     * END;
     * /
     *
     * -- Step 2: snapshot the rowids BEFORE the rebuild
     * CREATE TABLE oe_rowids_before AS SELECT ROWIDTOCHAR(ROWID) AS r FROM oe_heap;
     * SELECT COUNT(*) AS rows_before FROM oe_rowids_before;
     *
     * -- Step 3: rebuild the segment in place. Every row gets a fresh physical address.
     * ALTER TABLE oe_heap MOVE;
     *
     * -- Step 4: snapshot the rowids AFTER and compare
     * CREATE TABLE oe_rowids_after AS SELECT ROWIDTOCHAR(ROWID) AS r FROM oe_heap;
     * SELECT COUNT(*) AS rows_after FROM oe_rowids_after;
     * SELECT COUNT(*) AS rowids_in_common
     *   FROM oe_rowids_before b JOIN oe_rowids_after a ON a.r = b.r;
     *
     * -- Expected: rows_before = rows_after, rowids_in_common = 0
     * -- (every pre-MOVE rowid is gone, every row carries a fresh one).
     *
     * -- Cleanup:
     * DROP TABLE oe_rowids_before PURGE;
     * DROP TABLE oe_rowids_after  PURGE;
     * </pre>
     */
    @Test
    @Tag("HIGH")
    void oe1_alter_table_move_changes_rowids() throws SQLException {
        try (Connection c = newConnection()) {
            java.util.Set<String> rowidsBefore = readRowids(c);
            try (Statement s = c.createStatement()) { s.execute("ALTER TABLE " + TABLE + " MOVE"); }
            java.util.Set<String> rowidsAfter = readRowids(c);
            assertThat(rowidsAfter).hasSize(rowidsBefore.size());
            java.util.Set<String> intersection = new java.util.HashSet<>(rowidsBefore);
            intersection.retainAll(rowidsAfter);
            assertThat(intersection).as("no rowid should survive ALTER MOVE").isEmpty();
        }
    }

    private java.util.Set<String> readRowids(Connection c) throws SQLException {
        java.util.Set<String> out = new java.util.HashSet<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT ROWIDTOCHAR(ROWID) FROM " + TABLE)) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    /**
     * SHRINK SPACE compacts a segment by moving rows toward the front; rowids
     * of moved rows change.
     *
     * SQL executed:
     * <pre>
     *   ALTER TABLE oe_heap ENABLE ROW MOVEMENT
     *   ALTER TABLE oe_heap SHRINK SPACE
     *   SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM oe_heap t
     * </pre>
     *
     * @scenarioId OE2
     * @scenarioCategory O-E Reorganization
     * @scenarioPriority MEDIUM
     * @engine oracle
     * @mechanism SHRINK SPACE relocates rows to the front; row movement required.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/admin/managing-space-for-schema-objects.html#GUID-37DF35E0-116B-4AAB-BFB3-DDBDBAB29BEB
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior Post-SHRINK scan order differs from pre-SHRINK on a sparsified table.
     * @reproducibility Mode 1 (pinned-plan).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait ~15-30s for "DATABASE IS READY TO USE!" in: docker logs oracle-free
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: build the same sparsified heap as OE1 (20000 rows, two DELETE waves)
     * DROP TABLE oe_heap PURGE;
     * CREATE TABLE oe_heap (
     *   id NUMBER PRIMARY KEY,
     *   v  NUMBER,
     *   payload VARCHAR2(400)
     * ) PCTFREE 10;
     * INSERT INTO oe_heap (id, v, payload)
     *   SELECT level, MOD(level, 7), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 20000;
     * DELETE FROM oe_heap WHERE MOD(id, 3) = 0;
     * DELETE FROM oe_heap WHERE MOD(id, 5) = 0;
     * COMMIT;
     * BEGIN
     *   DBMS_STATS.GATHER_TABLE_STATS(
     *     ownname =&gt; USER, tabname =&gt; 'OE_HEAP',
     *     estimate_percent =&gt; 100, method_opt =&gt; 'FOR ALL COLUMNS SIZE 1');
     * END;
     * /
     *
     * -- Step 2: capture the baseline full-scan order
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM oe_heap t;
     *
     * -- Step 3: SHRINK SPACE requires row movement. Enable it, then compact the segment.
     * --         Rows are relocated toward the front of the segment; HWM drops.
     * ALTER TABLE oe_heap ENABLE ROW MOVEMENT;
     * ALTER TABLE oe_heap SHRINK SPACE;
     *
     * -- Step 4: rescan with the same forced full-scan plan
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM oe_heap t;
     *
     * -- Expected: same multiset of ids (no rows added or removed), but the order
     * -- differs from the baseline because rows were moved to compact the segment.
     * </pre>
     */
    @Test
    @Tag("MEDIUM")
    void oe2_shrink_space_moves_rows_to_segment_front() throws SQLException {
        try (Connection c = newConnection()) {
            List<Long> before = scan(c);
            try (Statement s = c.createStatement()) {
                s.execute("ALTER TABLE " + TABLE + " ENABLE ROW MOVEMENT");
                s.execute("ALTER TABLE " + TABLE + " SHRINK SPACE");
            }
            List<Long> after = scan(c);
            assertThat(after).hasSameElementsAs(before);
            assertThat(after).isNotEqualTo(before);
        }
    }

    private List<Long> scan(Connection c) throws SQLException {
        List<Long> ids = new ArrayList<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT " + OracleHints.compose(OracleHints.fullRaw("t"), OracleHints.noParallelRaw("t")) + " id FROM " + TABLE + " t")) {
            while (rs.next()) ids.add(rs.getLong(1));
        }
        return ids;
    }
}
