package com.example.sqldeterminism.support;

import java.util.Collection;
import java.util.List;

/**
 * Assertion helpers for the two reproducibility modes in the row-order suite.
 * <p>
 * Mode 1 (pinned plan): {@link #assertExactOrdering(List, List)} checks that a
 * single run matches the documented physical traversal order.
 * <p>
 * Mode 2 (probabilistic): {@link #assertDistinctOrderingsAtLeast(Collection, int)}
 * proves a query is non-deterministic across N runs;
 * {@link #assertMultisetsEqual(Collection)} guarantees only the order varied,
 * not the row set.
 */
public final class StatisticalAssertions {

    private StatisticalAssertions() {}

    public static <T> void assertExactOrdering(List<T> actual, List<T> expected) {
        if (!actual.equals(expected)) {
            throw new AssertionError(
                    "Exact ordering mismatch.%n  expected: %s%n  actual:   %s"
                            .formatted(expected, actual));
        }
    }

    public static void assertDistinctOrderingsAtLeast(
            Collection<? extends List<?>> runs, int minimumDistinct) {
        int observed = OrderingCapture.distinctOrderingCount(runs);
        if (observed < minimumDistinct) {
            throw new AssertionError(
                    ("Expected at least %d distinct orderings across %d runs, " +
                            "but saw only %d distinct. " +
                            "Either the scenario did not unlock non-determinism " +
                            "or N is too low.")
                            .formatted(minimumDistinct, runs.size(), observed));
        }
    }

    public static void assertMultisetsEqual(Collection<? extends List<?>> runs) {
        if (!OrderingCapture.multisetsEqual(runs)) {
            throw new AssertionError(
                    "Result-as-multiset differs across runs; " +
                            "the rowset itself changed, not just the order. " +
                            "Captures: " + runs);
        }
    }
}
