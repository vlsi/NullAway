#!/usr/bin/env bash
# Decides which CI steps a pull request or a merge queue entry can affect.
#
# The jobs of continuous-integration.yml call this through the ci-scope action and skip their steps
# when an output is false. The jobs still run, so the CI gate sees every one of them succeed.
#
# A change skips a group of steps only when every path it touches is on that group's list below.
# Any other path, including one added to the repository later, runs every step. So a list entry has
# to be a path that nothing in the group reads; when unsure, leave it out.
set -euo pipefail

# Paths that no JVM job reads: no Gradle build, no Error Prone snapshot test, and no third-party
# build. A change made only of these skips the steps of all three.
no_jvm_patterns=(
  AGENTS.md
  CHANGELOG.md
  CLAUDE.md
  CODE_OF_CONDUCT.md
  CONTRIBUTING.md
  README.md
  RELEASING.md
  .asf.yaml
  .coderabbit.yaml
  renovate.json
  '.idea/*'
  .github/PULL_REQUEST_TEMPLATE.md
  '.github/ISSUE_TEMPLATE/*'
  .github/third-party/README.md
  .github/workflows/jmh-benchmark.yml
  .github/workflows/publish-release.yml
  .github/workflows/renovate-automerge.yml
  .github/workflows/renovate-config-lint.yml
  .github/workflows/zizmor.yml
  'scripts/nullaway-suppression-remover/*'
)

# Paths that a JVM job reads even when they match no_jvm_patterns. The Linux build job runs the
# Gradle shellcheck task, which checks every shell script in the repository.
jvm_reads_patterns=(
  '*.sh'
)

# Paths that the third-party builds do not read, in addition to the ones above. Those builds
# compile other projects against the artifacts publishToMavenLocal installs, so test sources and
# modules that no published artifact contains cannot change their result.
no_third_party_patterns=(
  "${no_jvm_patterns[@]}"
  '*/src/test/*'
  'code-coverage-report/*'
  'guava-recent-unit-tests/*'
  'jdk-recent-unit-tests/*'
  'jmh/*'
  'sample/*'
  'sample-app/*'
  'sample-library-model/*'
  'test-java-lib/*'
  'test-java-lib-lombok/*'
  'test-java-module/*'
  'test-library-models/*'
)

# Returns 0 when the path in $1 matches one of the glob patterns that follow it.
matches_any() {
  local path=$1 pattern
  shift
  for pattern in "$@"; do
    # The pattern is unquoted on purpose: it is a glob, and * also matches a slash.
    # shellcheck disable=SC2053
    [[ $path == $pattern ]] && return 0
  done
  return 1
}

# Reads the changed paths, NUL-separated as git diff -z prints them, from the file named by $1, and
# prints the outputs jvm=true|false and third_party=true|false, one per line. The path that decided
# each output goes to stderr. An empty list runs everything, because a change always touches a path
# and an empty diff means the diff went wrong.
classify() {
  local paths_file=$1 path count=0 jvm=false third_party=false jvm_reason='' third_party_reason=''
  while IFS= read -r -d '' path; do
    count=$((count + 1))
    if [[ $jvm == false ]]; then
      if matches_any "$path" "${jvm_reads_patterns[@]}"; then
        jvm=true jvm_reason="$path is on jvm_reads_patterns"
      elif ! matches_any "$path" "${no_jvm_patterns[@]}"; then
        jvm=true jvm_reason="$path is not on no_jvm_patterns"
      fi
    fi
    if [[ $third_party == false ]] && ! matches_any "$path" "${no_third_party_patterns[@]}"; then
      third_party=true third_party_reason="$path is not on no_third_party_patterns"
    fi
  done < "$paths_file"
  if [[ $count -eq 0 ]]; then
    jvm=true jvm_reason='the change lists no paths'
    third_party=true third_party_reason=$jvm_reason
  fi
  if [[ $jvm == true ]]; then
    echo "JVM steps run: $jvm_reason." >&2
  else
    echo "JVM steps skipped: all $count changed paths are on no_jvm_patterns." >&2
  fi
  if [[ $third_party == true ]]; then
    echo "Third-party build steps run: $third_party_reason." >&2
  else
    echo "Third-party build steps skipped: all $count changed paths are on no_third_party_patterns." >&2
  fi
  printf 'jvm=%s\nthird_party=%s\n' "$jvm" "$third_party"
}

# Writes the outputs for the current event to $GITHUB_OUTPUT.
main() {
  local paths_file="${RUNNER_TEMP:-/tmp}/ci-scope-paths"
  local outputs
  case "$EVENT_NAME" in
    pull_request | merge_group) ;;
    *)
      echo "Every step runs on a $EVENT_NAME event; only pull_request and merge_group skip steps." >&2
      printf 'jvm=true\nthird_party=true\n' >> "$GITHUB_OUTPUT"
      return
      ;;
  esac
  # HEAD is the commit actions/checkout checked out: the merge of the pull request into its base,
  # or the merge queue entry. Comparing its tree with the base commit lists what the change
  # touches. --no-renames lists both sides of a rename, so moving a file out of a source tree counts.
  if ! git fetch --quiet --no-tags --depth=1 origin "$BASE_SHA" \
    || ! git diff --name-only --no-renames -z "$BASE_SHA" HEAD > "$paths_file"; then
    echo "::warning title=ci-scope::Could not diff $BASE_SHA against HEAD, so every step runs."
    printf 'jvm=true\nthird_party=true\n' >> "$GITHUB_OUTPUT"
    return
  fi
  outputs=$(classify "$paths_file")
  printf '%s\n' "$outputs" >> "$GITHUB_OUTPUT"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
  main
fi
