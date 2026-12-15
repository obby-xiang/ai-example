#!/usr/bin/env bash
# Direct production-class Redis harness; no HTTP service and no project tests.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
BACKEND="$REPO_ROOT/backend"
MVN="${MVN:-mvn}"
MVN_MODE="${PERF_MVN_MODE:-online}"
case "$MVN_MODE" in
  online) MVN_OFFLINE= ;;
  offline) MVN_OFFLINE=-o ;;
  *) echo "PERF_MVN_MODE must be online or offline" >&2; exit 2 ;;
esac

cd "$BACKEND"
# shellcheck disable=SC2086
"$MVN" $MVN_OFFLINE -q dependency:build-classpath \
  -Dmdep.includeScope=test -Dmdep.includeOptional=true -Dmdep.outputFile=target/redis-production-classpath.txt

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) SEP=';' ;;
  *) SEP=':' ;;
esac
DEPS="$(cat target/redis-production-classpath.txt)"
DEPS_ARG="$(printf '%s' "$DEPS" | tr '\\\\' '/')"
FRESH="target/redis-production-fresh-classes"
rm -rf "$FRESH"
mkdir -p "$FRESH"
find src/main/java -name '*.java' | sort > target/redis-production-main-sources.txt
printf -- '-cp\n"%s"\n' "$DEPS_ARG" > target/redis-production-javac-main.options
javac -encoding UTF-8 -proc:full -d "$FRESH" \
  @target/redis-production-javac-main.options @target/redis-production-main-sources.txt
if [ -d src/main/resources ]; then
  cp -R src/main/resources/. "$FRESH"/
fi
rm -rf target/redis-production-test-classes
mkdir -p target/redis-production-test-classes
find src/test/java/com/example/configmgr/perf/redis \
     src/test/java/com/example/configmgr/perf/production \
     -name '*.java' ! -name '*Test.java' > target/redis-production-sources.txt
echo src/test/java/com/example/configmgr/ai/run/TestRunIds.java >> target/redis-production-sources.txt
printf -- '-cp\n"%s"\n' "$FRESH${SEP}${DEPS_ARG}" > target/redis-production-javac-test.options
javac -encoding UTF-8 -proc:none -d target/redis-production-test-classes \
  @target/redis-production-javac-test.options @target/redis-production-sources.txt
FRESH_ABS="$(cd "$FRESH" && (cygpath -w "$(pwd)" 2>/dev/null || pwd))"
TEST_CLASSES_ABS="$(cd target/redis-production-test-classes && (cygpath -w "$(pwd)" 2>/dev/null || pwd))"
export PERF_CLASSES_DIR="$FRESH_ABS"
export PERF_TEST_CLASSES_DIR="$TEST_CLASSES_ABS"
printf -- '-cp\n"%s"\n' "target/redis-production-test-classes${SEP}${FRESH}${SEP}${DEPS_ARG}" \
  > target/redis-production-java.options
exec java @target/redis-production-java.options \
  com.example.configmgr.perf.production.ProductionHarnessMain "$@"
