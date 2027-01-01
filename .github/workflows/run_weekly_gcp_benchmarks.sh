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

# Orchestrates weekly JMH benchmarks (with GC + JFR profiling) and real-world
# third-party NullAway build overhead measurements on the GCP benchmark VM.
#
# Modes:
#   run_weekly_gcp_benchmarks.sh            Run and fetch results (combined)
#   run_weekly_gcp_benchmarks.sh --run      Upload helpers and execute remote suite
#   run_weekly_gcp_benchmarks.sh --fetch    Copy remote results and validate expected JSON files
#   run_weekly_gcp_benchmarks.sh --cleanup  Remove the remote run directory on GCP
#   run_weekly_gcp_benchmarks.sh --remote   Execute the benchmark suite on the GCP VM

set -euo pipefail

readonly PROJECT_ID="ucr-ursa-major-sridharan-lab"
readonly ZONE="us-central1-a"
readonly USER="root"
readonly INSTANCE="nullway-jmh"
SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
readonly SCRIPT_DIR

validate_bool() {
  local name="$1"
  local value="$2"
  if [[ "$value" != "true" && "$value" != "false" ]]; then
    echo "$name must be 'true' or 'false', got: $value" >&2
    exit 1
  fi
}

validate_projects() {
  local value="$1"
  if [[ ! "$value" =~ ^[A-Za-z0-9._-]+(,[A-Za-z0-9._-]+)*$ ]]; then
    echo "Invalid PROJECTS list: $value" >&2
    exit 1
  fi
}

validate_optional_sha() {
  local value="$1"
  if [[ -n "$value" && ! "$value" =~ ^[0-9a-fA-F]{40}$ ]]; then
    echo "Invalid NULLAWAY_SHA: $value" >&2
    exit 1
  fi
}

validate_repo_slug() {
  local value="$1"
  if [[ ! "$value" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]]; then
    echo "Invalid NULLAWAY_REPO_SLUG: $value" >&2
    exit 1
  fi
}

run_remote() {
  : "${BENCHMARK_DIR:?BENCHMARK_DIR is required}"
  if [[ ! "$BENCHMARK_DIR" =~ ^/root/nullaway-weekly-[0-9]+-[0-9]+$ ]]; then
    echo "Invalid BENCHMARK_DIR: $BENCHMARK_DIR" >&2
    exit 1
  fi

  local run_jmh="${RUN_JMH:-true}"
  local run_third_party="${RUN_THIRD_PARTY:-true}"
  local projects="${PROJECTS:-caffeine,reactor-core,spring-framework,calcite}"
  local nullaway_sha="${NULLAWAY_SHA:-}"
  local nullaway_repo_slug="${NULLAWAY_REPO_SLUG:-apache/nullaway}"
  validate_bool "RUN_JMH" "$run_jmh"
  validate_bool "RUN_THIRD_PARTY" "$run_third_party"
  validate_projects "$projects"
  validate_optional_sha "$nullaway_sha"
  validate_repo_slug "$nullaway_repo_slug"

  local repo_dir="$BENCHMARK_DIR/nullaway"
  local results_dir="$BENCHMARK_DIR/results"
  local jfr_dir="$results_dir/jfr"
  mkdir -p -- "$results_dir" "$jfr_dir"

  if [[ -n "$nullaway_sha" ]]; then
    git init "$repo_dir"
    git -C "$repo_dir" remote add origin "https://github.com/${nullaway_repo_slug}.git"
    git -C "$repo_dir" fetch --depth 1 origin "$nullaway_sha"
    git -C "$repo_dir" checkout --detach FETCH_HEAD
  else
    git clone --depth 1 --branch master --single-branch "https://github.com/${nullaway_repo_slug}.git" "$repo_dir"
  fi
  git -C "$repo_dir" rev-parse HEAD > "$results_dir/nullaway_commit.txt"

  local overall_status=0

  if [[ "$run_jmh" == "true" ]]; then
    echo "=== Part A: Full-precision JMH benchmarks + GC/JFR profiling ===" >&2
    local jmh_init_script="$BENCHMARK_DIR/weekly-jmh.init.gradle"
    cat > "$jmh_init_script" <<EOF
allprojects {
    afterEvaluate {
        def jmhTask = tasks.findByName('jmh')
        if (jmhTask != null) {
            jmhTask.resultFormat.set('JSON')
            jmhTask.resultsFile.set(layout.buildDirectory.file('results/jmh/results.json'))
            def existing = jmhTask.profilers.getOrElse([])
            if (!existing.any { it == 'gc' || it.startsWith('gc:') }) {
                jmhTask.profilers.add('gc')
            }
            if (!existing.any { it == 'jfr' || it.startsWith('jfr:') }) {
                jmhTask.profilers.add('jfr:dir=${jfr_dir}')
            }
        }
    }
}
EOF
    if (
      cd -- "$repo_dir" \
        && ./gradlew :jmh:jmh --no-daemon -PjmhProfile=full --init-script "$jmh_init_script"
    ); then
      if [[ -f "$repo_dir/jmh/build/results/jmh/results.json" ]]; then
        cp -- "$repo_dir/jmh/build/results/jmh/results.json" "$results_dir/jmh_results.json"
      fi
      if [[ -f "$repo_dir/jmh/build/results/jmh/results.txt" ]]; then
        cp -- "$repo_dir/jmh/build/results/jmh/results.txt" "$results_dir/jmh_results.txt"
      fi
      if [[ -f "$repo_dir/jmh/build/results/jmh/human.txt" ]]; then
        cp -- "$repo_dir/jmh/build/results/jmh/human.txt" "$results_dir/jmh_human.txt"
      fi
      find "$repo_dir/jmh/build/results/jmh" -type f -name '*.jfr' -exec cp -- {} "$jfr_dir/" \; 2>/dev/null || true
    else
      echo "Part A (JMH benchmarks) failed" >&2
      overall_status=1
    fi
  fi

  if [[ "$run_third_party" == "true" ]]; then
    echo "=== Part B: Third-party real-world NullAway build overhead ===" >&2
    if (
      cd -- "$repo_dir" \
        && ORG_GRADLE_PROJECT_RELEASE_SIGNING_ENABLED=false ./gradlew publishToMavenLocal --no-daemon
    ); then
      if ! bash "$BENCHMARK_DIR/measure_third_party_overhead.sh" \
        --nullaway-repo "$repo_dir" \
        --output "$results_dir/third_party_overhead.json" \
        --projects "$projects" \
        --work-dir "$BENCHMARK_DIR/third-party-work" \
        --extract-script "$BENCHMARK_DIR/extract_third_party_matrix.py" \
        --use-snapshot-script "$BENCHMARK_DIR/use-snapshot.gradle.kts" \
        --disable-nullaway-script "$BENCHMARK_DIR/disable-nullaway.gradle.kts"; then
        echo "Part B (third-party overhead) completed with project failures" >&2
        overall_status=1
      fi
    else
      echo "Part B failed: publishToMavenLocal failed" >&2
      overall_status=1
    fi
  fi

  return "$overall_status"
}

run_on_gcp() {
  local remote_dir="$1"
  local run_jmh="$2"
  local run_third_party="$3"
  local projects="$4"
  local nullaway_sha="$5"
  local nullaway_repo_slug="$6"
  local repo_root
  repo_root="$(cd -- "$SCRIPT_DIR/../.." && pwd)"

  bash "$SCRIPT_DIR/gcloud_ssh.sh" "mkdir -p -- '$remote_dir'"

  gcloud compute scp \
    "$SCRIPT_DIR/run_weekly_gcp_benchmarks.sh" \
    "$SCRIPT_DIR/measure_third_party_overhead.sh" \
    "$SCRIPT_DIR/disable-nullaway.gradle.kts" \
    "$SCRIPT_DIR/use-snapshot.gradle.kts" \
    "$repo_root/scripts/extract_third_party_matrix.py" \
    "$USER@$INSTANCE:$remote_dir/" \
    --project="$PROJECT_ID" \
    --zone="$ZONE"

  bash "$SCRIPT_DIR/gcloud_ssh.sh" \
    "export BENCHMARK_DIR='$remote_dir' RUN_JMH='$run_jmh' RUN_THIRD_PARTY='$run_third_party' PROJECTS='$projects' NULLAWAY_SHA='$nullaway_sha' NULLAWAY_REPO_SLUG='$nullaway_repo_slug' && bash '$remote_dir/run_weekly_gcp_benchmarks.sh' --remote"
}

fetch_results_from_gcp() {
  local remote_dir="$1"
  local run_jmh="$2"
  local run_third_party="$3"
  local copy_status=0
  local missing_expected=0

  rm -rf -- ./weekly-results
  mkdir -p -- ./weekly-results
  gcloud compute scp \
    --recurse \
    "$USER@$INSTANCE:$remote_dir/results/." \
    ./weekly-results/ \
    --project="$PROJECT_ID" \
    --zone="$ZONE" || copy_status=$?

  if (( copy_status != 0 )); then
    echo "Failed to copy benchmark results from GCP VM (exit code $copy_status)" >&2
  fi

  if [[ "$run_jmh" == "true" && ! -s ./weekly-results/jmh_results.json ]]; then
    echo "Expected non-empty ./weekly-results/jmh_results.json when RUN_JMH=true" >&2
    missing_expected=1
  fi
  if [[ "$run_third_party" == "true" && ! -s ./weekly-results/third_party_overhead.json ]]; then
    echo "Expected non-empty ./weekly-results/third_party_overhead.json when RUN_THIRD_PARTY=true" >&2
    missing_expected=1
  fi

  if (( copy_status != 0 )); then
    return "$copy_status"
  fi
  return "$missing_expected"
}

if [[ "${1:-}" == "--remote" ]]; then
  if (( $# != 1 )); then
    echo "Usage: $0 [--run|--fetch|--cleanup|--remote]" >&2
    exit 1
  fi
  run_remote
  exit 0
fi

: "${GITHUB_RUN_ID:?GITHUB_RUN_ID is required}"
: "${GITHUB_RUN_ATTEMPT:?GITHUB_RUN_ATTEMPT is required}"

if [[ ! "$GITHUB_RUN_ID" =~ ^[0-9]+$ || ! "$GITHUB_RUN_ATTEMPT" =~ ^[0-9]+$ ]]; then
  echo "GitHub run ID and attempt must be numeric" >&2
  exit 1
fi

readonly REMOTE_DIR="/root/nullaway-weekly-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}"

if [[ "${1:-}" == "--cleanup" ]]; then
  if (( $# != 1 )); then
    echo "Usage: $0 [--run|--fetch|--cleanup|--remote]" >&2
    exit 1
  fi
  bash "$SCRIPT_DIR/gcloud_ssh.sh" "rm -rf -- '$REMOTE_DIR'"
  exit 0
fi

RUN_JMH="${RUN_JMH:-true}"
RUN_THIRD_PARTY="${RUN_THIRD_PARTY:-true}"
PROJECTS="${PROJECTS:-caffeine,reactor-core,spring-framework,calcite}"
NULLAWAY_SHA="${NULLAWAY_SHA:-${GITHUB_SHA:-}}"
NULLAWAY_REPO_SLUG="${NULLAWAY_REPO_SLUG:-${GITHUB_REPOSITORY:-apache/nullaway}}"
validate_bool "RUN_JMH" "$RUN_JMH"
validate_bool "RUN_THIRD_PARTY" "$RUN_THIRD_PARTY"
validate_projects "$PROJECTS"
validate_optional_sha "$NULLAWAY_SHA"
validate_repo_slug "$NULLAWAY_REPO_SLUG"

case "${1:-}" in
  --run)
    if (( $# != 1 )); then
      echo "Usage: $0 [--run|--fetch|--cleanup|--remote]" >&2
      exit 1
    fi
    run_on_gcp "$REMOTE_DIR" "$RUN_JMH" "$RUN_THIRD_PARTY" "$PROJECTS" "$NULLAWAY_SHA" "$NULLAWAY_REPO_SLUG"
    ;;
  --fetch)
    if (( $# != 1 )); then
      echo "Usage: $0 [--run|--fetch|--cleanup|--remote]" >&2
      exit 1
    fi
    fetch_results_from_gcp "$REMOTE_DIR" "$RUN_JMH" "$RUN_THIRD_PARTY"
    ;;
  "")
    remote_status=0
    fetch_status=0
    run_on_gcp "$REMOTE_DIR" "$RUN_JMH" "$RUN_THIRD_PARTY" "$PROJECTS" "$NULLAWAY_SHA" "$NULLAWAY_REPO_SLUG" \
      || remote_status=$?
    fetch_results_from_gcp "$REMOTE_DIR" "$RUN_JMH" "$RUN_THIRD_PARTY" \
      || fetch_status=$?
    if (( remote_status != 0 )); then
      exit "$remote_status"
    fi
    exit "$fetch_status"
    ;;
  *)
    echo "Usage: $0 [--run|--fetch|--cleanup|--remote]" >&2
    exit 1
    ;;
esac
