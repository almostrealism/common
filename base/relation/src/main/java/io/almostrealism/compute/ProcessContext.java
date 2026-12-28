/*
 * Copyright 2024 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.almostrealism.compute;

import java.util.OptionalInt;
import java.util.function.Function;

/**
 * Provides contextual information during {@link Process} optimization and execution.
 *
 * <p>{@code ProcessContext} encapsulates the state needed to make optimization decisions
 * when traversing a process tree. It provides access to the current optimization strategy
 * and tracks the depth within the process hierarchy, enabling strategies to make
 * context-aware decisions about process isolation and parallelization.</p>
 *
 * <h2>Context Hierarchy</h2>
 * <p>As processes are optimized recursively, the context depth increases. This allows
 * optimization strategies to behave differently at various levels of the process tree.
 * For example, aggressive isolation might be applied at shallow depths while more
 * conservative strategies are used deeper in the tree to avoid excessive fragmentation.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Create a base context
 * ProcessContext ctx = ProcessContext.base();
 *
 * // Optimize a process using the context
 * Process<?, ?> optimized = process.optimize(ctx);
 *
 * // Access optimization strategy
 * ProcessOptimizationStrategy strategy = ctx.getOptimizationStrategy();
 * }</pre>
 *
 * <h2>Implementations</h2>
 * <ul>
 *   <li>{@link ProcessContextBase} - Basic implementation with configurable strategy</li>
 *   <li>{@link ParallelProcessContext} - Extended context for parallel processes with
 *       parallelism count and aggregation information</li>
 * </ul>
 *
 * @see ProcessContextBase
 * @see ParallelProcessContext
 * @see Process#optimize(ProcessContext)
 * @see ProcessOptimizationStrategy
 *
 * @author Michael Murray
 */
public interface ProcessContext {
	/**
	 * Returns the optimization strategy to use when optimizing processes in this context.
	 *
	 * <p>The optimization strategy determines how process trees are restructured
	 * to improve execution efficiency. Different strategies may prioritize
	 * parallelism, memory usage, or other performance characteristics.</p>
	 *
	 * @return the current optimization strategy, never {@code null}
	 * @see ProcessOptimizationStrategy
	 * @see ParallelismTargetOptimization
	 * @see CascadingOptimizationStrategy
	 */
	ProcessOptimizationStrategy getOptimizationStrategy();

	/**
	 * Returns the current depth in the process tree hierarchy.
	 *
	 * <p>The depth starts at 0 for the root context and increases by 1 for each
	 * level of nesting. Optimization strategies can use this information to
	 * make depth-aware decisions, such as avoiding excessive isolation at
	 * deep levels to prevent tree fragmentation.</p>
	 *
	 * @return the depth in the process tree, starting from 0
	 */
	int getDepth();

	/**
	 * Returns the {@link ProcessReaders reader counts} of the graph being optimized, which
	 * tell how many readers would embed each process if it were not isolated.
	 *
	 * <p>Every context of one optimization pass shares the counts computed for the root of
	 * that pass. A context created without a root, including any implementation that does
	 * not track reader counts, reports a single reader for every process, but covers none of
	 * them, so a decision that requires {@link ProcessReaders#hasSingleReader(Process) a
	 * known single reader} is never made for it.</p>
	 *
	 * <p>The {@link ProcessReaders#observe() observations} of a pass are kept with its reader
	 * counts, so an implementation returns the same instance for every context of a pass.
	 * The default creates new counts on each call and is only suitable for a context whose
	 * optimizations are not cached across passes.</p>
	 *
	 * @return the reader counts of the graph being optimized, never {@code null}
	 */
	default ProcessReaders getReaders() { return ProcessReaders.unknown(); }

	/**
	 * Returns the most arguments a kernel compiled for the given process may declare, under the
	 * compute context the process would be compiled for, or nothing when that context reports no
	 * limit. A process whose kernel would read more inputs than this can reorganize itself while
	 * it is optimized, so that kernel boundaries are decided for the context that compiles it
	 * rather than when the graph is built.
	 *
	 * <p>Every context of one optimization pass resolves limits the way the root context of that
	 * pass does. A context that knows no compile target reports no limit for any process.</p>
	 *
	 * @param process the process whose kernel is in question
	 * @return the argument limit of the context the process compiles for, if it has one
	 */
	default OptionalInt getArgumentLimit(Process<?, ?> process) { return OptionalInt.empty(); }

	/**
	 * Creates a base {@link ProcessContext} with default settings.
	 *
	 * <p>The returned context has depth 0 and uses the default optimization
	 * strategy configured in {@link ProcessContextBase}. This is the standard
	 * entry point for beginning process optimization.</p>
	 *
	 * @return a new base context with depth 0 and the default optimization strategy
	 * @see ProcessContextBase#setDefaultOptimizationStrategy(ProcessOptimizationStrategy)
	 */
	static ProcessContext base() {
		return new ProcessContextBase(0);
	}

	/**
	 * Creates a base {@link ProcessContext} for an optimization pass that starts at the
	 * given root, carrying the {@link ProcessReaders reader counts} of the graph below it.
	 *
	 * @param root the root of the process graph being optimized
	 * @return a new base context with depth 0, the default optimization strategy, and the
	 *         reader counts of the graph
	 * @see #getReaders()
	 */
	static ProcessContext base(Process<?, ?> root) {
		return new ProcessContextBase(0, ProcessReaders.of(root));
	}

	/**
	 * Creates a base {@link ProcessContext} for an optimization pass that starts at the given
	 * root and compiles for a target whose argument limits are given explicitly, rather than
	 * resolved through the {@link ProcessContextBase#setDefaultArgumentLimits default}.
	 *
	 * @param root           the root of the process graph being optimized
	 * @param argumentLimits the argument limit of the context each process compiles for
	 * @return a new base context with depth 0, the default optimization strategy, the reader
	 *         counts of the graph, and the given argument limits
	 * @see #getArgumentLimit(Process)
	 */
	static ProcessContext base(Process<?, ?> root, Function<Process<?, ?>, OptionalInt> argumentLimits) {
		return new ProcessContextBase(0, ProcessReaders.of(root), argumentLimits);
	}
}
