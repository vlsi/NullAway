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

import com.google.common.collect.ImmutableList;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Compiles a curated subset of Spring Framework's {@code spring-core} (7.1.0) in JSpecify mode,
 * exercising heavy generics ({@code ResolvableType}, {@code MergedAnnotation}, {@code
 * ConcurrentReferenceHashMap}), lambdas, method references, {@code @Contract} annotations, and
 * {@code @NullMarked} packages.
 */
public class SpringCoreCompiler extends AbstractBenchmarkCompiler {

  /**
   * Curated 59-file subset of {@code spring-core} 7.1.0 (excluding vendored ASM/CGLIB/JavaPoet
   * sources) covering type resolution, annotation merging, AOT hints, conversion, retry, I/O, and
   * core utilities.
   */
  private static final ImmutableList<String> SOURCE_FILE_NAMES =
      ImmutableList.of(
          "org/springframework/aot/hint/package-info.java",
          "org/springframework/aot/hint/ReflectionHints.java",
          "org/springframework/aot/hint/TypeHint.java",
          "org/springframework/aot/hint/annotation/package-info.java",
          "org/springframework/aot/hint/annotation/ReflectiveRuntimeHintsRegistrar.java",
          "org/springframework/aot/hint/predicate/package-info.java",
          "org/springframework/aot/hint/predicate/ReflectionHintsPredicates.java",
          "org/springframework/aot/nativex/package-info.java",
          "org/springframework/aot/nativex/ReflectionHintsAttributes.java",
          "org/springframework/core/package-info.java",
          "org/springframework/core/BridgeMethodResolver.java",
          "org/springframework/core/CollectionFactory.java",
          "org/springframework/core/GenericTypeResolver.java",
          "org/springframework/core/OrderComparator.java",
          "org/springframework/core/ResolvableType.java",
          "org/springframework/core/annotation/package-info.java",
          "org/springframework/core/annotation/AnnotatedElementUtils.java",
          "org/springframework/core/annotation/AnnotatedMethod.java",
          "org/springframework/core/annotation/AnnotationTypeMappings.java",
          "org/springframework/core/annotation/AnnotationsScanner.java",
          "org/springframework/core/annotation/MergedAnnotation.java",
          "org/springframework/core/annotation/MergedAnnotationCollectors.java",
          "org/springframework/core/annotation/MergedAnnotationPredicates.java",
          "org/springframework/core/annotation/MergedAnnotations.java",
          "org/springframework/core/annotation/MergedAnnotationsCollection.java",
          "org/springframework/core/annotation/TypeMappedAnnotations.java",
          "org/springframework/core/convert/package-info.java",
          "org/springframework/core/convert/Property.java",
          "org/springframework/core/convert/TypeDescriptor.java",
          "org/springframework/core/env/package-info.java",
          "org/springframework/core/env/AbstractEnvironment.java",
          "org/springframework/core/env/AbstractPropertyResolver.java",
          "org/springframework/core/env/ProfilesParser.java",
          "org/springframework/core/io/package-info.java",
          "org/springframework/core/io/ClassPathResource.java",
          "org/springframework/core/io/DefaultResourceLoader.java",
          "org/springframework/core/io/buffer/package-info.java",
          "org/springframework/core/io/buffer/DataBuffers.java",
          "org/springframework/core/io/support/package-info.java",
          "org/springframework/core/io/support/EncodedResource.java",
          "org/springframework/core/log/package-info.java",
          "org/springframework/core/log/CompositeLog.java",
          "org/springframework/core/log/LogMessage.java",
          "org/springframework/core/retry/package-info.java",
          "org/springframework/core/retry/RetryPolicy.java",
          "org/springframework/core/retry/RetryTemplate.java",
          "org/springframework/core/type/package-info.java",
          "org/springframework/core/type/AnnotatedTypeMetadata.java",
          "org/springframework/core/type/AnnotationMetadata.java",
          "org/springframework/util/package-info.java",
          "org/springframework/util/Assert.java",
          "org/springframework/util/ConcurrentLruCache.java",
          "org/springframework/util/MethodInvoker.java",
          "org/springframework/util/MimeType.java",
          "org/springframework/util/MimeTypeUtils.java",
          "org/springframework/util/PatternMatchUtils.java",
          "org/springframework/util/PlaceholderParser.java",
          "org/springframework/util/ReflectionUtils.java",
          "org/springframework/util/StringUtils.java");

  public SpringCoreCompiler() throws IOException {
    super();
  }

  /**
   * Creates a Spring Core benchmark compiler with configurable NullAway enablement.
   *
   * @param nullAwayEnabled whether to enable NullAway during compilation (when {@code false}, runs
   *     javac with Error Prone loaded and {@code -Xep:NullAway:OFF})
   * @throws IOException if benchmark source files cannot be loaded
   */
  public SpringCoreCompiler(boolean nullAwayEnabled) throws IOException {
    super(nullAwayEnabled);
  }

  @Override
  protected String getSourceDirectory() {
    return System.getProperty("nullaway.springCore.sources");
  }

  @Override
  protected List<String> getSourceFileNames() throws IOException {
    String sourceDir = getSourceDirectory();
    return SOURCE_FILE_NAMES.stream()
        .map(s -> sourceDir + File.separator + s.replace("/", File.separator))
        .collect(Collectors.toList());
  }

  @Override
  protected String getAnnotatedPackages() {
    return "";
  }

  @Override
  protected String getClasspath() {
    return System.getProperty("nullaway.springCore.classpath");
  }

  @Override
  protected List<String> getExtraErrorProneArgs() {
    return List.of(
        "-XepOpt:NullAway:JSpecifyMode=true",
        "-XepOpt:NullAway:JSpecifyExperimental=true",
        "-XepOpt:NullAway:OnlyNullMarked=true",
        "-XepOpt:NullAway:CustomContractAnnotations=org.springframework.lang.Contract");
  }
}
