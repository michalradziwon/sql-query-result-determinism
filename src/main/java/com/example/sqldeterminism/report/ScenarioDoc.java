package com.example.sqldeterminism.report;

import java.util.List;
import java.util.Map;

/**
 * One scenario extracted from a {@code @Test} method's Javadoc. Immutable record.
 */
public record ScenarioDoc(
        EngineKind engine,
        String scenarioId,
        String category,
        String priority,
        String mechanism,
        String docRef,
        String sourceRef,
        String profile,
        String expectedBehavior,
        String reproducibility,
        String reproduce,
        String summary,
        String classFqn,
        String methodName,
        String sourceFilePath,
        int sourceLineNumber,
        String methodSource,
        String methodSourceHtml,
        List<Phase> phases
) {
    public static final java.util.Set<String> REQUIRED_TAGS = Map.of(
            "scenarioId", "",
            "scenarioCategory", "",
            "scenarioPriority", "",
            "mechanism", "",
            "docRef", "",
            "profile", "",
            "expectedBehavior", "",
            "reproducibility", ""
    ).keySet();

    /**
     * A phase detected in the test method body, describing one logical step.
     */
    public record Phase(String label, String description) {}
}
