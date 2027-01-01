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

package com.uber.nullaway.jmh;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import org.junit.Test;

/** Tests that all our JMH benchmarks compile successfully with and without NullAway enabled. */
public class BenchmarkCompilationTest {

  @Test
  public void testAutodispose() throws IOException {
    assertTrue(new AutodisposeCompiler().compile());
    assertTrue(new AutodisposeCompiler(false).compile());
  }

  @Test
  public void testCaffeine() throws IOException {
    assertTrue(new CaffeineCompiler().compile());
    assertTrue(new CaffeineCompiler(false).compile());
  }

  @Test
  public void testNullawayRelease() throws IOException {
    assertTrue(new NullawayReleaseCompiler().compile());
    assertTrue(new NullawayReleaseCompiler(false).compile());
  }

  @Test
  public void testDFlowMicro() throws IOException {
    assertTrue(new DataFlowMicroBenchmarkCompiler().compile());
    assertTrue(new DataFlowMicroBenchmarkCompiler(false).compile());
  }

  @Test
  public void testSpringCore() throws IOException {
    SpringCoreCompiler compiler = new SpringCoreCompiler();
    assertTrue(compiler.compile());
    assertTrue(new SpringCoreCompiler(false).compile());

    // Negative control: verify the exact SpringCore NullAway configuration catches an injected
    // nullability defect in a @NullMarked class (proving OnlyNullMarked=true is active).
    List<Diagnostic<? extends JavaFileObject>> diagnostics = new ArrayList<>();
    String defectSource =
        """
        package org.springframework.util;
        import org.jspecify.annotations.NullMarked;
        @NullMarked
        class SpringCoreNegativeControl {
          Object bad() { return null; }
        }
        """;
    NullawayJavac defectCheck =
        NullawayJavac.createFromSourceString(
            "SpringCoreNegativeControl",
            defectSource,
            compiler.getAnnotatedPackages(),
            compiler.getExtraErrorProneArgs(),
            true,
            NullawayJavac.NullAwaySeverity.ERROR,
            diagnostics::add);
    assertFalse("Expected SpringCore NullAway config to reject null return", defectCheck.compile());
    assertTrue(
        "Expected a [NullAway] ERROR diagnostic, got: " + diagnostics,
        diagnostics.stream()
            .anyMatch(d ->
                d.getKind() == Diagnostic.Kind.ERROR
                    && d.getMessage(Locale.ENGLISH).contains("[NullAway]")));
  }

  @Test
  public void testGenericsAndHandlersMicro() throws IOException {
    assertTrue(new GenericsAndHandlersMicroBenchmarkCompiler().compile());
    assertTrue(new GenericsAndHandlersMicroBenchmarkCompiler(false).compile());

    // Negative control: verify the exact GenericsAndHandlers NullAway configuration catches an
    // injected nullability defect and unchecked Optional.get().
    List<Diagnostic<? extends JavaFileObject>> diagnostics = new ArrayList<>();
    String defectSource =
        """
        package com.uber.nullaway.testdata;
        import java.util.Optional;
        import org.jspecify.annotations.NullMarked;
        @NullMarked
        class GenericsNegativeControl {
          Object bad(Optional<String> opt) { return opt.get(); }
        }
        """;
    NullawayJavac defectCheck =
        NullawayJavac.createFromSourceString(
            "GenericsNegativeControl",
            defectSource,
            "com.uber.nullaway.testdata",
            GenericsAndHandlersMicroBenchmarkCompiler.EXTRA_ERROR_PRONE_ARGS,
            true,
            NullawayJavac.NullAwaySeverity.ERROR,
            diagnostics::add);
    assertFalse(
        "Expected GenericsAndHandlers NullAway config to reject unchecked Optional.get()",
        defectCheck.compile());
    assertTrue(
        "Expected a [NullAway] ERROR diagnostic, got: " + diagnostics,
        diagnostics.stream()
            .anyMatch(d ->
                d.getKind() == Diagnostic.Kind.ERROR
                    && d.getMessage(Locale.ENGLISH).contains("[NullAway]")));
  }

  @Test
  public void testMismatchDiagnosticMicro() throws IOException {
    assertTrue(new MismatchDiagnosticMicroBenchmarkCompiler().compile());
    assertTrue(new MismatchDiagnosticMicroBenchmarkCompiler(false).compile());

    List<Diagnostic<? extends JavaFileObject>> diagnostics = new ArrayList<>();
    MismatchDiagnosticMicroBenchmarkCompiler compiler =
        new MismatchDiagnosticMicroBenchmarkCompiler(true, diagnostics::add);
    assertTrue(compiler.compile());
    List<Diagnostic<? extends JavaFileObject>> nullAwayWarnings =
        diagnostics.stream()
            .filter(d ->
                d.getKind() == Diagnostic.Kind.WARNING
                    && d.getMessage(Locale.ENGLISH).contains("[NullAway]"))
            .toList();
    long mismatchMessages =
        nullAwayWarnings.stream()
            .filter(d -> d.getMessage(Locale.ENGLISH).contains("incompatible nullability"))
            .count();
    long lambdaAndMethodRefMessages =
        nullAwayWarnings.stream()
            .filter(
                d -> d.getMessage(Locale.ENGLISH).contains("mismatched type parameter nullability"))
            .count();
    assertEquals(
        "Unexpected [NullAway] warning count in MismatchDiagnosticBench (diagnostics: "
            + nullAwayWarnings
            + ")",
        38,
        nullAwayWarnings.size());
    assertEquals(
        "Unexpected detailed generic mismatch count in MismatchDiagnosticBench (diagnostics: "
            + nullAwayWarnings
            + ")",
        34,
        mismatchMessages);
    assertEquals(
        "Unexpected lambda/method-ref mismatch count in MismatchDiagnosticBench (diagnostics: "
            + nullAwayWarnings
            + ")",
        3,
        lambdaAndMethodRefMessages);
  }
}
