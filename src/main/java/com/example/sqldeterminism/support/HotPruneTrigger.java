package com.example.sqldeterminism.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Triggers a HOT-update + page-prune cycle on a target table. Updating a
 * non-indexed column lets PG keep the new tuple version on the same page
 * (HOT). A subsequent SELECT that visits the page invokes
 * {@code heap_page_prune_opt} which rearranges line pointers.
 *
 * <p>SQL emitted by each method:
 *
 * <p>{@link #triggerHotPruneCycle(Connection, String, String)}:
 * <pre>
 *   UPDATE &lt;qualifiedTable&gt; SET payload = payload || 'x' WHERE &lt;predicate&gt;;
 *   SELECT count(*) FROM &lt;qualifiedTable&gt;;  -- provokes heap_page_prune_opt on touched pages
 * </pre>
 */
public final class HotPruneTrigger {

    private HotPruneTrigger() {}

    /**
     * UPDATE the non-indexed {@code payload} column on rows matching the
     * predicate, then issue a full-table SELECT to provoke pruning.
     */
    public static void triggerHotPruneCycle(Connection c, String qualifiedTable,
                                            String predicate) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("UPDATE " + qualifiedTable +
                    " SET payload = payload || 'x' WHERE " + predicate);
            // Trigger heap_page_prune_opt on every page touched by the UPDATE.
            try (java.sql.ResultSet rs = s.executeQuery(
                    "SELECT count(*) FROM " + qualifiedTable)) {
                rs.next();
            }
        }
    }
}
