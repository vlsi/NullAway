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
 * Generates chains of {@code var} locals whose initializers each reference the previous {@code var}
 * twice, covering super-linear re-inference of {@code var} initializers, {@code PolyNull} calls,
 * lambdas, and conditionals (#2272, #2322).
 *
 * <p>Every local in a chain keeps the flat static type {@code String} so that plain {@code javac}
 * stays linear while NullAway's nullability inference traverses the chain.
 */
final class VarChainGrowthGenerator {

  /** The {@link GrowthFamily#kind()} of every family this generator produces. */
  static final String KIND = "var-chain";

  /** Chain lengths compiled by {@link GrowthOracle}. */
  static final ImmutableList<Integer> SIZES = ImmutableList.of(2, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16);

  private VarChainGrowthGenerator() {}

  /** Which expression shape links each {@code var} to the previous one. */
  enum Shape {
    /** {@code var r_k = pick(r_{k-1}, r_{k-1})} (#2272). */
    VAR_PICK("var-pick"),
    /** {@code var r_k = opt.orElseGet(() -> c ? r_{k-1} : r_{k-1})} (#2272). */
    VAR_POLYNULL("var-polynull"),
    /** {@code Optional.orElseGet} {@code var} chain inside an implicitly typed lambda (#2272). */
    VAR_POLYNULL_IN_LAMBDA("var-polynull-in-lambda"),
    /** {@code var v_k = run(() -> pair(v_{k-1}, v_{k-1}))} (#2322). */
    VAR_LAMBDA("var-lambda"),
    /** {@code var r_k = c ? pick(r_{k-1}, r_{k-1}) : pick(r_{k-1}, r_{k-1})}. */
    VAR_CONDITIONAL("var-conditional");

    private final String familyName;

    Shape(String familyName) {
      this.familyName = familyName;
    }

    String familyName() {
      return familyName;
    }
  }

  /** One {@code var}-chain growth family. */
  record Family(Shape shape) implements GrowthFamily {

    @Override
    public String kind() {
      return KIND;
    }

    @Override
    public String name() {
      return shape.familyName();
    }

    @Override
    public ImmutableList<Integer> sizes() {
      return SIZES;
    }

    @Override
    public Source source(int size) {
      if (size < 1) {
        throw new IllegalArgumentException("size must be at least 1, found " + size);
      }
      String text =
          switch (shape) {
            case VAR_PICK -> varPick(size);
            case VAR_POLYNULL -> varPolyNull(size);
            case VAR_POLYNULL_IN_LAMBDA -> varPolyNullInLambda(size);
            case VAR_LAMBDA -> varLambda(size);
            case VAR_CONDITIONAL -> varConditional(size);
          };
      return new Source("com/uber/gen/Test.java", text);
    }
  }

  /** Returns all {@code var}-chain growth families, in declaration order. */
  static ImmutableList<Family> families() {
    ImmutableList.Builder<Family> result = ImmutableList.builder();
    for (Shape shape : Shape.values()) {
      result.add(new Family(shape));
    }
    return result.build();
  }

  private static String varPick(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static <T extends @Nullable Object> T pick(T a, T b) { return a; }
              String use(@Nullable String seed) {
                var r0 = pick(seed, seed);
            """);
    for (int k = 1; k <= size; k++) {
      sb.append("    var r")
          .append(k)
          .append(" = pick(r")
          .append(k - 1)
          .append(", r")
          .append(k - 1)
          .append(");\n");
    }
    sb.append("    return r").append(size).append(";\n  }\n}\n");
    return sb.toString();
  }

  private static String varPolyNull(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import java.util.Optional;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              String use(Optional<String> opt, @Nullable String seed, boolean c) {
                var r0 = opt.orElseGet(() -> seed);
            """);
    for (int k = 1; k <= size; k++) {
      sb.append("    var r")
          .append(k)
          .append(" = opt.orElseGet(() -> c ? r")
          .append(k - 1)
          .append(" : r")
          .append(k - 1)
          .append(");\n");
    }
    sb.append("    return r").append(size).append(";\n  }\n}\n");
    return sb.toString();
  }

  private static String varPolyNullInLambda(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import java.util.Optional;
            import java.util.function.Function;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static <T extends @Nullable Object> T consume(T value, Function<T, T> fn) {
                return fn.apply(value);
              }
              @Nullable String use(Optional<String> opt, @Nullable String seed, boolean c) {
                return consume(seed, s -> {
                  var r0 = opt.orElseGet(() -> s);
            """);
    for (int k = 1; k <= size; k++) {
      sb.append("      var r")
          .append(k)
          .append(" = opt.orElseGet(() -> c ? r")
          .append(k - 1)
          .append(" : r")
          .append(k - 1)
          .append(");\n");
    }
    sb.append("      return r").append(size).append(";\n    });\n  }\n}\n");
    return sb.toString();
  }

  private static String varLambda(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import java.util.function.Supplier;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static <T extends @Nullable Object> T run(Supplier<T> s) { return s.get(); }
              static <T extends @Nullable Object> T pair(T a, T b) { return a; }
              String use(@Nullable String seed) {
                var v0 = seed;
            """);
    for (int k = 1; k <= size; k++) {
      sb.append("    var v")
          .append(k)
          .append(" = run(() -> pair(v")
          .append(k - 1)
          .append(", v")
          .append(k - 1)
          .append("));\n");
    }
    sb.append("    return v").append(size).append(";\n  }\n}\n");
    return sb.toString();
  }

  private static String varConditional(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static <T extends @Nullable Object> T pick(T a, T b) { return a; }
              String use(@Nullable String seed, boolean c) {
                var r0 = seed;
            """);
    for (int k = 1; k <= size; k++) {
      sb.append("    var r")
          .append(k)
          .append(" = c ? pick(r")
          .append(k - 1)
          .append(", r")
          .append(k - 1)
          .append(") : pick(r")
          .append(k - 1)
          .append(", r")
          .append(k - 1)
          .append(");\n");
    }
    sb.append("    return r").append(size).append(";\n  }\n}\n");
    return sb.toString();
  }
}
