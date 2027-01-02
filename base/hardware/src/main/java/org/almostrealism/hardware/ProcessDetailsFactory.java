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

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReferenceArray;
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
 *     result = prepared.createOutput(i);
 * else // created by, and destroyed with, the details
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
	 * <p><b>Defaults to disabled</b> because reuse once deadlocked a multi-channel real-scene
	 * render on the Metal backend: the release callback ran on the device-completion pool and
	 * needed the {@link AcceleratedProcessDetails} monitor, which another thread held while
	 * synchronously awaiting that same completion. The monitor is no longer held while a thread
	 * waits (see {@link AcceleratedProcessDetails#releaseDestinationLeases()}), but reuse has not
	 * been verified on Metal since, so it stays disabled until it is.</p>
	 *
	 * <p>This flag governs only the reuse of slots. The release callbacks themselves
	 * ({@link AcceleratedProcessDetails#addDestinationLease(Runnable)}) are used whatever its
	 * value: an {@link EvaluationPass} releases each reader's hold on a shared result through
	 * them.</p>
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

	/** Ordered list of array variables representing kernel arguments, including output. */
	private List<ArrayVariable<? extends T>> arguments;
	/** Index of the output argument in {@link #arguments}; negative if no output is used. */
	private int outputArgIndex;
	/** Offset of the result within the output argument, stamped on every constructed {@link AcceleratedProcessDetails}. */
	private int outputOffset;

	/** Supplier of the memory replacement manager, used to redirect memory from one provider to another. */
	private Supplier<MemoryReplacementManager> replacements;

	/**
	 * The evaluator in use and everything obtained from it, replaced as a whole when the evaluator
	 * changes or this factory is {@link #reset()}. An operation that needs more than one of these
	 * reads this field once, so that what it uses always belongs together.
	 */
	private volatile Resolution resolution;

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

		this.arguments = arguments;
		this.resolution = new Resolution(new ProcessArgumentEvaluator() {
			@Override
			public <T> Evaluable<? extends Multiple<T>> getEvaluable(ArrayVariable<T> argument) {
				return argument.getProducer().get();
			}
		});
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

	public ProcessArgumentEvaluator getEvaluator() { return resolution.evaluator; }

	/**
	 * Sets the evaluator that resolves argument {@link Evaluable}s. When it differs from the current
	 * one, the evaluables obtained from the previous evaluator, and the snapshot whose constants were
	 * computed with them, are both discarded, and {@link #reset()} is performed with the new
	 * evaluator in place. This factory is locked meanwhile, as it is while an evaluable is
	 * obtained, so nothing obtained from the previous evaluator is kept once this method returns.
	 *
	 * @param evaluator the evaluator
	 */
	public synchronized void setEvaluator(ProcessArgumentEvaluator evaluator) {
		if (getEvaluator() == evaluator) return;

		this.resolution = new Resolution(evaluator);
		reset();
	}

	/**
	 * Resolves, once, the {@link Evaluable} of every argument that does not refer to an argument
	 * of an invocation, so that obtaining them, and compiling the kernels of those that are
	 * computations, is done now rather than by the first invocation. Neither depends on the
	 * output or the arguments of an invocation (see {@link #prepare}), so every invocation uses
	 * the evaluables resolved here. An operation calls this when it is loaded, which is when
	 * {@code get()} compiles it, so its first run costs what later runs do.
	 */
	public synchronized void prepareEvaluables() {
		for (int i = 0; i < arguments.size(); i++) {
			if (!isEvaluated(i)) continue;

			// The kernel of a computation is created on first use otherwise, at every level
			// of wrapping
			Evaluable kernel = resolution.getEvaluable(i);
			while (kernel instanceof HardwareEvaluable<?>) {
				kernel = ((HardwareEvaluable<?>) kernel).getKernel().getValue();
			}
		}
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
	 * the {@link Resolution} it was built from once every argument slot has been resolved. A failure
	 * during preparation (for example, a kernel compilation error raised while
	 * obtaining an argument's {@link Evaluable}) therefore leaves the previous
	 * snapshot untouched, and a reentrant invocation triggered by evaluating a
	 * constant argument can never observe a partially populated snapshot.</p>
	 *
	 * <p>Neither an argument's {@link Evaluable} nor the value of a constant argument depends on
	 * the output or the arguments of an invocation. A snapshot rebuilt because they changed uses
	 * the evaluables this factory has already obtained, and carries the constants over from the
	 * previous snapshot, rather than compiling and evaluating them again. An operation evaluated
	 * into a different destination on every invocation would otherwise allocate a new copy of each
	 * constant argument every time. A constant released since it was evaluated is the exception:
	 * it is evaluated again, whether or not the output and the arguments changed.</p>
	 *
	 * <p>Every argument is resolved with the evaluator that was in use when preparation began. If
	 * this factory is {@link #reset()} or given another evaluator in the meantime, the snapshot
	 * still serves the invocation it was prepared for, which is treated as having preceded the
	 * change, but it is not kept for a later one.</p>
	 *
	 * @param output Output {@link MemoryBank} to write results into; may be null for operations without output
	 * @param args Positional arguments passed at evaluation time
	 * @return The fully prepared argument snapshot for this combination of output and arguments
	 */
	protected PreparedArguments prepare(MemoryBank output, Object args[]) {
		Resolution current = resolution;
		PreparedArguments existing = current.prepared;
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

			kernelArgEvaluables[i] = current.getEvaluable(i);

			if (kernelArgEvaluables[i] == null) {
				throw new UnsupportedOperationException();
			}

			if (enableConstantCache && kernelSize > 0 && kernelArgEvaluables[i].isConstant()) {
				kernelArgs[i] = existing == null ? null : existing.getConstant(i);
				if (kernelArgs[i] == null) {
					kernelArgs[i] = (MemoryData) kernelArgEvaluables[i].evaluate(args);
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

		PreparedArguments result = new PreparedArguments(this, output, args, kernelSize,
												kernelArgs, kernelArgEvaluables);

		synchronized (this) {
			// Out of reach of later invocations if the resolution has been replaced
			current.prepared = result;
		}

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

		Evaluable evaluable = resolution.getEvaluable(outputArgIndex);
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
		Resolution current = resolution;
		return IntStream.range(0, arguments.size())
				.anyMatch(i -> isEvaluated(i) && isComputed(current.getEvaluable(i)));
	}

	/**
	 * Returns whether the value of an argument comes from an {@link Evaluable} of its own, rather
	 * than from an argument of the invocation.
	 *
	 * @param index the argument index
	 * @return true if there is an argument at the position and it refers to no invocation argument
	 */
	private boolean isEvaluated(int index) {
		ArrayVariable<? extends T> argument = arguments.get(index);
		return argument != null && argument.getProducerArgumentReference() == null;
	}

	/**
	 * Returns whether an argument with the given evaluable is computed for each invocation rather
	 * than bound, as {@link #hasComputedArguments()} describes.
	 *
	 * @param evaluable the evaluable of an argument, or null
	 * @return true if the argument is computed
	 */
	private static boolean isComputed(Evaluable<?> evaluable) {
		return evaluable != null && !(evaluable instanceof FixedEvaluable)
				&& !(evaluable instanceof MemoryDataDestination) && !evaluable.isConstant();
	}

	/**
	 * Returns a function that provides the {@link #getArgumentKernel(int, Evaluable) kernel} of each
	 * argument, by position. Every argument is resolved with the evaluator in use when this method
	 * is called, even if this factory is {@link #reset()} or given another one before the function
	 * has been applied to all of them.
	 *
	 * @return provides the kernel, or null if the argument is not simply the result of one
	 */
	IntFunction<AcceleratedComputationEvaluable<?>> getArgumentKernels() {
		Resolution current = resolution;
		return index -> getArgumentKernel(index, isEvaluated(index) ? current.getEvaluable(index) : null);
	}

	/**
	 * Returns the compiled kernel whose result is an argument, which an {@link EvaluationPass} may
	 * evaluate to provide it, given the evaluable obtained for the argument. This process writes
	 * its own output, so no kernel provides that. What this factory holds for the argument is not
	 * consulted, so the answer for a {@link PreparedArguments snapshot} does not change when this
	 * factory is {@link #reset()} or is given another evaluator.
	 *
	 * @param index     the argument index
	 * @param evaluable the evaluable of the argument, or null
	 * @return the kernel, or null if the argument is the output or is not simply the result of one
	 */
	AcceleratedComputationEvaluable<?> getArgumentKernel(int index, Evaluable<?> evaluable) {
		if (index == outputArgIndex || !isEvaluated(index) || !isComputed(evaluable)) return null;

		Evaluable<?> kernel = evaluable.getDestinationOperation();
		return kernel instanceof AcceleratedComputationEvaluable ?
				(AcceleratedComputationEvaluable<?>) kernel : null;
	}

	/** Returns the number of kernel arguments, including the output. */
	int getArgumentCount() { return arguments.size(); }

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
	 * batched, are rejected by that inference, and the answer is then {@code false}. So is the
	 * answer for an output with fewer elements than the kernel size, which the inference lets
	 * through when its count is one although the kernel would write past its end.
	 *
	 * @param output the output, as the invocation would receive it
	 * @param args   the positional arguments of the invocation
	 * @return whether the invocation into {@code output} is sized as it is without one
	 */
	boolean acceptsOutput(Object output, Object args[]) {
		if (!(output instanceof MemoryBank)) return false;

		try {
			long kernelSize = inferKernelSize((MemoryBank) output, args);
			return kernelSize == ownKernelSize(args) && kernelSize <= ((MemoryBank) output).getMemLength();
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	/**
	 * Clears the prepared argument snapshot, and the evaluables this factory has obtained, so
	 * the next {@link #init} call obtains every argument's evaluable again and fully re-evaluates it.
	 *
	 * <p>Call this when argument producers may have changed since the last {@link #init} call.</p>
	 */
	public synchronized void reset() {
		this.resolution = new Resolution(getEvaluator());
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
		PreparedArguments current = resolution.prepared;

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
	 * ({@link PreparedArguments#getEvaluable(int)}, before {@code async()}/{@code async(Executor)}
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
	 * {@link PreparedArguments#createOutput(int) created} by its owner, which registers it with the
	 * active {@link Heap} stage unless an {@link EvaluationPass} issued the invocation and shares
	 * the output among its readers.</p>
	 *
	 * <p>All working state lives in locals of this method, so overlapping
	 * constructions (whether from another thread or from an argument evaluation
	 * that reenters this factory) each operate on their own state and deliver
	 * results to their own {@link AcceleratedProcessDetails}. For the same reason the
	 * {@link StreamingEvaluable}s requested here are created fresh for each construction, so that
	 * each delivers to the details produced by it; a reused one would refuse a second
	 * downstream consumer.</p>
	 *
	 * <p>The arguments that are results of other kernels are not requested by this construction at
	 * all when an {@link EvaluationPass} has evaluated them. The outermost construction performs the
	 * pass, over every kernel beneath it, and each of those kernels is then constructed from a
	 * snapshot that already holds its {@link PreparedArguments#withResults results}: a kernel that
	 * several others read is dispatched once, and constructions are not nested. A pass waits for
	 * each kernel to be issued, which a bounded executor thread must not do, so when the construction
	 * takes place on one, the whole pass moves to a single thread of its own and delivers its results
	 * to the details from there. The same kernels are dispatched, each once, on either thread.</p>
	 *
	 * <p>A snapshot describes the arguments of the factory that prepared it, so it is constructed
	 * only by that factory. A pass retains the instructions of every factory it prepares a snapshot
	 * with until it ends, so that the factory is not replaced in the meantime.</p>
	 *
	 * @param prepared the argument snapshot to construct from
	 * @param dependsOn completion that dispatch-backed argument evaluations must chain
	 *                  on, or {@code null} when there is no dependency
	 * @return the fully configured process details ready for execution
	 * @throws IllegalArgumentException if the snapshot was prepared by another factory
	 */
	protected AcceleratedProcessDetails construct(PreparedArguments prepared, Semaphore dependsOn) {
		if (prepared.getFactory() != this) {
			throw new IllegalArgumentException("Arguments prepared by another factory");
		} else if (prepared.hasResults()) {
			return constructDetails(prepared, dependsOn);
		} else if (Hardware.getLocalHardware().isAsync() && isExecutorThread.getAsBoolean()) {
			AcceleratedProcessDetails details = constructDetails(prepared, dependsOn);

			// Results are delivered in order, so a failure always precedes the delivery of the last
			IntStream.range(0, arguments.size()).filter(i -> prepared.getKernel(i) != null).max()
					.ifPresent(last -> new Thread(() -> details.request(last, () -> {
						try (EvaluationPass pass = new EvaluationPass(prepared, dependsOn)) {
							prepared.withResults(pass.evaluateArguments()).deliverResults(details);
						}
					}), "Async Evaluable").start());

			return details;
		}

		try (EvaluationPass pass = new EvaluationPass(prepared, dependsOn)) {
			return constructDetails(prepared.withResults(pass.evaluateArguments()), dependsOn);
		}
	}

	/**
	 * Performs {@link #construct(PreparedArguments, Semaphore)} for every argument except those an
	 * {@link EvaluationPass} provides, which are delivered here if the snapshot already holds them
	 * and are otherwise left for the pass to deliver to the details.
	 *
	 * @param prepared  the argument snapshot to construct from
	 * @param dependsOn completion that dispatch-backed argument evaluations must chain
	 *                  on, or {@code null} when there is no dependency
	 * @return the fully configured process details ready for execution
	 */
	private AcceleratedProcessDetails constructDetails(PreparedArguments prepared, Semaphore dependsOn) {
		MemoryData kernelArgs[] = prepared.copyKernelArguments();

		// Fresh per construction, so each delivers to the details built here (see this method's javadoc)
		StreamingEvaluable asyncEvaluables[] = new StreamingEvaluable[arguments.size()];
		int size = prepared.getKernelSize();

		// The details exist first, so that they create their own temporary destinations
		AcceleratedProcessDetails details = new AcceleratedProcessDetails(kernelArgs, size,
											outputArgIndex, outputOffset, replacements.get(), executor);

		// First pass: determine which arguments are evaluated ahead of dispatch
		boolean[] evaluateAhead = new boolean[arguments.size()];
		boolean[] dispatchBacked = new boolean[arguments.size()];

		// See this method's javadoc: marks the indices resolved directly on the calling thread.
		boolean[] direct = new boolean[arguments.size()];

		// The arguments an evaluation pass delivers, which are neither bound nor requested here
		boolean[] provided = new boolean[arguments.size()];

		i: for (int i = 0; i < arguments.size(); i++) {
			provided[i] = prepared.getKernel(i) != null;
			if (kernelArgs[i] != null || provided[i]) continue i;

			// A fixed value is bound directly (see this method's javadoc)
			kernelArgs[i] = fixedArgument(prepared.getEvaluable(i), prepared.getArguments());
			if (kernelArgs[i] != null) continue i;

			// An argument that depends on the kernel size is evaluated in the
			// second pass, into a destination of that size; any other can be
			// evaluated immediately
			evaluateAhead[i] = !prepared.getEvaluable(i).isSizedByReader();

			if (evaluateAhead[i]) {
				Evaluable evaluable = prepared.getEvaluable(i);
				MemoryData destination = details.createTemporaryDestinationFor(evaluable, prepared.getArguments());
				if (destination != null) evaluable = evaluable.into(destination);

				dispatchBacked[i] = evaluable instanceof StreamingEvaluable &&
						((StreamingEvaluable<?>) evaluable).isDispatchBacked();

				asyncEvaluables[i] = selectAsyncEvaluable(evaluable, direct, i, details);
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
		boolean outputEscapes = enablePortableResults && prepared.getOutput() == null;

		for (int i = 0; i < arguments.size(); i++) {
			if (kernelArgs[i] != null || asyncEvaluables[i] != null || provided[i]) continue;

			MemoryData result = i == outputArgIndex && outputEscapes ? null :
					leaseDestination(i, size, prepared.getEvaluable(i), details::addDestinationLease);

			if (result == null && i == outputArgIndex && prepared.getOutput() == null) {
				// See this method's javadoc: only an output with no caller destination escapes
				result = prepared.createOutput(i);
			} else if (result == null) {
				result = details.createTemporaryDestination(prepared.getEvaluable(i), size);
			}

			Evaluable sized = prepared.getEvaluable(i).into(result);
			kernelArgs[i] = fixedArgument(sized, prepared.getArguments());
			if (kernelArgs[i] != null) continue;

			asyncEvaluables[i] = selectAsyncEvaluable(sized, direct, i, details);
			dispatchBacked[i] = true;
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
				asyncEvaluables[i].request(prepared.getArguments(), argDependsOn, result(i, details));
			} else {
				asyncEvaluables[i].request(prepared.getArguments(), argDependsOn);
			}
		}

		prepared.deliverResults(details);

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
	 * @param details   the details the argument is delivered to, which also receive the failure of
	 *                  a request made on a thread of its own, where nothing else would
	 * @return the {@link StreamingEvaluable} to request the argument's evaluation through
	 */
	private StreamingEvaluable selectAsyncEvaluable(Evaluable evaluable, boolean[] direct, int index,
													AcceleratedProcessDetails details) {
		boolean streaming = evaluable instanceof StreamingEvaluable;

		if (!Hardware.getLocalHardware().isAsync()) {
			return evaluable.async(this::execute);
		} else if (streaming && !isExecutorThread.getAsBoolean()) {
			direct[index] = true;
			return (StreamingEvaluable) evaluable;
		} else {
			return evaluable.async(r ->
					new Thread(() -> details.request(index, r), "Async Evaluable").start());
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
	 * Leases the destination for an argument from its {@link #destinationSlot(int) reuse slot}.
	 *
	 * @param index     the argument index
	 * @param size      the size of the destination
	 * @param evaluable the evaluable of the argument, which allocates the destination for the slot
	 * @param lease     receives the action that returns the destination to the slot it was leased from,
	 *                  to be run once nothing reads or writes it; not used when nothing is leased
	 * @return the destination, or null if there is no slot or its memory is already leased, in which
	 *         case the caller allocates one of its own
	 */
	MemoryData leaseDestination(int index, int size, Evaluable<?> evaluable, Consumer<Runnable> lease) {
		DestinationSlot slot = destinationSlot(index);
		if (slot == null) return null;

		MemoryData destination = slot.acquire(size, s -> (MemoryData) evaluable.createDestination(s));
		if (destination != null) lease.accept(slot::release);
		return destination;
	}

	/**
	 * Returns the reuse slot for the given argument index, creating the slot array
	 * on first use.
	 *
	 * @param index the argument index
	 * @return the slot for that argument, or null unless {@link #enableDestinationReuse} is set
	 */
	private synchronized DestinationSlot destinationSlot(int index) {
		if (!enableDestinationReuse) return null;

		if (destinationSlots == null) {
			destinationSlots = new DestinationSlot[arguments.size()];
			for (int i = 0; i < destinationSlots.length; i++) {
				destinationSlots[i] = new DestinationSlot();
			}
		}

		return destinationSlots[index];
	}

	/**
	 * Destroys the destination buffers held by this factory's reuse slots and the constant
	 * argument values of the prepared snapshot. Called when the owning operation is destroyed; a
	 * buffer still leased to an in-flight invocation is left for garbage collection rather than
	 * destroyed underneath it.
	 *
	 * <p>The snapshot releases its own constants ({@link PreparedArguments#destroy()}). A snapshot
	 * that was discarded earlier, by {@link #reset()} or {@link #setEvaluator}, is not destroyed:
	 * an invocation in flight at the time may still read its constants, so they too are left for
	 * garbage collection.</p>
	 */
	public void destroy() {
		DestinationSlot[] slots;
		PreparedArguments snapshot;

		synchronized (this) {
			slots = destinationSlots;
			destinationSlots = null;
			snapshot = resolution.prepared;
			resolution.prepared = null;
		}

		if (slots != null) {
			for (DestinationSlot slot : slots) {
				slot.destroy();
			}
		}

		if (snapshot != null) snapshot.destroy();
	}

	@Override
	public Console console() { return Hardware.console; }

	/**
	 * An evaluator, with the evaluables and the argument snapshot obtained from it. None of them is
	 * ever combined with what another evaluator provided, or with what was obtained before a
	 * {@link #reset()}, because this factory then replaces the whole.
	 */
	private class Resolution {
		/** Evaluates {@link ArrayVariable} producers into {@link Evaluable} instances for kernel dispatch. */
		private final ProcessArgumentEvaluator evaluator;

		/**
		 * The evaluable obtained for each argument, indexed like {@link #arguments}; null where none
		 * has been needed yet, either by an invocation or by {@link #prepareEvaluables()}.
		 */
		private final AtomicReferenceArray<Evaluable> evaluables;

		/**
		 * The most recently prepared argument snapshot, reused when {@link #init}
		 * is called again with the same output and argument identities.
		 *
		 * <p>Only ever assigned a fully constructed {@link PreparedArguments}
		 * instance, as the last step of preparation. A preparation that fails
		 * partway through leaves the previous (complete) snapshot in place, so
		 * no caller can observe argument state that is only partially resolved.</p>
		 */
		private volatile PreparedArguments prepared;

		/**
		 * Creates a resolution for which nothing has been obtained.
		 *
		 * @param evaluator the evaluator
		 */
		private Resolution(ProcessArgumentEvaluator evaluator) {
			this.evaluator = evaluator;
			this.evaluables = new AtomicReferenceArray<>(arguments.size());
		}

		/**
		 * Returns the {@link Evaluable} of an argument, obtaining it from the evaluator the first time
		 * it is needed. It depends on neither the output nor the arguments of an invocation, so it is
		 * kept for as long as this resolution is in use.
		 *
		 * <p>An evaluable already obtained is read without locking. One that is not is obtained while
		 * the factory is locked, as {@link #prepareEvaluables()} obtains them, so that every thread
		 * receives the same evaluable for an argument: none replaces one that another thread obtained,
		 * or whose kernel {@link #prepareEvaluables()} compiled.</p>
		 *
		 * @param index the argument index
		 * @return the evaluable the evaluator provides for the argument
		 */
		private Evaluable getEvaluable(int index) {
			Evaluable evaluable = evaluables.get(index);
			if (evaluable != null) return evaluable;

			synchronized (ProcessDetailsFactory.this) {
				evaluable = evaluables.get(index);
				if (evaluable == null) {
					evaluable = evaluator.getEvaluable(arguments.get(index));
					evaluables.set(index, evaluable);
				}

				return evaluable;
			}
		}
	}
}
