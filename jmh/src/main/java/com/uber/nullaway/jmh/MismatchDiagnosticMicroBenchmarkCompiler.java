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

import java.io.IOException;
import java.util.List;
import javax.tools.DiagnosticListener;
import javax.tools.JavaFileObject;
import org.jspecify.annotations.Nullable;

/**
 * Compiles {@code MismatchDiagnosticBench.java} in JSpecify mode at {@link
 * NullawayJavac.NullAwaySeverity#WARN} severity so compilation succeeds while exercising NullAway's
 * generic mismatch diagnostic path ({@code NullabilityMismatchMessage} and {@code
 * NullabilityMismatches}).
 */
public class MismatchDiagnosticMicroBenchmarkCompiler {

  private static final List<String> EXTRA_ERROR_PRONE_ARGS =
      List.of("-XepOpt:NullAway:JSpecifyMode=true", "-XepOpt:NullAway:JSpecifyExperimental=true");

  private static final String SOURCE =
      NullawayJavac.readResource(
          MismatchDiagnosticMicroBenchmarkCompiler.class, "MismatchDiagnosticBench.java");

  private final NullawayJavac nullawayJavac;

  public MismatchDiagnosticMicroBenchmarkCompiler() throws IOException {
    this(true);
  }

  /**
   * Creates a mismatch-diagnostic microbenchmark compiler with configurable NullAway enablement.
   *
   * @param nullAwayEnabled whether to enable NullAway during compilation (when {@code false}, runs
   *     javac with Error Prone loaded and {@code -Xep:NullAway:OFF})
   * @throws IOException if setup fails
   */
  public MismatchDiagnosticMicroBenchmarkCompiler(boolean nullAwayEnabled) throws IOException {
    nullawayJavac =
        NullawayJavac.createFromSourceString(
            "MismatchDiagnosticBench",
            SOURCE,
            "com.uber.nullaway.testdata",
            EXTRA_ERROR_PRONE_ARGS,
            nullAwayEnabled,
            NullawayJavac.NullAwaySeverity.WARN);
  }

  /**
   * Package-private constructor accepting a custom {@link DiagnosticListener} so unit tests can
   * verify that NullAway emits the expected mismatch warning diagnostics.
   */
  MismatchDiagnosticMicroBenchmarkCompiler(
      boolean nullAwayEnabled, @Nullable DiagnosticListener<JavaFileObject> diagnosticListener)
      throws IOException {
    nullawayJavac =
        NullawayJavac.createFromSourceString(
            "MismatchDiagnosticBench",
            SOURCE,
            "com.uber.nullaway.testdata",
            EXTRA_ERROR_PRONE_ARGS,
            nullAwayEnabled,
            NullawayJavac.NullAwaySeverity.WARN,
            diagnosticListener);
  }

  public boolean compile() {
    return nullawayJavac.compile();
  }
}
