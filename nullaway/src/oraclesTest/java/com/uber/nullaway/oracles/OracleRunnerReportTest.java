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
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.uber.nullaway.hang.BlockingChecker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A crash signature the known findings do not list fails the run, appears under the new crashes of
 * the summary, and is written to {@code new-findings.tsv} as a line that parses once its verdict is
 * filled in; a listed signature does none of these. A seed NullAway run that outlives the timeout
 * is reported as a new crash and stops the run. A growth finding is reported with its config, kind,
 * family, and plain-{@code javac} baseline, and fails the run when unlisted, invalid, or
 * incomplete.
 */
public class OracleRunnerReportTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  /**
   * The signature of every crash of {@link CompilerTest.ThrowingChecker}, which is not NullAway.
   */
  private static final String SIGNATURE =
      "java.lang.IllegalStateException at " + CrashSignature.NO_NULLAWAY_FRAME;

  private static final Seed SEED =
      new Seed(
          "A.java#a",
          ImmutableList.of(
              new Source("com/uber/A.java", "package com.uber; class A { void f() {} }")));

  /**
   * Returns a runner that has checked {@link #SEED} with a checker that throws on every method, so
   * that its one finding is a crash.
   */
  private static OracleRunner afterACrash(KnownFindings known) {
    return afterACrash(known, ImmutableList.of());
  }

  private static OracleRunner afterACrash(KnownFindings known, ImmutableList<Relation> relations) {
    OracleRunner runner = new OracleRunner(known, new Compiler(CompilerTest.ThrowingChecker.class));
    runner.check(SEED, List.of("legacy"), relations, false, 1, 0);
    return runner;
  }

  @Before
  public void closeTheRelease() {
    BlockingChecker.release = new CountDownLatch(1);
  }

  @After
  public void releaseBlockedRuns() {
    BlockingChecker.release.countDown();
  }

  /** Throws from {@link Relation#variants}, standing in for a defect of a relation. */
  private static final Relation THROWING =
      new Relation() {
        @Override
        public String name() {
          return "throwing";
        }

        @Override
        public ImmutableList<ImmutableList<Source>> variants(Seed seed) {
          throw new IllegalStateException("thrown by the relation");
        }
      };

  private static GrowthFamily singleSizeFamily(String kind, String name, Source source) {
    return new GrowthFamily() {
      @Override
      public String kind() {
        return kind;
      }

      @Override
      public String name() {
        return name;
      }

      @Override
      public ImmutableList<Integer> sizes() {
        return ImmutableList.of(1);
      }

      @Override
      public Source source(int size) {
        return source;
      }
    };
  }

  @Test
  public void anUnlistedCrashSignatureIsNewInTheSummaryAndFailsTheRun() throws Exception {
    OracleRunner runner = afterACrash(KnownFindings.parse(List.of()));
    String summary = runner.writeReport(temporaryFolder.getRoot().toPath(), 1, 1, Duration.ZERO);
    assertThat(runner.foundNewCrash()).isTrue();
    assertThat(summary).contains("### New crashes\n\n- `" + SIGNATURE + "`, 1 inputs");
  }

  @Test
  public void anUnlistedCrashSignatureIsWrittenAsALineForTheKnownFindings() throws Exception {
    Path out = temporaryFolder.getRoot().toPath();
    afterACrash(KnownFindings.parse(List.of())).writeReport(out, 1, 1, Duration.ZERO);
    String line = Files.readString(out.resolve("new-findings.tsv"));
    assertThat(line).isEqualTo("crash\t" + SIGNATURE + "\tTODO\n");
    assertThat(KnownFindings.parse(List.of(line.strip().replace("TODO", "#1"))).crash(SIGNATURE))
        .isPresent();
  }

  @Test
  public void aListedCrashSignatureIsKnownAndDoesNotFailTheRun() throws Exception {
    Path out = temporaryFolder.getRoot().toPath();
    OracleRunner runner = afterACrash(KnownFindings.parse(List.of("crash\t" + SIGNATURE + "\t#1")));
    String summary = runner.writeReport(out, 1, 1, Duration.ZERO);
    assertThat(runner.foundNewCrash()).isFalse();
    assertThat(summary).contains("### New crashes\n\nNone.");
    assertThat(Files.readString(out.resolve("new-findings.tsv"))).isEmpty();
  }

  @Test
  public void aRelationThatThrowsIsCountedAndTheSeedIsStillCompiled() throws Exception {
    OracleRunner runner = afterACrash(KnownFindings.parse(List.of()), ImmutableList.of(THROWING));
    String summary = runner.writeReport(temporaryFolder.getRoot().toPath(), 1, 1, Duration.ZERO);
    assertThat(summary).contains("A relation or a mutator threw 1 times");
    assertThat(runner.foundNewCrash()).isTrue();
  }

  /** The signature of a {@link BlockingChecker} run that took longer than the timeout. */
  private static final String TIMEOUT_SIGNATURE =
      "java.util.concurrent.TimeoutException at com.uber.nullaway.hang.BlockingChecker.matchMethod";

  /**
   * Returns a runner that has checked {@link #SEED} with a checker that blocks until the test ends,
   * under a timeout of five seconds, after asserting that {@link OracleRunner#check} threw.
   */
  private static OracleRunner afterATimeout(KnownFindings known) {
    OracleRunner runner =
        new OracleRunner(known, new Compiler(BlockingChecker.class), Duration.ofSeconds(5));
    List<String> configs = List.of("legacy");
    ImmutableList<Relation> relations = ImmutableList.of();
    assertThrows(
        OracleRunner.RunTimedOutException.class,
        () -> runner.check(SEED, configs, relations, false, 1, 0));
    return runner;
  }

  @Test
  public void aRunLongerThanTheTimeoutIsANewCrashSignedByTheMethodItHungIn() throws Exception {
    Path out = temporaryFolder.getRoot().toPath();
    OracleRunner runner = afterATimeout(KnownFindings.parse(List.of()));
    String summary = runner.writeReport(out, 0, 1, Duration.ZERO);
    assertThat(runner.foundNewCrash()).isTrue();
    assertThat(summary).contains("### New crashes\n\n- `" + TIMEOUT_SIGNATURE + "`, 1 inputs");
    assertThat(summary)
        .contains("0 of 1 seeds (stopped after a NullAway run took longer than 5 s on A.java#a)");
    assertThat(Files.readString(out.resolve("report.md"))).contains("| seed | 0 | 0 | 0 | 1 |");
  }

  @Test
  public void aRunLongerThanTheTimeoutFailsTheRunEvenWhenItsSignatureIsKnown() {
    OracleRunner runner =
        afterATimeout(KnownFindings.parse(List.of("crash\t" + TIMEOUT_SIGNATURE + "\t#1")));
    assertThat(runner.foundNewCrash()).isFalse();
    assertThat(runner.failed()).isTrue();
  }

  private static final BoundGraphGenerator.Family FAMILY =
      new BoundGraphGenerator.Family(
          BoundGraphGenerator.Shape.BACK_EDGE,
          BoundGraphGenerator.Nullness.NONE,
          BoundGraphGenerator.Use.ASSIGNMENT);

  /**
   * Returns a runner that has checked {@link #FAMILY} with a checker that turns slow at depth 3, so
   * that its one finding is a growth finding.
   */
  private static OracleRunner afterSlowGrowth(KnownFindings known) {
    OracleRunner runner = new OracleRunner(known, new Compiler(SlowFromDepthThreeChecker.class));
    runner.checkGrowth(FAMILY, "jspecify-experimental");
    return runner;
  }

  @Test
  public void anUnlistedGrowthFindingIsNewInTheSummaryWithJavacBaselineAndFailsTheRun()
      throws Exception {
    OracleRunner runner = afterSlowGrowth(KnownFindings.parse(List.of()));
    String summary = runner.writeReport(temporaryFolder.getRoot().toPath(), 0, 0, Duration.ZERO);
    assertThat(runner.failed()).isTrue();
    assertThat(summary)
        .containsMatch(
            "### New growth findings\n\n- `bound-graph: back-edge none assignment` under"
                + " `jspecify-experimental`: size 3 took .*plain javac:");
  }

  @Test
  public void anUnlistedGrowthFindingIsWrittenAsAConfigScopedLineForKnownFindings()
      throws Exception {
    Path out = temporaryFolder.getRoot().toPath();
    afterSlowGrowth(KnownFindings.parse(List.of())).writeReport(out, 0, 0, Duration.ZERO);
    String line = Files.readString(out.resolve("new-findings.tsv"));
    assertThat(line)
        .isEqualTo("growth\tjspecify-experimental\tbound-graph\tback-edge none assignment\tTODO\n");
    assertThat(
            KnownFindings.parse(List.of(line.strip().replace("TODO", "#1")))
                .growth("jspecify-experimental", FAMILY.kind(), FAMILY.name()))
        .isPresent();
  }

  @Test
  public void aFamilySlowUnderTwoConfigurationsWritesOneLinePerConfigAndSuppressesOnlyListedConfig()
      throws Exception {
    Path out = temporaryFolder.getRoot().toPath();
    OracleRunner runner =
        afterSlowGrowth(
            KnownFindings.parse(
                List.of("growth\tjspecify-experimental\tbound-graph\tback-edge * *\t#1")));
    runner.checkGrowth(FAMILY, "jspecify-nullmarked");
    String summary = runner.writeReport(out, 0, 0, Duration.ZERO);
    // Experimental is suppressed, but jspecify-nullmarked must still be reported and fail the run.
    assertThat(runner.failed()).isTrue();
    assertThat(summary)
        .contains("`bound-graph: back-edge none assignment` under `jspecify-nullmarked`");
    assertThat(Files.readString(out.resolve("new-findings.tsv")))
        .isEqualTo("growth\tjspecify-nullmarked\tbound-graph\tback-edge none assignment\tTODO\n");
  }

  @Test
  public void aListedGrowthFindingIsKnownAndDoesNotFailTheRun() throws Exception {
    OracleRunner runner =
        afterSlowGrowth(
            KnownFindings.parse(
                List.of("growth\tjspecify-experimental\tbound-graph\tback-edge * *\t#1")));
    String summary = runner.writeReport(temporaryFolder.getRoot().toPath(), 0, 0, Duration.ZERO);
    assertThat(runner.failed()).isFalse();
    assertThat(summary).contains("### New growth findings\n\nNone.");
  }

  @Test
  public void anInvalidGeneratedGrowthProgramFailsTheRunAndIsReported() throws Exception {
    GrowthFamily broken =
        singleSizeFamily(
            "broken", "bad-syntax", new Source("com/uber/Bad.java", "package com.uber; class {"));
    OracleRunner runner = new OracleRunner(KnownFindings.parse(List.of()), new Compiler());
    runner.checkGrowth(broken, "jspecify-nullmarked");
    String summary = runner.writeReport(temporaryFolder.getRoot().toPath(), 0, 0, Duration.ZERO);
    assertThat(runner.failed()).isTrue();
    assertThat(summary).contains("### Invalid growth programs");
    assertThat(summary).contains("broken bad-syntax at size 1");
  }

  @Test
  public void anIncompleteGrowthRunDueToTimeBudgetFailsTheRun() throws Exception {
    GrowthFamily fast =
        singleSizeFamily(
            "test-budget",
            "fast",
            new Source("com/uber/Ok.java", "package com.uber; interface Ok {}"));
    OracleRunner runner = new OracleRunner(KnownFindings.parse(List.of()), new Compiler());
    // Already-expired deadline leaves the selected family unchecked.
    runner.checkGrowth(
        List.of(fast), List.of("jspecify-nullmarked"), Instant.now().minusSeconds(1));
    String summary = runner.writeReport(temporaryFolder.getRoot().toPath(), 0, 0, Duration.ZERO);
    assertThat(runner.growthIncomplete()).isTrue();
    assertThat(runner.failed()).isTrue();
    assertThat(summary).contains("Growth checking was incomplete: 0 of 1 selected families");
  }

  @Test
  public void aGrowthTimeoutRecordsFindingWithBaselineAndStillChecksRemainingFamilies()
      throws Exception {
    GrowthFamily first =
        singleSizeFamily(
            "test-timeout",
            "hangs",
            new Source("com/uber/A.java", "package com.uber; class A { void f() {} }"));
    GrowthFamily second =
        singleSizeFamily(
            "test-timeout",
            "no-methods",
            new Source("com/uber/B.java", "package com.uber; interface B {}"));
    OracleRunner runner =
        new OracleRunner(
            KnownFindings.parse(List.of()),
            new Compiler(BlockingChecker.class),
            Duration.ofSeconds(1));
    runner.checkGrowth(
        List.of(first, second), List.of("jspecify-nullmarked"), Instant.now().plusSeconds(30));
    Path out = temporaryFolder.getRoot().toPath();
    String summary = runner.writeReport(out, 0, 0, Duration.ZERO);
    assertThat(runner.failed()).isTrue();
    assertThat(summary).contains("2 of 2 growth families");
    assertThat(summary)
        .containsMatch(
            "`test-timeout: hangs` under `jspecify-nullmarked`: size 1 timed out .*plain javac:");
  }

  @Test
  public void knownGrowthTimeoutsDoNotCountTowardTheTimeoutCap() throws Exception {
    Source hangs = new Source("com/uber/A.java", "package com.uber; class A { void f() {} }");
    List<GrowthFamily> families =
        List.of(
            singleSizeFamily("test-known-timeout", "h1", hangs),
            singleSizeFamily("test-known-timeout", "h2", hangs),
            singleSizeFamily("test-known-timeout", "h3", hangs),
            singleSizeFamily("test-known-timeout", "h4", hangs));
    KnownFindings known =
        KnownFindings.parse(List.of("growth\tjspecify-nullmarked\ttest-known-timeout\t*\t#9999"));
    OracleRunner runner =
        new OracleRunner(known, new Compiler(BlockingChecker.class), Duration.ofMillis(500));
    runner.checkGrowth(families, List.of("jspecify-nullmarked"), Instant.now().plusSeconds(30));
    String summary = runner.writeReport(temporaryFolder.getRoot().toPath(), 0, 0, Duration.ZERO);
    assertThat(runner.failed()).isFalse();
    assertThat(summary).contains("4 of 4 growth families");
  }

  @Test
  public void growthOnlyRunOmitsDivergenceEntriesFromUnseenKnownFindings() throws Exception {
    KnownFindings known =
        KnownFindings.parse(
            List.of(
                "divergence\tcast\tA.java#f\tleft\t[NullAway] msg\tnoise\tonly divergence",
                "growth\tjspecify-experimental\tbound-graph\tback-edge * *\t#1"));
    OracleRunner runner = afterSlowGrowth(known);
    Path out = temporaryFolder.getRoot().toPath();
    runner.writeReport(out, 0, 0, Duration.ZERO);
    String report = Files.readString(out.resolve("report.md"));
    assertThat(report).contains("## Known findings not seen in this run\n\nNone.");
    assertThat(report).doesNotContain("divergence cast");
  }

  @Test
  public void aRunWithoutANewCrashOrATimeoutDoesNotFail() {
    OracleRunner runner = afterACrash(KnownFindings.parse(List.of("crash\t" + SIGNATURE + "\t#1")));
    assertThat(runner.failed()).isFalse();
  }
}
