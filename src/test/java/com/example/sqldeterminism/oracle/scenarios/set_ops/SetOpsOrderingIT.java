package com.example.sqldeterminism.oracle.scenarios.set_ops;

import com.example.sqldeterminism.oracle.support.*;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SetOpsOrderingIT extends OracleBaseIT {

    private static final String TABLE = "oh_heap";

    @BeforeAll
    void setup() throws SQLException {
        try (Connection c = newConnection()) {
            dropIfExists(c, TABLE);
            OracleDataGenerator.createHeapTable(c, TABLE, 50, 10);
            OracleDataGenerator.insertConventional(c, TABLE, 2000, 50, 23L);
            OracleDataGenerator.analyze(c, TABLE);
        }
    }

    @AfterAll
    void teardown() throws SQLException {
        try (Connection c = newConnection()) { dropIfExists(c, TABLE); }
    }

    /**
     * UNION with HASH UNIQUE (10g+) is NOT a sorted operation. UNION with
     * SORT UNIQUE returns rows in sort order. We force each plan via session
     * GUC and compare.
     *
     * Note: forces the plan via the undocumented session parameter
     * {@code _gby_hash_aggregation_enabled}. This parameter is officially documented
     * as controlling HASH GROUP BY; its observed effect on the UNION DISTINCT
     * HASH UNIQUE vs SORT UNIQUE choice in 23ai is community-confirmed but not
     * in the SQL Tuning Guide. Treat the assertion as a heuristic, not a contract.
     *
     * SQL executed:
     * <pre>
     *   ALTER SESSION SET "_gby_hash_aggregation_enabled" = FALSE  -- pushes UNION toward SORT UNIQUE
     *   SELECT v FROM oh_heap WHERE id &lt; 100 UNION SELECT v FROM oh_heap WHERE id BETWEEN 1000 AND 1100
     *   ALTER SESSION SET "_gby_hash_aggregation_enabled" = TRUE
     *   SELECT v FROM oh_heap WHERE id &lt; 100 UNION SELECT v FROM oh_heap WHERE id BETWEEN 1000 AND 1100
     * </pre>
     *
     * @scenarioId OH1
     * @scenarioCategory O-H Set Operations
     * @scenarioPriority HIGH
     * @engine oracle
     * @mechanism SORT UNIQUE (sorted) vs HASH UNIQUE (unordered).
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/sqlrf/The-UNION-ALL-INTERSECT-MINUS-Operators.html
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior Output of the sort-forced plan is sorted; hash-forced plan is not always sorted.
     * @reproducibility Mode 1 (two pinned plans).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait until docker logs shows "DATABASE IS READY TO USE!"
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: build the heap table backing both UNION branches.
     * DROP TABLE oh_heap PURGE;
     * CREATE TABLE oh_heap (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(50)) PCTFREE 10;
     * INSERT INTO oh_heap
     *   SELECT level, MOD(DBMS_RANDOM.VALUE(0,50), 50), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 2000;
     * COMMIT;
     * EXEC DBMS_STATS.GATHER_TABLE_STATS(USER, 'OH_HEAP', estimate_percent=&gt;100, method_opt=&gt;'FOR ALL COLUMNS SIZE 1');
     *
     * -- Step 2: disable HASH aggregation (NOTE: undocumented param; community-confirmed for 23ai) to push UNION toward SORT UNIQUE.
     * ALTER SESSION SET "_gby_hash_aggregation_enabled" = FALSE;
     *
     * -- Step 3: run UNION; output should arrive in sort order.
     * SELECT v FROM oh_heap WHERE id &lt; 100
     * UNION
     * SELECT v FROM oh_heap WHERE id BETWEEN 1000 AND 1100;
     *
     * -- Step 4: re-enable HASH aggregation so the optimizer can pick HASH UNIQUE.
     * ALTER SESSION SET "_gby_hash_aggregation_enabled" = TRUE;
     *
     * -- Step 5: run the same UNION; HASH UNIQUE output is not guaranteed to be sorted.
     * SELECT v FROM oh_heap WHERE id &lt; 100
     * UNION
     * SELECT v FROM oh_heap WHERE id BETWEEN 1000 AND 1100;
     *
     * -- Expected: same multiset both runs; SORT UNIQUE output is sorted, HASH UNIQUE output usually is not.
     * </pre>
     */
    @Test
    @Tag("HIGH")
    void oh1_union_hash_unique_vs_sort_unique_order() throws SQLException {
        try (Connection c = newConnection()) {
            String q = "SELECT v FROM " + TABLE + " WHERE id < 100 UNION SELECT v FROM " + TABLE + " WHERE id BETWEEN 1000 AND 1100";
            try (Statement s = c.createStatement()) { s.execute("ALTER SESSION SET \"_gby_hash_aggregation_enabled\" = FALSE"); }
            List<Integer> sorted = readInts(c, q);
            try (Statement s = c.createStatement()) { s.execute("ALTER SESSION SET \"_gby_hash_aggregation_enabled\" = TRUE"); }
            List<Integer> maybeUnsorted = readInts(c, q);
            assertThat(sorted).isSorted();
            assertThat(maybeUnsorted).hasSameElementsAs(sorted);
        }
    }

    /**
     * UNION ALL is never sorted - it concatenates branch outputs in plan
     * order. Output is identical to concatenating the two branches.
     *
     * SQL executed:
     * <pre>
     *   SELECT v FROM oh_heap WHERE id &lt; 50
     *   UNION ALL
     *   SELECT v FROM oh_heap WHERE id BETWEEN 1000 AND 1050
     * </pre>
     *
     * @scenarioId OH2
     * @scenarioCategory O-H Set Operations
     * @scenarioPriority MEDIUM
     * @engine oracle
     * @mechanism UNION ALL = branch-concat, no implicit sort.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/sqlrf/The-UNION-ALL-INTERSECT-MINUS-Operators.html
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior Output of UNION ALL equals concat of branches (in branch order).
     * @reproducibility Mode 1 (pinned-plan).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait until docker logs shows "DATABASE IS READY TO USE!"
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: build the heap table.
     * DROP TABLE oh_heap PURGE;
     * CREATE TABLE oh_heap (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(50)) PCTFREE 10;
     * INSERT INTO oh_heap
     *   SELECT level, MOD(DBMS_RANDOM.VALUE(0,50), 50), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 2000;
     * COMMIT;
     * EXEC DBMS_STATS.GATHER_TABLE_STATS(USER, 'OH_HEAP', estimate_percent=&gt;100, method_opt=&gt;'FOR ALL COLUMNS SIZE 1');
     *
     * -- Step 2: capture the left branch in isolation.
     * SELECT v FROM oh_heap WHERE id &lt; 50;
     *
     * -- Step 3: capture the right branch in isolation.
     * SELECT v FROM oh_heap WHERE id BETWEEN 1000 AND 1050;
     *
     * -- Step 4: run the UNION ALL combination of both branches.
     * SELECT v FROM oh_heap WHERE id &lt; 50
     * UNION ALL
     * SELECT v FROM oh_heap WHERE id BETWEEN 1000 AND 1050;
     *
     * -- Expected: Step 4 output is exactly Step 2 output followed by Step 3 output (no sort, no dedup).
     * </pre>
     */
    @Test
    @Tag("MEDIUM")
    void oh2_union_all_does_not_sort() throws SQLException {
        try (Connection c = newConnection()) {
            String qLeft  = "SELECT v FROM " + TABLE + " WHERE id < 50";
            String qRight = "SELECT v FROM " + TABLE + " WHERE id BETWEEN 1000 AND 1050";
            List<Integer> combined = readInts(c, qLeft + " UNION ALL " + qRight);
            List<Integer> left = readInts(c, qLeft);
            List<Integer> right = readInts(c, qRight);
            List<Integer> expected = new ArrayList<>(left); expected.addAll(right);
            assertThat(combined).isEqualTo(expected);
        }
    }

    private List<Integer> readInts(Connection c, String sql) throws SQLException {
        List<Integer> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) { while (rs.next()) out.add(rs.getInt(1)); }
        return out;
    }
}
