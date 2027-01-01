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

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.errorprone.BugCheckerInfo;
import com.google.errorprone.ErrorProneJavaCompiler;
import com.google.errorprone.FileObjects;
import com.google.errorprone.bugpatterns.BugChecker;
import com.google.errorprone.scanner.ScannerSupplier;
import com.uber.nullaway.NullAway;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.jspecify.annotations.Nullable;

/**
 * Compiles sources in this JVM, with or without one Error Prone checker, NullAway unless a test
 * substitutes another.
 *
 * <p>Every compilation uses the classpath this JVM runs with, so a source may reference anything
 * the NullAway tests can: the annotation jars, {@code test-java-lib}, and the like. Instances are
 * not thread-safe, since they share one file manager.
 */
final class Compiler {

  /** Why a NullAway run ended the way it did. */
  enum Status {
    /** The sources compiled and NullAway finished; its warnings are in {@link Outcome}. */
    OK,
    /** javac rejected the sources before NullAway ran, so the run says nothing about NullAway. */
    INVALID,
    /** NullAway threw an exception on sources javac accepted. */
    CRASH,
  }

  /**
   * One NullAway warning.
   *
   * @param path the {@link Source#path()} of the unit the warning is in
   * @param line the 1-based line javac reported
   * @param message the first line of the message, which starts with the checker's name in brackets,
   *     such as {@code [NullAway]}
   */
  record Warning(String path, long line, String message) {}

  /**
   * The result of one NullAway run.
   *
   * @param status how the run ended
   * @param warnings NullAway's warnings, in the order javac reported them; empty unless {@code
   *     status} is {@link Status#OK}
   * @param detail the first javac error for {@link Status#INVALID}, the stack trace for {@link
   *     Status#CRASH}, and empty for {@link Status#OK}
   */
  record Outcome(Status status, ImmutableList<Warning> warnings, String detail) {}

  private static final String CLASSPATH = System.getProperty("java.class.path");

  /** First line of a printed Java throwable inside javac's abnormal-exit output. */
  private static final Pattern EXCEPTION_LINE =
      Pattern.compile("^[a-zA-Z_][\\w.$]*(?:Error|Exception|Throwable)(?::.*|$)");

  private final JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
  private final StandardJavaFileManager fileManager =
      javac.getStandardFileManager(null, Locale.ROOT, UTF_8);
  private final DiscardingJavaFileManager discardingFileManager =
      new DiscardingJavaFileManager(fileManager);
  private final Class<? extends BugChecker> checker;
  private final String checkerName;

  /** Creates a compiler that runs NullAway. */
  Compiler() {
    this(NullAway.class);
  }

  /** Creates a compiler that runs {@code checker} in place of NullAway. */
  Compiler(Class<? extends BugChecker> checker) {
    this.checker = checker;
    this.checkerName = BugCheckerInfo.create(checker).canonicalName();
  }

  /** Returns a fresh compiler with the same checker and an independent file manager. */
  Compiler freshCopy() {
    return new Compiler(checker);
  }

  /**
   * Runs NullAway over {@code sources} with {@code nullAwayOptions} added to the javac arguments,
   * without writing {@code .class} files to disk.
   *
   * <p>NullAway runs at warning severity, so its reports never make javac fail, and an error javac
   * reports means the sources are invalid. Error Prone reports a checker's exception as an error
   * with the code {@code error.prone.crash} and then rethrows it; javac itself catches {@link
   * StackOverflowError} and other internal {@link Error}s, writes them to the task's output writer,
   * and returns {@code false} from {@code call()} without emitting an error diagnostic. Any of
   * those signals classifies the run as a {@link Status#CRASH}.
   *
   * @param extraClasspath a directory of class files to compile against, or null for none
   */
  Outcome runNullAway(
      List<Source> sources, List<String> nullAwayOptions, @Nullable Path extraClasspath) {
    List<String> args = new ArrayList<>(inMemoryArgs(extraClasspath));
    args.addAll(
        List.of(
            "-XDcompilePolicy=simple",
            "--should-stop=ifNoError=FLOW",
            "--should-stop=ifError=FLOW",
            "-XDaddTypeAnnotationsToSymbol=true",
            "-Xep:" + checkerName + ":WARN"));
    args.addAll(nullAwayOptions);
    DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
    StringWriter compilerOut = new StringWriter();
    // Only call() runs the checker: an exception from getTask, such as a rejected option, is
    // a defect of this harness and propagates.
    JavaCompiler.CompilationTask task =
        new ErrorProneJavaCompiler(ScannerSupplier.fromBugCheckerClasses(checker))
            .getTask(
                compilerOut, discardingFileManager, collector, args, null, fileObjects(sources));
    Throwable thrown = null;
    Boolean succeeded = null;
    try {
      succeeded = task.call();
    } catch (RuntimeException | LinkageError | StackOverflowError | OutOfMemoryError e) {
      thrown = e;
    }
    return classify(
        sources,
        collector.getDiagnostics(),
        thrown,
        Boolean.TRUE.equals(succeeded),
        compilerOut.toString(),
        "[" + checkerName + "]");
  }

  /**
   * Compiles {@code sources} with plain javac into {@code outDir}, keeping parameter names so that
   * NullAway messages about the compiled methods name the same parameters as the source would.
   *
   * @return whether javac accepted the sources
   */
  boolean compileWithoutNullAway(List<Source> sources, Path outDir) {
    return javac
        .getTask(
            null,
            fileManager,
            diagnostic -> {},
            commonArgs(outDir, null),
            null,
            fileObjects(sources))
        .call();
  }

  /**
   * Compiles {@code sources} with plain javac up to {@code FLOW} without writing {@code .class}
   * files to disk, matching the javac phases {@link #runNullAway} runs.
   *
   * @return whether javac accepted the sources
   */
  boolean compileWithoutNullAwayInMemory(List<Source> sources) {
    List<String> args = new ArrayList<>(inMemoryArgs(null));
    args.addAll(
        List.of(
            "-XDcompilePolicy=simple",
            "--should-stop=ifNoError=FLOW",
            "--should-stop=ifError=FLOW",
            "-XDaddTypeAnnotationsToSymbol=true"));
    return javac
        .getTask(
            Writer.nullWriter(),
            discardingFileManager,
            diagnostic -> {},
            args,
            null,
            fileObjects(sources))
        .call();
  }

  private static ImmutableList<String> commonArgs(Path out, @Nullable Path extraClasspath) {
    return ImmutableList.<String>builder()
        .add("-d", out.toString())
        .addAll(inMemoryArgs(extraClasspath))
        .build();
  }

  private static ImmutableList<String> inMemoryArgs(@Nullable Path extraClasspath) {
    String classpath =
        extraClasspath == null ? CLASSPATH : extraClasspath + File.pathSeparator + CLASSPATH;
    return ImmutableList.of(
        "-classpath",
        classpath,
        "-proc:none",
        "-parameters",
        // javac reports 100 warnings by default and drops the rest without a sign.
        "-Xmaxwarns",
        "1000000",
        "-encoding",
        "UTF-8");
  }

  private static ImmutableList<JavaFileObject> fileObjects(List<Source> sources) {
    return sources.stream()
        .map(s -> FileObjects.forSourceLines(s.path(), s.text()))
        .collect(ImmutableList.toImmutableList());
  }

  private static Outcome classify(
      List<Source> sources,
      List<Diagnostic<? extends JavaFileObject>> diagnostics,
      @Nullable Throwable thrown,
      boolean succeeded,
      String compilerOut,
      String warningPrefix) {
    for (Diagnostic<? extends JavaFileObject> d : diagnostics) {
      if (d.getCode() != null && d.getCode().contains("error.prone.crash")) {
        return new Outcome(Status.CRASH, ImmutableList.of(), d.getMessage(Locale.ROOT));
      }
    }
    if (thrown != null) {
      return new Outcome(
          Status.CRASH, ImmutableList.of(), Throwables.getStackTraceAsString(thrown));
    }
    ImmutableList.Builder<Warning> warnings = ImmutableList.builder();
    for (Diagnostic<? extends JavaFileObject> d : diagnostics) {
      String message = d.getMessage(Locale.ROOT);
      if (d.getKind() == Diagnostic.Kind.ERROR) {
        return new Outcome(Status.INVALID, ImmutableList.of(), message);
      }
      if (message.startsWith(warningPrefix) && d.getSource() != null) {
        warnings.add(
            new Warning(
                pathOf(sources, d.getSource()),
                d.getLineNumber(),
                message.lines().findFirst().get()));
      }
    }
    if (!succeeded) {
      String detail = stripJavacCrashBanner(compilerOut);
      if (detail.isBlank()) {
        detail = "javac compilation failed without error diagnostics";
      }
      return new Outcome(Status.CRASH, ImmutableList.of(), detail);
    }
    return new Outcome(Status.OK, warnings.build(), "");
  }

  /**
   * Strips javac's bug-report banner before a printed exception trace so {@link CrashSignature}
   * sees the exception class as the first line.
   */
  static String stripJavacCrashBanner(String compilerOut) {
    List<String> lines = compilerOut.lines().toList();
    for (int i = 0; i < lines.size(); i++) {
      if (EXCEPTION_LINE.matcher(lines.get(i).strip()).matches()) {
        return String.join("\n", lines.subList(i, lines.size()));
      }
    }
    return compilerOut.strip();
  }

  /** Returns the path of the unit in {@code sources} that {@code file} was created from. */
  private static String pathOf(List<Source> sources, JavaFileObject file) {
    String uriPath = file.toUri().getPath();
    return sources.stream()
        .map(Source::path)
        .filter(uriPath::endsWith)
        .max(Comparator.comparingInt(String::length))
        .orElse(uriPath);
  }

  /** Creates an empty directory under the system temporary directory. */
  static Path createTempDirectory() {
    try {
      return Files.createTempDirectory("nullaway-oracles");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Deletes {@code dir} and everything under it. */
  static void deleteRecursively(Path dir) {
    try (Stream<Path> walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(p);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** File manager that delegates reads to javac's manager and discards all compiler outputs. */
  private static final class DiscardingJavaFileManager
      extends ForwardingJavaFileManager<StandardJavaFileManager> {

    DiscardingJavaFileManager(StandardJavaFileManager fileManager) {
      super(fileManager);
    }

    @Override
    public JavaFileObject getJavaFileForOutput(
        Location location, String className, JavaFileObject.Kind kind, FileObject sibling) {
      return new NullOutputJavaFileObject(className, kind);
    }

    @Override
    public FileObject getFileForOutput(
        Location location, String packageName, String relativeName, FileObject sibling) {
      return new NullOutputJavaFileObject(
          packageName.isEmpty() ? relativeName : packageName + "/" + relativeName,
          JavaFileObject.Kind.OTHER);
    }
  }

  /** Output file object that discards every byte written to it without touching disk. */
  private static final class NullOutputJavaFileObject extends SimpleJavaFileObject {

    NullOutputJavaFileObject(String name, Kind kind) {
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
}
