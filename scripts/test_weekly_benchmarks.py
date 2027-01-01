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

"""Unit tests for weekly benchmark matrix extraction and result formatting."""

from __future__ import annotations

import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import extract_third_party_matrix as matrix_mod
import format_weekly_benchmarks as format_mod


class ExtractThirdPartyMatrixTest(unittest.TestCase):
    def test_parses_real_continuous_integration_workflow(self) -> None:
        workflow_path = matrix_mod.default_workflow_path()
        entries = matrix_mod.parse_third_party_matrix(workflow_path)
        names = [entry["project"] for entry in entries]

        for required in (
            "caffeine",
            "reactor-core",
            "spring-framework",
            "calcite",
        ):
            self.assertIn(required, names)

        for entry in entries:
            self.assertTrue(entry["url"].startswith("https://"))
            self.assertEqual(len(entry["sha"]), 40)
            self.assertTrue(entry["branch"])
            self.assertTrue(entry["build"])

        selected = matrix_mod.select_projects(
            entries,
            requested=["calcite", "caffeine", "reactor-core", "spring-framework"],
        )
        self.assertEqual(
            [e["project"] for e in selected],
            ["calcite", "caffeine", "reactor-core", "spring-framework"],
        )
        for entry in selected:
            self.assertTrue(matrix_mod.is_gradle_build(entry["build"]))

    def test_select_projects_gradle_only_excludes_maven(self) -> None:
        entries = matrix_mod.parse_third_party_matrix(matrix_mod.default_workflow_path())
        gradle_entries = matrix_mod.select_projects(entries, gradle_only=True)
        gradle_names = {entry["project"] for entry in gradle_entries}
        self.assertIn("caffeine", gradle_names)
        self.assertIn("calcite", gradle_names)
        self.assertNotIn("spring-batch", gradle_names)
        self.assertNotIn("vavr", gradle_names)

    def test_select_projects_unknown_raises(self) -> None:
        entries = matrix_mod.parse_third_party_matrix(matrix_mod.default_workflow_path())
        with self.assertRaises(ValueError):
            matrix_mod.select_projects(entries, requested=["caffeine", "does-not-exist"])

    def test_parses_quoted_values_and_trailing_comments(self) -> None:
        sample = """
jobs:
  build:
    runs-on: ubuntu-latest
  compile-other-projects:
    strategy:
      fail-fast: false
      # Leading comment
      matrix:
        include:
          - project: 'demo-lib' # trailing comment after quoted scalar
            url: "https://github.com/example/demo-lib.git" # trailing comment
            branch: main # trailing comment after unquoted scalar
            sha: 0123456789abcdef0123456789abcdef01234567 # pinned commit
            build: "./gradlew --init-script use-snapshot.gradle.kts compileAllJava" # build cmd
    permissions:
      contents: read
"""
        entries = matrix_mod.parse_third_party_matrix_text(sample)
        self.assertEqual(len(entries), 1)
        self.assertEqual(entries[0]["project"], "demo-lib")
        self.assertEqual(entries[0]["url"], "https://github.com/example/demo-lib.git")
        self.assertEqual(entries[0]["branch"], "main")
        self.assertEqual(entries[0]["sha"], "0123456789abcdef0123456789abcdef01234567")
        self.assertEqual(
            entries[0]["build"],
            "./gradlew --init-script use-snapshot.gradle.kts compileAllJava",
        )

    def test_preserves_hash_inside_quoted_scalar(self) -> None:
        sample = """
jobs:
  compile-other-projects:
    strategy:
      matrix:
        include:
          - project: demo
            url: https://github.com/example/demo.git
            branch: main
            sha: 0123456789abcdef0123456789abcdef01234567
            build: "./gradlew -Ptag='a # b' compileAllJava" # comment
"""
        entries = matrix_mod.parse_third_party_matrix_text(sample)
        self.assertEqual(entries[0]["build"], "./gradlew -Ptag='a # b' compileAllJava")

    def test_rejects_block_scalar_indicators(self) -> None:
        for indicator in ("|", ">", "|-", ">-"):
            sample = f"""
jobs:
  compile-other-projects:
    strategy:
      matrix:
        include:
          - project: demo
            url: https://github.com/example/demo.git
            branch: main
            sha: 0123456789abcdef0123456789abcdef01234567
            build: {indicator}
              ./gradlew compileAllJava
"""
            with self.subTest(indicator=indicator):
                with self.assertRaises(ValueError):
                    matrix_mod.parse_third_party_matrix_text(sample)

    def test_invalid_sha_raises(self) -> None:
        sample = """
jobs:
  compile-other-projects:
    strategy:
      matrix:
        include:
          - project: demo
            url: https://github.com/example/demo.git
            branch: main
            sha: not-a-sha
            build: ./gradlew compileAllJava
"""
        with self.assertRaises(ValueError):
            matrix_mod.parse_third_party_matrix_text(sample)

    def test_cli_outputs_valid_json(self) -> None:
        proc = subprocess.run(
            [
                sys.executable,
                "-B",
                str(SCRIPTS_DIR / "extract_third_party_matrix.py"),
                "--projects",
                "caffeine,calcite",
            ],
            check=True,
            capture_output=True,
            text=True,
        )
        data = json.loads(proc.stdout)
        self.assertEqual([item["project"] for item in data], ["caffeine", "calcite"])


class FormatWeeklyBenchmarksTest(unittest.TestCase):
    def _sample_jmh_data(self) -> list[dict]:
        return [
            {
                "benchmark": "com.uber.nullaway.jmh.CaffeineBenchmark.compile",
                "mode": "avgt",
                "primaryMetric": {
                    "score": 842.5,
                    "scoreError": 12.25,
                    "scoreUnit": "ms/op",
                },
                "secondaryMetrics": {
                    "\u00b7gc.alloc.rate.norm": {
                        "score": 524288000.0,
                        "scoreError": 1048576.0,
                        "scoreUnit": "B/op",
                    }
                },
            },
            {
                "benchmark": "com.uber.nullaway.jmh.AutodisposeBenchmark.compile",
                "mode": "thrpt",
                "params": {"jspecify": "true"},
                "primaryMetric": {
                    "score": 2.0,
                    "scoreError": 0.1,
                    "scoreUnit": "ops/s",
                },
                "secondaryMetrics": {
                    "gc.alloc.rate.norm": {
                        "score": 262144.0,
                        "scoreError": "NaN",
                        "scoreUnit": "KB/op",
                    }
                },
            },
            {
                "benchmark": "com.uber.nullaway.jmh.DFlowMicroBenchmark.compile",
                "mode": "avgt",
                "primaryMetric": {
                    "score": 1500.0,
                    "scoreError": "NaN",
                    "scoreUnit": "us/op",
                },
            },
        ]

    def _sample_third_party_data(self, include_rss: bool = False) -> dict:
        caffeine_entry: dict = {
            "project": "caffeine",
            "commit": "ed4e7fd52f183c71dc79d02907d8a17b626ecfbf",
            "status": "ok",
            "with_nullaway_runs_s": [42.0, 42.5, 41.8],
            "without_nullaway_runs_s": [36.0, 36.2, 35.9],
            "with_nullaway_s": 42.0,
            "without_nullaway_s": 36.0,
            "overhead_s": 6.0,
            "overhead_pct": 16.67,
        }
        if include_rss:
            caffeine_entry["with_nullaway_peak_rss_mb"] = 1450.2
            caffeine_entry["without_nullaway_peak_rss_mb"] = 1320.4
        return {
            "schema_version": 1,
            "generated_at": "2027-01-03T04:15:00Z",
            "nullaway_commit": "0123456789abcdef0123456789abcdef01234567",
            "nullaway_version": "0.14.4-SNAPSHOT",
            "runs_per_config": 3,
            "projects": [
                caffeine_entry,
                {
                    "project": "calcite",
                    "commit": "a6341edadae6a485c42481fae2bd3f6ef22dde50",
                    "status": "failed",
                    "error": "Warm-up build failed",
                },
                {
                    "project": "vavr",
                    "commit": "56325ea8379d86ec18303d1edae41f67c5ced860",
                    "status": "skipped",
                    "error": "Non-Gradle build",
                },
            ],
        }

    def test_jmh_ms_and_ops_per_sec_conversion(self) -> None:
        parsed = format_mod.parse_jmh_results(self._sample_jmh_data())
        self.assertEqual(len(parsed), 3)

        caffeine = parsed[0]
        self.assertEqual(caffeine["name"], "CaffeineBenchmark.compile")
        self.assertAlmostEqual(caffeine["ms_per_op"], 842.5)
        self.assertAlmostEqual(caffeine["ms_per_op_error"], 12.25)
        self.assertAlmostEqual(caffeine["alloc_mb_per_op"], 500.0)
        self.assertAlmostEqual(caffeine["alloc_mb_per_op_error"], 1.0)

        autodispose = parsed[1]
        self.assertEqual(
            autodispose["name"],
            "AutodisposeBenchmark.compile (jspecify=true)",
        )
        # 2.0 ops/s -> 500.0 ms/op; error = 1000 * 0.1 / (2.0^2) = 25.0 ms/op
        self.assertAlmostEqual(autodispose["ms_per_op"], 500.0)
        self.assertAlmostEqual(autodispose["ms_per_op_error"], 25.0)
        self.assertAlmostEqual(autodispose["alloc_mb_per_op"], 256.0)
        self.assertIsNone(autodispose["alloc_mb_per_op_error"])

        dflow = parsed[2]
        self.assertAlmostEqual(dflow["ms_per_op"], 1.5)
        self.assertIsNone(dflow["ms_per_op_error"])
        self.assertIsNone(dflow["alloc_mb_per_op"])

    def test_trend_metrics_custom_smaller_is_better_schema(self) -> None:
        jmh_entries = format_mod.parse_jmh_results(self._sample_jmh_data())
        trend = format_mod.build_trend_metrics(jmh_entries, self._sample_third_party_data())

        by_name = {item["name"]: item for item in trend}
        self.assertEqual(by_name["JMH / CaffeineBenchmark.compile"]["unit"], "ms/op")
        self.assertEqual(by_name["JMH / CaffeineBenchmark.compile"]["value"], 842.5)
        self.assertIn("range", by_name["JMH / CaffeineBenchmark.compile"])

        self.assertEqual(by_name["JMH / CaffeineBenchmark.compile (alloc)"]["unit"], "MB/op")
        self.assertEqual(by_name["JMH / CaffeineBenchmark.compile (alloc)"]["value"], 500.0)

        self.assertEqual(
            by_name["JMH / AutodisposeBenchmark.compile (jspecify=true)"]["value"],
            500.0,
        )
        self.assertNotIn("range", by_name["JMH / DFlowMicroBenchmark.compile"])

        self.assertEqual(
            by_name["Third-Party / caffeine (NullAway build overhead %)"]["value"],
            16.67,
        )
        self.assertEqual(
            by_name["Third-Party / caffeine (NullAway build overhead s)"]["value"],
            6.0,
        )
        self.assertEqual(
            by_name["Third-Party / caffeine (with NullAway)"]["value"],
            42.0,
        )
        # Peak RSS is omitted unless explicitly provided.
        self.assertNotIn("Third-Party / caffeine (peak RSS)", by_name)

        # Failed and skipped projects must not pollute trend metrics.
        for name in by_name:
            self.assertNotIn("calcite", name)
            self.assertNotIn("vavr", name)

        for item in trend:
            self.assertIsInstance(item["name"], str)
            self.assertIsInstance(item["unit"], str)
            self.assertIsInstance(item["value"], (int, float))

    def test_markdown_summary_without_and_with_optional_rss(self) -> None:
        jmh_entries = format_mod.parse_jmh_results(self._sample_jmh_data())
        md = format_mod.render_markdown_summary(jmh_entries, self._sample_third_party_data())
        self.assertIn("NullAway commit: `0123456789ab`", md)
        self.assertIn("| `CaffeineBenchmark.compile` | `avgt` | 842.50", md)
        self.assertIn("| `AutodisposeBenchmark.compile (jspecify=true)` | `thrpt` | 500.00", md)
        self.assertIn("| `caffeine` | `ed4e7fd` | 42.00 s | 36.00 s | +6.00 s (+16.7%) | OK |", md)
        self.assertNotIn("Peak RSS", md)
        self.assertIn("RequireExplicitNullMarking", md)
        self.assertIn("failed: Warm-up build failed", md)
        self.assertIn("skipped: Non-Gradle build", md)

        md_with_rss = format_mod.render_markdown_summary(
            jmh_entries, self._sample_third_party_data(include_rss=True)
        )
        self.assertIn("Peak RSS", md_with_rss)
        self.assertIn("1450.2 MB (base: 1320.4 MB)", md_with_rss)

    def test_cli_end_to_end_and_missing_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            jmh_file = tmp_path / "jmh.json"
            tp_file = tmp_path / "tp.json"
            md_out = tmp_path / "summary.md"
            trend_out = tmp_path / "trend.json"

            jmh_file.write_text(json.dumps(self._sample_jmh_data()), encoding="utf-8")
            tp_file.write_text(json.dumps(self._sample_third_party_data()), encoding="utf-8")

            subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(SCRIPTS_DIR / "format_weekly_benchmarks.py"),
                    "--jmh-json",
                    str(jmh_file),
                    "--third-party-json",
                    str(tp_file),
                    "--markdown-out",
                    str(md_out),
                    "--trend-out",
                    str(trend_out),
                ],
                check=True,
            )

            self.assertIn("CaffeineBenchmark.compile", md_out.read_text(encoding="utf-8"))
            trend = json.loads(trend_out.read_text(encoding="utf-8"))
            self.assertGreater(len(trend), 0)

            # Missing inputs should still succeed gracefully.
            empty_md = tmp_path / "empty.md"
            empty_trend = tmp_path / "empty_trend.json"
            subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(SCRIPTS_DIR / "format_weekly_benchmarks.py"),
                    "--jmh-json",
                    str(tmp_path / "missing_jmh.json"),
                    "--third-party-json",
                    str(tmp_path / "missing_tp.json"),
                    "--markdown-out",
                    str(empty_md),
                    "--trend-out",
                    str(empty_trend),
                ],
                check=True,
            )
            self.assertIn("were not run", empty_md.read_text(encoding="utf-8"))
            self.assertEqual(json.loads(empty_trend.read_text(encoding="utf-8")), [])

    def test_cli_truncated_json_renders_other_half_and_exits_nonzero(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            truncated_jmh = tmp_path / "jmh.json"
            valid_tp = tmp_path / "tp.json"
            md_out = tmp_path / "summary.md"
            trend_out = tmp_path / "trend.json"

            truncated_jmh.write_text('[{"benchmark": "broken"', encoding="utf-8")
            valid_tp.write_text(json.dumps(self._sample_third_party_data()), encoding="utf-8")

            proc = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(SCRIPTS_DIR / "format_weekly_benchmarks.py"),
                    "--jmh-json",
                    str(truncated_jmh),
                    "--third-party-json",
                    str(valid_tp),
                    "--markdown-out",
                    str(md_out),
                    "--trend-out",
                    str(trend_out),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("Invalid JSON in jmh.json", proc.stderr)

            summary = md_out.read_text(encoding="utf-8")
            self.assertIn("Failed to parse JMH JSON results", summary)
            self.assertIn("| `caffeine` | `ed4e7fd` | 42.00 s |", summary)

            trend = json.loads(trend_out.read_text(encoding="utf-8"))
            self.assertTrue(any("caffeine" in item["name"] for item in trend))


if __name__ == "__main__":
    unittest.main()
