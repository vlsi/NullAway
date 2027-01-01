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

package com.uber.nullaway.dataflow;

import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.TreePath;
import java.util.function.Consumer;
import org.checkerframework.nullaway.dataflow.cfg.UnderlyingAST;
import org.jspecify.annotations.Nullable;

/**
 * Test-only bridge exposing package-private CFG build and dataflow run listeners and shared AST
 * labeling to tests outside {@code com.uber.nullaway.dataflow} without expanding the public
 * production API.
 */
public final class DataFlowTestListeners {

  private DataFlowTestListeners() {}

  /**
   * Runs {@code action} with the given CFG build and dataflow run listeners installed, always
   * restoring the previous listeners on exit.
   *
   * @param cfgBuildListener receives each code path just before a CFG is built, or {@code null}
   * @param analysisRunListener receives each AST just before dataflow runs on its CFG, or {@code
   *     null}
   * @param action compilation or assertion block to execute while the listeners are active
   */
  public static void withListeners(
      @Nullable Consumer<TreePath> cfgBuildListener,
      @Nullable Consumer<UnderlyingAST> analysisRunListener,
      Runnable action) {
    Consumer<TreePath> previousCfgListener = DataFlow.cfgBuildListener;
    Consumer<UnderlyingAST> previousRunListener = RunOnceForwardAnalysisImpl.runListener;
    DataFlow.cfgBuildListener = cfgBuildListener;
    RunOnceForwardAnalysisImpl.runListener = analysisRunListener;
    try {
      action.run();
    } finally {
      DataFlow.cfgBuildListener = previousCfgListener;
      RunOnceForwardAnalysisImpl.runListener = previousRunListener;
    }
  }

  /**
   * Formats a CFG build {@link TreePath} into a stable method, lambda, or initializer label
   * matching {@link #label(UnderlyingAST)}.
   *
   * @param path code path whose leaf is a method, lambda, or initializer
   * @return method name, {@code lambda} (optionally followed by the first parameter name), or
   *     {@code initializer}
   */
  public static String label(TreePath path) {
    Tree leaf = path.getLeaf();
    if (leaf instanceof MethodTree method) {
      return method.getName().toString();
    }
    if (leaf instanceof LambdaExpressionTree lambda) {
      var parameters = lambda.getParameters();
      return parameters.isEmpty() ? "lambda" : "lambda " + parameters.get(0).getName();
    }
    return "initializer";
  }

  /**
   * Formats an {@link UnderlyingAST} into a stable method, lambda, or initializer label matching
   * {@link #label(TreePath)}.
   *
   * @param ast analyzed AST
   * @return method name, {@code lambda} (optionally followed by the first parameter name), or
   *     {@code initializer}
   */
  public static String label(UnderlyingAST ast) {
    if (ast instanceof UnderlyingAST.CFGMethod method) {
      return method.getMethod().getName().toString();
    }
    if (ast instanceof UnderlyingAST.CFGLambda lambda) {
      var parameters = lambda.getLambdaTree().getParameters();
      return parameters.isEmpty() ? "lambda" : "lambda " + parameters.get(0).getName();
    }
    return "initializer";
  }
}
