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

# This script orchestrates fork-interleaved JMH benchmark runs for a PR and its
# merge-base on Google Cloud Compute Engine (GCCE), including a
# javac + Error Prone (NullAway OFF) baseline.

set -euo pipefail

readonly PROJECT_ID="ucr-ursa-major-sridharan-lab"
readonly ZONE="us-central1-a"
readonly USER="root"
readonly INSTANCE="nullway-jmh"
SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
readonly SCRIPT_DIR
REPO_ROOT="$(cd -- "$SCRIPT_DIR/../.." && pwd)"
readonly REPO_ROOT

: "${GITHUB_RUN_ID:?GITHUB_RUN_ID is required}"
: "${GITHUB_RUN_ATTEMPT:?GITHUB_RUN_ATTEMPT is required}"

if [[ ! "$GITHUB_RUN_ID" =~ ^[0-9]+$ || ! "$GITHUB_RUN_ATTEMPT" =~ ^[0-9]+$ ]]; then
  echo "GitHub run ID and attempt must be numeric" >&2
  exit 1
fi

readonly REMOTE_DIR="/root/nullaway-jmh-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}"

if [[ "${1:-}" == "--cleanup" ]]; then
  bash "$SCRIPT_DIR/gcloud_ssh.sh" "rm -rf -- '$REMOTE_DIR'"
  exit
elif (( $# != 0 )); then
  echo "Usage: $0 [--cleanup]" >&2
  exit 1
fi

: "${PR_HEAD_SHA:?PR_HEAD_SHA is required}"
: "${PR_BASE_SHA:?PR_BASE_SHA is required}"
: "${REPO_FULL_NAME:?REPO_FULL_NAME is required}"

BASE_REPO_NAME="${BASE_REPO_NAME:-apache/nullaway}"
JMH_PROFILE="${JMH_PROFILE:-pr}"

if [[ ! "$PR_HEAD_SHA" =~ ^[0-9a-fA-F]{40}$ ]]; then
  echo "Invalid pull request head SHA: $PR_HEAD_SHA" >&2
  exit 1
fi
if [[ ! "$PR_BASE_SHA" =~ ^[0-9a-fA-F]{40}$ ]]; then
  echo "Invalid pull request base SHA: $PR_BASE_SHA" >&2
  exit 1
fi
if [[ ! "$REPO_FULL_NAME" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]]; then
  echo "Invalid head repository name: $REPO_FULL_NAME" >&2
  exit 1
fi
if [[ ! "$BASE_REPO_NAME" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]]; then
  echo "Invalid base repository name: $BASE_REPO_NAME" >&2
  exit 1
fi

case "$JMH_PROFILE" in
  pr)
    readonly ROUNDS=3
    ;;
  full)
    readonly ROUNDS=5
    ;;
  smoke)
    readonly ROUNDS=1
    ;;
  coldstart)
    readonly ROUNDS=10
    ;;
  *)
    echo "Invalid JMH profile: $JMH_PROFILE" >&2
    exit 1
    ;;
esac

bash "$SCRIPT_DIR/gcloud_ssh.sh" "mkdir -p -- '$REMOTE_DIR/results'"

# Copy benchmark helper scripts onto GCCE
gcloud compute scp \
  "$SCRIPT_DIR/run_pr_benchmarks.sh" \
  "$SCRIPT_DIR/run_main_benchmarks.sh" \
  "$USER@$INSTANCE:$REMOTE_DIR/" \
  --project="$PROJECT_ID" \
  --zone="$ZONE"

# Prepare both checkouts once (clone, checkout, optional harness overlay, build jmhJar) before timing begins
bash "$SCRIPT_DIR/gcloud_ssh.sh" \
  "export BENCHMARK_DIR='$REMOTE_DIR' PR_HEAD_SHA='$PR_HEAD_SHA' PR_BASE_SHA='$PR_BASE_SHA' REPO_NAME='$REPO_FULL_NAME' BASE_REPO_NAME='$BASE_REPO_NAME' JMH_PROFILE='$JMH_PROFILE' && bash '$REMOTE_DIR/run_pr_benchmarks.sh' --prepare && bash '$REMOTE_DIR/run_main_benchmarks.sh' --prepare"

# Discover benchmark classes present in base and PR checkouts (using command substitution so SSH errors fail immediately)
if [[ "$JMH_PROFILE" == "coldstart" ]]; then
  find_bench_filter="-name 'ColdStartBenchmark.java'"
else
  find_bench_filter="-name '*Benchmark.java' ! -name 'ColdStartBenchmark.java'"
fi
base_bench_out=$(
  bash "$SCRIPT_DIR/gcloud_ssh.sh" \
    "set -o pipefail; find '$REMOTE_DIR/main/nullaway/jmh/src/jmh/java' $find_bench_filter -exec basename {} .java \; | sort -u"
)
pr_bench_out=$(
  bash "$SCRIPT_DIR/gcloud_ssh.sh" \
    "set -o pipefail; find '$REMOTE_DIR/pr/nullaway/jmh/src/jmh/java' $find_bench_filter -exec basename {} .java \; | sort -u"
)

BASE_BENCHMARKS=()
if [[ -n "$base_bench_out" ]]; then
  mapfile -t BASE_BENCHMARKS <<< "$base_bench_out"
fi
PR_BENCHMARKS=()
if [[ -n "$pr_bench_out" ]]; then
  mapfile -t PR_BENCHMARKS <<< "$pr_bench_out"
fi

if (( ${#BASE_BENCHMARKS[@]} == 0 || ${#PR_BENCHMARKS[@]} == 0 )); then
  echo "Expected non-empty benchmark lists in both base (${#BASE_BENCHMARKS[@]}) and PR (${#PR_BENCHMARKS[@]})" >&2
  exit 1
fi

all_bench_out=$(printf '%s\n' "${BASE_BENCHMARKS[@]}" "${PR_BENCHMARKS[@]}" | awk 'NF' | sort -u)
mapfile -t ALL_BENCHMARKS <<< "$all_bench_out"

contains_item() {
  local needle="$1"
  shift
  local item
  for item in "$@"; do
    if [[ "$item" == "$needle" ]]; then
      return 0
    fi
  done
  return 1
}

# Interleave 1 fork per round (base -> PR -> NullAway-OFF baseline) to cancel temporal VM drift across forks
for bench in "${ALL_BENCHMARKS[@]}"; do
  if [[ ! "$bench" =~ ^[A-Za-z0-9_]+$ ]]; then
    echo "Unexpected benchmark class name: $bench" >&2
    exit 1
  fi
  include_regex=".*\\.${bench}\\..*"

  has_base=0
  has_pr=0
  if contains_item "$bench" "${BASE_BENCHMARKS[@]}"; then
    has_base=1
  fi
  if contains_item "$bench" "${PR_BENCHMARKS[@]}"; then
    has_pr=1
  fi

  for (( round = 1; round <= ROUNDS; round++ )); do
    if (( has_base == 1 )); then
      echo "=== Running $bench round $round/$ROUNDS (base, nullAwayEnabled=true) ==="
      bash "$SCRIPT_DIR/gcloud_ssh.sh" \
        "export BENCHMARK_DIR='$REMOTE_DIR' JMH_PROFILE='$JMH_PROFILE' JMH_FORKS=1 && bash '$REMOTE_DIR/run_main_benchmarks.sh' --run '$include_regex' '$REMOTE_DIR/results/base_${bench}_r${round}.json' 'nullAwayEnabled=true'"
    fi

    if (( has_pr == 1 )); then
      echo "=== Running $bench round $round/$ROUNDS (pr, nullAwayEnabled=true) ==="
      bash "$SCRIPT_DIR/gcloud_ssh.sh" \
        "export BENCHMARK_DIR='$REMOTE_DIR' JMH_PROFILE='$JMH_PROFILE' JMH_FORKS=1 && bash '$REMOTE_DIR/run_pr_benchmarks.sh' --run '$include_regex' '$REMOTE_DIR/results/pr_${bench}_r${round}.json' 'nullAwayEnabled=true'"
    fi

    if (( has_base == 1 )); then
      echo "=== Running $bench round $round/$ROUNDS (base NullAway-OFF baseline) ==="
      bash "$SCRIPT_DIR/gcloud_ssh.sh" \
        "export BENCHMARK_DIR='$REMOTE_DIR' JMH_PROFILE='$JMH_PROFILE' JMH_FORKS=1 && bash '$REMOTE_DIR/run_main_benchmarks.sh' --run '$include_regex' '$REMOTE_DIR/results/javac_${bench}_r${round}.json' 'nullAwayEnabled=false'"
    elif (( has_pr == 1 )); then
      echo "=== Running $bench round $round/$ROUNDS (pr NullAway-OFF baseline) ==="
      bash "$SCRIPT_DIR/gcloud_ssh.sh" \
        "export BENCHMARK_DIR='$REMOTE_DIR' JMH_PROFILE='$JMH_PROFILE' JMH_FORKS=1 && bash '$REMOTE_DIR/run_pr_benchmarks.sh' --run '$include_regex' '$REMOTE_DIR/results/javac_${bench}_r${round}.json' 'nullAwayEnabled=false'"
    fi
  done
done

# Copy per-round JSON files and resolved base SHA back to the GitHub runner
rm -rf ./jmh_results
gcloud compute scp --recurse \
  "$USER@$INSTANCE:$REMOTE_DIR/results" \
  ./jmh_results \
  --project="$PROJECT_ID" \
  --zone="$ZONE"

gcloud compute scp \
  "$USER@$INSTANCE:$REMOTE_DIR/resolved_base_sha.txt" \
  ./ \
  --project="$PROJECT_ID" \
  --zone="$ZONE"

# Merge per-round 1-fork JSON files into combined multi-fork base, PR, and baseline JSON files
shopt -s nullglob
base_files=(./jmh_results/base_*.json)
pr_files=(./jmh_results/pr_*.json)
javac_files=(./jmh_results/javac_*.json)
shopt -u nullglob

if (( ${#base_files[@]} == 0 || ${#pr_files[@]} == 0 || ${#javac_files[@]} == 0 )); then
  echo "Missing expected per-round JMH JSON files (base=${#base_files[@]}, pr=${#pr_files[@]}, baseline=${#javac_files[@]})" >&2
  exit 1
fi

python3 "$REPO_ROOT/scripts/compare_jmh.py" --merge-output ./base_results.json --merge-inputs "${base_files[@]}"
python3 "$REPO_ROOT/scripts/compare_jmh.py" --merge-output ./pr_results.json --merge-inputs "${pr_files[@]}"
python3 "$REPO_ROOT/scripts/compare_jmh.py" --merge-output ./javac_baseline.json --merge-inputs "${javac_files[@]}"
