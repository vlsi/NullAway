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
 * Generates fluent chains of generic instance method calls with type variables and lambda
 * arguments, covering receiver-chain re-inference (#1896).
 */
final class FluentChainGrowthGenerator {

  /** The {@link GrowthFamily#kind()} of every family this generator produces. */
  static final String KIND = "fluent-chain";

  /** Chain lengths compiled by {@link GrowthOracle}. */
  static final ImmutableList<Integer> SIZES = ImmutableList.of(2, 4, 6, 8, 12, 16, 24, 32, 48);

  private FluentChainGrowthGenerator() {}

  /** Which fluent chain shape a family builds. */
  enum Shape {
    /** {@code response.path(...).entity(...).isEqualTo(...)} repeated N times (#1896). */
    GENERIC_RECEIVER("generic-receiver"),
    /** {@code flow.map(x -> x)} repeated N times with generic return and lambda argument. */
    GENERIC_LAMBDA("generic-lambda"),
    /** {@code pipe.step(seed, (a, b) -> c ? a : b)} repeated N times with two type variables. */
    GENERIC_BI_LAMBDA("generic-bi-lambda");

    private final String familyName;

    Shape(String familyName) {
      this.familyName = familyName;
    }

    String familyName() {
      return familyName;
    }
  }

  /** One fluent-chain growth family. */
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
            case GENERIC_RECEIVER -> genericReceiver(size);
            case GENERIC_LAMBDA -> genericLambda(size);
            case GENERIC_BI_LAMBDA -> genericBiLambda(size);
          };
      return new Source("com/uber/gen/Test.java", text);
    }
  }

  /** Returns all fluent-chain growth families, in declaration order. */
  static ImmutableList<Family> families() {
    ImmutableList.Builder<Family> result = ImmutableList.builder();
    for (Shape shape : Shape.values()) {
      result.add(new Family(shape));
    }
    return result.build();
  }

  private static String genericReceiver(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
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
                response
            """);
    for (int i = 0; i < size; i++) {
      sb.append("        .path(\"field\").entity(String.class).isEqualTo(\"value\")\n");
    }
    sb.append("        .path(\"end\");\n  }\n}\n");
    return sb.toString();
  }

  private static String genericLambda(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import java.util.function.Function;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Flow<T extends @Nullable Object> {
                <U extends @Nullable Object> Flow<U> map(Function<T, U> fn);
                T get();
              }
              static @Nullable String test(Flow<@Nullable String> start) {
                return start
            """);
    for (int i = 0; i < size; i++) {
      sb.append("        .map(x -> x)\n");
    }
    sb.append("        .get();\n  }\n}\n");
    return sb.toString();
  }

  private static String genericBiLambda(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import java.util.function.BiFunction;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface Pipe<T extends @Nullable Object> {
                <U extends @Nullable Object> Pipe<U> step(U fallback, BiFunction<T, U, U> fn);
                T finish();
              }
              static @Nullable String test(
                  Pipe<@Nullable String> start, @Nullable String seed, boolean c) {
                return start
            """);
    for (int i = 0; i < size; i++) {
      sb.append("        .step(seed, (a, b) -> c ? a : b)\n");
    }
    sb.append("        .finish();\n  }\n}\n");
    return sb.toString();
  }
}
