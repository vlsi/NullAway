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

"""Format weekly JMH and third-party build overhead results into Markdown and trend JSON.

Produces:
  1. A Markdown report suitable for $GITHUB_STEP_SUMMARY.
  2. A github-action-benchmark customSmallerIsBetter JSON payload.
"""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
import sys
from typing import Any

JMH_PACKAGE_PREFIX = "com.uber.nullaway.jmh."

# Multipliers to convert latency units to ms/op.
TIME_UNIT_TO_MS = {
    "ns/op": 1e-6,
    "us/op": 1e-3,
    "\u00b5s/op": 1e-3,
    "ms/op": 1.0,
    "s/op": 1000.0,
    "min/op": 60_000.0,
}

# Numerators to convert throughput (ops/<unit>) to ms/op via numerator / score.
THROUGHPUT_UNIT_TO_MS_NUMERATOR = {
    "ops/ns": 1e-6,
    "ops/us": 1e-3,
    "ops/\u00b5s": 1e-3,
    "ops/ms": 1.0,
    "ops/s": 1000.0,
    "ops/min": 60_000.0,
}

ALLOC_UNIT_TO_MB = {
    "B/op": 1.0 / (1024.0 * 1024.0),
    "KB/op": 1.0 / 1024.0,
    "MB/op": 1.0,
    "GB/op": 1024.0,
}


def parse_optional_float(value: Any) -> float | None:
    """Convert a JSON value to a finite float, or None for missing/NaN/Infinity."""
    if value is None or isinstance(value, bool):
        return None
    try:
        parsed = float(value)
    except (TypeError, ValueError):
        return None
    return parsed if math.isfinite(parsed) else None


def shorten_benchmark_name(full_name: str, params: dict[str, Any] | None = None) -> str:
    """Return a concise benchmark label with sorted JMH parameter bindings."""
    label = full_name
    if label.startswith(JMH_PACKAGE_PREFIX):
        label = label[len(JMH_PACKAGE_PREFIX) :]
    if params:
        formatted_params = ", ".join(f"{key}={params[key]}" for key in sorted(params))
        label = f"{label} ({formatted_params})"
    return label


def convert_jmh_score_to_ms_per_op(
    score: float,
    score_error: float | None,
    score_unit: str,
) -> tuple[float, float | None] | None:
    """Convert a JMH primary metric into (ms_per_op, ms_per_op_error).

    Supports both latency modes (ms/op, s/op, us/op, ns/op) and throughput
    modes (ops/s, ops/ms, etc.) so customSmallerIsBetter trend metrics remain
    consistent across JMH mode configurations.
    """
    unit = score_unit.strip()
    if unit in TIME_UNIT_TO_MS:
        factor = TIME_UNIT_TO_MS[unit]
        ms_value = score * factor
        ms_error = score_error * factor if score_error is not None else None
        return ms_value, ms_error

    if unit in THROUGHPUT_UNIT_TO_MS_NUMERATOR:
        if score <= 0.0:
            return None
        numerator = THROUGHPUT_UNIT_TO_MS_NUMERATOR[unit]
        ms_value = numerator / score
        ms_error = (
            numerator * score_error / (score * score)
            if score_error is not None
            else None
        )
        return ms_value, ms_error

    return None


def extract_alloc_norm_mb(
    secondary_metrics: dict[str, Any] | None,
) -> tuple[float, float | None] | None:
    """Extract normalized GC allocation per operation in MB/op, if present."""
    if not secondary_metrics:
        return None
    metric = None
    for key, candidate in secondary_metrics.items():
        if key == "gc.alloc.rate.norm" or key.endswith("gc.alloc.rate.norm"):
            metric = candidate
            break
    if not isinstance(metric, dict):
        return None

    score = parse_optional_float(metric.get("score"))
    if score is None:
        return None
    score_error = parse_optional_float(metric.get("scoreError"))
    unit = str(metric.get("scoreUnit", "")).strip()
    factor = ALLOC_UNIT_TO_MB.get(unit)
    if factor is None:
        return None
    mb_value = score * factor
    mb_error = score_error * factor if score_error is not None else None
    return mb_value, mb_error


def parse_jmh_results(jmh_data: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Normalize raw JMH JSON entries into structured records for formatting."""
    parsed: list[dict[str, Any]] = []
    for entry in jmh_data:
        primary = entry.get("primaryMetric") or {}
        score = parse_optional_float(primary.get("score"))
        if score is None:
            continue
        score_error = parse_optional_float(primary.get("scoreError"))
        score_unit = str(primary.get("scoreUnit", "")).strip()
        converted = convert_jmh_score_to_ms_per_op(score, score_error, score_unit)
        alloc = extract_alloc_norm_mb(entry.get("secondaryMetrics"))

        parsed.append(
            {
                "name": shorten_benchmark_name(
                    str(entry.get("benchmark", "<unknown>")),
                    entry.get("params"),
                ),
                "mode": str(entry.get("mode", "")),
                "score": score,
                "score_error": score_error,
                "score_unit": score_unit,
                "ms_per_op": converted[0] if converted is not None else None,
                "ms_per_op_error": converted[1] if converted is not None else None,
                "alloc_mb_per_op": alloc[0] if alloc is not None else None,
                "alloc_mb_per_op_error": alloc[1] if alloc is not None else None,
            }
        )
    return parsed


def _format_value_with_error(value: float, error: float | None, decimals: int = 2) -> str:
    """Format a floating point number with optional symmetric error margin."""
    base = f"{value:.{decimals}f}"
    if error is not None:
        return f"{base} \u00b1 {error:.{decimals}f}"
    return base


def _format_peak_rss(with_rss: float | None, without_rss: float | None) -> str:
    """Format peak RSS values when explicitly provided in input JSON."""
    if with_rss is None and without_rss is None:
        return "\u2014"
    if with_rss is not None and without_rss is not None:
        return f"{with_rss:.1f} MB (base: {without_rss:.1f} MB)"
    if with_rss is not None:
        return f"{with_rss:.1f} MB"
    return f"base: {without_rss:.1f} MB"


def build_trend_metrics(
    jmh_entries: list[dict[str, Any]] | None,
    third_party_data: dict[str, Any] | None,
) -> list[dict[str, Any]]:
    """Build github-action-benchmark customSmallerIsBetter JSON records."""
    metrics: list[dict[str, Any]] = []

    if jmh_entries:
        for entry in jmh_entries:
            ms_val = entry.get("ms_per_op")
            if ms_val is not None:
                record: dict[str, Any] = {
                    "name": f"JMH / {entry['name']}",
                    "unit": "ms/op",
                    "value": round(ms_val, 3),
                }
                ms_err = entry.get("ms_per_op_error")
                if ms_err is not None:
                    record["range"] = f"\u00b1 {ms_err:.3f}"
                metrics.append(record)

            alloc_val = entry.get("alloc_mb_per_op")
            if alloc_val is not None:
                alloc_record: dict[str, Any] = {
                    "name": f"JMH / {entry['name']} (alloc)",
                    "unit": "MB/op",
                    "value": round(alloc_val, 3),
                }
                alloc_err = entry.get("alloc_mb_per_op_error")
                if alloc_err is not None:
                    alloc_record["range"] = f"\u00b1 {alloc_err:.3f}"
                metrics.append(alloc_record)

    if third_party_data:
        for proj in third_party_data.get("projects", []):
            if proj.get("status") != "ok":
                continue
            name = proj["project"]
            overhead_pct = parse_optional_float(proj.get("overhead_pct"))
            overhead_s = parse_optional_float(proj.get("overhead_s"))
            with_s = parse_optional_float(proj.get("with_nullaway_s"))
            peak_rss = parse_optional_float(proj.get("with_nullaway_peak_rss_mb"))

            if overhead_pct is not None:
                metrics.append(
                    {
                        "name": f"Third-Party / {name} (NullAway build overhead %)",
                        "unit": "%",
                        "value": round(overhead_pct, 2),
                    }
                )
            if overhead_s is not None:
                metrics.append(
                    {
                        "name": f"Third-Party / {name} (NullAway build overhead s)",
                        "unit": "s",
                        "value": round(overhead_s, 3),
                    }
                )
            if with_s is not None:
                metrics.append(
                    {
                        "name": f"Third-Party / {name} (with NullAway)",
                        "unit": "s",
                        "value": round(with_s, 3),
                    }
                )
            if peak_rss is not None:
                metrics.append(
                    {
                        "name": f"Third-Party / {name} (peak RSS)",
                        "unit": "MB",
                        "value": round(peak_rss, 1),
                    }
                )

    return metrics


def render_markdown_summary(
    jmh_entries: list[dict[str, Any]] | None,
    third_party_data: dict[str, Any] | None,
    nullaway_commit: str | None = None,
    jmh_error: str | None = None,
    third_party_error: str | None = None,
) -> str:
    """Render a Markdown summary combining JMH and third-party build overhead results."""
    lines: list[str] = ["# Weekly NullAway Benchmarks & Third-Party Build Overhead", ""]

    commit = nullaway_commit or (
        third_party_data.get("nullaway_commit") if third_party_data else None
    )
    meta_parts: list[str] = []
    if commit:
        meta_parts.append(f"NullAway commit: `{commit[:12]}`")
    if third_party_data and third_party_data.get("nullaway_version"):
        meta_parts.append(f"Snapshot version: `{third_party_data['nullaway_version']}`")
    if third_party_data and third_party_data.get("generated_at"):
        meta_parts.append(f"Generated: `{third_party_data['generated_at']}`")
    if meta_parts:
        lines.append(" | ".join(meta_parts))
        lines.append("")

    lines.append("## JMH Benchmarks")
    lines.append("")
    if jmh_error:
        lines.append(f"_Failed to parse JMH JSON results: {jmh_error}_")
    elif jmh_entries:
        lines.append("| Benchmark | Mode | Time (ms/op) | Native Score | Alloc (MB/op) |")
        lines.append("| --- | --- | ---: | ---: | ---: |")
        for entry in jmh_entries:
            time_cell = (
                _format_value_with_error(entry["ms_per_op"], entry["ms_per_op_error"])
                if entry["ms_per_op"] is not None
                else "\u2014"
            )
            native_score = _format_value_with_error(entry["score"], entry["score_error"])
            if entry["score_unit"]:
                native_score = f"{native_score} {entry['score_unit']}"
            alloc_cell = (
                _format_value_with_error(
                    entry["alloc_mb_per_op"], entry["alloc_mb_per_op_error"]
                )
                if entry["alloc_mb_per_op"] is not None
                else "\u2014"
            )
            lines.append(
                f"| `{entry['name']}` | `{entry['mode']}` | {time_cell} | {native_score} | {alloc_cell} |"
            )
    else:
        lines.append("_JMH benchmarks were not run or produced no JSON results._")
    lines.append("")

    lines.append("## Third-Party Real-World Build Overhead")
    lines.append("")
    projects = third_party_data.get("projects", []) if third_party_data else []
    if third_party_error:
        lines.append(f"_Failed to parse third-party build overhead JSON results: {third_party_error}_")
    elif projects:
        runs_per_config = third_party_data.get("runs_per_config") if third_party_data else None
        note = (
            "Baseline disables the `NullAway` check (`-Xep:NullAway:OFF`) while keeping Error "
            "Prone and `javac` otherwise unchanged (companion checks such as "
            "`RequireExplicitNullMarking` and `JSpecifyUnrecognizedAnnotationLocation` remain "
            "enabled when configured by the project). Timings measure end-to-end build overhead "
            "across `--rerun-tasks`."
        )
        if runs_per_config:
            note += f" Reported values are the median of {runs_per_config} alternating runs per configuration."
        lines.append(note)
        lines.append("")

        has_peak_rss = any(
            parse_optional_float(proj.get("with_nullaway_peak_rss_mb")) is not None
            or parse_optional_float(proj.get("without_nullaway_peak_rss_mb")) is not None
            for proj in projects
        )
        if has_peak_rss:
            lines.append(
                "| Project | Commit | With NullAway | Without NullAway | Build Overhead (s / %) | Peak RSS | Status |"
            )
            lines.append("| --- | --- | ---: | ---: | ---: | ---: | --- |")
        else:
            lines.append(
                "| Project | Commit | With NullAway | Without NullAway | Build Overhead (s / %) | Status |"
            )
            lines.append("| --- | --- | ---: | ---: | ---: | --- |")

        for proj in projects:
            commit_short = str(proj.get("commit", ""))[:7] or "\u2014"
            status = str(proj.get("status", "unknown"))
            if status == "ok":
                with_s = parse_optional_float(proj.get("with_nullaway_s"))
                without_s = parse_optional_float(proj.get("without_nullaway_s"))
                overhead_s = parse_optional_float(proj.get("overhead_s"))
                overhead_pct = parse_optional_float(proj.get("overhead_pct"))
                with_cell = f"{with_s:.2f} s" if with_s is not None else "\u2014"
                without_cell = f"{without_s:.2f} s" if without_s is not None else "\u2014"
                if overhead_s is not None and overhead_pct is not None:
                    overhead_cell = f"{overhead_s:+.2f} s ({overhead_pct:+.1f}%)"
                else:
                    overhead_cell = "\u2014"
                rss_cell = _format_peak_rss(
                    parse_optional_float(proj.get("with_nullaway_peak_rss_mb")),
                    parse_optional_float(proj.get("without_nullaway_peak_rss_mb")),
                )
                status_cell = "OK"
            else:
                with_cell = "\u2014"
                without_cell = "\u2014"
                overhead_cell = "\u2014"
                rss_cell = "\u2014"
                reason = str(proj.get("error") or proj.get("reason") or status)
                reason = reason.replace("|", "/").replace("\n", " ")
                status_cell = f"{status}: {reason}"

            if has_peak_rss:
                lines.append(
                    f"| `{proj['project']}` | `{commit_short}` | {with_cell} | {without_cell} | "
                    f"{overhead_cell} | {rss_cell} | {status_cell} |"
                )
            else:
                lines.append(
                    f"| `{proj['project']}` | `{commit_short}` | {with_cell} | {without_cell} | "
                    f"{overhead_cell} | {status_cell} |"
                )
    else:
        lines.append("_Third-party build overhead measurements were not run or produced no JSON results._")
    lines.append("")

    return "\n".join(lines)


def _load_optional_json(
    path: Path | None,
    expected_type: type,
) -> tuple[Any | None, str | None]:
    """Load JSON from path if present, returning (parsed_value, error_message)."""
    if path is None or not path.is_file():
        return None, None
    content = path.read_text(encoding="utf-8").strip()
    if not content:
        return None, None
    try:
        parsed = json.loads(content)
    except json.JSONDecodeError as exc:
        return None, f"Invalid JSON in {path.name}: {exc}"
    if not isinstance(parsed, expected_type):
        return (
            None,
            f"Unexpected JSON root type in {path.name}: expected {expected_type.__name__}",
        )
    return parsed, None


def main(argv: list[str] | None = None) -> int:
    """CLI entrypoint for formatting weekly benchmark outputs."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jmh-json", type=Path, default=None, help="Path to JMH JSON results")
    parser.add_argument(
        "--third-party-json",
        type=Path,
        default=None,
        help="Path to third-party overhead JSON results",
    )
    parser.add_argument(
        "--markdown-out",
        type=Path,
        default=None,
        help="Destination path for Markdown summary (defaults to stdout)",
    )
    parser.add_argument(
        "--trend-out",
        type=Path,
        default=None,
        help="Destination path for github-action-benchmark customSmallerIsBetter JSON",
    )
    parser.add_argument(
        "--nullaway-commit",
        default="",
        help="Optional NullAway commit SHA to include in the summary header",
    )
    args = parser.parse_args(argv)

    raw_jmh, jmh_error = _load_optional_json(args.jmh_json, list)
    jmh_entries = parse_jmh_results(raw_jmh) if raw_jmh is not None else None
    third_party_data, third_party_error = _load_optional_json(args.third_party_json, dict)

    commit = args.nullaway_commit.strip() or None
    markdown = render_markdown_summary(
        jmh_entries,
        third_party_data,
        nullaway_commit=commit,
        jmh_error=jmh_error,
        third_party_error=third_party_error,
    )

    if args.markdown_out is not None:
        args.markdown_out.parent.mkdir(parents=True, exist_ok=True)
        args.markdown_out.write_text(markdown, encoding="utf-8")
    else:
        sys.stdout.write(markdown)

    if args.trend_out is not None:
        trend_metrics = build_trend_metrics(jmh_entries, third_party_data)
        args.trend_out.parent.mkdir(parents=True, exist_ok=True)
        args.trend_out.write_text(json.dumps(trend_metrics, indent=2) + "\n", encoding="utf-8")

    if jmh_error or third_party_error:
        for err in (jmh_error, third_party_error):
            if err:
                sys.stderr.write(f"Error: {err}\n")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
