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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/**
 * Verifies every {@link GrowthFamily} registered in {@link GrowthFamily#all()}: distinct keys,
 * strictly increasing sizes, size validation, clean compilation at both smallest and largest sizes
 * for non-exponential families, and real mismatch diagnostics for {@code mismatch-bound-graph}.
 */
public class GrowthGeneratorsTest {

  @Test
  public void everyGrowthFamilyHasDistinctKindAndNameAndStrictlyIncreasingSizes() {
    ImmutableList<GrowthFamily> all = GrowthFamily.all();
    assertThat(all).isNotEmpty();
    List<String> keys = new ArrayList<>();
    for (GrowthFamily family : all) {
      assertThat(family.kind()).isNotEmpty();
      assertThat(family.name()).isNotEmpty();
      keys.add(family.kind() + "\t" + family.name());
      ImmutableList<Integer> sizes = family.sizes();
      assertThat(sizes).isNotEmpty();
      for (int i = 1; i < sizes.size(); i++) {
        assertThat(sizes.get(i)).isGreaterThan(sizes.get(i - 1));
      }
      assertThrows(IllegalArgumentException.class, () -> family.source(0));
    }
    assertThat(keys).containsNoDuplicates();
  }

  @Test
  public void nonBoundGraphFamiliesCompileAtSmallestAndLargestSafeSizes() {
    Compiler compiler = new Compiler();
    List<String> failures = new ArrayList<>();
    for (GrowthFamily family : GrowthFamily.all()) {
      if (family.kind().equals(BoundGraphGenerator.KIND)) {
        continue;
      }
      Set<Integer> sizesToTest = new LinkedHashSet<>();
      sizesToTest.add(family.sizes().get(0));
      // var-chain families reproduce open exponential/overflow issues (#2272, #2322) at larger
      // sizes, so test their smallest size only here and both endpoints for every other family.
      if (!family.kind().equals(VarChainGrowthGenerator.KIND)) {
        sizesToTest.add(family.sizes().get(family.sizes().size() - 1));
      }
      for (int size : sizesToTest) {
        Source source = family.source(size);
        if (!compiler.compileWithoutNullAwayInMemory(List.of(source))) {
          failures.add(
              family.kind() + " " + family.name() + " at " + size + ": plain javac failed");
        }
        for (String config : OracleRunner.GROWTH_CONFIGS) {
          Compiler.Outcome outcome =
              compiler.runNullAway(List.of(source), OracleRunner.CONFIGS.get(config), null);
          if (outcome.status() != Compiler.Status.OK) {
            failures.add(
                family.kind()
                    + " "
                    + family.name()
                    + " at "
                    + size
                    + " under "
                    + config
                    + ": "
                    + outcome.status()
                    + " "
                    + outcome.detail());
          }
        }
      }
    }
    assertThat(failures).isEmpty();
  }

  @Test
  public void mismatchBoundGraphEmitsExpectedBoundTraversalMismatchWarning() {
    GrowthFamily family =
        new InferenceAndMismatchGrowthGenerator.Family(
            InferenceAndMismatchGrowthGenerator.Shape.MISMATCH_BOUND_GRAPH);
    Compiler compiler = new Compiler();
    for (String config : OracleRunner.GROWTH_CONFIGS) {
      Compiler.Outcome outcome =
          compiler.runNullAway(List.of(family.source(4)), OracleRunner.CONFIGS.get(config), null);
      assertThat(outcome.status()).isEqualTo(Compiler.Status.OK);
      // JSpecifyExperimental enables HandleWildcardGenerics, which traverses the implicit wildcard
      // bounds across all 4 shared levels; jspecify-nullmarked checks only the outer type arg.
      String expected =
          config.equals("jspecify-experimental")
              ? "incompatible nullability in type argument for X of L4 and 4 other differing"
                  + " positions"
              : "incompatible nullability in type argument for X of L4:";
      assertThat(outcome.warnings().stream().map(Compiler.Warning::message).toList())
          .comparingElementsUsing(
              com.google.common.truth.Correspondence.from(String::contains, "contains"))
          .contains(expected);
    }
  }
}
