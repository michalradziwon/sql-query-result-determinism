package com.example.sqldeterminism.scenarios.insert_placement;

import com.example.sqldeterminism.support.BaseOrderingIT;
import com.example.sqldeterminism.support.DataGenerator;
import com.example.sqldeterminism.support.GucOverrides;
import com.example.sqldeterminism.support.OrderingCapture;
import com.example.sqldeterminism.support.PostgresContainerProfile;
import com.example.sqldeterminism.support.StatisticalAssertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InsertPlacementOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_k_ins";

    @BeforeAll
    void setUp() throws Exception {
        // SQL executed (BASELINE container):
        //   DROP SCHEMA IF EXISTS scenario_k_ins CASCADE;
        //   CREATE SCHEMA scenario_k_ins;
        //   CREATE TABLE scenario_k_ins.source (id BIGINT, k INT);
        //   SELECT setseed(0.42);
        //   INSERT INTO scenario_k_ins.source SELECT g, (g * 99991) % 1000 FROM generate_series(1, 5000) g;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            s.execute("CREATE TABLE " + SCHEMA + ".source (id BIGINT, k INT)");
            s.execute("SELECT setseed(0.42)");
            s.execute("INSERT INTO " + SCHEMA + ".source SELECT g, (g * 99991) % 1000 FROM generate_series(1, 5000) g");
        }
    }

    private List<Long> capture(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return OrderingCapture.captureLongs(rs, "id");
        }
    }

    /**
     * INSERT ... SELECT ... ORDER BY k populates the target in order of arrival
     * at the executor's top node. The physical heap, however, may not preserve
     * that order: row placement uses the FSM and depends on page-size and
     * fill-factor. A subsequent unordered scan can therefore return rows in
     * a different order from the SELECT side.
     *
     * @scenarioId K1
     * @scenarioCategory INSERT-time row placement
     * @scenarioPriority HIGH
     * @mechanism INSERT writes rows in arrival order to whatever page the FSM
     *            chooses. There is no documented contract that physical heap
     *            order equals the SELECT-side ORDER BY.
     * @docRef https://www.postgresql.org/docs/14/storage-fsm.html
     * @profile BASELINE
     * @expectedBehavior Heap scan order equals ctid (physical) order; the
     *                   SELECT-side ORDER BY does not pin physical placement
     *                   (see K3 for the PG 14 incidental coincidence on fresh
     *                   heaps). Multisets are equal.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: set up the source table with 5000 deterministic rows
     * CREATE SCHEMA scenario_k_ins;
     * CREATE TABLE scenario_k_ins.source (id BIGINT, k INT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_k_ins.source SELECT g, (g * 99991) % 1000 FROM generate_series(1, 5000) g;
     *
     * -- Step 2: disable synchronized seqscans so scan order is page-zero based
     * SET synchronize_seqscans = off;
     *
     * -- Step 3: populate target with INSERT ... SELECT ... ORDER BY k, id
     * CREATE TABLE scenario_k_ins.target_k1 (id BIGINT, k INT);
     * INSERT INTO scenario_k_ins.target_k1 SELECT id, k FROM scenario_k_ins.source ORDER BY k, id;
     *
     * -- Step 4: compare unordered scan to ORDER BY k, id and to ORDER BY ctid
     * SELECT id FROM scenario_k_ins.target_k1;
     * SELECT id FROM scenario_k_ins.target_k1 ORDER BY k, id;
     * SELECT id FROM scenario_k_ins.target_k1 ORDER BY ctid;
     *
     * -- Expected: heap scan order matches ORDER BY ctid, not ORDER BY k, id.
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void k1_insert_select_order_by_does_not_pin_heap_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET synchronize_seqscans = off;
        //   DROP TABLE IF EXISTS scenario_k_ins.target_k1;
        //   CREATE TABLE scenario_k_ins.target_k1 (id BIGINT, k INT);
        //   INSERT INTO scenario_k_ins.target_k1 SELECT id, k FROM scenario_k_ins.source ORDER BY k, id;
        //   SELECT id FROM scenario_k_ins.target_k1;
        //   SELECT id FROM scenario_k_ins.target_k1 ORDER BY k, id;
        //   SELECT id FROM scenario_k_ins.target_k1 ORDER BY ctid;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("synchronize_seqscans", "off");
            s.execute("DROP TABLE IF EXISTS " + SCHEMA + ".target_k1");
            s.execute("CREATE TABLE " + SCHEMA + ".target_k1 (id BIGINT, k INT)");
            s.execute("INSERT INTO " + SCHEMA + ".target_k1 SELECT id, k FROM " + SCHEMA + ".source ORDER BY k, id");

            List<Long> scanIds = capture(c, "SELECT id FROM " + SCHEMA + ".target_k1");
            List<Long> sortedByK = capture(c,
                    "SELECT id FROM " + SCHEMA + ".target_k1 ORDER BY k, id");
            StatisticalAssertions.assertMultisetsEqual(List.of(scanIds, sortedByK));
            List<Long> sortedByCtid = capture(c,
                    "SELECT id FROM " + SCHEMA + ".target_k1 ORDER BY ctid");
            StatisticalAssertions.assertExactOrdering(scanIds, sortedByCtid);
        }
    }

    /**
     * CREATE TABLE AS uses the same row-arrival mechanism as INSERT ... SELECT.
     * The ORDER BY in the SELECT is applied during execution but the target
     * relation's physical heap order is governed by page-level allocation,
     * not by the SELECT-side sort.
     *
     * @scenarioId K2
     * @scenarioCategory INSERT-time row placement
     * @scenarioPriority MEDIUM
     * @mechanism Same as K1; CREATE TABLE AS is INSERT-shaped under the hood.
     * @docRef https://www.postgresql.org/docs/14/storage-fsm.html
     * @profile BASELINE
     * @expectedBehavior Scan order matches ctid order, not the SELECT-side k order.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: set up the source table (skip if already created for K1)
     * CREATE SCHEMA IF NOT EXISTS scenario_k_ins;
     * CREATE TABLE IF NOT EXISTS scenario_k_ins.source (id BIGINT, k INT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_k_ins.source SELECT g, (g * 99991) % 1000 FROM generate_series(1, 5000) g;
     *
     * -- Step 2: disable synchronized seqscans
     * SET synchronize_seqscans = off;
     *
     * -- Step 3: build target via CREATE TABLE AS with ORDER BY
     * CREATE TABLE scenario_k_ins.target_k2 AS SELECT id, k FROM scenario_k_ins.source ORDER BY k, id;
     *
     * -- Step 4: compare unordered scan to ORDER BY ctid
     * SELECT id FROM scenario_k_ins.target_k2;
     * SELECT id FROM scenario_k_ins.target_k2 ORDER BY ctid;
     *
     * -- Expected: heap scan order equals ORDER BY ctid order (physical placement governs).
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void k2_create_table_as_select_order_by_does_not_pin_heap_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET synchronize_seqscans = off;
        //   DROP TABLE IF EXISTS scenario_k_ins.target_k2;
        //   CREATE TABLE scenario_k_ins.target_k2 AS SELECT id, k FROM scenario_k_ins.source ORDER BY k, id;
        //   SELECT id FROM scenario_k_ins.target_k2;
        //   SELECT id FROM scenario_k_ins.target_k2 ORDER BY ctid;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("synchronize_seqscans", "off");
            s.execute("DROP TABLE IF EXISTS " + SCHEMA + ".target_k2");
            s.execute("CREATE TABLE " + SCHEMA + ".target_k2 AS SELECT id, k FROM " + SCHEMA + ".source ORDER BY k, id");
            List<Long> scan = capture(c, "SELECT id FROM " + SCHEMA + ".target_k2");
            List<Long> byCtid = capture(c, "SELECT id FROM " + SCHEMA + ".target_k2 ORDER BY ctid");
            StatisticalAssertions.assertExactOrdering(scan, byCtid);
        }
    }

    /**
     * On PG 14 a CTAS with ORDER BY on a fresh, contiguous table actually does
     * preserve the SELECT-side arrival order in the heap: rows are written
     * sequentially to pages from block 0, so the heap scan order matches the
     * INSERT arrival order.  This test pins that observed behaviour: when no
     * fragmentation or concurrent activity perturbs page allocation, heap scan
     * order == ctid order == SELECT-side (k, id) order.
     * <p>
     * Contrast with K1/K2 which verify only the weaker ctid-vs-scan identity.
     * K3 documents the additional coincidence that is true for fresh tables but
     * is NOT a documented PG contract.
     *
     * @scenarioId K3
     * @scenarioCategory INSERT-time row placement
     * @scenarioPriority MEDIUM
     * @mechanism On a fresh table with no dead tuples the FSM is not consulted;
     *            rows land in the heap extension pages in arrival order.
     *            ctid order therefore matches SELECT-side ORDER BY order on PG 14.
     * @docRef https://www.postgresql.org/docs/14/storage-page-layout.html
     * @profile BASELINE
     * @expectedBehavior Heap scan of a fresh CTAS target matches the
     *                   SELECT-side (k, id) arrival order because pages are
     *                   allocated sequentially from block 0.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: set up the source table (skip if already created)
     * CREATE SCHEMA IF NOT EXISTS scenario_k_ins;
     * CREATE TABLE IF NOT EXISTS scenario_k_ins.source (id BIGINT, k INT);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_k_ins.source SELECT g, (g * 99991) % 1000 FROM generate_series(1, 5000) g;
     *
     * -- Step 2: disable synchronized seqscans
     * SET synchronize_seqscans = off;
     *
     * -- Step 3: create a fresh CTAS target (no prior fragmentation, no FSM entries)
     * CREATE TABLE scenario_k_ins.target_k3 AS SELECT id, k FROM scenario_k_ins.source ORDER BY k, id;
     *
     * -- Step 4: compare SELECT-side ORDER BY arrival order to unordered scan
     * SELECT id FROM scenario_k_ins.source ORDER BY k, id;
     * SELECT id FROM scenario_k_ins.target_k3;
     *
     * -- Expected: on PG 14 a fresh CTAS yields heap scan order equal to SELECT-side (k, id) order.
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void k3_fresh_ctas_heap_scan_matches_select_side_arrival_order() throws Exception {
        // SQL executed (BASELINE container):
        //   SET synchronize_seqscans = off;
        //   DROP TABLE IF EXISTS scenario_k_ins.target_k3;
        //   CREATE TABLE scenario_k_ins.target_k3 AS SELECT id, k FROM scenario_k_ins.source ORDER BY k, id;
        //   SELECT id FROM scenario_k_ins.source ORDER BY k, id;
        //   SELECT id FROM scenario_k_ins.target_k3;
        //   RESET ALL;   -- via GucOverrides.close()
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement();
             GucOverrides g = GucOverrides.on(c)) {
            g.set("synchronize_seqscans", "off");
            s.execute("DROP TABLE IF EXISTS " + SCHEMA + ".target_k3");
            s.execute("CREATE TABLE " + SCHEMA + ".target_k3 AS SELECT id, k FROM " + SCHEMA + ".source ORDER BY k, id");
            List<Long> idsBySelectOrder = capture(c,
                    "SELECT id FROM " + SCHEMA + ".source ORDER BY k, id");
            List<Long> idsByUnorderedScan = capture(c,
                    "SELECT id FROM " + SCHEMA + ".target_k3");
            // On PG 14 with a fresh table the heap scan order equals the
            // SELECT-side arrival order.  This is an implementation detail,
            // not a language contract, but it is the observed behaviour.
            StatisticalAssertions.assertExactOrdering(idsByUnorderedScan, idsBySelectOrder);
        }
    }
}
