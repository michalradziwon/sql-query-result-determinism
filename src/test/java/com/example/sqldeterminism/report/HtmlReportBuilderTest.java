package com.example.sqldeterminism.report;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class HtmlReportBuilderTest {

    @Test
    void renders_single_index_html_with_scenario_block_inline() throws Exception {
        Path tmp = Files.createTempDirectory("html-report");
        Path src = tmp.resolve("src");
        Files.createDirectories(src);
        Files.writeString(src.resolve("Sample.java"), """
            package x;
            import org.junit.jupiter.api.Test;
            class Sample {
                /**
                 * Sample scenario for the report renderer.
                 *
                 * @scenarioId A1
                 * @scenarioCategory Sequential scan ordering
                 * @scenarioPriority HIGHEST
                 * @mechanism mech
                 * @docRef https://example
                 * @profile BASELINE
                 * @expectedBehavior eb
                 * @reproducibility repro
                 */
                @Test
                void a1_demo() {}
            }
            """);

        Path out = tmp.resolve("out");
        HtmlReportBuilder builder = new HtmlReportBuilder();
        builder.build(src, out);

        // Single-file output: only index.html, no separate stylesheet, no per-scenario page.
        assertThat(out.resolve("index.html")).exists();
        assertThat(out.resolve("style.css")).doesNotExist();
        assertThat(out.resolve("scenario-a1.html")).doesNotExist();

        String index = Files.readString(out.resolve("index.html"));
        // Index-level content
        assertThat(index).contains("Sequential scan ordering");
        assertThat(index).contains("A1");
        // CSS is inlined in the <head>
        assertThat(index).contains("<style>");
        // Each scenario detail is inline as a <section id="scenario-<id>">
        assertThat(index).contains("id=\"scenario-a1\"");
        assertThat(index).contains("class=\"scenario-detail\"");
        // The same per-scenario content (Description, Test code, syntax highlight)
        // is present, just inside the single file.
        assertThat(index).contains("Sample scenario for the report renderer");
        assertThat(index).contains("BASELINE");
        assertThat(index).contains("<h2>Test code</h2>");
        assertThat(index).contains("<div class=\"highlight\">");
        assertThat(index).contains("<span class=\"pl-k\">");
    }

    @Test
    void renders_phases_section_when_phases_are_present() throws Exception {
        Path tmp = Files.createTempDirectory("html-report-phases");
        Path src = tmp.resolve("src");
        Files.createDirectories(src);
        Files.writeString(src.resolve("WithPhases.java"), """
            package x;
            import org.junit.jupiter.api.Test;
            class WithPhases {
                /**
                 * Scenario with GUC and assertion phases.
                 *
                 * @scenarioId P1
                 * @scenarioCategory Phase test
                 * @scenarioPriority HIGH
                 * @mechanism GUC knobs.
                 * @docRef https://example
                 * @profile BASELINE
                 * @expectedBehavior eb
                 * @reproducibility deterministic
                 */
                @Test
                void p1_with_phases() throws Exception {
                    try (java.sql.Connection c = getConn();
                         GucOverrides g = GucOverrides.on(c)) {
                        g.set("enable_seqscan", "off");
                        StatisticalAssertions.assertExactOrdering(a, b);
                    }
                }
                java.sql.Connection getConn() throws Exception { return null; }
            }
            """);

        Path out = tmp.resolve("out");
        new HtmlReportBuilder().build(src, out);

        // P1's detail block lives inline inside index.html now.
        String index = Files.readString(out.resolve("index.html"));
        assertThat(index).contains("id=\"scenario-p1\"");
        assertThat(index).contains("<h2>Test code</h2>");
        assertThat(index).contains("<h2>Phases</h2>");
    }
}
