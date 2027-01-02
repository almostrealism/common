/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.hardware.computations;

import io.almostrealism.concurrent.CompletionConsumer;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.scope.Argument;
import io.almostrealism.scope.ArgumentList;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.streams.StreamingEvaluable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.hardware.DestinationEvaluable;
import org.almostrealism.hardware.MemoryBank;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.ctx.ContextSpecific;
import org.almostrealism.hardware.ctx.DefaultContextSpecific;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Wrapper {@link Evaluable} that provides hardware-accelerated execution with optional short-circuit evaluation.
 *
 * <p>{@link HardwareEvaluable} serves as the primary execution wrapper for compiled hardware operations.
 * It manages:</p>
 * <ul>
 *   <li><strong>Kernel execution:</strong> Context-specific compiled operations</li>
 *   <li><strong>Short-circuit evaluation:</strong> Alternative CPU-based evaluation path</li>
 *   <li><strong>Destination routing:</strong> Direct-to-memory evaluation via {@link DestinationEvaluable}</li>
 *   <li><strong>Streaming support:</strong> Async evaluation with downstream consumers</li>
 * </ul>
 *
 * <h2>Dual Execution Paths</h2>
 *
 * <p>{@link HardwareEvaluable} supports two evaluation strategies:</p>
 *
 * <pre>{@code
 * // 1. Kernel execution (GPU/native code)
 * Evaluable<Matrix> kernel = compiledOperation;
 *
 * // 2. Short-circuit (pure CPU evaluation)
 * Evaluable<Matrix> shortCircuit = cpuFallback;
 *
 * HardwareEvaluable<Matrix> evaluable =
 *     new HardwareEvaluable<>(() -> kernel, destination, shortCircuit, true);
 *
 * // Uses short-circuit if available, otherwise kernel
 * Matrix result = evaluable.evaluate();
 * }</pre>
 *
 * <h2>Context-Specific Kernels</h2>
 *
 * <p>Kernels are wrapped in {@link ContextSpecific} for thread-local compilation caching:</p>
 *
 * <pre>{@code
 * // Different threads may have different compiled versions
 * ContextSpecific<Evaluable<T>> kernel = evaluable.getKernel();
 *
 * // Thread A: Gets OpenCL kernel
 * Evaluable<T> kernelA = kernel.getValue();
 *
 * // Thread B: Gets JNI kernel
 * Evaluable<T> kernelB = kernel.getValue();
 * }</pre>
 *
 * <h2>Destination-Based Evaluation</h2>
 *
 * <p>When used with {@link MemoryBank}, routes output directly to pre-allocated memory:</p>
 *
 * <pre>{@code
 * MemoryBank destination = new MemoryBank(1024);
 *
 * // Create evaluable with destination
 * Evaluable<Matrix> withDest = evaluable.withDestination(destination);
 *
 * // Evaluate directly into destination
 * withDest.evaluate();  // Writes to destination
 *
 * // Or use into() method
 * evaluable.into(destination).evaluate();
 * }</pre>
 *
 * <h2>Destination Processor</h2>
 *
 * <p>Optional transformation of destination before evaluation:</p>
 *
 * <pre>{@code
 * evaluable.setDestinationProcessor(bank -> {
 *     // Transform destination (e.g., select subset)
 *     return bank.range(0, 512);
 * });
 *
 * // Processor is applied before writing
 * evaluable.withDestination(fullBank).evaluate();
 * }</pre>
 *
 * <h2>Streaming Evaluation</h2>
 *
 * <p>Supports async execution with downstream consumers:</p>
 *
 * <pre>{@code
 * HardwareEvaluable<Matrix> evaluable = ...;
 *
 * // Set downstream consumer
 * evaluable.setDownstream(result -> {
 *     System.out.println("Result: " + result);
 * });
 *
 * // Async request
 * evaluable.request(args);  // Calls downstream when done
 *
 * // Or create async variant
 * StreamingEvaluable<Matrix> async = evaluable.async(executor);
 * }</pre>
 *
 * <h2>Short-Circuit Use Cases</h2>
 *
 * <p>Short-circuit evaluation is useful for:</p>
 * <ul>
 *   <li><strong>Small data:</strong> CPU evaluation faster than kernel launch overhead</li>
 *   <li><strong>Debugging:</strong> CPU-based evaluation easier to inspect</li>
 *   <li><strong>Fallback:</strong> When hardware acceleration unavailable</li>
 * </ul>
 *
 * <p>A short-circuit is a host evaluation, so on the streaming path it must complete the
 * kernel on the host before delivering. A wrapper that only needs to re-view the kernel's
 * result (reshape, traverse, repeat) should use a {@link #setResultProcessor(UnaryOperator)
 * result processor} instead, which keeps the kernel dispatch chained on the device:</p>
 *
 * <pre>{@code
 * HardwareEvaluable<PackedCollection> reshaped =
 *     new HardwareEvaluable<>(producer::get, null, null, false);
 * reshaped.setResultProcessor(out -> out.reshape(shape));
 * }</pre>
 *
 * <h2>Resource Management</h2>
 *
 * <p>Destroying releases the context-specific kernel cache:</p>
 *
 * <pre>{@code
 * evaluable.destroy();
 * // Releases all thread-local compiled kernels
 * }</pre>
 *
 * <h2>ArgumentList Integration</h2>
 *
 * <p>Implements {@link ArgumentList} to expose operation structure:</p>
 *
 * <pre>{@code
 * int argCount = evaluable.getArgsCount();
 * Collection<Argument<? extends T>> children = evaluable.getChildren();
 * }</pre>
 *
 * @param <T> The type of value produced by evaluation
 * @see DestinationEvaluable
 * @see ContextSpecific
 * @see StreamingEvaluable
 * @author Michael Murray
 */
public class HardwareEvaluable<T> implements
		Evaluable<T>, StreamingEvaluable<T>, Submittable, Destroyable, Runnable, ArgumentList<T> {
	/** Supplier that produces the underlying {@link Evaluable} for this computation. */
	private Supplier<Evaluable<T>> ev;
	/** Evaluable used to allocate and provide the output destination buffer. */
	private Evaluable<T> destination;
	/** If set, this evaluable is used instead of the main computation (short-circuit path). */
	private Evaluable<T> shortCircuit;

	/** True if this evaluable runs as a GPU/hardware kernel rather than sequential CPU logic. */
	private boolean isKernel;
	/** Context-specific wrapper that manages per-context lifecycle for the underlying evaluable. */
	private ContextSpecific<Evaluable<T>> kernel;

	/** Optional post-processor applied to the output destination before kernel dispatch. */
	private UnaryOperator<MemoryBank<?>> destinationProcessor;

	/**
	 * Optional transformation of the handle the kernel produces, applied before the result is
	 * returned by {@link #evaluate(Object...)} or delivered by {@link #request(Object[], Semaphore)}.
	 * On the streaming path it runs as soon as the dispatch is issued, while the completion is
	 * still outstanding, so it must only re-view the handle (reshape, traverse, repeat) and never
	 * read its contents.
	 */
	private UnaryOperator<T> resultProcessor;

	/** Optional consumer called with the result of each evaluation. */
	private Consumer<T> downstream;

	/**
	 * Optional executor used to dispatch {@link #request(Object[], Semaphore, Consumer)}.
	 * When set, request work runs on this executor instead of the calling thread; when
	 * absent, the request is issued on the calling thread.
	 */
	private Executor executor;

	/**
	 * Creates a hardware evaluable without an executor.
	 *
	 * @param ev          Supplier for the underlying evaluable
	 * @param destination Evaluable used to create the output destination
	 * @param shortCircuit If non-null, used instead of {@code ev} for evaluation
	 * @param kernel      True if this should execute as a hardware kernel
	 */
	public HardwareEvaluable(Supplier<Evaluable<T>> ev,
							 Evaluable<T> destination, Evaluable<T> shortCircuit,
							 boolean kernel) {
		this(ev, destination, shortCircuit, kernel, null);
	}

	/**
	 * Creates a hardware evaluable with an optional executor.
	 *
	 * @param ev          Supplier for the underlying evaluable
	 * @param destination Evaluable used to create the output destination
	 * @param shortCircuit If non-null, used instead of {@code ev} for evaluation
	 * @param kernel      True if this should execute as a hardware kernel
	 * @param executor    Optional executor for async dispatch
	 */
	public HardwareEvaluable(Supplier<Evaluable<T>> ev,
							 Evaluable<T> destination, Evaluable<T> shortCircuit,
							 boolean kernel, Executor executor) {
		this.ev = ev;
		this.destination = destination;
		this.shortCircuit = shortCircuit;
		this.isKernel = kernel;
		this.executor = executor;
		this.kernel = new DefaultContextSpecific<>(() -> ev.get(), Destroyable::destroy);
	}

	/**
	 * Replaces the underlying evaluable supplier with the given one.
	 *
	 * @param ev New evaluable supplier to use for future evaluations
	 */
	public void setEvaluable(Supplier<Evaluable<T>> ev) { this.ev = ev; }

	/**
	 * Returns the evaluable used to create output destinations.
	 *
	 * @return Destination evaluable, or null if not set
	 */
	public Evaluable<T> getDestination() { return destination; }

	/**
	 * Sets the evaluable used to create output destinations.
	 *
	 * @param destination Destination evaluable
	 */
	public void setDestination(Evaluable<T> destination) {
		this.destination = destination;
	}

	/**
	 * Returns the short-circuit evaluable used instead of the main computation.
	 *
	 * @return Short-circuit evaluable, or null if the main computation is used
	 */
	public Evaluable<T> getShortCircuit() { return shortCircuit; }

	/**
	 * Sets a short-circuit evaluable that replaces the main computation during evaluation.
	 *
	 * @param shortCircuit Evaluable to use instead of the main computation
	 */
	public void setShortCircuit(Evaluable<T> shortCircuit) {
		this.shortCircuit = shortCircuit;
	}

	@Override
	public boolean isConstant() {
		return getKernel().getValue().isConstant();
	}

	/**
	 * Returns true if this evaluable executes as a GPU/hardware kernel, whose result has the size
	 * its reader runs it with.
	 *
	 * @return True if kernel-based execution is used
	 */
	@Override
	public boolean isSizedByReader() { return isKernel; }

	/**
	 * Returns the destination processor that transforms the output memory bank before dispatch.
	 *
	 * @return Destination processor, or null if none is configured
	 */
	public UnaryOperator<MemoryBank<?>> getDestinationProcessor() {
		return destinationProcessor;
	}

	/**
	 * Sets a function to post-process the destination memory bank before kernel dispatch.
	 *
	 * <p>The processor returns the view of the destination the kernel writes, or {@code null}
	 * when the destination cannot hold the result. {@link #withDestination(MemoryBank)} then
	 * fails with an exception naming the destination, and {@link #acceptsDestination} answers
	 * {@code false}, so the question of whether a destination fits is answered by the processor
	 * rather than by catching an exception it throws.</p>
	 *
	 * @param destinationProcessor Function applied to the destination before dispatch,
	 *                             returning {@code null} for a destination it cannot view
	 */
	public void setDestinationProcessor(UnaryOperator<MemoryBank<?>> destinationProcessor) {
		this.destinationProcessor = destinationProcessor;
	}

	/**
	 * Returns the transformation applied to the kernel's result before it is returned or delivered.
	 *
	 * @return Result processor, or null if the kernel's result is used as produced
	 */
	public UnaryOperator<T> getResultProcessor() { return resultProcessor; }

	/**
	 * Sets a transformation of the handle the kernel produces, applied before the result is
	 * returned by {@link #evaluate(Object...)} or delivered by {@link #request(Object[], Semaphore)}.
	 *
	 * <p>Unlike a {@link #setShortCircuit(Evaluable) short-circuit}, which replaces the kernel
	 * with a host evaluation and therefore must complete the kernel on the host before a
	 * dependent dispatch can be issued, a result processor keeps the kernel on the streaming
	 * path: the dispatch chains on its dependency inside the provider and the processed handle
	 * is delivered together with the dispatch's completion. The processor must only re-view
	 * the handle (reshape, traverse, repeat) and never read its contents, which are not valid
	 * until that completion fires.</p>
	 *
	 * @param resultProcessor Function applied to the kernel's result handle
	 */
	public void setResultProcessor(UnaryOperator<T> resultProcessor) {
		this.resultProcessor = resultProcessor;
	}

	@Override
	public Evaluable into(Object destination) {
		return withDestination((MemoryBank) destination);
	}

	/**
	 * Returns an evaluable that writes its results into the given destination memory bank.
	 *
	 * <p>When a {@link #getResultProcessor() result processor} is set, an {@link #async(Executor)
	 * executor} is set, or both, the destination-based evaluable is wrapped in a new
	 * {@link HardwareEvaluable} carrying whichever of the two apply, exactly as
	 * {@link #evaluate(Object...)} and {@link #request(Object[], Semaphore, Consumer)} already
	 * do: the underlying operation writes its unprocessed result into {@code destination}, the
	 * processor (when set) re-views that result before it is returned or delivered, and the
	 * executor (when set) is what {@link #request(Object[], Semaphore, Consumer)} dispatches
	 * through instead of the calling thread. With neither set, the destination-based evaluable
	 * is returned as is.</p>
	 *
	 * <p>Either way the result holds the destination-based evaluable from the start, rather than
	 * once it is first evaluated, so {@link #destroy() destroying} the result releases the
	 * underlying operation, and the memory it was loaded with, even if the result never ran.</p>
	 *
	 * @param destination Memory bank to write results into
	 * @return Evaluable targeting the specified destination, dispatched through the same
	 *         {@link #async(Executor) executor} as this evaluable when one is set
	 * @throws IllegalArgumentException if {@code destination} is null, or if the
	 *         {@link #setDestinationProcessor destination processor} has no view of it
	 */
	public Evaluable<T> withDestination(MemoryBank destination) {
		MemoryBank view = requireView(destination);

		Evaluable ev = getKernel().getValue();
		Evaluable<T> destinationEvaluable = ev instanceof HardwareEvaluable<?> ?
				((HardwareEvaluable) ev).withDestination(view) :
				new DestinationEvaluable<>(ev, view);

		if (resultProcessor == null && executor == null) {
			return destinationEvaluable;
		}

		HardwareEvaluable<T> result = new HardwareEvaluable<>(() -> destinationEvaluable, null, null, isKernel, executor);
		if (resultProcessor != null) {
			result.setResultProcessor(resultProcessor);
		}

		// Held from the start, so that destroying the result releases it even if it never ran
		result.getKernel().getValue();
		return result;
	}

	public ContextSpecific<Evaluable<T>> getKernel() { return kernel; }

	/**
	 * Returns the operation that {@link #withDestination(MemoryBank)} evaluates into the
	 * destination: the kernel, followed through every nested {@link HardwareEvaluable}, or null
	 * when a {@link #setShortCircuit(Evaluable) short-circuit} at any level replaces the kernel
	 * with a host evaluation, which this evaluable would run instead.
	 *
	 * @return the innermost kernel, or null when a short-circuit is set
	 */
	@Override
	public Evaluable<?> getDestinationOperation() {
		return shortCircuit != null ? null : getKernel().getValue().getDestinationOperation();
	}

	/**
	 * Returns the form of a destination in which {@link #withDestination(MemoryBank)} hands it to
	 * the {@link #getDestinationOperation() destination operation}: its view under the
	 * destination processor of this evaluable and then under the view of its kernel.
	 *
	 * @param destination the destination
	 * @return the destination the operation writes into
	 * @throws IllegalArgumentException if the destination processor has no view of the destination
	 */
	@Override
	public Object viewDestination(Object destination) {
		Object view = destination instanceof MemoryBank ? requireView((MemoryBank<?>) destination) : destination;
		return getKernel().getValue().viewDestination(view);
	}

	/**
	 * Returns the result this evaluable delivers when the {@link #getDestinationOperation()
	 * destination operation} delivers the given one: its view under the view of its kernel and
	 * then under the result processor of this evaluable. The contents are not read.
	 *
	 * @param result the result of the destination operation
	 * @return the result, as this evaluable presents it
	 */
	@Override
	public T viewResult(T result) {
		return processResult(getKernel().getValue().viewResult(result));
	}

	/**
	 * Applies the {@link #getDestinationProcessor() destination processor} of this evaluable alone.
	 *
	 * @param destination the destination this evaluable was given
	 * @return the destination its kernel is given, or null if the processor has no view of it
	 */
	private MemoryBank<?> processDestination(MemoryBank<?> destination) {
		return destinationProcessor == null ? destination : destinationProcessor.apply(destination);
	}

	/**
	 * Returns the destination the kernel is given for one that has to hold its result.
	 *
	 * @param destination the destination this evaluable was given
	 * @return the destination its kernel is given
	 * @throws IllegalArgumentException if {@code destination} is null, or if the
	 *         {@link #setDestinationProcessor destination processor} has no view of it
	 */
	private MemoryBank<?> requireView(MemoryBank<?> destination) {
		if (destination == null) {
			throw new IllegalArgumentException("There is no destination to hold the result of "
					+ getKernel().getValue());
		}

		MemoryBank<?> view = processDestination(destination);
		if (view == null) {
			throw new IllegalArgumentException("A destination " + destination
					+ " of " + destination.getMemLength() + " values cannot hold the result of "
					+ getKernel().getValue());
		}

		return view;
	}

	/**
	 * Applies the {@link #getResultProcessor() result processor} of this evaluable alone.
	 *
	 * @param result the result its kernel, or its short-circuit, produced
	 * @return the result this evaluable returns or delivers
	 */
	private T processResult(T result) {
		return resultProcessor == null ? result : resultProcessor.apply(result);
	}

	@Override
	public Multiple<T> createDestination(int size) {
		return destination == null ? getKernel().getValue().createDestination(size) : destination.createDestination(size);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The kernel is what {@link #withDestination(MemoryBank)} evaluates into the destination,
	 * so the kernel provides it. A {@link #setShortCircuit(Evaluable) short-circuit} replaces the
	 * kernel with a host evaluation that does not evaluate into it, so there is none then. When a
	 * destination processor is set, {@link #withDestination(MemoryBank)} hands the kernel a
	 * re-viewed form of the destination rather than the one the kernel provided, so the
	 * destination is returned only when the kernel {@link #acceptsDestination accepts} that view;
	 * otherwise it is destroyed here and none is returned.</p>
	 */
	@Override
	public Multiple<T> createDestinationFor(Object... args) {
		if (shortCircuit != null) return null;

		Multiple<T> destination = getKernel().getValue().createDestinationFor(args);
		if (destination == null || acceptsDestination(destination, args)) return destination;

		((MemoryData) destination).destroy();
		return null;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The kernel decides, for the form of the destination that
	 * {@link #withDestination(MemoryBank)} hands it: the destination as given, or its view under
	 * the destination processor. A destination the processor has no view of
	 * ({@link #setDestinationProcessor it returns null}) is refused by
	 * {@link #withDestination(MemoryBank)} too, so it is not accepted. A
	 * {@link #setShortCircuit(Evaluable) short-circuit} does not evaluate into a destination,
	 * so none is accepted then.</p>
	 */
	@Override
	public boolean acceptsDestination(Object destination, Object... args) {
		if (shortCircuit != null || !(destination instanceof MemoryBank)) return false;

		MemoryBank<?> view = processDestination((MemoryBank<?>) destination);
		return view != null && getKernel().getValue().acceptsDestination(view, args);
	}

	@Override
	public void run() { evaluate(); }

	/**
	 * Issues this evaluation, with no arguments, ordered after {@code dependsOn}, and returns its
	 * completion without waiting for it.
	 *
	 * <p>This is what lets a composite chain the evaluation instead of completing it on the host.
	 * {@link org.almostrealism.hardware.OperationListRunner} issues a {@link Submittable} member
	 * after the previous member's completion and waits only where the list ends; a member that is
	 * merely {@link Runnable} costs a wait for everything issued ahead of it and then a wait for its
	 * own result, and under a batching backend (Metal) each of those waits commits the open command
	 * buffer and blocks until the GPU has run it. Such members are common: {@link Assignment#get()}
	 * returns the {@link #withDestination(MemoryBank) destination-bound} form of a value's evaluable
	 * when the value is evaluated straight into the assignment's destination.</p>
	 *
	 * <p>{@link #run()} evaluates the kernel and discards the result, so submitting this evaluation
	 * is submitting the kernel: a kernel that is itself {@link Submittable} (a
	 * {@link DestinationEvaluable}, another {@link HardwareEvaluable}, a compiled operation) is
	 * submitted with {@code dependsOn}, which the provider chains into its dispatch, and its
	 * completion is returned. The {@link #getResultProcessor() result processor} only re-views the
	 * result, so it has no part in the submission. A {@link #setShortCircuit(Evaluable) short-circuit},
	 * or a kernel that cannot be submitted, is a host evaluation with no dispatch to chain into: it
	 * waits for {@code dependsOn}, evaluates on the calling thread and returns {@code null}, because
	 * the work has already completed. That wait is not ended by an interrupt (whose status is
	 * restored afterwards), since evaluating early would read memory {@code dependsOn} has not yet
	 * produced.</p>
	 *
	 * @param dependsOn completion that must fire before the evaluation reads memory, or
	 *                  {@code null} to begin a chain
	 * @return the completion of the evaluation, or {@code null} when it was performed on the host
	 *         and has already completed
	 */
	@Override
	public Semaphore submit(Semaphore dependsOn) {
		Evaluable<T> operation = shortCircuit == null ? getKernel().getValue() : null;
		if (operation instanceof Submittable) {
			return ((Submittable) operation).submit(dependsOn);
		}

		// Uninterruptible: evaluating before dependsOn has fired would read what it has not produced
		if (dependsOn != null) dependsOn.waitForUninterruptibly();
		run();
		return null;
	}

	@Override
	public T evaluate(Object... args) {
		if (Arrays.stream(args).anyMatch(i -> i instanceof Object[])) {
			throw new IllegalArgumentException("Embedded array provided to evaluate");
		}

		return processResult(shortCircuit != null ? shortCircuit.evaluate(args) : getKernel().getValue().evaluate(args));
	}

	/**
	 * Initiates evaluation ordered after the given completion, delivering to the
	 * configured downstream; see {@link #request(Object[], Semaphore, Consumer)}.
	 *
	 * @param args      the arguments for the evaluation
	 * @param dependsOn completion this evaluation must be ordered after, or
	 *                  {@code null} when there is no dependency
	 */
	@Override
	public void request(Object[] args, Semaphore dependsOn) {
		request(args, dependsOn, downstream);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Mirrors the path {@link #requestNow(Object[], Semaphore, Consumer)} actually takes:
	 * the {@link #shortCircuit} path and the non-streaming kernel fallback both order their
	 * host evaluation after {@code dependsOn} with {@link Semaphore#onComplete(Semaphore, Runnable)}
	 * and are therefore always {@code true}, but when the kernel is a {@link StreamingEvaluable}
	 * this method forwards {@code dependsOn} to it directly without waiting itself &mdash; so the
	 * result must be that kernel's own {@link StreamingEvaluable#isDispatchBacked()}, not an
	 * unconditional {@code true}. Reporting {@code true} for a wrapped kernel that actually
	 * disregards {@code dependsOn} would let a caller such as {@code ProcessDetailsFactory} skip
	 * the dependency handling it would otherwise apply, risking a stale argument read.</p>
	 */
	@Override
	public boolean isDispatchBacked() {
		if (shortCircuit != null) {
			return true;
		}

		Evaluable<T> cev = getKernel().getValue();
		if (cev instanceof StreamingEvaluable<?>) {
			return ((StreamingEvaluable<T>) cev).isDispatchBacked();
		}

		return true;
	}

	/**
	 * Initiates evaluation ordered after the given completion. The dependency is
	 * delegated to the underlying kernel evaluable, which chains it through the
	 * provider without blocking, and the result is delivered to {@code downstream}
	 * (through the {@link #getResultProcessor() result processor}, when one is set,
	 * with the dispatch's completion passed along untouched). The kernel is reached
	 * through {@link StreamingEvaluable#request(Object[], Semaphore, Consumer)}, so a
	 * kernel shared by several wrappers serves each request without any wrapper
	 * installing itself as the kernel's downstream. The short-circuit path is a
	 * genuine host evaluation — it cannot chain the dependency into a dispatch, so it
	 * is ordered after the completion with {@link Semaphore#onComplete(Semaphore, Runnable)}
	 * instead: the evaluation runs once the dependency has completed, on the completion's
	 * callback thread, and this method does not wait for it. A kernel evaluable that is
	 * not a {@link StreamingEvaluable} (a plain host function, for example) cannot chain
	 * either, and is evaluated the same way.
	 *
	 * <p>When this instance carries an {@link #async(Executor) executor}, all of the above
	 * is issued on that executor instead of the calling thread. Either way this method
	 * never waits for a computation to finish; the only wait a request may perform is the
	 * readiness wait of the kernel's own dispatch.</p>
	 *
	 * @param args       the arguments for the evaluation
	 * @param dependsOn  completion this evaluation must be ordered after, or
	 *                   {@code null} when there is no dependency
	 * @param downstream the consumer to receive the result of this request
	 */
	@Override
	public void request(Object[] args, Semaphore dependsOn, Consumer<T> downstream) {
		if (Arrays.stream(args).anyMatch(i -> i instanceof Object[])) {
			throw new IllegalArgumentException("Embedded array provided to request");
		}

		if (executor != null) {
			executor.execute(() -> requestNow(args, dependsOn, downstream));
			return;
		}

		requestNow(args, dependsOn, downstream);
	}

	/**
	 * Performs the work described by {@link #request(Object[], Semaphore, Consumer)} on
	 * whichever thread calls it &mdash; either the caller, when no {@link #executor} is
	 * set, or the executor's own thread otherwise. A host evaluation with an outstanding
	 * {@code dependsOn} is the exception: it is deferred to that completion's callback
	 * thread via {@link Semaphore#onComplete(Semaphore, Runnable)} rather than waited for.
	 *
	 * @param args       the arguments for the evaluation
	 * @param dependsOn  completion this evaluation must be ordered after, or
	 *                   {@code null} when there is no dependency
	 * @param downstream the consumer to receive the result of this request
	 */
	private void requestNow(Object[] args, Semaphore dependsOn, Consumer<T> downstream) {
		if (shortCircuit != null) {
			Semaphore.onComplete(dependsOn, () -> downstream.accept(processResult(shortCircuit.evaluate(args))));
			return;
		}

		Evaluable<T> cev = getKernel().getValue();
		if (cev instanceof StreamingEvaluable<?>) {
			((StreamingEvaluable<T>) cev).request(args, dependsOn, processed(downstream));
			return;
		}

		// A kernel that cannot chain is completed on the host, exactly as a short-circuit is
		Semaphore.onComplete(dependsOn, () -> downstream.accept(evaluate(args)));
	}

	/**
	 * Returns the consumer to hand to the kernel evaluable so that {@code downstream}
	 * receives the kernel's result through the {@link #getResultProcessor() result
	 * processor}; a {@link CompletionConsumer} keeps receiving the dispatch's completion
	 * alongside the processed handle, so the transformation introduces no host wait.
	 *
	 * <p>When {@code downstream} is a plain {@link Consumer} (not a {@link CompletionConsumer}),
	 * it is handed a value it must be able to read immediately, exactly as {@link #evaluate(Object...)}
	 * guarantees. The kernel evaluable is still handed a {@link CompletionConsumer} here so that its
	 * dispatch is not forced to complete on the host before the request returns, but the completion is
	 * awaited before {@code downstream} is invoked, on whatever thread the kernel evaluable delivers
	 * on &mdash; matching the synchronous, same-call delivery a plain {@code Consumer} received prior
	 * to {@code resultProcessor} replacing the short-circuit for reshape/repeat wrappers, rather than
	 * silently handing it a value that may not be complete yet.</p>
	 *
	 * @param downstream the consumer to deliver to
	 * @return {@code downstream} itself when there is no result processor
	 */
	private Consumer<T> processed(Consumer<T> downstream) {
		if (resultProcessor == null) {
			return downstream;
		} else if (downstream instanceof CompletionConsumer) {
			return ((CompletionConsumer<T>) downstream).compose(this::processResult);
		}

		CompletionConsumer<T> completionConsumer = (value, completion) -> {
			if (completion != null) completion.waitFor();
			downstream.accept(processResult(value));
		};
		return completionConsumer;
	}

	@Override
	public void setDownstream(Consumer<T> consumer) {
		if (downstream != null) {
			throw new UnsupportedOperationException();
		}

		this.downstream = consumer;
	}

	@Override
	public StreamingEvaluable<T> async(Executor executor) {
		HardwareEvaluable<T> result = new HardwareEvaluable<>(ev, destination, shortCircuit, isKernel, executor);
		result.setResultProcessor(resultProcessor);
		return result;
	}

	@Override
	public int getArgsCount() {
		return ((ArgumentList) getKernel().getValue()).getArgsCount();
	}

	@Override
	public Collection<Argument<? extends T>> getChildren() {
		Evaluable ev = getKernel().getValue();

		if (ev instanceof ArgumentList) {
			return ((ArgumentList) ev).getChildren();
		}

		return Collections.emptyList();
	}

	@Override
	public void destroy() {
		Destroyable.destroy(kernel);
	}
}
