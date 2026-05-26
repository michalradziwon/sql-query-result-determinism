package com.example.sqldeterminism.report;

import java.util.List;
import java.util.Map;

/** Renders the executive-summary HTML fragment that appears in the first tab. */
public final class ExecutiveSummaryBuilder {

    public String render(Map<EngineKind, List<ScenarioDoc>> byEngine) {
        int total = byEngine.values().stream().mapToInt(List::size).sum();
        int pgCount     = byEngine.getOrDefault(EngineKind.POSTGRES, List.of()).size();
        int oracleCount = byEngine.getOrDefault(EngineKind.ORACLE,   List.of()).size();
        long pgCategories     = byEngine.getOrDefault(EngineKind.POSTGRES, List.of())
                .stream().map(ScenarioDoc::category).distinct().count();
        long oracleCategories = byEngine.getOrDefault(EngineKind.ORACLE,   List.of())
                .stream().map(ScenarioDoc::category).distinct().count();

        StringBuilder sb = new StringBuilder();
        sb.append("<section class=\"tab-summary\">\n");
        sb.append("<h1>Row-Order Determinism Suite</h1>\n");
        sb.append("<p class=\"lede\">Two engines, ").append(total)
          .append(" scenarios, proving documented row-ordering behaviour and the absence of any implicit ordering guarantee without <code>ORDER BY</code>.</p>\n");

        sb.append("<div class=\"cards\">\n");
        sb.append(card("PostgreSQL", pgCount, pgCategories, "PG 12 - 18 across 7 major versions"));
        sb.append(card("Oracle", oracleCount, oracleCategories,
                "Oracle 23ai/26ai Free (gvenzl/oracle-free:slim-faststart)"));
        sb.append("</div>\n");

        sb.append("<h2>Top findings</h2>\n<ul class=\"findings\">\n");
        sb.append("<li><b>SQL contract:</b> both engines explicitly state that without <code>ORDER BY</code> no row order is guaranteed.</li>\n");
        sb.append("<li><b>Plan, not storage:</b> apparent stability comes from the chosen access path - sequence flips the moment the plan changes.</li>\n");
        sb.append("<li><b>Parallelism breaks order:</b> PG <code>Gather</code> and Oracle <code>PX SEND QC (RANDOM)</code> both destroy per-worker order.</li>\n");
        sb.append("<li><b>Index FFS:</b> Oracle's <code>INDEX FAST FULL SCAN</code> loses key order despite scanning an index - a PG analogue does not exist.</li>\n");
        sb.append("<li><b>Storage models:</b> Oracle IOT returns PK order by construction; PG has no permanent equivalent (<code>CLUSTER</code> decays).</li>\n");
        sb.append("</ul>\n");

        sb.append("<p>Use the tabs above to drill into per-engine evidence and the differences mapping.</p>\n");
        sb.append("</section>\n");
        return sb.toString();
    }

    private static String card(String engine, int scenarios, long categories, String coverage) {
        return "<div class=\"card\"><h3>" + engine + "</h3>"
                + "<p><b>" + scenarios + "</b> scenarios in <b>" + categories + "</b> categories</p>"
                + "<p class=\"sub\">" + coverage + "</p></div>\n";
    }
}
