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
 * Generates programs that scale NullAway's dataflow and CFG analysis along five axes: many
 * dereferences in one method (#1327), constructor field reads after a safe-init helper (#2079,
 * #2137/#2139), stream {@code filter} block lambdas with many {@code return} statements (#2139),
 * nested lambdas, and {@code @EnsuresNonNullIf} contract checks (#2137).
 *
 * <p>Flat statement/member families scale up to 256 so that a quadratic dataflow rerun (such as
 * re-analyzing an N-statement helper or filter predicate N times) visibly crosses the allocation
 * threshold while linear analysis stays well under budget.
 */
final class DataflowScalingGenerator {

  /** The {@link GrowthFamily#kind()} of every family this generator produces. */
  static final String KIND = "dataflow";

  /** Sizes for flat statement/member scaling families. */
  static final ImmutableList<Integer> LINEAR_SIZES = ImmutableList.of(16, 32, 64, 128, 256);

  /** Nesting depths for nested lambdas. */
  static final ImmutableList<Integer> NESTING_SIZES =
      ImmutableList.of(2, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16);

  private DataflowScalingGenerator() {}

  /** Which dataflow scaling pattern a family builds. */
  enum Shape {
    /** Method with N guarded dereferences (#1327). */
    DEREFERENCES("dereferences", LINEAR_SIZES),
    /** Constructor with N field reads calling a private safe-init helper (#2079, #2139). */
    CONSTRUCTOR_SAFE_INIT("constructor-safe-init", LINEAR_SIZES),
    /** Stream {@code filter} block lambda with N {@code return} statements (#2139). */
    STREAM_FILTER_RETURNS("stream-filter-returns", LINEAR_SIZES),
    /** N nested lambdas capturing and dereferencing a checked local. */
    NESTED_LAMBDAS("nested-lambdas", NESTING_SIZES),
    /** N {@code @EnsuresNonNullIf} helper methods and checks in one caller (#2137). */
    ENSURES_NONNULL_IF("ensures-nonnull-if", LINEAR_SIZES);

    private final String familyName;
    private final ImmutableList<Integer> sizes;

    Shape(String familyName, ImmutableList<Integer> sizes) {
      this.familyName = familyName;
      this.sizes = sizes;
    }

    String familyName() {
      return familyName;
    }

    ImmutableList<Integer> sizes() {
      return sizes;
    }
  }

  /** One dataflow-scaling growth family. */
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
      return shape.sizes();
    }

    @Override
    public Source source(int size) {
      if (size < 1) {
        throw new IllegalArgumentException("size must be at least 1, found " + size);
      }
      String text =
          switch (shape) {
            case DEREFERENCES -> dereferences(size);
            case CONSTRUCTOR_SAFE_INIT -> constructorSafeInit(size);
            case STREAM_FILTER_RETURNS -> streamFilterReturns(size);
            case NESTED_LAMBDAS -> nestedLambdas(size);
            case ENSURES_NONNULL_IF -> ensuresNonNullIf(size);
          };
      return new Source("com/uber/gen/Test.java", text);
    }
  }

  /** Returns all dataflow-scaling growth families, in declaration order. */
  static ImmutableList<Family> families() {
    ImmutableList.Builder<Family> result = ImmutableList.builder();
    for (Shape shape : Shape.values()) {
      result.add(new Family(shape));
    }
    return result.build();
  }

  private static String dereferences(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
            """);
    for (int i = 0; i < size; i++) {
      sb.append("  @Nullable String f").append(i).append(";\n");
    }
    sb.append("  int use(boolean[] flags) {\n    int acc = 0;\n");
    for (int i = 0; i < size; i++) {
      sb.append("    if (flags[")
          .append(i)
          .append("] && f")
          .append(i)
          .append(" != null) { acc += f")
          .append(i)
          .append(".length(); }\n");
    }
    sb.append("    return acc;\n  }\n}\n");
    return sb.toString();
  }

  private static String constructorSafeInit(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import org.jspecify.annotations.NullMarked;
            @NullMarked
            class Test {
            """);
    for (int i = 0; i < size; i++) {
      sb.append("  String f").append(i).append(";\n");
    }
    sb.append("  private void init(boolean flag) {\n");
    for (int i = 0; i < size; i++) {
      sb.append("    f")
          .append(i)
          .append(" = flag ? \"a")
          .append(i)
          .append("\" : \"b")
          .append(i)
          .append("\";\n");
    }
    sb.append("  }\n  Test(boolean flag) {\n    init(flag);\n    int acc = 0;\n");
    for (int i = 0; i < size; i++) {
      sb.append("    acc += f").append(i).append(".length();\n");
    }
    sb.append("    if (acc < 0) { throw new IllegalStateException(); }\n  }\n}\n");
    return sb.toString();
  }

  private static String streamFilterReturns(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import java.util.stream.Stream;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              static class Item {
                int id;
                @Nullable String f;
              }
              Stream<Integer> use(Stream<Item> stream) {
                return stream
                    .filter(p -> {
            """);
    for (int i = 0; i < size; i++) {
      sb.append("          if (p.id == ").append(i).append(") { return p.f != null; }\n");
    }
    sb.append(
        """
                  return p.f != null;
                })
                .map(p -> p.f.length());
          }
        }
        """);
    return sb.toString();
  }

  private static String nestedLambdas(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import java.util.function.Supplier;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              int use(@Nullable String seed) {
                String nonNull = seed == null ? "" : seed;
            """);
    for (int i = 0; i < size; i++) {
      sb.append("    Supplier<Integer> s").append(i).append(" = () -> {\n");
      sb.append("      int v").append(i).append(" = nonNull.length();\n");
    }
    sb.append("      return v").append(size - 1).append(";\n");
    for (int i = size - 1; i >= 0; i--) {
      if (i == size - 1) {
        sb.append("    };\n");
      } else {
        sb.append("      return v")
            .append(i)
            .append(" + s")
            .append(i + 1)
            .append(".get();\n    };\n");
      }
    }
    sb.append("    return s0.get();\n  }\n}\n");
    return sb.toString();
  }

  private static String ensuresNonNullIf(int size) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import com.uber.nullaway.annotations.EnsuresNonNullIf;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
            """);
    for (int i = 0; i < size; i++) {
      sb.append("  @Nullable String f").append(i).append(";\n");
    }
    for (int i = 0; i < size; i++) {
      sb.append("  @EnsuresNonNullIf(value = \"f")
          .append(i)
          .append("\", result = true)\n  boolean has")
          .append(i)
          .append("() { return f")
          .append(i)
          .append(" != null; }\n");
    }
    sb.append("  int use() {\n    int acc = 0;\n");
    for (int i = 0; i < size; i++) {
      sb.append("    if (has")
          .append(i)
          .append("()) { acc += f")
          .append(i)
          .append(".length(); }\n");
    }
    sb.append("    return acc;\n  }\n}\n");
    return sb.toString();
  }
}
