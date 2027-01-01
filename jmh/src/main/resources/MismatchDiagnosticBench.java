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

package com.uber.nullaway.testdata;

import java.io.Serializable;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.NullUnmarked;
import org.jspecify.annotations.Nullable;

/**
 * Synthetic JSpecify benchmark containing intentional generic, wildcard, array, type-variable,
 * intersection, supertype-view, lambda, and method-reference nullability mismatches. Compiled at
 * {@code WARN} severity so compilation succeeds while exercising {@code NullabilityMismatchMessage}
 * and {@code NullabilityMismatches}.
 */
@NullMarked
public final class MismatchDiagnosticBench {

  static class Box<T extends @Nullable Object> {
    final T value;

    Box(T value) {
      this.value = value;
    }
  }

  static class Pair<A extends @Nullable Object, B extends @Nullable Object> {
    final A first;
    final B second;

    Pair(A first, B second) {
      this.first = first;
      this.second = second;
    }
  }

  static class Triple<
      A extends @Nullable Object, B extends @Nullable Object, C extends @Nullable Object> {
    final A a;
    final B b;
    final C c;

    Triple(A a, B b, C c) {
      this.a = a;
      this.b = b;
      this.c = c;
    }
  }

  static class SixTuple<
      A extends @Nullable Object,
      B extends @Nullable Object,
      C extends @Nullable Object,
      D extends @Nullable Object,
      E extends @Nullable Object,
      F extends @Nullable Object> {}

  static class NullableKeyMap<K extends @Nullable Object, V extends @Nullable Object> {}

  static class BaseBox<T extends @Nullable Object> {}

  static class NullableListSub extends BaseBox<List<@Nullable String>> {}

  static class MixedSub<T extends @Nullable Object> extends Pair<T, List<@Nullable String>> {
    MixedSub(T first, List<@Nullable String> second) {
      super(first, second);
    }
  }

  static class DupSub<T extends @Nullable Object> extends Pair<T, List<T>> {
    DupSub(T first, List<T> second) {
      super(first, second);
    }
  }

  static class NullableBase<U extends @Nullable Object> {}

  static class NarrowBoundSub<T extends List<String>> extends NullableBase<T> {}

  @NullUnmarked
  static class UnmarkedHolder<T> {}

  static <T extends @Nullable Object> Pair<T, T> duplicate(Box<T> box) {
    return new Pair<>(box.value, box.value);
  }

  static List<@Nullable String> makeNullableList() {
    throw new UnsupportedOperationException();
  }

  static Map<String, @Nullable Integer> makeNullableValueMap() {
    throw new UnsupportedOperationException();
  }

  static Box<List<@Nullable String>> wrapNullableList(String key) {
    throw new UnsupportedOperationException();
  }

  static void acceptList(List<String> list) {}

  static void acceptNullableList(List<@Nullable String> list) {}

  static void acceptNestedMap(Map<String, List<Set<Integer>>> map) {}

  static void acceptPair(Pair<String, List<Integer>> pair) {}

  static void acceptSixTuple(SixTuple<String, Integer, Long, Double, Boolean, Character> t) {}

  @FunctionalInterface
  interface MapSupplier {
    Map<String, Integer> get();
  }

  static void acceptNonNullArray(String[] arr) {}

  static void acceptArray2D(String[][] arr) {}

  static void acceptGenericArray(List<String>[] arr) {}

  static void acceptBaseBox(BaseBox<List<String>> box) {}

  static void acceptConsumerSuperNullable(Consumer<? super @Nullable String> c) {}

  static void acceptBoxSuperList(Box<? super List<String>> b) {}

  static void acceptDoubleSuper(Box<? super Box<? super String>> b) {}

  static void acceptFunction(Function<String, Integer> fn) {}

  static void acceptListSupplier(Supplier<List<String>> sup) {}

  static void acceptBoxFunction(Function<String, Box<List<String>>> fn) {}

  // 1. Direct invariant mismatch: List<@Nullable String> -> List<String>
  public void mismatch01InvariantNullableToNonNull(List<@Nullable String> src) {
    List<String> dst = src;
    acceptList(dst);
  }

  // 2. Reverse invariant mismatch: List<String> -> List<@Nullable String>
  public void mismatch02InvariantNonNullToNullable(List<String> src) {
    List<@Nullable String> dst = src;
    acceptNullableList(dst);
  }

  // 3. Deeply nested parameterized type mismatch
  public void mismatch03DeeplyNestedMap(Map<String, List<Set<@Nullable Integer>>> src) {
    acceptNestedMap(src);
  }

  // 4. Two differing positions in Map
  public void mismatch04TwoPositionsMap(Map<@Nullable String, @Nullable Integer> src) {
    Map<String, Integer> dst = src;
    dst.size();
  }

  // 5. Three differing nested positions in Triple
  public void mismatch05ThreePositionsTriple(
      Triple<@Nullable String, List<@Nullable Integer>, Set<@Nullable Long>> src) {
    Triple<String, List<Integer>, Set<Long>> dst = src;
    dst.toString();
  }

  // 6. More than 5 differing positions (triggers MAX_LISTED_MISMATCHES truncation note)
  public void mismatch06SixPositionsTruncation(
      SixTuple<
              @Nullable String,
              @Nullable Integer,
              @Nullable Long,
              @Nullable Double,
              @Nullable Boolean,
              @Nullable Character>
          src) {
    acceptSixTuple(src);
  }

  // 7. Nested 7+ differing positions
  public void mismatch07NestedSevenPositions(
      Pair<
              @Nullable String,
              SixTuple<
                  @Nullable String,
                  @Nullable Integer,
                  @Nullable Long,
                  @Nullable Double,
                  @Nullable Boolean,
                  @Nullable Character>>
          src) {
    Pair<String, SixTuple<String, Integer, Long, Double, Boolean, Character>> dst = src;
    dst.toString();
  }

  // 8. Bare wildcard implicit @Nullable Object upper bound
  public void mismatch08BareWildcardImplicitBound(NullableKeyMap<?, String> src) {
    NullableKeyMap<? extends Object, String> dst = src;
    dst.toString();
  }

  // 9. Explicit wildcard upper bound mismatch
  public void mismatch09ExplicitWildcardUpperBound(List<? extends @Nullable CharSequence> src) {
    List<? extends CharSequence> dst = src;
    dst.size();
  }

  // 10. Nested wildcard upper bounds
  public void mismatch10NestedWildcardUpperBound(
      Map<String, ? extends List<? extends @Nullable Number>> src) {
    Map<String, ? extends List<? extends Number>> dst = src;
    dst.size();
  }

  // 11. Lower-bounded wildcard reversing subtype direction (? super @Nullable String)
  public void mismatch11LowerBoundReversedDirection(Consumer<String> src) {
    acceptConsumerSuperNullable(src);
  }

  // 12. Lower-bounded wildcard with invariant inner difference
  public void mismatch12LowerBoundInnerInvariant(Box<List<@Nullable String>> src) {
    acceptBoxSuperList(src);
  }

  // 13. Double lower-bounded wildcard restoring original subtype direction
  public void mismatch13DoubleLowerBound(Box<Box<? super @Nullable String>> src) {
    acceptDoubleSuper(src);
  }

  // 14. Supertype view mismatch (source supertype line)
  public void mismatch14SupertypeView(NullableListSub src) {
    acceptBaseBox(src);
  }

  // 15. Supertype view with both carried-over type arg and supertype-defined type arg
  public void mismatch15SupertypeViewMixed(MixedSub<@Nullable Integer> src) {
    Pair<Integer, List<String>> dst = src;
    dst.toString();
  }

  // 16. Supertype view duplicating one type arg into two positions (nested caret rows)
  public void mismatch16SupertypeViewDuplicatedArg(DupSub<@Nullable String> src) {
    Pair<String, List<String>> dst = src;
    dst.toString();
  }

  // 17. Supertype view nested inside a List wildcard
  public void mismatch17SupertypeViewInsideList(List<NullableListSub> src) {
    List<? extends BaseBox<List<String>>> dst = src;
    dst.size();
  }

  // 18. Captured wildcard through generic method
  public void mismatch18CapturedWildcard(Box<?> src) {
    Pair<? extends Object, ? extends Object> dst = duplicate(src);
    dst.toString();
  }

  // 19. Wildcard with differing declared bound on subclass vs superclass
  public void mismatch19SubclassWildcardBound(NarrowBoundSub<?> src) {
    NullableBase<? extends List<String>> dst = src;
    dst.toString();
  }

  // 20. Unannotated generic class bare wildcard implicit bound
  public void mismatch20UnmarkedWildcardBound(UnmarkedHolder<?> src) {
    UnmarkedHolder<? extends Object> dst = src;
    dst.toString();
  }

  // 21. Array component nullable -> non-null
  public void mismatch21ArrayNullableToNonNull(@Nullable String[] src) {
    acceptNonNullArray(src);
  }

  // 22. Two-dimensional array inner-dimension nullable -> non-null
  public void mismatch22ArrayInnerDimNullable(String[] @Nullable [] src) {
    acceptArray2D(src);
  }

  // 23. Two-dimensional array component mismatch
  public void mismatch23TwoDimArray(@Nullable String[][] src) {
    acceptArray2D(src);
  }

  // 24. Array of parameterized types mismatch
  public void mismatch24GenericArray(List<@Nullable String>[] src) {
    acceptGenericArray(src);
  }

  // 25. Array nested inside generic container
  public void mismatch25ArrayInsideGeneric(List<@Nullable String[]> src) {
    List<String[]> dst = src;
    dst.size();
  }

  // 26. Type variable with non-null bound in nullable type argument position
  public <T extends CharSequence> void mismatch26TypeVarNullableArg(List<@Nullable T> src) {
    List<T> dst = src;
    dst.size();
  }

  // 27. Type variable with parameterized nullable bound
  public <T extends List<@Nullable String>> void mismatch27TypeVarParameterizedBound(List<T> src) {
    List<? extends List<String>> dst = src;
    dst.size();
  }

  // 28. Intersection type mismatch in Box
  public <T extends Comparable<T> & Serializable> void mismatch28IntersectionBox(
      Box<@Nullable T> src) {
    Box<T> dst = src;
    dst.toString();
  }

  // 29. Intersection type wildcard upper bound mismatch
  public <T extends Comparable<T> & Serializable> void mismatch29IntersectionWildcard(
      List<? extends @Nullable T> src) {
    List<? extends Comparable<T>> dst = src;
    dst.size();
  }

  // 30. Return statement generic mismatch
  public List<String> mismatch30ReturnGeneric(List<@Nullable String> src) {
    return src;
  }

  // 31. Method invocation argument generic mismatch
  public void mismatch31MethodArgNestedPair(Pair<@Nullable String, List<@Nullable Integer>> src) {
    acceptPair(src);
  }

  // 32. Explicit lambda parameter generic mismatch
  public void mismatch32LambdaExplicitParam() {
    Consumer<List<@Nullable String>> consumer = (List<String> xs) -> xs.size();
    consumer.accept(makeNullableList());
  }

  // 33. Block lambda return generic mismatch on @NullMarked functional interface
  public void mismatch33LambdaReturnMap() {
    MapSupplier sup =
        () -> {
          return makeNullableValueMap();
        };
    sup.get();
  }

  // 34. Method reference generic return mismatch
  public void mismatch34MethodRefList() {
    acceptListSupplier(MismatchDiagnosticBench::makeNullableList);
  }

  // 35. Method reference nested Box<List<...>> return mismatch
  public void mismatch35MethodRefNestedBox() {
    acceptBoxFunction(MismatchDiagnosticBench::wrapNullableList);
  }

  // 36. Functional interface variable assignment mismatch
  public void mismatch36FunctionalInterfaceAssignment(Function<String, @Nullable Integer> src) {
    acceptFunction(src);
  }

  // 37. Constructor / diamond generic mismatch
  public Box<List<String>> mismatch37ConstructorDiamond() {
    return new Box<>(makeNullableList());
  }
}
