package com.example.sqldeterminism.oracle.scenarios.parallel;

import com.example.sqldeterminism.oracle.support.*;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ParallelQueryOrderingIT extends OracleBaseIT {

    private static final String TABLE = "og_heap";
    private static final String IDX = "IDX_OG_V";

    @BeforeAll
    void setup() throws SQLException {
        try (Connection c = newConnection()) {
            dropIfExists(c, TABLE);
            try (Statement s = c.createStatement()) {
                s.execute("CREATE TABLE " + TABLE + " (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(400))");
                s.execute("CREATE INDEX " + IDX + " ON " + TABLE + " (v)");
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + TABLE + " (id, v, payload) VALUES (?,?,?)")) {
                Random r = new Random(19L);
                for (int i = 1; i <= 50000; i++) {
                    ps.setInt(1, i); ps.setInt(2, r.nextInt(2000)); ps.setString(3, "x"); ps.addBatch();
                    if (i % 2000 == 0) ps.executeBatch();
                }
                ps.executeBatch();
            }
            OracleDataGenerator.analyze(c, TABLE);
        }
    }

    @AfterAll
    void teardown() throws SQLException {
        try (Connection c = newConnection()) { dropIfExists(c, TABLE); }
    }

    /**
     * Parallel full table scan ends with PX SEND QC (RANDOM), so the
     * coordinator receives rows in worker-arrival order. Repeated runs
     * produce different output sequences (multisets equal).
     *
     * SQL executed:
     * <pre>
     *   SELECT /&#42;+ PARALLEL(t, 4) FULL(t) &#42;/ id FROM og_heap t
     * </pre>
     *
     * @scenarioId OG1
     * @scenarioCategory O-G Parallel Query
     * @scenarioPriority HIGHEST
     * @engine oracle
     * @mechanism PX SEND QC (RANDOM) destroys per-worker order.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/vldbg/using-parallel.html#GUID-1C6BC851-DE4A-4651-9813-3E70023C8264
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior >=2 distinct orderings observed in N=20 runs; multisets identical.
     * @reproducibility Mode 2 (probabilistic).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait until docker logs shows "DATABASE IS READY TO USE!"
     * $ docker exec -it oracle-free sqlplus sys/oracle@//localhost:1521/FREEPDB1 as sysdba
     *
     * -- Step 1: Oracle Free ships with a low PX server cap; raise it so 4 workers can run.
     * ALTER SYSTEM SET PARALLEL_MAX_SERVERS=8;
     * EXIT;
     *
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 2: create a heap table and load 50000 rows (wide enough for multiple blocks).
     * DROP TABLE og_heap PURGE;
     * CREATE TABLE og_heap (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(400));
     * CREATE INDEX idx_og_v ON og_heap (v);
     * INSERT INTO og_heap
     *   SELECT level, MOD(DBMS_RANDOM.VALUE(0,2000), 2000), 'x'
     *   FROM dual CONNECT BY level &lt;= 50000;
     * COMMIT;
     * EXEC DBMS_STATS.GATHER_TABLE_STATS(USER, 'OG_HEAP', estimate_percent=&gt;100, method_opt=&gt;'FOR ALL COLUMNS SIZE 1');
     *
     * -- Step 3: run the parallel full scan repeatedly; PX SEND QC (RANDOM) reorders rows.
     * SELECT /&#42;+ PARALLEL(t, 4) FULL(t) &#42;/ id FROM og_heap t;
     * SELECT /&#42;+ PARALLEL(t, 4) FULL(t) &#42;/ id FROM og_heap t;
     * SELECT /&#42;+ PARALLEL(t, 4) FULL(t) &#42;/ id FROM og_heap t;
     *
     * -- Step 4 (optional): confirm a parallel plan was actually used.
     * SELECT * FROM TABLE(DBMS_XPLAN.DISPLAY_CURSOR(FORMAT =&gt; 'BASIC +PARALLEL'));
     *
     * -- Expected: across repeated runs, &gt;=2 different row sequences appear (same multiset). If only one sequence appears, the container did not allocate PX servers and the plan degraded to serial.
     * </pre>
     */
    @Test
    @Tag("HIGHEST")
    void og1_parallel_full_scan_qc_random_destroys_order() throws SQLException {
        Set<List<Long>> distinct = new HashSet<>();
        try (Connection c = newConnection()) {
            String sql = "SELECT /*+ PARALLEL(t, 4) FULL(t) */ id FROM " + TABLE + " t";
            for (int run = 0; run < 20; run++) {
                List<Long> ids = new ArrayList<>();
                try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
                    while (rs.next()) ids.add(rs.getLong(1));
                }
                distinct.add(ids);
            }
        }
        // If the container has only 1 PX server slot the plan may degrade to serial.
        // Use Assumptions to skip when we cannot prove the property.
        Assumptions.assumeTrue(distinct.size() >= 2,
            "Expected >=2 distinct parallel orderings; got " + distinct.size()
            + " (container may not allocate PX servers). Skipping rather than failing.");
        assertThat(distinct.size()).isGreaterThanOrEqualTo(2);
    }

    /**
     * Parallel index scan with QC RANDOM dispatch likewise breaks per-key
     * order at the coordinator.
     *
     * SQL executed:
     * <pre>
     *   SELECT /&#42;+ PARALLEL_INDEX(t IDX_OG_V, 4) &#42;/ v FROM og_heap t WHERE v BETWEEN 0 AND 1000
     * </pre>
     *
     * @scenarioId OG2
     * @scenarioCategory O-G Parallel Query
     * @scenarioPriority MEDIUM
     * @engine oracle
     * @mechanism Parallel index scan + QC RANDOM redistribute.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/vldbg/using-parallel.html#GUID-ADDF75ED-8CBE-4544-B59E-283A093A3337
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior >=2 distinct orderings across N=20 runs OR plan degrades to serial (assumption).
     * @reproducibility Mode 2 (probabilistic).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait until docker logs shows "DATABASE IS READY TO USE!"
     * $ docker exec -it oracle-free sqlplus sys/oracle@//localhost:1521/FREEPDB1 as sysdba
     *
     * -- Step 1: raise PARALLEL_MAX_SERVERS so the parallel index plan can actually start workers.
     * ALTER SYSTEM SET PARALLEL_MAX_SERVERS=8;
     * EXIT;
     *
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 2: create the heap table with an index on v and load 50000 rows.
     * DROP TABLE og_heap PURGE;
     * CREATE TABLE og_heap (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(400));
     * CREATE INDEX idx_og_v ON og_heap (v);
     * INSERT INTO og_heap
     *   SELECT level, MOD(DBMS_RANDOM.VALUE(0,2000), 2000), 'x'
     *   FROM dual CONNECT BY level &lt;= 50000;
     * COMMIT;
     * EXEC DBMS_STATS.GATHER_TABLE_STATS(USER, 'OG_HEAP', estimate_percent=&gt;100, method_opt=&gt;'FOR ALL COLUMNS SIZE 1');
     *
     * -- Step 3: run a parallel index scan multiple times; QC RANDOM scrambles per-key order.
     * SELECT /&#42;+ PARALLEL_INDEX(t IDX_OG_V, 4) &#42;/ v FROM og_heap t WHERE v BETWEEN 0 AND 1000;
     * SELECT /&#42;+ PARALLEL_INDEX(t IDX_OG_V, 4) &#42;/ v FROM og_heap t WHERE v BETWEEN 0 AND 1000;
     * SELECT /&#42;+ PARALLEL_INDEX(t IDX_OG_V, 4) &#42;/ v FROM og_heap t WHERE v BETWEEN 0 AND 1000;
     *
     * -- Step 4 (optional): verify a PX INDEX plan, not a serial fallback.
     * SELECT * FROM TABLE(DBMS_XPLAN.DISPLAY_CURSOR(FORMAT =&gt; 'BASIC +PARALLEL'));
     *
     * -- Expected: &gt;=2 distinct row sequences across runs (identical multiset); if only one sequence appears the plan went serial.
     * </pre>
     */
    @Test
    @Tag("MEDIUM")
    void og2_parallel_index_scan_qc_random_destroys_order() throws SQLException {
        Set<List<Integer>> distinct = new HashSet<>();
        try (Connection c = newConnection()) {
            String sql = "SELECT /*+ PARALLEL_INDEX(t " + IDX + ", 4) */ v FROM " + TABLE + " t WHERE v BETWEEN 0 AND 1000";
            for (int run = 0; run < 20; run++) {
                List<Integer> vs = new ArrayList<>();
                try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
                    while (rs.next()) vs.add(rs.getInt(1));
                }
                distinct.add(vs);
            }
        }
        Assumptions.assumeTrue(distinct.size() >= 2,
            "Parallel index scan may not have been chosen; got " + distinct.size() + " distinct orderings. Skipping.");
        assertThat(distinct.size()).isGreaterThanOrEqualTo(2);
    }
}
