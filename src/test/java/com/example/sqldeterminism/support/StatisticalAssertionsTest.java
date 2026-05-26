package com.example.sqldeterminism.support;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StatisticalAssertionsTest {

    @Test
    void exact_ordering_passes_when_lists_are_equal() {
        StatisticalAssertions.assertExactOrdering(
                List.of(1L, 2L, 3L), List.of(1L, 2L, 3L));
    }

    @Test
    void exact_ordering_fails_when_lists_differ() {
        assertThatThrownBy(() -> StatisticalAssertions.assertExactOrdering(
                List.of(1L, 2L, 3L), List.of(1L, 3L, 2L)))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void distinct_orderings_at_least_passes_when_threshold_met() {
        StatisticalAssertions.assertDistinctOrderingsAtLeast(
                List.of(List.of(1L, 2L), List.of(2L, 1L)), 2);
    }

    @Test
    void distinct_orderings_at_least_fails_when_too_few() {
        assertThatThrownBy(() -> StatisticalAssertions.assertDistinctOrderingsAtLeast(
                List.of(List.of(1L, 2L), List.of(1L, 2L)), 2))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void multisets_equal_passes_for_same_elements_different_order() {
        StatisticalAssertions.assertMultisetsEqual(
                List.of(List.of(1L, 2L, 3L), List.of(3L, 1L, 2L)));
    }

    @Test
    void multisets_equal_fails_when_elements_differ() {
        assertThatThrownBy(() -> StatisticalAssertions.assertMultisetsEqual(
                List.of(List.of(1L, 2L, 3L), List.of(1L, 2L, 4L))))
                .isInstanceOf(AssertionError.class);
    }
}
