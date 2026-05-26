package com.example.sqldeterminism.support;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Forces the planner to choose a parallel plan by zeroing out the relevant
 * cost thresholds at the session level. Only useful in combination with the
 * {@link PostgresContainerProfile#PARALLEL_FRIENDLY} profile (which already
 * provides server-level {@code max_parallel_workers}).
 *
 * <p>SQL emitted by each method:
 *
 * <p>{@link #forceParallel(Connection, int)} (session-level GUC overrides via GucOverrides.setInt):
 * <pre>
 *   SET max_parallel_workers_per_gather = &lt;workersPerGather&gt;;
 *   SET min_parallel_table_scan_size = 0;
 *   SET min_parallel_index_scan_size = 0;
 *   SET parallel_setup_cost = 0;
 *   SET parallel_tuple_cost = 0;
 * </pre>
 * Note: the caller is responsible for cleanup. GUCs are reset by a subsequent
 * RESET ALL (typically issued by GucOverrides.close() or a @BeforeEach hook).
 */
public final class ParallelModeSetup {

    private ParallelModeSetup() {}

    /** Apply session-level GUCs guaranteeing the planner will parallelize. */
    public static void forceParallel(Connection c, int workersPerGather) throws SQLException {
        GucOverrides g = GucOverrides.on(c);
        g.setInt("max_parallel_workers_per_gather", workersPerGather);
        g.setInt("min_parallel_table_scan_size", 0);
        g.setInt("min_parallel_index_scan_size", 0);
        g.setInt("parallel_setup_cost", 0);
        g.setInt("parallel_tuple_cost", 0);
        // Note: caller does not close g - the BeforeEach RESET ALL handles cleanup.
    }
}
