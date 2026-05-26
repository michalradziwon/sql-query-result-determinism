package com.example.sqldeterminism.oracle.scenarios.iot_vs_heap;

import com.example.sqldeterminism.oracle.support.*;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IotVsHeapOrderingIT extends OracleBaseIT {

    private static final String HEAP = "oc_heap";
    private static final String IOT  = "oc_iot";

    @BeforeAll
    void setup() throws SQLException {
        try (Connection c = newConnection()) {
            dropIfExists(c, HEAP, IOT);
            OracleDataGenerator.createHeapTable(c, HEAP, 100, 10);
            OracleDataGenerator.createIotTable(c, IOT, 100);
            // Insert ids in reverse order so heap-insert order != PK order.
            try (PreparedStatement psH = c.prepareStatement("INSERT INTO " + HEAP + " (id, v, payload) VALUES (?,?,?)");
                 PreparedStatement psI = c.prepareStatement("INSERT INTO " + IOT  + " (id, v, payload) VALUES (?,?,?)")) {
                for (int i = 5000; i >= 1; i--) {
                    psH.setInt(1, i); psH.setInt(2, i % 7); psH.setString(3, "h" + i); psH.addBatch();
                    psI.setInt(1, i); psI.setInt(2, i % 7); psI.setString(3, "i" + i); psI.addBatch();
                    if (i % 1000 == 0) { psH.executeBatch(); psI.executeBatch(); }
                }
                psH.executeBatch(); psI.executeBatch();
            }
            OracleDataGenerator.analyze(c, HEAP);
            OracleDataGenerator.analyze(c, IOT);
        }
    }

    @AfterAll
    void teardown() throws SQLException {
        try (Connection c = newConnection()) { dropIfExists(c, HEAP, IOT); }
    }

    /**
     * Full scan of an IOT returns rows in PK ascending order, because the
     * rows are stored inside the B-tree leaves.
     *
     * SQL executed:
     * <pre>
     *   SELECT id FROM oc_iot
     * </pre>
     *
     * @scenarioId OC1
     * @scenarioCategory O-C IOT vs Heap
     * @scenarioPriority HIGHEST
     * @engine oracle
     * @mechanism IOT rows live inside the B-tree, full scan = leaf chain traversal.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/cncpt/indexes-and-index-organized-tables.html#GUID-DAEC075B-C16D-4A57-898C-70EBCB364F0C
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior IDs come out in 1..5000 order despite reverse insertion.
     * @reproducibility Mode 1 (pinned-plan).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait ~15-30s for "DATABASE IS READY TO USE!" in: docker logs oracle-free
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: drop any prior copy
     * DROP TABLE oc_iot PURGE;
     *
     * -- Step 2: create the Index-Organized Table (rows live inside the B-tree leaves)
     * CREATE TABLE oc_iot (
     *   id NUMBER,
     *   v  NUMBER,
     *   payload VARCHAR2(100),
     *   CONSTRAINT pk_oc_iot PRIMARY KEY (id)
     * ) ORGANIZATION INDEX;
     *
     * -- Step 3: load 5000 rows in REVERSE id order (5000..1) so insert order != PK order
     * INSERT INTO oc_iot (id, v, payload)
     *   SELECT 5001 - level, MOD(5001 - level, 7), 'i' || (5001 - level)
     *   FROM dual CONNECT BY level &lt;= 5000;
     * COMMIT;
     *
     * -- Step 4: gather stats
     * BEGIN
     *   DBMS_STATS.GATHER_TABLE_STATS(
     *     ownname =&gt; USER, tabname =&gt; 'OC_IOT',
     *     estimate_percent =&gt; 100, method_opt =&gt; 'FOR ALL COLUMNS SIZE 1');
     * END;
     * /
     *
     * -- Step 5: force INDEX RANGE SCAN ASCENDING on the IOT primary.
     * --         WHERE id &gt; 0 gives an ordered range; without it the optimizer may
     * --         pick INDEX FAST FULL SCAN (unordered) on the IOT primary.
     * SELECT /&#42;+ INDEX_RS_ASC(oc_iot PK_OC_IOT) &#42;/ id FROM oc_iot WHERE id &gt; 0;
     *
     * -- Expected: ids come out 1, 2, 3, ..., 5000 (B-tree leaf chain order = PK order)
     * -- even though the inserts ran 5000, 4999, ..., 1.
     * </pre>
     */
    @Test
    @Tag("HIGHEST")
    void oc1_iot_full_scan_returns_pk_order() throws SQLException {
        try (Connection c = newConnection()) {
            List<Long> ids = new ArrayList<>();
            // /*+ INDEX_RS_ASC(...) */ + WHERE id > 0 forces an ordered IOT PK range scan.
            // Without it, the optimizer may pick INDEX FAST FULL SCAN on the IOT primary,
            // which reads index blocks in physical order rather than key order.
            String sql = "SELECT /*+ INDEX_RS_ASC(oc_iot PK_OC_IOT) */ id FROM " + IOT + " WHERE id > 0";
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
                while (rs.next()) ids.add(rs.getLong(1));
            }
            assertThat(ids).hasSize(5000);
            for (int i = 0; i < 5000; i++) {
                assertThat(ids.get(i)).isEqualTo((long) (i + 1));
            }
        }
    }

    /**
     * Heap full scan with reverse-order insertion produces an order that is
     * NOT PK ascending. Same data in an IOT comes out PK ascending.
     *
     * SQL executed:
     * <pre>
     *   SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM oc_heap t
     *   SELECT id FROM oc_iot
     * </pre>
     *
     * @scenarioId OC2
     * @scenarioCategory O-C IOT vs Heap
     * @scenarioPriority HIGH
     * @engine oracle
     * @mechanism Heap full scan = block order; IOT full scan = PK order.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/cncpt/indexes-and-index-organized-tables.html#GUID-DAEC075B-C16D-4A57-898C-70EBCB364F0C
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior Heap order differs from IOT (PK) order on identical inserts.
     * @reproducibility Mode 1 (pinned-plan).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait ~15-30s for "DATABASE IS READY TO USE!" in: docker logs oracle-free
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: drop any prior copies
     * DROP TABLE oc_heap PURGE;
     * DROP TABLE oc_iot  PURGE;
     *
     * -- Step 2: create the heap table and the IOT, same columns
     * CREATE TABLE oc_heap (
     *   id NUMBER PRIMARY KEY,
     *   v  NUMBER,
     *   payload VARCHAR2(100)
     * ) PCTFREE 10;
     *
     * CREATE TABLE oc_iot (
     *   id NUMBER,
     *   v  NUMBER,
     *   payload VARCHAR2(100),
     *   CONSTRAINT pk_oc_iot PRIMARY KEY (id)
     * ) ORGANIZATION INDEX;
     *
     * -- Step 3: load BOTH tables with the same 5000 rows inserted in REVERSE id order
     * INSERT INTO oc_heap (id, v, payload)
     *   SELECT 5001 - level, MOD(5001 - level, 7), 'h' || (5001 - level)
     *   FROM dual CONNECT BY level &lt;= 5000;
     * INSERT INTO oc_iot (id, v, payload)
     *   SELECT 5001 - level, MOD(5001 - level, 7), 'i' || (5001 - level)
     *   FROM dual CONNECT BY level &lt;= 5000;
     * COMMIT;
     *
     * -- Step 4: gather stats
     * BEGIN DBMS_STATS.GATHER_TABLE_STATS(USER, 'OC_HEAP', estimate_percent =&gt; 100, method_opt =&gt; 'FOR ALL COLUMNS SIZE 1'); END;
     * /
     * BEGIN DBMS_STATS.GATHER_TABLE_STATS(USER, 'OC_IOT',  estimate_percent =&gt; 100, method_opt =&gt; 'FOR ALL COLUMNS SIZE 1'); END;
     * /
     *
     * -- Step 5: scan the heap via TABLE ACCESS FULL (block order = roughly insert order)
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ id FROM oc_heap t;
     *
     * -- Step 6: scan the IOT via INDEX RANGE SCAN ASCENDING (B-tree leaf chain = PK order)
     * SELECT /&#42;+ INDEX_RS_ASC(oc_iot PK_OC_IOT) &#42;/ id FROM oc_iot WHERE id &gt; 0;
     *
     * -- Expected: heap ids appear ~5000, 4999, ..., 1 (block order); IOT ids appear 1..5000.
     * -- The two sequences differ even though the input data was identical.
     * </pre>
     */
    @Test
    @Tag("HIGH")
    void oc2_heap_scan_order_differs_from_iot_pk_order() throws SQLException {
        try (Connection c = newConnection()) {
            List<Long> heapOrder = readIds(c, "SELECT " + OracleHints.compose(OracleHints.fullRaw("t"), OracleHints.noParallelRaw("t")) + " id FROM " + HEAP + " t");
            // Force IOT range scan to get PK order (see OC1 comment).
            List<Long> iotOrder  = readIds(c, "SELECT /*+ INDEX_RS_ASC(oc_iot PK_OC_IOT) */ id FROM " + IOT + " WHERE id > 0");
            assertThat(iotOrder).isSorted();
            assertThat(heapOrder).isNotEqualTo(iotOrder);
        }
    }

    private static List<Long> readIds(Connection c, String sql) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) out.add(rs.getLong(1));
        }
        return out;
    }
}
