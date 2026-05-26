package com.example.sqldeterminism.support;

import org.junit.jupiter.api.BeforeEach;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Base class for every {@code *IT} scenario test. Each subclass selects its
 * profile by overriding {@link #profile()}. The data source is taken from the
 * profile's singleton container. A {@link #newConnection()} factory is provided
 * for scenarios that need multiple concurrent sessions.
 * <p>
 * {@link #resetSessionGucs(Connection)} is called automatically before each test
 * so per-test {@code SET} statements do not leak across methods.
 */
public abstract class BaseOrderingIT {

    protected PostgresContainerProfile profile() {
        return PostgresContainerProfile.BASELINE;
    }

    protected DataSource dataSource() {
        return profile().dataSource();
    }

    protected Connection newConnection() throws SQLException {
        Connection c = dataSource().getConnection();
        c.setAutoCommit(true);
        return c;
    }

    @BeforeEach
    void resetSessionDefaults() throws SQLException {
        try (Connection c = newConnection()) {
            resetSessionGucs(c);
        }
    }

    /** Override only when a scenario needs a non-default per-test reset. */
    protected void resetSessionGucs(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("RESET ALL");
        }
    }
}
