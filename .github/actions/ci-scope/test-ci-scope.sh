#!/usr/bin/env bash
# Checks which steps ci-scope.sh skips for a given list of changed paths.
# Every case runs; the script exits non-zero after printing each case that failed.
set -euo pipefail

# The Gradle shellcheck task checks ci-scope.sh on its own and runs without -x.
# shellcheck disable=SC1091
source "$(dirname "${BASH_SOURCE[0]}")/ci-scope.sh"

paths_file=$(mktemp)
trap 'rm -f "$paths_file"' EXIT
failures=0

# Usage: check <case name> <expected jvm> <expected third_party> [changed path...]
check() {
  local name=$1 want="jvm=$2 third_party=$3" got
  shift 3
  if [[ $# -gt 0 ]]; then
    printf '%s\0' "$@" > "$paths_file"
  else
    : > "$paths_file"
  fi
  got=$(classify "$paths_file" 2> /dev/null | tr '\n' ' ')
  got=${got% }
  if [[ $got != "$want" ]]; then
    echo "FAIL $name: classify($*) printed '$got', want '$want'"
    failures=$((failures + 1))
  fi
}

check 'a README change skips every JVM step' false false README.md
check 'a Renovate config and workflow change skips every JVM step' false false \
  renovate.json .github/workflows/renovate-automerge.yml
check 'a suppression remover change skips every JVM step' false false \
  scripts/nullaway-suppression-remover/src/nullaway_suppression_remover/cli.py
check 'an issue template change skips every JVM step' false false .github/ISSUE_TEMPLATE/bug.yml

check 'a test source change skips only the third-party builds' true false \
  nullaway/src/test/java/com/uber/nullaway/NullAwayTest.java
check 'a jmh change skips only the third-party builds' true false jmh/build.gradle
check 'a test library change skips only the third-party builds' true false \
  test-java-lib/src/main/java/com/uber/lib/Lib.java

check 'a main source change runs every step' true true \
  nullaway/src/main/java/com/uber/nullaway/NullAway.java
check 'a library-model generator change runs every step' true true \
  library-model/library-model-generator/src/shared/java/Shared.java
check 'a jar-infer change runs every step' true true jar-infer/jar-infer-lib/build.gradle
check 'a docs change with a main source change runs every step' true true \
  README.md nullaway/src/main/java/com/uber/nullaway/NullAway.java
check 'a CI workflow change runs every step' true true .github/workflows/continuous-integration.yml
check 'a change to these rules runs every step' true true .github/actions/ci-scope/ci-scope.sh
check 'a third-party patch runs every step' true true .github/third-party/calcite/0001-fix.patch
check 'a version catalog change runs every step' true true gradle/libs.versions.toml
check 'a LICENSE change runs every step' true true LICENSE.txt
check 'a new top-level file runs every step' true true NOTICE
check 'a Markdown file in a source tree runs every step' true true \
  nullaway/src/main/resources/notes.md
check 'a shell script change runs the JVM steps, which include shellcheck' true false \
  scripts/nullaway-suppression-remover/run.sh
check 'a benchmark script change runs every step' true true .github/workflows/run_pr_benchmarks.sh
check 'an empty change runs every step' true true

if [[ $failures -gt 0 ]]; then
  echo "$failures ci-scope case(s) failed; the lists are in .github/actions/ci-scope/ci-scope.sh."
  exit 1
fi
echo 'All ci-scope cases passed.'
