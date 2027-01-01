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

"""Unit tests for scripts/compare_jmh.py."""

import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import compare_jmh


def _make_entry(
    benchmark: str,
    raw_time_forks: list[list[float]],
    raw_alloc_forks: list[list[float]] | None = None,
    *,
    nullaway_enabled: str | None = "true",
    time_unit: str = "ms/op",
    alloc_unit: str = "B/op",
    score_error: float | str = 1.0,
    score_confidence: list[float | str] | None = None,
) -> dict:
    """Build a synthetic JMH JSON benchmark entry."""
    flat_time = [v for fork in raw_time_forks for v in fork]
    score = sum(flat_time) / len(flat_time)
    if score_confidence is None:
        if isinstance(score_error, (int, float)):
            score_confidence = [score - score_error, score + score_error]
        else:
            score_confidence = ["NaN", "NaN"]

    params = {}
    if nullaway_enabled is not None:
        params["nullAwayEnabled"] = nullaway_enabled

    secondary = {}
    if raw_alloc_forks is not None:
        flat_alloc = [v for fork in raw_alloc_forks for v in fork]
        alloc_score = sum(flat_alloc) / len(flat_alloc)
        if isinstance(score_error, (int, float)):
            alloc_err: float | str = 1000.0
            alloc_conf: list[float | str] = [alloc_score - 1000.0, alloc_score + 1000.0]
        else:
            alloc_err = score_error
            alloc_conf = ["NaN", "NaN"]
        secondary["gc.alloc.rate.norm"] = {
            "score": alloc_score,
            "scoreError": alloc_err,
            "scoreConfidence": alloc_conf,
            "scoreUnit": alloc_unit,
            "rawData": raw_alloc_forks,
        }

    return {
        "jmhVersion": "1.37",
        "benchmark": benchmark,
        "mode": "avgt",
        "forks": len(raw_time_forks),
        "warmupIterations": 5,
        "measurementIterations": len(raw_time_forks[0]) if raw_time_forks else 0,
        "params": params,
        "primaryMetric": {
            "score": score,
            "scoreError": score_error,
            "scoreConfidence": score_confidence,
            "scoreUnit": time_unit,
            "rawData": raw_time_forks,
        },
        "secondaryMetrics": secondary,
    }


class TestWelchTTest(unittest.TestCase):
    def test_identical_samples(self) -> None:
        t_stat, df, p_val = compare_jmh.welch_t_test([10.0, 10.0, 10.0], [10.0, 10.0, 10.0])
        self.assertEqual(t_stat, 0.0)
        self.assertEqual(df, 4.0)
        self.assertEqual(p_val, 1.0)

    def test_known_critical_values(self) -> None:
        # For df=4, two-sided p=0.05 corresponds to |t| ~= 2.77645.
        base = [9.0, 10.0, 11.0]
        shift = 2.7764451051977987 * ((2.0 / 3.0) ** 0.5)
        pr = [x + shift for x in base]
        t_stat, df, p_val = compare_jmh.welch_t_test(base, pr)
        self.assertAlmostEqual(df, 4.0, places=5)
        self.assertAlmostEqual(t_stat, 2.7764451, places=5)
        self.assertAlmostEqual(p_val, 0.05, places=4)

    def test_large_significant_shift(self) -> None:
        _, _, p_val = compare_jmh.welch_t_test(
            [100.0, 100.5, 99.8, 100.2, 99.9],
            [106.0, 105.8, 106.3, 105.9, 106.1],
        )
        self.assertLess(p_val, 0.0001)


class TestForkMerging(unittest.TestCase):
    def test_merge_per_round_files_concatenates_forks(self) -> None:
        bench = "com.uber.nullaway.jmh.CaffeineBenchmark.compile"
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            r1 = tmp_path / "base_Caffeine_r1.json"
            r2 = tmp_path / "base_Caffeine_r2.json"
            r3 = tmp_path / "base_Caffeine_r3.json"
            merged_out = tmp_path / "base_results.json"

            r1.write_text(
                json.dumps([_make_entry(bench, [[500.0, 502.0]], [[100_000_000.0, 100_200_000.0]])]),
                encoding="utf-8",
            )
            r2.write_text(
                json.dumps([_make_entry(bench, [[504.0, 506.0]], [[101_000_000.0, 101_200_000.0]])]),
                encoding="utf-8",
            )
            r3.write_text(
                json.dumps([_make_entry(bench, [[498.0, 500.0]], [[99_000_000.0, 99_200_000.0]])]),
                encoding="utf-8",
            )

            rc = compare_jmh.main(
                [
                    "--merge-output",
                    str(merged_out),
                    "--merge-inputs",
                    str(r1),
                    str(r2),
                    str(r3),
                ]
            )
            self.assertEqual(rc, 0)
            decoded = json.loads(merged_out.read_text(encoding="utf-8"))
            self.assertEqual(len(decoded), 1)
            entry = decoded[0]
            self.assertEqual(entry["forks"], 3)
            self.assertEqual(len(entry["primaryMetric"]["rawData"]), 3)
            self.assertAlmostEqual(entry["primaryMetric"]["score"], 501.6666667, places=4)
            self.assertIsInstance(entry["primaryMetric"]["scoreError"], float)
            alloc = entry["secondaryMetrics"]["gc.alloc.rate.norm"]
            self.assertEqual(len(alloc["rawData"]), 3)
            self.assertAlmostEqual(alloc["score"], 100_100_000.0, places=1)

            # Verify merged output feeds directly into Welch's t-test with 3 forks
            parsed = compare_jmh.load_jmh_file(merged_out, nullaway_filter=True)
            self.assertEqual(len(parsed[bench].time_ms.fork_means), 3)

    def test_merge_keeps_distinct_params_and_benchmarks_separate(self) -> None:
        b1 = "com.uber.nullaway.jmh.CaffeineBenchmark.compile"
        b2 = "com.uber.nullaway.jmh.AutodisposeBenchmark.compile"
        merged = compare_jmh.merge_jmh_entries(
            [
                _make_entry(b1, [[500.0, 501.0]], nullaway_enabled="true"),
                _make_entry(b1, [[300.0, 301.0]], nullaway_enabled="false"),
                _make_entry(b1, [[502.0, 503.0]], nullaway_enabled="true"),
                _make_entry(b2, [[120.0, 121.0]], nullaway_enabled="true"),
            ]
        )
        self.assertEqual(len(merged), 3)
        by_key = {(e["benchmark"], e["params"]["nullAwayEnabled"]): e for e in merged}
        self.assertEqual(by_key[(b1, "true")]["forks"], 2)
        self.assertEqual(by_key[(b1, "false")]["forks"], 1)
        self.assertEqual(by_key[(b2, "true")]["forks"], 1)

    def test_merge_rejects_mismatched_units_and_empty_inputs(self) -> None:
        bench = "com.uber.nullaway.jmh.CaffeineBenchmark.compile"
        with self.assertRaises(ValueError):
            compare_jmh.merge_jmh_entries(
                [
                    _make_entry(bench, [[500.0]], time_unit="ms/op"),
                    _make_entry(bench, [[0.5]], time_unit="s/op"),
                ]
            )
        with self.assertRaises(ValueError):
            compare_jmh.merge_jmh_entries([])


class TestCompareJmh(unittest.TestCase):
    def test_standard_diff_and_nullaway_only(self) -> None:
        bench = "com.uber.nullaway.jmh.CaffeineBenchmark.compile"
        base = compare_jmh.parse_jmh_json(
            [
                _make_entry(
                    bench,
                    [[500.0, 501.0], [499.0, 500.0], [500.5, 499.5]],
                    [[100_000_000.0, 100_100_000.0], [99_900_000.0, 100_000_000.0], [100_000_000.0, 100_000_000.0]],
                )
            ],
            nullaway_filter=True,
        )
        pr = compare_jmh.parse_jmh_json(
            [
                _make_entry(
                    bench,
                    [[450.0, 451.0], [449.0, 450.0], [450.5, 449.5]],
                    [[90_000_000.0, 90_100_000.0], [89_900_000.0, 90_000_000.0], [90_000_000.0, 90_000_000.0]],
                )
            ],
            nullaway_filter=True,
        )
        javac = compare_jmh.parse_jmh_json(
            [
                _make_entry(
                    bench,
                    [[300.0, 300.0], [300.0, 300.0], [300.0, 300.0]],
                    [[60_000_000.0, 60_000_000.0], [60_000_000.0, 60_000_000.0], [60_000_000.0, 60_000_000.0]],
                    nullaway_enabled="false",
                )
            ],
            nullaway_filter=False,
        )

        comparisons = compare_jmh.compare_benchmarks(base, pr, javac_entries=javac)
        self.assertEqual(len(comparisons), 1)
        c = comparisons[0]
        self.assertEqual(c.display_name, "CaffeineBenchmark")
        self.assertAlmostEqual(c.time_delta_pct, -10.0, places=2)
        self.assertAlmostEqual(c.alloc_delta_pct, -10.0, places=2)
        # Base NullAway-only = 500 - 300 = 200ms; PR NullAway-only = 450 - 300 = 150ms -> -25%
        self.assertAlmostEqual(c.base_nullaway_ms, 200.0, places=2)
        self.assertAlmostEqual(c.pr_nullaway_ms, 150.0, places=2)
        self.assertAlmostEqual(c.nullaway_delta_pct, -25.0, places=2)
        # Both time and allocation improved significantly (M2)
        self.assertEqual(c.status, "faster_and_less_alloc")
        self.assertEqual(c.status_label, "🟢 Faster + Less alloc")
        self.assertFalse(compare_jmh.has_regression(comparisons))

        md = compare_jmh.format_markdown(
            comparisons,
            base_sha="0123456789abcdef0123456789abcdef01234567",
            pr_sha="fedcba9876543210fedcba9876543210fedcba98",
            profile="pr",
        )
        self.assertIn("CaffeineBenchmark", md)
        self.assertIn("Base: `01234567`", md)
        self.assertIn("PR: `fedcba98`", md)
        self.assertIn("Profile: `pr`", md)
        self.assertIn("200.0 → 150.0 (-25.0%)", md)
        self.assertIn("🟢 Faster + Less alloc", md)
        self.assertIn("1 time improvement & 1 allocation improvement", md)
        self.assertIn("javac + Error Prone (NullAway OFF)", md)
        self.assertIn("Two-sided Welch's t-test on per-fork means", md)

    def test_combined_time_and_alloc_regression(self) -> None:
        bench = "com.uber.nullaway.jmh.NullawayReleaseBenchmark.compile"
        base = compare_jmh.parse_jmh_json(
            [
                _make_entry(
                    bench,
                    [[800.0, 802.0], [799.0, 801.0], [800.5, 799.5]],
                    [[200_000_000.0, 200_100_000.0], [199_900_000.0, 200_000_000.0], [200_000_000.0, 200_000_000.0]],
                )
            ],
            nullaway_filter=True,
        )
        pr = compare_jmh.parse_jmh_json(
            [
                _make_entry(
                    bench,
                    [[850.0, 852.0], [849.0, 851.0], [850.5, 849.5]],
                    [[220_000_000.0, 220_100_000.0], [219_900_000.0, 220_000_000.0], [220_000_000.0, 220_000_000.0]],
                )
            ],
            nullaway_filter=True,
        )

        comparisons = compare_jmh.compare_benchmarks(base, pr)
        self.assertEqual(comparisons[0].status, "time_and_alloc_regression")
        self.assertEqual(comparisons[0].status_label, "🔴 Time + Alloc regression")
        self.assertTrue(compare_jmh.has_regression(comparisons))
        md = compare_jmh.format_markdown(comparisons)
        self.assertIn("🔴 1 time regression detected", md)
        self.assertIn("🟠 1 allocation regression detected", md)

    def test_regression_detection(self) -> None:
        bench = "com.uber.nullaway.jmh.NullawayReleaseBenchmark.compile"
        base = compare_jmh.parse_jmh_json(
            [_make_entry(bench, [[800.0, 802.0], [799.0, 801.0], [800.5, 799.5]])],
            nullaway_filter=True,
        )
        pr = compare_jmh.parse_jmh_json(
            [_make_entry(bench, [[840.0, 842.0], [839.0, 841.0], [840.5, 839.5]])],
            nullaway_filter=True,
        )

        comparisons = compare_jmh.compare_benchmarks(base, pr)
        self.assertEqual(comparisons[0].status, "regression")
        self.assertEqual(comparisons[0].status_label, "🔴 Regression")
        self.assertTrue(compare_jmh.has_regression(comparisons))

    def test_noise_and_no_change(self) -> None:
        bench = "com.uber.nullaway.jmh.AutodisposeBenchmark.compile"
        # High variance across forks so +4% difference is NOT statistically significant
        base = compare_jmh.parse_jmh_json(
            [_make_entry(bench, [[90.0, 90.0], [100.0, 100.0], [110.0, 110.0]])],
            nullaway_filter=True,
        )
        pr = compare_jmh.parse_jmh_json(
            [_make_entry(bench, [[94.0, 94.0], [104.0, 104.0], [114.0, 114.0]])],
            nullaway_filter=True,
        )

        comparisons = compare_jmh.compare_benchmarks(base, pr)
        self.assertEqual(comparisons[0].status, "no_change")
        self.assertEqual(comparisons[0].status_label, "⚪ Noise (not sig.)")
        self.assertFalse(compare_jmh.has_regression(comparisons))

        # Small change (<2%) even with low variance is also no_change
        base_tight = compare_jmh.parse_jmh_json(
            [_make_entry(bench, [[100.0, 100.0], [100.1, 100.1], [99.9, 99.9]])],
            nullaway_filter=True,
        )
        pr_tight = compare_jmh.parse_jmh_json(
            [_make_entry(bench, [[100.8, 100.8], [100.9, 100.9], [100.7, 100.7]])],
            nullaway_filter=True,
        )
        tight_comp = compare_jmh.compare_benchmarks(base_tight, pr_tight)
        self.assertEqual(tight_comp[0].status, "no_change")
        self.assertEqual(tight_comp[0].status_label, "⚪ No significant change")

    def test_missing_baseline_and_single_fork_smoke(self) -> None:
        bench = "com.uber.nullaway.jmh.DFlowMicroBenchmark.compile"
        base = compare_jmh.parse_jmh_json(
            [
                _make_entry(
                    bench,
                    [[50.0, 51.0]],
                    [[10_000_000.0, 10_200_000.0]],
                    score_error="NaN",
                    score_confidence=["NaN", "NaN"],
                )
            ],
            nullaway_filter=True,
        )
        pr = compare_jmh.parse_jmh_json(
            [
                _make_entry(
                    bench,
                    [[55.0, 56.0]],
                    [[11_000_000.0, 11_200_000.0]],
                    score_error="NaN",
                    score_confidence=["NaN", "NaN"],
                )
            ],
            nullaway_filter=True,
        )

        comparisons = compare_jmh.compare_benchmarks(base, pr, javac_entries=None)
        self.assertEqual(comparisons[0].status, "no_change")
        self.assertEqual(comparisons[0].status_label, "⚪ Insufficient samples")
        self.assertIsNone(comparisons[0].base_nullaway_ms)

        md = compare_jmh.format_markdown(comparisons, profile="smoke")
        self.assertNotIn("NullAway-only (ms / Δ)", md)
        self.assertIn("⚪ Insufficient samples", md)
        self.assertIn("Insufficient forks/samples for statistical significance testing", md)

    def test_allocation_only_regression(self) -> None:
        bench = "com.uber.nullaway.jmh.CaffeineBenchmark.compile"
        base = compare_jmh.parse_jmh_json(
            [
                _make_entry(
                    bench,
                    [[500.0, 500.5], [499.5, 500.0], [500.2, 499.8]],
                    [[100_000_000.0, 100_000_000.0], [100_100_000.0, 99_900_000.0], [100_050_000.0, 99_950_000.0]],
                )
            ],
            nullaway_filter=True,
        )
        pr = compare_jmh.parse_jmh_json(
            [
                _make_entry(
                    bench,
                    [[502.0, 502.5], [501.5, 502.0], [502.2, 501.8]],
                    [[115_000_000.0, 115_000_000.0], [115_100_000.0, 114_900_000.0], [115_050_000.0, 114_950_000.0]],
                )
            ],
            nullaway_filter=True,
        )

        comparisons = compare_jmh.compare_benchmarks(base, pr)
        self.assertEqual(comparisons[0].status, "alloc_regression")
        self.assertEqual(comparisons[0].status_label, "🟠 Alloc regression")
        self.assertAlmostEqual(comparisons[0].alloc_delta_pct, 15.0, places=2)
        self.assertTrue(compare_jmh.has_regression(comparisons))

    def test_missing_benchmarks_summary_and_zero_common_error(self) -> None:
        common = "com.uber.nullaway.jmh.CaffeineBenchmark.compile"
        old = "com.uber.nullaway.jmh.OldBenchmark.compile"
        new = "com.uber.nullaway.jmh.NewBenchmark.compile"

        # Partial overlap: summary flags the 2 uncompared benchmarks (I2)
        base = compare_jmh.parse_jmh_json(
            [
                _make_entry(common, [[100.0, 100.0], [100.2, 99.8]]),
                _make_entry(old, [[10.0, 10.0], [10.0, 10.0]]),
            ],
            nullaway_filter=True,
        )
        pr = compare_jmh.parse_jmh_json(
            [
                _make_entry(common, [[100.1, 100.1], [100.0, 99.9]]),
                _make_entry(new, [[20.0, 20.0], [20.0, 20.0]]),
            ],
            nullaway_filter=True,
        )
        comparisons = compare_jmh.compare_benchmarks(base, pr)
        by_name = {c.display_name: c for c in comparisons}
        self.assertEqual(by_name["NewBenchmark"].status_label, "🆕 New in PR")
        self.assertEqual(by_name["OldBenchmark"].status_label, "➖ Removed in PR")
        md = compare_jmh.format_markdown(comparisons)
        self.assertIn("⚠️ 2 benchmarks not compared", md)

        # Zero benchmarks in common: CLI must exit non-zero (I2)
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            base_file = tmp_path / "base.json"
            pr_file = tmp_path / "pr.json"
            base_file.write_text(json.dumps([_make_entry(old, [[10.0, 10.0]])]), encoding="utf-8")
            pr_file.write_text(json.dumps([_make_entry(new, [[20.0, 20.0]])]), encoding="utf-8")
            stderr = io.StringIO()
            with patch("sys.stderr", stderr):
                rc = compare_jmh.main(["--base", str(base_file), "--pr", str(pr_file)])
            self.assertEqual(rc, 1)
            self.assertIn("No benchmarks in common", stderr.getvalue())

    def test_malformed_and_empty_handling(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            empty_file = tmp_path / "empty.json"
            empty_file.write_text("", encoding="utf-8")
            with self.assertRaises(ValueError):
                compare_jmh.load_jmh_file(empty_file)

            bad_json = tmp_path / "bad.json"
            bad_json.write_text("{not valid json", encoding="utf-8")
            with self.assertRaises(ValueError):
                compare_jmh.load_jmh_file(bad_json)

            not_list = tmp_path / "obj.json"
            not_list.write_text("{}", encoding="utf-8")
            with self.assertRaises(ValueError):
                compare_jmh.load_jmh_file(not_list)

            missing_metric = tmp_path / "missing.json"
            missing_metric.write_text(json.dumps([{"benchmark": "foo"}]), encoding="utf-8")
            with self.assertRaises(ValueError):
                compare_jmh.load_jmh_file(missing_metric)

            # Empty arrays in both base and PR have zero benchmarks in common -> exit 1 (I2)
            empty_list = tmp_path / "empty_list.json"
            empty_list.write_text("[]", encoding="utf-8")
            stderr = io.StringIO()
            with patch("sys.stderr", stderr):
                rc = compare_jmh.main(["--base", str(empty_list), "--pr", str(empty_list)])
            self.assertEqual(rc, 1)
            self.assertIn("No benchmarks in common", stderr.getvalue())

            stderr = io.StringIO()
            with patch("sys.stderr", stderr):
                rc = compare_jmh.main(["--base", str(bad_json), "--pr", str(empty_list)])
            self.assertEqual(rc, 1)
            self.assertIn("Error:", stderr.getvalue())

    def test_cli_fail_on_regression_and_output_file(self) -> None:
        bench = "com.uber.nullaway.jmh.DFlowMicroBenchmark.compile"
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            base_file = tmp_path / "base.json"
            pr_file = tmp_path / "pr.json"
            out_file = tmp_path / "report.md"
            base_file.write_text(
                json.dumps([_make_entry(bench, [[100.0, 100.0], [100.2, 99.8], [100.1, 99.9]])]),
                encoding="utf-8",
            )
            pr_file.write_text(
                json.dumps([_make_entry(bench, [[110.0, 110.0], [110.2, 109.8], [110.1, 109.9]])]),
                encoding="utf-8",
            )
            rc = compare_jmh.main(
                [
                    "--base",
                    str(base_file),
                    "--pr",
                    str(pr_file),
                    "--output",
                    str(out_file),
                    "--fail-on-regression",
                ]
            )
            self.assertEqual(rc, 2)
            report = out_file.read_text(encoding="utf-8")
            self.assertIn("🔴 Regression", report)

    def test_ci_non_overlap_fallback_and_units(self) -> None:
        bench = "com.uber.nullaway.jmh.CaffeineBenchmark.compile"
        # Single fork with explicit non-overlapping confidence intervals in s/op and KB/op
        base = compare_jmh.parse_jmh_json(
            [
                _make_entry(
                    bench,
                    [[0.500, 0.502]],
                    [[100_000.0, 100_100.0]],
                    time_unit="s/op",
                    alloc_unit="KB/op",
                    score_error=0.005,
                    score_confidence=[0.495, 0.505],
                )
            ],
            nullaway_filter=True,
        )
        pr = compare_jmh.parse_jmh_json(
            [
                _make_entry(
                    bench,
                    [[0.550, 0.552]],
                    [[100_000.0, 100_100.0]],
                    time_unit="s/op",
                    alloc_unit="KB/op",
                    score_error=0.005,
                    score_confidence=[0.545, 0.555],
                )
            ],
            nullaway_filter=True,
        )
        comparisons = compare_jmh.compare_benchmarks(base, pr)
        self.assertEqual(comparisons[0].status, "regression")
        self.assertEqual(comparisons[0].time_sig.method, "ci_non_overlap")
        self.assertAlmostEqual(comparisons[0].base.time_ms.score, 501.0, places=2)
        self.assertAlmostEqual(comparisons[0].base.alloc_mb.score, 100.05, places=2)
        md = compare_jmh.format_markdown(comparisons)
        # Methodology footnote reflects CI non-overlap fallback (M3)
        self.assertIn("99.9% confidence-interval non-overlap fallback", md)

    def test_negative_nullaway_overhead_guard_both_sides(self) -> None:
        bench = "com.uber.nullaway.jmh.DFlowMicroBenchmark.compile"
        # Case 1: base overhead <= 0
        base = compare_jmh.parse_jmh_json(
            [_make_entry(bench, [[38.0, 38.5], [38.2, 38.1]])],
            nullaway_filter=True,
        )
        pr = compare_jmh.parse_jmh_json(
            [_make_entry(bench, [[45.1, 45.4], [45.3, 45.0]])],
            nullaway_filter=True,
        )
        javac = compare_jmh.parse_jmh_json(
            [_make_entry(bench, [[40.0, 40.2], [40.1, 40.0]], nullaway_enabled="false")],
            nullaway_filter=False,
        )
        comp_base_neg = compare_jmh.compare_benchmarks(base, pr, javac_entries=javac)
        self.assertIsNone(comp_base_neg[0].base_nullaway_ms)
        self.assertIsNone(comp_base_neg[0].pr_nullaway_ms)
        self.assertIsNone(comp_base_neg[0].nullaway_delta_pct)

        # Case 2: base overhead > 0, but PR overhead <= 0 (M1)
        base_pos = compare_jmh.parse_jmh_json(
            [_make_entry(bench, [[45.0, 45.5], [45.2, 45.1]])],
            nullaway_filter=True,
        )
        pr_neg = compare_jmh.parse_jmh_json(
            [_make_entry(bench, [[39.0, 39.2], [39.1, 39.0]])],
            nullaway_filter=True,
        )
        comp_pr_neg = compare_jmh.compare_benchmarks(base_pos, pr_neg, javac_entries=javac)
        self.assertIsNone(comp_pr_neg[0].base_nullaway_ms)
        self.assertIsNone(comp_pr_neg[0].pr_nullaway_ms)
        self.assertIsNone(comp_pr_neg[0].nullaway_delta_pct)


if __name__ == "__main__":
    unittest.main()
