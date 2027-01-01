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
 * Generates programs that stress generic call-tree inference, wide reordered intersection bounds,
 * and diagnostic formatting on shared bound-graph mismatches ({@code NullabilityMismatchMessage}).
 */
final class InferenceAndMismatchGrowthGenerator {

  /** The {@link GrowthFamily#kind()} of every family this generator produces. */
  static final String KIND = "inference-mismatch";

  /**
   * Depths for balanced binary call trees (2^depth - 1 nested calls). Capped at 6 (63 calls,
   * matching {@code GenericInferencePerformanceTests}) so plain {@code javac} stays small while
   * super-linear NullAway inference still blows past the threshold.
   */
  static final ImmutableList<Integer> TREE_DEPTHS = ImmutableList.of(2, 3, 4, 5, 6);

  /** Component counts for wide intersection bounds. */
  static final ImmutableList<Integer> WIDTHS = ImmutableList.of(4, 8, 12, 16, 24, 32, 48, 64);

  /** Depths for mismatch-producing shared bound graphs. */
  static final ImmutableList<Integer> GRAPH_DEPTHS =
      ImmutableList.of(2, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16);

  private InferenceAndMismatchGrowthGenerator() {}

  /** Which inference or mismatch pattern a family builds. */
  enum Shape {
    /** Balanced binary generic call tree {@code join(join(...), join(...))}. */
    BINARY_CALL_TREE("binary-call-tree", TREE_DEPTHS),
    /** Wide intersection bounds {@code T extends C0<...> & ... & CN<...>} with reordered bounds. */
    WIDE_INTERSECTION("wide-intersection", WIDTHS),
    /**
     * Shared bound graph where each level forwards a differing type argument into both branches of
     * its wildcard bound, forcing both checking and {@code NullabilityMismatchMessage} to walk the
     * graph.
     */
    MISMATCH_BOUND_GRAPH("mismatch-bound-graph", GRAPH_DEPTHS);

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

  /** One inference-and-mismatch growth family. */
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
            case BINARY_CALL_TREE -> binaryCallTree(size);
            case WIDE_INTERSECTION -> wideIntersection(size);
            case MISMATCH_BOUND_GRAPH -> mismatchBoundGraph(size);
          };
      return new Source("com/uber/gen/Test.java", text);
    }
  }

  /** Returns all inference-and-mismatch growth families, in declaration order. */
  static ImmutableList<Family> families() {
    ImmutableList.Builder<Family> result = ImmutableList.builder();
    for (Shape shape : Shape.values()) {
      result.add(new Family(shape));
    }
    return result.build();
  }

  private static String binaryCallTree(int depth) {
    String expr = "seed";
    for (int level = 0; level < depth; level++) {
      expr = "join(" + expr + ", " + expr + ")";
    }
    return """
    package com.uber.gen;
    import org.jspecify.annotations.NullMarked;
    import org.jspecify.annotations.Nullable;
    @NullMarked
    class Test {
      static <T extends @Nullable Object> T join(T a, T b) { return a; }
      @Nullable String use(@Nullable String seed) {
        return %s;
      }
    }
    """
        .formatted(expr);
  }

  /**
   * Builds two distinct {@code @NullMarked} types whose wildcard bounds are wide intersections with
   * reversed component order and mixed nullable/non-null component arguments, so NullAway cannot
   * short-circuit via type identity and must match all {@code width} components.
   */
  private static String wideIntersection(int width) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import java.util.List;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            abstract class Test {
            """);
    for (int i = 0; i < width; i++) {
      sb.append("  interface C").append(i).append("<T extends @Nullable Object> {}\n");
    }
    sb.append("  interface Base<T extends ");
    for (int i = 0; i < width; i++) {
      if (i > 0) {
        sb.append(" & ");
      }
      sb.append("C").append(i).append(i % 2 == 0 ? "<@Nullable String>" : "<String>");
    }
    sb.append("> {}\n  interface Sub<T extends ");
    for (int i = width - 1; i >= 0; i--) {
      if (i < width - 1) {
        sb.append(" & ");
      }
      sb.append("C").append(i).append(i % 2 == 0 ? "<@Nullable String>" : "<String>");
    }
    sb.append(
        """
        > extends Base<T> {}
          abstract Sub<?> get();
          abstract List<Sub<?>> getList();
          void use(Test t) {
            Base<?> x = t.get();
            List<? extends Base<?>> y = t.getList();
          }
        }
        """);
    return sb.toString();
  }

  /**
   * Builds a shared bound graph where each {@code L<i>} forwards its {@code X} argument into both
   * {@code L<i-1><X, ?>} branches of its wildcard bound, so comparing {@code L<d><@Nullable String,
   * ?>} to {@code L<d><String, ?>} mismatches at every level and forces {@code
   * NullabilityMismatchMessage} to traverse the graph.
   */
  private static String mismatchBoundGraph(int depth) {
    StringBuilder sb =
        new StringBuilder(
            """
            package com.uber.gen;
            import org.jspecify.annotations.NullMarked;
            import org.jspecify.annotations.Nullable;
            @NullMarked
            class Test {
              interface P<A extends @Nullable Object, B extends @Nullable Object> {}
              interface L0<X extends @Nullable Object, T> {}
            """);
    for (int k = 1; k <= depth; k++) {
      sb.append("  interface L")
          .append(k)
          .append("<X extends @Nullable Object, T extends P<L")
          .append(k - 1)
          .append("<X, ?>, L")
          .append(k - 1)
          .append("<X, ?>>> {}\n");
    }
    sb.append("  void use(L")
        .append(depth)
        .append("<@Nullable String, ?> source) {\n")
        .append("    L")
        .append(depth)
        .append("<String, ?> target = source;\n")
        .append("  }\n}\n");
    return sb.toString();
  }
}
