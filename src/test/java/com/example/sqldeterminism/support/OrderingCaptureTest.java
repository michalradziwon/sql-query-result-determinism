package com.example.sqldeterminism.support;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OrderingCaptureTest {

    @Test
    void captures_long_column_in_arrival_order() throws Exception {
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS capture_test");
            s.execute("CREATE TABLE capture_test (id BIGINT)");
            s.execute("INSERT INTO capture_test VALUES (10), (20), (30)");
        }

        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT id FROM capture_test");
             ResultSet rs = ps.executeQuery()) {
            List<Long> captured = OrderingCapture.captureLongs(rs, "id");
            assertThat(captured).containsExactly(10L, 20L, 30L);
        }
    }

    @Test
    void distinct_count_returns_unique_orderings() {
        List<List<Long>> runs = List.of(
                List.of(1L, 2L, 3L),
                List.of(1L, 2L, 3L),
                List.of(3L, 2L, 1L)
        );
        assertThat(OrderingCapture.distinctOrderingCount(runs)).isEqualTo(2);
    }
}
