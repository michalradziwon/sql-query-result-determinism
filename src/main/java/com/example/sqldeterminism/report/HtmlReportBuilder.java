package com.example.sqldeterminism.report;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Static HTML report renderer. Walks a source root, validates Javadoc, emits
 * a single self-contained {@code index.html} that contains the executive
 * summary, per-engine tabs, and every scenario detail block inlined as an
 * anchored {@code <section>}. CSS is inlined; no JS, no CDN, no sidecar files.
 *
 * <p>When {@code target/multi-version/} exists (populated by {@code mvn verify}),
 * the report includes per-version result tables on each scenario block and a
 * per-version totals summary and version-sensitive section on the PostgreSQL
 * tab. If the directory is absent the report falls back to single-version
 * mode.
 *
 * <p>Run from Maven:
 * {@code mvn exec:java -Dexec.mainClass=com.example.sqldeterminism.report.HtmlReportBuilder}.
 */
public final class HtmlReportBuilder {

    /** PG major versions covered by the multi-version matrix, in display order. */
    private static final List<Integer> VERSIONS = List.of(12, 13, 14, 15, 16, 17, 18);

    public static void main(String[] args) throws Exception {
        Path src = args.length > 0 ? Paths.get(args[0])
                : Paths.get("src/test/java/com/example/sqldeterminism/scenarios");
        Path out = args.length > 1 ? Paths.get(args[1]) : Paths.get("target/reports");
        Path mvData = args.length > 2 ? Paths.get(args[2]) : Paths.get("target/multi-version");
        Path oracleSrc = args.length > 3 ? Paths.get(args[3])
                : Paths.get("src/test/java/com/example/sqldeterminism/oracle/scenarios");
        new HtmlReportBuilder().build(src, out, mvData, oracleSrc);
        System.out.println("Report written to " + out.toAbsolutePath());
    }

    /**
     * Build the full HTML report.
     *
     * @param sourceRoot  directory containing scenario test classes
     * @param outputDir   directory where HTML files will be written
     * @param mvDataRoot  root of per-version Failsafe XML reports
     *                    (e.g. {@code target/multi-version}); may be absent
     */
    public void build(Path sourceRoot, Path outputDir, Path mvDataRoot) throws Exception {
        build(sourceRoot, outputDir, mvDataRoot, null);
    }

    /**
     * Build the unified report covering PG and Oracle.
     *
     * @param sourceRoot       PG scenarios directory (required)
     * @param outputDir        target directory for generated HTML
     * @param mvDataRoot       PG multi-version data ({@code target/multi-version}); optional
     * @param oracleSourceRoot Oracle scenarios directory; optional (skipped if missing)
     */
    public void build(Path sourceRoot, Path outputDir, Path mvDataRoot, Path oracleSourceRoot) throws Exception {
        List<ScenarioDoc> pgDocs = new JavadocExtractor().extractFromDirectory(sourceRoot);
        List<ScenarioDoc> oracleDocs = (oracleSourceRoot != null && Files.isDirectory(oracleSourceRoot))
                ? new JavadocExtractor().extractFromDirectory(oracleSourceRoot)
                : List.of();
        Files.createDirectories(outputDir);

        // Load multi-version matrix if available.
        // scenarioId -> pgVersion -> Outcome
        Map<String, Map<Integer, MultiVersionReportBuilder.Outcome>> matrix = null;
        Map<String, Map<Integer, String>> messages = null;
        if (Files.isDirectory(mvDataRoot)) {
            matrix = new TreeMap<>();
            messages = new TreeMap<>();
            MultiVersionReportBuilder mvBuilder = new MultiVersionReportBuilder();
            mvBuilder.loadMatrix(mvDataRoot, matrix, messages);
            // Fill MISSING for any (scenarioId, version) pair not found
            for (Map.Entry<String, Map<Integer, MultiVersionReportBuilder.Outcome>> row : matrix.entrySet()) {
                for (int v : VERSIONS) {
                    row.getValue().putIfAbsent(v, MultiVersionReportBuilder.Outcome.MISSING);
                }
            }
        }

        writeSinglePageReport(outputDir, pgDocs, oracleDocs, matrix, messages);
    }

    /** Convenience overload keeping backward compatibility (no multi-version data, no Oracle). */
    public void build(Path sourceRoot, Path outputDir) throws IOException {
        try {
            build(sourceRoot, outputDir, Path.of("__none__"), null);
        } catch (RuntimeException | IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static String inlineCss() {
        return """
            /* Tabbed report shell -------------------------------------------- */
            :root { --bg:#fff; --fg:#1f2328; --muted:#57606a; --line:#d0d7de; --accent:#0969da; }
            input[name="tabs"] { position: absolute; left: -9999px; }
            nav.tabs { display:flex; gap:8px; padding:12px 0; border-bottom:1px solid var(--line); background:var(--bg); margin-bottom: 1em; }
            nav.tabs label { padding:8px 12px; border:1px solid var(--line); border-radius:6px; cursor:pointer; color:var(--muted); font-size: 14px; }
            #tab-summary:checked  ~ nav.tabs label[for="tab-summary"],
            #tab-postgres:checked ~ nav.tabs label[for="tab-postgres"],
            #tab-oracle:checked   ~ nav.tabs label[for="tab-oracle"] {
                background: var(--accent); color: #fff; border-color: var(--accent);
            }
            section.tab-summary, section.tab-postgres, section.tab-oracle { display: none; }
            #tab-summary:checked  ~ section.tab-summary  { display: block; }
            #tab-postgres:checked ~ section.tab-postgres { display: block; }
            #tab-oracle:checked   ~ section.tab-oracle   { display: block; }
            p.lede { font-size: 18px; color: var(--muted); }
            .cards { display:flex; gap:16px; margin:16px 0; }
            .card { flex:1; border:1px solid var(--line); border-radius:8px; padding:16px; }
            .card h3 { margin-top:0; }
            .card p.sub { color:var(--muted); font-size:14px; }
            ul.findings li { margin: 6px 0; }
            /* Legacy single-page styles -------------------------------------- */
            body { font-family: -apple-system, sans-serif; max-width: 900px; margin: 2em auto; padding: 0 1em; color: #222; }
            h1, h2, h3 { color: #1a1a1a; }
            table { border-collapse: collapse; width: 100%; margin: 1em 0; }
            th, td { border: 1px solid #ccc; padding: 0.5em; text-align: left; vertical-align: top; }
            th { background: #f0f0f0; }
            .priority-HIGHEST { color: #c00; font-weight: bold; }
            .priority-HIGH { color: #d36; }
            .priority-MEDIUM { color: #666; }
            .priority-LOW { color: #999; }
            .tag-block { background: #f8f8f8; padding: 0.75em; border-left: 3px solid #88c; margin: 0.5em 0; }
            code, pre { background: #f4f4f4; padding: 0.1em 0.4em; border-radius: 3px; }
            a { color: #246; }
            .highlight {
              background: #f6f8fa;
              border: 1px solid #d0d7de;
              border-radius: 6px;
              padding: 16px;
              overflow-x: auto;
              font-size: 12px;
              line-height: 1.45;
              color: #24292f;
              margin: 1em 0;
            }
            .highlight pre {
              margin: 0;
              padding: 0;
              background: transparent;
              border: none;
              border-radius: 0;
              font-family: ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas, "Liberation Mono", monospace;
              font-size: inherit;
              line-height: inherit;
              color: inherit;
              white-space: pre;
              tab-size: 4;
            }
            .highlight code {
              background: transparent;
              padding: 0;
              border-radius: 0;
              font-family: inherit;
              font-size: inherit;
              color: inherit;
            }
            .pl-c { color: #6e7781; font-style: italic; }
            .pl-k { color: #cf222e; }
            .pl-s { color: #0a3069; }
            .pl-c1 { color: #0550ae; }
            .pl-en { color: #8250df; }
            .pl-smi { color: #24292f; }
            .pl-v { color: #953800; }
            .pl-e { color: #953800; }
            .pl-pds { color: #0a3069; }
            .phases li { margin-bottom: 0.4em; }
            .outcome-PASS    { background: #dafbe1; color: #2da44e; font-weight: bold; text-align: center; }
            .outcome-FAIL    { background: #ffebe9; color: #cf222e; font-weight: bold; text-align: center; }
            .outcome-ERROR   { background: #fff1e5; color: #bc4c00; font-weight: bold; text-align: center; }
            .outcome-SKIPPED { background: #eaeef2; color: #6e7781; text-align: center; }
            .outcome-MISSING { background: #d0d7de; color: #57606a; text-align: center; }
            .totals-table td, .totals-table th { text-align: center; }
            .totals-table td:first-child, .totals-table th:first-child { text-align: left; }
            .sensitive-list { margin: 0.3em 0 0.3em 1.5em; }
            .applicability {
              background: #ddf4ff;
              border-left: 3px solid #54aeff;
              padding: 0.5em 1em;
              margin: 1em 0;
              font-size: 0.95em;
            }
            .applicability p { margin: 0.3em 0; }
            .version-gated-table td:nth-child(4) { font-size: 0.9em; color: #444; }
            section.scenario-detail { display: none; padding-top: 1em; border-top: 2px solid var(--line); margin-top: 2em; }
            section.scenario-detail:target { display: block; }
            .back-link { display: inline-block; margin: 1em 0; }
            section.scenario-detail .back-link::before { content: "\\2190 "; }
            """;
    }

    /**
     * Writes a single self-contained {@code index.html} containing the 3 tabs
     * (Summary, PostgreSQL, Oracle) followed by every scenario
     * detail block inlined as an anchored {@code <section>}. CSS is inlined in
     * the {@code <head>}; no sidecar files are produced.
     */
    private void writeSinglePageReport(Path outputDir,
                                       List<ScenarioDoc> pgDocs,
                                       List<ScenarioDoc> oracleDocs,
                                       Map<String, Map<Integer, MultiVersionReportBuilder.Outcome>> matrix,
                                       Map<String, Map<Integer, String>> messages) throws IOException {
        Map<EngineKind, List<ScenarioDoc>> byEngine = new java.util.EnumMap<>(EngineKind.class);
        byEngine.put(EngineKind.POSTGRES, pgDocs);
        byEngine.put(EngineKind.ORACLE,   oracleDocs);

        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html><head><meta charset=\"UTF-8\">");
        sb.append("<title>Row-Order Determinism Suite</title>");
        sb.append("<style>").append(inlineCss()).append("</style></head><body>\n");

        // Radio-button tab switcher (pure CSS, no JS).
        sb.append("<input type=\"radio\" name=\"tabs\" id=\"tab-summary\" checked />\n");
        sb.append("<input type=\"radio\" name=\"tabs\" id=\"tab-postgres\" />\n");
        sb.append("<input type=\"radio\" name=\"tabs\" id=\"tab-oracle\" />\n");
        sb.append("<nav class=\"tabs\">\n");
        sb.append("  <label for=\"tab-summary\">Executive Summary</label>\n");
        sb.append("  <label for=\"tab-postgres\">PostgreSQL</label>\n");
        sb.append("  <label for=\"tab-oracle\">Oracle</label>\n");
        sb.append("</nav>\n");

        sb.append(new ExecutiveSummaryBuilder().render(byEngine));
        sb.append("<section class=\"tab-postgres\">\n");
        sb.append(renderPostgresTabBody(pgDocs, matrix, messages));
        sb.append("</section>\n");
        sb.append("<section class=\"tab-oracle\">\n");
        sb.append(renderOracleTabBody(oracleDocs));
        sb.append("</section>\n");

        // Append every scenario detail block inline. Each one renders as a
        // <section class="scenario-detail"> which is hidden until anchored
        // via the :target pseudo-class.
        for (ScenarioDoc d : pgDocs) {
            sb.append(renderScenarioBlock(d, matrix, messages));
        }
        for (ScenarioDoc d : oracleDocs) {
            // Oracle scenarios have no PG version matrix; pass null.
            sb.append(renderScenarioBlock(d, null, null));
        }

        sb.append("</body></html>\n");
        Files.writeString(outputDir.resolve("index.html"), sb.toString());
    }

    private String renderPostgresTabBody(List<ScenarioDoc> docs,
                                          Map<String, Map<Integer, MultiVersionReportBuilder.Outcome>> matrix,
                                          Map<String, Map<Integer, String>> messages) {
        Map<String, List<ScenarioDoc>> byCategory = new TreeMap<>();
        for (ScenarioDoc d : docs) {
            byCategory.computeIfAbsent(d.category(), k -> new ArrayList<>()).add(d);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("<h1>PostgreSQL Row-Order Determinism</h1>\n");
        sb.append("<p>Generated from Javadoc tags in <code>src/test/java/com/example/sqldeterminism/scenarios/</code>.</p>\n");
        sb.append("<p>Total scenarios: ").append(docs.size()).append("</p>\n");

        if (matrix != null && !matrix.isEmpty()) {
            long gatedCount = countVersionGatedScenarios(matrix);
            long totalCount = docs.size();
            long uniformCount = totalCount - gatedCount;
            sb.append("<p>").append(gatedCount)
              .append(" of ").append(totalCount)
              .append(" scenarios are version-gated by design and only apply to a subset of PG versions.")
              .append(" The remaining ").append(uniformCount)
              .append(" scenarios produce identical outcomes on PG 12-18.</p>\n");
            appendPerVersionTotals(sb, matrix);
            appendVersionGatedSection(sb, matrix);
        }

        sb.append("<h2>Categories</h2><table><tr><th>Category</th><th>Scenarios</th></tr>\n");
        for (Map.Entry<String, List<ScenarioDoc>> e : byCategory.entrySet()) {
            sb.append("<tr><td>")
                    .append(escape(e.getKey())).append("</td><td>")
                    .append(e.getValue().size()).append("</td></tr>");
        }
        sb.append("</table>\n");
        sb.append("<h2>All Scenarios</h2><table><tr><th>ID</th><th>Category</th><th>Priority</th><th>Description</th></tr>\n");
        for (ScenarioDoc d : docs) {
            sb.append("<tr><td><a href=\"#scenario-").append(d.scenarioId().toLowerCase()).append("\">")
                    .append(d.scenarioId()).append("</a></td><td>")
                    .append(escape(d.category())).append("</td><td class=\"priority-")
                    .append(d.priority()).append("\">").append(d.priority())
                    .append("</td><td>").append(formatSummary(d.summary().split("\n")[0]))
                    .append("</td></tr>");
        }
        sb.append("</table>\n");
        return sb.toString();
    }

    private String renderOracleTabBody(List<ScenarioDoc> docs) {
        StringBuilder sb = new StringBuilder();
        sb.append("<h1>Oracle Row-Order Determinism</h1>\n");
        if (docs.isEmpty()) {
            sb.append("<p>Oracle scenarios not yet extracted. Run with the Oracle source root populated.</p>\n");
            return sb.toString();
        }
        sb.append("<p>Generated from Javadoc tags in <code>src/test/java/com/example/sqldeterminism/oracle/scenarios/</code>.</p>\n");
        sb.append("<p>Tested image: <code>gvenzl/oracle-free:slim-faststart</code> (Oracle 23ai/26ai Free, multi-arch).</p>\n");
        sb.append("<p>Total scenarios: ").append(docs.size()).append("</p>\n");

        Map<String, List<ScenarioDoc>> byCategory = new TreeMap<>();
        for (ScenarioDoc d : docs) {
            byCategory.computeIfAbsent(d.category(), k -> new ArrayList<>()).add(d);
        }
        sb.append("<h2>Categories</h2><table><tr><th>Category</th><th>Scenarios</th></tr>\n");
        for (Map.Entry<String, List<ScenarioDoc>> e : byCategory.entrySet()) {
            sb.append("<tr><td>")
                    .append(escape(e.getKey())).append("</td><td>")
                    .append(e.getValue().size()).append("</td></tr>");
        }
        sb.append("</table>\n");
        sb.append("<h2>All Scenarios</h2><table><tr><th>ID</th><th>Category</th><th>Priority</th><th>Description</th></tr>\n");
        for (ScenarioDoc d : docs) {
            sb.append("<tr><td><a href=\"#scenario-").append(d.scenarioId().toLowerCase()).append("\">")
                    .append(d.scenarioId()).append("</a></td><td>")
                    .append(escape(d.category())).append("</td><td class=\"priority-")
                    .append(d.priority()).append("\">").append(d.priority())
                    .append("</td><td>").append(formatSummary(d.summary().split("\n")[0]))
                    .append("</td></tr>");
        }
        sb.append("</table>\n");
        return sb.toString();
    }

    private void appendPerVersionTotals(StringBuilder sb,
            Map<String, Map<Integer, MultiVersionReportBuilder.Outcome>> matrix) {
        // version -> [pass, fail, error, skip]
        Map<Integer, int[]> totals = new LinkedHashMap<>();
        for (int v : VERSIONS) totals.put(v, new int[4]);
        for (Map.Entry<String, Map<Integer, MultiVersionReportBuilder.Outcome>> row : matrix.entrySet()) {
            for (int v : VERSIONS) {
                MultiVersionReportBuilder.Outcome o = row.getValue().getOrDefault(v, MultiVersionReportBuilder.Outcome.MISSING);
                int[] t = totals.get(v);
                switch (o) {
                    case PASS    -> t[0]++;
                    case FAIL    -> t[1]++;
                    case ERROR   -> t[2]++;
                    case SKIPPED -> t[3]++;
                    default -> {}
                }
            }
        }
        sb.append("<h2>Per-Version Totals</h2>");
        sb.append("<table class=\"totals-table\"><tr>")
          .append("<th>PG Version</th><th>PASS</th><th>FAIL</th><th>ERROR</th><th>SKIPPED</th>")
          .append("</tr>");
        for (int v : VERSIONS) {
            int[] t = totals.get(v);
            sb.append("<tr><td>PG ").append(v).append("</td>")
              .append("<td class=\"outcome-PASS\">").append(t[0]).append("</td>")
              .append("<td class=\"outcome-FAIL\">").append(t[1]).append("</td>")
              .append("<td class=\"outcome-ERROR\">").append(t[2]).append("</td>")
              .append("<td class=\"outcome-SKIPPED\">").append(t[3]).append("</td>")
              .append("</tr>");
        }
        sb.append("</table>");
    }

    /**
     * Human-readable reasons for why specific scenarios are out of scope on some PG versions.
     * Keyed by scenario ID (uppercase). Used in the "Out of scope on" line and n/a cell tooltips.
     * If a scenario is version-gated but has no entry here, a generic fallback is used.
     */
    private static final Map<String, String> APPLICABILITY_NOTES = Map.of(
        "C5", "consecutive-blocks parallel-seqscan allocator was introduced in PG 14 and is specific to that release",
        "D1", "PG 13 HashAgg disk-spill change altered bucket-walk behavior; on PG 12 this scenario's \"HashAgg output is unordered\" assertion is vacuous for this dataset",
        "M2", "hash_mem_multiplier was introduced in PG 13"
    );

    /** Returns how many scenarios have SKIPPED on at least one version (i.e. are version-gated). */
    private long countVersionGatedScenarios(
            Map<String, Map<Integer, MultiVersionReportBuilder.Outcome>> matrix) {
        return matrix.values().stream()
            .filter(row -> row.values().contains(MultiVersionReportBuilder.Outcome.SKIPPED))
            .count();
    }

    /**
     * Builds the "Applicable to" / "Out of scope on" HTML block for a single scenario.
     * Returns an empty string when matrix data is unavailable.
     */
    private String buildApplicabilityBlock(String scenarioId,
            Map<String, Map<Integer, MultiVersionReportBuilder.Outcome>> matrix) {
        if (matrix == null) return "";
        Map<Integer, MultiVersionReportBuilder.Outcome> row = matrix.get(scenarioId);
        if (row == null) return "";

        List<Integer> applicable = new ArrayList<>();
        List<Integer> outOfScope = new ArrayList<>();
        for (int v : VERSIONS) {
            MultiVersionReportBuilder.Outcome o = row.getOrDefault(v, MultiVersionReportBuilder.Outcome.MISSING);
            if (o == MultiVersionReportBuilder.Outcome.SKIPPED) {
                outOfScope.add(v);
            } else {
                applicable.add(v);
            }
        }

        StringBuilder div = new StringBuilder();
        div.append("<div class=\"applicability\">");

        if (outOfScope.isEmpty()) {
            // All versions applicable
            div.append("<p><strong>Applicable to:</strong> ");
            div.append(formatVersionList(applicable));
            div.append(" (all tested versions).</p>");
        } else {
            div.append("<p><strong>Applicable to:</strong> ");
            div.append(formatVersionList(applicable)).append(".</p>");
            div.append("<p><strong>Out of scope on:</strong> ");
            div.append(formatVersionList(outOfScope));
            String reason = APPLICABILITY_NOTES.getOrDefault(scenarioId,
                "this scenario is version-gated; see the test's Javadoc for the reason");
            div.append(" (").append(escape(reason)).append(").</p>");
        }

        div.append("</div>");
        return div.toString();
    }

    /** Formats a list of PG versions as "PG 12, 13, 14" style. */
    private static String formatVersionList(List<Integer> versions) {
        if (versions.isEmpty()) return "(none)";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < versions.size(); i++) {
            if (i == 0) {
                sb.append("PG ").append(versions.get(i));
            } else {
                sb.append(", ").append(versions.get(i));
            }
        }
        return sb.toString();
    }

    private void appendVersionGatedSection(StringBuilder sb,
            Map<String, Map<Integer, MultiVersionReportBuilder.Outcome>> matrix) {
        List<String> gated = new ArrayList<>();
        for (Map.Entry<String, Map<Integer, MultiVersionReportBuilder.Outcome>> row : matrix.entrySet()) {
            if (row.getValue().values().contains(MultiVersionReportBuilder.Outcome.SKIPPED)) {
                gated.add(row.getKey());
            }
        }
        sb.append("<h2>Version-gated scenarios</h2>");
        if (gated.isEmpty()) {
            sb.append("<p>None -- all scenarios apply to all tested PG versions.</p>");
            return;
        }
        sb.append("<p>The following scenarios are explicitly gated to specific PG versions because")
          .append(" the documented behavior they exercise was introduced or changed in a particular")
          .append(" release. Out-of-scope versions are marked \"n/a\", not failed.</p>");
        sb.append("<table><tr>")
          .append("<th>ID</th><th>Applicable</th><th>Out of scope</th><th>Reason</th>")
          .append("</tr>");
        for (String sid : gated) {
            Map<Integer, MultiVersionReportBuilder.Outcome> row = matrix.get(sid);
            List<Integer> applicable = new ArrayList<>();
            List<Integer> outOfScope = new ArrayList<>();
            for (int v : VERSIONS) {
                MultiVersionReportBuilder.Outcome o = row.getOrDefault(v, MultiVersionReportBuilder.Outcome.MISSING);
                if (o == MultiVersionReportBuilder.Outcome.SKIPPED) {
                    outOfScope.add(v);
                } else {
                    applicable.add(v);
                }
            }
            String reason = APPLICABILITY_NOTES.getOrDefault(sid,
                "this scenario is version-gated; see the test's Javadoc for the reason");
            sb.append("<tr>")
              .append("<td><a href=\"#scenario-").append(sid.toLowerCase()).append("\">")
              .append(escape(sid)).append("</a></td>")
              .append("<td>").append(escape(formatVersionList(applicable))).append("</td>")
              .append("<td>").append(escape(formatVersionList(outOfScope))).append("</td>")
              .append("<td>").append(escape(reason)).append("</td>")
              .append("</tr>");
        }
        sb.append("</table>");
    }

    /**
     * Renders a single scenario detail block as an HTML fragment wrapped in
     * {@code <section id="scenario-<id>" class="scenario-detail">}. The block
     * is hidden until anchored via the CSS {@code :target} pseudo-class.
     *
     * @param d        scenario to render
     * @param matrix   PG multi-version matrix; null for Oracle or when absent
     * @param messages PG failure messages keyed by scenario / version; null for Oracle
     */
    private String renderScenarioBlock(ScenarioDoc d,
            Map<String, Map<Integer, MultiVersionReportBuilder.Outcome>> matrix,
            Map<String, Map<Integer, String>> messages) {
        StringBuilder sb = new StringBuilder();
        sb.append("<section id=\"scenario-").append(d.scenarioId().toLowerCase())
                .append("\" class=\"scenario-detail\">");
        sb.append("<p><a class=\"back-link\" href=\"#\">Back to top</a> &middot; ")
                .append(escape(d.category())).append("</p>");
        sb.append("<h1>").append(d.scenarioId()).append(" <span class=\"priority-")
                .append(d.priority()).append("\">[").append(d.priority()).append("]</span></h1>");
        sb.append("<h2>Description</h2><p>").append(formatSummary(d.summary())).append("</p>");
        sb.append(buildApplicabilityBlock(d.scenarioId(), matrix));
        sb.append("<h2>Test code</h2>");
        sb.append("<div class=\"highlight\"><pre><code class=\"language-java\">")
                .append(d.methodSourceHtml())
                .append("</code></pre></div>");
        if (!d.phases().isEmpty()) {
            sb.append("<h2>Phases</h2><ol class=\"phases\">");
            for (ScenarioDoc.Phase phase : d.phases()) {
                sb.append("<li><strong>").append(escape(phase.label())).append(".</strong> ")
                        .append(escape(phase.description())).append("</li>");
            }
            sb.append("</ol>");
        }
        sb.append("<div class=\"tag-block\"><strong>Mechanism:</strong> ")
                .append(escape(d.mechanism())).append("</div>");
        sb.append("<div class=\"tag-block\"><strong>Profile:</strong> <code>")
                .append(d.profile()).append("</code></div>");
        sb.append("<div class=\"tag-block\"><strong>Expected behavior:</strong> ")
                .append(escape(d.expectedBehavior())).append("</div>");
        sb.append("<div class=\"tag-block\"><strong>Reproducibility:</strong> ")
                .append(escape(d.reproducibility())).append("</div>");
        sb.append("<p><strong>Doc reference:</strong> <a href=\"")
                .append(escape(d.docRef())).append("\">").append(escape(d.docRef())).append("</a></p>");
        if (!d.sourceRef().isBlank()) {
            sb.append("<p><strong>Source reference:</strong> <code>")
                    .append(escape(d.sourceRef())).append("</code></p>");
        }
        sb.append("<p><strong>Source file:</strong> <code>")
                .append(escape(d.sourceFilePath())).append(":").append(d.sourceLineNumber())
                .append("</code></p>");

        // Manual reproduction recipe (only when the @reproduce tag is present).
        if (d.reproduce() != null && !d.reproduce().isBlank()) {
            sb.append("<h2>Manual reproduction</h2>");
            sb.append("<p>Step-by-step shell + SQL commands to reproduce this scenario by hand. ")
                    .append("Lines starting with <code>$</code> are shell commands; the rest are SQL ")
                    .append("statements typed at a psql or sqlcl prompt.</p>");
            sb.append("<div class=\"highlight\"><pre><code class=\"language-sql\">")
                    .append(renderReproduce(d.reproduce()))
                    .append("</code></pre></div>");
        }

        // Per-version results table (only if multi-version data is available).
        if (matrix != null) {
            Map<Integer, MultiVersionReportBuilder.Outcome> row = matrix.get(d.scenarioId());
            if (row != null) {
                sb.append("<h2>Per-version results</h2>");
                sb.append("<table><tr>");
                for (int v : VERSIONS) sb.append("<th>PG ").append(v).append("</th>");
                sb.append("</tr><tr>");
                for (int v : VERSIONS) {
                    MultiVersionReportBuilder.Outcome o = row.getOrDefault(v, MultiVersionReportBuilder.Outcome.MISSING);
                    String cellText = (o == MultiVersionReportBuilder.Outcome.SKIPPED) ? "n/a" : o.name();
                    if (o == MultiVersionReportBuilder.Outcome.SKIPPED) {
                        String reason = APPLICABILITY_NOTES.getOrDefault(d.scenarioId(),
                            "this scenario is version-gated; see the test's Javadoc for the reason");
                        sb.append("<td class=\"outcome-").append(o.name()).append("\"")
                          .append(" title=\"").append(escape(reason)).append("\">");
                        sb.append(cellText);
                        sb.append("</td>");
                    } else {
                        // Show failure/error message (if any) as a hover tooltip.
                        // No drill-down page exists in single-file mode.
                        String msg = lookupMessage(d.scenarioId(), v, messages);
                        sb.append("<td class=\"outcome-").append(o.name()).append("\">");
                        if (msg != null) {
                            sb.append("<span title=\"").append(escape(msg)).append("\">")
                              .append(cellText).append("</span>");
                        } else {
                            sb.append(cellText);
                        }
                        sb.append("</td>");
                    }
                }
                sb.append("</tr></table>");
            } else {
                sb.append("<p><em>Per-version results not available for this scenario " +
                          "(run <code>mvn verify</code> to populate).</em></p>");
            }
        }

        sb.append("</section>\n");
        return sb.toString();
    }

    /**
     * Returns the failure/error message for {@code (scenarioId, version)} if
     * one was recorded, otherwise {@code null}. Used to populate per-version
     * cell tooltips in the single-file report.
     */
    private static String lookupMessage(String scenarioId, int version,
                                        Map<String, Map<Integer, String>> messages) {
        if (messages == null) return null;
        Map<Integer, String> vmsgs = messages.get(scenarioId);
        if (vmsgs == null) return null;
        String msg = vmsgs.get(version);
        if (msg == null || msg.isBlank()) return null;
        return msg;
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /**
     * Render the @reproduce Javadoc tag content to a preformatted SQL/shell block.
     * The tag's raw text is line-wrapped on every space because Javadoc strips
     * line breaks; the convention authors follow is to mark each step boundary
     * with a literal {@code STEP_BREAK} token (or a doubled blank-line marker)
     * so we can restore line structure here. We also decode the same set of
     * HTML entities that {@link #formatSummary(String)} handles, so SQL
     * fragments like {@code ROWNUM &lt;= 10} render as {@code ROWNUM <= 10}.
     */
    private static String renderReproduce(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String body = raw;
        // Restore newlines: authors use literal "STEP_BREAK" between steps and
        // single "NEWLINE" inside multi-line blocks to survive Javadoc's
        // whitespace collapsing. Both decode to a real newline.
        body = body
                .replace("STEP_BREAK", "\n\n")
                .replace("NEWLINE", "\n");
        // Decode numeric entities like &#42; -> *
        java.util.regex.Pattern numeric = java.util.regex.Pattern.compile("&#(\\d+);");
        body = numeric.matcher(body).replaceAll(mr -> String.valueOf((char) Integer.parseInt(mr.group(1))));
        // Decode common named HTML entities so SQL operators render literally.
        // Order matters: &amp; must be last so we don't corrupt other refs.
        body = body
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&");
        // The @reproduce content is rendered inside our own <pre><code> wrapper,
        // so strip any author-supplied <pre>...</pre> wrapping (and the
        // surrounding whitespace) to avoid literal "<pre>" text in the output.
        body = body.trim();
        if (body.startsWith("<pre>")) body = body.substring("<pre>".length());
        if (body.endsWith("</pre>"))  body = body.substring(0, body.length() - "</pre>".length());
        body = body.trim();
        return escape(body);
    }

    /**
     * Render a Javadoc-derived summary string to safe HTML while preserving a
     * small set of Javadoc-allowed idioms:
     * <ul>
     *   <li>{@code {@code X}} and {@code {@link X}} inline tags become
     *       {@code <code>X</code>}.</li>
     *   <li>{@code <pre>...</pre>} and {@code <code>...</code>} block/inline
     *       tags pass through unescaped (used for SQL code blocks).</li>
     *   <li>Numeric HTML entities such as {@code &#42;} are decoded so
     *       characters like {@code *} inside Oracle hint syntax render
     *       correctly instead of as literal {@code &amp;#42;}.</li>
     *   <li>Named HTML entities such as {@code &lt;}, {@code &gt;},
     *       {@code &amp;}, {@code &quot;}, {@code &apos;}, {@code &nbsp;}
     *       are decoded so Javadoc-encoded SQL fragments like
     *       {@code ROWNUM &lt;= K} render with literal {@code <=}
     *       instead of double-escaped {@code &amp;lt;=} text.</li>
     * </ul>
     * Everything else is HTML-escaped exactly like {@link #escape(String)}.
     */
    private static String formatSummary(String javadoc) {
        if (javadoc == null) return "";
        // 1a. Decode common named HTML entities (e.g. &lt;, &gt;, &amp;) BEFORE
        //     the generic escape in step 4, otherwise Javadoc-encoded text like
        //     "ROWNUM &lt;= K" survives as literal "&lt;=" in the rendered HTML.
        //     Note: &amp; must be replaced LAST so we do not corrupt the other
        //     entity references (e.g. turning "&amp;lt;" into "&lt;" then "<").
        String s = javadoc
                .replace("&lt;",   "<")
                .replace("&gt;",   ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ")
                .replace("&amp;",  "&");
        // 1b. Decode numeric HTML entities (e.g. &#42; -> *) BEFORE escaping,
        //    otherwise the leading & turns into &amp; and the entity breaks.
        s = Pattern.compile("&#(\\d+);").matcher(s)
                .replaceAll(mr -> String.valueOf((char) Integer.parseInt(mr.group(1))));
        // 2. Replace inline Javadoc tags with placeholders so they survive
        //    HTML escaping below.
        s = s.replaceAll("\\{@code\\s+([^}]+)\\}", "CODE_OPEN$1CODE_CLOSE");
        s = s.replaceAll("\\{@link\\s+([^}]+)\\}", "CODE_OPEN$1CODE_CLOSE");
        // 3. Mark allowed pass-through tags with placeholders.
        s = s.replace("<pre>",   "PRE_OPEN")
             .replace("</pre>",  "PRE_CLOSE")
             .replace("<code>",  "CODE_OPEN")
             .replace("</code>", "CODE_CLOSE");
        // 4. Standard HTML escape on the remaining content.
        s = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        // 5. Restore placeholders to real tags.
        s = s.replace("PRE_OPEN",   "<pre>")
             .replace("PRE_CLOSE",  "</pre>")
             .replace("CODE_OPEN",  "<code>")
             .replace("CODE_CLOSE", "</code>");
        return s;
    }
}
