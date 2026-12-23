/*
 * Copyright 2026 Michael Murray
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
 * Base implementation of {@link ProcessContext} providing default optimization behavior.
 *
 * <p>{@code ProcessContextBase} serves as the foundation for process context management,
 * maintaining the optimization strategy and tree depth during process optimization.
 * It provides a static default optimization strategy that can be configured globally
 * for all base contexts.</p>
 *
 * <h2>Default Optimization Strategy</h2>
 * <p>By default, {@code ProcessContextBase} uses a {@link CascadingOptimizationStrategy}
 * with {@link ReplicationMismatchOptimization} followed by {@link ParallelismTargetOptimization}.
 * This can be changed globally via
 * {@link #setDefaultOptimizationStrategy(ProcessOptimizationStrategy)} to affect all
 * subsequently created contexts.</p>
 *
 * <h2>Argument Limits</h2>
 * <p>The {@link #getArgumentLimit(Process) argument limit} of the context each process compiles
 * for is resolved through the function given when the root context of a pass is created, or the
 * {@link #setDefaultArgumentLimits(Function) default} installed by the layer that selects compute
 * contexts. Without one, no process has a limit.</p>
 *
 * <h2>Inheritance</h2>
 * <p>This class is designed for extension. {@link ParallelProcessContext} extends it
 * to add parallelism-specific context information such as count and aggregation data.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Use the default strategy
 * ProcessContext ctx = ProcessContext.base();
 *
 * // Configure a different default strategy globally
 * ProcessContextBase.setDefaultOptimizationStrategy(
 *     new CascadingOptimizationStrategy(
 *         new ParallelismDiversityOptimization(),
 *         new ParallelismTargetOptimization()
 *     )
 * );
 *
 * // All subsequent base contexts will use the new strategy
 * ProcessContext ctx2 = ProcessContext.base();
 * }</pre>
 *
 * @see ProcessContext
 * @see ParallelProcessContext
 * @see ProcessOptimizationStrategy
 *
 * @author Michael Murray
 */
public class ProcessContextBase implements ProcessContext {
	/** The application-wide default strategy applied when no per-context strategy has been set. */
	private static ProcessOptimizationStrategy defaultOptimizationStrategy;

	/**
	 * The application-wide default resolution of the argument limit of the context each process
	 * compiles for, applied when a pass is not given one. Reports no limit until the layer that
	 * selects compute contexts installs one.
	 */
	private static Function<Process<?, ?>, OptionalInt> defaultArgumentLimits = process -> OptionalInt.empty();

	static {
		defaultOptimizationStrategy = new CascadingOptimizationStrategy(
			new ReplicationMismatchOptimization(),
			new ParallelismTargetOptimization()
		);
	}

	/** The strategy used to rewrite child processes during optimization. */
	private ProcessOptimizationStrategy optimizationStrategy;
	/** The depth of this context in the process tree, where 0 is the root. */
	private int depth;
	/** The reader counts of the graph being optimized, shared by every context of a pass. */
	private ProcessReaders readers;
	/** The argument limit of the context each process compiles for, shared by every context of a pass. */
	private Function<Process<?, ?>, OptionalInt> argumentLimits;

	/**
	 * Constructs a new context with the specified depth.
	 *
	 * <p>The context is initialized with the current default optimization strategy.
	 * This constructor is protected to encourage use of factory methods like
	 * {@link ProcessContext#base()} or the static factory methods in
	 * {@link ParallelProcessContext}.</p>
	 *
	 * @param depth the depth in the process tree hierarchy, starting from 0
	 */
	protected ProcessContextBase(int depth) {
		this(depth, ProcessReaders.unknown());
	}

	/**
	 * Constructs a new context with the specified depth and the reader counts of the graph
	 * being optimized.
	 *
	 * @param depth   the depth in the process tree hierarchy, starting from 0
	 * @param readers the reader counts of the graph being optimized
	 */
	protected ProcessContextBase(int depth, ProcessReaders readers) {
		this(depth, readers, defaultArgumentLimits);
	}

	/**
	 * Constructs a new context with the specified depth, the reader counts of the graph being
	 * optimized, and the argument limit of the context each process compiles for.
	 *
	 * @param depth          the depth in the process tree hierarchy, starting from 0
	 * @param readers        the reader counts of the graph being optimized
	 * @param argumentLimits the argument limit of the context each process compiles for
	 */
	protected ProcessContextBase(int depth, ProcessReaders readers,
								 Function<Process<?, ?>, OptionalInt> argumentLimits) {
		this.optimizationStrategy = defaultOptimizationStrategy;
		this.depth = depth;
		this.readers = readers == null ? ProcessReaders.unknown() : readers;
		this.argumentLimits = argumentLimits == null ? defaultArgumentLimits : argumentLimits;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public ProcessOptimizationStrategy getOptimizationStrategy() {
		return optimizationStrategy;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public int getDepth() { return depth; }

	/**
	 * {@inheritDoc}
	 */
	@Override
	public ProcessReaders getReaders() { return readers; }

	/**
	 * {@inheritDoc}
	 */
	@Override
	public OptionalInt getArgumentLimit(Process<?, ?> process) { return argumentLimits.apply(process); }

	/**
	 * Shares the state every context of an optimization pass shares with the context this one
	 * was derived from: the reader counts of the graph and the argument limits of the target it
	 * compiles for.
	 *
	 * @param parent the context this one was derived from, which may be {@code null}
	 */
	protected void inheritPass(ProcessContext parent) {
		if (parent == null) return;

		this.readers = parent.getReaders();
		// TODO(review): reuse the parent's function when it is a ProcessContextBase, so lookups do not chain per depth
		this.argumentLimits = parent::getArgumentLimit;
	}

	/**
	 * Sets the default optimization strategy for all subsequently created contexts.
	 *
	 * <p>This method affects the global default strategy used when creating new
	 * {@code ProcessContextBase} instances. Existing context instances are not
	 * affected by this change.</p>
	 *
	 * <p>Common strategies include:</p>
	 * <ul>
	 *   <li>{@link ParallelismTargetOptimization} - Optimizes based on parallelism thresholds (default)</li>
	 *   <li>{@link CascadingOptimizationStrategy} - Chains multiple strategies together</li>
	 * </ul>
	 *
	 * @param strategy the new default optimization strategy; should not be {@code null}
	 * @see ProcessOptimizationStrategy
	 */
	public static void setDefaultOptimizationStrategy(ProcessOptimizationStrategy strategy) {
		defaultOptimizationStrategy = strategy;
	}

	/**
	 * Sets how passes that are not given argument limits resolve the
	 * {@link #getArgumentLimit(Process) argument limit} of the context each process compiles for.
	 * The layer that selects compute contexts installs this, so that optimization decides kernel
	 * boundaries for the context that will compile each kernel.
	 *
	 * @param argumentLimits the argument limit of the context each process compiles for
	 */
	public static void setDefaultArgumentLimits(Function<Process<?, ?>, OptionalInt> argumentLimits) {
		defaultArgumentLimits = argumentLimits;
	}
}
