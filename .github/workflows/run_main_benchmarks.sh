#!/bin/bash

# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#      https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

set -euxo pipefail

: "${BENCHMARK_DIR:?BENCHMARK_DIR is required}"

JMH_PROFILE="${JMH_PROFILE:-pr}"
JMH_FORKS="${JMH_FORKS:-}"
BASE_REPO_NAME="${BASE_REPO_NAME:-apache/nullaway}"

verify_json_output() {
  local output_json="$1"
  python3 -c '
import json, pathlib, sys
path = pathlib.Path(sys.argv[1])
if not path.is_file():
    raise SystemExit(f"Expected JMH JSON output file at {path}, but it does not exist")
data = json.loads(path.read_text(encoding="utf-8"))
if not isinstance(data, list) or len(data) == 0:
    raise SystemExit(f"Expected non-empty JMH JSON array in {path}, got {type(data).__name__} of length {len(data) if isinstance(data, list) else 0}")
' "$output_json"
}

prepare_checkout() {
  cd -- "$BENCHMARK_DIR"
  mkdir -p -- main
  cd -- main
  git clone --no-checkout "https://github.com/$BASE_REPO_NAME.git" nullaway

  local target_sha=""
  if [[ -n "${PR_BASE_SHA:-}" ]]; then
    if ! git -C nullaway cat-file -e "${PR_BASE_SHA}^{commit}" 2>/dev/null; then
      git -C nullaway fetch --no-tags origin "$PR_BASE_SHA"
    fi
    if [[ -n "${PR_HEAD_SHA:-}" ]]; then
      if [[ ! -d "$BENCHMARK_DIR/pr/nullaway" ]]; then
        echo "PR checkout at $BENCHMARK_DIR/pr/nullaway is required before preparing base checkout" >&2
        exit 1
      fi
      git -C nullaway fetch --no-tags "$BENCHMARK_DIR/pr/nullaway" "$PR_HEAD_SHA"
      target_sha=$(git -C nullaway merge-base "$PR_BASE_SHA" "$PR_HEAD_SHA")
      if [[ -z "$target_sha" ]]; then
        echo "Failed to compute merge-base between $PR_BASE_SHA and $PR_HEAD_SHA" >&2
        exit 1
      fi
    else
      target_sha="$PR_BASE_SHA"
    fi
    git -C nullaway checkout --detach "$target_sha"
  else
    git -C nullaway checkout HEAD
    target_sha=$(git -C nullaway rev-parse HEAD)
  fi

  # If the base commit predates the updated JMH harness, overlay the PR's jmh/ directory
  # so both checkouts benchmark with the identical harness, flags, and JSON output format.
  if ! grep -q 'jmhResultsFile' "$BENCHMARK_DIR/main/nullaway/jmh/build.gradle"; then
    if [[ ! -d "$BENCHMARK_DIR/pr/nullaway/jmh" ]]; then
      echo "Base commit $target_sha lacks updated JMH harness and PR jmh/ directory is missing" >&2
      exit 1
    fi
    echo "Base commit $target_sha predates the updated JMH harness; overlaying PR's jmh/ directory so both sides use the identical harness." >&2
    rm -rf -- "$BENCHMARK_DIR/main/nullaway/jmh"
    cp -a -- "$BENCHMARK_DIR/pr/nullaway/jmh" "$BENCHMARK_DIR/main/nullaway/jmh"
    rm -rf -- "$BENCHMARK_DIR/main/nullaway/jmh/build"
  fi

  printf '%s\n' "$target_sha" > "$BENCHMARK_DIR/resolved_base_sha.txt"
  cd -- nullaway

  ./gradlew :jmh:jmhJar --no-daemon
}

run_benchmark() {
  local include_regex="${1:?Benchmark include regex is required}"
  local output_json="${2:?Output JSON path is required}"
  local jmh_params="${3:-}"

  local gradle_args=(
    :jmh:jmh
    --no-daemon
    "-PjmhProfile=$JMH_PROFILE"
    "-PjmhIncludes=$include_regex"
    "-PjmhResultsFile=$output_json"
  )
  if [[ -n "$JMH_FORKS" ]]; then
    gradle_args+=("-PjmhForks=$JMH_FORKS")
  fi
  if [[ -n "$jmh_params" ]]; then
    gradle_args+=("-PjmhParams=$jmh_params")
  fi

  cd -- "$BENCHMARK_DIR/main/nullaway"
  ./gradlew "${gradle_args[@]}"
  verify_json_output "$output_json"
}

case "${1:-}" in
  --prepare)
    prepare_checkout
    ;;
  --run)
    shift
    run_benchmark "$@"
    ;;
  "")
    prepare_checkout
    cd -- "$BENCHMARK_DIR/main/nullaway"
    ./gradlew :jmh:jmh --no-daemon "-PjmhProfile=$JMH_PROFILE"
    ;;
  *)
    echo "Usage: $0 [--prepare | --run <include_regex> <output_json> [jmh_params]]" >&2
    exit 1
    ;;
esac
