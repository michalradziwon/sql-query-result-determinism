package com.example.sqldeterminism.support;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresContainerProfileTest {

    @Test
    void baseline_container_starts_with_pg14_and_sync_seqscans_off() throws Exception {
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SHOW server_version_num")) {
            rs.next();
            int version = Integer.parseInt(rs.getString(1));
            assertThat(version).isBetween(140000, 149999);
        }

        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SHOW synchronize_seqscans")) {
            rs.next();
            assertThat(rs.getString(1)).isEqualTo("off");
        }
    }

    @Test
    void sync_seqscans_trigger_container_has_setting_on_and_small_shared_buffers() throws Exception {
        try (Connection c = PostgresContainerProfile.SYNC_SEQSCANS_TRIGGER.dataSource().getConnection();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SHOW synchronize_seqscans")) {
            rs.next();
            assertThat(rs.getString(1)).isEqualTo("on");
        }

        try (Connection c = PostgresContainerProfile.SYNC_SEQSCANS_TRIGGER.dataSource().getConnection();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SHOW shared_buffers")) {
            rs.next();
            assertThat(rs.getString(1)).isEqualTo("16MB");
        }
    }

    @Test
    void parallel_friendly_container_has_workers_enabled() throws Exception {
        try (Connection c = PostgresContainerProfile.PARALLEL_FRIENDLY.dataSource().getConnection();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SHOW max_parallel_workers_per_gather")) {
            rs.next();
            assertThat(Integer.parseInt(rs.getString(1))).isGreaterThanOrEqualTo(4);
        }
    }

    @AfterAll
    static void tearDown() {
        PostgresContainerProfile.shutdownAll();
    }
}
