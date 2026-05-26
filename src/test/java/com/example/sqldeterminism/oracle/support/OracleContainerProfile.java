package com.example.sqldeterminism.oracle.support;

import org.testcontainers.oracle.OracleContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicReference;

import oracle.jdbc.pool.OracleDataSource;

/**
 * Singleton lazy Oracle Free container shared across all Oracle ITs in a JVM run.
 * Image: gvenzl/oracle-free:slim-faststart (multi-arch, ARM64-native on Apple Silicon).
 */
public final class OracleContainerProfile {
    public static final OracleContainerProfile INSTANCE = new OracleContainerProfile();

    private static final String IMAGE = System.getProperty(
            "oracle.image", "gvenzl/oracle-free:slim-faststart");

    private final AtomicReference<OracleContainer> containerRef = new AtomicReference<>();

    static {
        Runtime.getRuntime().addShutdownHook(
                new Thread(OracleContainerProfile::shutdown, "oracle-profile-shutdown"));
    }

    private OracleContainerProfile() {}

    public OracleContainer container() {
        OracleContainer existing = containerRef.get();
        if (existing != null) return existing;
        synchronized (this) {
            existing = containerRef.get();
            if (existing != null) return existing;
            // Note: do NOT call withDatabaseName("FREEPDB1") - the OracleContainer
            // rejects that explicit name because freepdb1 is already the image's default PDB.
            // Username/password also fall back to testcontainers defaults (test / test).
            OracleContainer c = new OracleContainer(
                    DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("gvenzl/oracle-free"))
                    .withReuse(false);
            c.start();
            containerRef.set(c);
            return c;
        }
    }

    public DataSource dataSource() {
        OracleContainer c = container();
        try {
            OracleDataSource ds = new OracleDataSource();
            ds.setURL(c.getJdbcUrl());
            ds.setUser(c.getUsername());
            ds.setPassword(c.getPassword());
            return ds;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to build OracleDataSource", e);
        }
    }

    public static synchronized void shutdown() {
        OracleContainer c = INSTANCE.containerRef.getAndSet(null);
        if (c != null && c.isRunning()) c.stop();
    }
}
