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

package com.uber.nullaway.oracles;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.common.truth.Expect;
import com.uber.nullaway.oracles.BoundGraphGenerator.Family;
import com.uber.nullaway.oracles.BoundGraphGenerator.Nullness;
import com.uber.nullaway.oracles.BoundGraphGenerator.Shape;
import com.uber.nullaway.oracles.BoundGraphGenerator.Use;
import com.uber.nullaway.oracles.GrowthOracle.BaselineOutcome;
import com.uber.nullaway.oracles.GrowthOracle.JavacSkip;
import com.uber.nullaway.oracles.GrowthOracle.Measurement;
import com.uber.nullaway.oracles.GrowthOracle.Metrics;
import com.uber.nullaway.oracles.GrowthOracle.StepOutcome;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;

/**
 * Unit tests for {@link GrowthOracle}: CPU/fallback wall-clock and allocated-byte thresholds,
 * single repeat on borderline slow runs, plain-{@code javac} baseline filtering and skip reporting,
 * timeout handling with baseline checks, and arbitrary {@link GrowthFamily} sizing.
 */
public class GrowthOracleTest {

  @Rule public final Expect expect = Expect.create();

  private static final Family FAMILY = new Family(Shape.BACK_EDGE, Nullness.NONE, Use.ASSIGNMENT);
  private static final long MIB = 1024L * 1024L;

  /**
   * Stands in for NullAway: each run at a size returns the next {@link StepOutcome} scripted for
   * that size, defaulting to 100 ms. Records the size of every run.
   */
  private static final class ScriptedRunner implements GrowthOracle.Runner {
    private final Map<Integer, Deque<StepOutcome>> script = new HashMap<>();
    final List<Integer> runs = new ArrayList<>();

    ScriptedRunner at(int size, long... millis) {
      Deque<StepOutcome> queue = new ArrayDeque<>();
      for (long m : millis) {
        queue.add(m < 0 ? StepOutcome.skipped() : StepOutcome.ok(Metrics.ofElapsed(ms(m))));
      }
      script.put(size, queue);
      return this;
    }

    ScriptedRunner atMetrics(int size, Metrics... metrics) {
      Deque<StepOutcome> queue = new ArrayDeque<>();
      for (Metrics m : metrics) {
        queue.add(StepOutcome.ok(m));
      }
      script.put(size, queue);
      return this;
    }

    ScriptedRunner timeoutAt(int size, Duration limit, String trace) {
      Deque<StepOutcome> queue = new ArrayDeque<>();
      queue.add(StepOutcome.timedOut(limit, trace));
      script.put(size, queue);
      return this;
    }

    @Override
    public StepOutcome run(int size, Source source) {
      runs.add(size);
      Deque<StepOutcome> queue = script.get(size);
      return queue == null || queue.isEmpty()
          ? StepOutcome.ok(Metrics.ofElapsed(ms(100)))
          : queue.poll();
    }
  }

  private static Duration ms(long millis) {
    return Duration.ofMillis(millis);
  }

  @Test
  public void aRunIsSlowFromTwoSecondsWhateverTheDepthBeforeIt() {
    expect.withMessage("isSlow(null, 2000 ms)").that(GrowthOracle.isSlow(null, ms(2000))).isTrue();
    expect.withMessage("isSlow(null, 1999 ms)").that(GrowthOracle.isSlow(null, ms(1999))).isFalse();
    expect
        .withMessage("isSlow(1900 ms, 2000 ms)")
        .that(GrowthOracle.isSlow(ms(1900), ms(2000)))
        .isTrue();
  }

  @Test
  public void aRunIsSlowAtFourTimesTheDepthBeforeItOnceItTakesHalfASecond() {
    expect
        .withMessage("isSlow(200 ms, 800 ms)")
        .that(GrowthOracle.isSlow(ms(200), ms(800)))
        .isTrue();
    expect
        .withMessage("isSlow(200 ms, 799 ms)")
        .that(GrowthOracle.isSlow(ms(200), ms(799)))
        .isFalse();
    expect
        .withMessage("isSlow(100 ms, 500 ms)")
        .that(GrowthOracle.isSlow(ms(100), ms(500)))
        .isTrue();
    expect
        .withMessage("isSlow(100 ms, 499 ms)")
        .that(GrowthOracle.isSlow(ms(100), ms(499)))
        .isFalse();
  }

  @Test
  public void allocatedBytesThresholdsTriggerOnBudgetOrJumpRatio() {
    expect.withMessage("absolute 256 MiB").that(GrowthOracle.isBytesSlow(-1L, 256 * MIB)).isTrue();
    expect
        .withMessage("just under 256 MiB")
        .that(GrowthOracle.isBytesSlow(-1L, 256 * MIB - 1))
        .isFalse();
    expect
        .withMessage("4x jump at 64 MiB floor")
        .that(GrowthOracle.isBytesSlow(16 * MIB, 64 * MIB))
        .isTrue();
    expect
        .withMessage("below 64 MiB floor")
        .that(GrowthOracle.isBytesSlow(10 * MIB, 64 * MIB - 1))
        .isFalse();
    expect
        .withMessage("below 4x ratio")
        .that(GrowthOracle.isBytesSlow(20 * MIB, 79 * MIB))
        .isFalse();
    expect
        .withMessage("unsupported counter (-1) never triggers")
        .that(GrowthOracle.isBytesSlow(-1L, -1L))
        .isFalse();
  }

  @Test
  public void whenCpuTimeIsAvailableWallClockJitterDoesNotTrigger() {
    Metrics prev = new Metrics(ms(100), ms(80), 10 * MIB);
    // Wall clock spiked to 4 s (e.g. host preemption or background hung thread), while CPU and
    // allocations stayed tiny.
    Metrics curr = new Metrics(ms(4000), ms(90), 12 * MIB);
    assertThat(GrowthOracle.isSlow(prev, curr)).isFalse();
  }

  @Test
  public void cpuTimeTriggersEvenWhenWallClockIsFast() {
    Metrics prev = new Metrics(ms(100), ms(100), 10 * MIB);
    Metrics curr = new Metrics(ms(100), ms(600), 15 * MIB);
    assertThat(GrowthOracle.isSlow(prev, curr)).isTrue();
  }

  @Test
  public void aFamilyThatStaysFastRunsAtEveryDepthWithoutAFinding() {
    ScriptedRunner runner = new ScriptedRunner();
    assertThat(GrowthOracle.check(FAMILY, "c", runner)).isNull();
    assertThat(runner.runs).containsExactlyElementsIn(GrowthOracle.DEPTHS).inOrder();
  }

  @Test
  public void theCheckStopsAtTheFirstSlowDepthWithEveryDepthBeforeIt() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 110).at(4, 3000, 3100);
    GrowthOracle.Finding finding = GrowthOracle.check(FAMILY, "c", runner);
    assertThat(finding).isNotNull();
    assertThat(finding.measurements())
        .containsExactly(
            new Measurement(2, Metrics.ofElapsed(ms(100))),
            new Measurement(3, Metrics.ofElapsed(ms(110))),
            new Measurement(4, Metrics.ofElapsed(ms(3000))))
        .inOrder();
    assertThat(finding.source()).isEqualTo(FAMILY.source(4));
    assertThat(finding.timedOut()).isFalse();
    assertThat(runner.runs).containsExactly(2, 3, 4, 4).inOrder();
  }

  @Test
  public void aRunIsComparedWithTheDepthJustBeforeIt() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 300).at(4, 900);
    assertThat(GrowthOracle.check(FAMILY, "c", runner)).isNull();
  }

  @Test
  public void aSlowRunThatIsFastWhenRepeatedDoesNotStopTheCheck() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 2500, 120);
    assertThat(GrowthOracle.check(FAMILY, "c", runner)).isNull();
    assertThat(runner.runs).containsExactly(2, 3, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16).inOrder();
  }

  @Test
  public void aRunOfFourSecondsIsAFindingWithoutARepeat() {
    ScriptedRunner runner = new ScriptedRunner().at(2, 4000, 100);
    GrowthOracle.Finding finding = GrowthOracle.check(FAMILY, "c", runner);
    assertThat(finding).isNotNull();
    assertThat(finding.slow()).isEqualTo(new Measurement(2, Metrics.ofElapsed(ms(4000))));
    assertThat(runner.runs).containsExactly(2);
  }

  @Test
  public void aRepeatThatEndsWithoutWarningsStopsTheCheckWithoutAFinding() {
    ScriptedRunner runner = new ScriptedRunner().at(3, 3000, -1);
    assertThat(GrowthOracle.check(FAMILY, "c", runner)).isNull();
    assertThat(runner.runs).containsExactly(2, 3, 3).inOrder();
  }

  @Test
  public void aRunThatEndsWithoutWarningsStopsTheCheckWithoutAFinding() {
    ScriptedRunner runner = new ScriptedRunner().at(3, -1);
    assertThat(GrowthOracle.check(FAMILY, "c", runner)).isNull();
    assertThat(runner.runs).containsExactly(2, 3).inOrder();
  }

  @Test
  public void allocationGrowthTriggersFindingEvenWhenCpuTimeStaysFast() {
    ScriptedRunner runner =
        new ScriptedRunner()
            .atMetrics(2, new Metrics(ms(50), ms(50), 15 * MIB))
            .atMetrics(3, new Metrics(ms(80), ms(80), 20 * MIB))
            .atMetrics(
                4,
                new Metrics(ms(150), ms(150), 90 * MIB),
                new Metrics(ms(140), ms(140), 85 * MIB));
    List<Integer> baselineSizes = new ArrayList<>();
    Metrics javacMetrics = new Metrics(ms(30), ms(30), 12 * MIB);
    GrowthOracle.Finding finding =
        GrowthOracle.check(
            FAMILY,
            "c",
            runner,
            (size, source) -> {
              baselineSizes.add(size);
              return BaselineOutcome.ok(javacMetrics);
            });
    assertThat(finding).isNotNull();
    assertThat(finding.slow().size()).isEqualTo(4);
    assertThat(finding.slow().metrics().allocatedBytes()).isEqualTo(85 * MIB);
    assertThat(finding.javacBaseline()).isEqualTo(javacMetrics);
    assertThat(finding.javacBaselineTimedOut()).isFalse();
    assertThat(baselineSizes).containsExactly(4);
  }

  @Test
  public void javacIntrinsicBlowupIsFilteredOutAndReportedViaSkipCallback() {
    ScriptedRunner runner =
        new ScriptedRunner()
            .atMetrics(2, new Metrics(ms(50), ms(50), 15 * MIB))
            .atMetrics(
                3,
                new Metrics(ms(2500), ms(2400), 300 * MIB),
                new Metrics(ms(2450), ms(2350), 295 * MIB));
    Metrics javacMetrics = new Metrics(ms(2380), ms(2290), 285 * MIB);
    List<JavacSkip> skips = new ArrayList<>();
    GrowthOracle.Finding finding =
        GrowthOracle.check(
            FAMILY, "c", runner, (size, source) -> BaselineOutcome.ok(javacMetrics), skips::add);
    assertThat(finding).isNull();
    assertThat(skips).hasSize(1);
    assertThat(skips.get(0).size()).isEqualTo(3);
    assertThat(skips.get(0).plainJavac()).isEqualTo(javacMetrics);
    assertThat(runner.runs).containsExactly(2, 3, 3).inOrder();
  }

  @Test
  public void aTimedOutStepRecordsPlainJavacBaselineOrBaselineTimeoutWithoutRepeat() {
    ScriptedRunner runner =
        new ScriptedRunner().timeoutAt(3, Duration.ofSeconds(30), "TimeoutException\n\tat X.f\n");
    List<Integer> baselineSizes = new ArrayList<>();
    GrowthOracle.Finding finding =
        GrowthOracle.check(
            FAMILY,
            "c",
            runner,
            (size, source) -> {
              baselineSizes.add(size);
              return BaselineOutcome.timeout();
            });
    assertThat(finding).isNotNull();
    assertThat(finding.timedOut()).isTrue();
    assertThat(finding.javacBaselineTimedOut()).isTrue();
    assertThat(finding.javacBaseline()).isNull();
    assertThat(finding.slow().size()).isEqualTo(3);
    assertThat(finding.detail()).contains("TimeoutException");
    assertThat(baselineSizes).containsExactly(3);
    assertThat(runner.runs).containsExactly(2, 3).inOrder();
  }

  @Test
  public void measureCapturesPositiveAllocationForAllocatingWork() {
    GrowthOracle.Measured<byte[]> measured = GrowthOracle.measure(() -> new byte[2 * 1024 * 1024]);
    assertThat(measured.value()).hasLength(2 * 1024 * 1024);
    assertThat(measured.metrics().elapsed()).isAtLeast(Duration.ZERO);
    // HotSpot JDK 21+ supports thread allocated bytes; if supported, it must see the 2 MiB array.
    if (measured.metrics().allocatedBytes() >= 0) {
      assertThat(measured.metrics().allocatedBytes()).isAtLeast(2 * MIB);
    }
  }

  @Test
  public void checkUsesCustomFamilySizes() {
    GrowthFamily custom =
        new GrowthFamily() {
          @Override
          public String kind() {
            return "custom";
          }

          @Override
          public String name() {
            return "steps";
          }

          @Override
          public ImmutableList<Integer> sizes() {
            return ImmutableList.of(10, 20, 40);
          }

          @Override
          public Source source(int size) {
            return new Source("A.java", "class A {} // " + size);
          }
        };
    ScriptedRunner runner = new ScriptedRunner();
    assertThat(GrowthOracle.check(custom, "c", runner)).isNull();
    assertThat(runner.runs).containsExactly(10, 20, 40).inOrder();
  }
}
