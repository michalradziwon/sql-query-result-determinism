#!/usr/bin/env bash
set -uo pipefail

# Run the integration suite against PG 12, 13, 14, 15, 16, 17, 18.
# Captures Surefire + Failsafe XML reports per version into target/multi-version/.
# Continues on per-version failures (this is expected: older PG versions lack features tested in 14+).

cd "$(dirname "$0")/.."

# Resolve Colima socket if /var/run/docker.sock is absent (common on macOS with Colima).
if [ ! -S /var/run/docker.sock ] && [ -S "${HOME}/.colima/default/docker.sock" ]; then
  export DOCKER_HOST="unix://${HOME}/.colima/default/docker.sock"
  # Disable Ryuk (Testcontainers resource reaper) which cannot mount the Colima socket path.
  export TESTCONTAINERS_RYUK_DISABLED=true
  echo "NOTE: using Colima socket: $DOCKER_HOST (Ryuk disabled)"
fi

VERSIONS=(12 13 14 15 16 17 18)
OUTDIR=target/multi-version

mkdir -p "$OUTDIR"

for V in "${VERSIONS[@]}"; do
  IMAGE="postgres:${V}-alpine"
  VDIR="$OUTDIR/pg${V}"
  echo "==> Running against $IMAGE"
  mkdir -p "$VDIR"

  # Clean prior surefire/failsafe outputs.
  rm -rf target/surefire-reports target/failsafe-reports

  set +e
  mvn -q -Dpg.image="$IMAGE" verify -DfailIfNoTests=false -Dmaven.test.failure.ignore=true
  EXIT=$?
  set -e

  echo "    exit code: $EXIT"

  # Capture per-version reports (may be missing if test-compile failed).
  if [ -d target/surefire-reports ]; then
    cp -r target/surefire-reports "$VDIR/surefire"
  fi
  if [ -d target/failsafe-reports ]; then
    cp -r target/failsafe-reports "$VDIR/failsafe"
  fi
  echo "    captured reports to $VDIR"
done

echo "==> All versions complete. See $OUTDIR/"
