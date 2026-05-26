package com.example.sqldeterminism.oracle.scenarios.full_table_scan;

import com.example.sqldeterminism.oracle.support.OracleBaseIT;
import com.example.sqldeterminism.oracle.support.OracleDataGenerator;
import com.example.sqldeterminism.oracle.support.OracleHints;
import com.example.sqldeterminism.support.OrderingCapture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Oracle Category O-A: Full table scan ordering.
 *
 * Each test method here is one Oracle scenario. See
 * docs/superpowers/specs/2026-05-25-oracle-row-order-test-suite-design.md
 * for the full catalog.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FullTableScanOrderingIT extends OracleBaseIT {

    private static final String TABLE = "oa_heap";

    @BeforeAll
    void setup() throws SQLException {
        try (Connection c = newConnection()) {
            dropIfExists(c, TABLE);
            OracleDataGenerator.createHeapTable(c, TABLE, 200, 10);
            OracleDataGenerator.insertConventional(c, TABLE, 10000, 32, 42L);
            OracleDataGenerator.analyze(c, TABLE);
        }
    }

    @AfterAll
    void teardown() throws SQLException {
        try (Connection c = newConnection()) { dropIfExists(c, TABLE); }
    }

    /**
     * Two TABLE ACCESS FULL scans of a freshly populated heap table emit the
     * same block-order row sequence: serial full scan reads every formatted
     * block under the high-water mark sequentially.
     *
     * SQL executed:
     * <pre>
     *   SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM oa_heap t
     * </pre>
     *
     * @scenarioId OA1
     * @scenarioCategory O-A Full Table Scan
     * @scenarioPriority HIGHEST
     * @engine oracle
     * @mechanism Serial TABLE ACCESS FULL reads formatted blocks below the HWM sequentially.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/tgsql/optimizer-access-paths.html#GUID-461E7071-2229-4F60-82E6-BC4F6FC8D23B
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior Same row sequence across two pinned-plan runs.
     * @reproducibility Mode 1 (pinned-plan deterministic).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait ~15-30s for "DATABASE IS READY TO USE!" in: docker logs oracle-free
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: drop any prior copy
     * DROP TABLE oa_heap PURGE;
     *
     * -- Step 2: create the heap table (PCTFREE 10, 200-byte payload)
     * CREATE TABLE oa_heap (
     *   id NUMBER PRIMARY KEY,
     *   v  NUMBER,
     *   payload VARCHAR2(200)
     * ) PCTFREE 10;
     *
     * -- Step 3: load 10000 deterministic rows (v in 0..31)
     * INSERT INTO oa_heap (id, v, payload)
     *   SELECT level, MOD(level, 32), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 10000;
     * COMMIT;
     *
     * -- Step 4: gather stats with 100% sample, no histograms
     * BEGIN
     *   DBMS_STATS.GATHER_TABLE_STATS(
     *     ownname =&gt; USER, tabname =&gt; 'OA_HEAP',
     *     estimate_percent =&gt; 100, method_opt =&gt; 'FOR ALL COLUMNS SIZE 1');
     * END;
     * /
     *
     * -- Step 5: force TABLE ACCESS FULL and capture the order twice
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM oa_heap t;
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM oa_heap t;
     *
     * -- Expected: both runs produce the same id sequence (block order below HWM).
     * </pre>
     */
    @Test
    @Tag("HIGHEST")
    void oa1_table_access_full_returns_block_order() throws SQLException {
        List<Long> first;
        List<Long> second;
        try (Connection c = newConnection()) {
            first = scan(c);
            second = scan(c);
        }
        assertThat(first).hasSize(10000);
        assertThat(second).isEqualTo(first);
    }

    /**
     * After DELETE + conventional INSERT, freed slots are reused below HWM,
     * so the new row sequence does NOT match the original insertion order.
     *
     * SQL executed:
     * <pre>
     *   DELETE FROM oa_heap WHERE MOD(id, 2) = 0
     *   INSERT INTO oa_heap (id, v, payload) VALUES (?, ?, ?)  -- 5000 new rows
     *   SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM oa_heap t
     * </pre>
     *
     * @scenarioId OA2
     * @scenarioCategory O-A Full Table Scan
     * @scenarioPriority HIGH
     * @engine oracle
     * @mechanism Freelist / ASSM puts new rows into freed slots below HWM.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/cncpt/logical-storage-structures.html#GUID-4AF2D61A-8675-4D48-97A4-B20F401ADA16
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior Output sequence after DELETE+INSERT does not equal the original PK ascending sequence.
     * @reproducibility Mode 1 (pinned-plan deterministic across the same data state).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait ~15-30s for "DATABASE IS READY TO USE!" in: docker logs oracle-free
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: prepare a freshly loaded heap table (same as OA1)
     * DROP TABLE oa_heap PURGE;
     * CREATE TABLE oa_heap (
     *   id NUMBER PRIMARY KEY,
     *   v  NUMBER,
     *   payload VARCHAR2(200)
     * ) PCTFREE 10;
     * INSERT INTO oa_heap (id, v, payload)
     *   SELECT level, MOD(level, 32), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 10000;
     * COMMIT;
     * BEGIN
     *   DBMS_STATS.GATHER_TABLE_STATS(
     *     ownname =&gt; USER, tabname =&gt; 'OA_HEAP',
     *     estimate_percent =&gt; 100, method_opt =&gt; 'FOR ALL COLUMNS SIZE 1');
     * END;
     * /
     *
     * -- Step 2: capture the baseline full-scan order (PK-ascending under fresh load)
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM oa_heap t;
     *
     * -- Step 3: delete every even-id row to open free slots inside existing blocks
     * DELETE FROM oa_heap WHERE MOD(id, 2) = 0;
     * COMMIT;
     *
     * -- Step 4: conventional-path INSERT of 5000 new rows (ids 10001..15000).
     * --         Conventional inserts use ASSM/freelists and land in freed slots
     * --         below the HWM rather than appending above it.
     * INSERT INTO oa_heap (id, v, payload)
     *   SELECT 10000 + level, MOD(10000 + level, 32), 'r'||(10000 + level)
     *   FROM dual CONNECT BY level &lt;= 5000;
     * COMMIT;
     *
     * -- Step 5: rescan with the same forced full-scan plan
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM oa_heap t;
     *
     * -- Expected: ids &gt; 10000 appear interleaved with the surviving odd ids
     * -- (not all at the tail), proving freelist reuse below the HWM.
     * </pre>
     */
    @Test
    @Tag("HIGH")
    void oa2_delete_then_insert_reuses_freed_slots_below_hwm() throws SQLException {
        try (Connection c = newConnection()) {
            // Capture baseline order (PK ascending under fresh load).
            List<Long> baseline = scan(c);
            // Delete even rows.
            try (Statement s = c.createStatement()) { s.execute("DELETE FROM " + TABLE + " WHERE MOD(id, 2) = 0"); }
            // Insert new rows with ids 10001..15000.
            try (java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO " + TABLE + " (id, v, payload) VALUES (?, ?, ?)")) {
                for (int i = 10001; i <= 15000; i++) {
                    ps.setInt(1, i); ps.setInt(2, i % 32); ps.setString(3, "r" + i); ps.addBatch();
                    if (i % 1000 == 0) ps.executeBatch();
                }
                ps.executeBatch();
            }
            List<Long> after = scan(c);
            assertThat(after).hasSize(baseline.size() / 2 + 5000);
            // The new ids 10001..15000 must NOT all appear at the end: many sit in slots freed by the DELETE.
            int lastIdx = after.size() - 5000;
            long maxIdInLeadingChunk = after.subList(0, lastIdx).stream().mapToLong(Long::longValue).max().orElse(0);
            assertThat(maxIdInLeadingChunk).isGreaterThan(10000L);
        }
    }

    private static List<Long> scan(Connection c) throws SQLException {
        List<Long> ids = new ArrayList<>(10000);
        String sql = "SELECT " + OracleHints.compose(OracleHints.fullRaw("t"), OracleHints.noParallelRaw("t")) + " id FROM " + TABLE + " t";
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) ids.add(rs.getLong(1));
        }
        return ids;
    }
}
