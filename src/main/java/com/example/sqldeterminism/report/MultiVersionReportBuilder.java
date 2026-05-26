package com.example.sqldeterminism.report;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Parses Surefire/Failsafe XML reports under
 * {@code target/multi-version/pg{N}/{surefire|failsafe}/} and contributes the
 * parsed matrix to {@link HtmlReportBuilder} or, when run standalone, re-generates
 * the merged report at {@code target/reports/}.
 *
 * <p>The matrix logic lives here; HTML rendering lives in {@link HtmlReportBuilder}.
 * The {@link #loadMatrix} method is the integration point between the two classes.
 *
 * <p>Run standalone to regenerate the report without re-running tests:
 * {@code mvn -q exec:java -Dexec.mainClass=com.example.sqldeterminism.report.MultiVersionReportBuilder}
 */
public final class MultiVersionReportBuilder {

    /** Possible outcome for a single test in a single PG version. */
    public enum Outcome {
        PASS, FAIL, ERROR, SKIPPED, MISSING
    }

    /** Scenario-level outcome key: scenarioId (e.g. "A2") or full method name. */
    private static final String SCENARIO_PACKAGE_FRAGMENT = ".scenarios.";

    /**
     * Standalone entry point. Reads {@code target/multi-version} and re-emits
     * the merged HTML report to {@code target/reports/} (same destination as
     * {@link HtmlReportBuilder}).
     */
    public static void main(String[] args) throws Exception {
        Path input  = args.length > 0 ? Paths.get(args[0]) : Paths.get("target/multi-version");
        Path src    = args.length > 1 ? Paths.get(args[1])
                : Paths.get("src/test/java/com/example/sqldeterminism/scenarios");
        Path output = args.length > 2 ? Paths.get(args[2]) : Paths.get("target/reports");
        new HtmlReportBuilder().build(src, output, input);
        System.out.println("Multi-version report written to " + output.toAbsolutePath());
    }

    // --- public data-layer API -------------------------------------------

    /**
     * Parse all Failsafe/Surefire XML files under {@code inputDir} and populate
     * the provided maps.
     *
     * @param inputDir root directory containing {@code pg{N}/} subdirectories
     * @param matrix   scenarioId -> pgVersion -> Outcome (populated by this call)
     * @param messages scenarioId -> pgVersion -> failure/error message
     */
    public void loadMatrix(Path inputDir,
                           Map<String, Map<Integer, Outcome>> matrix,
                           Map<String, Map<Integer, String>> messages) throws Exception {
        List<Integer> versions = discoverVersions(inputDir);
        for (int version : versions) {
            parseVersion(inputDir, version, matrix, messages);
        }
    }

    // --- parsing ---------------------------------------------------------

    private List<Integer> discoverVersions(Path inputDir) throws IOException {
        List<Integer> versions = new ArrayList<>();
        if (!Files.isDirectory(inputDir)) return versions;
        try (Stream<Path> children = Files.list(inputDir)) {
            children.filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.matches("pg\\d+"))
                    .map(name -> Integer.parseInt(name.substring(2)))
                    .sorted()
                    .forEach(versions::add);
        }
        return versions;
    }

    private void parseVersion(Path inputDir, int version,
                              Map<String, Map<Integer, Outcome>> matrix,
                              Map<String, Map<Integer, String>> messages) throws Exception {
        Path versionDir = inputDir.resolve("pg" + version);
        for (String sub : Arrays.asList("surefire", "failsafe")) {
            Path reportsDir = versionDir.resolve(sub);
            if (!Files.isDirectory(reportsDir)) continue;
            try (Stream<Path> xmlFiles = Files.list(reportsDir)) {
                List<Path> sorted = xmlFiles
                        .filter(p -> p.getFileName().toString().startsWith("TEST-")
                                && p.getFileName().toString().endsWith(".xml"))
                        .sorted()
                        .toList();
                for (Path xml : sorted) {
                    parseXmlFile(xml, version, matrix, messages);
                }
            }
        }
    }

    private void parseXmlFile(Path xml, int version,
                               Map<String, Map<Integer, Outcome>> matrix,
                               Map<String, Map<Integer, String>> messages) throws Exception {
        Document doc;
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            doc = dbf.newDocumentBuilder().parse(xml.toFile());
        } catch (Exception e) {
            System.err.println("  WARN: could not parse " + xml + ": " + e.getMessage());
            return;
        }

        NodeList testcases = doc.getElementsByTagName("testcase");
        for (int i = 0; i < testcases.getLength(); i++) {
            Element tc = (Element) testcases.item(i);
            String className = tc.getAttribute("classname");
            String methodName = tc.getAttribute("name");

            // Only include tests from the scenarios package
            if (!className.contains(SCENARIO_PACKAGE_FRAGMENT)) continue;

            String scenarioId = extractScenarioId(methodName);
            if (scenarioId == null) continue;

            Outcome outcome = determineOutcome(tc);
            String msg = extractMessage(tc, outcome);

            matrix.computeIfAbsent(scenarioId, k -> new LinkedHashMap<>())
                  .merge(version, outcome, MultiVersionReportBuilder::worsOutcome);

            if (msg != null && !msg.isBlank()) {
                messages.computeIfAbsent(scenarioId, k -> new LinkedHashMap<>())
                        .putIfAbsent(version, msg);
            }
        }
    }

    /** Returns the worse of two outcomes (MISSING < SKIPPED < PASS < ERROR < FAIL). */
    static Outcome worsOutcome(Outcome a, Outcome b) {
        return ordinal(a) >= ordinal(b) ? a : b;
    }

    private static int ordinal(Outcome o) {
        return switch (o) {
            case MISSING -> 0;
            case SKIPPED -> 1;
            case PASS    -> 2;
            case ERROR   -> 3;
            case FAIL    -> 4;
        };
    }

    /**
     * Extracts a scenario ID from a method name.
     * Expects format: {@code a2_some_description} -> "A2".
     * Falls back to returning the full method name, or null if it looks like a
     * support/helper test (no underscore at all).
     */
    private static String extractScenarioId(String methodName) {
        // Strip parameterized test suffix like "(1)" or "(index=0)"
        String base = methodName.replaceAll("\\(.*\\)$", "").trim();
        int underscore = base.indexOf('_');
        if (underscore <= 0) {
            return base;
        }
        String prefix = base.substring(0, underscore);
        if (prefix.matches("[a-nA-N]\\d+")) {
            return prefix.toUpperCase();
        }
        return base;
    }

    private static Outcome determineOutcome(Element tc) {
        if (tc.getElementsByTagName("failure").getLength() > 0) return Outcome.FAIL;
        if (tc.getElementsByTagName("error").getLength()   > 0) return Outcome.ERROR;
        if (tc.getElementsByTagName("skipped").getLength() > 0) return Outcome.SKIPPED;
        return Outcome.PASS;
    }

    private static String extractMessage(Element tc, Outcome outcome) {
        String tag = switch (outcome) {
            case FAIL    -> "failure";
            case ERROR   -> "error";
            default      -> null;
        };
        if (tag == null) return null;
        NodeList nl = tc.getElementsByTagName(tag);
        if (nl.getLength() == 0) return null;
        Element el = (Element) nl.item(0);
        String msg = el.getAttribute("message");
        if (msg == null || msg.isBlank()) {
            msg = el.getTextContent();
        }
        return msg == null ? "" : msg.trim();
    }

    // --- static helpers --------------------------------------------------

    static String slug(String s) {
        return s.toLowerCase().replaceAll("[^a-z0-9]+", "-")
                              .replaceAll("-+", "-")
                              .replaceAll("^-|-$", "");
    }

    static String escape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
