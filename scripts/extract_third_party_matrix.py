#!/usr/bin/env python3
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

"""Extract pinned third-party project matrix entries from continuous-integration.yml.

Uses only the Python standard library so it can run on minimal CI and GCP VM
environments without extra dependencies.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import sys

REQUIRED_FIELDS = ("project", "url", "branch", "sha", "build")
PROJECT_NAME_RE = re.compile(r"^[A-Za-z0-9._-]+$")
SHA_RE = re.compile(r"^[0-9a-fA-F]{40}$")
GRADLE_CMD_RE = re.compile(r"(?:^|\s)\./gradlew(?:\s|$)")
BLOCK_SCALAR_RE = re.compile(r"^[|>][0-9+-]*$")


def _strip_unquoted_comment(value: str) -> str:
    """Strip a trailing YAML inline comment (' #...') outside quotes."""
    in_single = False
    in_double = False
    escaped = False
    for idx, ch in enumerate(value):
        if escaped:
            escaped = False
            continue
        if in_double and ch == "\\":
            escaped = True
            continue
        if not in_double and ch == "'":
            in_single = not in_single
            continue
        if not in_single and ch == '"':
            in_double = not in_double
            continue
        if not in_single and not in_double and ch == "#":
            if idx == 0 or value[idx - 1].isspace():
                return value[:idx].rstrip()
    return value


def _strip_yaml_scalar(raw: str) -> str:
    """Strip trailing unquoted comments and matching quotes from a YAML scalar."""
    value = _strip_unquoted_comment(raw.strip()).strip()
    if BLOCK_SCALAR_RE.match(value):
        raise ValueError(f"Unsupported YAML block scalar indicator in matrix value: {raw.strip()!r}")
    if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
        inner = value[1:-1]
        if value[0] == "'":
            return inner.replace("''", "'")
        return inner.replace('\\"', '"').replace("\\\\", "\\")
    return value


def _indent_of(line: str) -> int:
    """Return the number of leading spaces in a YAML line."""
    return len(line) - len(line.lstrip(" "))


def _parse_key_value(fragment: str) -> tuple[str, str]:
    """Split a single 'key: value' YAML mapping fragment."""
    if ":" not in fragment:
        raise ValueError(f"Expected 'key: value' entry in matrix, got: {fragment!r}")
    key, value = fragment.split(":", 1)
    key = key.strip()
    if not key:
        raise ValueError(f"Empty key in matrix entry: {fragment!r}")
    return key, _strip_yaml_scalar(value)


def _validate_entry(entry: dict[str, str]) -> dict[str, str]:
    """Validate that a parsed third-party matrix entry has all required fields."""
    missing = [field for field in REQUIRED_FIELDS if not entry.get(field)]
    if missing:
        name = entry.get("project", "<unknown>")
        raise ValueError(
            f"Third-party matrix entry {name!r} is missing required fields: {', '.join(missing)}"
        )
    if not PROJECT_NAME_RE.match(entry["project"]):
        raise ValueError(f"Invalid third-party project name: {entry['project']!r}")
    if not SHA_RE.match(entry["sha"]):
        raise ValueError(
            f"Invalid commit SHA for {entry['project']!r}: {entry['sha']!r}"
        )
    return entry


def parse_third_party_matrix_text(text: str) -> list[dict[str, str]]:
    """Parse the compile-other-projects strategy.matrix.include list from workflow YAML."""
    lines = text.splitlines()

    # Locate the compile-other-projects job block.
    job_idx: int | None = None
    job_indent = -1
    for idx, line in enumerate(lines):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if stripped == "compile-other-projects:":
            job_idx = idx
            job_indent = _indent_of(line)
            break

    if job_idx is None:
        raise ValueError("Could not find 'compile-other-projects:' job in workflow")

    # Within compile-other-projects, locate strategy -> matrix -> include.
    include_idx: int | None = None
    include_indent = -1
    in_strategy = False
    strategy_indent = -1
    in_matrix = False
    matrix_indent = -1

    for idx in range(job_idx + 1, len(lines)):
        line = lines[idx]
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        indent = _indent_of(line)
        if indent <= job_indent:
            break
        if not in_strategy:
            if stripped == "strategy:":
                in_strategy = True
                strategy_indent = indent
            continue
        if indent <= strategy_indent:
            break
        if not in_matrix:
            if stripped == "matrix:":
                in_matrix = True
                matrix_indent = indent
            continue
        if indent <= matrix_indent:
            break
        if stripped == "include:":
            include_idx = idx
            include_indent = indent
            break

    if include_idx is None:
        raise ValueError(
            "Could not find 'strategy.matrix.include:' under 'compile-other-projects:'"
        )

    entries: list[dict[str, str]] = []
    current: dict[str, str] | None = None
    item_indent: int | None = None

    for idx in range(include_idx + 1, len(lines)):
        line = lines[idx]
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        indent = _indent_of(line)
        if indent <= include_indent:
            break

        if stripped.startswith("- "):
            if current is not None:
                entries.append(_validate_entry(current))
            item_indent = indent
            key, value = _parse_key_value(stripped[2:])
            current = {key: value}
        else:
            if current is None or item_indent is None or indent <= item_indent:
                raise ValueError(
                    f"Unexpected indentation inside matrix include at line {idx + 1}: {line!r}"
                )
            key, value = _parse_key_value(stripped)
            current[key] = value

    if current is not None:
        entries.append(_validate_entry(current))

    if not entries:
        raise ValueError("No third-party project entries found under 'compile-other-projects'")

    return entries


def parse_third_party_matrix(workflow_path: Path) -> list[dict[str, str]]:
    """Read and parse the third-party matrix from a workflow YAML file."""
    return parse_third_party_matrix_text(workflow_path.read_text(encoding="utf-8"))


def is_gradle_build(build_cmd: str) -> bool:
    """Return True if the matrix build command invokes ./gradlew."""
    return bool(GRADLE_CMD_RE.search(build_cmd))


def select_projects(
    entries: list[dict[str, str]],
    requested: list[str] | None = None,
    gradle_only: bool = False,
) -> list[dict[str, str]]:
    """Filter matrix entries by requested project names (preserving requested order)."""
    by_name = {entry["project"]: entry for entry in entries}
    if requested:
        selected: list[dict[str, str]] = []
        seen: set[str] = set()
        for raw_name in requested:
            name = raw_name.strip()
            if not name or name in seen:
                continue
            if name not in by_name:
                known = ", ".join(entry["project"] for entry in entries)
                raise ValueError(
                    f"Unknown third-party project {name!r}; available projects: {known}"
                )
            seen.add(name)
            selected.append(by_name[name])
    else:
        selected = list(entries)

    if gradle_only:
        selected = [entry for entry in selected if is_gradle_build(entry["build"])]
    return selected


def default_workflow_path() -> Path:
    """Return the repository's continuous-integration.yml path."""
    return Path(__file__).resolve().parents[1] / ".github/workflows/continuous-integration.yml"


def main(argv: list[str] | None = None) -> int:
    """CLI entrypoint printing selected third-party matrix entries as JSON."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--workflow",
        type=Path,
        default=default_workflow_path(),
        help="Path to continuous-integration.yml",
    )
    parser.add_argument(
        "--projects",
        default="",
        help="Optional comma-separated list of project names to select",
    )
    parser.add_argument(
        "--gradle-only",
        action="store_true",
        help="Only include Gradle-based projects (commands invoking ./gradlew)",
    )
    args = parser.parse_args(argv)

    entries = parse_third_party_matrix(args.workflow)
    requested = [p for p in args.projects.split(",") if p.strip()] if args.projects else None
    selected = select_projects(entries, requested=requested, gradle_only=args.gradle_only)
    json.dump(selected, sys.stdout, indent=2)
    sys.stdout.write("\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
