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

/**
 * Compiles {@code GenericsAndHandlersBench.java} in JSpecify mode with optional emptiness and
 * contract checking enabled, benchmarking NullAway's modern generics, inference, and handler hot
 * paths.
 */
public class GenericsAndHandlersMicroBenchmarkCompiler {

  static final List<String> EXTRA_ERROR_PRONE_ARGS =
      List.of(
          "-XepOpt:NullAway:JSpecifyMode=true",
          "-XepOpt:NullAway:JSpecifyExperimental=true",
          "-XepOpt:NullAway:CheckOptionalEmptiness=true",
          "-XepOpt:NullAway:CheckContracts=true");

  private static final String SOURCE =
      NullawayJavac.readResource(
          GenericsAndHandlersMicroBenchmarkCompiler.class, "GenericsAndHandlersBench.java");

  private final NullawayJavac nullawayJavac;

  public GenericsAndHandlersMicroBenchmarkCompiler() throws IOException {
    this(true);
  }

  /**
   * Creates a generics-and-handlers microbenchmark compiler with configurable NullAway enablement.
   *
   * @param nullAwayEnabled whether to enable NullAway during compilation (when {@code false}, runs
   *     javac with Error Prone loaded and {@code -Xep:NullAway:OFF})
   * @throws IOException if setup fails
   */
  public GenericsAndHandlersMicroBenchmarkCompiler(boolean nullAwayEnabled) throws IOException {
    nullawayJavac =
        NullawayJavac.createFromSourceString(
            "GenericsAndHandlersBench",
            SOURCE,
            "com.uber.nullaway.testdata",
            EXTRA_ERROR_PRONE_ARGS,
            nullAwayEnabled,
            NullawayJavac.NullAwaySeverity.ERROR);
  }

  public boolean compile() {
    return nullawayJavac.compile();
  }
}
