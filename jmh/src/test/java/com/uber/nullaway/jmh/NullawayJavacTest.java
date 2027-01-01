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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class NullawayJavacTest {

  @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

  @Test
  public void simpleTestOverloads() throws IOException {
    assertFalse(NullawayJavac.createSimpleTest().compile());
    assertTrue(NullawayJavac.createSimpleTest(false).compile());
    assertTrue(NullawayJavac.createSimpleTest(true, NullawayJavac.NullAwaySeverity.WARN).compile());
  }

  @Test
  public void simpleTestWithNullAwayEnabled() throws IOException {
    List<Diagnostic<? extends JavaFileObject>> diagnostics = new ArrayList<>();
    NullawayJavac n =
        NullawayJavac.createSimpleTest(
            true, NullawayJavac.NullAwaySeverity.ERROR, diagnostics::add);
    // run compile in a loop to make sure repeated compilations work
    for (int i = 0; i < 5; i++) {
      diagnostics.clear();
      // we do not expect the simple test to compile when NullAway is enabled at ERROR severity
      assertFalse(n.compile());
      assertTrue(
          "Expected a NullAway ERROR diagnostic, got: " + diagnostics,
          diagnostics.stream()
              .anyMatch(d ->
                  d.getKind() == Diagnostic.Kind.ERROR
                      && d.getMessage(Locale.ENGLISH).contains("[NullAway]")));
    }
  }

  @Test
  public void simpleTestWithNullAwayDisabled() throws IOException {
    List<Diagnostic<? extends JavaFileObject>> diagnostics = new ArrayList<>();
    NullawayJavac n =
        NullawayJavac.createSimpleTest(
            false, NullawayJavac.NullAwaySeverity.ERROR, diagnostics::add);
    for (int i = 0; i < 5; i++) {
      diagnostics.clear();
      // javac + Error Prone with -Xep:NullAway:OFF should compile without NullAway errors
      assertTrue(n.compile());
      assertFalse(
          "Expected no NullAway diagnostics when NullAway is disabled, got: " + diagnostics,
          diagnostics.stream().anyMatch(d -> d.getMessage(Locale.ENGLISH).contains("[NullAway]")));
    }
  }

  @Test
  public void simpleTestWithWarnSeverity() throws IOException {
    List<Diagnostic<? extends JavaFileObject>> diagnostics = new ArrayList<>();
    NullawayJavac n =
        NullawayJavac.createSimpleTest(true, NullawayJavac.NullAwaySeverity.WARN, diagnostics::add);
    // WARN severity reports NullAway warnings without failing compilation
    assertTrue(n.compile());
    assertTrue(
        "Expected a NullAway WARNING diagnostic, got: " + diagnostics,
        diagnostics.stream()
            .anyMatch(d ->
                d.getKind() == Diagnostic.Kind.WARNING
                    && d.getMessage(Locale.ENGLISH).contains("[NullAway]")));
  }

  @Test
  public void createOverloadsAndExtraProcessorPath() throws IOException {
    Path srcFile = temporaryFolder.newFile("Clean.java").toPath();
    String src = "package com.uber; class Clean { int x() { return 1; } }\n";
    Files.writeString(srcFile, src, StandardCharsets.UTF_8);

    assertTrue(NullawayJavac.createFromSourceString("Clean", src, "com.uber").compile());
    assertTrue(
        NullawayJavac.create(
                Collections.singletonList(srcFile.toString()),
                "com.uber",
                "",
                Collections.emptyList(),
                temporaryFolder.getRoot().getAbsolutePath())
            .compile());
    assertTrue(
        NullawayJavac.create(
                Collections.singletonList(srcFile.toString()),
                "com.uber",
                "",
                Collections.emptyList(),
                temporaryFolder.getRoot().getAbsolutePath(),
                false)
            .compile());
  }

  @Test
  public void discardingFileManagerDiscardsOutputsInMemory() throws IOException {
    StandardJavaFileManager std =
        ToolProvider.getSystemJavaCompiler().getStandardFileManager(null, null, null);
    try (NullawayJavac.DiscardingClassOutputFileManager fm =
        new NullawayJavac.DiscardingClassOutputFileManager(std)) {
      JavaFileObject classOut =
          fm.getJavaFileForOutput(
              StandardLocation.CLASS_OUTPUT, "com.uber.Foo", JavaFileObject.Kind.CLASS, null);
      assertEquals(JavaFileObject.Kind.CLASS, classOut.getKind());
      try (OutputStream os = classOut.openOutputStream()) {
        os.write(new byte[] {1, 2, 3});
      }
      try (Writer w = classOut.openWriter()) {
        w.write("discarded");
      }

      FileObject otherInPkg =
          fm.getFileForOutput(StandardLocation.CLASS_OUTPUT, "com.uber", "meta.txt", null);
      try (OutputStream os = otherInPkg.openOutputStream()) {
        os.write(42);
      }

      FileObject otherRoot =
          fm.getFileForOutput(StandardLocation.CLASS_OUTPUT, "", "root.txt", null);
      try (Writer w = otherRoot.openWriter()) {
        w.write("discarded");
      }
    }
  }

  @Test(expected = IllegalStateException.class)
  public void readResourceMissingThrows() {
    NullawayJavac.readResource(NullawayJavac.class, "does-not-exist-resource.java");
  }
}
