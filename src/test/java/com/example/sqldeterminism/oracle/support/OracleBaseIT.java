package com.example.sqldeterminism.oracle.support;

import org.junit.jupiter.api.Tag;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Base class for every Oracle IT. Tags every subclass with {@code oracle}. */
@Tag("oracle")
public abstract class OracleBaseIT {

    protected DataSource dataSource() {
        return OracleContainerProfile.INSTANCE.dataSource();
    }

    protected Connection newConnection() throws SQLException {
        Connection c = dataSource().getConnection();
        c.setAutoCommit(true);
        return c;
    }

    /** Drops a list of tables ignoring "does not exist" errors. */
    protected void dropIfExists(Connection c, String... tables) throws SQLException {
        try (Statement s = c.createStatement()) {
            for (String t : tables) {
                try { s.execute("DROP TABLE " + t + " PURGE"); }
                catch (SQLException ignored) { /* ORA-00942 */ }
            }
        }
    }
}
