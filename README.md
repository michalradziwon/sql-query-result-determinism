# Row-Order Determinism Test Suite (PostgreSQL + Oracle)

A Java + Maven + JUnit 5 + Testcontainers suite that proves the documented row-ordering behavior of PostgreSQL and Oracle `SELECT` statements without `ORDER BY`. 24 test classes, 71 scenarios (51 PG + 20 Oracle). The PG suite runs across all 7 major versions (12 through 18) on every `mvn verify`; the Oracle suite is opt-in via `mvn -Poracle verify` and runs on Oracle 23ai/26ai Free.

The single static HTML report at `target/reports/index.html` has three tabs:
Executive Summary, PostgreSQL, and Oracle.

## Quick start

Requires Docker and Java 17+.

```bash
# Run the full suite against all 7 PG versions (PG 12-18)
# Total runtime: ~10-15 minutes
mvn verify

# Run only HIGHEST priority scenarios (single PG version)
mvn verify -Dgroups=HIGHEST -Dpg.image=postgres:14-alpine

# Generate the static HTML report (includes per-version results if mvn verify was run first)
mvn exec:java -Dexec.mainClass=com.example.sqldeterminism.report.HtmlReportBuilder
open target/reports/index.html
```

On macOS with Colima, prefix `mvn` commands with:

```bash
DOCKER_HOST=unix://$HOME/.colima/default/docker.sock \
  TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=$HOME/.colima/default/docker.sock \
  TESTCONTAINERS_RYUK_DISABLED=true \
  mvn verify
```

### What `mvn verify` does

1. Runs unit tests (no Docker).
2. Runs the 51-scenario IT suite 7 times, once per PG major version (12-18),
   writing Failsafe XML results to `target/multi-version/pg{N}/failsafe/`.
3. Checks the PG 14 results as the canonical pass/fail gate; fails the build if
   any PG 14 scenario fails unexpectedly.
4. Version-gated scenarios (C5, D1, M2) are skipped (not failed) on versions
   where the required PG feature does not exist.

### Oracle suite

Default `mvn verify` runs only the PG suite. The Oracle suite is opt-in via the `oracle` profile:

```bash
# Run only the Oracle suite (Oracle 23ai/26ai Free)
DOCKER_HOST=unix://$HOME/.colima/default/docker.sock \
  TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=$HOME/.colima/default/docker.sock \
  TESTCONTAINERS_RYUK_DISABLED=true \
  mvn -Poracle verify

# Run BOTH suites (PG 12-18 + Oracle)
mvn -Ppostgres,oracle verify
```

Image: `gvenzl/oracle-free:slim-faststart` (multi-arch, runs native on Apple Silicon). First pull is ~1 GB; subsequent runs hit the local cache.

### Alternative: run a single version

```bash
mvn verify -Dpg.image=postgres:16-alpine
```

Note: with the multi-version pom.xml, a single `mvn verify` still runs all 7
versions. To test one version only, use `mvn failsafe:integration-test
-Dpg.image=postgres:16-alpine` or run via the helper script:

```bash
# Alternative entry point (no longer required; mvn verify handles all versions)
scripts/run-all-versions.sh
```

### HTML report

The report is a **single self-contained `index.html` file** with CSS inlined and every scenario detail block included as an in-page anchor. No JavaScript, no separate stylesheet, no per-scenario pages.

To view the prebuilt report, open `docs/index.html` in any browser.

To regenerate locally:

```bash
# Build target/reports/index.html and copy it to docs/index.html
scripts/build-report.sh

# Open it in your default browser
open docs/index.html
```

The page has three tabs (Executive Summary, PostgreSQL, Oracle). Clicking a scenario row anywhere in the report jumps to that scenario's detail section (Description, Test code, Mechanism, Manual reproduction SQL, Doc reference, Per-version PG matrix, etc.) inline below. Hit "Back to top" to return.

#### Keep `docs/index.html` in sync with the code

A pre-commit hook regenerates `docs/index.html` whenever you touch test Javadoc or the report generator, then stages the result. Enable it once per clone:

```bash
git config core.hooksPath .githooks
```

After that, every commit that touches the suite will include a freshly-built `docs/index.html` automatically.

## Pre-merge checklist

Before any merge into `main`, run all of the following gates and ensure they pass:

1. `mvn verify` (PG suite, 7 versions) — confirms the production scenarios behave as documented.
2. `mvn -Poracle verify` — same for the Oracle suite.
3. `mvn test -Dtest=ScenarioManifestTest` — confirms no scenario was added or removed without manifest approval.
4. `mvn test -Dtest=HtmlReportSyncTest` — confirms `docs/index.html` matches the source-of-truth Javadoc.
5. `mvn -Ppostgres verify -Dit.test=ManualReproductionVerificationIT` — confirms every PG `@reproduce` recipe executes against a real container.
6. `mvn -Poracle verify -Dit.test=OracleManualReproductionVerificationIT` — same for Oracle.
7. **Reproduce-vs-test parity audit** — dispatch 20 parallel Sonnet subagents (one per ~3-5 scenarios) that compare each scenario's `@reproduce` Javadoc recipe against the corresponding `@Test` method body, looking for divergence in tables, data shape, GUCs/hints, query, and observation. The full report must show **0 MAJOR** divergences before merge. MINOR notes are acceptable (typically: recipe omits a redundant GUC, or recipe uses a weaker manual observation than the test's automated assertion).

This last gate (the parity audit) is mandatory and must be re-run for every PR that touches a `@Test` method, its `@reproduce` block, or any of the four required Javadoc tags (`@mechanism`, `@docRef`, `@expectedBehavior`, `@reproducibility`). It catches situations where the published HTML report's reproduction steps and the automated assertion drift apart over time.

## Verifying the manual reproduction steps

Every scenario carries a step-by-step `@reproduce` Javadoc tag with the shell + SQL commands needed to reproduce the documented behavior by hand. Three independent gates keep those recipes honest:

1. **`ScenarioManifestTest`** (Surefire, no Docker) -- compares the scenarios extracted from `@Test` Javadoc against the canonical list in `src/test/resources/scenario-manifest.txt`. If you add a new `@Test` method without a manifest row, or remove a `@Test` while leaving a stale row, the test fails with a specific message telling you which line to add or remove.
2. **`HtmlReportSyncTest`** (Surefire, no Docker) -- regenerates the report into a temp directory and compares it byte-for-byte (after LF normalisation) against the committed `docs/index.html`. Mismatch means the docs are stale; the failure tells you to run `scripts/build-report.sh`.
3. **`ManualReproductionVerificationIT`** (Failsafe, requires Docker) -- a `@TestFactory` emits one `DynamicTest` per PG scenario, parses the `@reproduce` body via `ReproSqlParser`, and executes the statements against a real `PostgresContainerProfile.BASELINE` container. The Oracle peer `OracleManualReproductionVerificationIT` does the same against `OracleContainerProfile.INSTANCE`.

To approve a new scenario, run `mvn test -Dtest=ScenarioManifestTest`, read the failure message, and append the suggested `ENGINE ID` row to `src/test/resources/scenario-manifest.txt`. Keep the file sorted.

The IT layer auto-skips (via `Assumptions.assumeFalse`) recipes that cannot be replayed against a single JDBC connection:

- Multi-session recipes (markers: "session A", "session B", "two psql sessions", "open TWO", "two sessions").
- Oracle recipes that contain `ALTER SYSTEM` (require sysdba).

Commands:

```bash
# Fast gates (no Docker)
mvn test -Dtest=ScenarioManifestTest
mvn test -Dtest=HtmlReportSyncTest

# Slow PG gate (requires Docker)
mvn -Ppostgres verify -Dit.test=ManualReproductionVerificationIT

# Slow Oracle gate (requires Docker, ~1 GB image pull on first run)
mvn -Poracle verify -Dit.test=OracleManualReproductionVerificationIT
```

## What this suite proves

For every documented edge case that produces non-deterministic row ordering in PG 12-18 without `ORDER BY`, the suite has:

1. A pinned-plan test asserting the exact ordering when one specific plan is forced.
2. A probabilistic test running the query N times with a knob unlocked, asserting that >=2 distinct orderings appear while the result-as-multiset stays identical.

Each `@Test` method carries full Javadoc with the scenario ID, mechanism, doc references, profile used, and reproducibility notes. The HTML report extracts these via JavaParser.

## License and disclaimer

This project is released under the **MIT License** (see `LICENSE`).

This project is an independent, community-maintained test suite. It is not
affiliated with, endorsed by, or sponsored by Oracle Corporation, the
PostgreSQL Global Development Group, or any other database vendor.

"Oracle" and "Oracle Database" are registered trademarks of Oracle
Corporation. "PostgreSQL" is a trademark of the PostgreSQL Community
Association of Canada. All other trademarks are the property of their
respective owners. These marks are used here in a strictly descriptive,
nominative sense to identify the database products whose documented
behavior this project tests.

This suite is a **behavioral and correctness test suite**. It does not
measure, publish, or make any claim about the performance of any database
product. It does not constitute a benchmark within the meaning of any
vendor license, and it does not publish performance results, throughput
numbers, latency comparisons, or rankings.

Oracle Database is used here via the `gvenzl/oracle-free` Docker image,
which packages Oracle Database 23ai Free under the Oracle Free Use Terms
and Conditions ( https://www.oracle.com/downloads/licenses/oracle-free-license.html ).
The Oracle JDBC driver dependency `com.oracle.database.jdbc:ojdbc11` is
distributed on Maven Central by Oracle under the same Oracle Free Use
Terms and Conditions. This project redistributes no Oracle binaries; both
the JDBC driver and the database image are fetched from their respective
official sources at build/test time. See `NOTICE` for the full
attribution.

## Documentation

| Document | Path |
|----------|------|
| Generated HTML report | [`docs/index.html`](docs/index.html) (regenerate via `scripts/build-report.sh`) |
| License | [`LICENSE`](LICENSE) (MIT) |
| Notice / trademark attribution | [`NOTICE`](NOTICE) |

Every test method carries Javadoc with structured tags (`@scenarioId`, `@mechanism`, `@docRef`, `@reproduce`, etc.) that the report generator parses into the HTML report. The Javadoc on each `@Test` method is the source of truth for what that scenario does and how to reproduce it manually.
