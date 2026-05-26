package com.example.sqldeterminism.repro;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ReproSqlParser}. Covers shell-line stripping, comment
 * stripping, HTML entity decoding (named + numeric), PL/SQL block detection,
 * and multi-session marker detection.
 */
class ReproSqlParserTest {

    @Test
    void stripsShellAndCommentLines() {
        String repro = """
                <pre>
                $ docker run --rm -d --name pg14 postgres:14-alpine
                $ psql -h localhost -U postgres

                -- Step 1: create schema
                CREATE SCHEMA foo;

                -- Step 2: drop it again
                DROP SCHEMA foo;
                </pre>
                """;
        List<String> stmts = ReproSqlParser.parse(repro);
        assertThat(stmts).containsExactly("CREATE SCHEMA foo", "DROP SCHEMA foo");
    }

    @Test
    void decodesNumericEntitiesForOracleHints() {
        String repro = "<pre>SELECT /&#42;+ FULL(t) &#42;/ id FROM heap t;</pre>";
        List<String> stmts = ReproSqlParser.parse(repro);
        assertThat(stmts).containsExactly("SELECT /*+ FULL(t) */ id FROM heap t");
    }

    @Test
    void decodesNamedEntities() {
        String repro = "<pre>SELECT id FROM heap WHERE id &lt;= 10 AND name = &quot;x&quot;;</pre>";
        List<String> stmts = ReproSqlParser.parse(repro);
        assertThat(stmts).containsExactly("SELECT id FROM heap WHERE id <= 10 AND name = \"x\"");
    }

    @Test
    void treatsBeginEndAsOnePlSqlStatement() {
        String repro = """
                <pre>
                DROP TABLE foo PURGE;
                BEGIN
                  DBMS_STATS.GATHER_TABLE_STATS(USER, 'FOO');
                END;
                /
                SELECT id FROM foo;
                </pre>
                """;
        List<String> stmts = ReproSqlParser.parse(repro);
        assertThat(stmts).hasSize(3);
        assertThat(stmts.get(0)).isEqualTo("DROP TABLE foo PURGE");
        assertThat(stmts.get(1)).startsWith("BEGIN").contains("END;");
        // Slash terminator must be dropped, END; must be kept inside the body.
        assertThat(stmts.get(1)).doesNotContain("\n/");
        assertThat(stmts.get(2)).isEqualTo("SELECT id FROM foo");
    }

    @Test
    void treatsDeclareBlockAsOnePlSqlStatement() {
        String repro = """
                <pre>
                DECLARE
                  v_count NUMBER;
                BEGIN
                  SELECT COUNT(*) INTO v_count FROM dual;
                END;
                /
                </pre>
                """;
        List<String> stmts = ReproSqlParser.parse(repro);
        assertThat(stmts).hasSize(1);
        assertThat(stmts.get(0)).startsWith("DECLARE").contains("END;");
    }

    @Test
    void stripsTrailingSemicolons() {
        String repro = "<pre>CREATE TABLE foo (id INT);</pre>";
        List<String> stmts = ReproSqlParser.parse(repro);
        assertThat(stmts).containsExactly("CREATE TABLE foo (id INT)");
    }

    @Test
    void detectsMultiSessionViaSessionA() {
        String repro = "<pre>\n-- Open in session A: SELECT ...\n</pre>";
        assertThat(ReproSqlParser.requiresMultipleSessions(repro)).isTrue();
    }

    @Test
    void detectsMultiSessionViaTwoPsqlSessions() {
        String repro = "<pre>\n-- Open TWO psql sessions side by side.\n</pre>";
        assertThat(ReproSqlParser.requiresMultipleSessions(repro)).isTrue();
    }

    @Test
    void singleSessionRecipeIsNotFlagged() {
        String repro = "<pre>SELECT 1 FROM dual;</pre>";
        assertThat(ReproSqlParser.requiresMultipleSessions(repro)).isFalse();
    }

    @Test
    void nullAndBlankInputsReturnEmpty() {
        assertThat(ReproSqlParser.parse(null)).isEmpty();
        assertThat(ReproSqlParser.parse("")).isEmpty();
        assertThat(ReproSqlParser.parse("   \n   ")).isEmpty();
        assertThat(ReproSqlParser.requiresMultipleSessions(null)).isFalse();
    }
}
