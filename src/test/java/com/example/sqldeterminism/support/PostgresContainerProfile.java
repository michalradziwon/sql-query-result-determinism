package com.example.sqldeterminism.support;

import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import javax.sql.DataSource;
import java.util.concurrent.atomic.AtomicReference;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Three PG 14 Testcontainers profiles. Each profile is a singleton container
 * lazily started on first use and shared across all tests that select it.
 * <p>
 * Containers stay up for the JVM run. {@link #shutdownAll()} is called by
 * a JVM shutdown hook so manual cleanup is not required.
 */
public enum PostgresContainerProfile {
    BASELINE("pg14/baseline.conf"),
    PARALLEL_FRIENDLY("pg14/parallel-friendly.conf"),
    SYNC_SEQSCANS_TRIGGER("pg14/sync-seqscans-trigger.conf");

    private static final String PG_IMAGE = System.getProperty("pg.image", "postgres:14-alpine");

    private final String confResourcePath;
    private final AtomicReference<PostgreSQLContainer<?>> containerRef = new AtomicReference<>();

    PostgresContainerProfile(String confResourcePath) {
        this.confResourcePath = confResourcePath;
    }

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(PostgresContainerProfile::shutdownAll, "pg-profiles-shutdown"));
    }

    /** Lazily start (or return) the container for this profile. */
    public PostgreSQLContainer<?> container() {
        PostgreSQLContainer<?> existing = containerRef.get();
        if (existing != null) return existing;
        synchronized (this) {
            existing = containerRef.get();
            if (existing != null) return existing;
            PostgreSQLContainer<?> c = new PostgreSQLContainer<>(PG_IMAGE)
                    .withDatabaseName("ordering")
                    .withUsername("ordering")
                    .withPassword("ordering")
                    .withCopyFileToContainer(
                            MountableFile.forClasspathResource(confResourcePath),
                            "/etc/postgresql/postgresql.conf")
                    .withCommand("postgres", "-c", "config_file=/etc/postgresql/postgresql.conf");
            c.start();
            containerRef.set(c);
            return c;
        }
    }

    public DataSource dataSource() {
        PostgreSQLContainer<?> c = container();
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(c.getJdbcUrl());
        ds.setUser(c.getUsername());
        ds.setPassword(c.getPassword());
        return ds;
    }

    /** Stop every started container. Idempotent. */
    public static synchronized void shutdownAll() {
        for (PostgresContainerProfile p : values()) {
            PostgreSQLContainer<?> c = p.containerRef.getAndSet(null);
            if (c != null && c.isRunning()) {
                c.stop();
            }
        }
    }
}
