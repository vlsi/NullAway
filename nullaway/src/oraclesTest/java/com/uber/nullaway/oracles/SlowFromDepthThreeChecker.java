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

import com.google.errorprone.BugPattern;
import com.google.errorprone.VisitorState;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.matchers.Description;
import com.sun.source.tree.ClassTree;

/**
 * Allocates over twice {@link GrowthOracle#SLOW_BYTES} on an interface named {@code A3}, which a
 * {@link BoundGraphGenerator} program declares from depth 3, standing in for a NullAway run whose
 * cost explodes with the depth without relying on wall-clock sleeping.
 */
@BugPattern(summary = "Allocates heavily on A3", severity = BugPattern.SeverityLevel.WARNING)
public class SlowFromDepthThreeChecker extends BugChecker implements BugChecker.ClassTreeMatcher {

  /** Volatile sink so the JIT cannot eliminate the allocation loop. */
  static volatile byte[] sink = new byte[0];

  @Override
  public Description matchClass(ClassTree tree, VisitorState state) {
    if (tree.getSimpleName().contentEquals("A3")) {
      // 520 MiB exceeds 2 * SLOW_BYTES (512 MiB), so GrowthOracle flags it without repeating.
      for (int i = 0; i < 520; i++) {
        sink = new byte[1024 * 1024];
      }
      if (sink.length == 0) {
        throw new AssertionError();
      }
    }
    return Description.NO_MATCH;
  }
}
