package com.example.sqldeterminism.oracle.scenarios.result_cache;

import com.example.sqldeterminism.oracle.support.*;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ResultCacheOrderingIT extends OracleBaseIT {

    private static final String TABLE = "oj_heap";

    @BeforeAll
    void setup() throws SQLException {
        try (Connection c = newConnection()) {
            dropIfExists(c, TABLE);
            OracleDataGenerator.createHeapTable(c, TABLE, 100, 10);
            OracleDataGenerator.insertConventional(c, TABLE, 2000, 30, 31L);
            OracleDataGenerator.analyze(c, TABLE);
        }
    }

    @AfterAll
    void teardown() throws SQLException {
        try (Connection c = newConnection()) { dropIfExists(c, TABLE); }
    }

    /**
     * RESULT_CACHE freezes the row sequence on first execution. After DML
     * invalidation the next execution may emit a different sequence.
     *
     * SQL executed:
     * <pre>
     *   SELECT /&#42;+ RESULT_CACHE FULL(t) NO_PARALLEL(t) &#42;/ id FROM oj_heap t WHERE v &lt; 10
     *   UPDATE oj_heap SET payload = 'invalidate' WHERE id = 1
     *   SELECT /&#42;+ RESULT_CACHE FULL(t) NO_PARALLEL(t) &#42;/ id FROM oj_heap t WHERE v &lt; 10
     * </pre>
     *
     * @scenarioId OJ1
     * @scenarioCategory O-J Result Cache
     * @scenarioPriority MEDIUM
     * @engine oracle
     * @mechanism Result cache stores rows in first-seen order; DML invalidates the entry.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/tgdba/tuning-result-cache.html
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior Repeated cached calls return identical order; after DML invalidation, order may change.
     * @reproducibility Mode 1 + DML-driven cache invalidation.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait until docker logs shows "DATABASE IS READY TO USE!"
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: verify the result cache is in MANUAL mode (the Oracle Free default).
     * -- The RESULT_CACHE hint is required to populate the cache when mode is MANUAL.
     * SHOW PARAMETER result_cache_mode;
     *
     * -- Step 2: create a heap table and load 2000 rows.
     * DROP TABLE oj_heap PURGE;
     * CREATE TABLE oj_heap (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(100)) PCTFREE 10;
     * INSERT INTO oj_heap
     *   SELECT level, MOD(DBMS_RANDOM.VALUE(0,30), 30), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 2000;
     * COMMIT;
     * EXEC DBMS_STATS.GATHER_TABLE_STATS(USER, 'OJ_HEAP', estimate_percent=&gt;100, method_opt=&gt;'FOR ALL COLUMNS SIZE 1');
     *
     * -- Step 3: first execution populates the result cache with rows in plan-emit order.
     * SELECT /&#42;+ RESULT_CACHE FULL(t) NO_PARALLEL(t) &#42;/ id
     *   FROM oj_heap t WHERE v &lt; 10;
     *
     * -- Step 4: re-running returns the cached row sequence verbatim (no recompute).
     * SELECT /&#42;+ RESULT_CACHE FULL(t) NO_PARALLEL(t) &#42;/ id
     *   FROM oj_heap t WHERE v &lt; 10;
     *
     * -- Step 5: any DML on the dependency invalidates the cached entry.
     * UPDATE oj_heap SET payload = 'inv' WHERE id = 1;
     * COMMIT;
     *
     * -- Step 6: next execution recomputes; row sequence may differ but multiset is identical.
     * SELECT /&#42;+ RESULT_CACHE FULL(t) NO_PARALLEL(t) &#42;/ id
     *   FROM oj_heap t WHERE v &lt; 10;
     *
     * -- Expected: Steps 3 and 4 are byte-identical; Step 6 has the same multiset but may show a different row sequence.
     * </pre>
     */
    @Test
    @Tag("MEDIUM")
    void oj1_result_cache_freezes_order_until_invalidation() throws SQLException {
        try (Connection c = newConnection()) {
            String q = "SELECT " + OracleHints.compose(
                    OracleHints.resultCacheRaw(),
                    OracleHints.fullRaw("t"),
                    OracleHints.noParallelRaw("t"))
                + " id FROM " + TABLE + " t WHERE v < 10";
            List<Long> first = readIds(c, q);
            List<Long> repeat = readIds(c, q);
            assertThat(repeat).isEqualTo(first); // cache hit
            try (Statement s = c.createStatement()) {
                s.execute("UPDATE " + TABLE + " SET payload = 'inv' WHERE id = 1");
                s.execute("COMMIT");
            }
            // After invalidation the engine recomputes. The order may differ; in any case multiset is consistent.
            List<Long> rebuilt = readIds(c, q);
            assertThat(rebuilt).hasSameElementsAs(first);
        }
    }

    private List<Long> readIds(Connection c, String sql) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) { while (rs.next()) out.add(rs.getLong(1)); }
        return out;
    }
}
