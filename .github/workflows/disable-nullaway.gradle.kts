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

import org.gradle.api.plugins.ExtensionAware
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.process.CommandLineArgumentProvider

// Standalone provider (no outer Project/Task capture) so Gradle's configuration cache can serialize it.
class DisableNullAwayArgumentProvider : CommandLineArgumentProvider {
  override fun asArguments(): Iterable<String> = listOf("-Xep:NullAway:OFF")
}

// An init script that disables NullAway (-Xep:NullAway:OFF) on JavaCompile tasks while keeping
// Error Prone and javac otherwise unchanged, so third-party builds can isolate NullAway build
// overhead. Companion NullAway checks (such as RequireExplicitNullMarking or
// JSpecifyUnrecognizedAnnotationLocation) remain enabled when configured by the project.
//
// Registered in gradle.projectsEvaluated and appended via errorproneArgumentProviders so that
// -Xep:NullAway:OFF is emitted AFTER plugins like net.ltgt.nullaway (which emit
// -Xep:NullAway:ERROR through errorproneArgumentProviders, overriding errorproneArgs).
gradle.projectsEvaluated {
  allprojects {
    tasks.withType<JavaCompile>().configureEach {
      val errorprone = (options as ExtensionAware).extensions.findByName("errorprone")
      if (errorprone != null) {
        val epClass = errorprone.javaClass
        // Set NullAway to OFF in checks, errorproneArgs, and a trailing
        // errorproneArgumentProvider so it overrides earlier check("NullAway", ERROR),
        // explicit errorproneArgs, and net.ltgt.nullaway's CommandLineArgumentProvider.
        epClass
          .getMethod("disable", Array<String>::class.java)
          .invoke(errorprone, arrayOf("NullAway"))
        @Suppress("UNCHECKED_CAST")
        val errorproneArgs =
          epClass.getMethod("getErrorproneArgs").invoke(errorprone) as ListProperty<String>
        errorproneArgs.add("-Xep:NullAway:OFF")
        @Suppress("UNCHECKED_CAST")
        val errorproneArgumentProviders =
          epClass.getMethod("getErrorproneArgumentProviders").invoke(errorprone)
            as MutableList<CommandLineArgumentProvider>
        errorproneArgumentProviders.add(DisableNullAwayArgumentProvider())
        // Subprojects that apply Error Prone without NullAway on their processor path would
        // otherwise fail on an unknown check name.
        @Suppress("UNCHECKED_CAST")
        val ignoreUnknown =
          epClass.getMethod("getIgnoreUnknownCheckNames").invoke(errorprone) as Property<Boolean>
        ignoreUnknown.set(true)
      } else {
        // Fallback for builds that pass -Xplugin:ErrorProne directly in compilerArgs.
        val updatedArgs =
          options.compilerArgs.map { arg ->
            if (arg.startsWith("-Xplugin:ErrorProne")) {
              "$arg -Xep:NullAway:OFF -XepIgnoreUnknownCheckNames"
            } else {
              arg
            }
          }
        options.compilerArgs = updatedArgs.toMutableList()
      }
    }
  }
}
