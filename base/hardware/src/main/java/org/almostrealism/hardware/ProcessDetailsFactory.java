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

package org.almostrealism.hardware;

import io.almostrealism.code.ProducerArgumentReference;
import io.almostrealism.collect.Shape;
import io.almostrealism.concurrent.CompletionConsumer;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Factory;
import io.almostrealism.relation.FixedEvaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.streams.StreamingEvaluable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.hardware.arguments.ProcessArgumentEvaluator;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.mem.AcceleratedProcessDetails;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.hardware.mem.MemoryDataDestination;
import org.almostrealism.hardware.mem.MemoryReplacementManager;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Factory for creating {@link AcceleratedProcessDetails} instances with intelligent kernel size inference and argument evaluation.
 *
 * <p>{@link ProcessDetailsFactory} is the critical coordination point for preparing hardware accelerated operations.
 * It analyzes operation arguments, infers the required parallel execution size (kernel size), evaluates intermediate
 * {@link Producer} arguments asynchronously, and constructs {@link AcceleratedProcessDetails} that coordinate the
 * entire execution pipeline.</p>
 *
 * <h2>Core Responsibilities</h2>
 *
 * <ul>
 *   <li><b>Kernel Size Inference:</b> Determines parallel work size from output, arguments, or operation count</li>
 *   <li><b>Argument Evaluation:</b> Evaluates {@link Producer} arguments to {@link MemoryData} before kernel execution</li>
 *   <li><b>Async Coordination:</b> Manages asynchronous evaluation of dependent computations</li>
 *   <li><b>Constant Caching:</b> Caches results of constant {@link Evaluable} arguments</li>
 *   <li><b>Memory Management:</b> Integrates with {@link Heap} for temporary allocations</li>
 * </ul>
 *
 * <h2>Kernel Size Inference Strategy</h2>
 *
 * <p>Kernel size (parallel work items) is inferred using this priority order:</p>
 * <pre>
 * 1. Fixed Count: If operation has fixed count, use that
 * 2. Output Count: If output provided, use output.getCountLong()
 * 3. Argument Reference: If arg references an evaluable arg, use its count
 * 4. First Argument: If first arg is MemoryBank with count > operation count, use that
 * 5. Operation Count: Fall back to operation's declared count
 * </pre>
 *
 * <p>Example of kernel size inference:</p>
 * <pre>{@code
 * // Operation declares count = 1, but output requires 1000
 * Producer<PackedCollection> op = ...; // count = 1
 * PackedCollection output = PackedCollection.create(1000);
 *
 * // ProcessDetailsFactory infers kernel size = 1000 from output
 * ProcessDetailsFactory factory = ...;
 * factory.init(output, args);
 * AcceleratedProcessDetails details = factory.construct();
 * assert details.getKernelSize() == 1000;
 * }</pre>
 *
 * <h2>Argument Evaluation Pipeline</h2>
 *
 * <p>Arguments pass through a three-phase evaluation:</p>
 * <pre>
 * Phase 1: Identify Direct References
 *   - Arguments that reference evaluable args (via ProducerArgumentReference)
 *   - These use the referenced memory directly
 *
 * Phase 2: Evaluate Constants
 *   - If enableConstantCache=true, evaluate constant Evaluables immediately
 *   - Cache results for reuse
 *
 * Phase 3: Async Evaluation
 *   - Create StreamingEvaluable for each non-constant argument
 *   - Set up async pipeline to deliver results to AcceleratedProcessDetails
 *   - Initiate evaluation via request()
 * </pre>
 *
 * <p>Example showing argument evaluation:</p>
 * <pre>{@code
 * // Argument 0: Direct reference to input
 * // Argument 1: Constant producer (cached)
 * // Argument 2: Non-constant producer (async evaluated)
 *
 * ProcessDetailsFactory factory = new ProcessDetailsFactory(...);
 * factory.init(output, new Object[] { input });
 *
 * // construct() evaluates arguments asynchronously
 * AcceleratedProcessDetails details = factory.construct();
 *
 * // When ready, all arguments are MemoryData
 * details.whenReady(() -> {
 *     MemoryData[] args = details.getArguments(MemoryData[]::new);
 *     // Execute kernel with prepared arguments
 * });
 * }</pre>
 *
 * <h2>Constant Caching</h2>
 *
 * <p>When {@link #enableConstantCache} is true (default), constant {@link Evaluable} arguments
 * are evaluated once and cached:</p>
 * <pre>{@code
 * // Enable constant caching (default)
 * ProcessDetailsFactory.enableConstantCache = true;
 *
 * // Constant argument
 * Producer<PackedCollection> constant = c(42.0);
 * Evaluable<PackedCollection> eval = constant.get();
 *
 * // First execution: evaluates and caches
 * factory1.init(output, args).construct();  // Evaluates 42.0, caches result
 *
 * // Second execution: reuses cached result
 * factory2.init(output, args).construct();  // Uses cached 42.0
 * }</pre>
 *
 * <h2>Asynchronous Execution</h2>
 *
 * <p>When {@link Hardware#isAsync()} returns true, argument evaluation happens asynchronously:</p>
 * <pre>{@code
 * // Enable async mode
 * Hardware.enableAsync = true;
 *
 * // Complex argument requiring computation
 * Producer<PackedCollection> complexArg = input.multiply(weights).add(bias);
 *
 * ProcessDetailsFactory factory = ...;
 * AcceleratedProcessDetails details = factory.construct();
 *
 * // complexArg is being evaluated asynchronously
 * // details.whenReady() called when all args ready
 * details.whenReady(() -> {
 *     // All arguments evaluated, kernel can execute
 *     kernel.accept(details.getArguments(...), null);
 * });
 * }</pre>
 *
 * <h2>Configuration Options</h2>
 *
 * <p>Controlled via static flags and environment variables:</p>
 * <ul>
 *   <li><b>{@link #enableConstantCache}:</b> Cache constant argument evaluations (default: true, AR_HARDWARE_CONSTANT_CACHE)</li>
 *   <li><b>{@link #enableArgumentKernelSize}:</b> Infer kernel size from first argument (default: true)</li>
 *   <li><b>{@link #enableArgumentReferenceKernelSize}:</b> Infer from referenced arguments (default: true)</li>
 *   <li><b>{@link #enableOutputCount}:</b> Use output count for kernel size (default: true)</li>
 *   <li><b>{@link #enableKernelSizeWarnings}:</b> Warn about kernel size changes (default: false, AR_HARDWARE_KERNEL_SIZE_WARNINGS)</li>
 * </ul>
 *
 * <h2>Integration with AcceleratedOperation</h2>
 *
 * <p>{@link AcceleratedOperation} uses {@link ProcessDetailsFactory} via getDetailsFactory():</p>
 * <pre>{@code
 * public class MyAcceleratedOperation extends AcceleratedOperation {
 *     @Override
 *     protected AcceleratedProcessDetails apply(MemoryBank output, Object[] args) {
 *         // Get factory (created in createDetailsFactory()), prepare the
 *         // arguments, and construct process details (evaluates arguments async)
 *         return getDetailsFactory().construct(output, args, null);
 *     }
 * }
 * }</pre>
 *
 * <h2>Custom Argument Evaluation</h2>
 *
 * <p>Custom {@link ProcessArgumentEvaluator} can be provided via {@link #setEvaluator}:</p>
 * <pre>{@code
 * ProcessDetailsFactory factory = ...;
 *
 * // Custom evaluator for specialized argument handling
 * factory.setEvaluator(new ProcessArgumentEvaluator() {
 *     @Override
 *     public <T> Evaluable<? extends Multiple<T>> getEvaluable(ArrayVariable<T> argument) {
 *         // Custom logic to obtain evaluable
 *         return customEvaluableFor(argument);
 *     }
 * });
 * }</pre>
 *
 * <h2>Memory Management</h2>
 *
 * <p>A temporary destination for an invocation is created by the {@link AcceleratedProcessDetails}
 * of that invocation, which owns it and destroys it when that details instance is destroyed.
 * The exception is an output allocated because the caller supplied none, which a plain
 * {@code evaluate()} returns to its caller; it is tracked via {@link Heap}:</p>
 * <pre>{@code
 * // During construct():
 * if (i == outputArgIndex && output == null)  // returned to the caller
 *     result = Heap.addCreatedMemory(kernelArgEvaluables[i].createDestination(size));
 * else  // created by, and destroyed with, the details
 *     result = details.createTemporaryDestination(kernelArgEvaluables[i], size);
 * }</pre>
 *
 * @param <T> The type of array elements
 * @see AcceleratedProcessDetails
 * @see AcceleratedOperation
 * @see ProcessArgumentEvaluator
 * @see MemoryReplacementManager
 */
public class ProcessDetailsFactory<T> implements Factory<AcceleratedProcessDetails>, Countable, ConsoleFeatures {
	/** If true, infer kernel size from the first MemoryBank argument when not derivable from output. Pending removal. */
	public static boolean enableArgumentKernelSize = true;
	/** If true, infer kernel size from arguments that reference a ProducerArgumentReference. Pending removal. */
	public static boolean enableArgumentReferenceKernelSize = true;

	/** If true, use the output count to determine the kernel size rather than the declared count. */
	public static boolean enableOutputCount = true;

	/** If true, constant kernel arguments are evaluated once and cached across invocations. Controlled by {@code AR_HARDWARE_CONSTANT_CACHE}. */
	public static boolean enableConstantCache =
			SystemUtils.isEnabled("AR_HARDWARE_CONSTANT_CACHE").orElse(true);
	/** If true, emit a warning when kernel size differs from the declared count. Controlled by {@code AR_HARDWARE_KERNEL_SIZE_WARNINGS}. */
	public static boolean enableKernelSizeWarnings =
			SystemUtils.isEnabled("AR_HARDWARE_KERNEL_SIZE_WARNINGS").orElse(false);

	/**
	 * If true, sized argument destinations are reused across invocations via per-argument
	 * {@link DestinationSlot}s, gated on each invocation's completion chain instead of the
	 * thread identity the former {@code ThreadLocal} provider relied on (which stopped
	 * implying exclusive use once argument evaluation became asynchronous). Controlled by
	 * {@code AR_HARDWARE_DESTINATION_REUSE}.
	 *
	 * <p><b>Defaults to disabled</b> because the completion-gated release path can deadlock a
	 * multi-channel real-scene render on the Metal backend: the release callback runs on the
	 * device-completion pool and needs the {@link AcceleratedProcessDetails} monitor, which
	 * another thread already holds while synchronously awaiting that same device completion, so
	 * the completion can never be delivered. See
	 * {@link AcceleratedProcessDetails#releaseDestinationLeases()} for the full lock-ordering
	 * hazard. Re-enable (set {@code AR_HARDWARE_DESTINATION_REUSE=enabled}) only once the leasing
	 * no longer participates in that lock.</p>
	 */
	public static boolean enableDestinationReuse =
			SystemUtils.isEnabled("AR_HARDWARE_DESTINATION_REUSE").orElse(false);

	/**
	 * If true (strict mode, the default), the result an invocation hands back from a plain
	 * {@code evaluate()} is portable: the caller may hold it indefinitely, so its buffer is
	 * never served from a reuse slot. When disabled, that buffer participates in destination
	 * reuse like any other — improving allocation rate and memory use — and the contract
	 * changes: a result of {@code evaluate()} is only valid until the same operation's next
	 * invocation, unless the caller supplied the destination via {@code into(...)}.
	 * Controlled by {@code AR_HARDWARE_PORTABLE_RESULTS}.
	 */
	public static boolean enablePortableResults =
			SystemUtils.isEnabled("AR_HARDWARE_PORTABLE_RESULTS").orElse(true);

	/** True if the count is fixed at construction time and cannot be inferred from arguments. */
	private boolean fixedCount;
	/** Declared number of parallel work items (kernel size) for fixed-count operations. */
	private int count;

	/** Evaluates {@link ArrayVariable} producers into {@link Evaluable} instances for kernel dispatch. */
	private ProcessArgumentEvaluator evaluator;
	/** Ordered list of array variables representing kernel arguments, including output. */
	private List<ArrayVariable<? extends T>> arguments;
	/** Index of the output argument in {@link #arguments}; negative if no output is used. */
	private int outputArgIndex;
	/** Offset of the result within the output argument, stamped on every constructed {@link AcceleratedProcessDetails}. */
	private int outputOffset;

	/** Supplier of the memory replacement manager, used to redirect memory from one provider to another. */
	private Supplier<MemoryReplacementManager> replacements;

	/**
	 * The most recently prepared argument snapshot, reused when {@link #init}
	 * is called again with the same output and argument identities.
	 *
	 * <p>Only ever assigned a fully constructed {@link PreparedArguments}
	 * instance, as the last step of preparation. A preparation that fails
	 * partway through leaves the previous (complete) snapshot in place, so
	 * no caller can observe argument state that is only partially resolved.</p>
	 */
	private PreparedArguments prepared;

	/** Executor used to dispatch asynchronous kernel execution when {@link Hardware#isAsync()} is true. */
	private Executor executor;

	/**
	 * Reports whether the calling thread is a bounded executor thread of any
	 * {@link io.almostrealism.code.ComputeContext} &mdash; not only the one that owns this
	 * factory, since a computation graph can chain arguments across contexts and deliver
	 * this call on a foreign context's own pool. Used by
	 * {@link #construct(PreparedArguments, Semaphore)} to decide whether an argument's
	 * request can be issued directly on the calling thread instead of a freshly spawned
	 * dedicated one: a request may wait for its dispatch to be issued, and a bounded pool
	 * thread must never be held for that.
	 */
	private BooleanSupplier isExecutorThread;

	/**
	 * Per-argument destination reuse slots, indexed like {@link #arguments}. Lazily
	 * created on first use when {@link #enableDestinationReuse} is active.
	 */
	private DestinationSlot[] destinationSlots;

	/**
	 * The values of constant arguments this factory evaluated for the {@link #enableConstantCache
	 * constant cache}, which it owns. A value can be carried over only while the {@link #prepared}
	 * snapshot holds it: {@link #reset()}, {@link #setEvaluator}, {@link #releaseConstants()} and
	 * {@link #destroy()} each supersede it and {@link CachedConstants#release() release} every
	 * value, which is destroyed once no invocation that bound it is still in flight.
	 */
	private final CachedConstants constants = new CachedConstants();

	/**
	 * Constructs a factory for producing {@link AcceleratedProcessDetails} instances, treating
	 * the calling thread of every request as though it might always be one of {@code executor}'s
	 * own (see {@link #ProcessDetailsFactory(boolean, int, List, int, int, Supplier, Executor,
	 * BooleanSupplier)}). A caller using this overload has no way to report that a thread is
	 * not an executor thread, so a blocking argument request is always issued on a freshly
	 * spawned dedicated thread rather than the calling thread, preserving this constructor's
	 * original behavior. The result is recorded as starting at offset {@code 0} within the
	 * output argument.
	 *
	 * @param fixedCount True if the kernel size is fixed at construction time
	 * @param count Declared number of parallel work items (used when fixedCount is true)
	 * @param arguments Ordered list of array variables representing kernel arguments
	 * @param outputArgIndex Index of the output argument in the arguments list; negative if no output
	 * @param replacements Supplier of the memory replacement manager
	 * @param executor Executor for asynchronous kernel dispatch
	 */
	public ProcessDetailsFactory(boolean fixedCount, int count,
								 List<ArrayVariable<? extends T>> arguments,
								 int outputArgIndex,
								 Supplier<MemoryReplacementManager> replacements,
								 Executor executor) {
		this(fixedCount, count, arguments, outputArgIndex, 0, replacements, executor, () -> true);
	}

	/**
	 * Constructs a factory for producing {@link AcceleratedProcessDetails} instances.
	 *
	 * @param fixedCount True if the kernel size is fixed at construction time
	 * @param count Declared number of parallel work items (used when fixedCount is true)
	 * @param arguments Ordered list of array variables representing kernel arguments
	 * @param outputArgIndex Index of the output argument in the arguments list; negative if no output
	 * @param outputOffset Offset of the result within the output argument, recorded on every
	 *                     constructed {@link AcceleratedProcessDetails} together with
	 *                     {@code outputArgIndex}
	 * @param replacements Supplier of the memory replacement manager
	 * @param executor Executor for asynchronous kernel dispatch
	 * @param isExecutorThread Reports whether the calling thread is a bounded executor
	 *                         thread of any {@link io.almostrealism.code.ComputeContext},
	 *                         not only the one that owns this factory
	 */
	public ProcessDetailsFactory(boolean fixedCount, int count,
								 List<ArrayVariable<? extends T>> arguments,
								 int outputArgIndex,
								 int outputOffset,
								 Supplier<MemoryReplacementManager> replacements,
								 Executor executor,
								 BooleanSupplier isExecutorThread) {
		if (arguments == null) {
			throw new IllegalArgumentException();
		}

		this.fixedCount = fixedCount;
		this.count = count;

		this.evaluator = new ProcessArgumentEvaluator() {
			@Override
			public <T> Evaluable<? extends Multiple<T>> getEvaluable(ArrayVariable<T> argument) {
				return argument.getProducer().get();
			}
		};

		this.arguments = arguments;
		this.outputArgIndex = outputArgIndex;
		this.outputOffset = outputOffset;

		this.replacements = replacements;
		this.executor = executor;
		this.isExecutorThread = isExecutorThread;
	}

	@Override
	public boolean isFixedCount() { return fixedCount; }
	@Override
	public long getCountLong() { return count; }

	public ProcessArgumentEvaluator getEvaluator() { return evaluator; }

	/**
	 * Sets the evaluator that resolves argument {@link Evaluable}s. A snapshot prepared with
	 * another evaluator is discarded, since {@link #prepare} carries a snapshot's evaluables over,
	 * and the constant values it held are destroyed.
	 *
	 * @param evaluator the evaluator
	 */
	public void setEvaluator(ProcessArgumentEvaluator evaluator) {
		if (this.evaluator != evaluator) replacePrepared(null);
		this.evaluator = evaluator;
	}

	/**
	 * Initializes this factory with an output bank and positional arguments for the next invocation.
	 *
	 * <p>Resolves kernel size, evaluates constant arguments, and prepares evaluables for
	 * dynamic arguments. If the output and args are identical to those from the last call,
	 * the factory is considered already initialized and returns immediately.</p>
	 *
	 * @param output Output {@link MemoryBank} to write results into; may be null for operations without output
	 * @param args Positional arguments passed at evaluation time
	 * @return This factory instance for chaining
	 */
	public ProcessDetailsFactory init(MemoryBank output, Object args[]) {
		prepare(output, args);
		return this;
	}

	/**
	 * Prepares (or reuses) the argument snapshot for the given output and arguments.
	 *
	 * <p>The snapshot is built entirely in local state and only published to
	 * {@link #prepared} once every argument slot has been resolved. A failure
	 * during preparation (for example, a kernel compilation error raised while
	 * obtaining an argument's {@link Evaluable}) therefore leaves the previous
	 * snapshot untouched, and a reentrant invocation triggered by evaluating a
	 * constant argument can never observe a partially populated snapshot.</p>
	 *
	 * <p>Neither an argument's {@link Evaluable} nor the value of a constant argument depends on
	 * the output or the arguments of an invocation, so a snapshot rebuilt because they changed
	 * carries both over from the previous snapshot rather than compiling and evaluating them
	 * again. An operation evaluated into a different destination on every invocation would
	 * otherwise allocate a new copy of each constant argument every time.</p>
	 *
	 * @param output Output {@link MemoryBank} to write results into; may be null for operations without output
	 * @param args Positional arguments passed at evaluation time
	 * @return The fully prepared argument snapshot for this combination of output and arguments
	 */
	protected PreparedArguments prepare(MemoryBank output, Object args[]) {
		PreparedArguments existing = prepared;
		if (existing != null && existing.matches(output, args)) {
			// The prepared snapshot is already valid and does not need to be rebuilt
			return existing;
		}

		long kernelSize = inferKernelSize(output, args);

		MemoryData kernelArgs[] = new MemoryData[arguments.size()];
		Evaluable kernelArgEvaluables[] = new Evaluable[arguments.size()];

		// First pass: bind the output and the arguments that refer to an argument of the evaluation
		i:
		for (int i = 0; i < arguments.size(); i++) {
			if (arguments.get(i) == null) {
				continue i;
			} else if (i == outputArgIndex && output != null) {
				kernelArgs[i] = output;
				continue i;
			}

			ProducerArgumentReference reference = arguments.get(i).getProducerArgumentReference();

			if (reference != null) {
				kernelArgs[i] = (MemoryData) args[reference.getReferencedArgumentIndex()];
			}
		}

		i: for (int i = 0; i < arguments.size(); i++) {
			if (kernelArgs[i] != null) continue i;

			kernelArgEvaluables[i] = existing == null ? null : existing.getEvaluable(i);
			boolean carried = kernelArgEvaluables[i] != null;
			if (!carried) {
				kernelArgEvaluables[i] = getEvaluator().getEvaluable(arguments.get(i));
			}

			if (kernelArgEvaluables[i] == null) {
				throw new UnsupportedOperationException();
			}

			if (enableConstantCache && kernelSize > 0 && kernelArgEvaluables[i].isConstant()) {
				kernelArgs[i] = carried ? existing.getConstant(i) : null;
				if (kernelArgs[i] == null) {
					kernelArgs[i] = (MemoryData) kernelArgEvaluables[i].evaluate(args);
					constants.add(kernelArgs[i]);
				}
			}
		}

		/*
		 * If the kernel size is still not known, the kernel size will be the count.
		 */
		if (kernelSize < 0) {
			if (enableKernelSizeWarnings)
				warn("Could not infer kernel size, it will be set to " + getCount());
			kernelSize = getCount();
		}

		PreparedArguments result = new PreparedArguments(output, args, kernelSize, kernelArgs, kernelArgEvaluables);
		prepared = result;
		return result;
	}

	/**
	 * Infers the number of parallel work items for an invocation with the given output and
	 * arguments, from what the invocation itself supplies: the count of this process when it is
	 * fixed, otherwise the count of the output, the count of the first argument, or the count of
	 * an argument that one of this process's arguments refers to. It reads nothing but those
	 * values, so it gives the same answer whether or not an invocation follows.
	 *
	 * @param output the output an invocation writes into, or {@code null} when it supplies none
	 * @param args   the positional arguments of the invocation
	 * @return the kernel size, or {@code -1} when nothing the invocation supplies determines it
	 * @throws UnsupportedOperationException if an output is supplied for a process without one
	 * @throws IllegalArgumentException if the output count does not suit a fixed-count process
	 */
	protected long inferKernelSize(MemoryBank output, Object args[]) {
		if (outputArgIndex < 0 && output != null) {
			// There is no output for this process
			throw new UnsupportedOperationException();
		}

		boolean allMemoryData = args.length <= 0 || Stream.of(args).filter(a -> !(a instanceof MemoryData)).findAny().isEmpty();

		if (isFixedCount()) {
			if (output == null) return getCount();

			// A fixed-count process evaluated into a destination may run over a batch,
			// taking its size from the batch the supplied arguments carry
			long kernelSize = batchedKernelSize(getCountLong(), args);

			long dc = output.getCountLong();
			boolean matchCount = List.of(1L, kernelSize).contains(dc);
			boolean matchTotal = kernelSize == output.getMemLength();

			if (!matchCount && !matchTotal) {
				throw new IllegalArgumentException("The destination count (" + dc +
						") must match the count for the process (" + kernelSize + "), unless the count " +
						"for the process is identical to the total size of the output (" +
						output.getMemLength() + ")");
			}

			return kernelSize;
		} else if (output != null) {
			long kernelSize = enableOutputCount ? output.getCountLong() : Math.max(output.getCountLong(), getCountLong());

			if (enableKernelSizeWarnings && getCountLong() > 1 && kernelSize != getCountLong()) {
				warn("Operation count was reduced from " + getCountLong() +
						" to " + kernelSize + " to match the output count");
			}

			return kernelSize;
		} else if (enableArgumentKernelSize && args.length > 0 && allMemoryData && ((MemoryBank) args[0]).getCountLong() > getCount()) {
			if (enableKernelSizeWarnings)
				warn("Relying on argument count to determine kernel size");

			return ((MemoryBank) args[0]).getCountLong();
		}

		if (!enableArgumentReferenceKernelSize) return -1;

		// Infer the kernel size from an argument that refers to an argument of the evaluation
		for (int i = 0; i < arguments.size(); i++) {
			if (arguments.get(i) == null || (i == outputArgIndex && output != null)) continue;

			ProducerArgumentReference reference = arguments.get(i).getProducerArgumentReference();
			if (reference == null) continue;

			Object value = args[reference.getReferencedArgumentIndex()];
			if (value instanceof MemoryBank && ((MemoryBank<?>) value).getCountLong() > 1) {
				return ((MemoryBank<?>) value).getCountLong();
			}
		}

		return -1;
	}

	/**
	 * Allocates the output that an invocation with the given arguments and no supplied output
	 * would allocate for itself in {@link #construct(PreparedArguments, Semaphore) construct},
	 * sized by the same {@link #inferKernelSize kernel size}. Supplying it as the output of that
	 * invocation instead lets the caller own the result, which an invocation that allocates its
	 * own output can only hand back with nothing to destroy it.
	 *
	 * <p>Supplying an output is not always equivalent to letting the process allocate one: with
	 * an output, a {@link #isFixedCount() fixed-count} process infers its kernel size from the
	 * batch its arguments carry and validates the output against it ({@link #inferKernelSize}),
	 * whereas without one it simply runs its declared count. An argument evaluated ahead of
	 * dispatch receives the arguments of the enclosing invocation, which need not satisfy that
	 * inference. The output is therefore returned only when {@link #acceptsOutput} holds for it;
	 * otherwise it is destroyed here and nothing is returned, so the invocation behaves as it
	 * does with no output.</p>
	 *
	 * @param args the positional arguments of the invocation
	 * @return the allocated output, or {@code null} when the invocation would not allocate one
	 *         the same way: this process has no output, its output is bound to memory that
	 *         already exists, or supplying the output would change how the invocation is sized
	 */
	MemoryData createOutput(Object args[]) {
		if (outputArgIndex < 0 || arguments.get(outputArgIndex) == null) return null;
		if (arguments.get(outputArgIndex).getProducerArgumentReference() != null) return null;

		Evaluable evaluable = getEvaluator().getEvaluable(arguments.get(outputArgIndex));
		if (evaluable == null || evaluable instanceof FixedEvaluable) return null;

		MemoryData output = (MemoryData) evaluable.createDestination(Math.toIntExact(ownKernelSize(args)));
		if (acceptsOutput(output, args)) return output;

		output.destroy();
		return null;
	}

	/**
	 * Returns whether any argument of this process is computed for each invocation, by
	 * evaluating a producer before the kernel is dispatched, rather than bound to memory that
	 * already exists. An argument is bound rather than computed when it refers to an argument
	 * of the invocation, when its evaluable is a {@link FixedEvaluable} (the provider of a
	 * collection, or of an argument map's root delegate), when its evaluable is
	 * {@link Evaluable#isConstant() constant}, or when its evaluable is a
	 * {@link MemoryDataDestination}: a destination only allocates memory for the kernel to
	 * write, so it computes no value that work performed by the kernel could make stale.
	 *
	 * <p>A computed argument is evaluated once per invocation, so its value is the same for
	 * all of the work the kernel performs within that invocation, including every iteration
	 * of a loop compiled into the kernel. Obtaining an argument's evaluable may compile the
	 * producer of a computed argument.</p>
	 *
	 * @return true if at least one argument is computed for each invocation
	 */
	public boolean hasComputedArguments() {
		for (ArrayVariable<? extends T> argument : arguments) {
			if (argument == null || argument.getProducerArgumentReference() != null) continue;

			Evaluable evaluable = getEvaluator().getEvaluable(argument);
			if (evaluable == null || evaluable instanceof FixedEvaluable
					|| evaluable instanceof MemoryDataDestination || evaluable.isConstant()) {
				continue;
			}

			return true;
		}

		return false;
	}

	/**
	 * Returns the kernel size an invocation with the given arguments and no supplied output runs.
	 *
	 * @param args the positional arguments of the invocation
	 * @return the kernel size
	 */
	private long ownKernelSize(Object args[]) {
		long size = inferKernelSize(null, args);
		return size < 0 ? getCount() : size;
	}

	/**
	 * Returns true when an invocation of this process into the given output, with the given
	 * arguments, runs the kernel size it runs with no output ({@link #createOutput}): when
	 * {@link #inferKernelSize} accepts the output and arrives at that size. An output that does
	 * not match the batch the arguments carry, or arguments whose supplied size cannot be
	 * batched, are rejected by that inference, and the answer is then {@code false}.
	 *
	 * @param output the output, as the invocation would receive it
	 * @param args   the positional arguments of the invocation
	 * @return whether the invocation into {@code output} is sized as it is without one
	 */
	boolean acceptsOutput(Object output, Object args[]) {
		if (!(output instanceof MemoryBank)) return false;

		try {
			return inferKernelSize((MemoryBank) output, args) == ownKernelSize(args);
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	/**
	 * Clears the prepared argument snapshot so the next {@link #init} call fully re-evaluates all
	 * arguments, and destroys the constant values it held, which nothing can carry over any more.
	 *
	 * <p>Call this when argument producers may have changed since the last {@link #init} call.</p>
	 */
	public void reset() {
		replacePrepared(null);
	}

	/**
	 * Constructs an {@link AcceleratedProcessDetails} by resolving kernel arguments,
	 * creating async evaluables for arguments that require evaluation, and wiring
	 * downstream result consumers.
	 *
	 * @return the fully configured process details ready for execution
	 */
	@Override
	public AcceleratedProcessDetails construct() {
		return construct((Semaphore) null);
	}

	/**
	 * Constructs an {@link AcceleratedProcessDetails} from the most recently
	 * prepared arguments, ordering dispatch-backed argument evaluations after
	 * the given completion.
	 *
	 * @param dependsOn completion that dispatch-backed argument evaluations must chain
	 *                  on, or {@code null} when there is no dependency
	 * @return the fully configured process details ready for execution
	 * @throws IllegalStateException if no arguments have been prepared via {@link #init}
	 */
	public AcceleratedProcessDetails construct(Semaphore dependsOn) {
		PreparedArguments current = prepared;

		if (current == null) {
			throw new IllegalStateException("No arguments have been prepared");
		}

		return construct(current, dependsOn);
	}

	/**
	 * Prepares the given output and arguments, then constructs an
	 * {@link AcceleratedProcessDetails} from the resulting snapshot.
	 *
	 * <p>This is the preferred entry point for a complete invocation: the
	 * snapshot produced by preparation is carried directly into construction,
	 * so an invocation that (through argument evaluation) reaches this same
	 * factory again cannot substitute its own arguments into this one.</p>
	 *
	 * @param output Output {@link MemoryBank} to write results into; may be null for operations without output
	 * @param args Positional arguments passed at evaluation time
	 * @param dependsOn completion that dispatch-backed argument evaluations must chain
	 *                  on, or {@code null} when there is no dependency
	 * @return the fully configured process details ready for execution
	 */
	public AcceleratedProcessDetails construct(MemoryBank output, Object args[], Semaphore dependsOn) {
		return construct(prepare(output, args), dependsOn);
	}

	/**
	 * Constructs an {@link AcceleratedProcessDetails} from the given argument snapshot,
	 * ordering dispatch-backed argument evaluations after the given completion.
	 *
	 * <p>Each argument's {@link StreamingEvaluable} is requested with {@code dependsOn} when
	 * {@link StreamingEvaluable#isDispatchBacked()} reports, on the <em>pre-wrap</em> evaluable
	 * (the value in {@code kernelArgEvaluables}, before {@code async()}/{@code async(Executor)}
	 * wraps it), that it orders its own work after a supplied dependency — chaining through the
	 * provider for a device dispatch, or waiting on a worker thread before reading memory
	 * otherwise. An argument whose pre-wrap evaluable is not itself a {@link StreamingEvaluable}
	 * (a plain reference-producing {@link Evaluable}, such as the handle-only lambdas a compiled
	 * {@code Assignment} binds its source/destination to) receives {@code null} instead, even
	 * though the generic {@code async()} wrapper ({@code EvaluableStreamingAdapter}) it gets
	 * wrapped in reports {@code isDispatchBacked() == true} for such a plain evaluable.
	 * That wrapper-level report describes what the adapter's {@code request} is <em>capable</em>
	 * of (waiting on a non-null dependency before calling {@code evaluate()}), not whether this
	 * particular argument needs it: a handle-only evaluable never reads memory content during its
	 * own evaluation, and the compiled kernel's actual read of that memory is already ordered,
	 * without any host wait, by {@link AcceleratedOperation#apply(MemoryBank, Object[], Semaphore)
	 * apply}, which merges {@code dependsOn} into the operator's own dispatch semaphore
	 * independently of this per-argument decision. Forwarding {@code dependsOn} here as well would
	 * force a redundant, blocking host wait for exactly the kernel chaining this branch exists to
	 * avoid (see {@code SemaphoreChainBatchingTest#chainedMetalDispatchesShareCommandBuffer} and
	 * {@code #foreignDependencyBridgesWithoutHostWait}, which assert no such wait occurs), while
	 * providing no additional correctness guarantee: blocking it on {@code dependsOn} would also
	 * violate the non-blocking submission contract (a submit with an outstanding foreign
	 * dependency must return, and a same-provider dependency must remain free). An argument that
	 * is requested into a sized destination (built via {@code Evaluable::into} below) is always
	 * dispatch-backed: a sized destination that is only a fixed handle is bound directly instead
	 * (see below), so only a genuine kernel evaluation reaches that request.</p>
	 *
	 * <p>An argument whose evaluable is a {@link FixedEvaluable} is never requested at all. Its
	 * value is already known when the invocation is constructed and depends on no pending work
	 * &mdash; a {@link io.almostrealism.relation.Provider} of a collection or of an argument
	 * map's root delegate, or the handle that {@link MemoryDataDestination#into(Object)} returns
	 * for the sized destination allocated below &mdash; so it is bound as a resolved kernel
	 * argument, exactly like a constant or a positional reference. Requesting it through a
	 * {@link StreamingEvaluable} instead would start a dedicated thread for every invocation (a
	 * plain evaluable is wrapped by {@link Evaluable#async()}, whose executor starts one per
	 * request) only to hand back a value that was never in question, and a destination handle,
	 * marked dispatch-backed, would first wait on the host for {@code dependsOn}. Neither is
	 * needed for ordering: {@link AcceleratedOperation#apply(MemoryBank, Object[], Semaphore)
	 * apply} merges {@code dependsOn} into the kernel's own dispatch semaphore.</p>
	 *
	 * <p>Separately, an argument evaluation that is requested ahead of dispatch is never
	 * submitted to the {@code ComputeContext}'s own bounded executor while dispatch is
	 * asynchronous. Issuing a request may wait for the argument's own dispatch to be issued
	 * (its readiness, not its completion), and that readiness is itself produced on that
	 * executor, so holding one of its threads for the wait is a starvation hazard that
	 * {@code AcceleratedComputationOperation} refuses outright. The executor is used only
	 * when dispatch is synchronous, where it runs the request inline.</p>
	 *
	 * <p>An argument still does not always need a dedicated thread: {@link #isExecutorThread}
	 * reports whether the calling thread is itself a bounded executor thread of any {@code
	 * ComputeContext} &mdash; not only the one that owns this factory, since a chained argument
	 * can be evaluated from a foreign context's own pool &mdash; the only kind of thread the
	 * request must be kept off of. When it is not, the request is issued directly on the
	 * calling thread instead of a freshly spawned one, avoiding a new OS thread (and a
	 * blocking hand-off to it) at every level of a computation graph with several levels of
	 * hoisted arguments, such as a chain of reshape- or repeat-wrapped kernel results. Because
	 * the direct request reuses the argument's existing {@link StreamingEvaluable} rather than
	 * a fresh wrapper, it is delivered through the three-argument {@link
	 * StreamingEvaluable#request(Object[], Semaphore, Consumer) request} overload instead of
	 * {@link StreamingEvaluable#setDownstream}, since the same evaluable instance may be reused
	 * (and already carry a downstream) across overlapping or repeated constructions.</p>
	 *
	 * <p>The {@link AcceleratedProcessDetails} for the invocation is created before any argument
	 * is bound (it holds the argument array by reference), so that every temporary destination
	 * the invocation needs is created by the details themselves
	 * ({@link AcceleratedProcessDetails#createTemporaryDestination(Evaluable, int)}), which own it
	 * and destroy it when they are destroyed; nothing hands the details memory to own. That
	 * includes the result of an argument evaluated ahead of dispatch: rather than letting that
	 * evaluation allocate a result nothing owns, the details create the destination its evaluable
	 * provides for the invocation's arguments
	 * ({@link AcceleratedProcessDetails#createTemporaryDestinationFor(Evaluable, Object[])}),
	 * when it provides one, and the argument is evaluated into it. An argument's destination
	 * holds that argument's value for this invocation alone, and an output destination
	 * allocated while the caller supplied its own output bank is internal staging, delivered
	 * to that bank by copy-out. The one exception is an output allocated because the caller
	 * supplied none, which a plain {@code evaluate()} hands back to the caller; it is
	 * registered with the active {@link Heap} stage.</p>
	 *
	 * <p>All working state lives in locals of this method, so overlapping
	 * constructions (whether from another thread or from an argument evaluation
	 * that reenters this factory) each operate on their own state and deliver
	 * results to their own {@link AcceleratedProcessDetails}. For the same reason the
	 * {@link StreamingEvaluable}s requested here are created fresh for each construction, so that
	 * each delivers to the details produced by it; a reused one would refuse a second
	 * downstream consumer.</p>
	 *
	 * <p>The constant values the snapshot binds are kept from being destroyed until the
	 * invocation finishes (see {@link CachedConstants}): the action that ends it is registered
	 * with the details as a lease, which runs when their completion settles, and as a handler
	 * for a dispatch that is never issued; a construction that fails runs it at once. A snapshot
	 * whose constants were released since it was prepared is prepared again first.</p>
	 *
	 * @param prepared the argument snapshot to construct from
	 * @param dependsOn completion that dispatch-backed argument evaluations must chain
	 *                  on, or {@code null} when there is no dependency
	 * @return the fully configured process details ready for execution
	 */
	protected AcceleratedProcessDetails construct(PreparedArguments prepared, Semaphore dependsOn) {
		PreparedArguments bound = prepared;
		List<MemoryData> values = bound.getConstants();
		Runnable unbind = null;

		while (!values.isEmpty() && (unbind = constants.bind(values)) == null) {
			// A release raced with the publication of this snapshot, so it must not be matched again
			if (this.prepared == bound) this.prepared = bound.withoutConstants();
			bound = prepare(bound.output, bound.args);
			values = bound.getConstants();
		}

		try {
			return construct(bound, unbind, dependsOn);
		} catch (RuntimeException | Error e) {
			if (unbind != null) unbind.run();
			throw e;
		}
	}

	/**
	 * Constructs the details of an invocation from a snapshot whose constant values have been
	 * {@link CachedConstants#bind bound}; see {@link #construct(PreparedArguments, Semaphore)}.
	 *
	 * @param prepared the argument snapshot to construct from
	 * @param unbind the action that ends the invocation's binding of constant values, or
	 *               {@code null} when the snapshot binds none
	 * @param dependsOn completion that dispatch-backed argument evaluations must chain
	 *                  on, or {@code null} when there is no dependency
	 * @return the fully configured process details ready for execution
	 */
	private AcceleratedProcessDetails construct(PreparedArguments prepared, Runnable unbind,
												Semaphore dependsOn) {
		Evaluable kernelArgEvaluables[] = prepared.kernelArgEvaluables;
		MemoryData kernelArgs[] = new MemoryData[arguments.size()];

		for (int i = 0; i < kernelArgs.length; i++) {
			if (prepared.kernelArgs[i] != null) kernelArgs[i] = prepared.kernelArgs[i];
		}

		// Fresh per construction, so each delivers to the details built here (see this method's javadoc)
		StreamingEvaluable asyncEvaluables[] = new StreamingEvaluable[arguments.size()];
		int size = Math.toIntExact(prepared.kernelSize);

		// The details exist first, so that they create their own temporary destinations
		AcceleratedProcessDetails details = new AcceleratedProcessDetails(kernelArgs, size,
											outputArgIndex, outputOffset, replacements.get(), executor);

		if (unbind != null) {
			details.addDestinationLease(unbind);
			details.whenReadyFailed(failure -> unbind.run());
		}

		// First pass: determine which arguments are evaluated ahead of dispatch
		boolean[] evaluateAhead = new boolean[arguments.size()];
		boolean[] dispatchBacked = new boolean[arguments.size()];

		// See this method's javadoc: marks the indices resolved directly on the calling thread.
		boolean[] direct = new boolean[arguments.size()];

		i: for (int i = 0; i < arguments.size(); i++) {
			if (kernelArgs[i] != null) continue i;

			// A fixed value is bound directly (see this method's javadoc)
			kernelArgs[i] = fixedArgument(kernelArgEvaluables[i], prepared.args);
			if (kernelArgs[i] != null) continue i;

			// Determine if the argument can be evaluated immediately,
			// or if its evaluation may actually depend on the kernel
			// size and hence it needs to be evaluated later using
			// Evaluable::into to target a destination of the correct size
			if (kernelArgEvaluables[i] instanceof HardwareEvaluable) {
				// There is no need to attempt kernel evaluation if
				// HardwareEvaluable will not support it
				evaluateAhead[i] = !((HardwareEvaluable<?>) kernelArgEvaluables[i]).isKernel();
			} else if (kernelArgEvaluables[i] instanceof MemoryDataDestination) {
				// Kernel evaluation is not necessary, but it is preferable to
				// leverage MemoryDataDestination::createDestination anyway
				evaluateAhead[i] = false;
			} else {
				// Kernel evaluation will not be necessary, and Evaluable::evaluate
				// can be directly invoked without creating a correctly sized
				// destination
				evaluateAhead[i] = true;
			}

			if (evaluateAhead[i]) {
				Evaluable evaluable = kernelArgEvaluables[i];
				MemoryData destination = details.createTemporaryDestinationFor(evaluable, prepared.args);
				if (destination != null) evaluable = evaluable.into(destination);

				dispatchBacked[i] = evaluable instanceof StreamingEvaluable &&
						((StreamingEvaluable<?>) evaluable).isDispatchBacked();

				asyncEvaluables[i] = selectAsyncEvaluable(evaluable, direct, i);
			}
		}

		/*
		 * Second pass: create async evaluables for kernel arguments that need
		 * sized destinations. Destinations come from this factory's per-argument
		 * reuse slots when one is free; a slot that is still leased to an
		 * overlapping invocation falls back to a fresh allocation, which is
		 * tracked by the active Heap stage exactly as before. Under portable
		 * results (strict mode), the output argument is leased only when the
		 * caller supplied an output bank — its factory-created buffer is then
		 * internal staging, delivered to the caller by copy-out; without a
		 * caller output that buffer is what evaluate() hands back, so it is
		 * allocated fresh. With portable results disabled, the output buffer
		 * is leased like any other and evaluate() results are transient (see
		 * enablePortableResults).
		 */
		List<Runnable> leases = null;
		boolean outputEscapes = enablePortableResults && prepared.output == null;

		for (int i = 0; i < arguments.size(); i++) {
			if (kernelArgs[i] != null || asyncEvaluables[i] != null) continue;

			MemoryData result = null;

			if (enableDestinationReuse && (i != outputArgIndex || !outputEscapes)) {
				DestinationSlot slot = destinationSlot(i);
				Evaluable allocator = kernelArgEvaluables[i];
				result = slot.acquire(size,
						s -> (MemoryData) allocator.createDestination(s));

				if (result != null) {
					if (leases == null) leases = new ArrayList<>();
					leases.add(slot::release);
				}
			}

			if (result == null && i == outputArgIndex && prepared.output == null) {
				// See this method's javadoc: only an output with no caller destination escapes
				result = Heap.addCreatedMemory((MemoryData) kernelArgEvaluables[i].createDestination(size));
			} else if (result == null) {
				result = details.createTemporaryDestination(kernelArgEvaluables[i], size);
			}

			Evaluable sized = kernelArgEvaluables[i].into(result);
			kernelArgs[i] = fixedArgument(sized, prepared.args);
			if (kernelArgs[i] != null) continue;

			asyncEvaluables[i] = selectAsyncEvaluable(sized, direct, i);
			dispatchBacked[i] = true;
		}

		if (leases != null) {
			leases.forEach(details::addDestinationLease);
		}

		/*
		 * Set downstream on every async evaluable that is not resolved directly (see this
		 * method's javadoc), passing the specific details instance.
		 */
		for (int i = 0; i < asyncEvaluables.length; i++) {
			if (asyncEvaluables[i] == null || kernelArgs[i] != null || direct[i]) continue;
			asyncEvaluables[i].setDownstream(result(i, details));
		}

		/*
		 * Now that every StreamingEvaluable is configured to deliver
		 * results to the new AcceleratedProcessDetails, their work
		 * can be initiated via StreamingEvaluable#request. A direct evaluable delivers
		 * through the three-argument overload instead, since it was not given a downstream above.
		 */
		for (int i = 0; i < asyncEvaluables.length; i++) {
			if (asyncEvaluables[i] == null || kernelArgs[i] != null) continue;

			Semaphore argDependsOn = dispatchBacked[i] ? dependsOn : null;

			if (direct[i]) {
				asyncEvaluables[i].request(prepared.args, argDependsOn, result(i, details));
			} else {
				asyncEvaluables[i].request(prepared.args, argDependsOn);
			}
		}

		/* The details are ready */
		return details;
	}

	/**
	 * Returns the value of an argument whose evaluable is a {@link FixedEvaluable}, so that
	 * {@link #construct(PreparedArguments, Semaphore) construct} can bind it as a resolved
	 * kernel argument of the invocation instead of requesting it asynchronously.
	 *
	 * <p>A fixed evaluable's value is predetermined: it does not depend on the invocation's
	 * arguments, and producing it reads no memory that pending work could still be writing.
	 * A value that is not {@link MemoryData} is left to the ordinary request path, so that
	 * such an argument is rejected exactly where it always was.</p>
	 *
	 * @param evaluable the evaluable of one kernel argument
	 * @param args      the invocation's positional arguments
	 * @return the fixed value, or {@code null} when the evaluable is not a {@link FixedEvaluable}
	 *         or its value is not {@link MemoryData}
	 */
	private static MemoryData fixedArgument(Evaluable<?> evaluable, Object[] args) {
		if (!(evaluable instanceof FixedEvaluable)) return null;

		Object value = evaluable.evaluate(args);
		return value instanceof MemoryData ? (MemoryData) value : null;
	}

	/**
	 * Chooses how a kernel argument's evaluation is dispatched, applying the same
	 * {@link #isExecutorThread} selection (see {@link #construct(PreparedArguments, Semaphore)
	 * construct}'s javadoc) to both the evaluate-ahead pass and the sized-destination pass,
	 * so the two can no longer diverge in how they schedule an argument request.
	 *
	 * @param evaluable the (possibly {@code into(...)}-wrapped) evaluable to select a
	 *                  dispatch strategy for
	 * @param direct    marked {@code true} at {@code index} when the returned evaluable
	 *                  must be requested directly on the calling thread via the
	 *                  three-argument {@link StreamingEvaluable#request(Object[], Semaphore,
	 *                  Consumer) request} overload, rather than given a downstream and
	 *                  requested via the two-argument overload
	 * @param index     the argument index this selection is for
	 * @return the {@link StreamingEvaluable} to request the argument's evaluation through
	 */
	private StreamingEvaluable selectAsyncEvaluable(Evaluable evaluable, boolean[] direct, int index) {
		boolean streaming = evaluable instanceof StreamingEvaluable;

		if (!Hardware.getLocalHardware().isAsync()) {
			return evaluable.async(this::execute);
		} else if (streaming && !isExecutorThread.getAsBoolean()) {
			direct[index] = true;
			return (StreamingEvaluable) evaluable;
		} else {
			return evaluable.async();
		}
	}

	/**
	 * Creates a result consumer for the specified argument index that delivers to
	 * the given {@link AcceleratedProcessDetails} instance.
	 *
	 * <p>This method captures the specific details instance in the returned lambda,
	 * ensuring that async results are delivered to the correct details even when
	 * multiple constructions overlap.</p>
	 *
	 * <p>The returned consumer is a {@link CompletionConsumer}, so a producer that issues
	 * its work asynchronously can deliver the argument together with the {@link
	 * io.almostrealism.streams.Semaphore} for its completion instead of blocking the
	 * host until the argument's contents are valid. The completion is recorded via
	 * {@link AcceleratedProcessDetails#result(int, Object, io.almostrealism.streams.Semaphore)}
	 * and merged into the kernel dispatch's {@code dependsOn}.</p>
	 *
	 * @param index the argument index
	 * @param targetDetails the specific details instance to deliver results to
	 * @return a consumer that delivers results to the target details
	 */
	protected Consumer<Object> result(int index, AcceleratedProcessDetails targetDetails) {
		return (CompletionConsumer<Object>)
				(result, completion) -> targetDetails.result(index, result, completion);
	}

	/**
	 * Executes a runnable either asynchronously via the executor or synchronously on the calling thread.
	 *
	 * <p>When {@link Hardware#isAsync()} is true, the runnable is submitted to the configured executor.
	 * Otherwise it is run directly on the calling thread.</p>
	 *
	 * @param r The runnable to execute
	 */
	protected void execute(Runnable r) {
		if (Hardware.getLocalHardware().isAsync()) {
			executor.execute(r);
		} else {
			r.run();
		}
	}

	/**
	 * Immutable snapshot of the argument state prepared for one combination of
	 * output and positional arguments.
	 *
	 * <p>An instance is only created once every argument slot has been fully
	 * resolved, so any consumer can rely on the invariant that each slot holds
	 * either a pre-resolved {@link MemoryData} in {@link #kernelArgs} or an
	 * {@link Evaluable} in {@link #kernelArgEvaluables} (slots whose argument
	 * variable is absent hold the pre-resolved null). Because the snapshot is
	 * immutable, a construction that overlaps with the preparation of different
	 * arguments — from another thread, or from an argument evaluation that
	 * reenters the same operation — always observes consistent state.</p>
	 *
	 * <p>The one exception is the snapshot {@link #withoutConstants()} returns, which holds
	 * only evaluables and never {@link #matches matches} an invocation, so no invocation uses
	 * it; a preparation only carries its evaluables over.</p>
	 */
	protected static class PreparedArguments {
		/** The output {@link MemoryBank} this snapshot was prepared for. */
		private final MemoryBank output;
		/** The positional arguments this snapshot was prepared for. */
		private final Object args[];
		/** Resolved kernel size (number of parallel work items). */
		private final long kernelSize;
		/** Pre-resolved {@link MemoryData} instances for each kernel argument slot. */
		private final MemoryData kernelArgs[];
		/** {@link Evaluable} instances for kernel arguments that could not be statically resolved. */
		private final Evaluable kernelArgEvaluables[];
		/**
		 * Whether an invocation can use this snapshot as it is. A snapshot whose constant values
		 * were released only carries its evaluables over to the next preparation.
		 */
		private final boolean complete;

		/**
		 * Captures a fully resolved argument snapshot.
		 *
		 * @param output Output {@link MemoryBank} the snapshot was prepared for; may be null
		 * @param args Positional arguments the snapshot was prepared for
		 * @param kernelSize Resolved kernel size for the invocation
		 * @param kernelArgs Pre-resolved {@link MemoryData} for each argument slot
		 * @param kernelArgEvaluables {@link Evaluable} for each argument slot not covered by kernelArgs
		 */
		private PreparedArguments(MemoryBank output, Object args[], long kernelSize,
								  MemoryData kernelArgs[], Evaluable kernelArgEvaluables[]) {
			this(output, args, kernelSize, kernelArgs, kernelArgEvaluables, true);
		}

		/**
		 * Captures an argument snapshot.
		 *
		 * @param output Output {@link MemoryBank} the snapshot was prepared for; may be null
		 * @param args Positional arguments the snapshot was prepared for
		 * @param kernelSize Resolved kernel size for the invocation
		 * @param kernelArgs Pre-resolved {@link MemoryData} for each argument slot
		 * @param kernelArgEvaluables {@link Evaluable} for each argument slot not covered by kernelArgs
		 * @param complete whether every slot is resolved, so that an invocation may use it
		 */
		private PreparedArguments(MemoryBank output, Object args[], long kernelSize,
								  MemoryData kernelArgs[], Evaluable kernelArgEvaluables[],
								  boolean complete) {
			this.output = output;
			this.args = args;
			this.kernelSize = kernelSize;
			this.kernelArgs = kernelArgs;
			this.kernelArgEvaluables = kernelArgEvaluables;
			this.complete = complete;
		}

		/**
		 * Returns a snapshot that keeps the {@link #getEvaluable(int) evaluable} of every slot
		 * and no value: the start of the next preparation once the constant values of this one
		 * are released. It never {@link #matches matches} an invocation, so the next preparation
		 * binds every value again, carrying the evaluables over and evaluating each constant anew.
		 *
		 * @return the snapshot without values
		 */
		protected PreparedArguments withoutConstants() {
			return new PreparedArguments(output, args, kernelSize,
					new MemoryData[kernelArgs.length], kernelArgEvaluables, false);
		}

		/**
		 * Returns true if this snapshot was prepared for exactly the given output
		 * and argument identities.
		 *
		 * @param output Output {@link MemoryBank} for the invocation being prepared
		 * @param args Positional arguments for the invocation being prepared
		 * @return True if this snapshot can be reused for the invocation
		 */
		protected boolean matches(MemoryBank output, Object args[]) {
			return complete && output == this.output &&
					Arrays.equals(args, this.args, (a, b) -> a == b ? 0 : 1);
		}

		/**
		 * Returns the {@link Evaluable} this snapshot resolved an argument slot with. It does not
		 * depend on the output or the arguments of an invocation, so a snapshot prepared for a
		 * different output or different arguments carries it over instead of resolving it again.
		 *
		 * @param index the argument slot
		 * @return the evaluable, or null if the slot was resolved without one
		 */
		protected Evaluable getEvaluable(int index) {
			return kernelArgEvaluables[index];
		}

		/**
		 * Returns the value this snapshot evaluated for a constant argument slot: the value of
		 * the slot's {@link #getEvaluable(int) evaluable}, which a snapshot carrying that
		 * evaluable over also carries over. A constant does not depend on the output or the
		 * arguments of an invocation, so a snapshot prepared for a different output or different
		 * arguments reuses it instead of evaluating it again, which would allocate a new copy of
		 * it on every invocation whose output changes.
		 *
		 * @param index the argument slot
		 * @return the constant value, or null if this snapshot resolved the slot without
		 *         evaluating its evaluable
		 */
		protected MemoryData getConstant(int index) {
			// Known limitation: a constant destroyed since it was evaluated (e.g. by a Heap stage exit) is carried over rather than re-evaluated
			return kernelArgEvaluables[index] == null ? null : kernelArgs[index];
		}

		/**
		 * Returns the values of every slot this snapshot resolved by evaluating a constant
		 * (see {@link #getConstant(int)}), which an invocation built from it reads.
		 *
		 * @return the constant values, in slot order
		 */
		protected List<MemoryData> getConstants() {
			return IntStream.range(0, kernelArgs.length).mapToObj(this::getConstant)
					.filter(Objects::nonNull).toList();
		}

		/**
		 * Asks the evaluable of every slot this snapshot resolved by evaluating a constant
		 * (see {@link #getConstant(int)}) to {@link Evaluable#releaseCachedValues() release}
		 * what it cached while producing that value.
		 */
		protected void releaseConstantEvaluables() {
			for (int i = 0; i < kernelArgEvaluables.length; i++) {
				if (getConstant(i) != null) kernelArgEvaluables[i].releaseCachedValues();
			}
		}
	}

	/**
	 * Determines the kernel size for a fixed-count process evaluated into a destination,
	 * accounting for a batch of items.
	 *
	 * <p>A process declared over a single item is run once per item when it is supplied a batch.
	 * The batch is carried by the arguments: an argument the process references through a
	 * {@link ProducerArgumentReference} declares a fixed per-item size, and the supplied
	 * collection holds a whole number of those items. That whole number is the batch factor, so
	 * the kernel size is {@code declaredCount} times the batch factor the referenced arguments
	 * supply, and each item is reduced (or transformed) independently. When no referenced
	 * argument carries more than its declared size, the declared count is returned unchanged.</p>
	 *
	 * <p>Every referenced argument that carries more than one item must carry the same number of
	 * them: the kernel reads each batched argument index-parametrically, so a second argument
	 * supplied for fewer items than the kernel count would be read past the data it holds.
	 * Conflicting non-unit batch factors are rejected rather than mapped to an out-of-bounds read.
	 * This includes an argument supplied at exactly its declared size (a single item) alongside a
	 * batch: it is not broadcast across the items but read index-parametrically like every other
	 * referenced argument, so items after the first would read past its data. An argument
	 * supplied larger than its declared size but not a whole number of items is malformed and is
	 * likewise rejected. An argument supplied <em>smaller</em> than its declared per-item size is
	 * also rejected: the kernel reads {@code declaredSize} values per item at index-parametric
	 * positions, so an undersized buffer would be read past its data regardless of the batch.</p>
	 *
	 * <p>The modulo wrap in {@code PassThroughProducer#getValueAt} does not confine these reads:
	 * the compiled reduction addresses each referenced argument at the kernel's index-parametric
	 * position, so nothing limits a kernel index to an argument's declared size. That is why a
	 * single-item argument cannot be broadcast across a batch: items after the first would read
	 * values past its data.</p>
	 *
	 * <p>Deriving the kernel size from the data actually supplied (rather than from the
	 * destination) keeps a destination honest: the caller-supplied destination must then match
	 * this size, so a destination whose count is not the batch the arguments describe is still
	 * rejected by the ordinary destination check. It also keeps the size within the bounds of
	 * the supplied data: a fixed-count process only takes its own declared output shape when no
	 * destination is supplied, so the batch is applied only where the caller has provided a
	 * destination large enough to hold it.</p>
	 *
	 * @param declaredCount the process's declared (single-item) count
	 * @param args          the positional arguments for this invocation
	 * @return the batched kernel size, or {@code declaredCount} when no batch is indicated
	 */
	private long batchedKernelSize(long declaredCount, Object args[]) {
		if (declaredCount <= 0) {
			return declaredCount;
		}

		long batchFactor = 1;
		boolean singleItemArgument = false;

		for (int i = 0; i < arguments.size(); i++) {
			ArrayVariable<? extends T> argument = arguments.get(i);
			if (argument == null || i == outputArgIndex) continue;

			ProducerArgumentReference reference = argument.getProducerArgumentReference();
			if (reference == null) continue;

			int refIndex = reference.getReferencedArgumentIndex();
			if (refIndex < 0 || refIndex >= args.length || !(args[refIndex] instanceof MemoryData)) {
				continue;
			}

			long declaredSize = reference instanceof Shape ?
					((Shape<?>) reference).getShape().getTotalSizeLong() : -1;
			if (declaredSize <= 0) continue;

			long suppliedSize = ((MemoryData) args[refIndex]).getMemLength();
			if (suppliedSize == declaredSize) {
				singleItemArgument = true;
				continue;
			}

			if (suppliedSize < declaredSize) {
				throw new IllegalArgumentException("Referenced argument supplied size (" +
						suppliedSize + ") is smaller than its declared per-item size (" +
						declaredSize + "); an index-parametric reference reads its declared " +
						"size per item and would read past the supplied data");
			}

			if (suppliedSize % declaredSize != 0) {
				throw new IllegalArgumentException("Referenced argument supplied size (" +
						suppliedSize + ") is not a whole multiple of its declared per-item size (" +
						declaredSize + "); a batched fixed-count argument must supply a whole " +
						"number of items");
			}

			long factor = suppliedSize / declaredSize;
			if (batchFactor > 1 && factor != batchFactor) {
				throw new IllegalArgumentException("Conflicting batch factors (" + batchFactor +
						" and " + factor + ") across referenced arguments; every batched argument " +
						"must supply the same number of items");
			}

			batchFactor = factor;
		}

		if (batchFactor > 1 && singleItemArgument) {
			throw new IllegalArgumentException("A referenced argument supplied for a single item " +
					"cannot accompany a batch of " + batchFactor + " items; the kernel reads every " +
					"referenced argument index-parametrically, so a single-item argument would be " +
					"read past its data rather than shared across the batch");
		}

		return declaredCount * batchFactor;
	}

	/**
	 * Returns the reuse slot for the given argument index, creating the slot array
	 * on first use.
	 *
	 * @param index the argument index
	 * @return the slot for that argument
	 */
	private synchronized DestinationSlot destinationSlot(int index) {
		if (destinationSlots == null) {
			destinationSlots = new DestinationSlot[arguments.size()];
			for (int i = 0; i < destinationSlots.length; i++) {
				destinationSlots[i] = new DestinationSlot();
			}
		}

		return destinationSlots[index];
	}

	/**
	 * Releases the values of constant arguments this factory evaluated and cached, so that the
	 * next invocation evaluates them again. The prepared snapshot is replaced by one that keeps
	 * the {@link Evaluable} of every argument, so nothing is resolved or compiled again; only
	 * the constant values are. The evaluables of those constant arguments are asked to
	 * {@link Evaluable#releaseCachedValues() release} what they cached in turn, since they were
	 * evaluated only to produce the values released here. The output and the other arguments of
	 * an invocation are not owned by this factory and are left alone.
	 *
	 * <p>Called after a single evaluation of the owning operation (see
	 * {@link io.almostrealism.relation.Producer#evaluate(Object...)}). It may run while another
	 * invocation of the operation is in progress, on any thread: the values that invocation bound
	 * are destroyed only once it has finished (see {@link CachedConstants}).</p>
	 */
	public void releaseConstants() {
		PreparedArguments current = prepared;
		replacePrepared(current == null ? null : current.withoutConstants());
		if (current != null) current.releaseConstantEvaluables();
	}

	/**
	 * Replaces the prepared snapshot and releases the constant argument values this factory
	 * evaluated, which no snapshot prepared from {@code replacement} carries over: every
	 * constant is owned by the snapshots that refer to it, and they are all superseded here.
	 *
	 * @param replacement the snapshot later preparations start from, or {@code null} to
	 *                    resolve every argument again
	 */
	private void replacePrepared(PreparedArguments replacement) {
		prepared = replacement;
		constants.release();
	}

	/**
	 * Destroys the destination buffers held by this factory's reuse slots and the constant
	 * argument values it evaluated. Called when the owning operation is destroyed; a buffer
	 * still leased to an in-flight invocation is left for garbage collection rather than
	 * destroyed underneath it.
	 */
	public void destroy() {
		DestinationSlot[] slots;

		synchronized (this) {
			slots = destinationSlots;
			destinationSlots = null;
		}

		if (slots != null) {
			for (DestinationSlot slot : slots) {
				slot.destroy();
			}
		}

		constants.release();
	}

	/**
	 * A single-buffer destination reuse slot for one kernel argument position.
	 *
	 * <p>An invocation checks the slot's buffer out with {@link #acquire(int, IntFunction)}
	 * and returns it by running the release callback recorded on its
	 * {@link AcceleratedProcessDetails} once the invocation's completion chain has fired.
	 * While the buffer is checked out, an overlapping invocation of the same operation
	 * receives {@code null} and allocates a fresh, unpooled destination — reuse is
	 * opportunistic and never shares a buffer between in-flight invocations.</p>
	 *
	 * <p>Argument sizes are stable for a given operation in steady state, so a single
	 * cached buffer per argument position captures nearly all reuse; a size change
	 * destroys the cached buffer and allocates at the new size, mirroring
	 * {@link org.almostrealism.hardware.mem.MemoryBankProvider}. A buffer destroyed
	 * externally (its memory released elsewhere) is detected via {@link MemoryData#getMem()}
	 * and replaced.</p>
	 *
	 * <p>Buffers are leased only while they remain internal to the invocation. The
	 * output argument's buffer participates when the caller supplied an output bank
	 * (the factory buffer is then staging, delivered by copy-out); when no output was
	 * supplied it is what {@code evaluate()} returns to the caller, so under
	 * {@link #enablePortableResults} (the default) it is allocated fresh, and with
	 * portable results disabled it is leased like any other — trading the
	 * hold-it-indefinitely guarantee for allocation-rate and memory improvements.</p>
	 */
	public static class DestinationSlot {
		/** The cached destination buffer, or null before first use or after destruction. */
		private MemoryData bank;
		/** Element size the cached buffer was allocated for. */
		private int size;
		/** True while the buffer is leased to an in-flight invocation. */
		private boolean inUse;

		/**
		 * Checks the slot's buffer out for one invocation, allocating or replacing it
		 * as needed.
		 *
		 * @param requestedSize the destination size for this invocation
		 * @param allocate      allocates a new destination of a given size
		 * @return the leased buffer, or {@code null} when the slot is already leased
		 *         (the caller should allocate an unpooled destination)
		 */
		public synchronized MemoryData acquire(int requestedSize, IntFunction<MemoryData> allocate) {
			if (inUse) return null;

			if (bank == null || bank.getMem() == null || size != requestedSize) {
				if (bank != null && bank.getMem() != null) {
					bank.destroy();
				}

				bank = allocate.apply(requestedSize);
				size = requestedSize;
			}

			if (bank == null) return null;

			inUse = true;
			return bank;
		}

		/** Returns the leased buffer to this slot for the next invocation. */
		public synchronized void release() {
			inUse = false;
		}

		/**
		 * Destroys the cached buffer unless it is currently leased, in which case it is
		 * abandoned to garbage collection instead of being destroyed mid-invocation.
		 */
		public synchronized void destroy() {
			if (!inUse && bank != null && bank.getMem() != null) {
				bank.destroy();
			}

			bank = null;
			size = 0;
		}
	}

	@Override
	public Console console() { return Hardware.console; }
}
