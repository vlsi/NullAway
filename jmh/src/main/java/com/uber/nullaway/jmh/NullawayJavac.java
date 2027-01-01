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

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.tools.DiagnosticListener;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.jspecify.annotations.Nullable;

/**
 * Code to run Javac (optionally with NullAway enabled), designed to aid benchmarking. Construction
 * of {@code NullawayJavac} objects performs one-time operations whose cost we do not care to
 * benchmark, so that {@link #compile()} can be run repeatedly to measure performance in the steady
 * state.
 */
public class NullawayJavac {

  /** Severity level configured for the NullAway Error Prone checker. */
  public enum NullAwaySeverity {
    ERROR,
    WARN
  }

  private static final DiagnosticListener<JavaFileObject> NOOP_DIAGNOSTIC_LISTENER =
      diagnostic -> {
        // do nothing
      };

  // state required to run javac via the standard APIs
  private final List<JavaFileObject> compilationUnits;
  private final JavaCompiler compiler;
  private final @Nullable DiagnosticListener<JavaFileObject> diagnosticListener;
  private final JavaFileManager fileManager;
  private final List<String> options;

  /**
   * Sets up compilation for a simple single source file, for testing / sanity checking purposes.
   * Running {@link #compile()} on the resulting object will return {@code false}, as the sample
   * input source has NullAway errors.
   *
   * @return configured {@code NullawayJavac} instance
   * @throws IOException if setup fails
   */
  public static NullawayJavac createSimpleTest() throws IOException {
    return createSimpleTest(true, NullAwaySeverity.ERROR);
  }

  /**
   * Sets up compilation for a simple single source file with configurable NullAway enablement.
   *
   * @param nullAwayEnabled whether to enable NullAway during compilation
   * @return configured {@code NullawayJavac} instance
   * @throws IOException if setup fails
   */
  public static NullawayJavac createSimpleTest(boolean nullAwayEnabled) throws IOException {
    return createSimpleTest(nullAwayEnabled, NullAwaySeverity.ERROR);
  }

  /**
   * Sets up compilation for a simple single source file with configurable NullAway enablement and
   * severity.
   *
   * @param nullAwayEnabled whether to enable NullAway during compilation
   * @param severity severity level to pass to {@code -Xep:NullAway:<severity>}
   * @return configured {@code NullawayJavac} instance
   * @throws IOException if setup fails
   */
  public static NullawayJavac createSimpleTest(boolean nullAwayEnabled, NullAwaySeverity severity)
      throws IOException {
    return createSimpleTest(nullAwayEnabled, severity, NOOP_DIAGNOSTIC_LISTENER);
  }

  /**
   * Package-private overload of {@link #createSimpleTest(boolean, NullAwaySeverity)} that accepts a
   * custom {@link DiagnosticListener} for verifying reported diagnostics in unit tests.
   */
  static NullawayJavac createSimpleTest(
      boolean nullAwayEnabled,
      NullAwaySeverity severity,
      @Nullable DiagnosticListener<JavaFileObject> diagnosticListener)
      throws IOException {
    String testClass =
        "package com.uber;\n"
            + "import java.util.*;\n"
            + "class Test {   \n"
            + "  public static void main(String args[]) {\n"
            + "    Set<Short> s = null;\n"
            + "    for (short i = 0; i < 100; i++) {\n"
            + "      s.add(i);\n"
            + "      s.remove(i - 1);\n"
            + "    }\n"
            + "    System.out.println(s.size());"
            + "  }\n"
            + "}\n";
    return new NullawayJavac(
        Collections.singletonList(new JavaSourceFromString("Test", testClass)),
        "com.uber",
        null,
        Collections.emptyList(),
        "",
        nullAwayEnabled,
        severity,
        diagnosticListener);
  }

  /**
   * Creates a NullawayJavac object to compile a set of source files with NullAway enabled at {@link
   * NullAwaySeverity#ERROR}.
   *
   * @param sourceFileNames absolute paths to the source files to be compiled
   * @param annotatedPackages argument to pass for "-XepOpt:NullAway:AnnotatedPackages" option
   * @param classpath classpath for the benchmark
   * @param extraErrorProneArgs extra arguments to pass to Error Prone
   * @param extraProcessorPath additional elements to concatenate to the processor path
   * @return configured {@code NullawayJavac} instance
   * @throws IOException if any source file cannot be read
   */
  public static NullawayJavac create(
      List<String> sourceFileNames,
      String annotatedPackages,
      String classpath,
      List<String> extraErrorProneArgs,
      String extraProcessorPath)
      throws IOException {
    return create(
        sourceFileNames,
        annotatedPackages,
        classpath,
        extraErrorProneArgs,
        extraProcessorPath,
        true,
        NullAwaySeverity.ERROR);
  }

  /**
   * Creates a NullawayJavac object to compile a set of source files with configurable NullAway
   * enablement.
   *
   * @param sourceFileNames absolute paths to the source files to be compiled
   * @param annotatedPackages argument to pass for "-XepOpt:NullAway:AnnotatedPackages" option
   * @param classpath classpath for the benchmark
   * @param extraErrorProneArgs extra arguments to pass to Error Prone
   * @param extraProcessorPath additional elements to concatenate to the processor path
   * @param nullAwayEnabled whether to enable NullAway (when {@code false}, runs javac with Error
   *     Prone loaded and NullAway explicitly disabled via {@code -Xep:NullAway:OFF})
   * @return configured {@code NullawayJavac} instance
   * @throws IOException if any source file cannot be read
   */
  public static NullawayJavac create(
      List<String> sourceFileNames,
      String annotatedPackages,
      String classpath,
      List<String> extraErrorProneArgs,
      String extraProcessorPath,
      boolean nullAwayEnabled)
      throws IOException {
    return create(
        sourceFileNames,
        annotatedPackages,
        classpath,
        extraErrorProneArgs,
        extraProcessorPath,
        nullAwayEnabled,
        NullAwaySeverity.ERROR);
  }

  /**
   * Creates a NullawayJavac object to compile a set of source files with configurable NullAway
   * enablement and severity.
   *
   * @param sourceFileNames absolute paths to the source files to be compiled
   * @param annotatedPackages argument to pass for "-XepOpt:NullAway:AnnotatedPackages" option
   * @param classpath classpath for the benchmark
   * @param extraErrorProneArgs extra arguments to pass to Error Prone
   * @param extraProcessorPath additional elements to concatenate to the processor path
   * @param nullAwayEnabled whether to enable NullAway (when {@code false}, runs javac with Error
   *     Prone loaded and NullAway explicitly disabled via {@code -Xep:NullAway:OFF})
   * @param severity severity level to pass to {@code -Xep:NullAway:<severity>}
   * @return configured {@code NullawayJavac} instance
   * @throws IOException if any source file cannot be read
   */
  public static NullawayJavac create(
      List<String> sourceFileNames,
      String annotatedPackages,
      String classpath,
      List<String> extraErrorProneArgs,
      String extraProcessorPath,
      boolean nullAwayEnabled,
      NullAwaySeverity severity)
      throws IOException {
    List<JavaFileObject> compilationUnits = new ArrayList<>();
    for (String sourceFileName : sourceFileNames) {
      // we read every source file into memory in the prepare phase, to avoid some I/O during
      // compilations
      String content = readFile(sourceFileName);
      String classname =
          sourceFileName.substring(
              sourceFileName.lastIndexOf(File.separatorChar) + 1, sourceFileName.indexOf(".java"));
      compilationUnits.add(new JavaSourceFromString(classname, content));
    }

    return new NullawayJavac(
        compilationUnits,
        annotatedPackages,
        classpath,
        extraErrorProneArgs,
        extraProcessorPath,
        nullAwayEnabled,
        severity,
        NOOP_DIAGNOSTIC_LISTENER);
  }

  /**
   * Create a NullawayJavac object to compile a single source file given as a String. This only
   * supports cases where no additional classpath, Error Prone arguments, or processor path
   * arguments need to be specified.
   *
   * @param className name of the class to compile
   * @param source source code of the class to compile
   * @param annotatedPackages argument to pass for "-XepOpt:NullAway:AnnotatedPackages" option
   * @return configured {@code NullawayJavac} instance
   * @throws IOException if setup fails
   */
  public static NullawayJavac createFromSourceString(
      String className, String source, String annotatedPackages) throws IOException {
    return createFromSourceString(
        className, source, annotatedPackages, true, NullAwaySeverity.ERROR);
  }

  /**
   * Create a NullawayJavac object to compile a single source file given as a String with
   * configurable NullAway enablement.
   *
   * @param className name of the class to compile
   * @param source source code of the class to compile
   * @param annotatedPackages argument to pass for "-XepOpt:NullAway:AnnotatedPackages" option
   * @param nullAwayEnabled whether to enable NullAway (when {@code false}, runs javac with Error
   *     Prone loaded and NullAway explicitly disabled via {@code -Xep:NullAway:OFF})
   * @return configured {@code NullawayJavac} instance
   * @throws IOException if setup fails
   */
  public static NullawayJavac createFromSourceString(
      String className, String source, String annotatedPackages, boolean nullAwayEnabled)
      throws IOException {
    return createFromSourceString(
        className, source, annotatedPackages, nullAwayEnabled, NullAwaySeverity.ERROR);
  }

  /**
   * Create a NullawayJavac object to compile a single source file given as a String with
   * configurable NullAway enablement and severity.
   *
   * @param className name of the class to compile
   * @param source source code of the class to compile
   * @param annotatedPackages argument to pass for "-XepOpt:NullAway:AnnotatedPackages" option
   * @param nullAwayEnabled whether to enable NullAway (when {@code false}, runs javac with Error
   *     Prone loaded and NullAway explicitly disabled via {@code -Xep:NullAway:OFF})
   * @param severity severity level to pass to {@code -Xep:NullAway:<severity>}
   * @return configured {@code NullawayJavac} instance
   * @throws IOException if setup fails
   */
  public static NullawayJavac createFromSourceString(
      String className,
      String source,
      String annotatedPackages,
      boolean nullAwayEnabled,
      NullAwaySeverity severity)
      throws IOException {
    return createFromSourceString(
        className, source, annotatedPackages, Collections.emptyList(), nullAwayEnabled, severity);
  }

  /**
   * Create a NullawayJavac object to compile a single source file given as a String with extra
   * Error Prone arguments, configurable NullAway enablement, and severity.
   *
   * @param className name of the class to compile
   * @param source source code of the class to compile
   * @param annotatedPackages argument to pass for "-XepOpt:NullAway:AnnotatedPackages" option
   * @param extraErrorProneArgs extra arguments to pass to Error Prone
   * @param nullAwayEnabled whether to enable NullAway (when {@code false}, runs javac with Error
   *     Prone loaded and NullAway explicitly disabled via {@code -Xep:NullAway:OFF})
   * @param severity severity level to pass to {@code -Xep:NullAway:<severity>}
   * @return configured {@code NullawayJavac} instance
   * @throws IOException if setup fails
   */
  public static NullawayJavac createFromSourceString(
      String className,
      String source,
      String annotatedPackages,
      List<String> extraErrorProneArgs,
      boolean nullAwayEnabled,
      NullAwaySeverity severity)
      throws IOException {
    return createFromSourceString(
        className,
        source,
        annotatedPackages,
        extraErrorProneArgs,
        nullAwayEnabled,
        severity,
        NOOP_DIAGNOSTIC_LISTENER);
  }

  /**
   * Package-private overload of {@link #createFromSourceString(String, String, String, List,
   * boolean, NullAwaySeverity)} that accepts a custom {@link DiagnosticListener} for verifying
   * reported diagnostics in unit tests.
   */
  static NullawayJavac createFromSourceString(
      String className,
      String source,
      String annotatedPackages,
      List<String> extraErrorProneArgs,
      boolean nullAwayEnabled,
      NullAwaySeverity severity,
      @Nullable DiagnosticListener<JavaFileObject> diagnosticListener)
      throws IOException {
    return new NullawayJavac(
        Collections.singletonList(new JavaSourceFromString(className, source)),
        annotatedPackages,
        null,
        extraErrorProneArgs,
        "",
        nullAwayEnabled,
        severity,
        diagnosticListener);
  }

  /**
   * Reads a classpath resource file as UTF-8 text.
   *
   * @param owner class whose {@link ClassLoader} loads the resource
   * @param resourceName resource path relative to the classpath root
   * @return full text of the resource
   */
  static String readResource(Class<?> owner, String resourceName) {
    ClassLoader classLoader = owner.getClassLoader();
    try (InputStream inputStream = classLoader.getResourceAsStream(resourceName)) {
      if (inputStream == null) {
        throw new IllegalStateException("Resource not found: " + resourceName);
      }
      StringBuilder result = new StringBuilder();
      try (BufferedReader br =
          new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
        String line;
        while ((line = br.readLine()) != null) {
          result.append(line).append("\n");
        }
      }
      return result.toString();
    } catch (IOException e) { // diff-coverage: ignore -- resource I/O unreachable
      throw new RuntimeException(e); // diff-coverage: ignore -- resource I/O unreachable
    }
  }

  /**
   * Configures compilation with javac and optionally NullAway.
   *
   * <p>To pass NullAway in the {@code -processorpath} argument to the spawned javac and ensure it
   * gets JIT-compiled during benchmarking, we make this project depend on NullAway and Error Prone
   * Core, and then pass our own classpath as the processorpath. Note that this makes (dependencies
   * of) NullAway and Error Prone visible on the <emph>classpath</emph> for the spawned javac
   * instance as well. Note that this could lead to problems for benchmarks that depend on a
   * conflicting version of a library that NullAway depends on.
   *
   * <p>Compiled output is discarded in memory via {@link DiscardingClassOutputFileManager}, and
   * javac is configured to stop after {@code FLOW} (after Error Prone / NullAway analysis runs),
   * avoiding disk I/O and bytecode generation overhead during benchmarks.
   *
   * @param compilationUnits input sources to be compiled
   * @param annotatedPackages argument to pass for "-XepOpt:NullAway:AnnotatedPackages" option
   * @param classpath classpath for the program to be compiled
   * @param extraErrorProneArgs additional arguments to pass to Error Prone
   * @param extraProcessorPath additional elements to concatenate to the processor path
   * @param nullAwayEnabled whether to enable NullAway (when {@code false}, Error Prone stays loaded
   *     with NullAway explicitly disabled via {@code -Xep:NullAway:OFF})
   * @param severity severity level for NullAway diagnostics
   * @param diagnosticListener listener to receive compiler diagnostics
   */
  private NullawayJavac(
      List<JavaFileObject> compilationUnits,
      String annotatedPackages,
      @Nullable String classpath,
      List<String> extraErrorProneArgs,
      String extraProcessorPath,
      boolean nullAwayEnabled,
      NullAwaySeverity severity,
      @Nullable DiagnosticListener<JavaFileObject> diagnosticListener) {
    this.compilationUnits = compilationUnits;
    this.compiler = ToolProvider.getSystemJavaCompiler();
    this.diagnosticListener = diagnosticListener;
    StandardJavaFileManager standardFileManager =
        compiler.getStandardFileManager(diagnosticListener, null, null);
    this.fileManager = new DiscardingClassOutputFileManager(standardFileManager);
    this.options = new ArrayList<>();
    if (classpath != null) {
      options.addAll(List.of("-classpath", classpath));
    }
    String processorPath =
        extraProcessorPath.isEmpty()
            ? System.getProperty("java.class.path")
            : System.getProperty("java.class.path") + File.pathSeparator + extraProcessorPath;
    // Always load Error Prone so nullAwayEnabled=false measures javac + Error Prone
    // (NullAway OFF) and T_total - T_baseline isolates NullAway-only overhead.
    // Error Prone arguments must be passed space separated with -Xplugin:ErrorProne.
    List<String> errorProneArgs = new ArrayList<>();
    errorProneArgs.add("-Xplugin:ErrorProne");
    errorProneArgs.add("-XepDisableAllChecks");
    if (nullAwayEnabled) {
      errorProneArgs.add("-Xep:NullAway:" + severity.name());
      if (!annotatedPackages.isEmpty()) {
        errorProneArgs.add("-XepOpt:NullAway:AnnotatedPackages=" + annotatedPackages);
      }
      errorProneArgs.addAll(extraErrorProneArgs);
    } else {
      errorProneArgs.add("-Xep:NullAway:OFF");
    }
    options.addAll(List.of("-processorpath", processorPath, String.join(" ", errorProneArgs)));
    options.addAll(
        List.of(
            "-XDcompilePolicy=simple",
            "--should-stop=ifError=FLOW",
            "--should-stop=ifNoError=FLOW"));
    // add these options since we have at least one benchmark that only compiles with access to
    // javac-internal APIs
    options.addAll(
        List.of(
            "--add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.source.tree=ALL-UNNAMED"));
    // for JSpecify mode (benign outside JSpecify mode)
    options.add("-XDaddTypeAnnotationsToSymbol=true");
  }

  /**
   * Runs the compilation.
   *
   * @return true if the input files compile without error; false otherwise
   */
  public boolean compile() {
    JavaCompiler.CompilationTask task =
        compiler.getTask(null, fileManager, diagnosticListener, options, null, compilationUnits);
    return task.call();
  }

  private static String readFile(String path) throws IOException {
    byte[] encoded = Files.readAllBytes(Paths.get(path));
    return new String(encoded, StandardCharsets.UTF_8);
  }

  /**
   * {@link ForwardingJavaFileManager} that discards all emitted compiler output in memory so
   * benchmark iterations do not perform disk {@code .class} file I/O.
   */
  static final class DiscardingClassOutputFileManager
      extends ForwardingJavaFileManager<StandardJavaFileManager> {

    DiscardingClassOutputFileManager(StandardJavaFileManager fileManager) {
      super(fileManager);
    }

    @Override
    public JavaFileObject getJavaFileForOutput(
        Location location, String className, JavaFileObject.Kind kind, FileObject sibling) {
      return new DiscardingJavaFileObject(className, kind);
    }

    @Override
    public FileObject getFileForOutput(
        Location location, String packageName, String relativeName, FileObject sibling) {
      String name = packageName.isEmpty() ? relativeName : packageName + "/" + relativeName;
      return new DiscardingJavaFileObject(name, JavaFileObject.Kind.OTHER);
    }
  }

  /** In-memory output {@link JavaFileObject} that discards all written bytes and characters. */
  private static final class DiscardingJavaFileObject extends SimpleJavaFileObject {

    DiscardingJavaFileObject(String name, Kind kind) {
      super(URI.create("mem:///" + name.replace('.', '/') + kind.extension), kind);
    }

    @Override
    public OutputStream openOutputStream() {
      return OutputStream.nullOutputStream();
    }

    @Override
    public Writer openWriter() {
      return Writer.nullWriter();
    }
  }

  /**
   * This class allows code to be generated directly from a String, instead of having to be on disk.
   *
   * <p>Based on code in Apache Pig; see <a
   * href="https://github.com/apache/pig/blob/59ec4a326079c9f937a052194405415b1e3a2b06/src/org/apache/pig/impl/util/JavaCompilerHelper.java#L42-L58">here</a>.
   */
  private static class JavaSourceFromString extends SimpleJavaFileObject {
    final String code;

    JavaSourceFromString(String name, String code) {
      super(URI.create("string:///" + name.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
      this.code = code;
    }

    @Override
    public CharSequence getCharContent(boolean ignoreEncodingErrors) {
      return code;
    }
  }
}
