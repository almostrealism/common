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

package org.almostrealism.hardware.mem;

import io.almostrealism.concurrent.DefaultLatchSemaphore;
import io.almostrealism.error.Try;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.lifecycle.SharedResources;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.stream.Stream;

/**
 * Coordinates kernel execution by managing arguments, memory replacements, and completion notifications.
 *
 * <p>{@link AcceleratedProcessDetails} encapsulates all information needed to execute a hardware-accelerated
 * kernel, including argument gathering, memory substitution, and asynchronous result handling. It supports
 * both synchronous and asynchronous execution with listener-based completion notification.</p>
 *
 * <h2>Argument Lifecycle</h2>
 *
 * <p>Kernel arguments progress through three stages:</p>
 *
 * <h3>1. Original Arguments (Raw)</h3>
 * <p>Initial arguments provided to the kernel, which may be null if not yet available:</p>
 * <pre>{@code
 * Object[] originalArgs = new Object[3];
 * originalArgs[0] = inputData;  // Available immediately
 * originalArgs[1] = null;       // Result from async computation A
 * originalArgs[2] = null;       // Result from async computation B
 * }</pre>
 *
 * <h3>2. Replacement Processing</h3>
 * <p>When all original arguments are available, {@link MemoryReplacementManager} processes them
 * to substitute memory references:</p>
 * <pre>{@code
 * // All arguments now available
 * originalArgs[1] = resultA;
 * originalArgs[2] = resultB;
 *
 * // MemoryReplacementManager processes arguments
 * Object[] processedArgs = replacementManager.processArguments(originalArgs);
 * // Memory references may be substituted for optimization
 * }</pre>
 *
 * <h3>3. Final Arguments</h3>
 * <p>Processed arguments ready for kernel execution.</p>
 *
 * <h2>Asynchronous Result Gathering</h2>
 *
 * <p>Arguments can be set asynchronously as they become available:</p>
 * <pre>{@code
 * AcceleratedProcessDetails details = new AcceleratedProcessDetails(
 *     new Object[3], kernelSize, replacementManager, executor);
 *
 * // Set initial argument
 * details.result(0, inputData);
 *
 * // Async computations provide results when ready
 * asyncComputation1.whenComplete((result, error) -> {
 *     details.result(1, result);  // Triggers checkReady()
 * });
 *
 * asyncComputation2.whenComplete((result, error) -> {
 *     details.result(2, result);  // Triggers checkReady() again
 * });
 *
 * // When all results available, listeners are notified
 * details.whenReady(() -> executeKernel(details.getArguments()));
 * }</pre>
 *
 * <h2>Completion Notification</h2>
 *
 * <p>The {@link #whenReady(Runnable)} method registers listeners that execute when all
 * arguments are available:</p>
 * <pre>{@code
 * details.whenReady(() -> {
 *     // All arguments available
 *     Object[] args = details.getArguments();
 *     executeKernel(args, details.getKernelSize());
 * });
 *
 * // If already ready, the listener runs now on synchronous hardware; with asynchronous
 * // hardware and a readiness latch set, it runs in awaitReady() on the waiting thread.
 * // Otherwise, it waits for the remaining arguments.
 * }</pre>
 *
 * <h2>Synchronous vs Asynchronous Execution</h2>
 *
 * <p>Listener execution mode depends on {@link Hardware#isAsync()}:</p>
 *
 * <h3>Synchronous (Hardware.isAsync() = false)</h3>
 * <pre>{@code
 * // Listeners execute immediately on calling thread
 * details.result(2, lastResult);  // Last argument
 * // -> checkReady() -> notifyListeners() executes immediately
 * // -> Listeners run on current thread
 * }</pre>
 *
 * <h3>Asynchronous (Hardware.isAsync() = true)</h3>
 * <pre>{@code
 * // Listeners execute via Executor
 * details.result(2, lastResult);  // Last argument
 * // -> checkReady() -> handOffListeners() -> executor.execute(runQueuedNotification)
 * // -> Listeners run on executor thread pool
 * }</pre>
 *
 * <p>A thread that reaches {@link #awaitReady()} before an executor thread has taken the
 * listeners runs them itself instead of parking until one does; whichever thread takes them
 * first runs them, exactly once. When a {@link #setReadyLatch readiness latch} is set and the
 * arguments are already processed as {@link #whenReady(Runnable)} registers a listener, the
 * listener is not handed to the executor at all: it is left for the thread that awaits the latch,
 * which is the thread about to wait for it, so issuing a dispatch wakes no other thread.</p>
 *
 * <h2>Two-stage synchronization: readiness latch vs. completion semaphore</h2>
 *
 * <p>Because {@code apply} returns this process <em>before</em> its {@link #whenReady(Runnable)}
 * listener has run (the listener may run later on an {@link Executor} thread), two distinct
 * synchronization points are tracked. They are <em>not</em> the same event:</p>
 *
 * <ul>
 *   <li><b>Readiness latch</b> ({@link #setReadyLatch}/{@link #awaitReady()}) — a host-thread
 *       {@link DefaultLatchSemaphore} that fires once the {@code whenReady} listener has run,
 *       meaning the arguments are processed and the dispatch has been <em>issued</em>. This is an
 *       internal gate, not the operation's result.</li>
 *   <li><b>Completion semaphore</b> ({@link #setSemaphore(Semaphore)}/{@link #getSemaphore()}) —
 *       the device-completion {@link Semaphore} published by the operator dispatch, which fires
 *       once the kernel has actually <em>finished</em>. This is the operation's true completion
 *       and the handle a dependent operation chains on.</li>
 * </ul>
 *
 * <p>Under fully synchronous dispatch these two collapse to the same instant; under batched
 * (sustained) dispatch the kernel completion comes strictly after the dispatch is issued, which is
 * why the two are tracked separately. A typical caller waits for both, in order:</p>
 * <pre>{@code
 * AcceleratedProcessDetails details = operation.apply(output, args);
 * details.awaitReady();                 // dispatch has been issued
 * details.getSemaphore().waitFor();     // kernel has completed
 * }</pre>
 *
 * <h2>Memory Replacement Operations</h2>
 *
 * <p>Integration with {@link MemoryReplacementManager} provides prepare/postprocess operations:</p>
 * <pre>{@code
 * Semaphore prepared = Submittable.submit(details.getPrepareOperations(), dependsOn);
 *
 * // Execute kernel with processed arguments, ordered after the prepare copies
 * Semaphore done = executeKernel(details.getArguments(), prepared);
 *
 * // Restore original memory, ordered after the kernel
 * Submittable.submit(details.getPostprocessOperations(), done);
 * }</pre>
 *
 * @see MemoryReplacementManager
 * @see OperationList
 */
public class AcceleratedProcessDetails implements Destroyable, ConsoleFeatures {

	/** Original unprocessed arguments, potentially containing nulls for async results. */
	private Object[] originalArguments;

	/** Index of the output argument in {@link #originalArguments}; negative if the dispatch has none. */
	private int outputArgIndex;

	/** Offset of the result within the output argument. */
	private int outputOffset;

	/**
	 * Completion {@link Semaphore}s delivered with asynchronously produced arguments, indexed
	 * like {@link #originalArguments}. An entry is non-null when the producer delivered the
	 * argument via {@link #result(int, Object, Semaphore)} before the work filling it had
	 * completed; the kernel dispatch must then be ordered after that completion (by merging
	 * {@link #getArgumentCompletions()} into its {@code dependsOn}) instead of the host
	 * waiting for the argument.
	 */
	private Semaphore[] argumentCompletions;

	/** Final processed arguments after memory replacement, ready for kernel execution. */
	private Object[] arguments;

	/** Number of work items for kernel execution (global work size). */
	private int kernelSize;

	/** Manages memory substitutions and prepare/postprocess operations. */
	private MemoryReplacementManager replacementManager;

	/** Executes completion listeners asynchronously when {@link Hardware#isAsync()} is true. */
	private Executor executor;

	/**
	 * Host-thread readiness latch for the asynchronous {@link #whenReady(Runnable)} mechanism.
	 *
	 * <p>This is <em>not</em> the operation's completion. It is counted down by
	 * {@link #runListeners(List)} (on whichever thread takes the listeners: the executor via
	 * {@link #notifyListeners()}, or the waiter via {@link #runPendingListeners()}) once the
	 * {@code whenReady} listener has finished running — i.e. once the arguments have been
	 * processed and the dispatch has been issued (and the
	 * {@link #semaphore completion semaphore} has been published). Because {@code apply} returns
	 * the process before that listener runs (it may run later on an {@link Executor} thread),
	 * callers use {@link #awaitReady()} to block on this latch and guarantee the dispatch has
	 * happened before they read {@link #getSemaphore()} or issue a dependent operation.</p>
	 */
	private DefaultLatchSemaphore readyLatch;

	/**
	 * The operation's completion {@link Semaphore}, published by the operator dispatch (e.g. a
	 * {@code MetalSemaphore} or {@code CLSemaphore} backing a device event). When set it is the
	 * operation's true completion and is returned by {@link #getSemaphore()}, so callers wait on
	 * (and can chain via {@code dependsOn}) actual kernel completion rather than the host enqueue.
	 *
	 * <p>It may be {@code null} for a fully synchronous provider whose dispatch returns no device
	 * event; in that case {@link #getSemaphore()} falls back to the {@link #readyLatch}, which by
	 * the time it is read has already fired (so it behaves as an already-completed latch).</p>
	 */
	private Semaphore semaphore;

	/**
	 * The failure raised by a {@link #whenReady(Runnable)} listener, if any. When listeners run
	 * on an {@link Executor} thread, the failure would otherwise be lost there while the
	 * {@link #readyLatch} still fires; {@link #awaitReady()} rethrows it on the waiting thread
	 * so the caller never proceeds to read an output whose dispatch failed.
	 */
	private volatile Throwable listenerFailure;

	/**
	 * The terminal argument-processing failure recorded by {@link #failListeners(Throwable)} when the
	 * {@link #whenReady(Runnable)} listeners are discarded without running. This is distinct from
	 * {@link #listenerFailure}, which is <em>also</em> set when a listener runs and then throws: a
	 * {@link #whenReadyFailed(Consumer)} registration keys on this field alone, so it fires only on the
	 * discard path its contract promises and never for a listener that actually ran. Guarded by
	 * {@code this}.
	 */
	private Throwable processingFailure;

	/** Listeners to notify when all arguments are ready. */
	private List<Runnable> listeners;

	/**
	 * Whether a thread has already entered {@link #awaitReady()} and passed the point at which it
	 * runs pending listeners itself (see {@link #runPendingListeners()}). A listener registered
	 * after that point has no waiter left to run it, so {@link #whenReady(Runnable)} hands it to
	 * the {@link #executor} instead of leaving it pending. Guarded by {@code this}.
	 */
	private boolean waiterArrived;

	/**
	 * The number of hand-offs the {@link #executor} has accepted that have not yet started to run
	 * (see {@link #handOffListeners()}). While one is queued, a refused hand-off leaves the pending
	 * listeners to it instead of settling them as failed. Guarded by {@code this}.
	 */
	private int queuedNotifications;

	/**
	 * Handlers to run when the arguments can never become ready &mdash; i.e. when
	 * {@link #failListeners(Throwable)} discards the {@link #whenReady(Runnable)} listeners
	 * because processing the arguments failed, so the dispatch those listeners would issue
	 * never runs. They let a caller that holds a resource across the dispatch (a retained
	 * instruction manager) release it on this terminal-failure path, which neither the
	 * discarded listener nor its completion can do. Guarded by {@code this}.
	 */
	private List<Consumer<Throwable>> readyFailureHandlers;

	/**
	 * Release callbacks for destination buffers leased to this invocation from a
	 * per-argument reuse slot (see {@code ProcessDetailsFactory}). Run exactly once
	 * by {@link #releaseDestinationLeases()} when the invocation's full completion
	 * chain has fired, returning each buffer to its slot for the next invocation.
	 */
	private List<Runnable> destinationLeases;

	/**
	 * This invocation's reading of the cached constant argument values it binds (see
	 * {@link SharedResources}), which keeps them from being destroyed while it may still read
	 * them. This instance owns it and {@link SharedResources.Reader#end() ends} it when its
	 * resources are released, or when its dispatch will never be issued.
	 */
	private SharedResources<MemoryData>.Reader constantReads;

	/**
	 * The temporary destinations this invocation created for its arguments (see
	 * {@link #createTemporaryDestination(Evaluable, int)}). Only this instance creates them, it
	 * owns them, and it {@link #destroy() destroys} them when it is itself destroyed.
	 */
	@Owned
	private List<MemoryData> temporaryDestinations;

	/**
	 * Creates a new process details instance with the specified configuration.
	 *
	 * @param args                Original arguments (may contain nulls for async results)
	 * @param kernelSize          Number of work items for kernel execution
	 * @param replacementManager  Manages memory substitutions
	 * @param executor            Executes listeners asynchronously if {@link Hardware#isAsync()}
	 */
	public AcceleratedProcessDetails(Object[] args, int kernelSize,
									 MemoryReplacementManager replacementManager,
									 Executor executor) {
		this(args, kernelSize, -1, 0, replacementManager, executor);
	}

	/**
	 * Creates a new process details instance that records where the dispatch's result is found.
	 *
	 * <p>The output location is a property of the compiled instructions the dispatch is bound to.
	 * Recording it here, rather than having the caller look it up separately, means a caller reading
	 * the result uses the location of the instructions this dispatch actually ran, even when those
	 * instructions are evicted and replaced on another thread while the dispatch is in flight.</p>
	 *
	 * @param args                Original arguments (may contain nulls for async results)
	 * @param kernelSize          Number of work items for kernel execution
	 * @param outputArgIndex      Index of the output argument in {@code args}; negative if none
	 * @param outputOffset        Offset of the result within the output argument
	 * @param replacementManager  Manages memory substitutions
	 * @param executor            Executes listeners asynchronously if {@link Hardware#isAsync()}
	 */
	public AcceleratedProcessDetails(Object[] args, int kernelSize,
									 int outputArgIndex, int outputOffset,
									 MemoryReplacementManager replacementManager,
									 Executor executor) {
		this.originalArguments = args;
		this.outputArgIndex = outputArgIndex;
		this.outputOffset = outputOffset;
		this.argumentCompletions = new Semaphore[args.length];
		this.kernelSize = kernelSize;
		this.replacementManager = replacementManager;
		this.executor = executor;
		this.listeners = new ArrayList<>();
		this.readyFailureHandlers = new ArrayList<>();
	}

	/**
	 * Returns the replacement copies that run before kernel execution (originals into
	 * temporary buffers), each chaining on a {@link Semaphore} via
	 * {@link io.almostrealism.concurrent.Submittable#submit(Semaphore)}.
	 *
	 * @return the prepare copies
	 */
	public List<Submittable> getPrepareOperations() { return replacementManager.getPrepareOperations(); }

	/**
	 * Returns the replacement copies that run after kernel execution (temporary buffers
	 * back into originals), each chaining on a {@link Semaphore} via
	 * {@link io.almostrealism.concurrent.Submittable#submit(Semaphore)}.
	 *
	 * @return the postprocess copies
	 */
	public List<Submittable> getPostprocessOperations() { return replacementManager.getPostprocessOperations(); }

	/**
	 * Returns true if there are no memory replacements to perform.
	 *
	 * @return true if no replacements needed, false otherwise
	 */
	public boolean isEmpty() { return replacementManager.isEmpty(); }

	/**
	 * Returns the operation's completion {@link Semaphore} — the {@link #semaphore} published by
	 * the operator dispatch (a {@code MetalSemaphore}, a {@code CLSemaphore}, or another device
	 * event). It is valid once {@link #awaitReady()} has returned, which {@code apply} ensures
	 * before handing the process back.
	 *
	 * <p>When the provider published no completion (a fully synchronous dispatch), this falls back
	 * to the host {@link #readyLatch}; because {@code awaitReady} has already returned, that latch
	 * has fired, so waiting on it returns immediately.</p>
	 *
	 * @return the completion semaphore, or the already-fired readiness latch as a fallback
	 */
	public Semaphore getSemaphore() {
		return semaphore != null ? semaphore : readyLatch;
	}

	/**
	 * Blocks on the {@link #readyLatch} until this operation's arguments have been processed and
	 * the dispatch has been issued — i.e. until {@link #setSemaphore(Semaphore)} has been called
	 * with the operator's completion. This is an internal readiness gate, <em>not</em> the
	 * operation's completion; {@code apply} waits on it before returning so the completion from
	 * {@link #getSemaphore()} is available, and so a chained dependent operation is issued after
	 * the one it depends on.
	 *
	 * <p>An interrupt does not end the wait early: until the latch fires,
	 * {@link #getSemaphore()} would return the unfired latch rather than the dispatch's
	 * completion, letting a caller chain or wait on work that has not been issued. The
	 * interrupt status is restored once the dispatch has been issued.</p>
	 *
	 * <p>A listener that is ready to run but has not yet been taken by the {@link #executor} is
	 * run here, on the waiting thread (see {@link #runPendingListeners()}), so the wait does not
	 * depend on an executor thread being scheduled.</p>
	 *
	 * @throws HardwareException if a {@link #whenReady(Runnable)} listener failed, with that
	 *                           failure as its cause
	 */
	public void awaitReady() {
		runPendingListeners();
		if (readyLatch != null) readyLatch.waitForUninterruptibly();

		Throwable failure = listenerFailure;
		if (failure != null) {
			throw new HardwareException("Dispatch failed before completion", failure);
		}
	}

	/**
	 * Sets the host-thread {@link #readyLatch readiness latch} that {@link #awaitReady()} blocks
	 * on. It is counted down by {@link #runListeners(List)} once the {@link #whenReady(Runnable)}
	 * listener has run, on whichever thread took it, and the dispatch has been issued.
	 *
	 * @param readyLatch the readiness latch to set
	 */
	public void setReadyLatch(DefaultLatchSemaphore readyLatch) { this.readyLatch = readyLatch; }

	/**
	 * Sets the operation's completion {@link Semaphore}, as published by the operator dispatch.
	 * When non-null this is returned by {@link #getSemaphore()} so callers wait on (and can chain)
	 * actual kernel completion rather than the host {@link #readyLatch readiness latch}.
	 *
	 * @param semaphore the operator's completion semaphore, or null for a synchronous provider
	 */
	public void setSemaphore(Semaphore semaphore) {
		this.semaphore = semaphore;
	}

	/**
	 * Records a release callback for a destination buffer leased to this invocation
	 * from a per-argument reuse slot.
	 *
	 * @param release returns the leased buffer to its slot; run once by
	 *                {@link #releaseDestinationLeases()}
	 */
	public synchronized void addDestinationLease(Runnable release) {
		if (destinationLeases == null) {
			destinationLeases = new ArrayList<>();
		}

		destinationLeases.add(release);
	}

	/**
	 * Returns true when this invocation holds leased destination buffers that must be
	 * released once its completion chain has fired.
	 *
	 * @return true when {@link #addDestinationLease(Runnable)} has been called
	 */
	public synchronized boolean hasDestinationLeases() {
		return destinationLeases != null && !destinationLeases.isEmpty();
	}

	/**
	 * Takes ownership of this invocation's reading of cached constant argument values, which
	 * this instance ends once its completion chain has fired ({@link #releaseResources()}) or
	 * once its dispatch will never be issued ({@link #whenReadyFailed(Consumer)}).
	 *
	 * @param invocation the reading, already {@link SharedResources.Reader#bind bound}
	 * @throws IllegalStateException if this instance already holds a reading
	 */
	public synchronized void readConstants(SharedResources<MemoryData>.Reader invocation) {
		if (constantReads != null) {
			throw new IllegalStateException("The invocation already reads cached constants");
		}

		constantReads = invocation;
	}

	/**
	 * Ends the reading of cached constant values this instance holds, if any, exactly once.
	 * Safe to call only when nothing can still read those values.
	 */
	private void endConstantReads() {
		SharedResources<MemoryData>.Reader reads;

		synchronized (this) {
			reads = constantReads;
			constantReads = null;
		}

		if (reads != null) reads.end();
	}

	/**
	 * Creates a temporary destination of {@code size} elements for one of this invocation's
	 * arguments, with {@link Evaluable#createDestination(int)}. The destination holds the
	 * argument's value for this dispatch alone, or is a staging output that is copied out to the
	 * caller's own output bank, so nothing outside this invocation refers to it: this instance
	 * creates it, owns it, and destroys it when it is itself {@link #destroy() destroyed}. An
	 * output handed back to the caller of an evaluation is not created here, since the caller may
	 * still read it after completion.
	 *
	 * @param evaluable the argument's evaluable, which allocates the destination
	 * @param size      the number of elements the destination holds
	 * @return the destination, to bind as the argument's memory
	 */
	public MemoryData createTemporaryDestination(Evaluable<?> evaluable, int size) {
		return recordTemporaryDestination((MemoryData) evaluable.createDestination(size));
	}

	/**
	 * Creates a temporary destination for the result of an argument that is evaluated ahead of
	 * this invocation's dispatch, with {@link Evaluable#createDestinationFor(Object...)}: the
	 * memory the evaluation would otherwise allocate for itself. As with
	 * {@link #createTemporaryDestination(Evaluable, int)}, this instance creates it, owns it, and
	 * destroys it when it is itself destroyed.
	 *
	 * @param evaluable the argument's evaluable, which allocates the destination
	 * @param args      the arguments the evaluation receives
	 * @return the destination, or {@code null} when the evaluable provides none
	 */
	public MemoryData createTemporaryDestinationFor(Evaluable<?> evaluable, Object[] args) {
		return recordTemporaryDestination((MemoryData) evaluable.createDestinationFor(args));
	}

	/**
	 * Records a destination one of the {@code createTemporaryDestination} methods just created,
	 * so that {@link #destroy()} destroys it.
	 *
	 * @param destination the destination just created, or {@code null}
	 * @return {@code destination}
	 */
	private synchronized MemoryData recordTemporaryDestination(MemoryData destination) {
		if (destination == null) return null;
		if (temporaryDestinations == null) temporaryDestinations = new ArrayList<>();
		temporaryDestinations.add(destination);
		return destination;
	}

	/**
	 * Returns true when this invocation has created temporary destinations that
	 * {@link #destroy()} will destroy.
	 *
	 * @return whether there are temporary destinations
	 */
	private synchronized boolean hasTemporaryDestinations() {
		return temporaryDestinations != null && !temporaryDestinations.isEmpty();
	}

	/**
	 * Returns true when this invocation holds anything that must be released once its
	 * completion chain has fired: leased destination buffers, a reading of cached constant
	 * values, temporary destinations it created, or temporary replacement buffers created for
	 * its arguments.
	 *
	 * @return true when {@link #destroy()} has something to release
	 */
	public boolean hasResources() {
		return hasDestinationLeases() || hasConstantReads() || hasTemporaryDestinations() || !isEmpty();
	}

	/**
	 * Returns whether this instance holds a reading of cached constant values that has not ended.
	 *
	 * @return true when {@link #readConstants} was called and the reading has not been ended
	 */
	private synchronized boolean hasConstantReads() {
		return constantReads != null;
	}

	/**
	 * Releases the leased destination buffers ({@link #releaseDestinationLeases()}), ends its
	 * reading of cached constant values ({@link #readConstants}), and releases the
	 * temporary buffers its arguments were replaced with
	 * ({@link MemoryReplacementManager#releaseTemporaries()}). The same condition applies as
	 * for {@link #releaseDestinationLeases()}: call only once the completion from
	 * {@link #getSemaphore()} has fired.
	 *
	 * <p>Every phase is always attempted: destination-lease callbacks are arbitrary
	 * {@link Runnable}s and may throw, but a failure returning a lease must not leave the
	 * temporary replacement buffers unreleased (nor vice versa). The first failure from any
	 * phase is rethrown once all have run, with any later ones attached to it as suppressed.</p>
	 */
	public void releaseResources() {
		Try.runAll(List.<Runnable>of(this::releaseDestinationLeases, this::endConstantReads,
				replacementManager::releaseTemporaries));
	}

	/**
	 * Destroys this invocation: everything {@link #releaseResources()} releases, and the
	 * temporary destinations it created ({@link #createTemporaryDestination(Evaluable, int)}).
	 * Call only once the completion from {@link #getSemaphore()} has fired, since nothing may read
	 * or write that memory after. Destroying an instance that was already destroyed releases
	 * nothing further. Both are always attempted, with the failure aggregation of
	 * {@link Try#runAll(Iterable)}.
	 *
	 * <p>The owned temporary destinations are detached and destroyed first, before
	 * {@link #releaseResources()} runs, so a destination recorded while that release is in
	 * progress belongs to a new list and is not destroyed by this call while its creator may
	 * still be using it.</p>
	 */
	@Override
	public void destroy() {
		Try.runAll(List.<Runnable>of(() -> Destroyable.super.destroy(), this::releaseResources));
	}

	/**
	 * Releases everything this invocation holds after its dispatch failed before publishing a
	 * completion.
	 *
	 * <p>Work submitted before the failure may still be running against the leased and
	 * temporary buffers, and no completion reaches a caller who could wait for it. It is
	 * therefore waited for here, actively, before anything is released: a passive callback is
	 * not enough, because a backend that batches dispatches (Metal) only settles a pending
	 * dispatch once something commits its command buffer, and on this path nothing else will.
	 * This host wait happens only when a dispatch has failed.</p>
	 *
	 * @param failure  the dispatch failure; a failure of the in-flight work or of the release
	 *                 is attached to it as suppressed rather than replacing it
	 * @param inflight the latest work submitted before the failure, or {@code null} if none
	 */
	public void releaseResourcesAfterFailure(Throwable failure, Semaphore inflight) {
		if (!hasResources()) return;

		if (inflight != null) inflight.waitForSettled(failure);

		try {
			destroy();
		} catch (RuntimeException | Error releaseFailure) {
			if (releaseFailure != failure) failure.addSuppressed(releaseFailure);
		}
	}

	/**
	 * Releases every leased destination buffer back to its reuse slot, exactly once.
	 *
	 * <p>Safe to call only when nothing can still read or write the leased buffers —
	 * in practice, when the completion from {@link #getSemaphore()} has fired, since
	 * that is adopted from the end of the kernel/copy-back/copy-out chain. If this is
	 * never called (an invocation that failed before dispatch), the leased slots stay
	 * checked out and later invocations simply allocate fresh buffers.</p>
	 *
	 * <p><b>Former lock-ordering hazard.</b> This method acquires the instance monitor and is
	 * invoked from the device-completion callback — on the Metal backend, the command-completion
	 * pool. {@link #notifyListeners()} used to hold that same monitor for the entire duration of a
	 * listener, including a listener that synchronously blocks awaiting device completion; when the
	 * completion being awaited was the very one whose callback runs this method, the
	 * completion-pool thread would block on the monitor while the holder waited for that
	 * completion — a hard deadlock that appeared only under concurrent multi-channel dispatch
	 * (invisible in small single-op tests). {@link #notifyListeners()} now releases the monitor
	 * before running listeners, and its callers {@link #checkReady()} and {@link #whenReady(Runnable)}
	 * likewise release it before invoking {@link #notifyListeners()} instead of holding it
	 * reentrantly across the call, which removes this hazard on both the synchronous and
	 * asynchronous dispatch paths; the lease/reuse mechanism remains disabled by default via
	 * {@code ProcessDetailsFactory.enableDestinationReuse} ({@code AR_HARDWARE_DESTINATION_REUSE})
	 * pending verification that re-enabling it is safe.</p>
	 */
	public void releaseDestinationLeases() {
		List<Runnable> leases;

		synchronized (this) {
			leases = destinationLeases;
			destinationLeases = null;
		}

		Try.runAll(leases);
	}

	/**
	 * Returns the processed arguments as a typed array.
	 *
	 * @param generator Function to create the array of the desired type
	 * @param <A>       Array element type
	 * @return Typed array of processed arguments
	 */
	public <A> A[] getArguments(IntFunction<A[]> generator) {
		return Stream.of(getArguments()).toArray(generator);
	}

	/**
	 * Returns the processed arguments ready for kernel execution, or null if not yet ready.
	 *
	 * @return the processed arguments array, or null
	 */
	public Object[] getArguments() { return arguments; }

	/**
	 * Returns the original unprocessed arguments, potentially containing nulls.
	 *
	 * @return the original arguments array
	 */
	public Object[] getOriginalArguments() { return originalArguments; }

	/**
	 * Returns the original argument that receives this dispatch's result. A kernel's output
	 * argument is always {@link MemoryData}, so the untyped argument slot is narrowed here,
	 * once, rather than by every caller that reads the result.
	 *
	 * @return the output argument
	 * @throws IllegalStateException if the dispatch has no output argument
	 */
	public MemoryData getOutputArgument() {
		if (outputArgIndex < 0) {
			throw new IllegalStateException("The dispatch has no output argument");
		}

		return (MemoryData) originalArguments[outputArgIndex];
	}

	/**
	 * Returns the offset of this dispatch's result within its {@link #getOutputArgument() output argument}.
	 *
	 * @return the output offset
	 */
	public int getOutputOffset() { return outputOffset; }

	/**
	 * Returns the number of work items for kernel execution (global work size).
	 *
	 * @return the kernel size
	 */
	public int getKernelSize() { return kernelSize; }

	/**
	 * Notifies all registered listeners that arguments are ready.
	 *
	 * <p>Executes each listener and counts down the {@link #readyLatch readiness latch} (if set)
	 * after each execution. The pending listeners are captured and cleared under the instance
	 * monitor, but the monitor is released before any listener runs.</p>
	 *
	 * <p>A listener may synchronously await device completion (directly, or transitively through a
	 * nested {@code request()} call chained as an argument of a dependent kernel). Device
	 * completion is frequently delivered by a callback that itself needs this same monitor (notably
	 * {@link #releaseDestinationLeases()}, and any completion-driven {@code result()} call on this
	 * instance) — running listeners while still holding the monitor would block that callback behind
	 * the very listener that is waiting for it, a hard deadlock. Capturing and clearing the listener
	 * list under a short-lived lock keeps concurrent notification safe without holding the monitor
	 * across listener execution.</p>
	 */
	private void notifyListeners() {
		runListeners(takeListeners());
	}

	/**
	 * Runs, on the calling thread, the listeners that are ready to run but have not yet been
	 * taken by the {@link #executor}. Called by {@link #awaitReady()}.
	 *
	 * <p>Every caller of {@code AcceleratedOperation.apply} waits in {@link #awaitReady()} for the
	 * listener that issues the dispatch to have run. If the waiting thread left it to an
	 * {@link #executor} thread, it would do nothing but wait while that thread is woken to issue
	 * the dispatch and then wakes the waiter in turn &mdash; two cross-thread hand-offs, each
	 * costing far more than issuing a small kernel. So listeners that are ready when
	 * {@link #whenReady(Runnable)} registers them are never handed to the executor (see
	 * {@link #checkReady(boolean)}), and run here; listeners made ready later, by an argument
	 * delivered on another thread, are handed to the executor in case the waiter is already
	 * blocked, and whichever thread takes them first runs them while the other finds none left.
	 * Listeners taken here run exactly as on the executor, outside this instance's monitor,
	 * recording a failure for {@link #awaitReady()} to report and counting down the
	 * {@link #readyLatch readiness latch}.</p>
	 *
	 * <p>Nothing is run before the arguments have been processed, since a listener must never see
	 * them otherwise (they are then still being delivered, and the delivering thread hands the
	 * listeners to the executor once the last arrives). Nothing is run when no readiness latch is
	 * set, since {@link #awaitReady()} then does not wait for the listeners at all. Nothing is run
	 * on an interrupted thread either: the listeners still pending are handed to the executor
	 * instead, and the thread waits for it, since {@link #whenReady(Runnable)} leaves listeners
	 * that are ready when it registers them to the waiter rather than to the executor. If the
	 * executor refuses them, they can never run, so they are settled with that refusal (see
	 * {@link #failListeners(Throwable)}) for {@link #awaitReady()} to report.</p>
	 *
	 * <p>Whatever happens here, the waiter is recorded as having arrived (see
	 * {@link #waiterArrived}), so a listener registered from now on is handed to the executor
	 * rather than left for a waiter that has already passed this point.</p>
	 */
	private void runPendingListeners() {
		if (readyLatch == null) return;

		List<Runnable> pending = null;
		boolean handOff = false;

		synchronized (this) {
			waiterArrived = true;
			if (arguments == null) return;

			if (Thread.currentThread().isInterrupted()) {
				handOff = !listeners.isEmpty();
			} else {
				pending = takeListeners();
			}
		}

		// Outside the monitor, which no listener may run under (see notifyListeners)
		if (handOff) handOffListeners();

		if (pending == null) return;

		try {
			runListeners(pending);
		} catch (RuntimeException | Error e) {
			// Recorded by runListeners; awaitReady reports it as it reports an executor's failure
		}
	}

	/**
	 * Hands the pending listeners to the {@link #executor}, which runs them unless another thread
	 * takes them first. Must be called without holding the instance monitor.
	 *
	 * <p>If the executor refuses the task, the listeners can never run: nothing else is going to
	 * take them, and a thread in {@link #awaitReady()} would wait for them forever. Any still
	 * pending are therefore settled with the refusal (see {@link #failListeners(List, Throwable)}),
	 * which counts the {@link #readyLatch readiness latch} down, records the refusal for
	 * {@link #awaitReady()} to report and runs the {@link #whenReadyFailed(Consumer)} handlers.
	 * The refusal is not rethrown: {@link #awaitReady()} is where it is reported.</p>
	 *
	 * <p>The listeners are settled that way only when no earlier hand-off the executor accepted is
	 * still waiting to run (see {@link #queuedNotifications}). An executor can accept one task and
	 * refuse the next while the first is still queued, as one that is shut down in between does;
	 * the queued task will run the listeners, so failing them here would abandon a dispatch that
	 * is still going to be issued.</p>
	 *
	 * <p>Whatever the executor does with the task, a failure of the listeners it runs never
	 * reaches the caller of this method. An executor that runs the task on the calling thread
	 * propagates such a failure out of {@code execute}; it has already been recorded by
	 * {@link #runListeners(List)} for {@link #awaitReady()} to report, exactly as when the task
	 * runs on an executor thread, so it is not rethrown here. That keeps a waiter whose pending
	 * listeners are handed off on an interrupt (see {@link #runPendingListeners()}) on its path to
	 * the wait and to {@link #awaitReady()}'s report. Nor is it treated as a refusal, even when it
	 * is a {@link RejectedExecutionException}: the started task has already decremented
	 * {@link #queuedNotifications}. A failure of {@code execute} itself, for a task that never
	 * started, other than a refusal is rethrown, with the hand-off no longer counted as queued.</p>
	 *
	 * <p>Before such a failure is rethrown, the pending listeners are settled with it exactly as
	 * with a refusal if a waiter has already arrived (see {@link #waiterArrived}) and no accepted
	 * hand-off is still queued: no thread is left to take them, so a waiter blocked in
	 * {@link #awaitReady()} would otherwise wait forever and the {@link #whenReadyFailed(Consumer)}
	 * handlers would never run. Before a waiter arrives they are left pending, since the waiter
	 * runs them itself when it gets there.</p>
	 */
	private void handOffListeners() {
		AtomicBoolean started = new AtomicBoolean();

		synchronized (this) {
			queuedNotifications++;
		}

		try {
			executor.execute(() -> runQueuedNotification(started));
		} catch (RuntimeException | Error e) {
			boolean refusal = e instanceof RejectedExecutionException;
			List<Runnable> stranded;

			synchronized (this) {
				if (started.get()) return;

				queuedNotifications--;
				boolean settle = (refusal || waiterArrived) && queuedNotifications == 0;
				stranded = settle ? takeListeners() : List.of();
			}

			if (!stranded.isEmpty()) failListeners(stranded, e);
			if (!refusal) throw e;
		}
	}

	/**
	 * Runs on the {@link #executor} for a hand-off it accepted (see {@link #handOffListeners()}):
	 * records that the hand-off has started and is no longer queued, and runs the listeners still
	 * pending, taking them under the same monitor so that a hand-off refused from now on settles
	 * exactly those this task did not take.
	 *
	 * @param started set, under the instance monitor, once this task has started, so that the
	 *                hand-off that submitted it never treats an exception the task itself raised
	 *                as a refusal
	 */
	private void runQueuedNotification(AtomicBoolean started) {
		List<Runnable> pending;

		synchronized (this) {
			started.set(true);
			queuedNotifications--;
			pending = takeListeners();
		}

		runListeners(pending);
	}

	/**
	 * Captures and clears the pending listeners under the instance monitor, so each listener is
	 * taken by exactly one thread.
	 *
	 * @return the listeners that were pending, possibly none
	 */
	private synchronized List<Runnable> takeListeners() {
		List<Runnable> pending = new ArrayList<>(listeners);
		listeners.clear();
		return pending;
	}

	/**
	 * Runs the given listeners in order on the calling thread, which must not hold the instance
	 * monitor (see {@link #notifyListeners()}). The {@link #readyLatch readiness latch} is counted
	 * down once for each listener that runs, whether or not it completes normally. Every listener
	 * runs even when an earlier one fails, since these listeners have been taken and no other
	 * thread will run them; the first failure is recorded for {@link #awaitReady()} to rethrow and
	 * is rethrown here once all of them have run.
	 *
	 * @param pending the listeners to run
	 */
	private void runListeners(List<Runnable> pending) {
		Throwable failure = null;

		for (Runnable r : pending) {
			try {
				r.run();
			} catch (RuntimeException | Error e) {
				if (failure == null) {
					failure = e;
					listenerFailure = e;
				}
			} finally {
				if (readyLatch != null) {
					readyLatch.countDown();
				}
			}
		}

		if (failure instanceof RuntimeException) {
			throw (RuntimeException) failure;
		} else if (failure != null) {
			throw (Error) failure;
		}
	}

	/**
	 * Settles the pending listeners with {@code failure} instead of running them: the failure is
	 * recorded for {@link #awaitReady()} to rethrow, and the {@link #readyLatch readiness latch}
	 * is counted down once for each listener discarded, exactly as {@link #notifyListeners()}
	 * counts it down for a listener that throws.
	 *
	 * @param failure the failure that prevents the listeners from running
	 */
	private void failListeners(Throwable failure) {
		failListeners(takeListeners(), failure);
	}

	/**
	 * Settles {@code pending}, listeners already taken from this instance, with {@code failure}
	 * instead of running them, exactly as {@link #failListeners(Throwable)} settles the
	 * listeners it takes. A failure to release the cached constants this instance reads is
	 * attached to {@code failure} as suppressed, so that the handlers always run.
	 *
	 * <p>Only that reading is ended here, because only the kernel that will never run reads the
	 * constants. The temporary and leased destinations are not released: the evaluations of the
	 * other arguments may already have been requested, and may still be writing into them.</p>
	 *
	 * @param pending the taken listeners that will never run
	 * @param failure the failure that prevents them from running
	 */
	private void failListeners(List<Runnable> pending, Throwable failure) {
		List<Consumer<Throwable>> handlers;
		synchronized (this) {
			listenerFailure = failure;
			processingFailure = failure;
			handlers = readyFailureHandlers;
			readyFailureHandlers = new ArrayList<>();
		}

		if (readyLatch != null) {
			pending.forEach(r -> readyLatch.countDown());
		}

		Try.runAfterFailure(failure, this::endConstantReads);
		handlers.forEach(h -> h.accept(failure));
	}

	/**
	 * Runs a request for the argument at the given index on a thread where nothing else would
	 * receive its failure. If the request fails before the argument is delivered, the argument never
	 * will be, so the {@link #whenReady(Runnable)} listeners are discarded and the failure is settled
	 * in their place (see {@link #failListeners(List, Throwable)}): {@link #awaitReady()} reports it
	 * instead of waiting forever.
	 *
	 * <p>A failure raised after the argument was delivered, or after another failure has been
	 * settled, does not decide whether the arguments become ready, and is rethrown.</p>
	 *
	 * @param index   the index of the requested argument (0-based)
	 * @param request the request, which delivers the argument through
	 *                {@link #result(int, Object, Semaphore)}
	 */
	public void request(int index, Runnable request) {
		try {
			request.run();
		} catch (RuntimeException | Error e) {
			List<Runnable> pending;

			synchronized (this) {
				if (originalArguments[index] != null || processingFailure != null) throw e;

				// Recorded with the listeners taken, so one registered later finds the failure
				processingFailure = e;
				pending = takeListeners();
			}

			failListeners(pending, e);
		}
	}

	/**
	 * Registers a handler to run if the arguments can never become ready and the
	 * {@link #whenReady(Runnable)} listeners are therefore discarded rather than run (see
	 * {@link #failListeners(Throwable)}). Unlike a {@code whenReady} listener, which runs only
	 * on success, this fires only on that terminal-failure path &mdash; so a caller holding a
	 * resource across the dispatch can release it when the dispatch will never be issued. If the
	 * failure has already been recorded when this is called, the handler runs immediately.
	 *
	 * <p>A successful dispatch never invokes the handler; its caller releases such resources when
	 * the dispatch's completion settles instead. A {@code whenReady} listener that runs and then
	 * throws is also not this path &mdash; that failure surfaces to the listener itself.</p>
	 *
	 * @param handler the handler to run with the failure that prevented the dispatch
	 */
	public void whenReadyFailed(Consumer<Throwable> handler) {
		Throwable failure;
		synchronized (this) {
			if (processingFailure == null) {
				readyFailureHandlers.add(handler);
				return;
			}
			failure = processingFailure;
		}

		handler.accept(failure);
	}

	/**
	 * Checks if all arguments are ready and triggers listener notification if so.
	 *
	 * <p>If all arguments are available (no nulls in originalArguments), this method:
	 * <ol>
	 * <li>Processes arguments via {@link MemoryReplacementManager#processArguments}</li>
	 * <li>Notifies listeners either synchronously or asynchronously based on {@link Hardware#isAsync()}</li>
	 * </ol>
	 *
	 * <p>The readiness check and argument processing are performed under the instance
	 * monitor for atomicity, but that monitor is released before {@link #notifyListeners()}
	 * is invoked &mdash; including on the synchronous ({@code Hardware.isAsync() == false})
	 * path, where it would otherwise still be held by this method for the whole duration of
	 * listener execution, reintroducing the same deadlock hazard {@link #notifyListeners()}
	 * itself already avoids.</p>
	 *
	 * <p>If argument processing fails, the listeners can never run, so the failure is settled
	 * in their place (see {@link #failListeners(Throwable)}) before it is rethrown: otherwise
	 * a thread in {@link #awaitReady()} would wait for a dispatch that will never be issued,
	 * and the failure would be lost on whichever thread delivered the last argument.</p>
	 */
	protected void checkReady() {
		checkReady(true);
	}

	/**
	 * Checks if all arguments are ready and, if so, processes them and has the listeners run,
	 * as described for {@link #checkReady()}.
	 *
	 * <p>With asynchronous hardware, {@code handOff} decides who runs the listeners. When it is
	 * true they are handed to the {@link #executor}, which is required whenever the thread that
	 * waits for them may already be blocked in {@link #awaitReady()}: an argument delivered by
	 * {@link #result(int, Object, Semaphore)} on another thread is that case. When it is false they
	 * are left pending for the thread that awaits the {@link #readyLatch readiness latch}, which
	 * runs them in {@link #awaitReady()} (see {@link #runPendingListeners()}). That is what
	 * {@link #whenReady(Runnable)} does when the latch is set, since the thread registering the
	 * listener is the one about to wait for it; handing them to the executor as well would cost
	 * every dispatch a task that wakes an executor thread only to find nothing left to run, and,
	 * when that thread takes the listener first, would park the waiter until it is woken again.
	 * Nothing is handed over while no listener is registered either, which is the case when the
	 * last argument is delivered while the invocation is still being constructed: a listener
	 * registered afterwards is handled by the check {@link #whenReady(Runnable)} makes itself.</p>
	 *
	 * <p>A listener is left to the waiter only while no waiter has yet passed the point in
	 * {@link #awaitReady()} where it runs pending listeners (see {@link #waiterArrived}). That is
	 * decided under the same monitor in which the arguments are processed, so either the waiter
	 * arrives afterwards and finds the arguments processed and the listener pending, or it has
	 * already arrived and the listener is handed to the executor; it is never left unconsumed.</p>
	 *
	 * @param handOff whether listeners ready to run are handed to the {@link #executor} on
	 *                asynchronous hardware even before a waiter has arrived, rather than left
	 *                for the thread about to await the latch
	 */
	private void checkReady(boolean handOff) {
		boolean pending;
		boolean noWaiterToRun;

		synchronized (this) {
			noWaiterToRun = readyLatch == null || waiterArrived;
			if (!isReady()) return;

			if (arguments == null) {
				try {
					arguments = replacementManager.processArguments(originalArguments);
				} catch (RuntimeException | Error e) {
					failListeners(e);
					throw e;
				}
			}

			pending = !listeners.isEmpty();
		}

		if (!Hardware.getLocalHardware().isAsync()) {
			notifyListeners();
		} else if ((handOff || noWaiterToRun) && pending) {
			// With no listener registered there is nothing to hand over: whenReady checks again
			handOffListeners();
		}
	}

	/**
	 * Returns true if all original arguments are available (no null values).
	 *
	 * @return true if all arguments are ready for processing, false otherwise
	 */
	public boolean isReady() {
		return Stream.of(originalArguments).noneMatch(Objects::isNull);
	}

	/**
	 * Sets an asynchronous result for the specified argument index.
	 *
	 * <p>This method is called when an async computation completes and provides its result.
	 * After setting the result, it checks if all arguments are now available and triggers
	 * listener notification if so.</p>
	 *
	 * @param index  the argument index to set (0-based)
	 * @param result the result value to set at the specified index
	 * @throws IllegalArgumentException if a result has already been set for this index
	 * @throws IllegalStateException    if all arguments are already available
	 */
	public void result(int index, Object result) {
		result(index, result, null);
	}

	/**
	 * Sets an asynchronous result for the specified argument index along with the completion of
	 * the work producing it. When {@code completion} is non-null the argument's contents are not
	 * yet valid; the caller of {@link #getArguments()} must order the kernel after every
	 * completion in {@link #getArgumentCompletions()} (typically by merging them into the
	 * dispatch's {@code dependsOn}) rather than reading the argument on the host first.
	 *
	 * @param index      the argument index to set (0-based)
	 * @param result     the result value to set at the specified index
	 * @param completion the completion of the work filling {@code result}, or {@code null}
	 *                   when the value is already complete
	 * @throws IllegalArgumentException if a result has already been set for this index
	 * @throws IllegalStateException    if all arguments are already available
	 */
	public void result(int index, Object result, Semaphore completion) {
		if (result == null) {
			throw new IllegalArgumentException("Null result for argument index " + index +
					"; a null argument can never satisfy readiness, so accepting it would " +
					"leave this process waiting forever");
		} else if (originalArguments[index] != null) {
			throw new IllegalArgumentException("Duplicate result for argument index " + index);
		} else if (isReady()) {
			throw new IllegalStateException("Received result when details are already available");
		}

		argumentCompletions[index] = completion;
		originalArguments[index] = result;

		// TODO  This check should not block the
		// TODO  return of the results method
		checkReady();
	}

	/**
	 * Returns the completions of any asynchronously produced arguments that were delivered
	 * before their contents were valid (see {@link #result(int, Object, Semaphore)}). The
	 * kernel dispatch must be ordered after all of them. The list is safe to read from a
	 * {@link #whenReady(Runnable)} listener, since every delivery precedes the readiness
	 * notification.
	 *
	 * @return the non-null argument completions, possibly empty
	 */
	public List<Semaphore> getArgumentCompletions() {
		List<Semaphore> completions = new ArrayList<>();
		for (Semaphore s : argumentCompletions) {
			if (s != null) completions.add(s);
		}
		return completions;
	}

	/**
	 * Registers a listener to be notified when all arguments are ready.
	 *
	 * <p>If all arguments are already available, the listener runs on the calling thread when
	 * hardware is synchronous. With asynchronous hardware it is left for the thread that awaits
	 * the {@link #setReadyLatch readiness latch} to run in {@link #awaitReady()} when a latch is
	 * set and no thread has yet entered {@link #awaitReady()}, and is otherwise handed to the
	 * {@link #executor} (see {@link #checkReady(boolean)}).
	 * Otherwise, the listener is queued and will execute when the last argument
	 * is provided via {@link #result(int, Object)}.</p>
	 *
	 * <p>If a failure has already settled that the arguments can never become ready, the listener is
	 * discarded, as those registered before the failure were, and {@link #awaitReady()} reports the
	 * failure.</p>
	 *
	 * @param r the listener to execute when all arguments are ready
	 */
	public void whenReady(Runnable r) {
		Throwable failure;

		synchronized (this) {
			failure = processingFailure;
			if (failure == null) this.listeners.add(r);
		}

		if (failure == null) {
			checkReady(false);
		} else {
			failListeners(List.of(r), failure);
		}
	}

	/**
	 * Returns the console for logging hardware-related messages.
	 *
	 * @return the hardware console
	 */
	@Override
	public Console console() { return Hardware.console; }
}
