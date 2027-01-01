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

set -euo pipefail

# This script retrieves the head/base repository and commit details of a GitHub pull request

# Assign command line arguments to variables
# GH_TOKEN is the GitHub authentication token
# PR_NUMBER is the number of the pull request
# REPO_NAME is the name of the repository
# EXPECTED_SHA (optional) verifies the fetched PR head SHA before running untrusted fork code
GH_TOKEN="${1:?GitHub token is required}"
PR_NUMBER="${2:?Pull request number is required}"
REPO_NAME="${3:?Repository name is required}"
EXPECTED_SHA="${4:-}"

if [[ ! "$PR_NUMBER" =~ ^[0-9]+$ ]]; then
  echo "Invalid pull request number: $PR_NUMBER" >&2
  exit 1
fi
if [[ ! "$REPO_NAME" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]]; then
  echo "Invalid repository name: $REPO_NAME" >&2
  exit 1
fi
if [[ -n "$EXPECTED_SHA" && ! "$EXPECTED_SHA" =~ ^[0-9a-fA-F]{40}$ ]]; then
  echo "Invalid expected SHA: $EXPECTED_SHA" >&2
  exit 1
fi

PR_DETAILS=$(curl --fail-with-body --silent --show-error \
  -H "Authorization: token $GH_TOKEN" \
  "https://api.github.com/repos/$REPO_NAME/pulls/$PR_NUMBER")

REPO_FULL_NAME=$(jq -er '.head.repo.full_name | select(type == "string" and length > 0)' <<< "$PR_DETAILS")
PR_HEAD_SHA=$(jq -er '.head.sha | select(type == "string" and length > 0)' <<< "$PR_DETAILS")
PR_BASE_SHA=$(jq -er '.base.sha | select(type == "string" and length > 0)' <<< "$PR_DETAILS")

if [[ ! "$REPO_FULL_NAME" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]]; then
  echo "Invalid head repository name: $REPO_FULL_NAME" >&2
  exit 1
fi
if [[ ! "$PR_HEAD_SHA" =~ ^[0-9a-fA-F]{40}$ ]]; then
  echo "Invalid pull request head SHA: $PR_HEAD_SHA" >&2
  exit 1
fi
if [[ ! "$PR_BASE_SHA" =~ ^[0-9a-fA-F]{40}$ ]]; then
  echo "Invalid pull request base SHA: $PR_BASE_SHA" >&2
  exit 1
fi
if [[ -n "$EXPECTED_SHA" && "${PR_HEAD_SHA,,}" != "${EXPECTED_SHA,,}" ]]; then
  echo "PR head SHA mismatch: expected $EXPECTED_SHA, got $PR_HEAD_SHA" >&2
  exit 1
fi

# Export vars to GITHUB_ENV so they can be used by later scripts
{
  echo "PR_NUMBER=$PR_NUMBER"
  echo "REPO_FULL_NAME=$REPO_FULL_NAME"
  echo "PR_HEAD_SHA=$PR_HEAD_SHA"
  echo "PR_BASE_SHA=$PR_BASE_SHA"
} >> "$GITHUB_ENV"
