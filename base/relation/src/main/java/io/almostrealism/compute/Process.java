/*
 * Copyright 2024 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package io.almostrealism.compute;

import io.almostrealism.relation.Node;
import io.almostrealism.relation.Tree;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The fundamental abstraction for composable, optimizable computational work.
 *
 * <p>A {@link Process} represents a unit of work that can be composed with other processes
 * to form a computational tree. Each process is a {@link Supplier} that produces a result,
 * and may depend on other processes forming a hierarchical {@link Tree} structure that can
 * be optimized and orchestrated for efficient execution.</p>
 *
 * <h2>Core Concepts</h2>
 *
 * <h3>Process Trees</h3>
 * <p>Processes form trees where each process may have child processes. The children
 * represent dependencies that must complete before the parent can produce its result.
 * These trees can be restructured through optimization to improve execution efficiency.</p>
 *
 * <h3>Optimization</h3>
 * <p>The {@link #optimize(ProcessContext)} method transforms a process tree to improve
 * execution characteristics. Optimization strategies analyze parallelism, memory usage,
 * and tree structure to determine optimal restructuring. See {@link ProcessOptimizationStrategy}.</p>
 *
 * <h3>Isolation</h3>
 * <p>Process isolation wraps a process to force independent execution. When a process
 * is isolated, it executes separately from its parent rather than being inlined.
 * Isolation decisions are controlled by:</p>
 * <ul>
 *   <li>{@link #explicitIsolationTargets} - Predicates that explicitly mark processes for isolation</li>
 *   <li>{@link #isIsolationTarget(ProcessContext)} - Per-process isolation determination</li>
 *   <li>Optimization strategies that analyze tree structure</li>
 * </ul>
 *
 * <h2>Key Methods</h2>
 * <ul>
 *   <li>{@link #get()} - Produces the result of this process (from {@link Supplier})</li>
 *   <li>{@link #getChildren()} - Returns child processes (from {@link Tree})</li>
 *   <li>{@link #optimize(ProcessContext)} - Optimizes this process and its children</li>
 *   <li>{@link #isolate()} - Creates an isolated version of this process</li>
 *   <li>{@link #getOutputSize()} - Returns memory footprint for optimization decisions</li>
 * </ul>
 *
 * <h2>Implementations</h2>
 * <ul>
 *   <li>{@link ParallelProcess} - Extends Process with parallelism support</li>
 *   <li>{@code Operator} - Process that produces an {@code Evaluable}</li>
 *   <li>{@code OperationComputation} - Process that produces a {@code Runnable}</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Optimize a process tree
 * Process<?, ?> optimized = process.optimize();
 *
 * // Execute the process
 * Object result = optimized.get();
 *
 * // Check output size for memory considerations
 * long size = process.getOutputSize();
 *
 * // Create an isolated process
 * Process<?, ?> isolated = process.isolate();
 * }</pre>
 *
 * @param <P> the type of child processes in this process tree
 * @param <T> the type of result produced by this process; may be a direct value
 *            or a mechanism (like {@code Evaluable} or {@code Runnable}) for
 *            producing the ultimate result
 *
 * @see ParallelProcess
 * @see ProcessContext
 * @see ProcessOptimizationStrategy
 * @see Tree
 *
 * @author Michael Murray
 */
public interface Process<P extends Process<?, ?>, T> extends Node, Supplier<T>, Tree<P> {
	/**
	 * Predicates that explicitly mark processes for isolation.
	 *
	 * <p>When this list is non-empty, only processes matching at least one predicate
	 * will be isolated. This provides fine-grained control over isolation during
	 * debugging or performance tuning.</p>
	 *
	 * @see #isolationPermitted(Supplier)
	 * @see #isExplicitIsolation()
	 */
	List<Predicate<Process>> explicitIsolationTargets = new ArrayList<>();

	/**
	 * {@inheritDoc}
	 *
	 * <p>Creates a new process with the specified children, preserving this
	 * process's behavior but with different dependencies.</p>
	 *
	 * @param children the new child processes
	 * @return a new process with the specified children
	 */
	@Override
	default Process<P, T> generate(List<P> children) {
		return (Process<P, T>) Tree.super.generate(children);
	}

	/**
	 * Returns the processes, among or beneath this process's children, whose memory this
	 * process overwrites in full every time it runs, so that no value the memory held before
	 * survives: the destination of an assignment that covers all of it, the target of a copy
	 * that covers all of it, or the destinations of the members of a list. A wrapper reports
	 * the destinations of the process it wraps. A write to part of some memory, or to a part
	 * that depends on a value known only when the process runs, is not reported.
	 *
	 * <p>Reporting fewer destinations than a process overwrites is always safe; reporting more
	 * is not: an analysis of which values cross from one pass of an operation to the next
	 * treats a reported destination as holding nothing of the last pass.</p>
	 *
	 * <p>The collection is {@link ProcessCollection#isComplete() complete} when running this
	 * process touches no memory, beyond that of its {@link #getChildren() children} and the
	 * result it allocates itself, which a walk of the process tree cannot find. An analysis
	 * that must find every region an operation touches, such as the analysis behind sharing
	 * the memory of transient buffers, treats a process whose destinations are incomplete as
	 * opaque.</p>
	 *
	 * <p>The default reports no destinations. They are complete for a process with children,
	 * which is trusted to touch only what they produce, and incomplete for a process without
	 * children, whose work nothing is known about (a producer created from a closure over a
	 * collection, for example). A leaf that is known to touch nothing the tree cannot find,
	 * such as a computation or a producer that only allocates its result, overrides it.</p>
	 *
	 * @return the processes whose memory this process overwrites, possibly empty, and whether
	 *         the walk of this process's tree finds all the memory it touches
	 */
	default ProcessCollection getDestinations() {
		Collection<P> children = getChildren();
		return ProcessCollection.empty(children != null && !children.isEmpty());
	}

	/**
	 * Optimizes this process using the default base context.
	 *
	 * <p>This is the entry point of an optimization pass with this process as its root,
	 * equivalent to calling {@code optimize(ProcessContext.base(this))}: the context carries
	 * the {@link ProcessReaders reader counts} of the graph below this process.</p>
	 *
	 * @return the optimized process
	 * @see #optimize(ProcessContext)
	 * @see ProcessContext#base(Process)
	 */
	default Process<P, T> optimize() { return optimize(ProcessContext.base(this)); }

	/**
	 * Optimizes this process and its children using the given context.
	 *
	 * <p>Optimization may restructure the process tree to improve execution
	 * efficiency. The default implementation returns {@code this} unchanged;
	 * subclasses like {@link ParallelProcess} override this to perform actual
	 * optimization using the context's {@link ProcessOptimizationStrategy}.</p>
	 *
	 * @param context the process context providing optimization strategy and state
	 * @return the optimized process, which may be this process or a restructured version
	 * @see ProcessOptimizationStrategy
	 */
	default Process<P, T> optimize(ProcessContext context) {
		return this;
	}

	/**
	 * Creates an isolated version of this process.
	 *
	 * <p>An isolated process executes independently from its parent rather than
	 * being inlined. The default implementation wraps this process using
	 * {@link #of(Supplier)}.</p>
	 *
	 * @return an isolated wrapper around this process
	 * @see #isolate(Process)
	 */
	default Process<P, T> isolate() {
		return Process.of(this);
	}

	/**
	 * Returns whether this process is {@link Isolated}: computed by a kernel of its own, so that a
	 * kernel reading it declares only the one argument holding its output and none of the
	 * arguments of its subtree.
	 *
	 * @return {@code true} if this process is isolated
	 */
	default boolean isIsolated() {
		return this instanceof Isolated;
	}

	/**
	 * Isolates the given process if isolation is permitted.
	 *
	 * <p>This helper method checks {@link #isolationPermitted(Supplier)} before
	 * isolating, respecting explicit isolation targets.</p>
	 *
	 * @param process the process to potentially isolate
	 * @return the isolated process if permitted, or the original process
	 */
	default Process<P, T> isolate(Process<P, T> process) {
		return Process.isolationPermitted(process) ? process.isolate() : process;
	}

	/**
	 * Determines whether this process should be isolated in the given context.
	 *
	 * <p>The default implementation returns {@code false}. Subclasses can override
	 * this to implement context-sensitive isolation logic.</p>
	 *
	 * @param context the process context
	 * @return {@code true} if this process should be isolated, {@code false} otherwise
	 */
	default boolean isIsolationTarget(ProcessContext context) {
		return false;
	}

	/**
	 * Returns {@code true} if this process is a constant leaf: a value that is fully known when
	 * the graph is built, depends on no other process, and can therefore never usefully become a
	 * kernel of its own.
	 *
	 * <p>Isolating a constant leaf would only materialise a buffer of known values that every
	 * consumer can embed inline as a literal, so {@link #isolationPermitted(Supplier)} refuses
	 * it. Because every isolation decision of the optimizer passes through that gate (bulk
	 * isolation in {@link ProcessOptimizationStrategy#generate(Process, Collection, boolean)},
	 * {@link #isolate(Process)} and {@link #isolated(Supplier)}), a constant leaf always stays
	 * inline in its parent, whichever strategy asked to isolate its siblings.</p>
	 *
	 * <p>This predicate does not change what {@link #isolate()} does when called directly on a
	 * constant; an implementation may still refuse direct isolation (by throwing) when reaching
	 * it can only be the result of a defect elsewhere.</p>
	 *
	 * <p>The default is {@code false}. Implementations override it only when they are genuine
	 * constants with no children.</p>
	 *
	 * @return {@code true} if this process is a constant leaf that must never be isolated
	 */
	default boolean isConstantLeaf() {
		return false;
	}

	/**
	 * Returns the output size (memory footprint) of this process.
	 *
	 * <p>The output size is used by optimization strategies to evaluate the
	 * memory cost of different process configurations. Larger output sizes
	 * may cause more aggressive isolation to reduce memory pressure.</p>
	 *
	 * <p>The default implementation returns 0. Subclasses should override
	 * this to provide accurate size information.</p>
	 *
	 * @return the output size in elements, or 0 if unknown
	 * @see ParallelismSettings#memoryCost(long)
	 */
	default long getOutputSize() {
		return 0;
	}

	/**
	 * Returns the factor by which inlining this process into a consumer
	 * multiplies the total output per use-site.
	 *
	 * <p>For most element-wise processes the per-use-site contribution is a
	 * single pointwise value and this factor is {@code 1}. For processes whose
	 * output carries multiple alternatives or repeated terms, this factor
	 * should reflect the branching or unrolling width:</p>
	 *
	 * <ul>
	 *   <li>{@code concat(a, b, ...)} &rarr; number of concatenated pieces,
	 *       because both branches are retained at each use-site.</li>
	 *   <li>{@code greaterThan} / {@code lessThan} &rarr; {@code 2} (both
	 *       branches materialise at each use-site).</li>
	 *   <li>Reductions (matmul, dot-product, sum) &rarr; the reduction width,
	 *       because fully inlined they contribute one term per inner-dim position.</li>
	 *   <li>Buffer references &rarr; {@code 1}.</li>
	 * </ul>
	 *
	 * <p>Optimization strategies use this value together with depth and
	 * parallelism accumulators to decide when isolating a subtree would
	 * prevent catastrophic output size growth at compile time.</p>
	 *
	 * <p>The faithful rule is: <strong>the width is the number of children
	 * the computation emits verbatim into its expression</strong> &mdash; the
	 * count of operand emissions (or retained branches, or reduction terms)
	 * that materialise at each use-site when the computation is inlined. A
	 * computation whose output is always read from memory rather than inlined
	 * (because its iteration count is unknown at build time, for instance)
	 * emits nothing verbatim and keeps the default {@code 1}. The width
	 * reflects the inlined form, not any native loop the computation compiles
	 * to when it is isolated in its own scope.</p>
	 *
	 * <p>The default returns {@code 1} (no expansion). Subclasses whose
	 * per-use-site expansion width is greater than one <strong>must</strong>
	 * override this method with a value that approximates the width.
	 * The value does not have to be exact &mdash; a conservative
	 * upper bound is acceptable.</p>
	 *
	 * @return the expansion width of this process, at least {@code 1}
	 */
	default long getExpansionWidth() {
		return 1;
	}

	/**
	 * Extracts the expansion width from an arbitrary object.
	 *
	 * <p>Returns the object's {@link #getExpansionWidth()} value if it is a
	 * {@link Process}, otherwise {@code 1}. Used during context propagation
	 * when the surrounding code may hold a bare {@link Supplier} rather than
	 * a {@code Process}.</p>
	 *
	 * @param <T> the type of the object
	 * @param c   the object to inspect
	 * @return the expansion width of {@code c} if it is a process, else {@code 1}
	 */
	static <T> long expansionWidth(T c) {
		if (c instanceof Process) {
			return Math.max(1L, ((Process<?, ?>) c).getExpansionWidth());
		}

		return 1;
	}

	/**
	 * Extracts the output size from an arbitrary object.
	 *
	 * <p>This utility method safely extracts output size from any object:</p>
	 * <ul>
	 *   <li>If the object is a {@code Process}, returns its output size</li>
	 *   <li>Otherwise, returns 0</li>
	 * </ul>
	 *
	 * @param <T> the type of the object
	 * @param c   the object to check
	 * @return the output size, or 0 if not a process
	 */
	static <T> long outputSize(T c) {
		if (c instanceof Process) {
			return ((Process<?, T>) c).getOutputSize();
		}

		return 0;
	}

	/**
	 * Logger used by {@link #of(Supplier)} to warn when a non-{@link Process} supplier
	 * is wrapped. The resulting wrapper has an empty child list and a default
	 * {@link #optimize(ProcessContext)}, so its subtree is invisible to the
	 * optimization cascade &mdash; a routine source of silent coverage gaps.
	 */
	Logger processOfLogger = Logger.getLogger(Process.class.getName());

	/**
	 * Tracks supplier classes we've already warned about, so each distinct class
	 * produces at most one log entry per JVM regardless of how many times
	 * {@link #of(Supplier)} wraps an instance of that class.
	 */
	Set<String> processOfWarnedSupplierClasses = ConcurrentHashMap.newKeySet();

	/**
	 * Creates a process wrapper around a supplier.
	 *
	 * <p>This factory method creates an anonymous process that delegates to the
	 * given supplier. If the supplier is itself a process, its children and
	 * output size are preserved.</p>
	 *
	 * <p>When the supplier is <em>not</em> a {@link Process}, the resulting wrapper
	 * has no children visible to the optimization cascade and its
	 * {@link #optimize(ProcessContext)} is the default no-op. That hides any
	 * internal structure of the supplier from strategies like
	 * {@link ProcessOptimizationStrategy}. A warning is emitted the first time a
	 * given supplier class is seen in that state, so these invisibility boundaries
	 * can be audited and (where necessary) removed by arranging for the supplier
	 * to implement {@code Process}.</p>
	 *
	 * @param <P>      the type of child processes
	 * @param <T>      the result type
	 * @param supplier the supplier to wrap
	 * @return a process that delegates to the supplier
	 */
	static <P extends Process<?, ?>, T> Process<P, T> of(Supplier<T> supplier) {
		if (!(supplier instanceof Process)) {
			String key = supplier == null ? "null" : supplier.getClass().getName();
			if (processOfWarnedSupplierClasses.add(key)) {
				processOfLogger.log(Level.WARNING,
						"Process.of() wrapping non-Process supplier of class {0}. "
								+ "The resulting wrapper has no visible children and "
								+ "a no-op optimize(), so this subtree is invisible "
								+ "to the optimization cascade. Make the supplier "
								+ "implement Process (ideally ParallelProcess) if its "
								+ "contents should be reachable by strategies.",
						key);
			}
		}
		return new Process<>() {
			@Override
			public Collection<P> getChildren() {
				return supplier instanceof Process ?
						((Process<P, T>) supplier).getChildren() : Collections.emptyList();
			}

			@Override
			public T get() {
				return supplier.get();
			}

			@Override
			public ProcessCollection getDestinations() {
				return supplier instanceof Process ?
						((Process<P, T>) supplier).getDestinations() : ProcessCollection.empty(false);
			}

			@Override
			public long getOutputSize() {
				return supplier instanceof Process ?
						((Process<P, T>) supplier).getOutputSize() :
						Process.super.getOutputSize();
			}
		};
	}

	/**
	 * Creates a process around a supplier whose work touches only the given inputs, exposing
	 * those inputs as its children. This is for work done on the host, such as a copy into a
	 * caller's collection or a diagnostic that inspects a value: the work stays opaque, but an
	 * analysis of the memory an operation touches can see what it reads and writes, which it
	 * cannot through {@link #of(Supplier)}.
	 *
	 * <p>The supplier's work must not touch memory other than that of the inputs, so memory it
	 * writes, such as the destination of a copy, is one of the inputs too. The process declares
	 * no {@link #getDestinations() destinations}, so an analysis treats every input as read.
	 * Inputs that are not themselves processes are wrapped by {@link #of(Supplier)}.</p>
	 *
	 * @param <T>      the result type
	 * @param supplier the supplier to wrap
	 * @param inputs   every producer whose memory the supplier's work reads or writes
	 * @return a process that delegates to the supplier and has the inputs as its children
	 */
	static <T> Process<Process<?, ?>, T> of(Supplier<T> supplier, Supplier<?>... inputs) {
		List<Process<?, ?>> children = new ArrayList<>();
		for (Supplier<?> input : inputs) {
			if (input != null) {
				children.add(asProcess(input));
			}
		}

		return new Process<>() {
			@Override
			public Collection<Process<?, ?>> getChildren() {
				return Collections.unmodifiableList(children);
			}

			@Override
			public T get() {
				return supplier.get();
			}
		};
	}

	/**
	 * Presents a supplier as a {@link Process}: the supplier itself when it already is one,
	 * and otherwise the wrapper that {@link #of(Supplier)} creates for it.
	 *
	 * <p>This is how a parent presents its inputs as its children. An input that is a process
	 * must be presented as itself, so that its own children, parallelism, isolation and
	 * optimization stay visible to the optimization cascade. {@link #of(Supplier)} cannot be
	 * used for that, because it always creates a new wrapper, which is what {@link #isolate()}
	 * relies on to separate a process from its parent.</p>
	 *
	 * @param <T>      the result type
	 * @param supplier the supplier to present as a process
	 * @return {@code supplier} if it is a {@link Process}, otherwise a process that delegates to it
	 */
	static <T> Process<?, T> asProcess(Supplier<T> supplier) {
		return supplier instanceof Process ? (Process<?, T>) supplier : of(supplier);
	}

	/**
	 * Returns an optimized version of a supplier if it is a process.
	 *
	 * <p>If the supplier is a {@code Process}, calls its {@link #optimize()} method.
	 * Otherwise, returns the supplier unchanged.</p>
	 *
	 * @param <T>     the result type
	 * @param <P>     the supplier type
	 * @param process the supplier to potentially optimize
	 * @return the optimized process, or the original supplier if not a process
	 */
	static <T, P extends Supplier<T>> Supplier<T> optimized(P process) {
		if (process instanceof Process) {
			return ((Process<?, T>) process).optimize();
		} else {
			return process;
		}
	}

	/**
	 * Returns an isolated version of a supplier if permitted.
	 *
	 * <p>If the supplier is not a process, wraps it using {@link #of(Supplier)}.
	 * If it is a process and isolation is permitted, calls {@link #isolate()}.
	 * Otherwise, returns the supplier unchanged.</p>
	 *
	 * @param <T>     the result type
	 * @param <P>     the supplier type
	 * @param process the supplier to potentially isolate
	 * @return the isolated or wrapped process
	 * @see #isolationPermitted(Supplier)
	 */
	static <T, P extends Supplier<T>> Supplier<T> isolated(P process) {
		if (!(process instanceof Process)) {
			return Process.of(process);
		}

		if (isolationPermitted(process)) {
			return ((Process<?, T>) process).isolate();
		}

		return process;
	}

	/**
	 * Checks whether isolation is permitted for the given supplier.
	 *
	 * <p>When explicit isolation targets are configured, only processes matching
	 * at least one predicate in {@link #explicitIsolationTargets} are permitted
	 * to be isolated. The targets are predicates over processes, so a supplier that
	 * is not a {@link Process} matches none of them. When no explicit targets are
	 * configured, isolation is permitted for every process except a
	 * {@link #isConstantLeaf() constant leaf}, which is never isolated.</p>
	 *
	 * @param <T>     the result type
	 * @param <P>     the supplier type
	 * @param process the supplier to check
	 * @return {@code true} if isolation is permitted, {@code false} otherwise
	 * @see #explicitIsolationTargets
	 * @see #isExplicitIsolation()
	 * @see #isConstantLeaf()
	 */
	static <T, P extends Supplier<T>> boolean isolationPermitted(P process) {
		if (!(process instanceof Process<?, ?> candidate)) return !isExplicitIsolation();
		if (candidate.isConstantLeaf()) return false;
		if (!isExplicitIsolation()) return true;

		return explicitIsolationTargets.stream().anyMatch(target -> target.test(candidate));
	}

	/**
	 * Checks whether explicit isolation targeting is enabled.
	 *
	 * <p>Returns {@code true} if {@link #explicitIsolationTargets} contains any
	 * predicates, indicating that isolation should be restricted to matching
	 * processes only.</p>
	 *
	 * @return {@code true} if explicit isolation is enabled, {@code false} otherwise
	 */
	static boolean isExplicitIsolation() {
		return !explicitIsolationTargets.isEmpty();
	}
}
