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

import io.almostrealism.relation.Countable;

import java.lang.ref.WeakReference;
import java.util.Optional;

/**
 * An extended {@link ProcessContext} that captures parallelism information during optimization.
 *
 * <p>{@code ParallelProcessContext} extends {@link ProcessContextBase} to track additional
 * state relevant to parallel process optimization, including the current parallelism count,
 * aggregation count, and whether the count is fixed or variable.</p>
 *
 * <h2>Context Properties</h2>
 * <ul>
 *   <li><b>Parallelism</b> - The number of parallel work items at this level of the tree.
 *       This helps optimization strategies understand the current execution scale.</li>
 *   <li><b>Aggregation Count</b> - The number of input positions needed to compute a single
 *       output. For element-wise operations this is 1; for reductions it can be much larger.</li>
 *   <li><b>Fixed Count</b> - Whether the parallelism is determined at compile time or depends
 *       on runtime input sizes.</li>
 * </ul>
 *
 * <h2>Context Propagation</h2>
 * <p>When optimizing nested processes, context is propagated and potentially updated based
 * on the parent process characteristics. The static {@code of()} factory methods handle
 * this propagation logic, preserving the most constraining context values.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Create context for a parallel process
 * ParallelProcess<?, ?> process = ...;
 * ParallelProcessContext ctx = ParallelProcessContext.of(0, process);
 *
 * // Access context properties
 * long parallelism = ctx.getCountLong();
 * long aggregation = ctx.getAggregationCount();
 * boolean fixed = ctx.isFixedCount();
 *
 * // Wrap an existing context
 * ProcessContext baseCtx = ProcessContext.base();
 * ParallelProcessContext pctx = ParallelProcessContext.of(baseCtx);
 * }</pre>
 *
 * @see ProcessContext
 * @see ProcessContextBase
 * @see ParallelProcess
 * @see Countable
 *
 * @author Michael Murray
 */
public class ParallelProcessContext extends ProcessContextBase implements Countable {
	/**
	 * When {@code true}, {@link #getExpansionWidth()} compounds multiplicatively
	 * during context propagation &mdash; a concat of width 2 nested inside a
	 * ternary of width 2 yields accumulated width 4. When {@code false}, it uses
	 * max semantics like {@link #aggregationCount}.
	 *
	 * <p>Initial default: {@code true} (product semantics). Stacked conditional
	 * and aggregation producers compound along a single path in the emitted
	 * expression, so product more accurately reflects the amplification factor.
	 * The flag is retained as a toggle for empirical comparison.</p>
	 */
	public static boolean enableProductExpansionWidth = true;

	/** The number of parallel work items dispatched at this level of the process tree. */
	private long parallelism;
	/** The number of results that are aggregated from child processes at this level. */
	private long aggregationCount;
	/**
	 * The accumulated expansion width seen on the path from the root to this
	 * point in the tree. Propagated per {@link #enableProductExpansionWidth}
	 * (max by default, product when the toggle is on). Always &ge; 1.
	 */
	private long expansionWidth;
	/**
	 * The expansion width accumulated from the ancestors of {@link #source}, before
	 * {@code source}'s own {@link Process#getExpansionWidth() width} is folded into
	 * {@link #expansionWidth}. Always &ge; 1.
	 */
	private long inheritedExpansionWidth;
	/**
	 * A weak reference to the process this context was created for, or {@code null} when the
	 * context does not originate from a specific process. Distinguishes a context a process
	 * built for its own children &mdash; whose own width is folded into {@link #expansionWidth}
	 * &mdash; from an ancestor context handed back unchanged by {@link #of(ProcessContext,
	 * ParallelProcess, long)}, for which the descendant's width was never folded in.
	 *
	 * <p>The reference is weak because a context must never keep the process tree it
	 * describes alive: it is used only for an identity comparison against a process the
	 * caller already holds, and a cleared reference can never equal such a live process.</p>
	 */
	private WeakReference<Process<?, ?>> source;
	/** Whether the parallelism count is fixed and must not be modified by optimization. */
	private boolean fixed;

	/**
	 * Constructs a parallel process context with the specified parameters.
	 *
	 * @param depth            the depth in the process tree hierarchy
	 * @param parallelism      the parallelism count at this level
	 * @param aggregationCount the number of inputs aggregated per output
	 * @param fixed            whether the parallelism is fixed at compile time
	 * @throws IllegalArgumentException if parallelism exceeds {@code Integer.MAX_VALUE}
	 */
	protected ParallelProcessContext(int depth, long parallelism, long aggregationCount, boolean fixed) {
		this(depth, parallelism, aggregationCount, 1L, fixed);
	}

	/**
	 * Constructs a parallel process context with the specified parameters
	 * including an initial accumulated expansion width.
	 *
	 * @param depth            the depth in the process tree hierarchy
	 * @param parallelism      the parallelism count at this level
	 * @param aggregationCount the number of inputs aggregated per output
	 * @param expansionWidth   the accumulated expansion width at this level
	 * @param fixed            whether the parallelism is fixed at compile time
	 * @throws IllegalArgumentException if parallelism exceeds {@code Integer.MAX_VALUE}
	 */
	protected ParallelProcessContext(int depth, long parallelism, long aggregationCount,
									 long expansionWidth, boolean fixed) {
		super(depth);
		this.parallelism = parallelism;
		this.aggregationCount = aggregationCount;
		this.expansionWidth = Math.max(1L, expansionWidth);
		this.inheritedExpansionWidth = 1L;
		this.fixed = fixed;

		if (parallelism > Integer.MAX_VALUE) {
			throw new IllegalArgumentException();
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * @return the parallelism count at this level of the process tree
	 */
	@Override
	public long getCountLong() { return parallelism; }

	/**
	 * {@inheritDoc}
	 *
	 * @return {@code true} if parallelism is determined at compile time
	 */
	@Override
	public boolean isFixedCount() { return fixed; }

	/**
	 * The largest number of inputs that may be referenced by the process when
	 * computing a single output. For many operations this will be 1, as the
	 * value for each position in a parallel output is computed from a single
	 * position in each of its inputs. However, for operations that perform
	 * comparisons of different members of the input, add many elements
	 * together, or otherwise require examination of multiple positions in
	 * the input to compute a single output - this number can be much larger.
	 *
	 * @return the aggregation count for this context
	 */
	public long getAggregationCount() { return aggregationCount; }

	/**
	 * The accumulated expansion width along the path from the root of the
	 * process tree to the node associated with this context. Expansion width
	 * reflects how much embedding a producer's emitted expression amplifies
	 * the consumer's expression size per use-site &mdash; 1 for pointwise
	 * element-wise producers, N for an N-way concat or an N-wide reduction,
	 * and similarly for other branching or unrolling producers.
	 *
	 * <p>Propagation semantics are controlled by
	 * {@link #enableProductExpansionWidth}. When that flag is {@code false}
	 * (the default during initial rollout), the accumulator takes the
	 * maximum expansion width seen on any ancestor; when {@code true}, it
	 * is multiplied, so stacked branching and stacked reductions compound.</p>
	 *
	 * @return the accumulated expansion width at this context, always &ge; 1
	 */
	public long getExpansionWidth() { return expansionWidth; }

	/**
	 * The expansion width this context accumulated from the ancestors of the process that
	 * created it, leaving out that process's own {@link Process#getExpansionWidth() width}.
	 *
	 * <p>A context a process creates for its children folds the process's own width into
	 * {@link #getExpansionWidth()}. When the caller already accounts for that width in
	 * another way (an aggregation whose {@link #getAggregationCount() aggregation count}
	 * is the number of terms it emits, for instance), counting it again would square it.
	 * The ancestors' width is recorded at construction (see {@link #of(ProcessContext,
	 * ParallelProcess, long)}) rather than reverse-engineered, so both propagation modes
	 * ({@link #enableProductExpansionWidth}) return it directly.</p>
	 *
	 * <p>{@link #of(ProcessContext, ParallelProcess, long)} may hand an ancestor's context
	 * back unchanged when {@code owner} adds no parallelism of its own; in that case
	 * {@code owner}'s width was never folded into {@link #getExpansionWidth()}, and the full
	 * accumulated width &mdash; which sits entirely above {@code owner} &mdash; is its
	 * inherited width.</p>
	 *
	 * @param owner the process whose ancestors' width is requested
	 * @return the width accumulated by the ancestors of {@code owner}, always &ge; 1
	 */
	public long getInheritedExpansionWidth(Process<?, ?> owner) {
		if (isSource(owner)) {
			return Math.max(1L, inheritedExpansionWidth);
		}

		return Math.max(1L, expansionWidth);
	}

	/**
	 * Returns whether this context was created for the specified process.
	 *
	 * @param process the process to compare against, may be {@code null}
	 * @return {@code true} if {@code process} is non-null and is the process this context
	 *         was created for
	 */
	private boolean isSource(Process<?, ?> process) {
		return process != null && source != null && source.get() == process;
	}

	/**
	 * Records the process this context was created for, without retaining a strong
	 * reference to it.
	 *
	 * @param process the process this context was created for
	 */
	private void setSource(Process<?, ?> process) {
		this.source = process == null ? null : new WeakReference<>(process);
	}

	/**
	 * Copies the expansion-width provenance &mdash; the {@link #getInheritedExpansionWidth(Process)
	 * inherited width} and the {@link Process} it was accumulated for &mdash; from the context this
	 * one is a re-wrapping of. A context is re-wrapped when it is copied to attach additional state
	 * (compute requirements, for example) without re-running the propagation logic of
	 * {@link #of(ProcessContext, ParallelProcess, long)}; carrying the provenance over keeps the
	 * copy answering {@link #getInheritedExpansionWidth(Process)} exactly as the original did,
	 * rather than defaulting {@code source} to {@code null} and reporting the full accumulated width.
	 *
	 * @param c the context this one is a re-wrapping of
	 */
	protected void inheritExpansionWidth(ParallelProcessContext c) {
		if (c != null) {
			this.inheritedExpansionWidth = c.inheritedExpansionWidth;
			this.source = c.source;
		}
	}

	/**
	 * Converts a {@link ProcessContext} to a {@link ParallelProcessContext}.
	 *
	 * <p>If the context is already a {@code ParallelProcessContext}, it is returned directly.
	 * Otherwise, a new context is created with default values (parallelism 1, aggregation 1,
	 * fixed count).</p>
	 *
	 * @param ctx the process context to convert
	 * @return the context as a {@code ParallelProcessContext}
	 */
	public static ParallelProcessContext of(ProcessContext ctx) {
		if (ctx instanceof ParallelProcessContext) return (ParallelProcessContext) ctx;

		ParallelProcessContext result = new ParallelProcessContext(ctx.getDepth(), 1, 1, 1, true);
		result.inheritReaders(ctx);
		return result;
	}

	/**
	 * Creates a new context from a parallel process at the specified depth.
	 *
	 * @param depth the depth in the process tree
	 * @param c     the parallel process to derive context from
	 * @return a new context with the process's parallelism characteristics
	 */
	public static ParallelProcessContext of(int depth, ParallelProcess c) {
		return of(depth, c, 1);
	}

	/**
	 * Creates a new context from a parallel process with a specified aggregation count.
	 *
	 * <p>The expansion width is read from the process via
	 * {@link Process#getExpansionWidth()}.</p>
	 *
	 * @param depth            the depth in the process tree
	 * @param c                the parallel process to derive context from
	 * @param aggregationCount the aggregation count for this context
	 * @return a new context with the specified characteristics
	 */
	public static ParallelProcessContext of(int depth, ParallelProcess c, long aggregationCount) {
		ParallelProcessContext result = new ParallelProcessContext(depth, c.getParallelism(),
				aggregationCount, Process.expansionWidth(c), c.isFixedCount());
		result.setSource(c);
		return result;
	}

	/**
	 * Creates a new context for a parallel process, incorporating parent context information.
	 *
	 * @param ctx the parent process context
	 * @param c   the parallel process to derive context from
	 * @return a new context combining parent and process characteristics
	 */
	public static ParallelProcessContext of(ProcessContext ctx, ParallelProcess c) {
		return of(ctx, c, 1);
	}

	/**
	 * Creates a new context for a parallel process with specified aggregation count.
	 *
	 * <p>This factory method implements context propagation logic:</p>
	 * <ul>
	 *   <li>If the parent has higher parallelism and aggregation, it may be preserved</li>
	 *   <li>Single-child processes inherit the parent context unchanged</li>
	 *   <li>The maximum aggregation count between parent and child is used</li>
	 *   <li>Depth is incremented from the parent context</li>
	 *   <li>The {@link ProcessReaders reader counts} of the parent context are shared</li>
	 * </ul>
	 *
	 * @param ctx              the parent process context (may be {@code null})
	 * @param c                the parallel process to derive context from (may be {@code null})
	 * @param aggregationCount the base aggregation count for this context
	 * @return a new context with appropriate propagation of parent values
	 */
	public static ParallelProcessContext of(ProcessContext ctx, ParallelProcess c, long aggregationCount) {
		long inheritedExpansionWidth = 1L;

		if (ctx instanceof ParallelProcessContext) {
			ParallelProcessContext pctx = (ParallelProcessContext) ctx;

			boolean parent = c != null && c.getChildren().size() > 1;
			if (!parent) return pctx;

			if (pctx.getCountLong() > c.getCountLong() && pctx.getAggregationCount() >= aggregationCount) {
				if (pctx.isFixedCount() || !c.isFixedCount()) return pctx;
			}

			if (pctx.getAggregationCount() > aggregationCount) {
				aggregationCount = pctx.getAggregationCount();
			}

			inheritedExpansionWidth = pctx.getExpansionWidth();
		}

		long childExpansionWidth = Process.expansionWidth(c);
		long accumulatedExpansionWidth = enableProductExpansionWidth
				? Math.max(1L, Math.multiplyExact(Math.max(1L, inheritedExpansionWidth),
						Math.max(1L, childExpansionWidth)))
				: Math.max(inheritedExpansionWidth, childExpansionWidth);

		int nextDepth = Optional.ofNullable(ctx)
				.map(ProcessContext::getDepth).orElse(0) + 1;

		ParallelProcessContext result = new ParallelProcessContext(nextDepth,
				c.getParallelism(), aggregationCount,
				accumulatedExpansionWidth, c.isFixedCount());
		result.inheritedExpansionWidth = Math.max(1L, inheritedExpansionWidth);
		result.setSource(c);
		result.inheritReaders(ctx);
		return result;
	}
}
