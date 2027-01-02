/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.hardware;

import io.almostrealism.code.OperationAdapter;
import io.almostrealism.concurrent.CompletionConsumer;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.streams.LatchSemaphore;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Provider;
import io.almostrealism.streams.StreamingEvaluable;
import io.almostrealism.uml.Named;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.mem.AcceleratedProcessDetails;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.jocl.CLException;

import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * An {@link Evaluable} wrapper that writes results directly into a pre-allocated {@link MemoryBank} destination.
 *
 * <p>{@link DestinationEvaluable} wraps another evaluable, intercepting its output and writing it to a
 * specific {@link MemoryBank} instead of allocating new memory. This pattern is essential for:
 * <ul>
 *   <li><strong>Zero-allocation batch processing:</strong> Reuse output banks across iterations</li>
 *   <li><strong>Pipeline efficiency:</strong> Write directly to next stage's input</li>
 *   <li><strong>Memory management:</strong> Control exactly where results are stored</li>
 * </ul>
 *
 * <h2>Core Concept: Destination-Driven Evaluation</h2>
 *
 * <p>Normally, evaluables allocate their own output memory:</p>
 * <pre>{@code
 * Evaluable<PackedCollection> op = multiply(a, b).get();
 * PackedCollection result = op.evaluate(dataA, dataB);  // Allocates new memory
 * }</pre>
 *
 * <p>With {@link DestinationEvaluable}, the destination is provided upfront:</p>
 * <pre>{@code
 * MemoryBank<PackedCollection> output = PackedCollection.bank(100, 1000);
 * Evaluable<PackedCollection> destOp = new DestinationEvaluable<>(op, output);
 *
 * destOp.evaluate(batchA, batchB);  // Writes to output bank, no allocation
 * // output now contains results
 * }</pre>
 *
 * <h2>Execution Strategies</h2>
 *
 * <p>The evaluable uses different execution strategies based on the wrapped operation:</p>
 *
 * <h3>1. Provider-Based (Preferred)</h3>
 * <pre>{@code
 * // If operation implements Provider:
 * operation.into(destination).evaluate(args);  // Uses into() for efficiency
 * }</pre>
 *
 * <h3>2. Kernel-Based (Hardware Accelerated)</h3>
 * <pre>{@code
 * // If operation is an accelerated kernel:
 * AcceleratedProcessDetails details = operation.apply(destination, args);
 * details.awaitReady();              // Dispatch has been issued
 * details.getSemaphore().waitFor();  // Single kernel invocation writes to bank
 * }</pre>
 *
 * <h3>3. Element-wise Iteration (Fallback)</h3>
 * <pre>{@code
 * // For non-accelerated operations:
 * for (int i = 0; i < destination.getCount(); i++) {
 *     Object[] elementArgs = extractElement(args, i);
 *     T result = operation.evaluate(elementArgs);
 *     destination.set(i, result);
 * }
 * }</pre>
 *
 * <h2>Common Usage Patterns</h2>
 *
 * <h3>Batch Processing Without Allocation</h3>
 * <pre>{@code
 * Evaluable<PackedCollection> normalize = normalizeOp.get();
 * MemoryBank<PackedCollection> output = PackedCollection.bank(1000, 256);
 *
 * // Reuse output bank for all batches
 * for (int batch = 0; batch < 100; batch++) {
 *     MemoryBank<PackedCollection> input = loadBatch(batch);
 *     new DestinationEvaluable<>(normalize, output).evaluate(input);
 *     processBatch(output);
 *     // No allocation occurred
 * }
 * }</pre>
 *
 * <h3>Pipeline with Intermediate Banks</h3>
 * <pre>{@code
 * MemoryBank<Vector> stage1Out = Vector.bank(1000);
 * MemoryBank<Vector> stage2Out = Vector.bank(1000);
 *
 * // Stage 1: input -> stage1Out
 * new DestinationEvaluable<>(stage1Op, stage1Out).evaluate(inputBank);
 *
 * // Stage 2: stage1Out -> stage2Out (reuses stage1Out as input)
 * new DestinationEvaluable<>(stage2Op, stage2Out).evaluate(stage1Out);
 *
 * // Final result in stage2Out, no intermediate allocations
 * }</pre>
 *
 * <h3>Async Streaming Evaluation</h3>
 * <pre>{@code
 * Executor executor = Executors.newFixedThreadPool(4);
 * MemoryBank<PackedCollection> output = PackedCollection.bank(1000, 256);
 *
 * StreamingEvaluable<MemoryBank<PackedCollection>> stream =
 *     new DestinationEvaluable<>(op, output).async(executor);
 *
 * stream.setDownstream(result -> {
 *     // Called when async operation completes
 *     processResult(result);
 * });
 *
 * stream.request(new Object[] { inputBatch });  // Non-blocking
 * }</pre>
 *
 * <h2>Argument Batching</h2>
 *
 * <p>When using element-wise iteration, arguments must be {@link MemoryBank}s:</p>
 * <pre>
 * Destination Bank:   [e0][e1][e2]...[eN]
 * Argument Bank 0:    [a0][a1][a2]...[aN]
 * Argument Bank 1:    [b0][b1][b2]...[bN]
 *
 * Evaluation i:  result[i] = operation.evaluate(args[0].get(i), args[1].get(i))
 * </pre>
 *
 * <h2>Performance Considerations</h2>
 *
 * <ul>
 *   <li><strong>Preferred:</strong> Wrap {@link Provider} or {@link AcceleratedOperation} for efficiency</li>
 *   <li><strong>Element-wise fallback:</strong> Has loop overhead but avoids allocations</li>
 *   <li><strong>Memory reuse:</strong> Destination bank can be reused across calls</li>
 *   <li><strong>Async support:</strong> Enables non-blocking batch processing pipelines</li>
 * </ul>
 *
 * <h2>Integration with {@code into()} Method</h2>
 *
 * <p>Many evaluables provide an {@code into(destination)} method that returns a
 * {@link DestinationEvaluable}:</p>
 * <pre>{@code
 * Evaluable<PackedCollection> op = multiply(a, b).get();
 * MemoryBank<PackedCollection> output = PackedCollection.bank(100, 1000);
 *
 * // These are equivalent:
 * op.into(output).evaluate(batchA, batchB);
 * new DestinationEvaluable<>(op, output).evaluate(batchA, batchB);
 * }</pre>
 *
 * <h2>Membership in an Operation List</h2>
 *
 * <p>{@link org.almostrealism.hardware.computations.Assignment#get()} returns a
 * {@link DestinationEvaluable} for an assignment whose source is a compiled kernel and whose
 * destination is a {@link Provider}, so instances regularly appear as members of an
 * {@link OperationList} that runs its members separately rather than as one kernel. As a
 * {@link Submittable}, such a member is chained by {@link OperationListRunner} like any other
 * kernel: it is issued after the previous member's completion without waiting for it on the
 * host, and its own completion is waited only where the list ends or a member that cannot be
 * chained needs everything ahead of it to be complete (see {@link #submit(Semaphore)}).</p>
 *
 * <h2>Thread Safety</h2>
 *
 * <p>Not thread-safe. Each {@link DestinationEvaluable} instance should be used by a single
 * thread or protected with external synchronization. The destination {@link MemoryBank} is
 * modified in-place during evaluation.</p>
 *
 * @param <T> The type of {@link MemoryBank} serving as the destination
 *
 * @see MemoryBank
 * @see Evaluable
 * @see StreamingEvaluable
 * @see Submittable
 * @see Provider
 */
public class DestinationEvaluable<T extends MemoryBank> implements
		Evaluable<T>, StreamingEvaluable<T>, Runnable, Submittable, Destroyable, Memoizing, ConsoleFeatures {
	/** The wrapped evaluable operation that produces results. */
	private Evaluable<T> operation;

	/** The memory bank where results are written. */
	private MemoryBank destination;

	/** Optional consumer to receive results after evaluation. */
	private Consumer<T> downstream;

	/**
	 * Optional executor used to dispatch {@link #request(Object[], Semaphore, Consumer)}.
	 * When set, request work runs on this executor instead of the calling thread, so the
	 * readiness wait in {@link AcceleratedProcessDetails#awaitReady() awaitReady} lands on
	 * the executor's thread rather than the caller's; when absent, the request is issued
	 * on the calling thread.
	 */
	private Executor executor;

	/**
	 * Creates a destination evaluable that writes results to the specified {@link MemoryBank}.
	 *
	 * <p>The evaluable will execute synchronously when {@link #evaluate(Object...)} is called.</p>
	 *
	 * @param operation The evaluable to wrap
	 * @param destination The memory bank to write results into
	 */
	public DestinationEvaluable(Evaluable<T> operation, MemoryBank destination) {
		this(operation, destination, (Consumer<T>) null, null);
	}

	/**
	 * Creates a destination evaluable with an executor for asynchronous execution.
	 *
	 * <p>Validates that the operation is suitable for destination-based evaluation:</p>
	 * <ul>
	 *   <li>Throws {@link UnsupportedOperationException} if operation is {@link HardwareEvaluable}
	 *       (use HardwareEvaluable directly instead)</li>
	 *   <li>Warns if operation is not {@link AcceleratedOperation} or {@link Provider}
	 *       (will use slower element-wise iteration)</li>
	 * </ul>
	 *
	 * @param operation The evaluable to wrap
	 * @param destination The memory bank to write results into
	 * @param executor The executor for asynchronous operations (null for synchronous)
	 * @throws UnsupportedOperationException if operation is a {@link HardwareEvaluable}
	 */
	public DestinationEvaluable(Evaluable<T> operation, MemoryBank destination,
								Executor executor) {
		this(operation, destination, (Consumer<T>) null, executor);

		if (operation instanceof HardwareEvaluable) {
			// DestinationEvaluable is intended to be used only as an alternative
			// to HardwareEvaluable, when it is not possible to use it
			throw new UnsupportedOperationException();
		} else if (!(operation instanceof AcceleratedOperation<?>) && !(operation instanceof Provider)) {
			warn("Creating DestinationEvaluable for " + operation.getClass().getSimpleName() +
					" will not leverage hardware acceleration");
		}
	}

	/**
	 * Internal constructor for creating a DestinationEvaluable with all components.
	 *
	 * @param operation   the operation to evaluate
	 * @param destination the memory bank for results
	 * @param downstream  optional consumer for results
	 * @param executor    optional executor for dispatching requests, or {@code null}
	 *                    to run requests on the calling thread
	 */
	private DestinationEvaluable(Evaluable<T> operation, MemoryBank destination,
								Consumer<T> downstream, Executor executor) {
		this.operation = operation;
		this.destination = destination;
		this.downstream = downstream;
		this.executor = executor;
	}

	/**
	 * Executes the evaluation with no arguments (implements {@link Runnable}).
	 *
	 * <p>Delegates to {@link #evaluate(Object...)} with an empty argument array.</p>
	 */
	@Override
	public void run() { evaluate(); }

	/**
	 * Evaluates the wrapped operation and writes results to the destination bank.
	 *
	 * <p>Uses one of three execution strategies:</p>
	 * <ol>
	 *   <li><b>Kernel strategy:</b> If operation is an {@link AcceleratedOperation} kernel,
	 *       dispatches a single hardware kernel that writes directly to destination</li>
	 *   <li><b>Destination strategy:</b> If the operation is a {@link Provider}, or
	 *       {@link Evaluable#acceptsDestination(Object, Object...) accepts} the destination so that
	 *       evaluating into it runs exactly as evaluating without one would, delegates to
	 *       {@code operation.into(destination).evaluate(args)}</li>
	 *   <li><b>Element-wise strategy:</b> Otherwise, iterates over destination elements,
	 *       evaluating operation for each element and writing results individually</li>
	 * </ol>
	 *
	 * <p>For element-wise strategy, arguments must be {@link MemoryBank}s with matching counts.
	 * The operation is called as: {@code result[i] = operation.evaluate(args[0].get(i), args[1].get(i), ...)}.
	 * Each result must fill its element exactly, so a destination of the wrong size is refused
	 * rather than partly written.</p>
	 *
	 * @param args The input arguments (typically {@link MemoryBank}s for element-wise evaluation)
	 * @return The destination bank containing the results
	 * @throws HardwareException if evaluation fails
	 * @throws IllegalArgumentException if a result of the element-wise strategy does not have the
	 *                                  size of an element of the destination
	 */
	@Override
	public T evaluate(Object... args) {
		if (operation instanceof AcceleratedOperation) {
			dispatch(args, null).getSemaphore().waitFor();
		} else if (operation instanceof Provider<T> || operation.acceptsDestination(destination, args)) {
			operation.into(destination).evaluate(args);
		} else {
			String name = operation instanceof Named ? ((Named) operation).getName() : OperationAdapter.operationName(null, getClass(), "function");
			if (HardwareOperator.enableVerboseLog) log("Evaluating " + name + " kernel...");

			boolean enableLog = false;

			for (int i = 0; i < destination.getCountLong(); i++) {
				T r = null;

				try {
					final int fi = i;
					Object o[] = Stream.of(args)
							.map(arg -> ((MemoryBank) arg).get(fi)).toArray();

					r = operation.evaluate(o);
					if (r == null) r = replaceNull(o);

					if (r != null && r.getMemLength() != destination.getAtomicMemLength()) {
						throw new IllegalArgumentException("A result of " + r.getMemLength() + " values does not fill element " +
								i + " of a destination whose elements hold " + destination.getAtomicMemLength());
					}

					destination.set(i, r);
				} catch (UnsupportedOperationException e) {
					throw new HardwareException("i = " + i + " of " + destination.getCountLong() + ", r = " + r, e);
				} catch (CLException e) {
					throw new HardwareException("i = " + i + " of " + destination.getCountLong() + ", r = " + r, e);
				}

				if (enableLog && (i + 1) % 100 == 0) log((i + 1) + " kernel results collected");
			}
		}

		return (T) destination;
	}

	/**
	 * Requests asynchronous evaluation that pushes results to the downstream consumer,
	 * ordering the dispatch after the given completion. The wrapped operation's dispatch
	 * chains on {@code dependsOn} through the provider, so the dependency costs no host
	 * wait; delivery is unchanged.
	 *
	 * <p>Dispatches the kernel without blocking, registering a callback that pushes the
	 * destination bank to {@link #downstream} upon completion. When the wrapped operation
	 * is not an {@link AcceleratedOperation}, it is evaluated on the host instead; see
	 * {@link #request(Object[], Semaphore, Consumer)} for that fallback.</p>
	 *
	 * <p>The dispatch must be awaited via
	 * {@link AcceleratedProcessDetails#awaitReady() awaitReady} before its completion is
	 * read: until the operation's ready listener has run, {@code getSemaphore()} returns
	 * the host-readiness latch, which fires when the kernel is <em>encoded</em> rather
	 * than when its command buffer completes. Delivering the destination downstream on
	 * that latch would let a consumer on another {@code ComputeContext} read a
	 * deferred/uncommitted result as stale zeros. The same wait appears in
	 * {@link #evaluate(Object...)} and in {@code AcceleratedComputationEvaluable.request}.</p>
	 *
	 * <p>When the downstream is a {@link CompletionConsumer}, the destination is delivered
	 * <em>immediately</em> together with the dispatch's completion {@link
	 * io.almostrealism.streams.Semaphore}, and the consumer takes responsibility for
	 * ordering (typically by merging the completion into a dependent dispatch's
	 * {@code dependsOn}). No host wait occurs at all in that case — this is what allows a
	 * kernel's asynchronously produced arguments to chain on the device instead of each
	 * costing a host wait (and, under Metal, a command-buffer commit). A plain
	 * {@link java.util.function.Consumer} downstream keeps the completing-wait behavior:
	 * the value is delivered only once the dispatch has completed.</p>
	 *
	 * <p>Example:</p>
	 * <pre>{@code
	 * destEval.setDownstream(result -> processResult(result));
	 * destEval.request(new Object[] { inputBank });  // Non-blocking
	 * }</pre>
	 *
	 * @param args      The input arguments ({@link MemoryData} instances)
	 * @param dependsOn completion that must fire before the dispatch (and its
	 *                  argument preparation) reads memory, or {@code null}
	 */
	@Override
	public void request(Object[] args, Semaphore dependsOn) {
		request(args, dependsOn, downstream);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Always {@code true}: {@link #request(Object[], Semaphore, Consumer)} orders its work
	 * after a non-null {@code dependsOn} either way &mdash; chaining it into the accelerated
	 * operation's own dispatch, or, for the host-evaluated {@link Provider} and element-wise
	 * strategies, waiting for it directly before evaluating.</p>
	 */
	@Override
	public boolean isDispatchBacked() {
		return true;
	}

	/**
	 * Requests asynchronous evaluation exactly as {@link #request(Object[], Semaphore)} does,
	 * delivering the result to the given consumer rather than to {@link #downstream}. Nothing
	 * is stored on this evaluable, so a destination evaluable that is reached through several
	 * independent wrappers (a {@link HardwareEvaluable} whose {@link
	 * HardwareEvaluable#setResultProcessor result processor} re-views this destination's output,
	 * requested repeatedly across a streaming pipeline's lifetime) can serve every one of their
	 * requests without any of them contending for {@link #setDownstream}.
	 *
	 * <p>When the wrapped operation is not an {@link AcceleratedOperation}, it is evaluated on
	 * the host via {@link #evaluate(Object...)} &mdash; the {@link Provider} and element-wise
	 * strategies that method documents have no device dispatch to chain {@code dependsOn} into,
	 * so the evaluation is ordered after it with {@link Semaphore#onComplete(Semaphore, Runnable)}
	 * (running on the completion's callback thread once it fires, without this method waiting),
	 * and the result is delivered without a dispatch completion ({@code null}, for a
	 * {@link CompletionConsumer} downstream).</p>
	 *
	 * @param args       The input arguments ({@link MemoryData} instances)
	 * @param dependsOn  completion that must fire before the dispatch (and its
	 *                   argument preparation) reads memory, or {@code null}
	 * @param downstream the consumer to receive the result of this request; a
	 *                   {@link CompletionConsumer} receives it together with the
	 *                   dispatch's completion, without any host wait
	 */
	@Override
	public void request(Object[] args, Semaphore dependsOn, Consumer<T> downstream) {
		if (executor != null) {
			executor.execute(() -> requestNow(args, dependsOn, downstream));
			return;
		}

		requestNow(args, dependsOn, downstream);
	}

	/**
	 * Performs the work described by {@link #request(Object[], Semaphore, Consumer)} on
	 * whichever thread calls it &mdash; either the caller, when no {@link #executor} is
	 * set, or the executor's own thread otherwise.
	 *
	 * @param args       The input arguments ({@link MemoryData} instances)
	 * @param dependsOn  completion that must fire before the dispatch (and its
	 *                   argument preparation) reads memory, or {@code null}
	 * @param downstream the consumer to receive the result of this request
	 */
	private void requestNow(Object[] args, Semaphore dependsOn, Consumer<T> downstream) {
		if (operation instanceof AcceleratedOperation) {
			AcceleratedProcessDetails details = dispatch(args, dependsOn);

			if (downstream instanceof CompletionConsumer) {
				((CompletionConsumer<T>) downstream).accept((T) destination, details.getSemaphore());
			} else {
				details.getSemaphore().onComplete(() -> downstream.accept((T) destination));
			}
		} else {
			// The Provider and element-wise strategies evaluate() supports (see its javadoc)
			// are host evaluations with no device dispatch to chain dependsOn into, exactly
			// like a HardwareEvaluable short-circuit, so they run once it has completed.
			Semaphore.onComplete(dependsOn, () -> {
				if (downstream instanceof CompletionConsumer) {
					evaluateInto((CompletionConsumer<T>) downstream, args);
				} else {
					downstream.accept(evaluate(args));
				}
			});
		}
	}

	/**
	 * Evaluates on the host and delivers the result to {@code downstream} with no outstanding
	 * completion, or, if the evaluation fails, delivers the destination with a completion that
	 * has already failed with that failure.
	 *
	 * <p>The evaluation may run on a completion's callback thread, where a thrown failure would
	 * reach no one and the requester would wait for its delivery forever. Delivering it as the
	 * completion instead hands it to whatever is ordered after the result, as the failure of a
	 * dispatch would be.</p>
	 *
	 * @param downstream the consumer to receive the result and its completion
	 * @param args       the input arguments
	 */
	private void evaluateInto(CompletionConsumer<T> downstream, Object[] args) {
		T result;

		try {
			result = evaluate(args);
		} catch (RuntimeException | Error e) {
			downstream.accept((T) destination, LatchSemaphore.failed(e));
			return;
		}

		downstream.accept(result, null);
	}

	/**
	 * Issues the evaluation into the destination, ordered after {@code dependsOn}, and returns
	 * its completion without waiting for it.
	 *
	 * <p>This is what lets a composite chain this evaluation instead of completing it on the host.
	 * {@link OperationListRunner} issues a {@link Submittable} member after the previous member's
	 * completion and defers the wait to the end of the list; a member that is merely
	 * {@link Runnable} instead costs a wait for everything issued ahead of it and then a wait for
	 * its own result, and under a batching backend (Metal) each of those waits commits the open
	 * command buffer and blocks until the GPU has run it.</p>
	 *
	 * <p>An {@link AcceleratedOperation} is dispatched exactly as
	 * {@link #request(Object[], Semaphore, Consumer)} dispatches it: {@code dependsOn} is chained
	 * into the dispatch (and its argument preparation) through the provider, and the returned
	 * completion is the dispatch's own, read only once the dispatch has been issued. The
	 * {@link Provider} and element-wise strategies of {@link #evaluate(Object...)} are host
	 * evaluations with no device dispatch to chain into, so they wait for {@code dependsOn},
	 * evaluate, and return {@code null}: the work has already completed. That wait is not ended
	 * by an interrupt (whose status is restored afterwards), since evaluating early would read
	 * memory {@code dependsOn} has not yet produced.</p>
	 *
	 * @param dependsOn completion that must fire before the evaluation reads memory, or
	 *                  {@code null} to begin a chain
	 * @return the completion of the dispatch, or {@code null} when the evaluation was performed
	 *         on the host and has already completed
	 */
	@Override
	public Semaphore submit(Semaphore dependsOn) {
		if (operation instanceof AcceleratedOperation) {
			return dispatch(new Object[0], dependsOn).getSemaphore();
		}

		// Uninterruptible: evaluating before dependsOn has fired would read what it has not produced
		if (dependsOn != null) dependsOn.waitForUninterruptibly();
		evaluate();
		return null;
	}

	/**
	 * Dispatches the wrapped {@link AcceleratedOperation} into the destination, ordered after
	 * {@code dependsOn}, and returns once the dispatch has been issued.
	 *
	 * <p>The wait for the dispatch to be issued is what makes the returned details' completion
	 * meaningful: until the operation's ready listener has run,
	 * {@link AcceleratedProcessDetails#getSemaphore() getSemaphore()} returns the host-readiness
	 * latch, which fires once the kernel is <em>encoded</em> rather than once its command buffer
	 * completes. Waiting on, chaining on, or delivering against that latch would let a reader on
	 * the host or on another {@code ComputeContext} observe a deferred, uncommitted result as stale
	 * zeros. {@link AcceleratedProcessDetails#awaitReady() awaitReady} publishes the operator's
	 * device completion first. ({@code AcceleratedComputationEvaluable} does the same.)</p>
	 *
	 * @param args      the input arguments ({@link MemoryData} instances)
	 * @param dependsOn completion that must fire before the dispatch (and its argument
	 *                  preparation) reads memory, or {@code null}
	 * @return the issued dispatch, whose {@link AcceleratedProcessDetails#getSemaphore()
	 *         semaphore} is its completion
	 */
	private AcceleratedProcessDetails dispatch(Object[] args, Semaphore dependsOn) {
		AcceleratedProcessDetails details = ((AcceleratedOperation) operation).apply(destination,
				Stream.of(args).map(arg -> (MemoryData) arg).toArray(MemoryData[]::new), dependsOn);
		details.awaitReady();
		return details;
	}

	/**
	 * Sets the downstream consumer for streaming evaluation results.
	 *
	 * <p>Once set, {@link #request(Object[])} will push the destination bank to this
	 * consumer upon completion. The downstream can only be set once per evaluable instance.</p>
	 *
	 * @param consumer The consumer to receive the destination bank after evaluation
	 * @throws UnsupportedOperationException if downstream is already set
	 */
	@Override
	public void setDownstream(Consumer<T> consumer) {
		if (downstream != null) {
			throw new UnsupportedOperationException();
		}

		this.downstream = consumer;
	}

	/**
	 * Returns a new {@link DestinationEvaluable} configured for asynchronous execution.
	 *
	 * <p>Creates a new instance with the specified executor. {@link #request(Object[],
	 * Semaphore, Consumer)} on the returned instance submits its work to this executor
	 * instead of running on the calling thread, so the blocking wait in {@code awaitReady()}
	 * lands on the executor's thread rather than the caller's.</p>
	 *
	 * @param executor The executor used to dispatch asynchronous requests
	 * @return A new async-enabled destination evaluable
	 */
	@Override
	public StreamingEvaluable<T> async(Executor executor) {
		return new DestinationEvaluable<>(operation, destination, executor);
	}

	/**
	 * Provides a replacement value when the operation evaluates to null.
	 *
	 * <p>Called during element-wise evaluation when {@code operation.evaluate(args)} returns null.
	 * Delegates to the operation if it implements {@link NullProcessor}.</p>
	 *
	 * @param o The element arguments that produced a null result
	 * @return A replacement value (never null)
	 * @throws NullPointerException if operation is not a {@link NullProcessor}
	 */
	public T replaceNull(Object[] o) {
		if (operation instanceof NullProcessor) {
			return (T) ((NullProcessor) operation).replaceNull(o);
		} else {
			throw new NullPointerException();
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Applies to the wrapped operation, which is what memoizes the values of its constant
	 * arguments. The destination holds a result and is left alone.</p>
	 */
	@Override
	public void releaseMemoized() { Memoizing.releaseMemoized(operation); }

	/**
	 * Destroys this evaluable and releases the wrapped operation if it's {@link Destroyable}.
	 *
	 * <p>Note: The destination {@link MemoryBank} is not destroyed, as it may be reused
	 * across multiple evaluations.</p>
	 */
	@Override
	public void destroy() {
		Destroyable.destroy(operation);
	}

	/**
	 * Returns the {@link Console} for logging output.
	 *
	 * @return The hardware console
	 */
	@Override
	public Console console() { return Hardware.console; }
}
