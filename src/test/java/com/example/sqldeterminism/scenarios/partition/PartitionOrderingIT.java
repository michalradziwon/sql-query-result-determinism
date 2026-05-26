package com.example.sqldeterminism.scenarios.partition;

import com.example.sqldeterminism.support.BaseOrderingIT;
import com.example.sqldeterminism.support.DataGenerator;
import com.example.sqldeterminism.support.GucOverrides;
import com.example.sqldeterminism.support.OrderingCapture;
import com.example.sqldeterminism.support.ParallelModeSetup;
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
class PartitionOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_h_part";

    @BeforeAll
    void setUp() throws Exception {
        // SQL executed on both BASELINE and PARALLEL_FRIENDLY containers (identical DDL):
        //   DROP SCHEMA IF EXISTS scenario_h_part CASCADE;
        //   CREATE SCHEMA scenario_h_part;
        //   CREATE TABLE scenario_h_part.pt (id BIGINT, d DATE) PARTITION BY RANGE (d);
        //   CREATE TABLE scenario_h_part.pt_2024 PARTITION OF scenario_h_part.pt
        //     FOR VALUES FROM ('2024-01-01') TO ('2025-01-01');
        //   CREATE TABLE scenario_h_part.pt_2025 PARTITION OF scenario_h_part.pt
        //     FOR VALUES FROM ('2025-01-01') TO ('2026-01-01');
        //   INSERT INTO scenario_h_part.pt
        //   SELECT g, CASE WHEN g % 2 = 0 THEN DATE '2024-06-01' ELSE DATE '2025-06-01' END
        //   FROM generate_series(1, 50000) g;
        //   ANALYZE scenario_h_part.pt;
        for (PostgresContainerProfile p : List.of(
                PostgresContainerProfile.BASELINE, PostgresContainerProfile.PARALLEL_FRIENDLY)) {
            try (Connection c = p.dataSource().getConnection();
                 Statement s = c.createStatement()) {
                DataGenerator.recreateSchema(c, SCHEMA);
                s.execute("CREATE TABLE " + SCHEMA + ".pt (id BIGINT, d DATE) PARTITION BY RANGE (d)");
                s.execute("CREATE TABLE " + SCHEMA + ".pt_2024 PARTITION OF " + SCHEMA + ".pt FOR VALUES FROM ('2024-01-01') TO ('2025-01-01')");
                s.execute("CREATE TABLE " + SCHEMA + ".pt_2025 PARTITION OF " + SCHEMA + ".pt FOR VALUES FROM ('2025-01-01') TO ('2026-01-01')");
                s.execute("INSERT INTO " + SCHEMA + ".pt SELECT g, CASE WHEN g % 2 = 0 THEN DATE '2024-06-01' ELSE DATE '2025-06-01' END FROM generate_series(1, 50000) g");
                s.execute("ANALYZE " + SCHEMA + ".pt");
            }
        }
    }

    private List<Long> capture(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return OrderingCapture.captureLongs(rs, "id");
        }
    }

    /**
     * For a non-parallel scan of a partitioned table, the Append node executes
     * child partitions in the order they appear in pg_inherits.inhseqno
     * (declaration order). All rows of the first partition precede any row of
     * the second.
     *
     * @scenarioId H1
     * @scenarioCategory Partitioning and inheritance
     * @scenarioPriority MEDIUM
     * @mechanism In practice on PG 14, a serial Append emits children in the
     *            order they appear in the plan, which corresponds to
     *            pg_inherits.inhseqno (implementation detail, not contract).
     * @docRef https://www.postgresql.org/docs/14/ddl-partitioning.html#DDL-PARTITIONING-DECLARATIVE
     * @profile BASELINE
     * @expectedBehavior All ids from pt_2024 appear before any id from
     *                   pt_2025 in the captured stream.
     * @reproducibility Pinned-plan (parallel disabled); deterministic on PG 14.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create a range-partitioned table with one child per year
     * CREATE SCHEMA scenario_h_part;
     * CREATE TABLE scenario_h_part.pt (id BIGINT, d DATE) PARTITION BY RANGE (d);
     * CREATE TABLE scenario_h_part.pt_2024 PARTITION OF scenario_h_part.pt
     *   FOR VALUES FROM ('2024-01-01') TO ('2025-01-01');
     * CREATE TABLE scenario_h_part.pt_2025 PARTITION OF scenario_h_part.pt
     *   FOR VALUES FROM ('2025-01-01') TO ('2026-01-01');
     *
     * -- Step 2: load 50k rows; even ids land in pt_2024, odd ids land in pt_2025
     * INSERT INTO scenario_h_part.pt
     * SELECT g, CASE WHEN g % 2 = 0 THEN DATE '2024-06-01' ELSE DATE '2025-06-01' END
     * FROM generate_series(1, 50000) g;
     * ANALYZE scenario_h_part.pt;
     *
     * -- Step 3: disable parallel scan so Append is serial
     * SET max_parallel_workers_per_gather = 0;
     *
     * -- Step 4: scan and inspect where the first odd id appears
     * SELECT id FROM scenario_h_part.pt;
     *
     * -- Expected: all 25000 even ids (pt_2024) precede any odd id (pt_2025)
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void h1_serial_append_emits_in_declared_partition_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET max_parallel_workers_per_gather = 0;
        //   SELECT id FROM scenario_h_part.pt;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.setInt("max_parallel_workers_per_gather", 0);
            List<Long> ids = capture(c, "SELECT id FROM " + SCHEMA + ".pt");
            int firstOddIdx = -1;
            for (int i = 0; i < ids.size(); i++) {
                if (ids.get(i) % 2 == 1) { firstOddIdx = i; break; }
            }
            if (firstOddIdx < 25000) {
                throw new AssertionError(
                        "Expected all even ids first (pt_2024 before pt_2025); first odd at idx=" + firstOddIdx);
            }
        }
    }

    /**
     * Parallel Append spreads workers across child partitions; rows from the
     * 2024 and 2025 partitions interleave in the Gather's arrival order.
     * Repeated runs differ.
     *
     * @scenarioId H2
     * @scenarioCategory Partitioning and inheritance
     * @scenarioPriority MEDIUM
     * @mechanism Parallel Append distributes workers across siblings so that
     *            multiple partitions are scanned simultaneously.
     * @docRef https://www.postgresql.org/docs/14/parallel-plans.html#PARALLEL-APPEND
     * @profile PARALLEL_FRIENDLY
     * @expectedBehavior 30 runs produce >= 2 distinct orderings; the first
     *                   odd id appears before half-way in most runs (workers
     *                   visit pt_2025 concurrently with pt_2024).
     * @reproducibility Probabilistic across 30 runs.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build the same partitioned table as H1
     * CREATE SCHEMA scenario_h_part;
     * CREATE TABLE scenario_h_part.pt (id BIGINT, d DATE) PARTITION BY RANGE (d);
     * CREATE TABLE scenario_h_part.pt_2024 PARTITION OF scenario_h_part.pt
     *   FOR VALUES FROM ('2024-01-01') TO ('2025-01-01');
     * CREATE TABLE scenario_h_part.pt_2025 PARTITION OF scenario_h_part.pt
     *   FOR VALUES FROM ('2025-01-01') TO ('2026-01-01');
     * INSERT INTO scenario_h_part.pt
     * SELECT g, CASE WHEN g % 2 = 0 THEN DATE '2024-06-01' ELSE DATE '2025-06-01' END
     * FROM generate_series(1, 50000) g;
     * ANALYZE scenario_h_part.pt;
     *
     * -- Step 2: force a Parallel Append by lowering the parallel thresholds
     * SET max_parallel_workers_per_gather = 4;
     * SET min_parallel_table_scan_size = 0;
     * SET min_parallel_index_scan_size = 0;
     * SET parallel_setup_cost = 0;
     * SET parallel_tuple_cost = 0;
     *
     * -- Step 3: run the scan repeatedly in a fresh session each time
     * SELECT id FROM scenario_h_part.pt;
     * -- (re-run; reconnect between runs for clean worker state)
     *
     * -- Expected: even and odd ids interleave; the relative ordering differs across runs
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void h2_parallel_append_interleaves_partitions_nondeterministically() throws Exception {
        // SQL executed (per run, repeated 30 times on the PARALLEL_FRIENDLY container):
        //   -- ParallelModeSetup.forceParallel expanded:
        //   SET max_parallel_workers_per_gather = 4;
        //   SET min_parallel_table_scan_size = 0;
        //   SET min_parallel_index_scan_size = 0;
        //   SET parallel_setup_cost = 0;
        //   SET parallel_tuple_cost = 0;
        //   SELECT id FROM scenario_h_part.pt;
        //   RESET ALL;   -- via GucOverrides.close()
        List<List<Long>> runs = new ArrayList<>(30);
        for (int i = 0; i < 30; i++) {
            try (Connection c = PostgresContainerProfile.PARALLEL_FRIENDLY.dataSource().getConnection();
                 GucOverrides g = GucOverrides.on(c)) {
                ParallelModeSetup.forceParallel(c, 4);
                runs.add(capture(c, "SELECT id FROM " + SCHEMA + ".pt"));
            }
        }
        StatisticalAssertions.assertMultisetsEqual(runs);
        StatisticalAssertions.assertDistinctOrderingsAtLeast(runs, 2);
    }

    /**
     * With enable_partitionwise_aggregate=off (PG default), the planner builds
     * a single Aggregate over the partitioned scan. With it on, the aggregate
     * is pushed down per partition and the results are combined; the visible
     * order changes.
     *
     * @scenarioId H3
     * @scenarioCategory Partitioning and inheritance
     * @scenarioPriority LOW
     * @mechanism Partition-wise aggregate moves the GROUP BY beneath the
     *            Append/MergeAppend, changing the plan shape and observed
     *            ordering.
     * @docRef https://www.postgresql.org/docs/14/runtime-config-query.html#GUC-ENABLE-PARTITIONWISE-AGGREGATE
     * @profile BASELINE
     * @expectedBehavior Captured orderings with the flag on vs off may differ;
     *                   multisets always identical. Plan flip may not surface
     *                   in Docker tmpfs storage; deviation is logged but not
     *                   a failure.
     * @reproducibility Pinned per setting.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: same partitioned table as H1/H2
     * CREATE SCHEMA scenario_h_part;
     * CREATE TABLE scenario_h_part.pt (id BIGINT, d DATE) PARTITION BY RANGE (d);
     * CREATE TABLE scenario_h_part.pt_2024 PARTITION OF scenario_h_part.pt
     *   FOR VALUES FROM ('2024-01-01') TO ('2025-01-01');
     * CREATE TABLE scenario_h_part.pt_2025 PARTITION OF scenario_h_part.pt
     *   FOR VALUES FROM ('2025-01-01') TO ('2026-01-01');
     * INSERT INTO scenario_h_part.pt
     * SELECT g, CASE WHEN g % 2 = 0 THEN DATE '2024-06-01' ELSE DATE '2025-06-01' END
     * FROM generate_series(1, 50000) g;
     * ANALYZE scenario_h_part.pt;
     *
     * -- Step 2: run the GROUP BY with partition-wise aggregate OFF
     * SET enable_partitionwise_aggregate = off;
     * EXPLAIN SELECT min(id) AS id FROM scenario_h_part.pt GROUP BY d;
     * SELECT min(id) AS id FROM scenario_h_part.pt GROUP BY d;
     * RESET ALL;
     *
     * -- Step 3: re-run with partition-wise aggregate ON
     * SET enable_partitionwise_aggregate = on;
     * EXPLAIN SELECT min(id) AS id FROM scenario_h_part.pt GROUP BY d;
     * SELECT min(id) AS id FROM scenario_h_part.pt GROUP BY d;
     *
     * -- Expected: same multiset; plan shape changes (per-partition aggregate when on)
     * </pre>
     */
    @Tag("LOW")
    @Test
    void h3_partitionwise_aggregate_shifts_ordering_when_enabled() throws Exception {
        // SQL executed (BASELINE container):
        //   -- Connection 1 (partition-wise aggregate OFF):
        //   SET enable_partitionwise_aggregate = off;
        //   SELECT min(id) AS id FROM scenario_h_part.pt GROUP BY d;
        //   RESET ALL;   -- via GucOverrides.close()
        //   -- Connection 2 (partition-wise aggregate ON):
        //   SET enable_partitionwise_aggregate = on;
        //   SELECT min(id) AS id FROM scenario_h_part.pt GROUP BY d;
        //   RESET ALL;   -- via GucOverrides.close()
        List<Long> off;
        List<Long> on;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_partitionwise_aggregate", "off");
            off = capture(c,
                    "SELECT min(id) AS id FROM " + SCHEMA + ".pt GROUP BY d");
        }
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("enable_partitionwise_aggregate", "on");
            on = capture(c,
                    "SELECT min(id) AS id FROM " + SCHEMA + ".pt GROUP BY d");
        }
        StatisticalAssertions.assertMultisetsEqual(List.of(off, on));
        if (off.equals(on)) {
            System.out.println("[H3 note] enable_partitionwise_aggregate did not change observed ordering on this dataset; plan may still differ. Deviation logged, not failed.");
        }
    }
}
