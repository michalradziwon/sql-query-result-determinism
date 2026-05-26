package com.example.sqldeterminism.report;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.visitor.VoidVisitorAdapter;
import com.github.javaparser.javadoc.Javadoc;
import com.github.javaparser.javadoc.JavadocBlockTag;
import com.github.javaparser.JavaToken;
import com.github.javaparser.TokenRange;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Walks a directory tree of Java source files, finds {@code @Test} methods with
 * Javadoc, and emits a {@link ScenarioDoc} per method. Validates that every
 * scenario has all required tags and that {@code @scenarioId} is unique
 * across the corpus.
 */
public final class JavadocExtractor {

    public List<ScenarioDoc> extractFromDirectory(Path root) throws IOException {
        JavaParser parser = new JavaParser();
        List<ScenarioDoc> docs = new ArrayList<>();

        try (Stream<Path> paths = Files.walk(root)) {
            List<Path> javaFiles = paths
                    .filter(p -> p.toString().endsWith(".java"))
                    .toList();
            for (Path file : javaFiles) {
                ParseResult<CompilationUnit> parsed = parser.parse(file);
                CompilationUnit cu = parsed.getResult().orElse(null);
                if (cu == null) continue;

                String pkg = cu.getPackageDeclaration()
                        .map(p -> p.getName().toString()).orElse("");
                cu.findAll(MethodDeclaration.class).stream()
                        .filter(JavadocExtractor::isJUnitTest)
                        .forEach(m -> docs.add(toScenarioDoc(m, pkg, file)));
            }
        }

        validate(docs);
        return docs;
    }

    private static boolean isJUnitTest(MethodDeclaration m) {
        return m.getAnnotations().stream()
                .map(AnnotationExpr::getNameAsString)
                .anyMatch("Test"::equals);
    }

    private static ScenarioDoc toScenarioDoc(MethodDeclaration m, String pkg, Path file) {
        Optional<Javadoc> jdo = m.getJavadoc();
        if (jdo.isEmpty()) {
            throw new IllegalStateException(
                    "Method " + m.getNameAsString() + " in " + file + " has no Javadoc");
        }
        Javadoc jd = jdo.get();
        String summary = jd.getDescription().toText().strip();
        Map<String, String> tags = new HashMap<>();
        for (JavadocBlockTag t : jd.getBlockTags()) {
            tags.put(t.getTagName(), t.getContent().toText().strip());
        }
        String className = m.findAncestor(com.github.javaparser.ast.body.ClassOrInterfaceDeclaration.class)
                .map(c -> c.getNameAsString()).orElse("?");
        int line = m.getBegin().map(p -> p.line).orElse(0);

        String methodSource = m.toString();
        String methodSourceHtml = buildMethodSourceHtml(m);
        List<ScenarioDoc.Phase> phases = detectPhases(m);

        String engineTag = tags.get("engine");
        String pathStr = file.toString();
        EngineKind engine = pathStr.contains("/oracle/scenarios/") || pathStr.contains("\\oracle\\scenarios\\")
                ? EngineKind.ORACLE
                : EngineKind.fromTag(engineTag);

        return new ScenarioDoc(
                engine,
                tags.getOrDefault("scenarioId", ""),
                tags.getOrDefault("scenarioCategory", ""),
                tags.getOrDefault("scenarioPriority", ""),
                tags.getOrDefault("mechanism", ""),
                tags.getOrDefault("docRef", ""),
                tags.getOrDefault("sourceRef", ""),
                tags.getOrDefault("profile", ""),
                tags.getOrDefault("expectedBehavior", ""),
                tags.getOrDefault("reproducibility", ""),
                tags.getOrDefault("reproduce", ""),
                summary,
                pkg + "." + className,
                m.getNameAsString(),
                file.toString(),
                line,
                methodSource,
                methodSourceHtml,
                phases
        );
    }

    // -------------------------------------------------------------------------
    // Token-based HTML syntax highlighting (GitHub light theme)
    // -------------------------------------------------------------------------

    /**
     * Walk the token range of the method (including its Javadoc and annotations)
     * and produce HTML with per-token {@code <span class="pl-X">} markup that
     * matches GitHub's primer-css syntax coloring.
     * <p>
     * The Javadoc comment is attached to the MethodDeclaration node as an
     * associated comment rather than appearing in the method token range, so
     * we prepend it manually.
     */
    private static String buildMethodSourceHtml(MethodDeclaration m) {
        Optional<TokenRange> rangeOpt = m.getTokenRange();
        if (rangeOpt.isEmpty()) {
            return escapeHtml(m.toString());
        }
        TokenRange range = rangeOpt.get();

        // Collect method tokens into a list so we can look ahead/behind.
        List<JavaToken> tokens = new ArrayList<>();
        for (JavaToken t : range) {
            tokens.add(t);
        }

        StringBuilder sb = new StringBuilder();

        // Prepend the Javadoc comment if one is attached to the method node.
        // JavaParser stores it as an associated Comment with its own token range.
        m.getComment().ifPresent(comment -> {
            String commentText = comment.toString();
            // The comment.toString() may include a trailing newline and indentation
            // that leads into the annotations; include it as-is and mark as pl-c.
            // Strip any trailing whitespace/newline to avoid double spacing with the
            // newline that comes from the first token of the method range.
            String trimmed = commentText.stripTrailing();
            sb.append("<span class=\"pl-c\">").append(escapeHtml(trimmed)).append("</span>");
            // Emit a newline separator between comment and the first annotation/modifier.
            sb.append("\n");
        });

        for (int i = 0; i < tokens.size(); i++) {
            JavaToken tok = tokens.get(i);
            JavaToken.Category cat = tok.getCategory();
            String text = tok.getText();
            String escaped = escapeHtml(text);

            switch (cat) {
                case COMMENT -> sb.append("<span class=\"pl-c\">").append(escaped).append("</span>");
                case KEYWORD -> sb.append("<span class=\"pl-k\">").append(escaped).append("</span>");
                case LITERAL -> {
                    if (isStringLiteral(tok)) {
                        sb.append("<span class=\"pl-s\">").append(escaped).append("</span>");
                    } else {
                        sb.append("<span class=\"pl-c1\">").append(escaped).append("</span>");
                    }
                }
                case IDENTIFIER -> {
                    String cssClass = classifyIdentifier(tokens, i);
                    if (cssClass != null) {
                        sb.append("<span class=\"").append(cssClass).append("\">").append(escaped).append("</span>");
                    } else {
                        sb.append(escaped);
                    }
                }
                case SEPARATOR, OPERATOR -> sb.append(escaped);
                default -> sb.append(escaped);
            }
        }
        return sb.toString();
    }

    /** Returns true if the token is a string or char literal (not a number/boolean/null). */
    private static boolean isStringLiteral(JavaToken tok) {
        int kind = tok.getKind();
        JavaToken.Kind[] kinds = JavaToken.Kind.values();
        if (kind >= kinds.length) return false;
        JavaToken.Kind k = kinds[kind];
        return k == JavaToken.Kind.STRING_LITERAL
                || k == JavaToken.Kind.CHARACTER_LITERAL
                || k == JavaToken.Kind.TEXT_BLOCK_LITERAL;
    }

    /**
     * Decide the CSS class for an IDENTIFIER token at position {@code idx}.
     * Rules (in priority order):
     * <ol>
     *   <li>Previous non-whitespace token is {@code @} separator -> {@code pl-k} (annotation name)</li>
     *   <li>Identifier is followed by {@code (} -> {@code pl-en} (method call or declaration)</li>
     *   <li>Starts with uppercase -> {@code pl-c1} (type reference)</li>
     *   <li>All-uppercase with underscores -> {@code pl-c1} (constant)</li>
     *   <li>Otherwise -> no class (plain text)</li>
     * </ol>
     */
    private static String classifyIdentifier(List<JavaToken> tokens, int idx) {
        String text = tokens.get(idx).getText();

        // Rule 1: annotation name (preceded by @)
        JavaToken prev = prevNonWhitespace(tokens, idx);
        if (prev != null && "@".equals(prev.getText())) {
            return "pl-k";
        }

        // Rule 2: followed by ( -> method call/declaration -> pl-en
        JavaToken next = nextNonWhitespace(tokens, idx);
        if (next != null && "(".equals(next.getText())) {
            return "pl-en";
        }

        // Rule 3: starts with uppercase -> type reference
        if (text.length() > 0 && Character.isUpperCase(text.charAt(0))) {
            return "pl-c1";
        }

        // Rule 4: ALL_CAPS constant
        if (text.matches("[A-Z][A-Z0-9_]+")) {
            return "pl-c1";
        }

        return null;
    }

    private static JavaToken prevNonWhitespace(List<JavaToken> tokens, int idx) {
        for (int i = idx - 1; i >= 0; i--) {
            JavaToken.Category cat = tokens.get(i).getCategory();
            if (cat != JavaToken.Category.WHITESPACE_NO_EOL && cat != JavaToken.Category.EOL) {
                return tokens.get(i);
            }
        }
        return null;
    }

    private static JavaToken nextNonWhitespace(List<JavaToken> tokens, int idx) {
        for (int i = idx + 1; i < tokens.size(); i++) {
            JavaToken.Category cat = tokens.get(i).getCategory();
            if (cat != JavaToken.Category.WHITESPACE_NO_EOL && cat != JavaToken.Category.EOL) {
                return tokens.get(i);
            }
        }
        return null;
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    // -------------------------------------------------------------------------
    // Phase detection
    // -------------------------------------------------------------------------

    /**
     * Walk the method body's AST in document order and emit a Phase for each
     * recognised construct. Adjacent duplicates (same label+description) are
     * collapsed.
     */
    private static List<ScenarioDoc.Phase> detectPhases(MethodDeclaration m) {
        if (m.getBody().isEmpty()) return List.of();
        // Pre-collect names of variables that hold a GucOverrides instance so we
        // can detect standalone g.set(...) calls (not just inline chains).
        java.util.Set<String> gucVarNames = collectGucVarNames(m);
        List<ScenarioDoc.Phase> raw = new ArrayList<>();
        PhaseVisitor visitor = new PhaseVisitor(raw, gucVarNames);
        visitor.visit(m.getBody().get(), null);
        return dedup(raw);
    }

    /** Return variable names initialised via GucOverrides.on(...). */
    private static java.util.Set<String> collectGucVarNames(MethodDeclaration m) {
        java.util.Set<String> names = new java.util.HashSet<>();
        m.findAll(VariableDeclarator.class).forEach(vd -> {
            vd.getInitializer().ifPresent(init -> {
                if (init.toString().contains("GucOverrides.on(")) {
                    names.add(vd.getNameAsString());
                }
            });
        });
        // Also capture try-with-resources resource declarations like:
        //   GucOverrides g = GucOverrides.on(c)
        // These are already found by findAll(VariableDeclarator.class) above.
        return names;
    }

    /** Remove adjacent phases with identical label AND description. */
    private static List<ScenarioDoc.Phase> dedup(List<ScenarioDoc.Phase> in) {
        List<ScenarioDoc.Phase> out = new ArrayList<>();
        for (ScenarioDoc.Phase p : in) {
            if (out.isEmpty() || !(out.get(out.size() - 1).label().equals(p.label())
                    && out.get(out.size() - 1).description().equals(p.description()))) {
                out.add(p);
            }
        }
        return List.copyOf(out);
    }

    // -------------------------------------------------------------------------
    // AST visitor
    // -------------------------------------------------------------------------

    private static final class PhaseVisitor extends VoidVisitorAdapter<Void> {

        private final List<ScenarioDoc.Phase> phases;
        private final java.util.Set<String> gucVarNames;

        PhaseVisitor(List<ScenarioDoc.Phase> phases, java.util.Set<String> gucVarNames) {
            this.phases = phases;
            this.gucVarNames = gucVarNames;
        }

        // -- method calls in expression statements ----------------------------

        @Override
        public void visit(ExpressionStmt n, Void arg) {
            n.getExpression().ifMethodCallExpr(call -> handleMethodCall(call, n));
            n.getExpression().ifVariableDeclarationExpr(vd -> {
                for (VariableDeclarator v : vd.getVariables()) {
                    v.getInitializer().ifPresent(init -> {
                        if (init instanceof MethodCallExpr mc) {
                            handleMethodCall(mc, n);
                        } else if (init instanceof ObjectCreationExpr oc) {
                            handleObjectCreation(oc, n);
                        }
                    });
                }
            });
            super.visit(n, arg);
        }

        // -- try statements (try-with-resources patterns) ---------------------

        @Override
        public void visit(TryStmt n, Void arg) {
            // Profile setup: PostgresContainerProfile.XXX.dataSource()
            for (var res : n.getResources()) {
                res.ifVariableDeclarationExpr(vde -> {
                    for (VariableDeclarator vd : vde.getVariables()) {
                        vd.getInitializer().ifPresent(init -> {
                            String src = init.toString();
                            if (src.contains("PostgresContainerProfile.") && src.contains(".dataSource()")) {
                                String profile = extractProfileName(src);
                                add("Profile setup",
                                        "Open a connection to the " + profile + " profile container.");
                            }
                        });
                    }
                });
            }
            // GucOverrides in resources: GucOverrides g = GucOverrides.on(c)
            // is handled below in the body visitor; resources just trigger the
            // body traversal normally.
            super.visit(n, arg);
        }

        // -- for loops --------------------------------------------------------

        @Override
        public void visit(ForStmt n, Void arg) {
            // for (int i = 0; i < N; i++) enclosing a try-with-resources for Connection
            Optional<Integer> bound = forLoopUpperBound(n);
            if (bound.isPresent() && containsConnectionResource(n)) {
                add("N-run loop",
                        "Repeat the inner block N=" + bound.get() + " times across fresh sessions.");
            }
            super.visit(n, arg);
        }

        // -- throw statements (custom hand-rolled assertions) -----------------

        @Override
        public void visit(ThrowStmt n, Void arg) {
            if (n.getExpression() instanceof ObjectCreationExpr oc
                    && oc.getType().getNameAsString().equals("AssertionError")) {
                // Try to find the enclosing if condition for a meaningful description
                String condition = findEnclosingIfCondition(n);
                String desc = condition.isEmpty()
                        ? "Hand-rolled assertion with no further detail extracted."
                        : "Hand-rolled assertion checking " + condition + ".";
                add("Assert custom condition", desc);
            }
            super.visit(n, arg);
        }

        // -- helper: handle free-standing MethodCallExpr ----------------------

        private void handleMethodCall(MethodCallExpr call, Node context) {
            String name = call.getNameAsString();
            String full = call.toString();

            // StatisticalAssertions.*
            if (full.startsWith("StatisticalAssertions.assertExactOrdering(")) {
                add("Assert exact ordering",
                        "Verify two captures are identical element-by-element.");
                return;
            }
            if (full.startsWith("StatisticalAssertions.assertDistinctOrderingsAtLeast(")) {
                String k = extractSecondArg(full);
                add("Assert non-determinism",
                        "Verify the N captures produced at least K=" + k + " distinct orderings.");
                return;
            }
            if (full.startsWith("StatisticalAssertions.assertMultisetsEqual(")) {
                add("Assert multiset equality",
                        "Verify the captured runs contain the same rows (ignoring order).");
                return;
            }

            // HotPruneTrigger
            if (full.startsWith("HotPruneTrigger.triggerHotPruneCycle(")) {
                add("Trigger HOT prune",
                        "UPDATE non-indexed column on the predicate; " +
                        "then SELECT to invoke heap_page_prune_opt.");
                return;
            }

            // Capture calls (methods returning a List)
            if (isCaptureCall(name)) {
                add("Capture row order",
                        "Execute the query and collect the column into a List in arrival order.");
                return;
            }

            // ConcurrentSessionRunner.runQueryNTimes
            if (name.equals("runQueryNTimes")) {
                // call is runner.runQueryNTimes(sql, col, N) — scope arg is N
                String threads = extractConcurrentRunnerThreadCount(call, context);
                String n = extractNthArg(full, 2);
                add("Concurrent runner",
                        "Spawn K=" + threads + " threads each opening its own JDBC connection; " +
                        "run the query N=" + n + " times in parallel.");
                return;
            }

            // GucOverrides.on(c) followed by .set() chains — the chain is
            // one big MethodCallExpr in JavaParser (method chain = nested
            // calls). We detect the outermost .set() / .setInt() call.
            if ((name.equals("set") || name.equals("setInt")) && isGucChain(call)) {
                List<String> gucs = collectGucPairs(call);
                if (!gucs.isEmpty()) {
                    String list = gucs.stream().limit(6).collect(Collectors.joining(", "));
                    add("Force plan via GUCs", "Set session-level " + list + ".");
                    return;
                }
            }

            // Statement DDL/DML calls: s.execute("DROP TABLE ...") etc.
            if (name.equals("execute") || name.equals("executeUpdate")) {
                handleDdlCall(call);
            }
        }

        private void handleObjectCreation(ObjectCreationExpr oc, Node context) {
            // new ConcurrentSessionRunner(ds, K)
            if (oc.getType().getNameAsString().equals("ConcurrentSessionRunner")) {
                // K is the second constructor arg
                String k = oc.getArguments().size() >= 2
                        ? oc.getArgument(1).toString()
                        : "?";
                // The actual phase is emitted when we see runQueryNTimes; skip here.
                // We record the thread count on the statement for later lookup.
                // (handled via the variable declaration path — nothing needed here)
            }
        }

        // -- DDL/DML phase accumulator ----------------------------------------

        /**
         * Accumulate DDL/DML verbs from s.execute(...) calls and fold them into
         * a single "Schema/data setup" phase. Because the visitor fires per-call,
         * we track a running set and update the last phase if it is already a
         * "Schema/data setup" phase; otherwise we add a new one.
         */
        private void handleDdlCall(MethodCallExpr call) {
            if (call.getArguments().isEmpty()) return;
            String sql = call.getArgument(0).toString().toUpperCase();
            String verb = extractSqlVerb(sql);
            if (verb == null) return;

            // Find/update the last Schema/data setup phase
            for (int i = phases.size() - 1; i >= 0; i--) {
                ScenarioDoc.Phase p = phases.get(i);
                if (p.label().equals("Schema/data setup")) {
                    // Add verb if not already present
                    String existing = p.description();
                    if (!existing.contains(verb)) {
                        String newDesc = appendVerb(existing, verb);
                        phases.set(i, new ScenarioDoc.Phase("Schema/data setup", newDesc));
                    }
                    return;
                }
            }
            // No existing phase — create one
            add("Schema/data setup", "DDL/DML: " + verb + ".");
        }

        private static String appendVerb(String desc, String verb) {
            // desc looks like "DDL/DML: DROP, CREATE."
            int dotIdx = desc.lastIndexOf('.');
            if (dotIdx < 0) return desc + ", " + verb + ".";
            String base = desc.substring(0, dotIdx);
            // Count existing verbs (cheap limit at 5)
            long count = base.chars().filter(c -> c == ',').count() + 1;
            if (count >= 5) return desc; // cap at 5 distinct verbs
            return base + ", " + verb + ".";
        }

        private static String extractSqlVerb(String sql) {
            // sql is the toString() of the first argument expression, uppercased
            String[] words = {"DROP", "CREATE", "INSERT", "VACUUM", "CLUSTER", "ANALYZE", "UPDATE", "DELETE"};
            for (String w : words) {
                if (sql.contains(w)) return w;
            }
            return null;
        }

        // -- helpers ----------------------------------------------------------

        private void add(String label, String description) {
            phases.add(new ScenarioDoc.Phase(label, description));
        }

        /** Extract the profile name from an expression like
         *  {@code PostgresContainerProfile.BASELINE.dataSource().getConnection()} */
        private static String extractProfileName(String src) {
            Pattern p = Pattern.compile("PostgresContainerProfile\\.([A-Z_]+)");
            Matcher m = p.matcher(src);
            return m.find() ? m.group(1) : "UNKNOWN";
        }

        /** Return upper bound N from {@code for (int i = 0; i < N; i++)}. */
        private static Optional<Integer> forLoopUpperBound(ForStmt n) {
            if (n.getCompare().isEmpty()) return Optional.empty();
            String cmp = n.getCompare().get().toString();
            Pattern p = Pattern.compile("[a-z]+\\s*<\\s*(\\d+)");
            Matcher m = p.matcher(cmp);
            if (m.find()) {
                try {
                    return Optional.of(Integer.parseInt(m.group(1)));
                } catch (NumberFormatException e) {
                    return Optional.empty();
                }
            }
            return Optional.empty();
        }

        /** True if a for-loop body contains a try-with-resources for Connection. */
        private static boolean containsConnectionResource(ForStmt n) {
            List<TryStmt> tries = n.getBody().findAll(TryStmt.class);
            for (TryStmt t : tries) {
                for (var res : t.getResources()) {
                    if (res.toString().contains("Connection")
                            || res.toString().contains(".getConnection()")
                            || res.toString().contains(".dataSource()")) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * True when a .set()/.setInt() call is part of a GucOverrides chain or
         * is invoked on a known GucOverrides variable (directly or via a chain
         * that eventually scopes to a GucOverrides variable or GucOverrides.on(...)).
         */
        private boolean isGucChain(MethodCallExpr call) {
            // Inline chain containing GucOverrides anywhere in toString
            if (call.toString().contains("GucOverrides")) return true;
            // Walk the scope chain looking for a known GucOverrides variable
            com.github.javaparser.ast.expr.Expression scope =
                    call.getScope().orElse(null);
            while (scope != null) {
                if (scope instanceof com.github.javaparser.ast.expr.NameExpr ne
                        && gucVarNames.contains(ne.getNameAsString())) {
                    return true;
                }
                if (scope instanceof MethodCallExpr mc) {
                    scope = mc.getScope().orElse(null);
                } else {
                    break;
                }
            }
            return false;
        }

        /**
         * Walk the method call chain collecting all .set(name, value) /
         * .setInt(name, value) pairs. Returns strings like {@code name=value}.
         * Also handles standalone {@code g.set(...)} calls on a GucOverrides
         * variable by scanning the enclosing method for all such calls.
         */
        private List<String> collectGucPairs(MethodCallExpr outermost) {
            // If this is a standalone call on a variable (not a chain), we need to
            // look at all .set()/.setInt() calls on the same variable in the method.
            boolean isStandalone = outermost.getScope().isPresent()
                    && outermost.getScope().get() instanceof com.github.javaparser.ast.expr.NameExpr
                    && !outermost.toString().contains("GucOverrides.on(");
            if (isStandalone) {
                return collectGucPairsFromMethod(outermost);
            }
            // The chain looks like:
            //   GucOverrides.on(c).set("a","b").set("c","d")
            // In JavaParser AST the outermost call is the last .set() in the chain;
            // its scope is the previous .set(), and so on down to GucOverrides.on(c).
            List<String> pairs = new ArrayList<>();
            MethodCallExpr cur = outermost;
            while (cur != null) {
                String nm = cur.getNameAsString();
                if ((nm.equals("set") || nm.equals("setInt")) && cur.getArguments().size() >= 2) {
                    String k = stripQuotes(cur.getArgument(0).toString());
                    String v = stripQuotes(cur.getArgument(1).toString());
                    pairs.add(0, k + "=" + v); // prepend to restore order
                }
                // descend into scope
                if (cur.getScope().isPresent() && cur.getScope().get() instanceof MethodCallExpr sc) {
                    cur = sc;
                } else {
                    cur = null;
                }
            }
            return pairs;
        }

        /**
         * For standalone calls like {@code g.set("key","val")}, scan the enclosing
         * method for all such calls on any known GucOverrides variable.
         */
        private List<String> collectGucPairsFromMethod(MethodCallExpr call) {
            // Walk up to MethodDeclaration
            Node cur = call;
            while (cur != null && !(cur instanceof MethodDeclaration)) {
                cur = cur.getParentNode().orElse(null);
            }
            if (cur == null) return List.of();
            List<String> pairs = new ArrayList<>();
            cur.findAll(MethodCallExpr.class).forEach(mc -> {
                String nm = mc.getNameAsString();
                if ((nm.equals("set") || nm.equals("setInt")) && mc.getArguments().size() >= 2) {
                    boolean onGucVar = mc.getScope().isPresent()
                            && gucVarNames.contains(mc.getScope().get().toString());
                    boolean inlineChain = mc.toString().contains("GucOverrides.on(");
                    if (onGucVar || inlineChain) {
                        String k = stripQuotes(mc.getArgument(0).toString());
                        String v = stripQuotes(mc.getArgument(1).toString());
                        String entry = k + "=" + v;
                        if (!pairs.contains(entry)) pairs.add(entry);
                    }
                }
            });
            return pairs;
        }

        private static String stripQuotes(String s) {
            if (s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length() - 1);
            return s;
        }

        /** Extract the second argument (index 1) from a method call string. */
        private static String extractSecondArg(String callStr) {
            return extractNthArg(callStr, 1);
        }

        /** Extract the Nth argument (0-based) from a call string (best-effort). */
        private static String extractNthArg(String callStr, int idx) {
            int open = callStr.indexOf('(');
            if (open < 0) return "?";
            // Find the argument list, handling nested parens
            int depth = 0;
            List<Integer> commaPositions = new ArrayList<>();
            commaPositions.add(open);
            for (int i = open; i < callStr.length(); i++) {
                char c = callStr.charAt(i);
                if (c == '(') depth++;
                else if (c == ')') {
                    depth--;
                    if (depth == 0) {
                        commaPositions.add(i);
                        break;
                    }
                } else if (c == ',' && depth == 1) {
                    commaPositions.add(i);
                }
            }
            if (idx + 1 >= commaPositions.size()) return "?";
            String arg = callStr.substring(commaPositions.get(idx) + 1, commaPositions.get(idx + 1)).strip();
            return arg;
        }

        /**
         * For a {@code runner.runQueryNTimes(...)} call, find the thread count K
         * by looking for a nearby {@code new ConcurrentSessionRunner(ds, K)}
         * in the enclosing method body.
         */
        private static String extractConcurrentRunnerThreadCount(MethodCallExpr call, Node context) {
            // Walk up to the method body and search for ObjectCreationExpr
            Node cur = call;
            while (cur != null && !(cur instanceof MethodDeclaration)) {
                cur = cur.getParentNode().orElse(null);
            }
            if (cur == null) return "?";
            List<ObjectCreationExpr> creations = cur.findAll(ObjectCreationExpr.class);
            for (ObjectCreationExpr oc : creations) {
                if (oc.getType().getNameAsString().equals("ConcurrentSessionRunner")
                        && oc.getArguments().size() >= 2) {
                    return oc.getArgument(1).toString();
                }
            }
            return "?";
        }

        /** True if the call name looks like a row-capture helper. */
        private static boolean isCaptureCall(String name) {
            return name.equals("captureLongs")
                    || name.equals("captureAll")
                    || name.equals("captureIds")
                    || name.equals("captureKeys")
                    || name.equals("capture");
        }

        /**
         * Best-effort: find the closest enclosing if-statement's condition string.
         */
        private static String findEnclosingIfCondition(Node n) {
            Node cur = n.getParentNode().orElse(null);
            while (cur != null) {
                if (cur instanceof com.github.javaparser.ast.stmt.IfStmt is) {
                    String cond = is.getCondition().toString();
                    // Truncate if very long
                    return cond.length() > 80 ? cond.substring(0, 77) + "..." : cond;
                }
                cur = cur.getParentNode().orElse(null);
            }
            return "";
        }
    }

    // -------------------------------------------------------------------------
    // Validation
    // -------------------------------------------------------------------------

    private static void validate(List<ScenarioDoc> docs) {
        Map<String, ScenarioDoc> byId = new HashMap<>();
        for (ScenarioDoc d : docs) {
            List<String> missing = ScenarioDoc.REQUIRED_TAGS.stream()
                    .filter(tag -> tagValue(d, tag).isBlank())
                    .sorted()
                    .toList();
            if (!missing.isEmpty()) {
                throw new IllegalStateException(
                        "Missing Javadoc tag(s) @" + String.join(", @", missing) +
                                " on method " + d.classFqn() + "#" + d.methodName() +
                                " (" + d.sourceFilePath() + ":" + d.sourceLineNumber() + ")");
            }
            ScenarioDoc prior = byId.put(d.scenarioId(), d);
            if (prior != null) {
                throw new IllegalStateException(
                        "Duplicate @scenarioId " + d.scenarioId() +
                                " on " + d.classFqn() + "#" + d.methodName() +
                                " and " + prior.classFqn() + "#" + prior.methodName());
            }
        }
    }

    private static String tagValue(ScenarioDoc d, String tag) {
        return switch (tag) {
            case "scenarioId" -> d.scenarioId();
            case "scenarioCategory" -> d.category();
            case "scenarioPriority" -> d.priority();
            case "mechanism" -> d.mechanism();
            case "docRef" -> d.docRef();
            case "profile" -> d.profile();
            case "expectedBehavior" -> d.expectedBehavior();
            case "reproducibility" -> d.reproducibility();
            default -> "";
        };
    }
}
