package com.example.sqldeterminism.repro;

import com.example.sqldeterminism.report.JavadocExtractor;
import com.example.sqldeterminism.report.ScenarioDoc;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Gate the suite against scenarios drifting out of sync with the canonical
 * manifest. Reads {@code src/test/resources/scenario-manifest.txt} and
 * compares its "ENGINE ID" rows against the live set extracted from the
 * PG and Oracle scenario directories via {@link JavadocExtractor}.
 *
 * <p>This test is intentionally Surefire-scoped ({@code *Test.java}) so it
 * runs on every {@code mvn test} -- before any container is started. It
 * needs no Docker.
 */
class ScenarioManifestTest {

    @Test
    void manifestMatchesExtractedScenarios() throws IOException {
        Set<String> manifest = loadManifest();
        Set<String> extracted = extractScenarioIds();

        Set<String> newInCode = new TreeSet<>(extracted);
        newInCode.removeAll(manifest);

        Set<String> missingInCode = new TreeSet<>(manifest);
        missingInCode.removeAll(extracted);

        if (newInCode.isEmpty() && missingInCode.isEmpty()) {
            return;
        }

        StringBuilder msg = new StringBuilder("Scenario manifest is out of sync with the test corpus.\n");
        for (String id : newInCode) {
            msg.append("  NEW scenario detected: ").append(id)
                    .append(". Append `").append(id)
                    .append("` to src/test/resources/scenario-manifest.txt after reviewing the test.\n");
        }
        for (String id : missingInCode) {
            msg.append("  MISSING scenario: ").append(id)
                    .append(" was in the manifest but the matching @Test method is gone. ")
                    .append("Either restore the test or delete `").append(id)
                    .append("` from the manifest.\n");
        }
        fail(msg.toString());
    }

    private static Set<String> loadManifest() throws IOException {
        Set<String> out = new TreeSet<>();
        try (InputStream is = ScenarioManifestTest.class.getResourceAsStream("/scenario-manifest.txt")) {
            if (is == null) {
                throw new IOException("scenario-manifest.txt not found on classpath");
            }
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    String t = line.strip();
                    if (t.isEmpty() || t.startsWith("#")) continue;
                    out.add(t);
                }
            }
        }
        return out;
    }

    private static Set<String> extractScenarioIds() throws IOException {
        List<ScenarioDoc> all = new ArrayList<>();
        Path pgRoot = Path.of("src/test/java/com/example/sqldeterminism/scenarios");
        Path oraRoot = Path.of("src/test/java/com/example/sqldeterminism/oracle/scenarios");

        all.addAll(new JavadocExtractor().extractFromDirectory(pgRoot));
        if (oraRoot.toFile().isDirectory()) {
            all.addAll(new JavadocExtractor().extractFromDirectory(oraRoot));
        }

        Set<String> ids = new TreeSet<>();
        for (ScenarioDoc d : all) {
            ids.add(d.engine().name() + " " + d.scenarioId());
        }
        return ids;
    }
}
