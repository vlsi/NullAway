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

import com.google.errorprone.CompilationTestHelper;
import com.uber.nullaway.NullAwayTestsBase;
import com.uber.nullaway.generics.JSpecifyJavacConfig;
import com.uber.nullaway.perf.PerfMeasurementSupport.WorkCounts;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/**
 * Deterministic work-counter and incremental allocation-scaling regression tests covering
 * NullAway's historical performance hotspots.
 *
 * <p>These tests avoid brittle wall-clock throughput assertions. Instead, they check exact CFG
 * build and dataflow analysis counts for caching regressions, and incremental thread-allocated byte
 * scaling {@code (alloc(4N) - alloc(2N)) / (alloc(2N) - alloc(N))} (which cancels fixed javac
 * startup allocations) with generous timeouts so exponential regressions fail promptly instead of
 * hanging.
 */
public class DeterministicPerformanceBudgetTest extends NullAwayTestsBase {

  @Test
  public void dataflowBuildsAndRunsOnceAcrossFortyDereferencesInOneMethod() {
    StringBuilder derefs = new StringBuilder();
    for (int i = 0; i < 40; i++) {
      derefs.append("      sum += s.length() + ").append(i).append(";\n");
    }
    String source =
        """
        package com.uber;
        import javax.annotation.Nullable;
        class ManyDerefs {
          int dereferenceMany(@Nullable String s) {
            int sum = 0;
            if (s != null) {
        %s    }
            return sum;
          }
        }
        """
            .formatted(derefs);

    WorkCounts counts =
        PerfMeasurementSupport.measureWork(
            () -> makeDefaultHelper().addSourceLines("ManyDerefs.java", source).doTest());

    System.out.println("[perf] 40 dereferences (#1327): " + counts.summary());
    PerfMeasurementSupport.assertExactWorkFor(
        "40 dereferences in one method (#1327)", counts, "dereferenceMany", 1, 1);
    PerfMeasurementSupport.assertExactTotalWork(
        "40 dereferences in one method (#1327)", counts, 1, 1);
  }

  @Test
  public void constructorsInitializersAndSafeInitHelperBuildAndRunOnce() {
    String source =
        """
        package com.uber;
        import javax.annotation.Nullable;
        class SafeInitBudget {
          @Nullable Object seed = computeSeed();
          Object initializedField = seed != null ? seed : new Object();
          Object f;
          Object g;
          Object h;
          {
            if (seed != null) {
              seed.hashCode();
              seed.toString();
            }
          }
          SafeInitBudget() {
            init();
            f.hashCode();
            f.toString();
            Object a = f;
            g = a;
            h = new Object();
          }
          SafeInitBudget(int x) {
            init();
            f.hashCode();
            f.toString();
            g = new Object();
            h = f;
          }
          SafeInitBudget(int x, int y) {
            init();
            f.hashCode();
            g = new Object();
            h = new Object();
          }
          private void init() {
            f = new Object();
          }
          private static @Nullable Object computeSeed() {
            return null;
          }
        }
        """;

    WorkCounts counts =
        PerfMeasurementSupport.measureWork(
            () -> makeDefaultHelper().addSourceLines("SafeInitBudget.java", source).doTest());

    System.out.println(
        "[perf] constructors + initializers + safe-init (#2079/#2139): " + counts.summary());
    // Guards CFG builds as well as analysis runs for constructors (#2079), initializers (#2079),
    // and safe-init helpers (#2139).
    PerfMeasurementSupport.assertExactWorkFor("safe-init helper (#2139)", counts, "init", 1, 1);
    PerfMeasurementSupport.assertExactWorkFor("constructors (#2079)", counts, "<init>", 3, 3);
    PerfMeasurementSupport.assertExactWorkFor(
        "field and block initializers (#2079)", counts, "initializer", 2, 2);
    PerfMeasurementSupport.assertExactTotalWork(
        "constructors + initializers + safe-init (#2079/#2139)", counts, 6, 6);
  }

  @Test
  public void streamFilterBlockLambdaWithTwentyReturnsBuildsOneCfgAndRunsOnce() {
    StringBuilder returns = new StringBuilder();
    for (int i = 0; i < 19; i++) {
      returns
          .append("            if (p.hashCode() == ")
          .append(i)
          .append(") {\n              return false;\n            }\n");
    }
    String source =
        """
        package com.uber;
        import java.util.List;
        import java.util.stream.Collectors;
        import javax.annotation.Nullable;
        class StreamFilterBudget {
          @Nullable Object f;
          List<String> filterManyReturns(List<StreamFilterBudget> list) {
            return list.stream()
                .filter(
                    p -> {
        %s            return p.f != null;
                    })
                .map(q -> q.f.toString())
                .collect(Collectors.toList());
          }
        }
        """
            .formatted(returns);

    WorkCounts counts =
        PerfMeasurementSupport.measureWork(
            () -> makeDefaultHelper().addSourceLines("StreamFilterBudget.java", source).doTest());

    System.out.println("[perf] stream filter 20 returns (#2137/#2139): " + counts.summary());
    PerfMeasurementSupport.assertExactWorkFor(
        "stream filter block lambda with 20 returns (#2139)", counts, "lambda p", 1, 1);
    PerfMeasurementSupport.assertExactWorkFor(
        "stream map lambda (#2139)", counts, "lambda q", 1, 1);
    PerfMeasurementSupport.assertExactWorkFor(
        "enclosing stream method (#2139)", counts, "filterManyReturns", 1, 1);
    PerfMeasurementSupport.assertExactTotalWork("stream filter 20 returns (#2139)", counts, 3, 3);
  }

  @Test
  public void postconditionAndContractMethodsHaveBoundedCfgBuildsAndDataflowRuns() {
    String source =
        """
        package com.uber;
        import com.uber.nullaway.annotations.EnsuresNonNull;
        import com.uber.nullaway.annotations.EnsuresNonNullIf;
        import javax.annotation.Nullable;
        import org.jetbrains.annotations.Contract;
        class AnnotatedContractsBudget {
          @Nullable Object f;
          @Nullable Object g;

          @EnsuresNonNull("f")
          void ensureField() {
            Object x = f;
            if (x != null) {
              x.hashCode();
              x.toString();
            }
            Object y = g;
            if (y != null) {
              y.hashCode();
            }
            f = new Object();
          }

          @EnsuresNonNullIf(value = "f", result = true)
          boolean checkField(int mode) {
            if (mode == 0) {
              return false;
            }
            if (mode == 1) {
              return f != null && f.hashCode() > 0;
            }
            return f != null;
          }

          @Contract("_, !null -> !null")
          @Nullable
          Object transform(@Nullable Object first, @Nullable Object second) {
            if (second != null) {
              second.hashCode();
              if (first != null) {
                first.hashCode();
                return first;
              }
              return second;
            }
            return null;
          }
        }
        """;

    WorkCounts counts =
        PerfMeasurementSupport.measureWork(() ->
            makeContractCheckHelper()
                .addSourceLines("AnnotatedContractsBudget.java", source)
                .doTest());

    System.out.println("[perf] @EnsuresNonNull/@EnsuresNonNullIf/@Contract: " + counts.summary());
    // Tight constant bounds per annotated method (never scaling with dereference/return count).
    PerfMeasurementSupport.assertBoundedWorkFor(
        "@EnsuresNonNull method", counts, "ensureField", 1, 2, 1, 2);
    PerfMeasurementSupport.assertBoundedWorkFor(
        "@EnsuresNonNullIf method", counts, "checkField", 1, 2, 1, 2);
    // Contract checking reuses the method's CFG (1 CFG build) and runs at most 2 analyses.
    PerfMeasurementSupport.assertBoundedWorkFor(
        "@Contract method", counts, "transform", 1, 1, 1, 2);
    PerfMeasurementSupport.assertMaxTotalWork(
        "@EnsuresNonNull/@EnsuresNonNullIf/@Contract", counts, 5, 6);
  }

  @Test(timeout = 120_000)
  public void fluentGenericMethodChainStaysAtMostQuadraticInAllocations() {
    // Each link invokes two generic instance methods (entity + isEqualTo). Because dataflow-driven
    // receiver-chain inference is O(N^2) post-#1896 (rather than O(4^N) pre-#1896), 4/8/16 links
    // (8/16/32 chained generic calls) give an incremental ratio around ~4x; an O(4^N) regression
    // blows past both the incremental budget and the 120s timeout.
    String source8Calls = fluentGenericChainSource(4);
    String source16Calls = fluentGenericChainSource(8);
    String source32Calls = fluentGenericChainSource(16);

    // Run allocation scaling before installing any static listeners so a timeout cannot leak them.
    PerfMeasurementSupport.assertIncrementalAllocationScaling(
        "fluent generic method chain (#1896)",
        8,
        () -> makeJSpecifyHelper().addSourceLines("FluentChain.java", source8Calls).doTest(),
        16,
        () -> makeJSpecifyHelper().addSourceLines("FluentChain.java", source16Calls).doTest(),
        32,
        () -> makeJSpecifyHelper().addSourceLines("FluentChain.java", source32Calls).doTest(),
        6.0);

    WorkCounts counts32 =
        PerfMeasurementSupport.measureWork(
            () -> makeJSpecifyHelper().addSourceLines("FluentChain.java", source32Calls).doTest());
    System.out.println(
        "[perf] fluent generic chain 32 generic calls (#1896): " + counts32.summary());
    PerfMeasurementSupport.assertExactWorkFor(
        "fluent generic chain 32 generic calls (#1896)", counts32, "test", 1, 1);
  }

  @Test(timeout = 120_000)
  public void sharedCyclicIntersectionBoundsScaleLinearlyInAllocations() {
    // Uses distinct parallel subtypes (C/D extending A/B) and a generic call so the comparison
    // avoids lhsType == rhsType short-circuits and guards provisional wildcard-containment reuse
    // (#2093/#2095). Completed-comparison reuse (successfulWildcardComparisons) and BoundResult
    // restoration reuse are guarded directly by CheckIdenticalNullabilityVisitorTests and
    // IntersectionRestorationPerformanceTests.
    String source6 = sharedCyclicIntersectionSource(6);
    String source12 = sharedCyclicIntersectionSource(12);
    String source24 = sharedCyclicIntersectionSource(24);

    PerfMeasurementSupport.assertIncrementalAllocationScaling(
        "shared cyclic intersection bounds (#2093/#2095)",
        6,
        () -> makeJSpecifyHelper().addSourceLines("CyclicBounds.java", source6).doTest(),
        12,
        () -> makeJSpecifyHelper().addSourceLines("CyclicBounds.java", source12).doTest(),
        24,
        () -> makeJSpecifyHelper().addSourceLines("CyclicBounds.java", source24).doTest(),
        3.2);
  }

  @Test(timeout = 120_000)
  public void sharedBoundMismatchDiagnosticScalesLinearlyWithGraphDepth() {
    // Fixes statement count at 1 and scales shared-bound graph depth (L0..L<depth>), guarding
    // RecordingGraph and NullabilityMismatchMessage against quadratic or exponential blowups.
    String source6 = sharedBoundMismatchSource(6);
    String source12 = sharedBoundMismatchSource(12);
    String source24 = sharedBoundMismatchSource(24);

    // Run allocation scaling before installing any static listeners so a timeout cannot leak them.
    PerfMeasurementSupport.assertIncrementalAllocationScaling(
        "shared-bound mismatch diagnostic depth (NullabilityMismatchMessage)",
        6,
        () -> makeJSpecifyHelper().addSourceLines("MismatchBudget.java", source6).doTest(),
        12,
        () -> makeJSpecifyHelper().addSourceLines("MismatchBudget.java", source12).doTest(),
        24,
        () -> makeJSpecifyHelper().addSourceLines("MismatchBudget.java", source24).doTest(),
        3.2);
  }

  @Test
  public void nestedWorkMeasurementRestoresOuterListenersOnReturnAndException() {
    String source =
        """
        package com.uber;
        import javax.annotation.Nullable;
        class ListenerRestore {
          int f(@Nullable String s) {
            return s != null ? s.length() : 0;
          }
        }
        """;
    WorkCounts outer =
        PerfMeasurementSupport.measureWork(() -> {
          WorkCounts inner =
              PerfMeasurementSupport.measureWork(() ->
                  makeDefaultHelper().addSourceLines("ListenerRestore.java", source).doTest());
          PerfMeasurementSupport.assertExactTotalWork("inner measurement", inner, 1, 1);
          makeDefaultHelper().addSourceLines("ListenerRestore.java", source).doTest();

          RuntimeException expected = new IllegalStateException("simulated inner failure");
          boolean caught = false;
          try {
            PerfMeasurementSupport.measureWork(() -> {
              throw expected;
            });
          } catch (IllegalStateException actual) {
            assertWithMessage("inner exception should propagate")
                .that(actual)
                .isSameInstanceAs(expected);
            caught = true;
          }
          assertWithMessage("inner exception must be thrown").that(caught).isTrue();
          makeDefaultHelper().addSourceLines("ListenerRestore.java", source).doTest();
        });
    assertWithMessage(
            "outer CFG listener must be restored after normal and throwing inner measurements (%s)",
            outer.summary())
        .that(outer.totalCfgBuilds())
        .isEqualTo(2);
    assertWithMessage(
            "outer run listener must be restored after normal and throwing inner measurements (%s)",
            outer.summary())
        .that(outer.totalAnalysisRuns())
        .isEqualTo(2);
  }

  /** Builds a fluent generic method chain of {@code links} steps following the #1896 pattern. */
  private static String fluentGenericChainSource(int links) {
    String chain =
        String.join(
            "",
            Collections.nCopies(
                links, "\n        .path(\"field\").entity(String.class).isEqualTo(\"value\")"));
    return """
    import org.jspecify.annotations.NullMarked;
    import org.jspecify.annotations.Nullable;
    @NullMarked
    class FluentChain {
      interface Traversable {
        Path path(String path);
      }
      interface Path extends Traversable {
        <D> Entity<D, ?> entity(Class<D> entityType);
      }
      interface Entity<D, S extends Entity<D, S>> extends Traversable {
        <T extends S> T isEqualTo(@Nullable Object expected);
      }
      static void test(Traversable response) {
        response%s
            // BUG: Diagnostic contains: passing @Nullable parameter 'null'
            .path(null);
      }
    }
    """
        .formatted(chain);
  }

  /**
   * Builds a shared cyclic intersection bound graph of {@code depth} levels with parallel subtypes
   * ({@code C}/{@code D} extending {@code A}/{@code B}) and a generic wrapper call so wildcard
   * comparisons avoid identity short-circuits and guard provisional wildcard-containment reuse in
   * {@code CheckIdenticalNullabilityVisitor}.
   */
  private static String sharedCyclicIntersectionSource(int depth) {
    StringBuilder source =
        new StringBuilder("import org.jspecify.annotations.NullMarked;\n")
            .append("import org.jspecify.annotations.Nullable;\n")
            .append("interface A0<X extends @Nullable Object, T extends A")
            .append(depth)
            .append("<X, ?> & B")
            .append(depth)
            .append("<X, ?>> {}\n")
            .append("interface B0<X extends @Nullable Object, T extends B")
            .append(depth)
            .append("<X, ?>> {}\n")
            .append("interface C0<X extends @Nullable Object, T extends C")
            .append(depth)
            .append("<X, ?> & D")
            .append(depth)
            .append("<X, ?>> extends A0<X, T> {}\n")
            .append("interface D0<X extends @Nullable Object, T extends D")
            .append(depth)
            .append("<X, ?>> extends B0<X, T> {}\n");
    for (int level = 1; level <= depth; level++) {
      int prev = level - 1;
      source
          .append("interface A")
          .append(level)
          .append("<X extends @Nullable Object, T extends A")
          .append(prev)
          .append("<X, ?> & B")
          .append(prev)
          .append("<X, ?>> {}\n")
          .append("interface B")
          .append(level)
          .append("<X extends @Nullable Object, T extends A")
          .append(prev)
          .append("<X, ?> & B")
          .append(prev)
          .append("<X, ?>> {}\n")
          .append("interface C")
          .append(level)
          .append("<X extends @Nullable Object, T extends C")
          .append(prev)
          .append("<X, ?> & D")
          .append(prev)
          .append("<X, ?>> extends A")
          .append(level)
          .append("<X, T> {}\n")
          .append("interface D")
          .append(level)
          .append("<X extends @Nullable Object, T extends C")
          .append(prev)
          .append("<X, ?> & D")
          .append(prev)
          .append("<X, ?>> extends B")
          .append(level)
          .append("<X, T> {}\n");
    }
    source
        .append("@NullMarked\n")
        .append("abstract class CyclicBounds {\n")
        .append("  interface Pair<U, V> {}\n")
        .append("  abstract C")
        .append(depth)
        .append("<String, ?> get();\n")
        .append("  abstract Pair<C")
        .append(depth)
        .append("<String, ?>, D")
        .append(depth)
        .append("<String, ?>> getPair();\n")
        .append("  static <X extends @Nullable Object> A")
        .append(depth)
        .append("<X, ?> wrap(X seed, A")
        .append(depth)
        .append("<X, ?> value) {\n")
        .append("    return value;\n")
        .append("  }\n")
        .append("  void trigger(CyclicBounds receiver) {\n")
        .append("    A")
        .append(depth)
        .append("<String, ?> first = receiver.get();\n")
        .append("    A")
        .append(depth)
        .append("<String, ?> second = wrap(\"seed\", first);\n")
        .append("    Pair<? extends A")
        .append(depth)
        .append("<String, ?>, ? extends B")
        .append(depth)
        .append("<String, ?>> pair = receiver.getPair();\n")
        .append("  }\n")
        .append("}\n");
    return source.toString();
  }

  /**
   * Builds a single-statement generic mismatch over a shared-bound DAG of {@code depth} levels
   * ({@code L0..L<depth>}), verifying that {@code NullabilityMismatchMessage} reports all {@code
   * depth + 1} differing positions.
   */
  private static String sharedBoundMismatchSource(int depth) {
    StringBuilder levels = new StringBuilder();
    for (int i = 1; i <= depth; i++) {
      levels.append(
          "  interface L%d<X extends @Nullable Object, T extends P<L%d<X, ?>, L%d<X, ?>>> {}%n"
              .formatted(i, i - 1, i - 1));
    }
    return """
    import org.jspecify.annotations.NullMarked;
    import org.jspecify.annotations.Nullable;
    @NullMarked
    class MismatchBudget {
      interface P<A extends @Nullable Object, B> {}
      interface L0<X extends @Nullable Object, T> {}
    %s  void test(L%d<@Nullable String, ?> source) {
        // BUG: Diagnostic contains: incompatible nullability in type argument for X of L%d and %d other differing positions: source has @Nullable String where target requires String
        L%d<String, ?> target = source;
      }
    }
    """
        .formatted(levels, depth, depth, depth, depth);
  }

  /** Creates a fresh helper with default NullAway test arguments. */
  private CompilationTestHelper makeDefaultHelper() {
    return makeTestHelperWithArgs(defaultArgs());
  }

  /** Creates a fresh helper with default arguments plus {@code CheckContracts=true}. */
  private CompilationTestHelper makeContractCheckHelper() {
    List<String> args = new ArrayList<>(defaultArgs());
    args.add("-XepOpt:NullAway:CheckContracts=true");
    return makeTestHelperWithArgs(args);
  }

  /** Creates a fresh helper configured for JSpecify mode with {@code OnlyNullMarked=true}. */
  private CompilationTestHelper makeJSpecifyHelper() {
    return makeTestHelperWithArgs(
        JSpecifyJavacConfig.withJSpecifyModeArgs(List.of("-XepOpt:NullAway:OnlyNullMarked=true")));
  }
}
