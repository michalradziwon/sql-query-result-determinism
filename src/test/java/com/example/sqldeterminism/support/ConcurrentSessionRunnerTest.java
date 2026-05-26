package com.example.sqldeterminism.support;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ConcurrentSessionRunnerTest {

    @Test
    void runs_query_N_times_across_K_threads_and_returns_captures() throws Exception {
        try (Connection setup = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = setup.createStatement()) {
            s.execute("DROP TABLE IF EXISTS runner_test");
            s.execute("CREATE TABLE runner_test (id BIGINT)");
            s.execute("INSERT INTO runner_test SELECT generate_series(1, 100)");
        }

        ConcurrentSessionRunner runner = new ConcurrentSessionRunner(
                PostgresContainerProfile.BASELINE.dataSource(), 2);

        List<List<Long>> captures = runner.runQueryNTimes(
                "SELECT id FROM runner_test LIMIT 5", "id", 20);

        assertThat(captures).hasSize(20);
        captures.forEach(c -> assertThat(c).hasSize(5));
    }
}
