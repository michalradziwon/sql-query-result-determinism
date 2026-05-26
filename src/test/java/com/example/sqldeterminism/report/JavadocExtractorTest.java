package com.example.sqldeterminism.report;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JavadocExtractorTest {

    @Test
    void extracts_all_required_tags_from_a_test_method() throws Exception {
        Path tmp = Files.createTempDirectory("javadoc-extract");
        Path java = tmp.resolve("Sample.java");
        Files.writeString(java, """
            package x;
            import org.junit.jupiter.api.Tag;
            import org.junit.jupiter.api.Test;
            class Sample {
                /**
                 * Demo description.
                 *
                 * @scenarioId A1
                 * @scenarioCategory Sequential scan ordering
                 * @scenarioPriority HIGHEST
                 * @mechanism Forces sync_seqscans off, scan starts at block 0.
                 * @docRef https://postgresql.org/docs/14
                 * @profile BASELINE
                 * @expectedBehavior block 0 first
                 * @reproducibility deterministic by construction
                 */
                @Tag("HIGHEST")
                @Test
                void a1_demo() {}
            }
            """);

        List<ScenarioDoc> docs = new JavadocExtractor().extractFromDirectory(tmp);
        assertThat(docs).hasSize(1);
        ScenarioDoc d = docs.get(0);
        assertThat(d.scenarioId()).isEqualTo("A1");
        assertThat(d.priority()).isEqualTo("HIGHEST");
        assertThat(d.category()).isEqualTo("Sequential scan ordering");
        assertThat(d.profile()).isEqualTo("BASELINE");
        assertThat(d.summary()).contains("Demo description");
        assertThat(d.methodSource()).isNotEmpty();
        assertThat(d.methodSource()).contains("a1_demo");
        assertThat(d.methodSourceHtml()).isNotEmpty();
        assertThat(d.methodSourceHtml()).contains("a1_demo");
    }

    @Test
    void missing_required_tag_fails_validation() throws Exception {
        Path tmp = Files.createTempDirectory("javadoc-extract-bad");
        Path java = tmp.resolve("Bad.java");
        Files.writeString(java, """
            package x;
            import org.junit.jupiter.api.Test;
            class Bad {
                /** Missing tags. */
                @Test
                void z9_bad() {}
            }
            """);

        assertThatThrownBy(() -> new JavadocExtractor().extractFromDirectory(tmp))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("scenarioId");
    }

    @Test
    void extracts_phases_from_test_method_body() throws Exception {
        Path tmp = Files.createTempDirectory("javadoc-phases");
        Path java = tmp.resolve("PhasesSample.java");
        Files.writeString(java, """
            package x;
            import org.junit.jupiter.api.Test;
            class PhasesSample {
                /**
                 * Phase detection sample.
                 *
                 * @scenarioId P1
                 * @scenarioCategory Phase detection test
                 * @scenarioPriority HIGH
                 * @mechanism GUC knobs + assertions.
                 * @docRef https://postgresql.org/docs/14
                 * @profile BASELINE
                 * @expectedBehavior exact ordering
                 * @reproducibility deterministic
                 */
                @Test
                void p1_guc_and_assert() throws Exception {
                    try (java.sql.Connection c = getConnection();
                         GucOverrides g = GucOverrides.on(c)) {
                        g.set("enable_seqscan", "off");
                        StatisticalAssertions.assertExactOrdering(a, b);
                    }
                }

                java.sql.Connection getConnection() throws Exception { return null; }
            }
            """);

        List<ScenarioDoc> docs = new JavadocExtractor().extractFromDirectory(tmp);
        assertThat(docs).hasSize(1);
        ScenarioDoc d = docs.get(0);
        assertThat(d.phases()).isNotEmpty();
        assertThat(d.phases()).anySatisfy(p ->
                assertThat(p.label()).isEqualTo("Force plan via GUCs"));
        assertThat(d.phases()).anySatisfy(p ->
                assertThat(p.label()).isEqualTo("Assert exact ordering"));
    }

    @Test
    void produces_html_method_source_with_token_spans() throws Exception {
        Path tmp = Files.createTempDirectory("javadoc-html-highlight");
        Path java = tmp.resolve("HlSample.java");
        Files.writeString(java, """
            package x;
            import org.junit.jupiter.api.Test;
            class HlSample {
                /**
                 * Highlight test.
                 *
                 * @scenarioId H1
                 * @scenarioCategory Highlight test
                 * @scenarioPriority MEDIUM
                 * @mechanism token spans
                 * @docRef https://example
                 * @profile BASELINE
                 * @expectedBehavior highlighted
                 * @reproducibility deterministic
                 */
                @Test
                void a1_demo() throws Exception { String s = "hi"; }
            }
            """);

        List<ScenarioDoc> docs = new JavadocExtractor().extractFromDirectory(tmp);
        assertThat(docs).hasSize(1);
        ScenarioDoc d = docs.get(0);
        assertThat(d.methodSourceHtml()).contains("<span class=\"pl-k\">void</span>");
        assertThat(d.methodSourceHtml()).contains("<span class=\"pl-s\">&quot;hi&quot;</span>");
    }
}
