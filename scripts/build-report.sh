#!/usr/bin/env bash
# Regenerate the single-file HTML report and copy it to docs/index.html so
# GitHub Pages can serve it.
#
# Usage:
#   scripts/build-report.sh
#
# Intended to be wired up via .githooks/pre-commit, but safe to run manually.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

echo "[build-report] regenerating target/reports/index.html ..."
mvn -q exec:java -Dexec.mainClass=com.example.sqldeterminism.report.HtmlReportBuilder

if [[ ! -f target/reports/index.html ]]; then
    echo "[build-report] ERROR: target/reports/index.html was not produced" >&2
    exit 1
fi

mkdir -p docs
cp target/reports/index.html docs/index.html

bytes=$(wc -c < docs/index.html | tr -d ' ')
echo "[build-report] wrote docs/index.html (${bytes} bytes)"
