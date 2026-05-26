package com.example.sqldeterminism.oracle.scenarios.plan_flip;

import com.example.sqldeterminism.oracle.support.*;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PlanFlipOrderingIT extends OracleBaseIT {

    private static final String TABLE = "of_heap";
    private static final String IDX = "IDX_OF_V";

    @BeforeEach
    void freshTable() throws SQLException {
        try (Connection c = newConnection()) {
            dropIfExists(c, TABLE);
            try (Statement s = c.createStatement()) {
                s.execute("CREATE TABLE " + TABLE + " (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(50))");
                s.execute("CREATE INDEX " + IDX + " ON " + TABLE + " (v)");
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + TABLE + " (id, v, payload) VALUES (?,?,?)")) {
                Random r = new Random(17L);
                for (int i = 1; i <= 5000; i++) {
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
     * Forcing FULL vs INDEX RANGE SCAN via hints on the same statistics yields
     * two different output sequences: INDEX RANGE SCAN emits in key order,
     * FULL emits in block order. The two output sequences differ.
     *
     * SQL executed:
     * <pre>
     *   SELECT /&#42;+ INDEX_RS_ASC(t IDX_OF_V) NO_INDEX_FFS(t IDX_OF_V) NO_PARALLEL(t) &#42;/ v FROM of_heap t WHERE v &lt; 25
     *   SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ v FROM of_heap t WHERE v &lt; 25
     * </pre>
     *
     * @scenarioId OF1
     * @scenarioCategory O-F Plan Flip
     * @scenarioPriority HIGH
     * @engine oracle
     * @mechanism Forcing FTS vs INDEX RANGE SCAN produces different output sequences.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/tgsql/optimizer-access-paths.html#GUID-E2353939-DFBD-444A-94BC-2497E2A418D1
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior Index path output is sorted by v; FTS path is not.
     * @reproducibility Mode 1 (two pinned plans compared).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait until docker logs shows "DATABASE IS READY TO USE!"
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: create a heap table with a secondary index on v.
     * DROP TABLE of_heap PURGE;
     * CREATE TABLE of_heap (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(50));
     * CREATE INDEX idx_of_v ON of_heap (v);
     *
     * -- Step 2: load 5000 rows with seeded random v in [0,50) and refresh stats.
     * INSERT INTO of_heap
     *   SELECT level, MOD(DBMS_RANDOM.VALUE(0,50), 50), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 5000;
     * COMMIT;
     * EXEC DBMS_STATS.GATHER_TABLE_STATS(USER, 'OF_HEAP', estimate_percent=&gt;100, method_opt=&gt;'FOR ALL COLUMNS SIZE 1');
     *
     * -- Step 3: force INDEX RANGE SCAN, capture rows in key order.
     * SELECT /&#42;+ INDEX_RS_ASC(t IDX_OF_V) NO_INDEX_FFS(t IDX_OF_V) NO_PARALLEL(t) &#42;/ v
     *   FROM of_heap t WHERE v &lt; 25;
     *
     * -- Step 4: force FULL TABLE SCAN on the same query, capture rows in block order.
     * SELECT /&#42;+ FULL(t) NO_PARALLEL(t) &#42;/ v
     *   FROM of_heap t WHERE v &lt; 25;
     *
     * -- Expected: identical multisets, but the INDEX output is sorted by v while the FULL output is not.
     * </pre>
     */
    @Test
    @Tag("HIGH")
    void of1_index_vs_full_table_scan_produce_different_order() throws SQLException {
        try (Connection c = newConnection()) {
            List<Integer> withIndex = readVs(c, "SELECT " + OracleHints.compose(
                    OracleHints.indexRsAscRaw("t", IDX),
                    OracleHints.noIndexFfsRaw("t", IDX),
                    OracleHints.noParallelRaw("t"))
                + " v FROM " + TABLE + " t WHERE v < 25");
            List<Integer> withFts   = readVs(c, "SELECT " + OracleHints.compose(OracleHints.fullRaw("t"), OracleHints.noParallelRaw("t")) + " v FROM " + TABLE + " t WHERE v < 25");
            assertThat(withIndex).isSorted();
            assertThat(withFts).hasSameElementsAs(withIndex);
            assertThat(withFts).isNotEqualTo(withIndex);
        }
    }

    /**
     * Adaptive plans can pick a Nested Loop or a Hash Join at runtime for the
     * same SQL. Forcing the two strategies via USE_NL / USE_HASH on a join
     * yields different row sequences.
     *
     * SQL executed:
     * <pre>
     *   SELECT /&#42;+ USE_NL(t s) NO_PARALLEL(t) NO_PARALLEL(s) &#42;/ t.id FROM of_heap t, of_heap s WHERE t.v = s.v AND s.id &lt; 200
     *   SELECT /&#42;+ USE_HASH(t s) NO_PARALLEL(t) NO_PARALLEL(s) &#42;/ t.id FROM of_heap t, of_heap s WHERE t.v = s.v AND s.id &lt; 200
     * </pre>
     *
     * @scenarioId OF2
     * @scenarioCategory O-F Plan Flip
     * @scenarioPriority MEDIUM
     * @engine oracle
     * @mechanism Hash join probe order differs from nested-loop driving order.
     * @docRef https://docs.oracle.com/en/database/oracle/oracle-database/23/tgsql/joins.html#GUID-54F957FB-3568-499A-BCD2-B242BFFF913D
     * @profile gvenzl/oracle-free:slim-faststart
     * @expectedBehavior NL output and HJ output have identical multisets but different sequences.
     * @reproducibility Mode 1 (two pinned plans compared).
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name oracle-free -p 1521:1521 gvenzl/oracle-free:slim-faststart
     * $ # Wait until docker logs shows "DATABASE IS READY TO USE!"
     * $ docker exec -it oracle-free sqlplus test/test@//localhost:1521/FREEPDB1
     *
     * -- Step 1: create a heap table with an index on v (reused across plans).
     * DROP TABLE of_heap PURGE;
     * CREATE TABLE of_heap (id NUMBER PRIMARY KEY, v NUMBER, payload VARCHAR2(50));
     * CREATE INDEX idx_of_v ON of_heap (v);
     *
     * -- Step 2: load 5000 rows and gather stats.
     * INSERT INTO of_heap
     *   SELECT level, MOD(DBMS_RANDOM.VALUE(0,50), 50), 'p'||level
     *   FROM dual CONNECT BY level &lt;= 5000;
     * COMMIT;
     * EXEC DBMS_STATS.GATHER_TABLE_STATS(USER, 'OF_HEAP', estimate_percent=&gt;100, method_opt=&gt;'FOR ALL COLUMNS SIZE 1');
     *
     * -- Step 3: force Nested Loop join; rows arrive in NL driving-row order.
     * SELECT /&#42;+ USE_NL(t s) NO_PARALLEL(t) NO_PARALLEL(s) &#42;/ t.id
     *   FROM of_heap t, of_heap s WHERE t.v = s.v AND s.id &lt; 200;
     *
     * -- Step 4: force Hash Join on the same query; rows arrive in hash-probe order.
     * SELECT /&#42;+ USE_HASH(t s) NO_PARALLEL(t) NO_PARALLEL(s) &#42;/ t.id
     *   FROM of_heap t, of_heap s WHERE t.v = s.v AND s.id &lt; 200;
     *
     * -- Expected: identical multisets but different row sequences between NL and HJ.
     * </pre>
     */
    @Test
    @Tag("MEDIUM")
    void of2_nested_loop_vs_hash_join_produce_different_order() throws SQLException {
        try (Connection c = newConnection()) {
            String nl  = "SELECT " + OracleHints.compose(
                    OracleHints.useNlRaw("t", "s"),
                    OracleHints.noParallelRaw("t"),
                    OracleHints.noParallelRaw("s"))
                + " t.id FROM " + TABLE + " t, " + TABLE + " s WHERE t.v = s.v AND s.id < 200";
            String hsh = "SELECT " + OracleHints.compose(
                    OracleHints.useHashRaw("t", "s"),
                    OracleHints.noParallelRaw("t"),
                    OracleHints.noParallelRaw("s"))
                + " t.id FROM " + TABLE + " t, " + TABLE + " s WHERE t.v = s.v AND s.id < 200";
            List<Long> a = readIds(c, nl);
            List<Long> b = readIds(c, hsh);
            assertThat(a).hasSameElementsAs(b);
            assertThat(a).isNotEqualTo(b);
        }
    }

    private List<Integer> readVs(Connection c, String sql) throws SQLException {
        List<Integer> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) { while (rs.next()) out.add(rs.getInt(1)); }
        return out;
    }
    private List<Long> readIds(Connection c, String sql) throws SQLException {
        List<Long> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) { while (rs.next()) out.add(rs.getLong(1)); }
        return out;
    }
}
