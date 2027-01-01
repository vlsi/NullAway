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

/**
 * A parameterized family of programs whose input size scales along one axis, so that {@link
 * GrowthOracle} can detect super-linear growth in NullAway's checking cost.
 *
 * <p>Every family is identified by the pair of {@link #kind()} and {@link #name()}, which must be
 * unique across all registered families.
 */
interface GrowthFamily {

  /** The category of this family, such as {@code bound-graph} or {@code var-chain}. */
  String kind();

  /** The name of this family within its {@link #kind()}. */
  String name();

  /** The sizes at which {@link GrowthOracle} compiles this family, in increasing order. */
  ImmutableList<Integer> sizes();

  /**
   * Returns the program at {@code size}.
   *
   * @throws IllegalArgumentException if {@code size} is not supported by this family
   */
  Source source(int size);

  /** Returns every growth family across all built-in generators, in deterministic order. */
  static ImmutableList<GrowthFamily> all() {
    return ImmutableList.<GrowthFamily>builder()
        .addAll(BoundGraphGenerator.families())
        .addAll(VarChainGrowthGenerator.families())
        .addAll(FluentChainGrowthGenerator.families())
        .addAll(DataflowScalingGenerator.families())
        .addAll(InferenceAndMismatchGrowthGenerator.families())
        .build();
  }
}
