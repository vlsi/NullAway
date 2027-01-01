/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.uber.nullaway.perf;

import static com.google.common.truth.Truth.assertWithMessage;

import com.sun.management.ThreadMXBean;
import com.uber.nullaway.dataflow.DataFlowTestListeners;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Deterministic work-counter and allocation-scaling measurement utilities for NullAway performance
 * regression tests.
 */
final class PerfMeasurementSupport {

  private static final int WARMUP_RUNS = 2;
  private static final int MEASURED_RUNS = 2;

  private PerfMeasurementSupport() {}

  /**
   * Recorded CFG builds and dataflow analysis executions during a single NullAway compilation.
   *
   * @param cfgBuildLabels ordered labels for every CFG build
   * @param analysisRunLabels ordered labels for every dataflow analysis run
   */
  record WorkCounts(List<String> cfgBuildLabels, List<String> analysisRunLabels) {

    int totalCfgBuilds() {
      return cfgBuildLabels.size();
    }

    int totalAnalysisRuns() {
      return analysisRunLabels.size();
    }

    int cfgBuildsFor(String label) {
      return Collections.frequency(cfgBuildLabels, label);
    }

    int analysisRunsFor(String label) {
      return Collections.frequency(analysisRunLabels, label);
    }

    String summary() {
      return String.format(
          Locale.ROOT,
          "cfgBuilds=%d %s, analysisRuns=%d %s",
          totalCfgBuilds(),
          cfgBuildLabels,
          totalAnalysisRuns(),
          analysisRunLabels);
    }
  }

  /**
   * Measured thread-allocated bytes at three geometric input sizes ({@code N}, {@code 2N}, {@code
   * 4N}) and their incremental scaling ratio {@code (alloc(4N) - alloc(2N)) / (alloc(2N) -
   * alloc(N))}. Subtracting adjacent sizes cancels fixed javac/Error Prone baseline allocations so
   * linear growth yields ~2.0x and quadratic growth yields ~4.0x.
   */
  private record IncrementalAllocationScaling(
      int sizeN, long bytesN, int size2N, long bytes2N, int size4N, long bytes4N) {

    long firstDelta() {
      return bytes2N - bytesN;
    }

    long secondDelta() {
      return bytes4N - bytes2N;
    }

    double incrementalRatio() {
      return (double) secondDelta() / (double) firstDelta();
    }

    String summary(String scenario) {
      return String.format(
          Locale.ROOT,
          "%s: size %d -> %,d B, size %d -> %,d B (+%,d B), size %d -> %,d B (+%,d B),"
              + " incremental ratio = %.2fx",
          scenario,
          sizeN,
          bytesN,
          size2N,
          bytes2N,
          firstDelta(),
          size4N,
          bytes4N,
          secondDelta(),
          incrementalRatio());
    }
  }

  /**
   * Executes {@code compilation} while recording every CFG build and dataflow analysis run. Any
   * previously installed listeners are restored before returning, even if {@code compilation}
   * throws.
   *
   * @param compilation compilation task to execute once
   * @return recorded CFG build and dataflow analysis counts
   */
  static WorkCounts measureWork(Runnable compilation) {
    List<String> cfgBuilds = Collections.synchronizedList(new ArrayList<>());
    List<String> analysisRuns = Collections.synchronizedList(new ArrayList<>());
    DataFlowTestListeners.withListeners(
        path -> cfgBuilds.add(DataFlowTestListeners.label(path)),
        ast -> analysisRuns.add(DataFlowTestListeners.label(ast)),
        compilation);
    return new WorkCounts(List.copyOf(cfgBuilds), List.copyOf(analysisRuns));
  }

  /**
   * Asserts exact total CFG builds and dataflow analysis runs for a scenario.
   *
   * @param scenario human-readable description of the regression test
   * @param actual measured work counts
   * @param expectedCfgBuilds expected total CFG builds
   * @param expectedAnalysisRuns expected total dataflow analysis runs
   */
  static void assertExactTotalWork(
      String scenario, WorkCounts actual, int expectedCfgBuilds, int expectedAnalysisRuns) {
    assertWithMessage(
            "%s: total CFG builds actual=%s vs budget=%s (%s)",
            scenario, actual.totalCfgBuilds(), expectedCfgBuilds, actual.summary())
        .that(actual.totalCfgBuilds())
        .isEqualTo(expectedCfgBuilds);
    assertWithMessage(
            "%s: total dataflow analysis runs actual=%s vs budget=%s (%s)",
            scenario, actual.totalAnalysisRuns(), expectedAnalysisRuns, actual.summary())
        .that(actual.totalAnalysisRuns())
        .isEqualTo(expectedAnalysisRuns);
  }

  /**
   * Asserts exact CFG builds and dataflow analysis runs for one method, lambda, or initializer
   * label.
   *
   * @param scenario human-readable description of the regression test
   * @param actual measured work counts
   * @param label method name, {@code lambda <param>}, or {@code initializer}
   * @param expectedCfgBuilds expected CFG builds for {@code label}
   * @param expectedAnalysisRuns expected dataflow analysis runs for {@code label}
   */
  static void assertExactWorkFor(
      String scenario,
      WorkCounts actual,
      String label,
      int expectedCfgBuilds,
      int expectedAnalysisRuns) {
    assertWithMessage(
            "%s: CFG builds for '%s' actual=%s vs budget=%s (%s)",
            scenario, label, actual.cfgBuildsFor(label), expectedCfgBuilds, actual.summary())
        .that(actual.cfgBuildsFor(label))
        .isEqualTo(expectedCfgBuilds);
    assertWithMessage(
            "%s: dataflow analysis runs for '%s' actual=%s vs budget=%s (%s)",
            scenario, label, actual.analysisRunsFor(label), expectedAnalysisRuns, actual.summary())
        .that(actual.analysisRunsFor(label))
        .isEqualTo(expectedAnalysisRuns);
  }

  /**
   * Asserts that CFG builds and dataflow analysis runs for one label stay within tight bounds.
   *
   * @param scenario human-readable description of the regression test
   * @param actual measured work counts
   * @param label method name, {@code lambda <param>}, or {@code initializer}
   * @param minCfgBuilds minimum expected CFG builds (ensures the code was analyzed)
   * @param maxCfgBuilds maximum allowed CFG builds
   * @param minAnalysisRuns minimum expected dataflow analysis runs
   * @param maxAnalysisRuns maximum allowed dataflow analysis runs
   */
  static void assertBoundedWorkFor(
      String scenario,
      WorkCounts actual,
      String label,
      int minCfgBuilds,
      int maxCfgBuilds,
      int minAnalysisRuns,
      int maxAnalysisRuns) {
    assertWithMessage(
            "%s: CFG builds for '%s' actual=%s vs budget=[%s..%s] (%s)",
            scenario,
            label,
            actual.cfgBuildsFor(label),
            minCfgBuilds,
            maxCfgBuilds,
            actual.summary())
        .that(actual.cfgBuildsFor(label))
        .isAtLeast(minCfgBuilds);
    assertWithMessage(
            "%s: CFG builds for '%s' actual=%s vs budget=[%s..%s] (%s)",
            scenario,
            label,
            actual.cfgBuildsFor(label),
            minCfgBuilds,
            maxCfgBuilds,
            actual.summary())
        .that(actual.cfgBuildsFor(label))
        .isAtMost(maxCfgBuilds);
    assertWithMessage(
            "%s: dataflow analysis runs for '%s' actual=%s vs budget=[%s..%s] (%s)",
            scenario,
            label,
            actual.analysisRunsFor(label),
            minAnalysisRuns,
            maxAnalysisRuns,
            actual.summary())
        .that(actual.analysisRunsFor(label))
        .isAtLeast(minAnalysisRuns);
    assertWithMessage(
            "%s: dataflow analysis runs for '%s' actual=%s vs budget=[%s..%s] (%s)",
            scenario,
            label,
            actual.analysisRunsFor(label),
            minAnalysisRuns,
            maxAnalysisRuns,
            actual.summary())
        .that(actual.analysisRunsFor(label))
        .isAtMost(maxAnalysisRuns);
  }

  /**
   * Asserts that total CFG builds and dataflow analysis runs stay within tight bounds.
   *
   * @param scenario human-readable description of the regression test
   * @param actual measured work counts
   * @param maxCfgBuilds maximum allowed total CFG builds
   * @param maxAnalysisRuns maximum allowed total dataflow analysis runs
   */
  static void assertMaxTotalWork(
      String scenario, WorkCounts actual, int maxCfgBuilds, int maxAnalysisRuns) {
    assertWithMessage(
            "%s: total CFG builds actual=%s vs budget<=%s (%s)",
            scenario, actual.totalCfgBuilds(), maxCfgBuilds, actual.summary())
        .that(actual.totalCfgBuilds())
        .isAtMost(maxCfgBuilds);
    assertWithMessage(
            "%s: total dataflow analysis runs actual=%s vs budget<=%s (%s)",
            scenario, actual.totalAnalysisRuns(), maxAnalysisRuns, actual.summary())
        .that(actual.totalAnalysisRuns())
        .isAtMost(maxAnalysisRuns);
  }

  /**
   * Asserts that incremental thread-allocated bytes scale within {@code maxIncrementalRatio} across
   * three geometric input sizes ({@code sizeN}, {@code size2N}, {@code size4N}): {@code
   * (alloc(size4N) - alloc(size2N)) / (alloc(size2N) - alloc(sizeN)) <= maxIncrementalRatio}.
   *
   * <p>Always runs all three compilations at least once even if {@link ThreadMXBean} allocation
   * tracking is unavailable on the current JVM.
   *
   * @param scenario human-readable description of the regression test
   * @param sizeN smallest input scale {@code N}
   * @param compilationN runnable that performs one fresh compilation at {@code sizeN}
   * @param size2N middle input scale {@code 2N}
   * @param compilation2N runnable that performs one fresh compilation at {@code size2N}
   * @param size4N largest input scale {@code 4N}
   * @param compilation4N runnable that performs one fresh compilation at {@code size4N}
   * @param maxIncrementalRatio maximum allowed incremental ratio (~2.0x for linear, ~4.0x for
   *     quadratic)
   */
  static void assertIncrementalAllocationScaling(
      String scenario,
      int sizeN,
      Runnable compilationN,
      int size2N,
      Runnable compilation2N,
      int size4N,
      Runnable compilation4N,
      double maxIncrementalRatio) {
    ThreadMXBean allocationBean = allocationBean();
    if (allocationBean == null) {
      compilationN.run();
      compilation2N.run();
      compilation4N.run();
      return;
    }

    // Warm up all three fixtures before taking measurements so one-off classloading and JIT
    // compilations do not skew deltas between sizes.
    for (int i = 0; i < WARMUP_RUNS; i++) {
      compilationN.run();
      compilation2N.run();
      compilation4N.run();
    }

    long bytesN = minAllocatedBytes(allocationBean, compilationN);
    long bytes2N = minAllocatedBytes(allocationBean, compilation2N);
    long bytes4N = minAllocatedBytes(allocationBean, compilation4N);
    IncrementalAllocationScaling scaling =
        new IncrementalAllocationScaling(sizeN, bytesN, size2N, bytes2N, size4N, bytes4N);

    assertWithMessage(
            "%s: incremental allocation from size %s to %s must be positive (%s)",
            scenario, sizeN, size2N, scaling.summary(scenario))
        .that(scaling.firstDelta())
        .isGreaterThan(0L);
    assertWithMessage(
            "%s: incremental allocation from size %s to %s must be positive (%s)",
            scenario, size2N, size4N, scaling.summary(scenario))
        .that(scaling.secondDelta())
        .isGreaterThan(0L);
    assertWithMessage(
            "%s: incremental allocation scaling exceeded budget (actual=%sx vs budget<=%sx; %s)",
            scenario,
            String.format(Locale.ROOT, "%.2f", scaling.incrementalRatio()),
            String.format(Locale.ROOT, "%.2f", maxIncrementalRatio),
            scaling.summary(scenario))
        .that(scaling.incrementalRatio())
        .isAtMost(maxIncrementalRatio);

    System.out.println("[perf] " + scaling.summary(scenario));
  }

  /** Runs {@code compilation} {@link #MEASURED_RUNS} times and returns the minimum byte delta. */
  private static long minAllocatedBytes(ThreadMXBean allocationBean, Runnable compilation) {
    long minBytes = Long.MAX_VALUE;
    for (int i = 0; i < MEASURED_RUNS; i++) {
      long before = allocationBean.getCurrentThreadAllocatedBytes();
      compilation.run();
      long delta = allocationBean.getCurrentThreadAllocatedBytes() - before;
      if (delta < minBytes) {
        minBytes = delta;
      }
    }
    return minBytes;
  }

  /** Returns the JVM's {@link ThreadMXBean} if current-thread allocation tracking is active. */
  private static @Nullable ThreadMXBean allocationBean() {
    var bean = ManagementFactory.getThreadMXBean();
    if (!(bean instanceof ThreadMXBean threadBean)) {
      return null;
    }
    if (!threadBean.isThreadAllocatedMemorySupported()
        || !threadBean.isThreadAllocatedMemoryEnabled()) {
      return null;
    }
    return threadBean.getCurrentThreadAllocatedBytes() >= 0 ? threadBean : null;
  }
}
