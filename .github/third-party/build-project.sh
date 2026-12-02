#!/usr/bin/env bash
# Builds one pinned project with the NullAway snapshot already in Maven local.
set -euo pipefail

report_result() {
  local status=$?
  if (( status == 0 )); then
    printf -- '- **%s** passed\n' "$PROJECT" >> "$GITHUB_STEP_SUMMARY"
  else
    printf -- '- **%s** failed (exit %s)\n' "$PROJECT" "$status" >> "$GITHUB_STEP_SUMMARY"
    printf '::error title=Build %s failed::See the Build %s step in this shard for details.\n' "$PROJECT" "$PROJECT"
  fi
}
trap report_result EXIT

checkout_dir="/tmp/$PROJECT"
git init "$checkout_dir"
git -C "$checkout_dir" fetch --depth 1 "$URL" "$SHA"
git -C "$checkout_dir" checkout --detach FETCH_HEAD
bash .github/third-party/apply-patches.sh ".github/third-party/$PROJECT" "$checkout_dir"
cp .github/workflows/use-snapshot.gradle.kts "$checkout_dir"

NULLAWAY_VERSION="$(sed -n 's/^VERSION_NAME=//p' gradle.properties)"
export NULLAWAY_VERSION
cd "$checkout_dir"
bash -e -o pipefail -c "$BUILD"
