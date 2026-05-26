package com.example.sqldeterminism.scenarios.distinct;

import com.example.sqldeterminism.support.BaseOrderingIT;
import com.example.sqldeterminism.support.DataGenerator;
import com.example.sqldeterminism.support.GucOverrides;
import com.example.sqldeterminism.support.PostgresContainerProfile;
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
class DistinctOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_n_distinct";

    @BeforeAll
    void setUp() throws Exception {
        // SQL executed (BASELINE container):
        //   DROP SCHEMA IF EXISTS scenario_n_distinct CASCADE;
        //   CREATE SCHEMA scenario_n_distinct;
        //   CREATE TABLE scenario_n_distinct.t (id BIGINT PRIMARY KEY, k TEXT, v INT);
        //   SELECT setseed(0.42);
        //   INSERT INTO scenario_n_distinct.t
        //   SELECT g, md5((g % 20)::text), (g / 20) % 5 FROM generate_series(1, 1000) g;
        //   ANALYZE scenario_n_distinct.t;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            s.execute("CREATE TABLE " + SCHEMA + ".t (id BIGINT PRIMARY KEY, k TEXT, v INT)");
            s.execute("SELECT setseed(0.42)");
            s.execute("INSERT INTO " + SCHEMA + ".t SELECT g, md5((g % 20)::text), (g / 20) % 5 FROM generate_series(1, 1000) g");
            s.execute("ANALYZE " + SCHEMA + ".t");
        }
    }

    private List<String> captureKeys(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<String> out = new ArrayList<>();
            while (rs.next()) out.add(rs.getString("k"));
            return out;
        }
    }

    /** Captures "k:v" tuples so DISTINCT ON winner comparisons include the v column. */
    private List<String> captureKV(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<String> out = new ArrayList<>();
            while (rs.next()) out.add(rs.getString("k") + ":" + rs.getInt("v"));
            return out;
        }
    }

    /**
     * The PostgreSQL docs are explicit: DISTINCT does not guarantee ordering,
     * even though the implementation often sorts as a side effect. Forcing
     * HashAggregate-based deduplication produces hash-order output, not sorted.
     *
     * @scenarioId N1
     * @scenarioCategory DISTINCT and DISTINCT ON
     * @scenarioPriority MEDIUM
     * @mechanism HashAgg-based DISTINCT walks the hash table in bucket order.
     * @docRef https://www.postgresql.org/docs/14/sql-select.html#SQL-DISTINCT
     * @profile BASELINE
     * @expectedBehavior Hash-DISTINCT output is not sorted ascending.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build the table with 20 distinct k values
     * CREATE SCHEMA scenario_n_distinct;
     * CREATE TABLE scenario_n_distinct.t (id BIGINT PRIMARY KEY, k TEXT, v INT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_n_distinct.t SELECT g, md5((g % 20)::text), (g / 20) % 5 FROM generate_series(1, 1000) g;
     * ANALYZE scenario_n_distinct.t;
     *
     * -- Step 2: force HashAgg-based DISTINCT (no sort fallback)
     * SET enable_sort = off;
     * SET enable_hashagg = on;
     *
     * -- Step 3: SELECT DISTINCT walks the hash table in bucket order
     * SELECT DISTINCT k FROM scenario_n_distinct.t;
     * RESET ALL;
     *
     * -- Expected: output is NOT in ascending k order; DISTINCT does not imply ORDER BY.
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void n1_distinct_does_not_guarantee_ordering() throws Exception {
        // SQL executed (BASELINE container):
        //   SET enable_sort = off;
        //   SET enable_hashagg = on;
        //   SELECT DISTINCT k FROM scenario_n_distinct.t;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_sort", "off").set("enable_hashagg", "on");
            List<String> out = captureKeys(c, "SELECT DISTINCT k FROM " + SCHEMA + ".t");
            List<String> sortedRef = new ArrayList<>(out);
            sortedRef.sort(null);
            if (out.equals(sortedRef)) {
                throw new AssertionError("DISTINCT output happened to be sorted; test cannot demonstrate non-ordering");
            }
        }
    }

    /**
     * DISTINCT ON returns one row per distinct group of the ON columns, picking
     * whichever row of each group sorts first under the query's ORDER BY. The
     * DISTINCT ON winner therefore depends on the ORDER BY direction of the
     * underlying sort: ORDER BY k, v ASC picks the minimum-v row per k group;
     * ORDER BY k, v DESC picks the maximum-v row. The two captures differ for
     * any k group containing more than one distinct v value.
     *
     * @scenarioId N2
     * @scenarioCategory DISTINCT and DISTINCT ON
     * @scenarioPriority MEDIUM
     * @mechanism DISTINCT ON winner depends on the ORDER BY direction of the
     *            underlying sort. With ORDER BY k, v ASC the first row per k
     *            group has minimum v; with ORDER BY k, v DESC the first row has
     *            maximum v. Groups with multiple distinct v values produce
     *            different winners across the two sort directions.
     * @docRef https://www.postgresql.org/docs/14/sql-select.html#SQL-DISTINCT
     * @profile BASELINE
     * @expectedBehavior The two captures differ: at least one k group has a
     *                   different v winner between min-v and max-v orderings.
     * @reproducibility Deterministic per sort direction.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build the table (skip if already created for N1)
     * CREATE SCHEMA IF NOT EXISTS scenario_n_distinct;
     * CREATE TABLE IF NOT EXISTS scenario_n_distinct.t (id BIGINT PRIMARY KEY, k TEXT, v INT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_n_distinct.t SELECT g, md5((g % 20)::text), (g / 20) % 5 FROM generate_series(1, 1000) g;
     * ANALYZE scenario_n_distinct.t;
     *
     * -- Step 2: DISTINCT ON with ascending v picks the min-v row per k group
     * SELECT DISTINCT ON (k) k, v FROM scenario_n_distinct.t ORDER BY k, v ASC;
     *
     * -- Step 3: DISTINCT ON with descending v picks the max-v row per k group
     * SELECT DISTINCT ON (k) k, v FROM scenario_n_distinct.t ORDER BY k, v DESC;
     *
     * -- Expected: at least one k group has a different v winner across the two sort directions.
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void n2_distinct_on_winner_depends_on_order_by_direction() throws Exception {
        // SQL executed (BASELINE container):
        //   -- Connection 1 (min-v winner per k group):
        //   SELECT DISTINCT ON (k) k, v FROM scenario_n_distinct.t ORDER BY k, v ASC;
        //   -- Connection 2 (max-v winner per k group):
        //   SELECT DISTINCT ON (k) k, v FROM scenario_n_distinct.t ORDER BY k, v DESC;
        List<String> minV;
        List<String> maxV;
        // minV: DISTINCT ON picks the row with minimum v per k group
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection()) {
            minV = captureKV(c, "SELECT DISTINCT ON (k) k, v FROM " + SCHEMA + ".t ORDER BY k, v ASC");
        }
        // maxV: DISTINCT ON picks the row with maximum v per k group
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection()) {
            maxV = captureKV(c, "SELECT DISTINCT ON (k) k, v FROM " + SCHEMA + ".t ORDER BY k, v DESC");
        }
        if (minV.equals(maxV)) {
            throw new AssertionError(
                    "DISTINCT ON with min-v and max-v orderings produced identical capture; "
                            + "all k groups must have a single v value (unexpected for v = (id/20)%5)");
        }
    }
}
