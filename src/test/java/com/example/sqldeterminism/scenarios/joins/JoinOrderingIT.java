package com.example.sqldeterminism.scenarios.joins;

import com.example.sqldeterminism.support.BaseOrderingIT;
import com.example.sqldeterminism.support.DataGenerator;
import com.example.sqldeterminism.support.GucOverrides;
import com.example.sqldeterminism.support.OrderingCapture;
import com.example.sqldeterminism.support.PostgresContainerProfile;
import com.example.sqldeterminism.support.StatisticalAssertions;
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
class JoinOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_f_join";

    @BeforeAll
    void setUp() throws Exception {
        // SQL executed (BASELINE container):
        //   DROP SCHEMA IF EXISTS scenario_f_join CASCADE;
        //   CREATE SCHEMA scenario_f_join;
        //   CREATE TABLE scenario_f_join.outer (id BIGINT PRIMARY KEY, jk INT);
        //   CREATE TABLE scenario_f_join.inner (id BIGINT PRIMARY KEY, fk INT);
        //   SELECT setseed(0.17);
        //   INSERT INTO scenario_f_join.outer
        //   SELECT g, g FROM generate_series(1, 1000) g ORDER BY random();
        //   INSERT INTO scenario_f_join.inner SELECT g, g FROM generate_series(1, 1000) g;
        //   CREATE INDEX inner_fk_idx ON scenario_f_join.inner (fk);
        //   ANALYZE scenario_f_join.outer;
        //   ANALYZE scenario_f_join.inner;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            // outer.id is the surrogate PK; jk is the join key (not indexed on outer).
            // inner.fk references outer.jk. Keeping the join off the PK prevents PG
            // from index-scanning outer on the join condition, which would reorder output.
            s.execute("CREATE TABLE " + SCHEMA + ".outer (id BIGINT PRIMARY KEY, jk INT)");
            s.execute("CREATE TABLE " + SCHEMA + ".inner (id BIGINT PRIMARY KEY, fk INT)");
            // Insert outer in random physical order: heap order != jk order.
            // Hash Join probes outer's seqscan (shuffled jk); Merge Join sorts by jk.
            s.execute("SELECT setseed(0.17)");
            s.execute("INSERT INTO " + SCHEMA + ".outer SELECT g, g FROM generate_series(1, 1000) g ORDER BY random()");
            s.execute("INSERT INTO " + SCHEMA + ".inner SELECT g, g FROM generate_series(1, 1000) g");
            s.execute("CREATE INDEX inner_fk_idx ON " + SCHEMA + ".inner (fk)");
            s.execute("ANALYZE " + SCHEMA + ".outer");
            s.execute("ANALYZE " + SCHEMA + ".inner");
        }
    }

    /**
     * Capture the join-key value {@code jk} from each row of the result set.
     * Comparing jk sequences across queries reveals whether the output follows
     * heap scan order (shuffled) or key order (ascending).
     */
    private List<Long> captureJk(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<Long> out = new ArrayList<>();
            while (rs.next()) out.add(rs.getLong("jk"));
            return out;
        }
    }

    /**
     * A Nested Loop walks the outer relation in its scan order and emits one or
     * more rows per outer tuple. The order of outer ids in the output matches
     * the outer's scan order.
     *
     * @scenarioId F1
     * @scenarioCategory Joins
     * @scenarioPriority HIGH
     * @mechanism Nested Loop iterates outer; for each outer row, the inner
     *            side is scanned/probed. Outer order is preserved in the output.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-query.html#GUC-ENABLE-NESTLOOP
     * @profile BASELINE
     * @expectedBehavior The jk sequence from the join output matches jk from
     *                   a plain seqscan of outer (both reflect heap order).
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build two tables; outer is loaded in random heap order, jk is the (non-PK) join key.
     * DROP SCHEMA IF EXISTS scenario_f_join CASCADE;
     * CREATE SCHEMA scenario_f_join;
     * CREATE TABLE scenario_f_join."outer" (id BIGINT PRIMARY KEY, jk INT);
     * CREATE TABLE scenario_f_join."inner" (id BIGINT PRIMARY KEY, fk INT);
     * SELECT setseed(0.17);
     * INSERT INTO scenario_f_join."outer" SELECT g, g FROM generate_series(1, 1000) g ORDER BY random();
     * INSERT INTO scenario_f_join."inner" SELECT g, g FROM generate_series(1, 1000) g;
     * CREATE INDEX inner_fk_idx ON scenario_f_join."inner" (fk);
     * ANALYZE scenario_f_join."outer";
     * ANALYZE scenario_f_join."inner";
     *
     * -- Step 2: force Nested Loop and force outer-side seqscan (heap order).
     * SET enable_hashjoin = off;
     * SET enable_mergejoin = off;
     * SET enable_indexscan = off;
     * SET enable_bitmapscan = off;
     *
     * -- Step 3: capture join output and a plain seqscan of outer; compare jk sequences.
     * SELECT o.jk FROM scenario_f_join."outer" o JOIN scenario_f_join."inner" i ON i.fk = o.jk;
     * SELECT jk FROM scenario_f_join."outer";
     *
     * -- Expected: the join's jk sequence equals the plain seqscan jk sequence (outer scan order preserved).
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void f1_nested_loop_preserves_outer_input_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET enable_hashjoin = off;
        //   SET enable_mergejoin = off;
        //   SET enable_indexscan = off;
        //   SET enable_bitmapscan = off;
        //   SELECT o.jk FROM scenario_f_join.outer o JOIN scenario_f_join.inner i ON i.fk = o.jk;
        //   SELECT jk FROM scenario_f_join.outer;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            // Disable all join types except NL, and disable index/bitmap scans on
            // outer so PG must seqscan outer (heap order = shuffled jk values).
            g.set("enable_hashjoin", "off").set("enable_mergejoin", "off")
             .set("enable_indexscan", "off").set("enable_bitmapscan", "off");
            List<Long> joined = captureJk(c,
                    "SELECT o.jk FROM " + SCHEMA + ".outer o JOIN " + SCHEMA + ".inner i ON i.fk = o.jk");
            List<Long> plain = captureJk(c,
                    "SELECT jk FROM " + SCHEMA + ".outer");
            StatisticalAssertions.assertExactOrdering(joined, plain);
        }
    }

    /**
     * Hash Join builds an in-memory hash from the inner relation, then walks
     * the outer (probe) side in its scan order, emitting matches as they
     * occur. Output order tracks the outer scan order.
     *
     * @scenarioId F2
     * @scenarioCategory Joins
     * @scenarioPriority HIGH
     * @mechanism Build inner hash, probe outer in scan order; emit on match.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-query.html#GUC-ENABLE-HASHJOIN
     * @profile BASELINE
     * @expectedBehavior jk sequence from the join output matches jk from a
     *                   plain seqscan of outer (probe-side heap order).
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build two tables; outer is loaded in random heap order.
     * DROP SCHEMA IF EXISTS scenario_f_join CASCADE;
     * CREATE SCHEMA scenario_f_join;
     * CREATE TABLE scenario_f_join."outer" (id BIGINT PRIMARY KEY, jk INT);
     * CREATE TABLE scenario_f_join."inner" (id BIGINT PRIMARY KEY, fk INT);
     * SELECT setseed(0.17);
     * INSERT INTO scenario_f_join."outer" SELECT g, g FROM generate_series(1, 1000) g ORDER BY random();
     * INSERT INTO scenario_f_join."inner" SELECT g, g FROM generate_series(1, 1000) g;
     * CREATE INDEX inner_fk_idx ON scenario_f_join."inner" (fk);
     * ANALYZE scenario_f_join."outer";
     * ANALYZE scenario_f_join."inner";
     *
     * -- Step 2: force Hash Join (no nestloop, no mergejoin); inner becomes the hash build side.
     * SET enable_nestloop = off;
     * SET enable_mergejoin = off;
     *
     * -- Step 3: capture join output and plain seqscan of outer; compare jk sequences.
     * SELECT o.jk FROM scenario_f_join."outer" o JOIN scenario_f_join."inner" i ON i.fk = o.jk;
     * SELECT jk FROM scenario_f_join."outer";
     *
     * -- Expected: the join's jk sequence equals the outer seqscan jk sequence (probe-side order preserved).
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void f2_hash_join_preserves_probe_side_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET enable_nestloop = off;
        //   SET enable_mergejoin = off;
        //   SELECT o.jk FROM scenario_f_join.outer o JOIN scenario_f_join.inner i ON i.fk = o.jk;
        //   SELECT jk FROM scenario_f_join.outer;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_nestloop", "off").set("enable_mergejoin", "off");
            List<Long> joined = captureJk(c,
                    "SELECT o.jk FROM " + SCHEMA + ".outer o JOIN " + SCHEMA + ".inner i ON i.fk = o.jk");
            List<Long> plain = captureJk(c,
                    "SELECT jk FROM " + SCHEMA + ".outer");
            StatisticalAssertions.assertExactOrdering(joined, plain);
        }
    }

    /**
     * Merge Join requires both inputs to be sorted on the join key and emits
     * matched rows in join-key order.
     *
     * @scenarioId F3
     * @scenarioCategory Joins
     * @scenarioPriority HIGH
     * @mechanism Two sorted inputs, dual-cursor merge over equal keys; output
     *            is in join-key order.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-query.html#GUC-ENABLE-MERGEJOIN
     * @profile BASELINE
     * @expectedBehavior jk values in the output are in ascending order.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build two tables; outer is loaded in random heap order.
     * DROP SCHEMA IF EXISTS scenario_f_join CASCADE;
     * CREATE SCHEMA scenario_f_join;
     * CREATE TABLE scenario_f_join."outer" (id BIGINT PRIMARY KEY, jk INT);
     * CREATE TABLE scenario_f_join."inner" (id BIGINT PRIMARY KEY, fk INT);
     * SELECT setseed(0.17);
     * INSERT INTO scenario_f_join."outer" SELECT g, g FROM generate_series(1, 1000) g ORDER BY random();
     * INSERT INTO scenario_f_join."inner" SELECT g, g FROM generate_series(1, 1000) g;
     * CREATE INDEX inner_fk_idx ON scenario_f_join."inner" (fk);
     * ANALYZE scenario_f_join."outer";
     * ANALYZE scenario_f_join."inner";
     *
     * -- Step 2: force Merge Join (no nestloop, no hashjoin); both sides sorted on jk.
     * SET enable_nestloop = off;
     * SET enable_hashjoin = off;
     *
     * -- Step 3: capture the join output.
     * SELECT o.jk FROM scenario_f_join."outer" o JOIN scenario_f_join."inner" i ON i.fk = o.jk;
     *
     * -- Expected: jk values appear in ascending order (1, 2, 3, ..., 1000).
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void f3_merge_join_output_is_in_join_key_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET enable_nestloop = off;
        //   SET enable_hashjoin = off;
        //   SELECT o.jk FROM scenario_f_join.outer o JOIN scenario_f_join.inner i ON i.fk = o.jk;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_nestloop", "off").set("enable_hashjoin", "off");
            List<Long> joined = captureJk(c,
                    "SELECT o.jk FROM " + SCHEMA + ".outer o JOIN " + SCHEMA + ".inner i ON i.fk = o.jk");
            List<Long> sortedRef = new ArrayList<>(joined);
            sortedRef.sort(null);
            StatisticalAssertions.assertExactOrdering(joined, sortedRef);
        }
    }

    /**
     * Toggling enable_mergejoin between two runs flips the planner from Hash
     * Join (outer-scan order) to Merge Join (join-key order); the same query
     * returns the same rows in different orders.
     *
     * @scenarioId F4
     * @scenarioCategory Joins
     * @scenarioPriority MEDIUM
     * @mechanism Cost-driven plan choice; ordering differs by join algorithm.
     *            Hash Join probes outer in heap (shuffled) order; Merge Join
     *            sorts both sides by jk producing ascending output.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-query.html#GUC-ENABLE-MERGEJOIN
     * @profile BASELINE
     * @expectedBehavior Hash-join output and merge-join output differ in order
     *                   but share multiset.
     * @reproducibility Pinned per setting; ordering inequality observed.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build two tables; outer is loaded in random heap order.
     * DROP SCHEMA IF EXISTS scenario_f_join CASCADE;
     * CREATE SCHEMA scenario_f_join;
     * CREATE TABLE scenario_f_join."outer" (id BIGINT PRIMARY KEY, jk INT);
     * CREATE TABLE scenario_f_join."inner" (id BIGINT PRIMARY KEY, fk INT);
     * SELECT setseed(0.17);
     * INSERT INTO scenario_f_join."outer" SELECT g, g FROM generate_series(1, 1000) g ORDER BY random();
     * INSERT INTO scenario_f_join."inner" SELECT g, g FROM generate_series(1, 1000) g;
     * CREATE INDEX inner_fk_idx ON scenario_f_join."inner" (fk);
     * ANALYZE scenario_f_join."outer";
     * ANALYZE scenario_f_join."inner";
     *
     * -- Step 2: run the same join under Hash Join (heap-order output).
     * SET enable_nestloop = off;
     * SET enable_mergejoin = off;
     * SELECT o.jk FROM scenario_f_join."outer" o JOIN scenario_f_join."inner" i ON i.fk = o.jk;
     * RESET ALL;
     *
     * -- Step 3: run the same join under Merge Join (jk-ascending output).
     * SET enable_nestloop = off;
     * SET enable_hashjoin = off;
     * SELECT o.jk FROM scenario_f_join."outer" o JOIN scenario_f_join."inner" i ON i.fk = o.jk;
     *
     * -- Expected: identical multisets but different orderings (hash = shuffled, merge = ascending).
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void f4_plan_flip_hash_join_vs_merge_join_changes_ordering() throws Exception {
        // SQL executed (BASELINE container):
        //   -- Connection 1 (Hash Join):
        //   SET enable_nestloop = off;
        //   SET enable_mergejoin = off;
        //   SELECT o.jk FROM scenario_f_join.outer o JOIN scenario_f_join.inner i ON i.fk = o.jk;
        //   RESET ALL;   -- via GucOverrides.close()
        //   -- Connection 2 (Merge Join):
        //   SET enable_nestloop = off;
        //   SET enable_hashjoin = off;
        //   SELECT o.jk FROM scenario_f_join.outer o JOIN scenario_f_join.inner i ON i.fk = o.jk;
        //   RESET ALL;   -- via GucOverrides.close()
        List<Long> hash;
        List<Long> merge;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_nestloop", "off").set("enable_mergejoin", "off");
            hash = captureJk(c,
                    "SELECT o.jk FROM " + SCHEMA + ".outer o JOIN " + SCHEMA + ".inner i ON i.fk = o.jk");
        }
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_nestloop", "off").set("enable_hashjoin", "off");
            merge = captureJk(c,
                    "SELECT o.jk FROM " + SCHEMA + ".outer o JOIN " + SCHEMA + ".inner i ON i.fk = o.jk");
        }
        StatisticalAssertions.assertMultisetsEqual(List.of(hash, merge));
        if (hash.equals(merge)) {
            throw new AssertionError("Hash and Merge join produced identical order");
        }
    }
}
