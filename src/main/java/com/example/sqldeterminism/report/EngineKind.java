package com.example.sqldeterminism.report;

/** Identifies which database engine a scenario targets. */
public enum EngineKind {
    POSTGRES("PostgreSQL"),
    ORACLE("Oracle");

    private final String label;
    EngineKind(String label) { this.label = label; }
    public String label() { return label; }

    public static EngineKind fromTag(String tag) {
        if (tag == null) return POSTGRES;
        return switch (tag.trim().toLowerCase()) {
            case "oracle" -> ORACLE;
            case "postgres", "postgresql", "" -> POSTGRES;
            default -> POSTGRES;
        };
    }
}
