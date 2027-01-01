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

import com.google.common.collect.ImmutableList;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Checks that the cost of one NullAway run grows slowly with the size of a {@link GrowthFamily}
 * program: a family is compiled at each of its {@link GrowthFamily#sizes()} in turn, and its check
 * stops at the first size whose run exceeds time or allocation thresholds.
 *
 * <p>When thread CPU time ({@link ThreadMXBean#getCurrentThreadCpuTime()}) is supported, growth
 * detection uses <b>thread CPU time and thread-allocated bytes</b> rather than wall-clock time, so
 * shared-CI CPU throttling, GC pauses, or a hung background thread do not cause false findings;
 * wall-clock time serves as the per-run timeout backstop and as the fallback when CPU time is
 * unavailable. A run is flagged when either:
 *
 * <ul>
 *   <li>Its CPU time (or wall-clock time if CPU time is unavailable) is at least {@link #SLOW_RUN},
 *       or at least {@link #JUMP_FLOOR} and {@link #JUMP_RATIO} times the run at the size before
 *       it.
 *   <li>Its thread-allocated bytes (from {@link com.sun.management.ThreadMXBean}, when supported)
 *       are at least {@link #SLOW_BYTES}, or at least {@link #BYTES_JUMP_FLOOR} and {@link
 *       #BYTES_JUMP_RATIO} times the run at the size before it.
 * </ul>
 *
 * <p>A borderline slow run (under twice {@link #SLOW_RUN} and twice {@link #SLOW_BYTES}) is
 * repeated once so a transient JVM or JIT hiccup does not cause a false finding. When a candidate
 * finding survives the repeat and a plain-{@code javac} {@link BaselineRunner} is provided, plain
 * {@code javac} is measured at the same size so that blowups intrinsic to {@code javac} itself are
 * reported as skips via {@link JavacSkip} rather than NullAway findings, while real NullAway
 * findings record both NullAway and {@code javac} metrics.
 */
final class GrowthOracle {

  private GrowthOracle() {}

  /**
   * Default depths for {@link BoundGraphGenerator} families. The step grows only past the depth at
   * which an exponential family has already shown itself, so that the first slow run stays short.
   */
  static final ImmutableList<Integer> DEPTHS =
      ImmutableList.of(2, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16);

  /** The CPU (or fallback wall-clock) time at which a run is slow whatever the prior size took. */
  static final Duration SLOW_RUN = Duration.ofSeconds(2);

  /** Least CPU (or fallback wall-clock) time at which a run is slow by ratio to the prior size. */
  static final Duration JUMP_FLOOR = Duration.ofMillis(500);

  /** The ratio to the size before it at which a run of at least {@link #JUMP_FLOOR} is slow. */
  static final int JUMP_RATIO = 4;

  /** Thread-allocated bytes at which a run is slow whatever the size before it allocated. */
  static final long SLOW_BYTES = 256L * 1024 * 1024;

  /** Least thread-allocated bytes at which a run is slow because of its ratio to prior size. */
  static final long BYTES_JUMP_FLOOR = 64L * 1024 * 1024;

  /**
   * Ratio to the prior size at which a run allocating at least {@link #BYTES_JUMP_FLOOR} is slow.
   */
  static final int BYTES_JUMP_RATIO = 4;

  /**
   * Resource usage of one compilation run.
   *
   * @param elapsed wall-clock duration
   * @param cpuTime thread CPU time, or {@code null} if the JVM does not report it
   * @param allocatedBytes bytes allocated by the compiling thread, or {@code -1} if unsupported
   */
  record Metrics(Duration elapsed, @Nullable Duration cpuTime, long allocatedBytes) {

    /** Returns metrics with wall-clock time only and no CPU or allocation counters. */
    static Metrics ofElapsed(Duration elapsed) {
      return new Metrics(elapsed, null, -1L);
    }

    /** Returns the non-negative difference {@code this - other} on each available metric. */
    Metrics minus(Metrics other) {
      Duration netElapsed = nonNegative(elapsed.minus(other.elapsed));
      Duration netCpu =
          cpuTime != null && other.cpuTime != null
              ? nonNegative(cpuTime.minus(other.cpuTime))
              : null;
      long netBytes =
          allocatedBytes >= 0 && other.allocatedBytes >= 0
              ? Math.max(0L, allocatedBytes - other.allocatedBytes)
              : -1L;
      return new Metrics(netElapsed, netCpu, netBytes);
    }

    private static Duration nonNegative(Duration duration) {
      return duration.isNegative() ? Duration.ZERO : duration;
    }
  }

  /**
   * A value produced by {@link #measure(Supplier)} together with the current thread's resource
   * usage during the call.
   */
  record Measured<T>(T value, Metrics metrics) {}

  /**
   * Runs {@code action} on the current thread and measures its wall-clock time, thread CPU time,
   * and thread-allocated bytes where the JVM supports them.
   */
  static <T> Measured<T> measure(Supplier<T> action) {
    ThreadMXBean bean = ManagementFactory.getThreadMXBean();
    com.sun.management.ThreadMXBean sunBean =
        bean instanceof com.sun.management.ThreadMXBean b
                && b.isThreadAllocatedMemorySupported()
                && b.isThreadAllocatedMemoryEnabled()
            ? b
            : null;
    boolean cpuSupported = bean.isCurrentThreadCpuTimeSupported() && bean.isThreadCpuTimeEnabled();
    long threadId = Thread.currentThread().threadId();

    long startWall = System.nanoTime();
    long startCpu = cpuSupported ? bean.getCurrentThreadCpuTime() : -1L;
    long startBytes = sunBean != null ? sunBean.getThreadAllocatedBytes(threadId) : -1L;

    T value = action.get();

    long endBytes = sunBean != null ? sunBean.getThreadAllocatedBytes(threadId) : -1L;
    long endCpu = cpuSupported ? bean.getCurrentThreadCpuTime() : -1L;
    long endWall = System.nanoTime();

    Duration elapsed = Duration.ofNanos(Math.max(0L, endWall - startWall));
    Duration cpuTime =
        startCpu >= 0 && endCpu >= startCpu ? Duration.ofNanos(endCpu - startCpu) : null;
    long allocatedBytes = startBytes >= 0 && endBytes >= startBytes ? endBytes - startBytes : -1L;
    return new Measured<>(value, new Metrics(elapsed, cpuTime, allocatedBytes));
  }

  /**
   * Outcome of compiling one size with NullAway.
   *
   * @param metrics resource usage of the run, or {@code null} if the run ended in a crash or
   *     invalid source (already recorded by the caller)
   * @param timedOut whether the run exceeded the per-run timeout
   * @param detail stack trace when {@code timedOut} is true, empty otherwise
   */
  record StepOutcome(@Nullable Metrics metrics, boolean timedOut, String detail) {

    static StepOutcome ok(Metrics metrics) {
      return new StepOutcome(metrics, false, "");
    }

    static StepOutcome skipped() {
      return new StepOutcome(null, false, "");
    }

    static StepOutcome timedOut(Duration limit, String stackTrace) {
      return new StepOutcome(Metrics.ofElapsed(limit), true, stackTrace);
    }
  }

  /**
   * Outcome of running plain {@code javac} on a candidate growth finding.
   *
   * @param metrics resource usage of plain {@code javac}, or {@code null} if it failed or timed out
   * @param timedOut whether plain {@code javac} exceeded its baseline timeout
   */
  record BaselineOutcome(@Nullable Metrics metrics, boolean timedOut) {

    static BaselineOutcome ok(Metrics metrics) {
      return new BaselineOutcome(metrics, false);
    }

    static BaselineOutcome failed() {
      return new BaselineOutcome(null, false);
    }

    static BaselineOutcome timeout() {
      return new BaselineOutcome(null, true);
    }
  }

  /**
   * Records a candidate finding that was skipped because plain {@code javac} itself accounted for
   * the blowup.
   */
  record JavacSkip(
      GrowthFamily family, String config, int size, Metrics withNullAway, Metrics plainJavac) {}

  /** Compiles the program of one size with NullAway. */
  @FunctionalInterface
  interface Runner {
    StepOutcome run(int size, Source source);
  }

  /**
   * Compiles the program of one size with plain {@code javac} (without NullAway) to separate
   * NullAway's overhead from {@code javac}-intrinsic blowups.
   */
  @FunctionalInterface
  interface BaselineRunner {
    BaselineOutcome run(int size, Source source);
  }

  /**
   * The resource usage of the run at one size.
   *
   * @param size the size of the program
   * @param metrics wall-clock time, CPU time, and allocated bytes, the better of two where the run
   *     was repeated
   */
  record Measurement(int size, Metrics metrics) {

    /** Returns the wall-clock duration of this measurement. */
    Duration elapsed() {
      return metrics.elapsed();
    }
  }

  /**
   * A family whose cost grew too fast or timed out.
   *
   * @param family the family
   * @param config the configuration its programs ran under, a key of {@link OracleRunner#CONFIGS}
   * @param measurements every size that ran, the slow or timed-out one last
   * @param source the program at the slow size
   * @param javacBaseline plain-{@code javac} metrics at the slow size, or {@code null} if plain
   *     {@code javac} was not measured, failed, or timed out
   * @param timedOut whether the NullAway run exceeded the per-run timeout
   * @param javacBaselineTimedOut whether plain {@code javac} also timed out on this size
   * @param detail stack trace when {@code timedOut} is true, empty otherwise
   */
  record Finding(
      GrowthFamily family,
      String config,
      ImmutableList<Measurement> measurements,
      Source source,
      @Nullable Metrics javacBaseline,
      boolean timedOut,
      boolean javacBaselineTimedOut,
      String detail) {

    /** Returns the slow or timed-out measurement. */
    Measurement slow() {
      return measurements.get(measurements.size() - 1);
    }
  }

  /**
   * Compiles {@code family} at each of its {@link GrowthFamily#sizes()} until one run is slow,
   * times out, or ends without warnings, without running a plain-{@code javac} baseline.
   */
  static @Nullable Finding check(GrowthFamily family, String config, Runner runner) {
    return check(family, config, runner, null, null);
  }

  /**
   * Compiles {@code family} at each of its {@link GrowthFamily#sizes()} until one run is slow,
   * times out, or ends without warnings, running {@code baselineRunner} on any candidate finding.
   */
  static @Nullable Finding check(
      GrowthFamily family, String config, Runner runner, @Nullable BaselineRunner baselineRunner) {
    return check(family, config, runner, baselineRunner, null);
  }

  /**
   * Compiles {@code family} at each of its {@link GrowthFamily#sizes()} until one run is slow,
   * times out, or ends without warnings, and returns a finding for the slow run, or {@code null} if
   * every size ran fast or the candidate blowup was intrinsic to plain {@code javac} (in which case
   * {@code onJavacSkip} is notified).
   */
  static @Nullable Finding check(
      GrowthFamily family,
      String config,
      Runner runner,
      @Nullable BaselineRunner baselineRunner,
      @Nullable Consumer<JavacSkip> onJavacSkip) {
    List<Measurement> measurements = new ArrayList<>();
    for (int size : family.sizes()) {
      Source source = family.source(size);
      StepOutcome outcome = runner.run(size, source);
      if (outcome.timedOut()) {
        return timedOutFinding(family, config, measurements, size, source, outcome, baselineRunner);
      }
      Metrics current = outcome.metrics();
      if (current == null) {
        return null;
      }
      Metrics previous =
          measurements.isEmpty() ? null : measurements.get(measurements.size() - 1).metrics();
      if (isSlow(previous, current) && shouldRepeat(current)) {
        StepOutcome repeat = runner.run(size, source);
        if (repeat.timedOut()) {
          return timedOutFinding(
              family, config, measurements, size, source, repeat, baselineRunner);
        }
        Metrics again = repeat.metrics();
        if (again == null) {
          return null;
        }
        current = betterOf(previous, current, again);
      }
      measurements.add(new Measurement(size, current));
      if (isSlow(previous, current)) {
        BaselineOutcome baseline = baselineRunner == null ? null : baselineRunner.run(size, source);
        Metrics javacMetrics = baseline == null ? null : baseline.metrics();
        boolean baselineTimedOut = baseline != null && baseline.timedOut();
        if (javacMetrics != null && isJavacIntrinsic(previous, current, javacMetrics)) {
          if (onJavacSkip != null) {
            onJavacSkip.accept(new JavacSkip(family, config, size, current, javacMetrics));
          }
          return null;
        }
        return new Finding(
            family,
            config,
            ImmutableList.copyOf(measurements),
            source,
            javacMetrics,
            false,
            baselineTimedOut,
            "");
      }
    }
    return null;
  }

  private static Finding timedOutFinding(
      GrowthFamily family,
      String config,
      List<Measurement> measurements,
      int size,
      Source source,
      StepOutcome outcome,
      @Nullable BaselineRunner baselineRunner) {
    Metrics metrics =
        outcome.metrics() == null ? Metrics.ofElapsed(Duration.ZERO) : outcome.metrics();
    measurements.add(new Measurement(size, metrics));
    BaselineOutcome baseline = baselineRunner == null ? null : baselineRunner.run(size, source);
    return new Finding(
        family,
        config,
        ImmutableList.copyOf(measurements),
        source,
        baseline == null ? null : baseline.metrics(),
        true,
        baseline != null && baseline.timedOut(),
        outcome.detail());
  }

  /**
   * Returns whether a slow run is modest enough to repeat once in case a transient JVM or JIT
   * hiccup skewed it.
   */
  private static boolean shouldRepeat(Metrics metrics) {
    Duration time = effectiveTime(metrics);
    boolean underTimeCap = time.compareTo(SLOW_RUN.multipliedBy(2)) < 0;
    boolean underBytesCap =
        metrics.allocatedBytes() < 0 || metrics.allocatedBytes() < SLOW_BYTES * 2;
    return underTimeCap && underBytesCap;
  }

  /** Picks the faster/smaller of two measurements of the same size. */
  private static Metrics betterOf(@Nullable Metrics previous, Metrics first, Metrics second) {
    if (!isSlow(previous, second)) {
      return second;
    }
    boolean firstTimeSlow = isEffectiveTimeSlow(previous, first);
    if (!firstTimeSlow && first.allocatedBytes() >= 0 && second.allocatedBytes() >= 0) {
      return second.allocatedBytes() < first.allocatedBytes() ? second : first;
    }
    return effectiveTime(second).compareTo(effectiveTime(first)) < 0 ? second : first;
  }

  /**
   * Returns whether a run with {@code current} metrics is slow relative to {@code previous}. Uses
   * thread CPU time (falling back to wall-clock time only when CPU time is unavailable) together
   * with thread-allocated bytes.
   *
   * @param previous the metrics of the run at the size before it, or {@code null} at the first size
   */
  static boolean isSlow(@Nullable Metrics previous, Metrics current) {
    return isEffectiveTimeSlow(previous, current)
        || isBytesSlow(
            previous == null ? -1L : previous.allocatedBytes(), current.allocatedBytes());
  }

  /**
   * Returns whether a run that took {@code elapsed} is slow.
   *
   * @param previous the time of the run at the size before it, or {@code null} at the first size
   */
  static boolean isSlow(@Nullable Duration previous, Duration elapsed) {
    return isTimeSlow(previous, elapsed);
  }

  private static Duration effectiveTime(Metrics metrics) {
    return metrics.cpuTime() != null ? metrics.cpuTime() : metrics.elapsed();
  }

  private static boolean isEffectiveTimeSlow(@Nullable Metrics previous, Metrics current) {
    if (current.cpuTime() != null) {
      return isTimeSlow(previous == null ? null : previous.cpuTime(), current.cpuTime());
    }
    return isTimeSlow(previous == null ? null : previous.elapsed(), current.elapsed());
  }

  private static boolean isTimeSlow(@Nullable Duration previous, Duration duration) {
    if (duration.compareTo(SLOW_RUN) >= 0) {
      return true;
    }
    return previous != null
        && duration.compareTo(JUMP_FLOOR) >= 0
        && duration.compareTo(previous.multipliedBy(JUMP_RATIO)) >= 0;
  }

  /**
   * Returns whether a run allocating {@code allocatedBytes} is slow relative to {@code
   * previousBytes}.
   */
  static boolean isBytesSlow(long previousBytes, long allocatedBytes) {
    if (allocatedBytes < 0) {
      return false;
    }
    if (allocatedBytes >= SLOW_BYTES) {
      return true;
    }
    return previousBytes > 0
        && allocatedBytes >= BYTES_JUMP_FLOOR
        && previousBytes <= Long.MAX_VALUE / BYTES_JUMP_RATIO
        && allocatedBytes >= previousBytes * BYTES_JUMP_RATIO;
  }

  /**
   * Returns whether plain {@code javac} accounts for the candidate finding on every metric that
   * triggered {@link #isSlow(Metrics, Metrics)}, leaving negligible net NullAway overhead.
   */
  static boolean isJavacIntrinsic(
      @Nullable Metrics previous, Metrics withNullAway, Metrics plainJavac) {
    boolean cpuAvailable = withNullAway.cpuTime() != null;
    boolean timeTriggered = isEffectiveTimeSlow(previous, withNullAway);
    boolean bytesTriggered =
        isBytesSlow(
            previous == null ? -1L : previous.allocatedBytes(), withNullAway.allocatedBytes());
    if (!timeTriggered && !bytesTriggered) {
      return false;
    }
    Metrics net = withNullAway.minus(plainJavac);
    if (timeTriggered) {
      if (cpuAvailable) {
        if (net.cpuTime() == null || plainJavac.cpuTime() == null) {
          return false;
        }
        if (net.cpuTime().compareTo(plainJavac.cpuTime()) >= 0
            || net.cpuTime().compareTo(JUMP_FLOOR) >= 0) {
          return false;
        }
      } else if (net.elapsed().compareTo(plainJavac.elapsed()) >= 0
          || net.elapsed().compareTo(JUMP_FLOOR) >= 0) {
        return false;
      }
    }
    if (bytesTriggered) {
      if (net.allocatedBytes() < 0 || plainJavac.allocatedBytes() < 0) {
        return false;
      }
      if (net.allocatedBytes() >= plainJavac.allocatedBytes()
          || net.allocatedBytes() >= BYTES_JUMP_FLOOR) {
        return false;
      }
    }
    return true;
  }
}
