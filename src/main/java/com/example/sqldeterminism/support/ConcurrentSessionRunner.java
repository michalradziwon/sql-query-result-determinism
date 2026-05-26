package com.example.sqldeterminism.support;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Runs the same query N times spread across K threads, each with its own JDBC
 * connection. Returns one {@code List<Long>} capture per execution in the order
 * the executions completed. Used for scenarios where cross-session interference
 * (e.g., synchronize_seqscans) is the mechanism being demonstrated.
 */
public final class ConcurrentSessionRunner {

    private final DataSource dataSource;
    private final int threads;

    public ConcurrentSessionRunner(DataSource dataSource, int threads) {
        if (threads < 1) throw new IllegalArgumentException("threads >= 1 required");
        this.dataSource = dataSource;
        this.threads = threads;
    }

    public List<List<Long>> runQueryNTimes(String sql, String column, int n) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<Long>>> futures = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(captureOnce(sql, column)));
            }
            List<List<Long>> out = new ArrayList<>(n);
            for (Future<List<Long>> f : futures) {
                out.add(f.get(60, TimeUnit.SECONDS));
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    private Callable<List<Long>> captureOnce(String sql, String column) {
        return () -> {
            try (Connection c = dataSource.getConnection();
                 PreparedStatement ps = c.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                return OrderingCapture.captureLongs(rs, column);
            }
        };
    }
}
