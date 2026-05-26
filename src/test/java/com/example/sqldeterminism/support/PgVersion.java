package com.example.sqldeterminism.support;

/**
 * Utilities for reasoning about the PG major version under test.
 *
 * <p>The major version is derived from the {@code pg.image} system property
 * (e.g., {@code postgres:14-alpine} -> 14). When that property is absent the
 * default is 14, matching the default in {@link PostgresContainerProfile}.
 *
 * <p>Tests use {@link #current()} together with
 * {@code org.junit.jupiter.api.Assumptions.assumeTrue} to gate scenarios that
 * only apply to specific PG versions. The Assumption approach (rather than a
 * hard-failure) means a skipped scenario shows up as "skipped" in the report,
 * NOT as a test failure -- allowing the suite to pass cleanly on every
 * supported version.
 */
public final class PgVersion {

    private PgVersion() {}

    /** Parse the major version from the configured {@code pg.image} (default: 14). */
    public static int current() {
        String image = System.getProperty("pg.image", "postgres:14-alpine");
        // Expected format: postgres:<major>[-alpine] or postgres:<major>.<minor>[-alpine].
        int colon = image.indexOf(':');
        if (colon < 0) return 14;
        String tag = image.substring(colon + 1);
        // Strip "-alpine" / "-bullseye" / etc.
        int dash = tag.indexOf('-');
        if (dash >= 0) tag = tag.substring(0, dash);
        // Strip minor version if any.
        int dot = tag.indexOf('.');
        if (dot >= 0) tag = tag.substring(0, dot);
        try {
            return Integer.parseInt(tag);
        } catch (NumberFormatException e) {
            return 14;
        }
    }

    /** Returns true if the current PG major version is >= {@code major}. */
    public static boolean isAtLeast(int major) {
        return current() >= major;
    }

    /** Returns true if the current PG major version is exactly {@code major}. */
    public static boolean is(int major) {
        return current() == major;
    }
}
