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

# Measures real-world NullAway build overhead on pinned third-party Gradle
# projects extracted from .github/workflows/continuous-integration.yml.
# For each project, warms up both configurations (with NullAway enabled and
# with -Xep:NullAway:OFF via disable-nullaway.gradle.kts) using the exact same
# --rerun-tasks --no-build-cache flags as the timed runs, then runs alternating
# timed iterations to cancel drift.
#
# Note: --rerun-tasks times the full Gradle task graph (build overhead), not
# strictly JavaCompile in isolation, and companion NullAway checks such as
# RequireExplicitNullMarking or JSpecifyUnrecognizedAnnotationLocation remain
# enabled when configured by the project.

set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
readonly SCRIPT_DIR

NULLAWAY_REPO=""
OUTPUT_JSON=""
PROJECTS="caffeine,reactor-core,spring-framework,calcite"
RUNS=3
WORK_DIR=""
EXTRACT_SCRIPT=""
USE_SNAPSHOT_SCRIPT=""
DISABLE_NULLAWAY_SCRIPT=""

usage() {
  cat >&2 <<'EOF'
Usage: measure_third_party_overhead.sh --nullaway-repo <dir> --output <json> [options]
  --projects <csv>                  Comma-separated projects (default: caffeine,reactor-core,spring-framework,calcite)
  --runs <N>                        Timed runs per configuration (default: 3)
  --work-dir <dir>                  Scratch directory for third-party checkouts
  --extract-script <path>           Path to extract_third_party_matrix.py
  --use-snapshot-script <path>      Path to use-snapshot.gradle.kts
  --disable-nullaway-script <path>  Path to disable-nullaway.gradle.kts
EOF
}

while (( $# > 0 )); do
  case "$1" in
    --nullaway-repo)
      NULLAWAY_REPO="${2:?Missing value for --nullaway-repo}"
      shift 2
      ;;
    --output)
      OUTPUT_JSON="${2:?Missing value for --output}"
      shift 2
      ;;
    --projects)
      PROJECTS="${2:?Missing value for --projects}"
      shift 2
      ;;
    --runs)
      RUNS="${2:?Missing value for --runs}"
      shift 2
      ;;
    --work-dir)
      WORK_DIR="${2:?Missing value for --work-dir}"
      shift 2
      ;;
    --extract-script)
      EXTRACT_SCRIPT="${2:?Missing value for --extract-script}"
      shift 2
      ;;
    --use-snapshot-script)
      USE_SNAPSHOT_SCRIPT="${2:?Missing value for --use-snapshot-script}"
      shift 2
      ;;
    --disable-nullaway-script)
      DISABLE_NULLAWAY_SCRIPT="${2:?Missing value for --disable-nullaway-script}"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      usage
      exit 1
      ;;
  esac
done

if [[ -z "$NULLAWAY_REPO" || -z "$OUTPUT_JSON" ]]; then
  echo "--nullaway-repo and --output are required" >&2
  usage
  exit 1
fi

if [[ ! "$RUNS" =~ ^[1-9][0-9]*$ ]]; then
  echo "--runs must be a positive integer: $RUNS" >&2
  exit 1
fi

if [[ ! "$PROJECTS" =~ ^[A-Za-z0-9._-]+(,[A-Za-z0-9._-]+)*$ ]]; then
  echo "Invalid --projects list: $PROJECTS" >&2
  exit 1
fi

NULLAWAY_REPO="$(cd -- "$NULLAWAY_REPO" && pwd)"
EXTRACT_SCRIPT="${EXTRACT_SCRIPT:-$NULLAWAY_REPO/scripts/extract_third_party_matrix.py}"
USE_SNAPSHOT_SCRIPT="${USE_SNAPSHOT_SCRIPT:-$NULLAWAY_REPO/.github/workflows/use-snapshot.gradle.kts}"
DISABLE_NULLAWAY_SCRIPT="${DISABLE_NULLAWAY_SCRIPT:-$SCRIPT_DIR/disable-nullaway.gradle.kts}"
if [[ ! -f "$DISABLE_NULLAWAY_SCRIPT" ]]; then
  DISABLE_NULLAWAY_SCRIPT="$NULLAWAY_REPO/.github/workflows/disable-nullaway.gradle.kts"
fi

if [[ -z "$WORK_DIR" ]]; then
  WORK_DIR="$(mktemp -d)"
  CLEANUP_WORK_DIR=true
else
  mkdir -p -- "$WORK_DIR"
  CLEANUP_WORK_DIR=false
fi

# shellcheck disable=SC2329
cleanup() {
  if [[ "$CLEANUP_WORK_DIR" == "true" && -n "$WORK_DIR" ]]; then
    rm -rf -- "$WORK_DIR"
  fi
}
trap cleanup EXIT

# Return 0 only if the given directory contains a JDK reporting major version 21.
is_java21_home() {
  local java_home="$1"
  local version_line
  local version_re='version "21([^0-9]|$)'
  if [[ ! -d "$java_home" || ! -x "$java_home/bin/java" ]]; then
    return 1
  fi
  version_line="$("$java_home/bin/java" -version 2>&1 | head -n 1 || true)"
  [[ "$version_line" =~ $version_re ]]
}

# Resolve JAVA_HOME_21_X64 strictly to an actual JDK 21 installation so Gradle 8.14
# projects (such as calcite) never attempt to boot on JDK 25+.
resolve_java21_home() {
  if [[ -n "${JAVA_HOME_21_X64:-}" ]] && is_java21_home "$JAVA_HOME_21_X64"; then
    export JAVA_HOME_21_X64
    return 0
  fi
  unset JAVA_HOME_21_X64

  local candidate
  for candidate in \
    /usr/lib/jvm/temurin-21* \
    /usr/lib/jvm/java-21* \
    /usr/lib/jvm/jdk-21* \
    /usr/lib/jvm/*21* \
    /root/.sdkman/candidates/java/21* \
    /root/.gradle/jdks/*21*; do
    if is_java21_home "$candidate"; then
      export JAVA_HOME_21_X64="$candidate"
      return 0
    fi
  done

  if [[ -n "${JAVA_HOME:-}" ]] && is_java21_home "$JAVA_HOME"; then
    export JAVA_HOME_21_X64="$JAVA_HOME"
    return 0
  fi
  return 0
}
resolve_java21_home

NULLAWAY_VERSION="$(sed -n 's/^VERSION_NAME=//p' "$NULLAWAY_REPO/gradle.properties")"
if [[ -z "$NULLAWAY_VERSION" ]]; then
  echo "Could not determine VERSION_NAME from $NULLAWAY_REPO/gradle.properties" >&2
  exit 1
fi
export NULLAWAY_VERSION
NULLAWAY_COMMIT="$(git -C "$NULLAWAY_REPO" rev-parse HEAD)"

MATRIX_JSON="$WORK_DIR/matrix.json"
python3 "$EXTRACT_SCRIPT" \
  --workflow "$NULLAWAY_REPO/.github/workflows/continuous-integration.yml" \
  --projects "$PROJECTS" > "$MATRIX_JSON"

RECORDS_DIR="$WORK_DIR/records"
mkdir -p -- "$RECORDS_DIR"

# Run a single build command in checkout_dir and print elapsed wall-clock seconds.
run_timed_build() {
  local checkout_dir="$1"
  local build_cmd="$2"
  local start_s end_s elapsed_s
  local rc=0

  start_s="$(python3 -c 'import time; print(f"{time.monotonic():.6f}")')"
  (
    cd -- "$checkout_dir" && bash -c "$build_cmd" >&2
  ) || rc=$?
  if (( rc != 0 )); then
    return "$rc"
  fi
  end_s="$(python3 -c 'import time; print(f"{time.monotonic():.6f}")')"
  elapsed_s="$(python3 -c 'import sys; print(f"{float(sys.argv[2]) - float(sys.argv[1]):.6f}")' "$start_s" "$end_s")"
  printf '%s\n' "$elapsed_s"
}

write_status_record() {
  local record_file="$1"
  local project="$2"
  local url="$3"
  local branch="$4"
  local sha="$5"
  local status="$6"
  local message="$7"
  python3 - "$record_file" "$project" "$url" "$branch" "$sha" "$status" "$message" <<'PY'
import json, sys
record_file, project, url, branch, sha, status, message = sys.argv[1:8]
payload = {
    "project": project,
    "url": url,
    "branch": branch,
    "commit": sha,
    "status": status,
    "error": message,
}
with open(record_file, "w", encoding="utf-8") as fh:
    json.dump(payload, fh, indent=2)
PY
}

measure_project() {
  local idx="$1"
  local project="$2"
  local url="$3"
  local branch="$4"
  local sha="$5"
  local build_cmd="$6"
  local record_file
  record_file="$RECORDS_DIR/$(printf '%03d' "$idx")-${project}.json"

  echo "=== Measuring third-party project: $project ($sha) ===" >&2

  if [[ "$build_cmd" != *"./gradlew"* ]]; then
    echo "Skipping $project: non-Gradle build command is not supported for init-script toggle" >&2
    write_status_record "$record_file" "$project" "$url" "$branch" "$sha" "skipped" \
      "Non-Gradle build; Gradle init-script baseline toggle not supported"
    return 0
  fi

  if [[ "$build_cmd" == *JAVA_HOME_21_X64* && -z "${JAVA_HOME_21_X64:-}" ]]; then
    echo "Skipping $project: JDK 21 not found (JAVA_HOME_21_X64 unset)" >&2
    write_status_record "$record_file" "$project" "$url" "$branch" "$sha" "skipped" \
      "JDK 21 not found"
    return 0
  fi

  local checkout_dir="$WORK_DIR/checkouts/$project"
  rm -rf -- "$checkout_dir"
  mkdir -p -- "$checkout_dir"

  if ! (
    git init "$checkout_dir" >&2 \
      && git -C "$checkout_dir" fetch --depth 1 "$url" "$sha" >&2 \
      && git -C "$checkout_dir" checkout --detach FETCH_HEAD >&2
  ); then
    write_status_record "$record_file" "$project" "$url" "$branch" "$sha" "failed" \
      "Failed to fetch pinned commit $sha"
    return 1
  fi

  if ! (
    cd -- "$NULLAWAY_REPO" \
      && .github/third-party/apply-patches.sh ".github/third-party/$project" "$checkout_dir" >&2
  ); then
    write_status_record "$record_file" "$project" "$url" "$branch" "$sha" "failed" \
      "Failed to apply patches for $project"
    return 1
  fi

  if ! (
    cp -- "$USE_SNAPSHOT_SCRIPT" "$checkout_dir/use-snapshot.gradle.kts" \
      && cp -- "$DISABLE_NULLAWAY_SCRIPT" "$checkout_dir/disable-nullaway.gradle.kts"
  ); then
    write_status_record "$record_file" "$project" "$url" "$branch" "$sha" "failed" \
      "Failed to copy Gradle init scripts into $project checkout"
    return 1
  fi

  local with_cmd="${build_cmd} --rerun-tasks --no-build-cache"
  local without_cmd="${build_cmd} --init-script disable-nullaway.gradle.kts --rerun-tasks --no-build-cache"

  echo "[$project] Running warm-up build (with NullAway)..." >&2
  if ! (
    cd -- "$checkout_dir" && bash -c "$with_cmd" >&2
  ); then
    (cd -- "$checkout_dir" && ./gradlew --stop >/dev/null 2>&1 || true)
    write_status_record "$record_file" "$project" "$url" "$branch" "$sha" "failed" \
      "Warm-up build (with NullAway) failed"
    return 1
  fi

  echo "[$project] Running warm-up build (without NullAway)..." >&2
  if ! (
    cd -- "$checkout_dir" && bash -c "$without_cmd" >&2
  ); then
    (cd -- "$checkout_dir" && ./gradlew --stop >/dev/null 2>&1 || true)
    write_status_record "$record_file" "$project" "$url" "$branch" "$sha" "failed" \
      "Warm-up build (without NullAway) failed"
    return 1
  fi

  local with_times=()
  local without_times=()
  local run_idx elapsed

  for (( run_idx = 1; run_idx <= RUNS; run_idx++ )); do
    if (( run_idx % 2 == 1 )); then
      echo "[$project] Run $run_idx/$RUNS (with NullAway)..." >&2
      if ! elapsed="$(run_timed_build "$checkout_dir" "$with_cmd")"; then
        (cd -- "$checkout_dir" && ./gradlew --stop >/dev/null 2>&1 || true)
        write_status_record "$record_file" "$project" "$url" "$branch" "$sha" "failed" \
          "Timed run $run_idx with NullAway failed"
        return 1
      fi
      with_times+=("$elapsed")

      echo "[$project] Run $run_idx/$RUNS (without NullAway)..." >&2
      if ! elapsed="$(run_timed_build "$checkout_dir" "$without_cmd")"; then
        (cd -- "$checkout_dir" && ./gradlew --stop >/dev/null 2>&1 || true)
        write_status_record "$record_file" "$project" "$url" "$branch" "$sha" "failed" \
          "Timed run $run_idx without NullAway failed"
        return 1
      fi
      without_times+=("$elapsed")
    else
      echo "[$project] Run $run_idx/$RUNS (without NullAway)..." >&2
      if ! elapsed="$(run_timed_build "$checkout_dir" "$without_cmd")"; then
        (cd -- "$checkout_dir" && ./gradlew --stop >/dev/null 2>&1 || true)
        write_status_record "$record_file" "$project" "$url" "$branch" "$sha" "failed" \
          "Timed run $run_idx without NullAway failed"
        return 1
      fi
      without_times+=("$elapsed")

      echo "[$project] Run $run_idx/$RUNS (with NullAway)..." >&2
      if ! elapsed="$(run_timed_build "$checkout_dir" "$with_cmd")"; then
        (cd -- "$checkout_dir" && ./gradlew --stop >/dev/null 2>&1 || true)
        write_status_record "$record_file" "$project" "$url" "$branch" "$sha" "failed" \
          "Timed run $run_idx with NullAway failed"
        return 1
      fi
      with_times+=("$elapsed")
    fi
  done

  # Stop Gradle daemons for this project so memory is freed before the next project.
  (cd -- "$checkout_dir" && ./gradlew --stop >/dev/null 2>&1 || true)

  local with_times_csv without_times_csv
  with_times_csv="$(IFS=,; echo "${with_times[*]}")"
  without_times_csv="$(IFS=,; echo "${without_times[*]}")"

  python3 - "$record_file" "$project" "$url" "$branch" "$sha" \
    "$with_times_csv" "$without_times_csv" <<'PY' || return 1
import json, statistics, sys

(
    record_file,
    project,
    url,
    branch,
    sha,
    with_times_csv,
    without_times_csv,
) = sys.argv[1:8]

with_runs = [round(float(x), 3) for x in with_times_csv.split(",") if x]
without_runs = [round(float(x), 3) for x in without_times_csv.split(",") if x]

with_med = statistics.median(with_runs)
without_med = statistics.median(without_runs)
overhead_s = with_med - without_med
overhead_pct = (overhead_s / without_med * 100.0) if without_med > 0 else 0.0

payload = {
    "project": project,
    "url": url,
    "branch": branch,
    "commit": sha,
    "status": "ok",
    "with_nullaway_runs_s": with_runs,
    "without_nullaway_runs_s": without_runs,
    "with_nullaway_s": round(with_med, 3),
    "without_nullaway_s": round(without_med, 3),
    "overhead_s": round(overhead_s, 3),
    "overhead_pct": round(overhead_pct, 2),
}
with open(record_file, "w", encoding="utf-8") as fh:
    json.dump(payload, fh, indent=2)
PY
}

PROJECT_COUNT="$(python3 -c 'import json, sys; print(len(json.load(open(sys.argv[1], encoding="utf-8"))))' "$MATRIX_JSON")"
any_failed=0

for (( i = 0; i < PROJECT_COUNT; i++ )); do
  project="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1], encoding="utf-8"))[int(sys.argv[2])]["project"])' "$MATRIX_JSON" "$i")"
  url="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1], encoding="utf-8"))[int(sys.argv[2])]["url"])' "$MATRIX_JSON" "$i")"
  branch="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1], encoding="utf-8"))[int(sys.argv[2])]["branch"])' "$MATRIX_JSON" "$i")"
  sha="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1], encoding="utf-8"))[int(sys.argv[2])]["sha"])' "$MATRIX_JSON" "$i")"
  build_cmd="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1], encoding="utf-8"))[int(sys.argv[2])]["build"])' "$MATRIX_JSON" "$i")"

  if ! measure_project "$i" "$project" "$url" "$branch" "$sha" "$build_cmd"; then
    any_failed=1
  fi
done

mkdir -p -- "$(dirname -- "$OUTPUT_JSON")"
python3 - "$RECORDS_DIR" "$OUTPUT_JSON" "$NULLAWAY_COMMIT" "$NULLAWAY_VERSION" "$RUNS" <<'PY'
from datetime import datetime, timezone
import json
from pathlib import Path
import sys

records_dir = Path(sys.argv[1])
output_json = Path(sys.argv[2])
nullaway_commit = sys.argv[3]
nullaway_version = sys.argv[4]
runs_per_config = int(sys.argv[5])

projects = [
    json.loads(path.read_text(encoding="utf-8"))
    for path in sorted(records_dir.glob("*.json"))
]

report = {
    "schema_version": 1,
    "generated_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    "nullaway_commit": nullaway_commit,
    "nullaway_version": nullaway_version,
    "runs_per_config": runs_per_config,
    "projects": projects,
}
tmp_path = output_json.with_suffix(output_json.suffix + ".tmp")
tmp_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
tmp_path.replace(output_json)
PY

exit "$any_failed"
