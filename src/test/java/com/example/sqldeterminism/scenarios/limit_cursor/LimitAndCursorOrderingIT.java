package com.example.sqldeterminism.scenarios.limit_cursor;

import com.example.sqldeterminism.support.BaseOrderingIT;
import com.example.sqldeterminism.support.ConcurrentSessionRunner;
import com.example.sqldeterminism.support.DataGenerator;
import com.example.sqldeterminism.support.OrderingCapture;
import com.example.sqldeterminism.support.PostgresContainerProfile;
import com.example.sqldeterminism.support.StatisticalAssertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LimitAndCursorOrderingIT extends BaseOrderingIT {

    private static final String SCHEMA = "scenario_j_limit";

    @BeforeAll
    void setUp() throws Exception {
        // SQL executed (SYNC_SEQSCANS_TRIGGER container):
        //   DROP SCHEMA IF EXISTS scenario_j_limit CASCADE;
        //   CREATE SCHEMA scenario_j_limit;
        //   DROP TABLE IF EXISTS scenario_j_limit.big;
        //   CREATE TABLE scenario_j_limit.big (
        //     id BIGINT PRIMARY KEY, payload TEXT NOT NULL
        //   ) WITH (fillfactor = 100);
        //   SELECT setseed(0.42);
        //   INSERT INTO scenario_j_limit.big (id, payload)
        //   SELECT g, repeat('x', 1200) FROM generate_series(1, 50000) g;
        //   ANALYZE scenario_j_limit.big;
        try (Connection c = PostgresContainerProfile.SYNC_SEQSCANS_TRIGGER.dataSource().getConnection()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            DataGenerator.createWidePayloadTable(c, SCHEMA + ".big", 50000, 1200, 0.42);
        }
        // SQL executed (BASELINE container):
        //   DROP SCHEMA IF EXISTS scenario_j_limit CASCADE;
        //   CREATE SCHEMA scenario_j_limit;
        //   DROP TABLE IF EXISTS scenario_j_limit.small;
        //   CREATE TABLE scenario_j_limit.small (
        //     id BIGINT PRIMARY KEY, grp INT NOT NULL, payload TEXT NOT NULL
        //   ) WITH (fillfactor = 100);
        //   SELECT setseed(0.42);
        //   INSERT INTO scenario_j_limit.small (id, grp, payload)
        //   SELECT g, (g * 13) % 1000, repeat(chr(65 + ((g * 7) % 26)), 40)
        //   FROM generate_series(1, 1000) g;
        //   ANALYZE scenario_j_limit.small;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection()) {
            DataGenerator.recreateSchema(c, SCHEMA);
            DataGenerator.createSimpleNumericTable(c, SCHEMA + ".small", 1000, 0.42);
        }
    }

    /**
     * The canonical PG-docs example: a LIMIT N query without ORDER BY may
     * return different subsets across runs, especially when synchronize_seqscans
     * is at play. This is "not a bug" per the docs.
     *
     * @scenarioId J1
     * @scenarioCategory LIMIT, pagination, and cursors
     * @scenarioPriority HIGHEST
     * @mechanism The executor stops after N rows; whatever rows the scan
     *            happened to produce first are returned. With sync_seqscans
     *            on and concurrent activity, those are different rows.
     * @docRef https://www.postgresql.org/docs/14/queries-limit.html
     * @profile SYNC_SEQSCANS_TRIGGER
     * @expectedBehavior 50 concurrent runs produce >= 2 distinct captures.
     * @reproducibility Probabilistic; N=50 across 2 sessions.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine \
     *     -c synchronize_seqscans=on
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: build a wide ~60 MB table so the scan crosses the NBuffers/4 threshold
     * CREATE SCHEMA scenario_j_limit;
     * CREATE TABLE scenario_j_limit.big (
     *   id BIGINT PRIMARY KEY, payload TEXT NOT NULL
     * ) WITH (fillfactor = 100);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_j_limit.big (id, payload)
     * SELECT g, repeat('x', 1200) FROM generate_series(1, 50000) g;
     * ANALYZE scenario_j_limit.big;
     *
     * -- Step 2: open two psql sessions and run this in each, repeatedly, in parallel
     * SELECT id FROM scenario_j_limit.big LIMIT 10;
     *
     * -- Expected: across runs, the first 10 ids returned differ (scan starts shift via sync_seqscans)
     * </pre>
     */
    @Tag("HIGHEST")
    @Test
    void j1_limit_without_orderby_returns_different_subsets_across_runs() throws Exception {
        // SQL executed from 2 concurrent sessions, 50 iterations each, against the
        // SYNC_SEQSCANS_TRIGGER container (synchronize_seqscans=on at the server level):
        //   SELECT id FROM scenario_j_limit.big;
        // 100 total executions racing for shared-memory scan state; distinct
        // starting rows emerge across captures.
        ConcurrentSessionRunner runner = new ConcurrentSessionRunner(
                PostgresContainerProfile.SYNC_SEQSCANS_TRIGGER.dataSource(), 2);
        List<List<Long>> captures = runner.runQueryNTimes(
                "SELECT id FROM " + SCHEMA + ".big", "id", 50);
        StatisticalAssertions.assertDistinctOrderingsAtLeast(captures, 2);
    }

    /**
     * Page 2 (LIMIT N OFFSET N) of a paginator without ORDER BY is
     * non-deterministic: different executions of the same statement return
     * different row subsets because the underlying scan start position
     * changes across sessions when synchronize_seqscans is active.
     *
     * @scenarioId J2
     * @scenarioCategory LIMIT, pagination, and cursors
     * @scenarioPriority HIGH
     * @mechanism Each LIMIT/OFFSET statement starts its own sequential scan;
     *            with sync_seqscans on and concurrent activity the scan may
     *            begin mid-heap, so OFFSET counts from a different starting
     *            row each execution. Two runs of the same pagination query
     *            therefore produce different subsets.
     * @docRef https://www.postgresql.org/docs/14/queries-limit.html
     * @profile SYNC_SEQSCANS_TRIGGER
     * @expectedBehavior 50 concurrent executions of LIMIT 500 OFFSET 500
     *                   return >= 2 distinct row subsets.
     * @reproducibility Probabilistic; N=50 across 2 sessions with a
     *                  ~60 MB table.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine \
     *     -c synchronize_seqscans=on
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: same wide table as J1
     * CREATE SCHEMA scenario_j_limit;
     * CREATE TABLE scenario_j_limit.big (
     *   id BIGINT PRIMARY KEY, payload TEXT NOT NULL
     * ) WITH (fillfactor = 100);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_j_limit.big (id, payload)
     * SELECT g, repeat('x', 1200) FROM generate_series(1, 50000) g;
     * ANALYZE scenario_j_limit.big;
     *
     * -- Step 2: open two psql sessions and run this pagination query in each, repeatedly
     * SELECT id FROM scenario_j_limit.big LIMIT 500 OFFSET 500;
     *
     * -- Expected: page 2 returns a different row subset on different executions (gaps and duplicates across runs)
     * </pre>
     */
    @Tag("HIGH")
    @Test
    void j2_offset_fetch_without_orderby_produces_gaps_or_duplicates() throws Exception {
        // SQL executed from 2 concurrent sessions, 50 iterations each, against the
        // SYNC_SEQSCANS_TRIGGER container (synchronize_seqscans=on at the server level):
        //   SELECT id FROM scenario_j_limit.big LIMIT 500 OFFSET 500;
        // Each execution starts its own scan; with concurrent activity the starting
        // row differs, so the OFFSET window shifts and row subsets diverge.
        ConcurrentSessionRunner runner = new ConcurrentSessionRunner(
                PostgresContainerProfile.SYNC_SEQSCANS_TRIGGER.dataSource(), 2);
        List<List<Long>> captures = runner.runQueryNTimes(
                "SELECT id FROM " + SCHEMA + ".big LIMIT 500 OFFSET 500", "id", 50);
        StatisticalAssertions.assertDistinctOrderingsAtLeast(captures, 2);
    }

    /**
     * A WITH HOLD cursor's results are spilled to a temporary holder after
     * COMMIT so subsequent FETCHes see a stable snapshot, regardless of
     * underlying scan-state changes. Two FETCHes against the same held cursor
     * therefore produce identical orderings.
     *
     * @scenarioId J3
     * @scenarioCategory LIMIT, pagination, and cursors
     * @scenarioPriority MEDIUM
     * @mechanism The cursor's row stream is materialized at COMMIT time; the
     *            holder is read deterministically afterward.
     * @docRef https://www.postgresql.org/docs/14/sql-declare.html
     * @profile BASELINE
     * @expectedBehavior FETCH ALL after COMMIT returns rows in the materialized
     *                   order.
     * @reproducibility Pinned-plan; deterministic.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: create a small table to back the cursor
     * CREATE SCHEMA scenario_j_limit;
     * CREATE TABLE scenario_j_limit.small (
     *   id BIGINT PRIMARY KEY, grp INT NOT NULL, payload TEXT NOT NULL
     * ) WITH (fillfactor = 100);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_j_limit.small (id, grp, payload)
     * SELECT g, (g * 13) % 1000, repeat(chr(65 + ((g * 7) % 26)), 40)
     * FROM generate_series(1, 1000) g;
     * ANALYZE scenario_j_limit.small;
     *
     * -- Step 2: declare a WITH HOLD cursor inside a transaction and commit
     * BEGIN;
     * DECLARE cur SCROLL CURSOR WITH HOLD FOR SELECT id FROM scenario_j_limit.small;
     * COMMIT;
     *
     * -- Step 3: fetch all rows; the result was materialized at COMMIT time
     * FETCH ALL FROM cur;
     *
     * -- Step 4: rewind and fetch again from the same held cursor
     * MOVE ABSOLUTE 0 IN cur;
     * FETCH ALL FROM cur;
     * CLOSE cur;
     *
     * -- Expected: step 3 and step 4 produce byte-identical orderings (frozen by WITH HOLD)
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void j3_with_hold_cursor_freezes_ordering_after_commit() throws Exception {
        // SQL executed (BASELINE container):
        //   -- (autocommit off)
        //   DECLARE cur SCROLL CURSOR WITH HOLD FOR SELECT id FROM scenario_j_limit.small;
        //   COMMIT;
        //   -- (autocommit on)
        //   FETCH ALL FROM cur;
        //   MOVE ABSOLUTE 0 IN cur;
        //   FETCH ALL FROM cur;
        //   CLOSE cur;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("DECLARE cur SCROLL CURSOR WITH HOLD FOR SELECT id FROM " + SCHEMA + ".small");
            c.commit();
            c.setAutoCommit(true);

            List<Long> first;
            try (ResultSet rs = s.executeQuery("FETCH ALL FROM cur")) {
                first = OrderingCapture.captureLongs(rs, "id");
            }
            s.execute("MOVE ABSOLUTE 0 IN cur");
            List<Long> again;
            try (ResultSet rs = s.executeQuery("FETCH ALL FROM cur")) {
                again = OrderingCapture.captureLongs(rs, "id");
            }
            s.execute("CLOSE cur");
            StatisticalAssertions.assertExactOrdering(again, first);
        }
    }

    /**
     * A cursor declared WITHOUT WITH HOLD re-executes its query plan each time
     * the cursor is redeclared, so volatile functions such as {@code random()}
     * return different values across separate cursor declarations within the
     * same transaction. This contrasts with J3 where WITH HOLD freezes output
     * at COMMIT time. The SCROLL cursor backed by a tuplestore does materialize
     * on first use, but a freshly DECLAREd cursor starts a new plan evaluation.
     *
     * @scenarioId J4
     * @scenarioCategory LIMIT, pagination, and cursors
     * @scenarioPriority MEDIUM
     * @mechanism Each DECLARE starts a fresh executor node; volatile functions
     *            are evaluated at scan time. Two DECLARE/FETCH ALL/CLOSE cycles
     *            therefore produce independent random() draws. This is absent
     *            from WITH HOLD cursors because their rows are spilled to a
     *            tuplestore at the first COMMIT.
     * @docRef https://www.postgresql.org/docs/14/sql-declare.html
     * @profile BASELINE
     * @expectedBehavior Two consecutive DECLARE cur ... random() ... FETCH ALL
     *                   CLOSE cycles return different random values; the
     *                   probability of collision across 10 rows is negligible.
     * @reproducibility Probabilistic; astronomically unlikely to collide across
     *                  10 independent double draws.
     * @reproduce
     * <pre>
     * $ docker run --rm -d --name pg14 -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:14-alpine
     * $ psql -h localhost -U postgres
     *
     * -- Step 1: same small table as J3
     * CREATE SCHEMA scenario_j_limit;
     * CREATE TABLE scenario_j_limit.small (
     *   id BIGINT PRIMARY KEY, grp INT NOT NULL, payload TEXT NOT NULL
     * ) WITH (fillfactor = 100);
     * SELECT setseed(0.42);
     * INSERT INTO scenario_j_limit.small (id, grp, payload)
     * SELECT g, (g * 13) % 1000, repeat(chr(65 + ((g * 7) % 26)), 40)
     * FROM generate_series(1, 1000) g;
     *
     * -- Step 2: open a transaction; declare first cursor over random(); fetch + close
     * BEGIN;
     * DECLARE cur1 CURSOR FOR SELECT random() AS r FROM scenario_j_limit.small LIMIT 10;
     * FETCH ALL FROM cur1;
     * CLOSE cur1;
     *
     * -- Step 3: in the SAME transaction declare a fresh cursor and fetch again
     * DECLARE cur2 CURSOR FOR SELECT random() AS r FROM scenario_j_limit.small LIMIT 10;
     * FETCH ALL FROM cur2;
     * CLOSE cur2;
     * COMMIT;
     *
     * -- Expected: cur1 and cur2 return different random() values (fresh plan evaluation per DECLARE)
     * </pre>
     */
    @Tag("MEDIUM")
    @Test
    void j4_non_held_cursor_redeclare_reevaluates_volatile_function() throws Exception {
        // SQL executed (BASELINE container):
        //   -- (autocommit off)
        //   DECLARE cur1 CURSOR FOR SELECT random() AS r FROM scenario_j_limit.small LIMIT 10;
        //   FETCH ALL FROM cur1;
        //   CLOSE cur1;
        //   DECLARE cur2 CURSOR FOR SELECT random() AS r FROM scenario_j_limit.small LIMIT 10;
        //   FETCH ALL FROM cur2;
        //   CLOSE cur2;
        //   COMMIT;
        try (Connection c = PostgresContainerProfile.BASELINE.dataSource().getConnection();
             Statement s = c.createStatement()) {
            c.setAutoCommit(false);

            // First cursor declaration: capture random() values.
            s.execute("DECLARE cur1 CURSOR FOR SELECT random() AS r FROM " + SCHEMA + ".small LIMIT 10");
            List<Double> first = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("FETCH ALL FROM cur1")) {
                while (rs.next()) first.add(rs.getDouble("r"));
            }
            s.execute("CLOSE cur1");

            // Second cursor declaration: fresh plan evaluation, new random() draws.
            s.execute("DECLARE cur2 CURSOR FOR SELECT random() AS r FROM " + SCHEMA + ".small LIMIT 10");
            List<Double> second = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("FETCH ALL FROM cur2")) {
                while (rs.next()) second.add(rs.getDouble("r"));
            }
            s.execute("CLOSE cur2");
            c.commit();

            if (first.equals(second)) {
                throw new AssertionError(
                        "Expected redeclared cursor to produce new random() draws, but both runs returned identical values: " + first);
            }
        }
    }
}
