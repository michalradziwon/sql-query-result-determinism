package com.example.sqldeterminism.oracle.support;

/**
 * Builders for Oracle optimizer hint strings used across the suite.
 *
 * <p>Oracle SQL parser only honors the FIRST {@code /*+ ... *}{@code /} comment after
 * a SQL keyword. All subsequent hint-style comments are treated as plain comments,
 * not hints. To combine multiple hints in a single statement, use
 * {@link #compose(String...)} with the {@code *Raw} variants so all hints land in
 * one comment block.
 */
public final class OracleHints {
    private OracleHints() {}

    /** Compose multiple raw hint expressions into a single hint comment. */
    public static String compose(String... rawHints) {
        return "/*+ " + String.join(" ", rawHints) + " */";
    }

    // Raw hint helpers (return hint text without /*+ */ wrapper).
    public static String fullRaw(String table)                       { return "FULL(" + table + ")"; }
    public static String indexFsRaw(String t, String i)              { return "INDEX_FFS(" + t + " " + i + ")"; }
    public static String indexRaw(String t, String i)                { return "INDEX(" + t + " " + i + ")"; }
    public static String indexSsRaw(String t, String i)              { return "INDEX_SS(" + t + " " + i + ")"; }
    public static String indexRsAscRaw(String t, String i)           { return "INDEX_RS_ASC(" + t + " " + i + ")"; }
    public static String noIndexFfsRaw(String t, String i)           { return "NO_INDEX_FFS(" + t + " " + i + ")"; }
    public static String parallelRaw(String t, int dop)              { return "PARALLEL(" + t + ", " + dop + ")"; }
    public static String parallelIndexRaw(String t, String i, int dop) { return "PARALLEL_INDEX(" + t + " " + i + ", " + dop + ")"; }
    public static String noParallelRaw(String t)                     { return "NO_PARALLEL(" + t + ")"; }
    public static String resultCacheRaw()                            { return "RESULT_CACHE"; }
    public static String noResultCacheRaw()                          { return "NO_RESULT_CACHE"; }
    public static String useHashRaw(String t1, String t2)            { return "USE_HASH(" + t1 + " " + t2 + ")"; }
    public static String useNlRaw(String t1, String t2)              { return "USE_NL(" + t1 + " " + t2 + ")"; }
    public static String appendRaw()                                 { return "APPEND"; }

    // Existing single-hint wrappers retained for backwards compat - each one is also a valid single-hint comment.
    public static String full(String table)                  { return compose(fullRaw(table)); }
    public static String indexFs(String t, String i)         { return compose(indexFsRaw(t, i)); }
    public static String index(String t, String i)           { return compose(indexRaw(t, i)); }
    public static String indexSs(String t, String i)         { return compose(indexSsRaw(t, i)); }
    public static String parallel(String t, int dop)         { return compose(parallelRaw(t, dop)); }
    public static String parallelIndex(String t, String i, int dop) { return compose(parallelIndexRaw(t, i, dop)); }
    public static String noParallel(String t)                { return compose(noParallelRaw(t)); }
    public static String resultCache()                       { return compose(resultCacheRaw()); }
    public static String noResultCache()                     { return compose(noResultCacheRaw()); }
    public static String useHash(String t1, String t2)       { return compose(useHashRaw(t1, t2)); }
    public static String useNl(String t1, String t2)         { return compose(useNlRaw(t1, t2)); }
}
