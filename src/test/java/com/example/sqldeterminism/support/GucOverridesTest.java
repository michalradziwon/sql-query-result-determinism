package com.example.sqldeterminism.support;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

class GucOverridesTest {

    @Test
    void set_local_then_reset_returns_to_default() throws Exception {
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection()) {
            try (GucOverrides g = GucOverrides.on(c)) {
                g.set("enable_seqscan", "off");
                String value = showGuc(c, "enable_seqscan");
                assertThat(value).isEqualTo("off");
            }
            // After close, RESET ALL has been issued.
            String value = showGuc(c, "enable_seqscan");
            assertThat(value).isEqualTo("on");
        }
    }

    private String showGuc(Connection c, String name) throws Exception {
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SHOW " + name)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
