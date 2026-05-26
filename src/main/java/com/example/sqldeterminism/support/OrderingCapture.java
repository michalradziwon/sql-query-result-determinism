package com.example.sqldeterminism.support;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Captures the arrival order of values from a {@link ResultSet}. The captured
 * list is a faithful record of the order the executor emitted rows; comparison
 * is via {@link Object#equals(Object)} so identical orderings are deduplicated
 * cleanly with a {@link Set}.
 */
public final class OrderingCapture {

    private OrderingCapture() {}

    /** Drain a {@link ResultSet} into a {@code List<Long>}, reading one column. */
    public static List<Long> captureLongs(ResultSet rs, String columnLabel) throws SQLException {
        List<Long> out = new ArrayList<>();
        while (rs.next()) {
            out.add(rs.getLong(columnLabel));
        }
        return out;
    }

    /** Count distinct orderings in a collection of run captures. */
    public static int distinctOrderingCount(Collection<? extends List<?>> runs) {
        Set<List<?>> seen = new HashSet<>(runs);
        return seen.size();
    }

    /** Multiset equality: same elements, same counts, regardless of order. */
    public static boolean multisetsEqual(Collection<? extends List<?>> runs) {
        if (runs.isEmpty()) return true;
        var iter = runs.iterator();
        var reference = sortedCopy(iter.next());
        while (iter.hasNext()) {
            if (!sortedCopy(iter.next()).equals(reference)) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<Comparable> sortedCopy(List<?> src) {
        List<Comparable> copy = new ArrayList<>((List) src);
        copy.sort(null);
        return copy;
    }
}
