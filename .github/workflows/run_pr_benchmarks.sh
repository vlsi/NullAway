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
  : "${PR_HEAD_SHA:?PR_HEAD_SHA is required}"
  : "${REPO_NAME:?REPO_NAME is required}"

  cd -- "$BENCHMARK_DIR"
  mkdir -p -- pr
  cd -- pr
  git clone --no-checkout "https://github.com/$REPO_NAME.git" nullaway
  git -C nullaway checkout --detach "$PR_HEAD_SHA"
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

  cd -- "$BENCHMARK_DIR/pr/nullaway"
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
    cd -- "$BENCHMARK_DIR/pr/nullaway"
    ./gradlew :jmh:jmh --no-daemon "-PjmhProfile=$JMH_PROFILE"
    ;;
  *)
    echo "Usage: $0 [--prepare | --run <include_regex> <output_json> [jmh_params]]" >&2
    exit 1
    ;;
esac
