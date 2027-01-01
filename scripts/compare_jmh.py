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

"""Merge and compare JMH JSON benchmark outputs between a base commit and a PR.

Supports:
1. Merging per-round / per-fork JMH JSON files by concatenating ``rawData``
   arrays across rounds for matching ``(benchmark, mode, params)`` entries
   (``--merge-output`` / ``--merge-inputs``).
2. Comparing base and PR JMH JSON results (AverageTime in ms/op and GC
   allocation rate normalized to MB/op), optionally subtracting a
   ``javac + Error Prone (NullAway OFF)`` baseline to estimate NullAway-only
   overhead, running Welch's t-test on per-fork means for statistical
   significance, and rendering a GitHub-flavored Markdown report suitable for
   PR comments.
"""

import argparse
from dataclasses import dataclass
import json
import math
from pathlib import Path
import statistics
import sys
from typing import Any, Optional

TIME_UNIT_TO_MS = {
    "ns/op": 1e-6,
    "us/op": 1e-3,
    "µs/op": 1e-3,
    "ms/op": 1.0,
    "s/op": 1e3,
}

ALLOC_UNIT_TO_MB = {
    "B/op": 1e-6,
    "KB/op": 1e-3,
    "MB/op": 1.0,
    "GB/op": 1e3,
    "KiB/op": 1024.0 / 1e6,
    "MiB/op": (1024.0 * 1024.0) / 1e6,
    "GiB/op": (1024.0 * 1024.0 * 1024.0) / 1e6,
}

REGRESSION_STATUSES = frozenset(
    {
        "regression",
        "alloc_regression",
        "time_and_alloc_regression",
        "regression_less_alloc",
        "faster_alloc_regression",
    }
)

TIME_REGRESSION_STATUSES = frozenset(
    {"regression", "time_and_alloc_regression", "regression_less_alloc"}
)

ALLOC_REGRESSION_STATUSES = frozenset(
    {"alloc_regression", "time_and_alloc_regression", "faster_alloc_regression"}
)

TIME_IMPROVEMENT_STATUSES = frozenset(
    {"faster", "faster_and_less_alloc", "faster_alloc_regression"}
)

ALLOC_IMPROVEMENT_STATUSES = frozenset(
    {"less_alloc", "faster_and_less_alloc", "regression_less_alloc"}
)


@dataclass(frozen=True)
class MetricSample:
    """Normalized JMH metric summary plus per-fork iteration samples."""

    score: float
    error: Optional[float]
    confidence: Optional[tuple[float, float]]
    raw_forks: tuple[tuple[float, ...], ...]

    @property
    def fork_means(self) -> list[float]:
        """Return the arithmetic mean of each non-empty fork."""
        return [statistics.fmean(fork) for fork in self.raw_forks if fork]


@dataclass(frozen=True)
class BenchmarkEntry:
    """Parsed JMH entry for one benchmark configuration."""

    key: str
    display_name: str
    time_ms: MetricSample
    alloc_mb: Optional[MetricSample]
    forks: Optional[int]
    warmup_iterations: Optional[int]
    measurement_iterations: Optional[int]
    nullaway_enabled: Optional[bool]


@dataclass(frozen=True)
class SignificanceResult:
    """Result of comparing two MetricSamples for statistical significance."""

    significant: bool
    p_value: Optional[float]
    method: str  # "welch_t", "ci_non_overlap", or "insufficient_samples"


@dataclass(frozen=True)
class BenchmarkComparison:
    """Comparison metrics and classification for a single benchmark."""

    key: str
    display_name: str
    base: Optional[BenchmarkEntry]
    pr: Optional[BenchmarkEntry]
    javac: Optional[BenchmarkEntry]
    time_delta_pct: Optional[float]
    alloc_delta_pct: Optional[float]
    base_nullaway_ms: Optional[float]
    pr_nullaway_ms: Optional[float]
    nullaway_delta_pct: Optional[float]
    time_sig: Optional[SignificanceResult]
    alloc_sig: Optional[SignificanceResult]
    status: str
    status_label: str


def _parse_float(value: Any) -> Optional[float]:
    """Parse a JSON numeric value or string (e.g., 'NaN'), returning None if non-finite."""
    if value is None or isinstance(value, bool):
        return None
    try:
        parsed = float(value)
    except (TypeError, ValueError):
        return None
    if not math.isfinite(parsed):
        return None
    return parsed


def _convert_time_to_ms(value: float, unit: str) -> float:
    """Convert a JMH time value into milliseconds per operation."""
    if unit in TIME_UNIT_TO_MS:
        return value * TIME_UNIT_TO_MS[unit]
    if unit == "ops/s":
        if value <= 0:
            raise ValueError(f"Cannot convert non-positive throughput {value} ops/s to ms/op")
        return 1000.0 / value
    if unit == "ops/ms":
        if value <= 0:
            raise ValueError(f"Cannot convert non-positive throughput {value} ops/ms to ms/op")
        return 1.0 / value
    raise ValueError(f"Unsupported JMH time scoreUnit: {unit!r}")


def _parse_metric(metric: dict[str, Any], unit_map: dict[str, float], is_time: bool) -> MetricSample:
    """Parse a JMH primary or secondary metric object into normalized units."""
    if not isinstance(metric, dict):
        raise ValueError(f"Expected metric object, got {type(metric).__name__}")
    unit = metric.get("scoreUnit")
    if not isinstance(unit, str) or not unit:
        raise ValueError("Metric missing string 'scoreUnit'")
    raw_score = _parse_float(metric.get("score"))
    if raw_score is None:
        raise ValueError(f"Metric has invalid or missing 'score': {metric.get('score')!r}")

    if is_time:
        score = _convert_time_to_ms(raw_score, unit)
        is_inverted = unit in ("ops/s", "ops/ms")
        scale = None if is_inverted else TIME_UNIT_TO_MS[unit]
    else:
        if unit not in unit_map:
            raise ValueError(f"Unsupported allocation scoreUnit: {unit!r}")
        scale = unit_map[unit]
        score = raw_score * scale
        is_inverted = False

    raw_error = _parse_float(metric.get("scoreError"))
    error: Optional[float] = None
    if raw_error is not None and scale is not None:
        error = raw_error * scale

    confidence: Optional[tuple[float, float]] = None
    raw_conf = metric.get("scoreConfidence")
    if isinstance(raw_conf, list) and len(raw_conf) == 2:
        low = _parse_float(raw_conf[0])
        high = _parse_float(raw_conf[1])
        if low is not None and high is not None:
            if is_inverted:
                if low > 0 and high > 0:
                    c1 = _convert_time_to_ms(high, unit)
                    c2 = _convert_time_to_ms(low, unit)
                    confidence = (min(c1, c2), max(c1, c2))
            elif scale is not None:
                c1 = low * scale
                c2 = high * scale
                confidence = (min(c1, c2), max(c1, c2))

    raw_forks: list[tuple[float, ...]] = []
    raw_data = metric.get("rawData")
    if isinstance(raw_data, list):
        for fork in raw_data:
            if not isinstance(fork, list):
                continue
            converted_fork: list[float] = []
            for sample in fork:
                val = _parse_float(sample)
                if val is None:
                    continue
                if is_time:
                    converted_fork.append(_convert_time_to_ms(val, unit))
                elif scale is not None:
                    converted_fork.append(val * scale)
            if converted_fork:
                raw_forks.append(tuple(converted_fork))

    return MetricSample(
        score=score,
        error=error,
        confidence=confidence,
        raw_forks=tuple(raw_forks),
    )


def _short_benchmark_name(full_name: str) -> str:
    """Turn 'com.uber.nullaway.jmh.CaffeineBenchmark.compile' into 'CaffeineBenchmark'."""
    parts = full_name.split(".")
    if len(parts) >= 2 and parts[-1] == "compile":
        return parts[-2]
    if len(parts) >= 2:
        return f"{parts[-2]}.{parts[-1]}"
    return full_name


def _find_alloc_metric(secondary: Any) -> Optional[dict[str, Any]]:
    """Locate the gc.alloc.rate.norm secondary metric if present."""
    if not isinstance(secondary, dict):
        return None
    for key in ("gc.alloc.rate.norm", "·gc.alloc.rate.norm"):
        if key in secondary and isinstance(secondary[key], dict):
            return secondary[key]
    for key, value in secondary.items():
        if isinstance(key, str) and key.endswith("gc.alloc.rate.norm") and isinstance(value, dict):
            return value
    return None


def parse_jmh_json(
    data: Any,
    nullaway_filter: Optional[bool] = None,
) -> dict[str, BenchmarkEntry]:
    """Parse a decoded JMH JSON list into a dict keyed by benchmark identity.

    If ``nullaway_filter`` is True or False, entries whose ``params.nullAwayEnabled``
    explicitly disagrees with the filter are skipped. Entries without a
    ``nullAwayEnabled`` param are accepted when ``nullaway_filter`` is True or None.
    """
    if not isinstance(data, list):
        raise ValueError(f"Expected top-level JMH JSON array, got {type(data).__name__}")

    entries: dict[str, BenchmarkEntry] = {}
    for idx, item in enumerate(data):
        if not isinstance(item, dict):
            raise ValueError(f"JMH entry at index {idx} is not an object")
        full_name = item.get("benchmark")
        if not isinstance(full_name, str) or not full_name:
            raise ValueError(f"JMH entry at index {idx} missing 'benchmark' name")
        primary = item.get("primaryMetric")
        if not isinstance(primary, dict):
            raise ValueError(f"JMH entry {full_name!r} missing 'primaryMetric'")

        params = item.get("params") or {}
        if not isinstance(params, dict):
            raise ValueError(f"JMH entry {full_name!r} has non-object 'params'")

        nullaway_enabled: Optional[bool] = None
        if "nullAwayEnabled" in params:
            raw_flag = str(params["nullAwayEnabled"]).strip().lower()
            if raw_flag == "true":
                nullaway_enabled = True
            elif raw_flag == "false":
                nullaway_enabled = False

        if nullaway_filter is True and nullaway_enabled is False:
            continue
        if nullaway_filter is False and nullaway_enabled is not False:
            continue

        other_params = {
            k: str(v) for k, v in sorted(params.items()) if k != "nullAwayEnabled"
        }
        short_name = _short_benchmark_name(full_name)
        if other_params:
            param_suffix = ", ".join(f"{k}={v}" for k, v in other_params.items())
            key = f"{full_name}({param_suffix})"
            display_name = f"{short_name} ({param_suffix})"
        else:
            key = full_name
            display_name = short_name

        time_sample = _parse_metric(primary, TIME_UNIT_TO_MS, is_time=True)
        alloc_raw = _find_alloc_metric(item.get("secondaryMetrics"))
        alloc_sample = (
            _parse_metric(alloc_raw, ALLOC_UNIT_TO_MB, is_time=False)
            if alloc_raw is not None
            else None
        )

        forks = item.get("forks") if isinstance(item.get("forks"), int) else None
        warmup = (
            item.get("warmupIterations")
            if isinstance(item.get("warmupIterations"), int)
            else None
        )
        meas = (
            item.get("measurementIterations")
            if isinstance(item.get("measurementIterations"), int)
            else None
        )

        entries[key] = BenchmarkEntry(
            key=key,
            display_name=display_name,
            time_ms=time_sample,
            alloc_mb=alloc_sample,
            forks=forks,
            warmup_iterations=warmup,
            measurement_iterations=meas,
            nullaway_enabled=nullaway_enabled,
        )

    return entries


def _read_json_array(path: Path) -> list[dict[str, Any]]:
    """Read and validate a top-level JSON array from a JMH results file."""
    try:
        raw_text = path.read_text(encoding="utf-8")
    except OSError as exc:
        raise ValueError(f"Failed to read JMH file {path}: {exc}") from exc
    if not raw_text.strip():
        raise ValueError(f"JMH file {path} is empty")
    try:
        decoded = json.loads(raw_text)
    except json.JSONDecodeError as exc:
        raise ValueError(f"Invalid JSON in {path}: {exc}") from exc
    if not isinstance(decoded, list):
        raise ValueError(f"Expected top-level JMH JSON array in {path}, got {type(decoded).__name__}")
    for idx, item in enumerate(decoded):
        if not isinstance(item, dict):
            raise ValueError(f"JMH entry at index {idx} in {path} is not an object")
    return decoded


def load_jmh_file(path: Path, nullaway_filter: Optional[bool] = None) -> dict[str, BenchmarkEntry]:
    """Load and parse a JMH JSON file from disk."""
    decoded = _read_json_array(path)
    return parse_jmh_json(decoded, nullaway_filter=nullaway_filter)


def _betacf(a: float, b: float, x: float) -> float:
    """Evaluate continued fraction for regularized incomplete beta via Lentz's method."""
    max_iter = 200
    eps = 3.0e-12
    fpmin = 1.0e-30

    qab = a + b
    qap = a + 1.0
    qam = a - 1.0
    c = 1.0
    d = 1.0 - qab * x / qap
    if abs(d) < fpmin:
        d = fpmin
    d = 1.0 / d
    h = d
    for m in range(1, max_iter + 1):
        m2 = 2 * m
        aa = m * (b - m) * x / ((qam + m2) * (a + m2))
        d = 1.0 + aa * d
        if abs(d) < fpmin:
            d = fpmin
        c = 1.0 + aa / c
        if abs(c) < fpmin:
            c = fpmin
        d = 1.0 / d
        h *= d * c
        aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
        d = 1.0 + aa * d
        if abs(d) < fpmin:
            d = fpmin
        c = 1.0 + aa / c
        if abs(c) < fpmin:
            c = fpmin
        d = 1.0 / d
        delta = d * c
        h *= delta
        if abs(delta - 1.0) < eps:
            break
    return h


def regularized_incomplete_beta(a: float, b: float, x: float) -> float:
    """Compute the regularized incomplete beta function I_x(a, b) for x in [0, 1]."""
    if x <= 0.0:
        return 0.0
    if x >= 1.0:
        return 1.0
    bt = math.exp(
        math.lgamma(a + b)
        - math.lgamma(a)
        - math.lgamma(b)
        + a * math.log(x)
        + b * math.log(1.0 - x)
    )
    if x < (a + 1.0) / (a + b + 2.0):
        return bt * _betacf(a, b, x) / a
    return 1.0 - bt * _betacf(b, a, 1.0 - x) / b


def _t_critical_two_sided(df: float, alpha: float = 0.001) -> float:
    """Return the positive critical value t such that P(|T_df| >= t) = alpha."""
    low = 0.0
    high = 1.0
    while regularized_incomplete_beta(df / 2.0, 0.5, df / (df + high * high)) > alpha:
        high *= 2.0
    for _ in range(80):
        mid = 0.5 * (low + high)
        p = regularized_incomplete_beta(df / 2.0, 0.5, df / (df + mid * mid))
        if p > alpha:
            low = mid
        else:
            high = mid
    return 0.5 * (low + high)


def _merge_metric_dicts(metrics: list[dict[str, Any]], label: str) -> dict[str, Any]:
    """Merge multiple JMH metric objects for the same benchmark by concatenating rawData forks."""
    first = metrics[0]
    unit = first.get("scoreUnit")
    if not isinstance(unit, str) or not unit:
        raise ValueError(f"Metric {label!r} missing string 'scoreUnit'")
    for m in metrics[1:]:
        if m.get("scoreUnit") != unit:
            raise ValueError(
                f"Mismatched scoreUnit for {label!r}: {unit!r} vs {m.get('scoreUnit')!r}"
            )

    merged_raw: list[list[float]] = []
    for m in metrics:
        raw_data = m.get("rawData")
        if not isinstance(raw_data, list):
            raise ValueError(f"Metric {label!r} missing 'rawData' list during merge")
        for fork in raw_data:
            if isinstance(fork, list):
                parsed_fork = [v for s in fork if (v := _parse_float(s)) is not None]
                if parsed_fork:
                    merged_raw.append(parsed_fork)

    flat = [val for fork in merged_raw for val in fork]
    if not flat:
        raise ValueError(f"Metric {label!r} has no finite samples in rawData")

    score = statistics.fmean(flat)
    if len(flat) >= 3:
        stdev = statistics.stdev(flat)
        t_crit = _t_critical_two_sided(float(len(flat) - 1), alpha=0.001)
        score_error: Any = t_crit * stdev / math.sqrt(len(flat))
        score_confidence: list[Any] = [score - score_error, score + score_error]
    else:
        score_error = "NaN"
        score_confidence = ["NaN", "NaN"]

    merged = dict(first)
    merged["score"] = score
    merged["scoreError"] = score_error
    merged["scoreConfidence"] = score_confidence
    merged["scoreUnit"] = unit
    merged["rawData"] = merged_raw
    merged.pop("scorePercentiles", None)
    return merged


def merge_jmh_entries(entries: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Merge per-round / per-fork JMH JSON entries into combined multi-fork entries.

    Entries with the same ``(benchmark, mode, params)`` are combined by
    concatenating their ``rawData`` fork lists and recomputing ``forks``,
    ``score``, ``scoreError``, and ``scoreConfidence`` for both primary and
    secondary metrics.
    """
    if not entries:
        raise ValueError("Cannot merge empty JMH entry list")

    grouped: dict[tuple[str, str, tuple[tuple[str, str], ...]], list[dict[str, Any]]] = {}
    for idx, entry in enumerate(entries):
        benchmark = entry.get("benchmark")
        mode = entry.get("mode")
        if not isinstance(benchmark, str) or not benchmark:
            raise ValueError(f"JMH entry at index {idx} missing 'benchmark'")
        if not isinstance(mode, str) or not mode:
            raise ValueError(f"JMH entry {benchmark!r} missing 'mode'")
        params = entry.get("params") or {}
        if not isinstance(params, dict):
            raise ValueError(f"JMH entry {benchmark!r} has non-object 'params'")
        param_key = tuple(sorted((str(k), str(v)) for k, v in params.items()))
        group_key = (benchmark, mode, param_key)
        grouped.setdefault(group_key, []).append(entry)

    merged_list: list[dict[str, Any]] = []
    for (benchmark, _, _), group in grouped.items():
        primary_metrics: list[dict[str, Any]] = []
        for entry in group:
            pm = entry.get("primaryMetric")
            if not isinstance(pm, dict):
                raise ValueError(f"JMH entry {benchmark!r} missing 'primaryMetric'")
            primary_metrics.append(pm)

        merged_primary = _merge_metric_dicts(primary_metrics, f"{benchmark}:primaryMetric")

        secondary_keys: list[str] = []
        seen_sec: set[str] = set()
        for entry in group:
            sec = entry.get("secondaryMetrics")
            if isinstance(sec, dict):
                for key in sec:
                    if key not in seen_sec:
                        seen_sec.add(key)
                        secondary_keys.append(key)

        merged_secondary: dict[str, Any] = {}
        for sec_key in secondary_keys:
            sec_metrics = [
                entry["secondaryMetrics"][sec_key]
                for entry in group
                if isinstance(entry.get("secondaryMetrics"), dict)
                and isinstance(entry["secondaryMetrics"].get(sec_key), dict)
            ]
            if sec_metrics:
                merged_secondary[sec_key] = _merge_metric_dicts(
                    sec_metrics, f"{benchmark}:{sec_key}"
                )

        merged_entry = dict(group[0])
        merged_entry["forks"] = len(merged_primary["rawData"])
        merged_entry["primaryMetric"] = merged_primary
        merged_entry["secondaryMetrics"] = merged_secondary
        merged_list.append(merged_entry)

    return merged_list


def merge_jmh_files(input_paths: list[Path]) -> list[dict[str, Any]]:
    """Load multiple JMH JSON files and merge their entries across forks."""
    if not input_paths:
        raise ValueError("At least one input JMH JSON file is required for merging")
    all_entries: list[dict[str, Any]] = []
    for path in input_paths:
        file_entries = _read_json_array(path)
        if not file_entries:
            raise ValueError(f"JMH file {path} contains an empty JSON array")
        all_entries.extend(file_entries)
    return merge_jmh_entries(all_entries)


def welch_t_test(sample_a: list[float], sample_b: list[float]) -> tuple[float, float, float]:
    """Run a two-sided Welch's t-test on two samples.

    Returns ``(t_statistic, degrees_of_freedom, two_sided_p_value)``.
    Requires at least 2 observations in each sample.
    """
    n_a = len(sample_a)
    n_b = len(sample_b)
    if n_a < 2 or n_b < 2:
        raise ValueError("Welch's t-test requires at least 2 samples in each group")

    mean_a = statistics.fmean(sample_a)
    mean_b = statistics.fmean(sample_b)
    var_a = statistics.variance(sample_a)
    var_b = statistics.variance(sample_b)

    se_sq = (var_a / n_a) + (var_b / n_b)
    if se_sq == 0.0:
        if mean_a == mean_b:
            return (0.0, float(n_a + n_b - 2), 1.0)
        return (math.copysign(math.inf, mean_b - mean_a), float(n_a + n_b - 2), 0.0)

    t_stat = (mean_b - mean_a) / math.sqrt(se_sq)
    denom = ((var_a / n_a) ** 2) / (n_a - 1) + ((var_b / n_b) ** 2) / (n_b - 1)
    df = (se_sq ** 2) / denom if denom > 0.0 else float(n_a + n_b - 2)
    x = df / (df + t_stat * t_stat)
    p_value = regularized_incomplete_beta(df / 2.0, 0.5, x)
    p_value = max(0.0, min(1.0, p_value))
    return (t_stat, df, p_value)


def evaluate_significance(
    base: MetricSample,
    pr: MetricSample,
    alpha: float = 0.05,
) -> SignificanceResult:
    """Assess statistical significance between base and PR metric samples.

    Prefers Welch's t-test on per-fork means (the independent units in JMH).
    Falls back to 99.9% confidence-interval non-overlap when fewer than 2 forks
    are available.
    """
    base_forks = base.fork_means
    pr_forks = pr.fork_means
    if len(base_forks) >= 2 and len(pr_forks) >= 2:
        _, _, p_value = welch_t_test(base_forks, pr_forks)
        return SignificanceResult(
            significant=p_value < alpha,
            p_value=p_value,
            method="welch_t",
        )

    if base.confidence is not None and pr.confidence is not None:
        base_low, base_high = base.confidence
        pr_low, pr_high = pr.confidence
        non_overlap = pr_low > base_high or pr_high < base_low
        return SignificanceResult(
            significant=non_overlap,
            p_value=None,
            method="ci_non_overlap",
        )

    return SignificanceResult(
        significant=False,
        p_value=None,
        method="insufficient_samples",
    )


def _pct_delta(base_val: float, pr_val: float) -> Optional[float]:
    """Compute percentage change from base_val to pr_val."""
    if base_val == 0.0:
        return None
    return ((pr_val - base_val) / base_val) * 100.0


def compare_benchmarks(
    base_entries: dict[str, BenchmarkEntry],
    pr_entries: dict[str, BenchmarkEntry],
    javac_entries: Optional[dict[str, BenchmarkEntry]] = None,
    threshold_pct: float = 2.0,
    alpha: float = 0.05,
) -> list[BenchmarkComparison]:
    """Compare parsed base and PR benchmarks, optionally using a NullAway-OFF baseline."""
    javac_map = javac_entries or {}
    all_keys = sorted(
        set(base_entries.keys()) | set(pr_entries.keys()),
        key=lambda k: (
            (pr_entries.get(k) or base_entries[k]).display_name.lower(),
            k,
        ),
    )

    results: list[BenchmarkComparison] = []
    for key in all_keys:
        base = base_entries.get(key)
        pr = pr_entries.get(key)
        javac = javac_map.get(key)
        display_name = (pr or base).display_name  # type: ignore[union-attr]

        if base is None or pr is None:
            label = "🆕 New in PR" if base is None else "➖ Removed in PR"
            results.append(
                BenchmarkComparison(
                    key=key,
                    display_name=display_name,
                    base=base,
                    pr=pr,
                    javac=javac,
                    time_delta_pct=None,
                    alloc_delta_pct=None,
                    base_nullaway_ms=None,
                    pr_nullaway_ms=None,
                    nullaway_delta_pct=None,
                    time_sig=None,
                    alloc_sig=None,
                    status="missing",
                    status_label=label,
                )
            )
            continue

        time_delta = _pct_delta(base.time_ms.score, pr.time_ms.score)
        time_sig = evaluate_significance(base.time_ms, pr.time_ms, alpha=alpha)

        alloc_delta: Optional[float] = None
        alloc_sig: Optional[SignificanceResult] = None
        if base.alloc_mb is not None and pr.alloc_mb is not None:
            alloc_delta = _pct_delta(base.alloc_mb.score, pr.alloc_mb.score)
            alloc_sig = evaluate_significance(base.alloc_mb, pr.alloc_mb, alpha=alpha)

        base_na_ms: Optional[float] = None
        pr_na_ms: Optional[float] = None
        na_delta: Optional[float] = None
        if javac is not None:
            candidate_base_na = base.time_ms.score - javac.time_ms.score
            candidate_pr_na = pr.time_ms.score - javac.time_ms.score
            if candidate_base_na > 0.0 and candidate_pr_na > 0.0:
                base_na_ms = candidate_base_na
                pr_na_ms = candidate_pr_na
                na_delta = _pct_delta(candidate_base_na, candidate_pr_na)

        is_time_reg = (
            time_delta is not None and time_delta > threshold_pct and time_sig.significant
        )
        is_time_imp = (
            time_delta is not None and time_delta < -threshold_pct and time_sig.significant
        )
        is_alloc_reg = (
            alloc_delta is not None
            and alloc_sig is not None
            and alloc_delta > threshold_pct
            and alloc_sig.significant
        )
        is_alloc_imp = (
            alloc_delta is not None
            and alloc_sig is not None
            and alloc_delta < -threshold_pct
            and alloc_sig.significant
        )

        if is_time_reg and is_alloc_reg:
            status = "time_and_alloc_regression"
            status_label = "🔴 Time + Alloc regression"
        elif is_time_reg and is_alloc_imp:
            status = "regression_less_alloc"
            status_label = "🔴 Regression / 🟢 Less alloc"
        elif is_time_reg:
            status = "regression"
            status_label = "🔴 Regression"
        elif is_time_imp and is_alloc_reg:
            status = "faster_alloc_regression"
            status_label = "🟢 Faster / 🟠 Alloc regression"
        elif is_alloc_reg:
            status = "alloc_regression"
            status_label = "🟠 Alloc regression"
        elif is_time_imp and is_alloc_imp:
            status = "faster_and_less_alloc"
            status_label = "🟢 Faster + Less alloc"
        elif is_time_imp:
            status = "faster"
            status_label = "🟢 Faster"
        elif is_alloc_imp:
            status = "less_alloc"
            status_label = "🟢 Less alloc"
        elif time_sig.method == "insufficient_samples":
            status = "no_change"
            status_label = "⚪ Insufficient samples"
        elif (
            (time_delta is not None and abs(time_delta) > threshold_pct)
            or (alloc_delta is not None and abs(alloc_delta) > threshold_pct)
        ):
            status = "no_change"
            status_label = "⚪ Noise (not sig.)"
        else:
            status = "no_change"
            status_label = "⚪ No significant change"

        results.append(
            BenchmarkComparison(
                key=key,
                display_name=display_name,
                base=base,
                pr=pr,
                javac=javac,
                time_delta_pct=time_delta,
                alloc_delta_pct=alloc_delta,
                base_nullaway_ms=base_na_ms,
                pr_nullaway_ms=pr_na_ms,
                nullaway_delta_pct=na_delta,
                time_sig=time_sig,
                alloc_sig=alloc_sig,
                status=status,
                status_label=status_label,
            )
        )

    return results


def _fmt_metric(sample: Optional[MetricSample], decimals: int = 2) -> str:
    """Format a metric score and optional error as 'score ± error'."""
    if sample is None:
        return "N/A"
    if sample.error is not None:
        return f"{sample.score:.{decimals}f} ± {sample.error:.{decimals}f}"
    return f"{sample.score:.{decimals}f}"


def _fmt_delta(delta_pct: Optional[float], bold: bool = False) -> str:
    """Format a percentage delta with an explicit sign."""
    if delta_pct is None:
        return "N/A"
    formatted = f"{delta_pct:+.2f}%"
    return f"**{formatted}**" if bold else formatted


def _fmt_p_value(sig: Optional[SignificanceResult]) -> str:
    """Format a SignificanceResult into a concise table cell."""
    if sig is None:
        return "N/A"
    if sig.p_value is not None:
        if sig.p_value < 0.001:
            return "<0.001"
        return f"{sig.p_value:.3f}"
    if sig.method == "ci_non_overlap":
        return "CI non-overlap" if sig.significant else "CI overlap"
    return "N/A"


def _fmt_nullaway_only(comp: BenchmarkComparison) -> str:
    """Format the estimated NullAway-only time column."""
    if (
        comp.base_nullaway_ms is None
        or comp.pr_nullaway_ms is None
        or comp.nullaway_delta_pct is None
    ):
        return "N/A"
    return (
        f"{comp.base_nullaway_ms:.1f} → {comp.pr_nullaway_ms:.1f} "
        f"({comp.nullaway_delta_pct:+.1f}%)"
    )


def _short_sha(sha: Optional[str]) -> str:
    """Shorten a 40-char git SHA to 8 characters for display."""
    if not sha:
        return "unknown"
    cleaned = sha.strip()
    return cleaned[:8] if len(cleaned) >= 8 else cleaned


def _format_significance_note(
    comparisons: list[BenchmarkComparison],
    threshold_pct: float,
    alpha: float,
) -> str:
    """Describe the exact statistical significance method(s) used in this report."""
    methods_used = {
        sig.method
        for comp in comparisons
        for sig in (comp.time_sig, comp.alloc_sig)
        if sig is not None
    }
    if not methods_used or methods_used == {"welch_t"}:
        return (
            f"Two-sided Welch's t-test on per-fork means (α = {alpha:g}); "
            f"changes exceeding ±{threshold_pct:.1f}% with p < {alpha:g} are flagged."
        )
    if methods_used == {"ci_non_overlap"}:
        return (
            f"99.9% confidence-interval non-overlap fallback (fewer than 2 forks available); "
            f"changes exceeding ±{threshold_pct:.1f}% with non-overlapping CIs are flagged."
        )
    if methods_used == {"insufficient_samples"}:
        return (
            "Insufficient forks/samples for statistical significance testing "
            "(fewer than 2 forks and no finite confidence interval)."
        )
    parts: list[str] = []
    if "welch_t" in methods_used:
        parts.append(f"two-sided Welch's t-test on per-fork means (α = {alpha:g})")
    if "ci_non_overlap" in methods_used:
        parts.append("99.9% CI non-overlap fallback when < 2 forks are available")
    if "insufficient_samples" in methods_used:
        parts.append("marked insufficient samples when < 2 forks and no finite CI")
    return f"Mixed methods ({'; '.join(parts)}); threshold ±{threshold_pct:.1f}%."


def format_markdown(
    comparisons: list[BenchmarkComparison],
    base_sha: Optional[str] = None,
    pr_sha: Optional[str] = None,
    profile: Optional[str] = None,
    threshold_pct: float = 2.0,
    alpha: float = 0.05,
) -> str:
    """Render benchmark comparisons as a GitHub-flavored Markdown report."""
    lines: list[str] = ["## JMH Benchmark Results", ""]

    if not comparisons:
        lines.append("No benchmark results found.")
        return "\n".join(lines) + "\n"

    time_regs = sum(1 for c in comparisons if c.status in TIME_REGRESSION_STATUSES)
    alloc_regs = sum(1 for c in comparisons if c.status in ALLOC_REGRESSION_STATUSES)
    time_imps = sum(1 for c in comparisons if c.status in TIME_IMPROVEMENT_STATUSES)
    alloc_imps = sum(1 for c in comparisons if c.status in ALLOC_IMPROVEMENT_STATUSES)
    missing_count = sum(1 for c in comparisons if c.status == "missing")
    compared_count = len(comparisons) - missing_count

    summary_parts: list[str] = []
    if time_regs:
        summary_parts.append(
            f"🔴 {time_regs} time regression{'s' if time_regs != 1 else ''} detected"
        )
    if alloc_regs:
        summary_parts.append(
            f"🟠 {alloc_regs} allocation regression{'s' if alloc_regs != 1 else ''} detected"
        )
    if time_imps and alloc_imps:
        summary_parts.append(
            f"🟢 {time_imps} time improvement{'s' if time_imps != 1 else ''} & "
            f"{alloc_imps} allocation improvement{'s' if alloc_imps != 1 else ''}"
        )
    elif time_imps:
        summary_parts.append(
            f"🟢 {time_imps} time improvement{'s' if time_imps != 1 else ''}"
        )
    elif alloc_imps:
        summary_parts.append(
            f"🟢 {alloc_imps} allocation improvement{'s' if alloc_imps != 1 else ''}"
        )
    if not summary_parts and compared_count > 0:
        summary_parts.append("⚪ No significant performance regressions detected")
    if missing_count:
        summary_parts.append(
            f"⚠️ {missing_count} benchmark{'s' if missing_count != 1 else ''} not compared"
        )
    lines.append(f"**Summary:** {'; '.join(summary_parts)}")
    lines.append("")

    meta_parts: list[str] = []
    if base_sha:
        meta_parts.append(f"Base: `{_short_sha(base_sha)}`")
    if pr_sha:
        meta_parts.append(f"PR: `{_short_sha(pr_sha)}`")
    if profile:
        meta_parts.append(f"Profile: `{profile}`")

    sample_entry = next((c.pr or c.base for c in comparisons if c.pr or c.base), None)
    if (
        sample_entry is not None
        and sample_entry.forks is not None
        and sample_entry.warmup_iterations is not None
        and sample_entry.measurement_iterations is not None
    ):
        meta_parts.append(
            f"JMH: {sample_entry.forks}f × "
            f"({sample_entry.warmup_iterations}w + {sample_entry.measurement_iterations}m)"
        )
    meta_parts.append(f"Threshold: >{threshold_pct:.1f}% (α={alpha:g})")
    lines.append(" · ".join(meta_parts))
    lines.append("")

    has_javac = any(c.javac is not None for c in comparisons)
    has_alloc = any(
        (c.base is not None and c.base.alloc_mb is not None)
        or (c.pr is not None and c.pr.alloc_mb is not None)
        for c in comparisons
    )

    headers = ["Benchmark", "Base (ms)", "PR (ms)", "Δ Time"]
    alignments = ["---", "---:", "---:", "---:"]
    if has_javac:
        headers.append("NullAway-only (ms / Δ)")
        alignments.append("---:")
    if has_alloc:
        headers.extend(["Base Alloc (MB)", "PR Alloc (MB)", "Δ Alloc"])
        alignments.extend(["---:", "---:", "---:"])
    headers.extend(["p-value", "Status"])
    alignments.extend(["---:", "---"])

    lines.append("| " + " | ".join(headers) + " |")
    lines.append("| " + " | ".join(alignments) + " |")

    for comp in comparisons:
        time_bold = (
            comp.status in TIME_REGRESSION_STATUSES or comp.status in TIME_IMPROVEMENT_STATUSES
        )
        alloc_bold = (
            comp.status in ALLOC_REGRESSION_STATUSES or comp.status in ALLOC_IMPROVEMENT_STATUSES
        )
        row = [
            f"`{comp.display_name}`",
            _fmt_metric(comp.base.time_ms if comp.base else None),
            _fmt_metric(comp.pr.time_ms if comp.pr else None),
            _fmt_delta(comp.time_delta_pct, bold=time_bold),
        ]
        if has_javac:
            row.append(_fmt_nullaway_only(comp))
        if has_alloc:
            row.extend(
                [
                    _fmt_metric(comp.base.alloc_mb if comp.base else None),
                    _fmt_metric(comp.pr.alloc_mb if comp.pr else None),
                    _fmt_delta(comp.alloc_delta_pct, bold=alloc_bold),
                ]
            )
        p_sig = (
            comp.alloc_sig
            if comp.status in ("alloc_regression", "less_alloc") and comp.alloc_sig is not None
            else comp.time_sig
        )
        row.extend([_fmt_p_value(p_sig), comp.status_label])
        lines.append("| " + " | ".join(row) + " |")

    lines.append("")
    lines.append("<details>")
    lines.append("<summary>Methodology &amp; NullAway-OFF baseline</summary>")
    lines.append("")
    lines.append(
        "- **Units:** Compilation time in `ms/op` (lower is better); normalized GC allocation "
        "in `MB/op` (`1 MB = 10^6 B`, lower is better)."
    )
    lines.append(
        f"- **Significance:** {_format_significance_note(comparisons, threshold_pct, alpha)}"
    )
    if has_javac:
        lines.append(
            "- **NullAway-only overhead:** Estimated as `T_total − T_baseline`, where "
            "`T_baseline` is `javac + Error Prone (NullAway OFF)` (`nullAwayEnabled=false`) "
            "measured on the base checkout."
        )
        lines.append("")
        lines.append(
            "| Benchmark | javac + EP (NullAway OFF) (ms) | javac + EP (NullAway OFF) Alloc (MB) |"
        )
        lines.append("| --- | ---: | ---: |")
        for comp in comparisons:
            if comp.javac is not None:
                lines.append(
                    f"| `{comp.display_name}` | {_fmt_metric(comp.javac.time_ms)} | "
                    f"{_fmt_metric(comp.javac.alloc_mb)} |"
                )
    lines.append("")
    lines.append("</details>")
    return "\n".join(lines) + "\n"


def has_regression(comparisons: list[BenchmarkComparison]) -> bool:
    """Return True if any benchmark shows a time or allocation regression."""
    return any(c.status in REGRESSION_STATUSES for c in comparisons)


def main(argv: Optional[list[str]] = None) -> int:
    """CLI entry point for merging or comparing JMH JSON reports."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--merge-output",
        type=Path,
        default=None,
        help="Merge mode: write combined multi-fork JMH JSON array to this path",
    )
    parser.add_argument(
        "--merge-inputs",
        nargs="+",
        type=Path,
        default=None,
        help="Merge mode: one or more per-round JMH JSON files to combine",
    )
    parser.add_argument("--base", type=Path, default=None, help="Base JMH JSON results file")
    parser.add_argument("--pr", type=Path, default=None, help="PR JMH JSON results file")
    parser.add_argument(
        "--javac-baseline",
        type=Path,
        default=None,
        help="Optional javac + Error Prone (NullAway OFF) JMH JSON results file",
    )
    parser.add_argument("--base-sha", default=None, help="Base commit SHA for report metadata")
    parser.add_argument("--pr-sha", default=None, help="PR head commit SHA for report metadata")
    parser.add_argument("--profile", default=None, help="JMH profile name (e.g., pr, full, smoke)")
    parser.add_argument(
        "--threshold",
        type=float,
        default=2.0,
        help="Minimum percent change to flag (default: 2.0)",
    )
    parser.add_argument(
        "--alpha",
        type=float,
        default=0.05,
        help="Significance level alpha for Welch's t-test (default: 0.05)",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=None,
        help="Optional path to write Markdown output (prints to stdout if omitted)",
    )
    parser.add_argument(
        "--fail-on-regression",
        action="store_true",
        help="Exit with status 2 if a statistically significant regression is detected",
    )
    args = parser.parse_args(argv)

    if args.merge_output is not None or args.merge_inputs is not None:
        if args.merge_output is None or not args.merge_inputs:
            print("Error: --merge-output and --merge-inputs must be provided together", file=sys.stderr)
            return 1
        try:
            merged = merge_jmh_files(args.merge_inputs)
            args.merge_output.parent.mkdir(parents=True, exist_ok=True)
            args.merge_output.write_text(json.dumps(merged, indent=2) + "\n", encoding="utf-8")
        except (ValueError, OSError) as exc:
            print(f"Error: {exc}", file=sys.stderr)
            return 1
        return 0

    if args.base is None or args.pr is None:
        print("Error: --base and --pr are required unless using --merge-output", file=sys.stderr)
        return 1

    try:
        base_entries = load_jmh_file(args.base, nullaway_filter=True)
        pr_entries = load_jmh_file(args.pr, nullaway_filter=True)
        javac_entries: Optional[dict[str, BenchmarkEntry]] = None
        if args.javac_baseline is not None and args.javac_baseline.exists():
            raw_javac = args.javac_baseline.read_text(encoding="utf-8").strip()
            if raw_javac:
                javac_entries = load_jmh_file(args.javac_baseline, nullaway_filter=False)
    except ValueError as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1

    comparisons = compare_benchmarks(
        base_entries,
        pr_entries,
        javac_entries=javac_entries,
        threshold_pct=args.threshold,
        alpha=args.alpha,
    )
    compared_count = sum(1 for c in comparisons if c.status != "missing")
    if compared_count == 0:
        print(
            "Error: No benchmarks in common between base and PR results; refusing to report success.",
            file=sys.stderr,
        )
        return 1

    markdown = format_markdown(
        comparisons,
        base_sha=args.base_sha,
        pr_sha=args.pr_sha,
        profile=args.profile,
        threshold_pct=args.threshold,
        alpha=args.alpha,
    )

    if args.output is not None:
        args.output.write_text(markdown, encoding="utf-8")
    else:
        sys.stdout.write(markdown)

    if args.fail_on_regression and has_regression(comparisons):
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
