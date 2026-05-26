package com.example.sqldeterminism.oracle.scenarios.top_n;

import com.example.sqldeterminism.oracle.support.*;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TopNOrderingIT extends OracleBaseIT {

    private static final String TABLE = "oi_heap";
    private static final String IDX = "IDX_OI_V";

    @BeforeAll
    void setup() throws SQLException {
        try (Connection c = newConnection()) {
            dropIfExists(c, TABLE);
            try (Statement s = c.createStatement()) {
                s.execute("CREATE TABLE " + TABLE + " (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(50))");
                s.execute("CREATE INDEX " + IDX + " ON " + TABLE + " (v)");
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + TABLE + " (id, v, payload) VALUES (?,?,?)")) {
                Random r = new Random(29L);
                for (int i = 1; i <= 3000; i++) {
                    ps.setInt(1, i); ps.setInt(2, r.nextInt(50)); ps.setString(3, "p" + i); ps.addBatch();
                    if (i % 1000 == 0) ps.executeBatch();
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
     * WHERE ROWNUM &lt;= K without ORDER BY picks whatever K rows the access
     * path emits first. Forcing INDEX vs FULL produces different K-row sets.
     *
     * SQL executed:
     * <pre>
     *   SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ v FROM oi_heap t WHERE v &gt;= 0 AND ROWNUM &lt;= 10
     *   SELECT /&#42;+ INDEX_RS_ASC(t IDX_OI_V) NO_INDEX_FFS(t IDX_OI_V) NO_PARALLEL(t) &#42;/ v FROM oi_heap t WHERE v &gt;= 0 AND ROWNUM &lt;= 10
     * </pre>
     *
     * @scenarioId OI1
     * @scenarioCategory O-I Top-N / Pagination
     * @scenarioPriority HIGHEST
     * @engine oracle
     * @mechanism ROWNUM is assigned in access-path emit order.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/sqlrf/ROWNUM-Pseudocolumn.html
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior Top-10 sets via FULL and via INDEX differ.
     * @reproducibility Mode 1 (two pinned plans).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait until docker logs shows "DATABASE IS READY TO USE!"
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: build a heap table with a secondary index on v.
     * DROP TABLE oi_heap PURGE;
     * CREATE TABLE oi_heap (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(50));
     * CREATE INDEX idx_oi_v ON oi_heap (v);
     *
     * -- Step 2: load 3000 rows and refresh stats.
     * INSERT INTO oi_heap
     *   SELECT level, MOD(DBMS_RANDOM.VALUE(0,50), 50), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 3000;
     * COMMIT;
     * EXEC DBMS_STATS.GATHER_TABLE_STATS(USER, 'OI_HEAP', estimate_percent=&gt;100, method_opt=&gt;'FOR ALL COLUMNS SIZE 1');
     *
     * -- Step 3: pin a FULL TABLE SCAN; ROWNUM picks the first 10 rows in block order.
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ v
     *   FROM oi_heap t WHERE v &gt;= 0 AND ROWNUM &lt;= 10;
     *
     * -- Step 4: pin an INDEX RANGE SCAN; ROWNUM picks the first 10 rows in key order.
     * SELECT /&#42;+ INDEX_RS_ASC(t IDX_OI_V) NO_INDEX_FFS(t IDX_OI_V) NO_PARALLEL(t) &#42;/ v
     *   FROM oi_heap t WHERE v &gt;= 0 AND ROWNUM &lt;= 10;
     *
     * -- Expected: each query returns 10 rows; the two row sets differ (different K-row windows).
     * </pre>
     */
    @Test
    @Tag("HIGHEST")
    void oi1_rownum_without_order_by_is_non_deterministic() throws SQLException {
        try (Connection c = newConnection()) {
            // Project v (which is in IDX_OI_V) so the INDEX hint is actually exercised
            // and not silently dropped by the optimizer. WHERE v >= 0 ensures index
            // satisfies the predicate; the two plans then emit different first-10 rows.
            String fullSql  = "SELECT " + OracleHints.compose(OracleHints.fullRaw("t"), OracleHints.noParallelRaw("t")) + " v FROM " + TABLE + " t WHERE v >= 0 AND ROWNUM <= 10";
            String indexSql = "SELECT " + OracleHints.compose(
                    OracleHints.indexRsAscRaw("t", IDX),
                    OracleHints.noIndexFfsRaw("t", IDX),
                    OracleHints.noParallelRaw("t"))
                + " v FROM " + TABLE + " t WHERE v >= 0 AND ROWNUM <= 10";
            List<Long> viaFull  = readIds(c, fullSql);
            List<Long> viaIndex = readIds(c, indexSql);
            assertThat(viaFull).hasSize(10);
            assertThat(viaIndex).hasSize(10);
            assertThat(viaFull).isNotEqualTo(viaIndex);
        }
    }

    /**
     * OFFSET ... FETCH FIRST without ORDER BY likewise emits whatever rows the
     * plan picks. Forcing two plans yields two different windows.
     *
     * SQL executed:
     * <pre>
     *   SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ v FROM oi_heap t WHERE v &gt;= 0 OFFSET 100 ROWS FETCH FIRST 10 ROWS ONLY
     *   SELECT /&#42;+ INDEX_RS_ASC(t IDX_OI_V) NO_INDEX_FFS(t IDX_OI_V) NO_PARALLEL(t) &#42;/ v FROM oi_heap t WHERE v &gt;= 0 OFFSET 100 ROWS FETCH FIRST 10 ROWS ONLY
     * </pre>
     *
     * @scenarioId OI2
     * @scenarioCategory O-I Top-N / Pagination
     * @scenarioPriority HIGH
     * @engine oracle
     * @mechanism Row-limiting clause picks from the upstream stream order.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/sqlrf/SELECT.html
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior Window contents differ between two pinned plans.
     * @reproducibility Mode 1 (two pinned plans).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait until docker logs shows "DATABASE IS READY TO USE!"
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: build the heap table and the index on v.
     * DROP TABLE oi_heap PURGE;
     * CREATE TABLE oi_heap (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(50));
     * CREATE INDEX idx_oi_v ON oi_heap (v);
     *
     * -- Step 2: load 3000 rows and refresh stats.
     * INSERT INTO oi_heap
     *   SELECT level, MOD(DBMS_RANDOM.VALUE(0,50), 50), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 3000;
     * COMMIT;
     * EXEC DBMS_STATS.GATHER_TABLE_STATS(USER, 'OI_HEAP', estimate_percent=&gt;100, method_opt=&gt;'FOR ALL COLUMNS SIZE 1');
     *
     * -- Step 3: FULL TABLE SCAN path; OFFSET/FETCH carves a window out of block-order stream.
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ v
     *   FROM oi_heap t WHERE v &gt;= 0
     *   OFFSET 100 ROWS FETCH FIRST 10 ROWS ONLY;
     *
     * -- Step 4: INDEX RANGE SCAN path; OFFSET/FETCH carves a window out of key-order stream.
     * SELECT /&#42;+ INDEX_RS_ASC(t IDX_OI_V) NO_INDEX_FFS(t IDX_OI_V) NO_PARALLEL(t) &#42;/ v
     *   FROM oi_heap t WHERE v &gt;= 0
     *   OFFSET 100 ROWS FETCH FIRST 10 ROWS ONLY;
     *
     * -- Expected: both queries return 10 rows; the two windows are different sets.
     * </pre>
     */
    @Test
    @Tag("HIGH")
    void oi2_offset_fetch_first_without_order_by_is_non_deterministic() throws SQLException {
        try (Connection c = newConnection()) {
            // Project v (in the index) so the INDEX path is actually picked.
            String fullSql  = "SELECT " + OracleHints.compose(OracleHints.fullRaw("t"), OracleHints.noParallelRaw("t")) + " v FROM " + TABLE + " t WHERE v >= 0 OFFSET 100 ROWS FETCH FIRST 10 ROWS ONLY";
            String indexSql = "SELECT " + OracleHints.compose(
                    OracleHints.indexRsAscRaw("t", IDX),
                    OracleHints.noIndexFfsRaw("t", IDX),
                    OracleHints.noParallelRaw("t"))
                + " v FROM " + TABLE + " t WHERE v >= 0 OFFSET 100 ROWS FETCH FIRST 10 ROWS ONLY";
            List<Long> viaFull  = readIds(c, fullSql);
            List<Long> viaIndex = readIds(c, indexSql);
            assertThat(viaFull).hasSize(10);
            assertThat(viaIndex).hasSize(10);
            assertThat(viaFull).isNotEqualTo(viaIndex);
        }
    }

    private List<Long> readIds(Connection c, String sql) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) { while (rs.next()) out.add(rs.getLong(1)); }
        return out;
    }
}
