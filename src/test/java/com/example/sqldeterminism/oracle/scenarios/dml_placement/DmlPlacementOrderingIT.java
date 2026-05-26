package com.example.sqldeterminism.oracle.scenarios.dml_placement;

import com.example.sqldeterminism.oracle.support.*;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DmlPlacementOrderingIT extends OracleBaseIT {

    private static final String TABLE = "od_heap";

    @BeforeEach
    void freshTable() throws SQLException {
        try (Connection c = newConnection()) {
            dropIfExists(c, TABLE);
            OracleDataGenerator.createHeapTable(c, TABLE, 100, 0); // PCTFREE 0 forces row migration on updates
            OracleDataGenerator.insertConventional(c, TABLE, 3000, 8, 11L);
            OracleDataGenerator.analyze(c, TABLE);
        }
    }

    @AfterAll
    void teardown() throws SQLException {
        try (Connection c = newConnection()) { dropIfExists(c, TABLE); }
    }

    /**
     * Direct-path INSERT /&#42;+ APPEND &#42;/ writes new rows above the
     * existing high-water mark, so a subsequent full scan emits the original
     * rows first and the appended rows last.
     *
     * SQL executed:
     * <pre>
     *   COMMIT
     *   INSERT /&#42;+ APPEND &#42;/ INTO od_heap (id, v, payload) SELECT id+10000, v, payload FROM od_heap
     *   COMMIT
     *   SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM od_heap t
     * </pre>
     *
     * @scenarioId OD1
     * @scenarioCategory O-D DML Placement
     * @scenarioPriority HIGH
     * @engine oracle
     * @mechanism Direct-path INSERT bypasses buffer cache and appends above HWM.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/admin/managing-tables.html#GUID-134D6EB6-219E-4820-AB54-8C60067A8F0F
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior In the post-APPEND scan, the appended ids (>10000) cluster at the tail.
     * @reproducibility Mode 1 (pinned-plan).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait ~15-30s for "DATABASE IS READY TO USE!" in: docker logs oracle-free
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: drop any prior copy
     * DROP TABLE od_heap PURGE;
     *
     * -- Step 2: create the heap table with PCTFREE 0 and load 3000 rows (ids 1..3000)
     * CREATE TABLE od_heap (
     *   id NUMBER PRIMARY KEY,
     *   v  NUMBER,
     *   payload VARCHAR2(100)
     * ) PCTFREE 0;
     * INSERT INTO od_heap (id, v, payload)
     *   SELECT level, MOD(level, 8), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 3000;
     * COMMIT;
     * BEGIN
     *   DBMS_STATS.GATHER_TABLE_STATS(
     *     ownname =&gt; USER, tabname =&gt; 'OD_HEAP',
     *     estimate_percent =&gt; 100, method_opt =&gt; 'FOR ALL COLUMNS SIZE 1');
     * END;
     * /
     *
     * -- Step 3: direct-path INSERT (APPEND).
     * --         Bypasses the buffer cache and writes new blocks ABOVE the current HWM.
     * --         APPEND requires the segment to be committed before it can be read in
     * --         the same session, so make sure no open transaction blocks it.
     * COMMIT;
     * INSERT /&#42;+ APPEND &#42;/ INTO od_heap (id, v, payload)
     *   SELECT id + 10000, v, payload FROM od_heap;
     * COMMIT;
     *
     * -- Step 4: full-scan the table; the appended block range sits at the tail
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM od_heap t;
     *
     * -- Expected: the first ~3000 rows have id in 1..3000 (original block range);
     * -- the last ~3000 rows all have id &gt; 10000 (the direct-path block range above HWM).
     * </pre>
     */
    @Test
    @Tag("HIGH")
    void od1_direct_path_append_appends_above_hwm() throws SQLException {
        try (Connection c = newConnection()) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("COMMIT");
                s.execute("INSERT /*+ APPEND */ INTO " + TABLE + " (id, v, payload) "
                    + "SELECT id+10000, v, payload FROM " + TABLE);
                c.commit();
            }
            c.setAutoCommit(true);
            List<Long> ids = new ArrayList<>();
            try (Statement s = c.createStatement();
                 ResultSet rs = s.executeQuery("SELECT " + OracleHints.compose(OracleHints.fullRaw("t"), OracleHints.noParallelRaw("t")) + " id FROM " + TABLE + " t")) {
                while (rs.next()) ids.add(rs.getLong(1));
            }
            assertThat(ids).hasSize(6000);
            // The last 3000 ids should all be > 10000 (appended block).
            for (int i = 3000; i < 6000; i++) {
                assertThat(ids.get(i)).isGreaterThan(10000L);
            }
        }
    }

    /**
     * An UPDATE that grows a row beyond the free space in its current block
     * causes row migration: the row is moved to a new block and the original
     * block holds a forwarding pointer. Full scan visits the migrated row at
     * its new location, so the observed scan order changes.
     *
     * SQL executed:
     * <pre>
     *   UPDATE od_heap SET payload = RPAD('X', 100, 'X') WHERE MOD(id, 3) = 0
     *   COMMIT
     *   SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM od_heap t
     * </pre>
     *
     * @scenarioId OD2
     * @scenarioCategory O-D DML Placement
     * @scenarioPriority MEDIUM
     * @engine oracle
     * @mechanism Row migration leaves a forwarding pointer; scan order shifts.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/cncpt/logical-storage-structures.html#GUID-49D4E586-57BF-4310-9EE9-2DD54108E651
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior Scan order after the migration UPDATE differs from baseline.
     * @reproducibility Mode 1 (pinned-plan).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait ~15-30s for "DATABASE IS READY TO USE!" in: docker logs oracle-free
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: build a heap with PCTFREE 0 (no spare in-block growth space).
     * --         This forces UPDATE-driven row growth to migrate rows to new blocks.
     * DROP TABLE od_heap PURGE;
     * CREATE TABLE od_heap (
     *   id NUMBER PRIMARY KEY,
     *   v  NUMBER,
     *   payload VARCHAR2(100)
     * ) PCTFREE 0;
     * INSERT INTO od_heap (id, v, payload)
     *   SELECT level, MOD(level, 8), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 3000;
     * COMMIT;
     * BEGIN
     *   DBMS_STATS.GATHER_TABLE_STATS(
     *     ownname =&gt; USER, tabname =&gt; 'OD_HEAP',
     *     estimate_percent =&gt; 100, method_opt =&gt; 'FOR ALL COLUMNS SIZE 1');
     * END;
     * /
     *
     * -- Step 2: capture the baseline full-scan order
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM od_heap t;
     *
     * -- Step 3: enlarge ~1/3 of the rows. Their payload jumps from ~10 bytes to 100,
     * --         which (with PCTFREE 0) doesn't fit in place, so each grown row migrates
     * --         to a new block and the original slot keeps a forwarding rowid.
     * UPDATE od_heap SET payload = RPAD('X', 100, 'X') WHERE MOD(id, 3) = 0;
     * COMMIT;
     *
     * -- Step 4: rescan with the same forced full-scan plan
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM od_heap t;
     *
     * -- Optional: confirm migrations took place
     * BEGIN DBMS_STATS.GATHER_TABLE_STATS(USER, 'OD_HEAP'); END;
     * /
     * SELECT chain_cnt FROM user_tables WHERE table_name = 'OD_HEAP';
     *
     * -- Expected: the post-UPDATE id sequence differs from the baseline because
     * -- migrated rows are now visited at their new block locations.
     * </pre>
     */
    @Test
    @Tag("MEDIUM")
    void od2_row_migration_changes_scan_order() throws SQLException {
        try (Connection c = newConnection()) {
            List<Long> baseline = scan(c);
            try (Statement s = c.createStatement()) {
                s.execute("UPDATE " + TABLE + " SET payload = RPAD('X', 100, 'X') WHERE MOD(id, 3) = 0");
            }
            List<Long> after = scan(c);
            assertThat(after).hasSize(baseline.size());
            assertThat(after).isNotEqualTo(baseline);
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
