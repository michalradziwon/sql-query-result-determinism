package com.example.sqldeterminism.repro;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parser for the {@code @reproduce} Javadoc tag body. Converts the
 * raw Javadoc text into a list of executable SQL statements that can be fed
 * directly to JDBC.
 *
 * <p>The parser is intentionally minimal:
 * <ul>
 *   <li>Strips any wrapping {@code <pre>...</pre>}.</li>
 *   <li>Decodes named HTML entities ({@code &lt;}, {@code &gt;}, {@code &amp;},
 *       {@code &quot;}, {@code &apos;}, {@code &nbsp;}) and numeric entities
 *       like {@code &#42;} (used for Oracle hint syntax).</li>
 *   <li>Drops shell lines (start with {@code $ }), pure {@code --} comment
 *       lines, and blank lines.</li>
 *   <li>Treats Oracle PL/SQL blocks (starting with {@code BEGIN} or
 *       {@code DECLARE}) as a single atomic statement that ends at a line
 *       containing only {@code /} (the sqlplus terminator). The slash line is
 *       dropped; the trailing {@code END;} is kept inside the block.</li>
 *   <li>For non-PL/SQL chunks, splits on {@code ;} and trims each piece.</li>
 *   <li>Each returned statement has any trailing semicolon stripped.</li>
 * </ul>
 *
 * <p>Also detects multi-session recipes via
 * {@link #requiresMultipleSessions(String)} so callers can skip scenarios that
 * cannot be replayed against a single JDBC connection.
 */
public final class ReproSqlParser {

    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(\\d+);");

    private ReproSqlParser() {}

    /** Parse the raw {@code @reproduce} text into executable SQL statements. */
    public static List<String> parse(String reproduce) {
        if (reproduce == null) return List.of();
        String body = decode(reproduce);
        body = stripPreWrapper(body);

        String[] rawLines = body.split("\\r?\\n");
        List<String> lines = new ArrayList<>(rawLines.length);
        for (String raw : rawLines) {
            String line = raw.stripTrailing();
            // Strip leading whitespace + a single leading "*" used by Javadoc.
            // The Javadoc parser usually does this for us, but be defensive
            // in case the raw text still carries it.
            String stripped = line.stripLeading();
            if (stripped.startsWith("* ")) {
                stripped = stripped.substring(2);
            } else if (stripped.equals("*")) {
                stripped = "";
            }
            lines.add(stripped);
        }

        List<String> statements = new ArrayList<>();
        int i = 0;
        while (i < lines.size()) {
            String line = lines.get(i);
            String trimmed = line.trim();

            if (trimmed.isEmpty()) {
                i++;
                continue;
            }
            if (trimmed.startsWith("$ ") || trimmed.equals("$")) {
                i++;
                continue;
            }
            if (trimmed.startsWith("--")) {
                i++;
                continue;
            }

            String upper = trimmed.toUpperCase(Locale.ROOT);
            if (upper.startsWith("BEGIN") || upper.startsWith("DECLARE")) {
                // Consume PL/SQL block until a line that is exactly "/".
                // The block is returned as-is, including its trailing END; so
                // JDBC can execute it as a single anonymous PL/SQL statement.
                StringBuilder block = new StringBuilder();
                int j = i;
                while (j < lines.size()) {
                    String cur = lines.get(j);
                    String curTrim = cur.trim();
                    if (curTrim.equals("/")) {
                        j++;
                        break;
                    }
                    if (block.length() > 0) block.append('\n');
                    block.append(cur);
                    j++;
                }
                String stmt = block.toString().strip();
                if (!stmt.isEmpty()) statements.add(stmt);
                i = j;
                continue;
            }

            // Otherwise accumulate lines until we have seen a terminating
            // semicolon outside a string literal, then split on ; conservatively.
            StringBuilder chunk = new StringBuilder();
            int j = i;
            while (j < lines.size()) {
                String cur = lines.get(j);
                String curTrim = cur.trim();
                if (curTrim.isEmpty()) {
                    j++;
                    break;
                }
                if (curTrim.startsWith("$ ") || curTrim.equals("$")) break;
                if (curTrim.startsWith("--")) {
                    j++;
                    continue;
                }
                String curUpper = curTrim.toUpperCase(Locale.ROOT);
                if (curUpper.startsWith("BEGIN") || curUpper.startsWith("DECLARE")) break;
                if (chunk.length() > 0) chunk.append('\n');
                chunk.append(cur);
                j++;
                if (curTrim.endsWith(";")) {
                    // Stop the chunk at the end-of-statement line so the next
                    // iteration can pick up any following statements cleanly.
                    break;
                }
            }
            i = j;

            for (String stmt : splitOnSemicolons(chunk.toString())) {
                String cleaned = stripTrailingSemicolon(stmt.strip());
                if (cleaned.isEmpty()) continue;
                if (isSqlplusOnly(cleaned)) continue;
                statements.add(rewriteSqlplusisms(cleaned));
            }
        }

        return statements;
    }

    /**
     * sqlplus-only commands that JDBC cannot execute. Drop them silently from
     * the executable plan: they are informational (SHOW PARAMETER, SHOW USER,
     * DESCRIBE, COLUMN, SET FEEDBACK, SET ECHO, SPOOL, PROMPT...) and do not
     * affect the scenario being reproduced.
     */
    private static boolean isSqlplusOnly(String stmt) {
        String head = firstWord(stmt).toUpperCase(Locale.ROOT);
        return switch (head) {
            case "SHOW", "DESCRIBE", "DESC",
                 "SPOOL", "PROMPT",
                 "COLUMN", "WHENEVER",
                 "STORE", "ACCEPT" -> true;
            default -> false;
        };
    }

    /**
     * SET is tricky: {@code SET ECHO OFF} / {@code SET FEEDBACK OFF} are sqlplus-only,
     * but {@code SET TRANSACTION READ ONLY} / {@code ALTER SESSION SET ...} / {@code SET ROLE ...}
     * are legitimate SQL. We err on the side of executing - if a recipe needs to
     * suppress a sqlplus-only SET, it should not be in the @reproduce body.
     */
    private static String firstWord(String stmt) {
        String t = stmt.stripLeading();
        int sp = 0;
        while (sp < t.length() && !Character.isWhitespace(t.charAt(sp))) sp++;
        return t.substring(0, sp);
    }

    /**
     * Rewrite sqlplus-only command syntax that JDBC cannot execute, into a
     * JDBC-friendly equivalent. Currently:
     * <ul>
     *   <li>{@code EXEC stmt} -> {@code BEGIN stmt; END;} (Oracle anonymous block).
     *       sqlplus accepts EXEC as a shortcut; JDBC throws ORA-00900 on it.</li>
     * </ul>
     */
    private static String rewriteSqlplusisms(String stmt) {
        String trimmed = stmt.stripLeading();
        // Match EXEC or EXECUTE followed by a space, case-insensitive.
        if (trimmed.length() >= 5
                && trimmed.substring(0, 5).equalsIgnoreCase("EXEC ")) {
            String body = trimmed.substring(5).strip();
            return "BEGIN " + body + "; END;";
        }
        if (trimmed.length() >= 8
                && trimmed.substring(0, 8).equalsIgnoreCase("EXECUTE ")) {
            String body = trimmed.substring(8).strip();
            return "BEGIN " + body + "; END;";
        }
        return stmt;
    }

    /**
     * Returns true if the recipe contains any marker indicating it requires
     * coordination between multiple psql/sqlcl sessions. Such recipes cannot
     * be replayed against a single JDBC connection.
     */
    public static boolean requiresMultipleSessions(String reproduce) {
        if (reproduce == null) return false;
        String lower = reproduce.toLowerCase(Locale.ROOT);
        return lower.contains("session a")
                || lower.contains("session b")
                || lower.contains("two psql sessions")
                || lower.contains("open two")
                || lower.contains("two sessions");
    }

    // -- internals --------------------------------------------------------

    private static String decode(String s) {
        String out = s;
        // Numeric entities first so the subsequent &amp; replacement does not
        // corrupt patterns like "&amp;#42;" written by mistake. Our convention
        // never embeds &amp; inside numeric entities, so simple order works.
        Matcher m = NUMERIC_ENTITY.matcher(out);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            int code = Integer.parseInt(m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(String.valueOf((char) code)));
        }
        m.appendTail(sb);
        out = sb.toString();
        // Named entities. &amp; must come last so we do not corrupt the
        // others (turning "&amp;lt;" into "&lt;" then "<").
        out = out
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&");
        return out;
    }

    private static String stripPreWrapper(String s) {
        String t = s.trim();
        if (t.startsWith("<pre>")) {
            t = t.substring("<pre>".length());
        }
        if (t.endsWith("</pre>")) {
            t = t.substring(0, t.length() - "</pre>".length());
        }
        return t;
    }

    private static String stripTrailingSemicolon(String s) {
        String t = s.strip();
        while (t.endsWith(";")) {
            t = t.substring(0, t.length() - 1).strip();
        }
        return t;
    }

    /**
     * Split on semicolons, ignoring those inside single-quoted strings. Tracks
     * a minimal apostrophe-toggling state which is enough for the recipes we
     * carry (which only contain ordinary SQL literals).
     */
    private static List<String> splitOnSemicolons(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            if (c == '\'') {
                inQuote = !inQuote;
                cur.append(c);
            } else if (c == ';' && !inQuote) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }
}
