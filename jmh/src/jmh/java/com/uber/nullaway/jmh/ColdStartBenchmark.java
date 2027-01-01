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
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Single-shot cold-start benchmark measuring per-process initialization cost (Error Prone and
 * NullAway loading, stubx deserialization, library model initialization, and JSpecify handler
 * setup) on the first compilation in each forked JVM.
 *
 * <p>Kept in its own class and excluded from steady-state Gradle profiles ({@code full}, {@code
 * pr}, {@code smoke}) so those profiles' warmup settings never mask cold-start cost. Run via {@code
 * -PjmhProfile=coldstart}.
 */
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 0)
@Measurement(iterations = 1)
@State(Scope.Benchmark)
public class ColdStartBenchmark {

  @Param({"true"})
  public boolean nullAwayEnabled;

  private GenericsAndHandlersMicroBenchmarkCompiler compiler;

  @Setup
  public void setup() throws IOException {
    compiler = new GenericsAndHandlersMicroBenchmarkCompiler(nullAwayEnabled);
  }

  @Benchmark
  public void compile(Blackhole bh) {
    boolean success = compiler.compile();
    if (!success) {
      throw new IllegalStateException("ColdStartBenchmark compilation failed");
    }
    bh.consume(success);
  }
}
