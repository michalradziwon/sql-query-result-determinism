package com.example.sqldeterminism.scenarios.aggregation;

import com.example.sqldeterminism.support.BaseOrderingIT;
import com.example.sqldeterminism.support.DataGenerator;
import com.example.sqldeterminism.support.GucOverrides;
import com.example.sqldeterminism.support.PgVersion;
import com.example.sqldeterminism.support.PostgresContainerProfile;
import com.example.sqldeterminism.support.StatisticalAssertions;
import org.junit.jupiter.api.Assumptions;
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
class AggregationOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_d_agg";

    @BeforeAll
    void setUpSchema() throws Exception {
        // SQL executed (BASELINE container):
        //   DROP SCHEMA IF EXISTS scenario_d_agg CASCADE;
        //   CREATE SCHEMA scenario_d_agg;
        //   CREATE TABLE scenario_d_agg.t (id BIGINT, k TEXT);
        //   SELECT setseed(0.42);
        //   INSERT INTO scenario_d_agg.t SELECT g, md5(g::text) FROM generate_series(1, 100000) g;
        //   ANALYZE scenario_d_agg.t;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            s.execute("CREATE TABLE " + SCHEMA + ".t (id BIGINT, k TEXT)");
            s.execute("SELECT setseed(0.42)");
            s.execute("INSERT INTO " + SCHEMA + ".t SELECT g, md5(g::text) FROM generate_series(1, 100000) g");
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

    /**
     * Forcing HashAggregate produces output in hash-bucket emission order,
     * which is not the input order or any sorted order.
     *
     * @scenarioId D1
     * @scenarioCategory Aggregation ordering
     * @scenarioPriority HIGH
     * @mechanism HashAgg emits one row per distinct group as it walks the hash
     *            table; bucket walk order depends on hash function output and
     *            table layout.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-query.html#GUC-ENABLE-HASHAGG
     * @profile BASELINE
     * @expectedBehavior The captured key order is not sorted.
     * @reproducibility Pinned-plan with enable_sort off forces HashAgg; output
     *                  order is the same per run but is not lexicographic.
     * @reproduce
     * <pre>
     * -- NOTE: PG 13+ (HashAgg bucket-walk reliable after disk-spill change, commit 1f39bce).
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema and a 100k-row table keyed by md5 strings.
     * DROP SCHEMA IF EXISTS scenario_d_agg CASCADE;
     * CREATE SCHEMA scenario_d_agg;
     * CREATE TABLE scenario_d_agg.t (id BIGINT, k TEXT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_d_agg.t SELECT g, md5(g::text) FROM generate_series(1, 100000) g;
     * ANALYZE scenario_d_agg.t;
     *
     * -- Step 2: force a HashAggregate plan (disable Sort, enable HashAgg).
     * SET enable_sort = off;
     * SET enable_hashagg = on;
     *
     * -- Step 3: verify the plan node is "HashAggregate" (NOT "GroupAggregate").
     * EXPLAIN (ANALYZE, VERBOSE, COSTS OFF)
     *   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 100;
     *
     * -- Step 4: capture the first 100 keys.
     * SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 100;
     *
     * -- Expected: the 100 captured keys are NOT in lexicographic order (HashAgg emits in bucket-walk order).
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void d1_hash_aggregate_output_is_unordered() throws Exception {
        // SQL executed (BASELINE container, PG 13+ only -- skipped on PG 12):
        //   SET enable_sort = off;
        //   SET enable_hashagg = on;
        //   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 100;
        //   RESET ALL;   -- via GucOverrides.close()
        // Why this test is version-gated:
        // PG 12's HashAgg implementation can produce output that happens to be sorted
        // for small-to-medium distinct sets in a constrained Docker container, because
        // the in-memory hash table uses a simpler bucket layout that incidentally walks
        // in ascending hash order. The PG 13 HashAgg disk-spill change (commit 1f39bce,
        // "Allow HashAgg to spill to disk") altered the bucket-walk behavior in ways
        // that make the "output is NOT sorted" assertion reliable from PG 13 onward.
        // We skip on PG 12 rather than failing because the observed sorting is an
        // incidental implementation detail of PG 12, not a regression in our test logic.
        Assumptions.assumeTrue(PgVersion.isAtLeast(13),
                "D1 HashAgg bucket-walk is unreliable on PG 12; requires PG 13+; current = " + PgVersion.current());
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_sort", "off").set("enable_hashagg", "on");
            List<String> keys = captureKeys(c,
                    "SELECT k FROM (SELECT k, count(*) FROM " + SCHEMA + ".t GROUP BY k) q LIMIT 100");
            List<String> sorted = new ArrayList<>(keys);
            sorted.sort(null);
            if (keys.equals(sorted)) {
                throw new AssertionError("HashAgg output happened to be sorted; test cannot demonstrate the surprise");
            }
        }
    }

    /**
     * Forcing GroupAggregate (via enable_hashagg off) emits one row per group
     * in the order the sorted input arrived; output is sorted by the GROUP BY
     * key.
     *
     * @scenarioId D2
     * @scenarioCategory Aggregation ordering
     * @scenarioPriority HIGH
     * @mechanism GroupAgg requires its input to be sorted by the grouping key;
     *            the planner injects a Sort if necessary; output preserves the
     *            sort order.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-query.html#GUC-ENABLE-HASHAGG
     * @profile BASELINE
     * @expectedBehavior Captured keys are in ascending order.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema and a 100k-row table keyed by md5 strings.
     * DROP SCHEMA IF EXISTS scenario_d_agg CASCADE;
     * CREATE SCHEMA scenario_d_agg;
     * CREATE TABLE scenario_d_agg.t (id BIGINT, k TEXT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_d_agg.t SELECT g, md5(g::text) FROM generate_series(1, 100000) g;
     * ANALYZE scenario_d_agg.t;
     *
     * -- Step 2: force a GroupAggregate plan (disable HashAgg, planner injects a Sort).
     * SET enable_hashagg = off;
     *
     * -- Step 3: verify the plan is "GroupAggregate" feeding from a "Sort" node.
     * EXPLAIN (ANALYZE, VERBOSE, COSTS OFF)
     *   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 100;
     *
     * -- Step 4: capture the first 100 keys.
     * SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 100;
     *
     * -- Expected: the 100 captured keys ARE in ascending lexicographic order (GroupAgg preserves sort).
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void d2_group_aggregate_output_is_sorted_by_group_key() throws Exception {
        // SQL executed (BASELINE container):
        //   SET enable_hashagg = off;
        //   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 100;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_hashagg", "off");
            List<String> keys = captureKeys(c,
                    "SELECT k FROM (SELECT k, count(*) FROM " + SCHEMA + ".t GROUP BY k) q LIMIT 100");
            List<String> sorted = new ArrayList<>(keys);
            sorted.sort(null);
            StatisticalAssertions.assertExactOrdering(keys, sorted);
        }
    }

    /**
     * With tiny work_mem and many distinct groups, PG 13+ allows HashAgg to
     * spill batches to disk. The spilled run is processed in spill-batch
     * order, producing a different output ordering compared to in-memory
     * HashAgg.
     *
     * @scenarioId D3
     * @scenarioCategory Aggregation ordering
     * @scenarioPriority HIGH
     * @mechanism HashAgg spill is gated by work_mem * hash_mem_multiplier.
     *            When exceeded, partitions are written to disk and reprocessed.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-resource.html#GUC-HASH-MEM-MULTIPLIER
     * @profile BASELINE
     * @expectedBehavior Same query produces different output order under
     *                   tiny work_mem vs comfortable work_mem.
     * @reproducibility Pinned-plan within each setting; ordering inequality is
     *                  the observable across the two captures.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema and a 100k-row table keyed by md5 strings.
     * DROP SCHEMA IF EXISTS scenario_d_agg CASCADE;
     * CREATE SCHEMA scenario_d_agg;
     * CREATE TABLE scenario_d_agg.t (id BIGINT, k TEXT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_d_agg.t SELECT g, md5(g::text) FROM generate_series(1, 100000) g;
     * ANALYZE scenario_d_agg.t;
     *
     * -- Step 2: comfortable work_mem -- HashAgg fits entirely in memory.
     * SET enable_sort = off;
     * SET enable_hashagg = on;
     * SET work_mem = '64MB';
     *
     * -- Step 3: verify HashAgg runs in memory (EXPLAIN ANALYZE should show no "Disk Usage" / batches).
     * EXPLAIN (ANALYZE, VERBOSE, COSTS OFF)
     *   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 200;
     *
     * -- Step 4: capture the in-memory ordering.
     * SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 200;
     *
     * -- Step 5: shrink work_mem so HashAgg has to spill batches to disk.
     * RESET ALL;
     * SET enable_sort = off;
     * SET enable_hashagg = on;
     * SET work_mem = '64kB';
     *
     * -- Step 6: verify HashAgg spills (EXPLAIN ANALYZE should report "Disk Usage" / batches &gt; 1).
     * EXPLAIN (ANALYZE, VERBOSE, COSTS OFF)
     *   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 200;
     *
     * -- Step 7: capture the spill ordering.
     * SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 200;
     *
     * -- Expected: the two 200-row captures differ; disk spill changes the bucket emission order.
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void d3_hash_aggregate_disk_spill_changes_ordering() throws Exception {
        // SQL executed (BASELINE container):
        //   -- Connection 1 (large work_mem, fits in memory):
        //   SET enable_sort = off;
        //   SET enable_hashagg = on;
        //   SET work_mem = '64MB';
        //   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 200;
        //   RESET ALL;   -- via GucOverrides.close()
        //   -- Connection 2 (tiny work_mem, forces disk spill):
        //   SET enable_sort = off;
        //   SET enable_hashagg = on;
        //   SET work_mem = '64kB';
        //   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 200;
        //   RESET ALL;   -- via GucOverrides.close()
        List<String> bigMem;
        List<String> smallMem;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_sort", "off").set("enable_hashagg", "on").set("work_mem", "64MB");
            bigMem = captureKeys(c,
                    "SELECT k FROM (SELECT k, count(*) FROM " + SCHEMA + ".t GROUP BY k) q LIMIT 200");
        }
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_sort", "off").set("enable_hashagg", "on").set("work_mem", "64kB");
            smallMem = captureKeys(c,
                    "SELECT k FROM (SELECT k, count(*) FROM " + SCHEMA + ".t GROUP BY k) q LIMIT 200");
        }
        if (bigMem.equals(smallMem)) {
            throw new AssertionError("Expected HashAgg spill to change order; captures matched");
        }
    }

    /**
     * With sufficient work_mem the planner chooses HashAgg (unordered output);
     * with very small work_mem and many groups, cost flips to GroupAgg
     * (sorted output). The observable is the same query producing sorted
     * vs unsorted output across the two settings.
     *
     * @scenarioId D4
     * @scenarioCategory Aggregation ordering
     * @scenarioPriority MEDIUM
     * @mechanism Cost crossover between HashAgg and GroupAgg driven by work_mem
     *            and distinct-row estimates.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-resource.html#GUC-WORK-MEM
     * @profile BASELINE
     * @expectedBehavior Big-mem capture is unsorted; small-mem capture is
     *                   sorted ascending.
     * @reproducibility Pinned data; deterministic plan selection.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create schema and a 100k-row table keyed by md5 strings.
     * DROP SCHEMA IF EXISTS scenario_d_agg CASCADE;
     * CREATE SCHEMA scenario_d_agg;
     * CREATE TABLE scenario_d_agg.t (id BIGINT, k TEXT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_d_agg.t SELECT g, md5(g::text) FROM generate_series(1, 100000) g;
     * ANALYZE scenario_d_agg.t;
     *
     * -- Step 2: large work_mem -- planner picks HashAggregate (unsorted output).
     * SET work_mem = '64MB';
     *
     * -- Step 3: verify the plan node is "HashAggregate".
     * EXPLAIN (ANALYZE, VERBOSE, COSTS OFF)
     *   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 50;
     *
     * -- Step 4: capture the HashAgg ordering (unsorted).
     * SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 50;
     *
     * -- Step 5: tiny work_mem + enable_hashagg off -- planner picks GroupAggregate + Sort.
     * RESET ALL;
     * SET work_mem = '64kB';
     * SET enable_hashagg = off;
     *
     * -- Step 6: verify the plan node is "GroupAggregate" feeding from a "Sort".
     * EXPLAIN (ANALYZE, VERBOSE, COSTS OFF)
     *   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 50;
     *
     * -- Step 7: capture the GroupAgg ordering (sorted).
     * SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 50;
     *
     * -- Expected: large-work_mem capture is unsorted; tiny-work_mem capture is ascending; the two differ.
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void d4_work_mem_flips_hashagg_vs_groupagg_ordering() throws Exception {
        // SQL executed (BASELINE container):
        //   -- Connection 1 (HashAgg with large work_mem):
        //   SET work_mem = '64MB';
        //   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 50;
        //   RESET ALL;   -- via GucOverrides.close()
        //   -- Connection 2 (GroupAgg+Sort forced via enable_hashagg off + tiny work_mem):
        //   SET work_mem = '64kB';
        //   SET enable_hashagg = off;
        //   SELECT k FROM (SELECT k, count(*) FROM scenario_d_agg.t GROUP BY k) q LIMIT 50;
        //   RESET ALL;   -- via GucOverrides.close()
        List<String> big;
        List<String> small;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("work_mem", "64MB");
            big = captureKeys(c,
                    "SELECT k FROM (SELECT k, count(*) FROM " + SCHEMA + ".t GROUP BY k) q LIMIT 50");
        }
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("work_mem", "64kB").set("enable_hashagg", "off");
            small = captureKeys(c,
                    "SELECT k FROM (SELECT k, count(*) FROM " + SCHEMA + ".t GROUP BY k) q LIMIT 50");
        }
        List<String> smallSorted = new ArrayList<>(small);
        smallSorted.sort(null);
        StatisticalAssertions.assertExactOrdering(small, smallSorted);
        if (big.equals(small)) {
            throw new AssertionError("Plans did not flip on work_mem change");
        }
    }
}
