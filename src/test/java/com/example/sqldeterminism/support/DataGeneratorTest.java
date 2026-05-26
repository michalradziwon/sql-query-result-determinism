package com.example.sqldeterminism.support;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DataGeneratorTest {

    @Test
    void seeded_generate_produces_byte_identical_data_across_runs() throws Exception {
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection()) {
            try (Statement s = c.createStatement()) {
                s.execute("DROP SCHEMA IF EXISTS datagen_test CASCADE");
                s.execute("CREATE SCHEMA datagen_test");
            }

            DataGenerator.createSimpleNumericTable(c, "datagen_test.t1", 1000, 0.42);
            List<Long> firstRun = readAllIds(c, "datagen_test.t1");

            try (Statement s = c.createStatement()) {
                s.execute("DROP TABLE datagen_test.t1");
            }
            DataGenerator.createSimpleNumericTable(c, "datagen_test.t1", 1000, 0.42);
            List<Long> secondRun = readAllIds(c, "datagen_test.t1");

            assertThat(secondRun).isEqualTo(firstRun);
        }
    }

    private List<Long> readAllIds(Connection c, String table) throws Exception {
        List<Long> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM " + table + " ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(rs.getLong(1));
        }
        return out;
    }
}
