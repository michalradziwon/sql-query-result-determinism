package com.example.sqldeterminism.scenarios.set_ops;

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
class SetOperationOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_e_set";

    @BeforeAll
    void setUp() throws Exception {
        // SQL executed (BASELINE container):
        //   DROP SCHEMA IF EXISTS scenario_e_set CASCADE;
        //   CREATE SCHEMA scenario_e_set;
        //   CREATE TABLE scenario_e_set.left (id BIGINT);
        //   CREATE TABLE scenario_e_set.right (id BIGINT);
        //   INSERT INTO scenario_e_set.left SELECT g FROM generate_series(1, 100) g;
        //   INSERT INTO scenario_e_set.right SELECT g FROM generate_series(50, 150) g;
        //   ANALYZE scenario_e_set.left;
        //   ANALYZE scenario_e_set.right;
        //   CREATE TABLE scenario_e_set.left_k (id TEXT);
        //   CREATE TABLE scenario_e_set.right_k (id TEXT);
        //   INSERT INTO scenario_e_set.left_k SELECT md5(g::text) FROM generate_series(1, 1000) g;
        //   INSERT INTO scenario_e_set.right_k SELECT md5(g::text) FROM generate_series(500, 1500) g;
        //   ANALYZE scenario_e_set.left_k;
        //   ANALYZE scenario_e_set.right_k;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            // left/right: numeric id tables used by E1 and E3
            s.execute("CREATE TABLE " + SCHEMA + ".left (id BIGINT)");
            s.execute("CREATE TABLE " + SCHEMA + ".right (id BIGINT)");
            s.execute("INSERT INTO " + SCHEMA + ".left SELECT g FROM generate_series(1, 100) g");
            s.execute("INSERT INTO " + SCHEMA + ".right SELECT g FROM generate_series(50, 150) g");
            s.execute("ANALYZE " + SCHEMA + ".left");
            s.execute("ANALYZE " + SCHEMA + ".right");
            // left_k/right_k: md5-keyed tables used by E2 to avoid incidental
            // sort: HashAgg on small numeric inputs often walks buckets in
            // ascending order, making hashed == sorted and the contrast invisible.
            // md5 keys are lexicographically scattered so the bucket walk produces
            // a non-sorted sequence even with ~1000 rows.
            s.execute("CREATE TABLE " + SCHEMA + ".left_k (id TEXT)");
            s.execute("CREATE TABLE " + SCHEMA + ".right_k (id TEXT)");
            s.execute("INSERT INTO " + SCHEMA + ".left_k SELECT md5(g::text) FROM generate_series(1, 1000) g");
            s.execute("INSERT INTO " + SCHEMA + ".right_k SELECT md5(g::text) FROM generate_series(500, 1500) g");
            s.execute("ANALYZE " + SCHEMA + ".left_k");
            s.execute("ANALYZE " + SCHEMA + ".right_k");
        }
    }

    private List<Long> capture(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return OrderingCapture.captureLongs(rs, "id");
        }
    }

    private List<String> captureText(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<String> out = new ArrayList<>();
            while (rs.next()) out.add(rs.getString("id"));
            return out;
        }
    }

    /**
     * UNION ALL is implemented as an Append node over its children. Without
     * ORDER BY the docs guarantee nothing, but in practice on PG 14 a serial
     * Append emits the left child entirely before the right child. This
     * scenario documents the observable, not a contract.
     *
     * @scenarioId E1
     * @scenarioCategory Set operations
     * @scenarioPriority MEDIUM
     * @mechanism Append walks children in plan order; for a non-parallel
     *            Append, the second child is opened only after the first is
     *            exhausted.
     * @docRef https://www.postgresql.org/docs/14/queries-union.html#QUERIES-UNION
     * @profile BASELINE
     * @expectedBehavior Last id from left (100) precedes first id from right
     *                   (50) in the captured stream.
     * @reproducibility Pinned-plan (parallel disabled); deterministic across
     *                  runs on PG 14, but contract-free.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build the two tables with overlapping integer ranges.
     * DROP SCHEMA IF EXISTS scenario_e_set CASCADE;
     * CREATE SCHEMA scenario_e_set;
     * CREATE TABLE scenario_e_set."left" (id BIGINT);
     * CREATE TABLE scenario_e_set."right" (id BIGINT);
     * INSERT INTO scenario_e_set."left" SELECT g FROM generate_series(1, 100) g;
     * INSERT INTO scenario_e_set."right" SELECT g FROM generate_series(50, 150) g;
     * ANALYZE scenario_e_set."left";
     * ANALYZE scenario_e_set."right";
     *
     * -- Step 2: disable parallel Append so the serial Append walks children in plan order.
     * SET max_parallel_workers_per_gather = 0;
     *
     * -- Step 3: observe that left-child rows precede right-child rows in the stream.
     * SELECT id FROM scenario_e_set."left" UNION ALL SELECT id FROM scenario_e_set."right";
     *
     * -- Expected: id 100 (left's last) appears before id 50 (right's first); no ORDER BY guarantee.
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void e1_union_all_is_left_then_right_append() throws Exception {
        // SQL executed (BASELINE container):
        //   SET max_parallel_workers_per_gather = 0;
        //   SELECT id FROM scenario_e_set."left" UNION ALL SELECT id FROM scenario_e_set."right";
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.setInt("max_parallel_workers_per_gather", 0);
            List<Long> out = capture(c,
                    "SELECT id FROM " + SCHEMA + ".\"left\" UNION ALL SELECT id FROM " + SCHEMA + ".\"right\"");
            int idxOfLeftLast = out.indexOf(100L);
            int idxOfRightFirst = out.lastIndexOf(50L);
            if (idxOfLeftLast < 0 || idxOfRightFirst < 0) {
                throw new AssertionError("Missing sentinel rows");
            }
            if (idxOfLeftLast >= idxOfRightFirst) {
                throw new AssertionError(
                        "Expected left child emitted entirely before right; left-last idx=" +
                                idxOfLeftLast + " right-first idx=" + idxOfRightFirst);
            }
        }
    }

    /**
     * UNION (with dedup) is implemented as either HashAggregate (unordered)
     * or Sort + Unique (sorted). Toggling enable_hashagg flips the plan and
     * therefore the output ordering. md5 text keys are used instead of
     * integers because HashAgg on small integer inputs tends to walk buckets
     * in ascending numeric order, making hashed == sorted and rendering the
     * contrast invisible. With scattered hex keys the hash-bucket walk
     * produces a non-sorted sequence.
     *
     * @scenarioId E2
     * @scenarioCategory Set operations
     * @scenarioPriority MEDIUM
     * @mechanism Same dedup operation, two physical plans, two distinct
     *            output orderings.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-query.html#GUC-ENABLE-HASHAGG
     * @profile BASELINE
     * @expectedBehavior With enable_hashagg=on, output is not sorted; with
     *                   enable_hashagg=off, output is sorted ascending.
     * @reproducibility Pinned-plan per setting.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build two md5-keyed text tables so HashAgg bucket walk is visibly non-sorted.
     * DROP SCHEMA IF EXISTS scenario_e_set CASCADE;
     * CREATE SCHEMA scenario_e_set;
     * CREATE TABLE scenario_e_set.left_k (id TEXT);
     * CREATE TABLE scenario_e_set.right_k (id TEXT);
     * INSERT INTO scenario_e_set.left_k SELECT md5(g::text) FROM generate_series(1, 1000) g;
     * INSERT INTO scenario_e_set.right_k SELECT md5(g::text) FROM generate_series(500, 1500) g;
     * ANALYZE scenario_e_set.left_k;
     * ANALYZE scenario_e_set.right_k;
     *
     * -- Step 2: run UNION via HashAggregate; output is in hash-bucket order, not sorted.
     * SET enable_hashagg = on;
     * SET enable_sort = off;
     * SELECT id FROM scenario_e_set.left_k UNION SELECT id FROM scenario_e_set.right_k;
     * RESET ALL;
     *
     * -- Step 3: run UNION via Sort+Unique; output is sorted ascending.
     * SET enable_hashagg = off;
     * SELECT id FROM scenario_e_set.left_k UNION SELECT id FROM scenario_e_set.right_k;
     *
     * -- Expected: HashAgg output is not sorted; Sort+Unique output is sorted ascending; both differ.
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void e2_union_via_hashagg_unordered_vs_sort_unique_sorted() throws Exception {
        // SQL executed (BASELINE container):
        //   -- Connection 1 (HashAgg-based dedup):
        //   SET enable_hashagg = on;
        //   SET enable_sort = off;
        //   SELECT id FROM scenario_e_set.left_k UNION SELECT id FROM scenario_e_set.right_k;
        //   RESET ALL;   -- via GucOverrides.close()
        //   -- Connection 2 (Sort+Unique-based dedup):
        //   SET enable_hashagg = off;
        //   SELECT id FROM scenario_e_set.left_k UNION SELECT id FROM scenario_e_set.right_k;
        //   RESET ALL;   -- via GucOverrides.close()
        List<String> hashed;
        List<String> sorted;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_hashagg", "on").set("enable_sort", "off");
            hashed = captureText(c,
                    "SELECT id FROM " + SCHEMA + ".left_k UNION SELECT id FROM " + SCHEMA + ".right_k");
        }
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_hashagg", "off");
            sorted = captureText(c,
                    "SELECT id FROM " + SCHEMA + ".left_k UNION SELECT id FROM " + SCHEMA + ".right_k");
        }
        List<String> sortedRef = new ArrayList<>(sorted);
        sortedRef.sort(null);
        StatisticalAssertions.assertExactOrdering(sorted, sortedRef);
        if (hashed.equals(sorted)) {
            throw new AssertionError("Hash and Sort dedup unexpectedly matched");
        }
    }

    /**
     * INTERSECT and EXCEPT have Hash and Sort variants (HashSetOp vs SetOp)
     * mirroring UNION. Toggling enable_hashagg flips them similarly.
     *
     * @scenarioId E3
     * @scenarioCategory Set operations
     * @scenarioPriority LOW
     * @mechanism Same plan-flip family as E2; INTERSECT/EXCEPT internally use
     *            SetOp with Hash or Sort underneath.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-query.html#GUC-ENABLE-HASHAGG
     * @profile BASELINE
     * @expectedBehavior With enable_hashagg=off, INTERSECT output is sorted.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build the two numeric tables with overlapping integer ranges.
     * DROP SCHEMA IF EXISTS scenario_e_set CASCADE;
     * CREATE SCHEMA scenario_e_set;
     * CREATE TABLE scenario_e_set."left" (id BIGINT);
     * CREATE TABLE scenario_e_set."right" (id BIGINT);
     * INSERT INTO scenario_e_set."left" SELECT g FROM generate_series(1, 100) g;
     * INSERT INTO scenario_e_set."right" SELECT g FROM generate_series(50, 150) g;
     * ANALYZE scenario_e_set."left";
     * ANALYZE scenario_e_set."right";
     *
     * -- Step 2: force SetOp with Sort underneath by disabling HashAgg.
     * SET enable_hashagg = off;
     *
     * -- Step 3: INTERSECT yields the sorted ascending overlap.
     * SELECT id FROM scenario_e_set."left" INTERSECT SELECT id FROM scenario_e_set."right";
     *
     * -- Expected: ids 50..100 emitted in ascending order.
     * </pre>
     */
    @Tag("LOW")
    @Test
    void e3_intersect_via_setop_with_sort_is_sorted() throws Exception {
        // SQL executed (BASELINE container):
        //   SET enable_hashagg = off;
        //   SELECT id FROM scenario_e_set."left" INTERSECT SELECT id FROM scenario_e_set."right";
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_hashagg", "off");
            List<Long> out = capture(c,
                    "SELECT id FROM " + SCHEMA + ".\"left\" INTERSECT SELECT id FROM " + SCHEMA + ".\"right\"");
            List<Long> sortedRef = new ArrayList<>(out);
            sortedRef.sort(null);
            StatisticalAssertions.assertExactOrdering(out, sortedRef);
        }
    }
}
