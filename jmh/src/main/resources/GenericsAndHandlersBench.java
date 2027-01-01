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
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Synthetic JSpecify microbenchmark exercising modern NullAway hot paths: generic method inference
 * and fluent generic call chains, {@code var} locals with generic and conditional initializers,
 * lambdas and method references with generic targets, {@code PolyNull} library models, {@code
 * Stream.filter}+{@code map} nullability propagation, {@code @Contract}/{@code @EnsuresNonNull}/
 * {@code @EnsuresNonNullIf}, {@code Optional.isPresent()}, and bounded wildcards and intersection
 * types.
 */
@NullMarked
public final class GenericsAndHandlersBench {

  @Retention(RetentionPolicy.CLASS)
  @Target(ElementType.METHOD)
  @interface Contract {
    String value();
  }

  @Retention(RetentionPolicy.CLASS)
  @Target(ElementType.METHOD)
  @interface EnsuresNonNull {
    String[] value();
  }

  @Retention(RetentionPolicy.CLASS)
  @Target(ElementType.METHOD)
  @interface EnsuresNonNullIf {
    String[] value();

    boolean result() default true;
  }

  static final class Box<T extends @Nullable Object> {
    private final T value;

    private Box(T value) {
      this.value = value;
    }

    static <T extends @Nullable Object> Box<T> of(T value) {
      return new Box<>(value);
    }

    T get() {
      return value;
    }

    <R extends @Nullable Object> Box<R> map(Function<? super T, ? extends R> fn) {
      return new Box<>(fn.apply(value));
    }

    <R extends @Nullable Object> Box<R> flatMap(Function<? super T, Box<R>> fn) {
      return fn.apply(value);
    }

    <U extends @Nullable Object, R extends @Nullable Object> Box<R> zip(
        Box<U> other, BiFunction<? super T, ? super U, ? extends R> combiner) {
      return new Box<>(combiner.apply(value, other.value));
    }

    Box<T> peek(Consumer<? super T> consumer) {
      consumer.accept(value);
      return this;
    }
  }

  static final class Result<T, E> {
    private final @Nullable T value;
    private final @Nullable E error;

    private Result(@Nullable T value, @Nullable E error) {
      this.value = value;
      this.error = error;
    }

    static <T, E> Result<T, E> ok(T value) {
      return new Result<>(value, null);
    }

    static <T, E> Result<T, E> err(E error) {
      return new Result<>(null, error);
    }

    <R> Result<R, E> map(Function<? super T, ? extends R> fn) {
      if (value != null) {
        return ok(fn.apply(value));
      }
      return err(Objects.requireNonNull(error));
    }

    <R> Result<R, E> flatMap(Function<? super T, Result<R, E>> fn) {
      if (value != null) {
        return fn.apply(value);
      }
      return err(Objects.requireNonNull(error));
    }

    <F> Result<T, F> mapError(Function<? super E, ? extends F> fn) {
      if (error != null) {
        return err(fn.apply(error));
      }
      return ok(Objects.requireNonNull(value));
    }

    T recover(Function<? super E, ? extends T> fallback) {
      if (value != null) {
        return value;
      }
      return fallback.apply(Objects.requireNonNull(error));
    }
  }

  static final class Pair<A extends @Nullable Object, B extends @Nullable Object> {
    final A first;
    final B second;

    Pair(A first, B second) {
      this.first = first;
      this.second = second;
    }

    static <A extends @Nullable Object, B extends @Nullable Object> Pair<A, B> of(A a, B b) {
      return new Pair<>(a, b);
    }

    <C extends @Nullable Object> Pair<C, B> mapFirst(Function<? super A, ? extends C> fn) {
      return new Pair<>(fn.apply(first), second);
    }

    <D extends @Nullable Object> Pair<A, D> mapSecond(Function<? super B, ? extends D> fn) {
      return new Pair<>(first, fn.apply(second));
    }
  }

  static final class Item {
    final String id;
    final @Nullable String label;
    final @Nullable Integer weight;

    Item(String id, @Nullable String label, @Nullable Integer weight) {
      this.id = id;
      this.label = label;
      this.weight = weight;
    }

    @Nullable String getLabel() {
      return label;
    }

    @Nullable Integer getWeight() {
      return weight;
    }
  }

  static class BaseState {
    @Nullable String primary;
    @Nullable List<String> entries;
    @Nullable Map<String, @Nullable String> metadata;

    @EnsuresNonNull("primary")
    void ensurePrimary() {
      if (this.primary == null) {
        this.primary = "default";
      }
    }

    @EnsuresNonNull({"primary", "entries"})
    void ensureInitialized() {
      ensurePrimary();
      if (this.entries == null) {
        this.entries = new ArrayList<>();
      }
    }

    @EnsuresNonNullIf(value = "primary", result = true)
    boolean hasPrimary() {
      return this.primary != null;
    }

    @EnsuresNonNullIf(
        value = {"primary", "entries"},
        result = true)
    boolean isReady() {
      return this.primary != null && this.entries != null;
    }

    @EnsuresNonNullIf(value = "metadata", result = true)
    boolean hasMetadata() {
      return this.metadata != null;
    }
  }

  static final class ExtendedState extends BaseState {
    @Override
    @EnsuresNonNull("primary")
    void ensurePrimary() {
      super.ensurePrimary();
    }

    @Override
    @EnsuresNonNull({"primary", "entries"})
    void ensureInitialized() {
      super.ensureInitialized();
      this.entries.add(this.primary);
    }

    @Override
    @EnsuresNonNullIf(value = "primary", result = true)
    boolean hasPrimary() {
      return super.hasPrimary();
    }

    @Override
    @EnsuresNonNullIf(
        value = {"primary", "entries"},
        result = true)
    boolean isReady() {
      return super.isReady();
    }
  }

  @Contract("null -> true; !null -> false")
  static boolean isNull(@Nullable Object obj) {
    return obj == null;
  }

  @Contract("null -> false; !null -> true")
  static boolean isPresent(@Nullable Object obj) {
    return obj != null;
  }

  @Contract("null -> fail")
  static void checkNotNull(@Nullable Object obj) {
    if (obj == null) {
      throw new IllegalArgumentException("null");
    }
  }

  @Contract("!null -> !null; null -> null")
  static @Nullable String trimOrNull(@Nullable String s) {
    return s == null ? null : s.trim();
  }

  @Contract("!null, _ -> !null; null, !null -> !null")
  static @Nullable String firstNonNull(@Nullable String a, @Nullable String b) {
    return a != null ? a : b;
  }

  static <T extends @Nullable Object> T identity(T value) {
    return value;
  }

  static <T extends @Nullable Object, R extends @Nullable Object> List<R> mapList(
      List<T> input, Function<? super T, ? extends R> mapper) {
    List<R> out = new ArrayList<>(input.size());
    for (T item : input) {
      out.add(mapper.apply(item));
    }
    return out;
  }

  static <K, V extends @Nullable Object, R extends @Nullable Object> Map<K, R> mapValues(
      Map<K, V> input, BiFunction<? super K, ? super V, ? extends R> mapper) {
    Map<K, R> out = new LinkedHashMap<>();
    for (Map.Entry<K, V> e : input.entrySet()) {
      out.put(e.getKey(), mapper.apply(e.getKey(), e.getValue()));
    }
    return out;
  }

  static int sink(int v) {
    return v * 31;
  }

  // 1. Generic method inference & fluent generic call chains
  public int fluentGenericChains(String seed, @Nullable String maybeSeed, int offset) {
    Box<Integer> chain1 =
        Box.of(seed)
            .map(String::trim)
            .map(s -> s + ":" + offset)
            .flatMap(s -> Box.of(s.toUpperCase(Locale.ROOT)))
            .map(String::length)
            .zip(Box.of(offset), Integer::sum)
            .peek(GenericsAndHandlersBench::sink);

    Box<@Nullable String> nullableBox =
        Box.of(maybeSeed)
            .map(s -> s == null ? null : s.trim())
            .flatMap(s -> Box.of(s == null ? null : s.toLowerCase(Locale.ROOT)))
            .zip(Box.of(seed), (a, b) -> a == null ? b : a + b);

    String resolved = nullableBox.get();
    int len = resolved == null ? 0 : resolved.length();

    Result<Integer, String> res =
        Result.<String, String>ok(seed)
            .map(String::trim)
            .flatMap(s -> s.isEmpty() ? Result.err("empty") : Result.ok(s.length()))
            .map(n -> n + offset)
            .mapError(e -> "err:" + e);

    Pair<Integer, String> pair =
        Pair.of(seed, maybeSeed)
            .mapFirst(String::length)
            .mapSecond(s -> s == null ? "none" : s.trim())
            .mapFirst(n -> n + len)
            .mapSecond(String::toUpperCase);

    return chain1.get() + res.recover(String::length) + pair.first + pair.second.length();
  }

  public Map<String, List<Box<@Nullable String>>> nestedGenericFactories(
      List<String> keys, @Nullable String optionalVal) {
    Map<String, List<Box<@Nullable String>>> table = new HashMap<>();
    for (String key : keys) {
      List<Box<@Nullable String>> row = new ArrayList<>();
      row.add(Box.of(optionalVal));
      row.add(Box.of(key));
      row.add(Box.<@Nullable String>of(null));
      table.put(key, row);
    }
    return table;
  }

  // 2. var locals with generic and conditional initializers (linear, non-exponential shapes)
  public int varLocalsWithGenericsAndConditionals(
      boolean flagA, boolean flagB, String base, @Nullable String maybeVal) {
    var boxA = Box.of(base).map(String::length).map(n -> n * 2);
    var boxB = Box.of(maybeVal).map(s -> s == null ? "fallback" : s.trim());
    var pair = Pair.of(boxA.get(), boxB.get()).mapFirst(n -> n + 1);
    var items = new ArrayList<@Nullable String>();
    items.add(base);
    items.add(maybeVal);
    items.add(null);

    var chosen = flagA ? base : maybeVal;
    int score = chosen != null ? chosen.length() : 0;

    var boxedChoice = flagB ? Box.<@Nullable String>of(base) : Box.<@Nullable String>of(null);
    var unwrapped = boxedChoice.get();
    if (unwrapped != null) {
      score += unwrapped.length();
    }

    var map = new HashMap<String, List<@Nullable Integer>>();
    var nums = new ArrayList<@Nullable Integer>();
    nums.add(pair.first);
    nums.add(null);
    map.put(pair.second, nums);

    var mapped = mapValues(map, (k, v) -> v.size() + k.length());
    var sum = 0;
    for (var val : mapped.values()) {
      sum += val;
    }
    return score + sum + items.size();
  }

  // 3. Lambdas and method references with generic targets
  public int lambdasAndMethodReferences(
      List<String> nonNulls, List<@Nullable String> withNulls, String prefix) {
    Function<@Nullable String, String> safeTrim = s -> s == null ? "" : s.trim();
    BiFunction<String, @Nullable Integer, String> fmt =
        (s, n) -> n == null ? s : s + "#" + n;
    UnaryOperator<Box<@Nullable String>> normalizeBox =
        b -> b.map(s -> s == null ? null : s.toLowerCase(Locale.ROOT));
    Supplier<List<@Nullable String>> listFactory = ArrayList::new;
    Predicate<@Nullable String> nonNullPred = Objects::nonNull;

    List<Integer> lengths = mapList(nonNulls, String::length);
    List<String> prefixed = mapList(nonNulls, prefix::concat);
    List<Box<String>> boxed = mapList(nonNulls, Box::of);
    List<String> cleaned = mapList(withNulls, safeTrim);
    List<@Nullable String> echoed = mapList(withNulls, GenericsAndHandlersBench::identity);

    List<@Nullable String> copy = listFactory.get();
    for (int i = 0; i < withNulls.size(); i++) {
      String elem = withNulls.get(i);
      if (nonNullPred.test(elem)) {
        copy.add(fmt.apply(Objects.requireNonNull(elem), i));
      }
    }

    Box<@Nullable String> transformed = normalizeBox.apply(Box.of(prefix));
    String inner = transformed.get();
    int total = lengths.size() + prefixed.size() + boxed.size() + cleaned.size() + echoed.size();
    return total + copy.size() + (inner == null ? 0 : inner.length());
  }

  // 4. PolyNull library models (Optional.orElse / orElseGet, Map.computeIfAbsent)
  public int polyNullLibraryModels(
      Optional<String> optA,
      Optional<String> optB,
      @Nullable String fallback,
      Map<String, List<String>> index,
      Map<String, @Nullable String> cache,
      String key,
      boolean produceNull) {
    String a = optA.orElse("default");
    String b = optB.orElseGet(() -> a + ":computed");

    String maybeA = optA.orElse(fallback);
    String maybeB = optB.orElseGet(() -> fallback);
    int total = a.length() + b.length();
    if (maybeA != null) {
      total += maybeA.length();
    }
    if (maybeB != null) {
      total += maybeB.length();
    }

    List<String> bucket = index.computeIfAbsent(key, k -> new ArrayList<>());
    bucket.add(a);
    total += bucket.size();

    String cached = cache.computeIfAbsent(key, k -> produceNull ? null : k.toUpperCase(Locale.ROOT));
    if (cached != null) {
      total += cached.length();
    }
    return total;
  }

  // 5. Stream.filter + map / collect / forEach / takeWhile nullability propagation
  public int streamNullabilityPropagation(
      List<@Nullable String> strings, List<Item> items) {
    List<Integer> lens1 =
        strings.stream().filter(s -> s != null).map(s -> s.length()).collect(Collectors.toList());

    List<String> upper =
        strings.stream()
            .filter(Objects::nonNull)
            .distinct()
            .sorted()
            .map(s -> s.toUpperCase(Locale.ROOT))
            .collect(Collectors.toList());

    List<Integer> prefixLens =
        strings.stream()
            .takeWhile(s -> s != null)
            .map(s -> s.length())
            .collect(Collectors.toList());

    List<Integer> fieldLens =
        items.stream()
            .filter(it -> it.label != null)
            .map(it -> it.label.length())
            .collect(Collectors.toList());

    Map<String, Integer> byId =
        items.stream()
            .filter(it -> it.getLabel() != null)
            .collect(Collectors.toMap(it -> it.id, it -> it.getLabel().length()));

    Map<Integer, List<Item>> grouped =
        items.stream()
            .filter(it -> it.getWeight() != null)
            .collect(Collectors.groupingBy(it -> it.getWeight().intValue()));

    int[] acc = new int[1];
    strings.stream().filter(s -> s != null).forEach(s -> acc[0] += s.length());

    Stream<@Nullable String> direct = Stream.of("a", null, "bb", "ccc");
    int directSum = direct.filter(Objects::nonNull).mapToInt(s -> s.length()).sum();

    return lens1.size()
        + upper.size()
        + prefixLens.size()
        + fieldLens.size()
        + byId.size()
        + grouped.size()
        + acc[0]
        + directSum;
  }

  // 6. @Contract, @EnsuresNonNull, @EnsuresNonNullIf, and Optional.isPresent()
  public int contractsAndOptionalEmptiness(
      @Nullable String a,
      @Nullable String b,
      Optional<String> opt1,
      Optional<Integer> opt2,
      BaseState base,
      ExtendedState ext) {
    int sum = 0;

    if (!isNull(a)) {
      sum += a.length();
    }
    if (isPresent(b)) {
      sum += b.length();
    }
    if (a != null) {
      String norm = trimOrNull(a);
      sum += norm.length();
    }
    String normMaybe = trimOrNull(b);
    if (normMaybe != null) {
      sum += normMaybe.length();
    }
    if (a != null) {
      String first = firstNonNull(a, b);
      sum += first.length();
    }
    if (b != null) {
      checkNotNull(b);
      sum += b.length();
    }

    if (opt1.isPresent()) {
      sum += opt1.get().length();
    }
    if (!opt2.isEmpty()) {
      sum += opt2.get();
    }
    Optional<String> created = Optional.of("constant");
    if (created.isPresent()) {
      sum += created.get().length();
    }
    Optional<String> fromNullable = Optional.ofNullable(a);
    if (fromNullable.isPresent()) {
      sum += fromNullable.get().length();
    }

    base.ensurePrimary();
    sum += base.primary.length();

    base.ensureInitialized();
    sum += base.primary.length() + base.entries.size();

    if (base.hasPrimary()) {
      sum += base.primary.length();
    }
    if (base.isReady()) {
      sum += base.primary.length() + base.entries.size();
    }
    if (base.hasMetadata()) {
      sum += base.metadata.size();
    }

    ext.ensureInitialized();
    sum += ext.primary.length() + ext.entries.size();
    if (ext.isReady()) {
      sum += ext.entries.size();
    }
    return sum;
  }

  // 7. Bounded wildcards and intersection types
  static <T extends Comparable<T> & CharSequence> T maxCharSeq(T a, T b) {
    return a.compareTo(b) >= 0 ? a : b;
  }

  static <T extends CharSequence & Serializable> List<T> filterNonEmpty(
      List<? extends @Nullable T> input) {
    List<T> result = new ArrayList<>();
    for (T item : input) {
      if (item != null && item.length() > 0) {
        result.add(item);
      }
    }
    return result;
  }

  static <T extends @Nullable Object> T firstOrFallback(List<? extends T> list, T fallback) {
    return list.isEmpty() ? fallback : list.get(0);
  }

  static <T> void copyNonNull(List<? extends @Nullable T> src, List<? super T> dst) {
    for (T item : src) {
      if (item != null) {
        dst.add(item);
      }
    }
  }

  static int sumNestedWildcards(
      Map<String, ? extends List<? extends @Nullable Number>> grouped,
      Consumer<? super @Nullable String> sink) {
    int total = 0;
    for (Map.Entry<String, ? extends List<? extends @Nullable Number>> entry : grouped.entrySet()) {
      sink.accept(entry.getKey());
      for (Number n : entry.getValue()) {
        if (n != null) {
          total += n.intValue();
        }
      }
    }
    sink.accept(null);
    return total;
  }

  public int wildcardsAndIntersections(
      List<@Nullable String> nullableStrings,
      List<String> strings,
      Map<String, List<@Nullable Integer>> numbersByKey) {
    String max = maxCharSeq("alpha", "beta");
    List<String> nonEmpty = filterNonEmpty(nullableStrings);
    String firstNonNull = firstOrFallback(strings, "fallback");
    String firstMaybe = firstOrFallback(nullableStrings, null);

    List<CharSequence> dest = new ArrayList<>();
    copyNonNull(nullableStrings, dest);

    List<@Nullable Object> consumed = new ArrayList<>();
    int nestedSum = sumNestedWildcards(numbersByKey, consumed::add);

    List<String> sorted = new ArrayList<>(nonEmpty);
    sorted.sort(Comparator.comparingInt(String::length));

    return max.length()
        + firstNonNull.length()
        + (firstMaybe == null ? 0 : firstMaybe.length())
        + dest.size()
        + consumed.size()
        + nestedSum
        + sorted.size();
  }

  // 8. Combined end-to-end workflow exercising all features together
  public int combinedWorkflow(
      List<Item> items,
      Map<String, List<String>> groupedLabels,
      Optional<String> defaultPrefix,
      ExtendedState state,
      boolean includeNullFallback) {
    state.ensureInitialized();
    var prefix = defaultPrefix.orElseGet(() -> state.primary);

    var validLabels =
        items.stream()
            .filter(it -> it.getLabel() != null)
            .map(it -> prefix + ":" + it.getLabel().trim())
            .collect(Collectors.toList());

    var byKey = new HashMap<String, Box<@Nullable String>>();
    for (var label : validLabels) {
      var bucket = groupedLabels.computeIfAbsent(label, k -> new ArrayList<>());
      bucket.add(label);
      var boxed =
          Box.of(label)
              .map(s -> s.toLowerCase(Locale.ROOT))
              .zip(Box.of(includeNullFallback ? null : prefix), (a, b) -> b == null ? null : a + b);
      byKey.put(label, boxed);
    }

    Set<String> keys = byKey.keySet();
    List<@Nullable String> extracted =
        mapList(new ArrayList<>(keys), k -> Objects.requireNonNull(byKey.get(k)).get());
    List<String> filtered = filterNonEmpty(extracted);
    return filtered.size() + validLabels.size() + state.entries.size();
  }
}
