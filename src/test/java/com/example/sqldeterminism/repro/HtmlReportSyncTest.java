package com.example.sqldeterminism.repro;

import com.example.sqldeterminism.report.HtmlReportBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Gate against drift between the committed {@code docs/index.html} and the
 * report that {@link HtmlReportBuilder} would emit today. Mismatch means the
 * report was forgotten after a Javadoc/test change.
 *
 * <p>Fast: no Docker, no failsafe data. Multi-version data is intentionally
 * pointed at a non-existent directory so the builder runs in single-version
 * mode (matching what {@code scripts/build-report.sh} does at commit time).
 */
@DisabledIf(value = "skipIfReportMissing", disabledReason = "docs/index.html not present yet")
class HtmlReportSyncTest {

    @Test
    void committedReportMatchesGenerated() throws Exception {
        Path tmp = Files.createTempDirectory("repro-sync");
        new HtmlReportBuilder().build(
                Path.of("src/test/java/com/example/sqldeterminism/scenarios"),
                tmp,
                Path.of("__no-multi-version__"),
                Path.of("src/test/java/com/example/sqldeterminism/oracle/scenarios"));
        String generated = normalise(Files.readString(tmp.resolve("index.html")));
        String committed = normalise(Files.readString(Path.of("docs/index.html")));
        if (!generated.equals(committed)) {
            assertEquals(committed, generated,
                    "docs/index.html is stale. Run `scripts/build-report.sh` and re-commit.");
        }
    }

    /** JUnit 5 {@code @DisabledIf} hook: skip if docs/index.html is absent. */
    static boolean skipIfReportMissing() {
        try {
            return !Files.exists(Path.of("docs/index.html"));
        } catch (Exception e) {
            return true;
        }
    }

    private static String normalise(String s) throws IOException {
        // Normalise CRLF to LF so the comparison is platform-agnostic.
        return s.replace("\r\n", "\n");
    }
}
