package com.example.sqldeterminism.report;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Renders the Differences tab from docs/oracle-vs-postgres-ordering.md. */
public final class DifferencesTabBuilder {

    private final Path source;

    public DifferencesTabBuilder() {
        this(Path.of("docs/oracle-vs-postgres-ordering.md"));
    }

    public DifferencesTabBuilder(Path source) { this.source = source; }

    public String render() {
        String md;
        try {
            md = Files.readString(source, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "<section class=\"tab-diff\"><h1>Differences</h1><p>Source markdown missing: "
                    + source + "</p></section>";
        }
        return "<section class=\"tab-diff\">\n" + minimalMdToHtml(md) + "\n</section>\n";
    }

    /** Minimal markdown -> HTML for the table + headings + paragraphs we use here. */
    static String minimalMdToHtml(String md) {
        StringBuilder out = new StringBuilder();
        boolean inTable = false;
        boolean skippedHeaderSep = false;
        for (String line : md.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("# ")) {
                if (inTable) { out.append("</tbody></table>\n"); inTable = false; }
                out.append("<h1>").append(escape(trimmed.substring(2))).append("</h1>\n");
            } else if (trimmed.startsWith("## ")) {
                if (inTable) { out.append("</tbody></table>\n"); inTable = false; }
                out.append("<h2>").append(escape(trimmed.substring(3))).append("</h2>\n");
            } else if (trimmed.startsWith("|")) {
                if (!inTable) {
                    inTable = true;
                    skippedHeaderSep = false;
                    out.append("<table><thead>");
                    String[] cells = splitMdRow(trimmed);
                    out.append("<tr>");
                    for (String c : cells) out.append("<th>").append(formatInline(c)).append("</th>");
                    out.append("</tr></thead><tbody>");
                } else if (!skippedHeaderSep && trimmed.matches("\\|[\\-:\\s|]+\\|")) {
                    skippedHeaderSep = true;
                } else {
                    String[] cells = splitMdRow(trimmed);
                    out.append("<tr>");
                    for (String c : cells) out.append("<td>").append(formatInline(c)).append("</td>");
                    out.append("</tr>");
                }
            } else {
                if (inTable) { out.append("</tbody></table>\n"); inTable = false; }
                if (!trimmed.isEmpty()) out.append("<p>").append(formatInline(trimmed)).append("</p>\n");
            }
        }
        if (inTable) out.append("</tbody></table>\n");
        return out.toString();
    }

    private static String[] splitMdRow(String line) {
        String inner = line.replaceAll("^\\||\\|$", "");
        String[] parts = inner.split("\\|");
        for (int i = 0; i < parts.length; i++) parts[i] = parts[i].trim();
        return parts;
    }

    private static String formatInline(String s) {
        String esc = escape(s);
        esc = esc.replaceAll("`([^`]+)`", "<code>$1</code>");
        esc = esc.replaceAll("\\*\\*([^*]+)\\*\\*", "<b>$1</b>");
        return esc;
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
