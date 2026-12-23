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

import io.almostrealism.code.DataContext;
import io.almostrealism.code.Computation;
import io.almostrealism.code.ComputeContext;
import io.almostrealism.code.Computer;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContextBase;
import io.almostrealism.profile.OperationInfo;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.Scope;
import io.almostrealism.util.FrequencyCache;
import org.almostrealism.hardware.instructions.ScopeInstructionsManager;
import org.almostrealism.hardware.instructions.ScopeSignatureExecutionKey;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;

import java.util.Collections;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.ArrayDeque;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Default implementation of {@link Computer} that coordinates compilation, caching, and execution
 * of hardware-accelerated computations.
 *
 * <p>{@link DefaultComputer} serves as the bridge between high-level computation graphs
 * ({@link Computation}, {@link Producer}, {@link OperationList}) and low-level hardware execution
 * ({@link ComputeContext}, kernels, native code). It is responsible for:</p>
 * <ul>
 *   <li><strong>Context Selection:</strong> Choosing the optimal {@link ComputeContext} (CPU/GPU/OpenCL/Metal)
 *       based on operation characteristics</li>
 *   <li><strong>Instruction Caching:</strong> Maintaining multi-level caches to avoid redundant kernel compilation</li>
 *   <li><strong>Requirements Management:</strong> Thread-local stack of {@link ComputeRequirement}s for
 *       controlling execution targets</li>
 *   <li><strong>Compilation:</strong> Converting {@link Computation}s into executable {@link Runnable}s
 *       and {@link Evaluable}s</li>
 * </ul>
 *
 * <h2>Architecture Overview</h2>
 *
 * <pre>
 * -----------------------------------------------------------
 * -              DefaultComputer                             -
 * ----------------------------------------------------------
 * -  Requirements Stack (Thread-Local)                       -
 * -  ----------------                                        -
 * -  - GPU          - &lt;- Current requirements                 -
 * -  ---------------                                        -
 * -  - CPU          -                                        -
 * -  ---------------                                        -
 * -  - (default)    -                                        -
 * -  ---------------                                        -
 * -                                                           -
 * -  Instruction Cache                                       -
 * -  ----------------------------------------------          -
 * -  - instructionsCache (FrequencyCache 500*0.4) -          -
 * -  - - Scope instruction managers                -          -
 * -  - - Keyed by signature + compute context      -          -
 * -  - - Auto-destroys evicted managers            -          -
 * -  ---------------------------------------------          -
 * -                                                           -
 * -  Context Selection Logic                                 -
 * -  -----------------------------                           -
 * -  - Analyze Computation:      -                           -
 * -  - - Fixed/Variable count    -                           -
 * -  - - Sequential (count=1)    -                           -
 * -  - - Parallel (count>128)    -                           -
 * -  - -> Select CPU or GPU        -                           -
 * -  ----------------------------                           -
 * ----------------------------------------------------------
 * </pre>
 *
 * <h2>Context Selection Strategy</h2>
 *
 * <p>{@link #getContext(Computation)} implements an intelligent selection algorithm that
 * analyzes the computation's characteristics to choose the optimal execution backend:</p>
 *
 * <h3>Decision Flow</h3>
 * <ol>
 *   <li><strong>Count Analysis:</strong> Extract {@link Countable} properties
 *     <ul>
 *       <li>{@code count} - Number of parallel work items</li>
 *       <li>{@code isFixedCount} - Whether count is known at compilation time</li>
 *     </ul>
 *   </li>
 *   <li><strong>Execution Mode Classification:</strong>
 *     <ul>
 *       <li><strong>Sequential:</strong> {@code isFixedCount && count == 1} -> Prefer CPU</li>
 *       <li><strong>Parallel:</strong> {@code !isFixedCount || count > 128} -> Prefer GPU</li>
 *     </ul>
 *   </li>
 *   <li><strong>Context Filtering:</strong> Apply active {@link ComputeRequirement}s</li>
 *   <li><strong>Final Selection:</strong>
 *     <ul>
 *       <li>Parallel operations: First non-CPU context (GPU)</li>
 *       <li>Sequential operations: First CPU context</li>
 *       <li>Fallback: First available context</li>
 *     </ul>
 *   </li>
 * </ol>
 *
 * <h3>Example: Context Selection in Action</h3>
 * <pre>{@code
 * // Sequential operation (count=1) -> CPU
 * Computation<PackedCollection> single = multiply(v1, v2);  // count=1
 * ComputeContext ctx1 = computer.getContext(single);
 * // Result: NativeDataContext (CPU/JNI)
 *
 * // Parallel operation (count=10000) -> GPU
 * Computation<PackedCollection> parallel = multiply(
 *     v(shape(10000, 3), 0),
 *     v(shape(10000, 3), 1)
 * );  // count=10000
 * ComputeContext ctx2 = computer.getContext(parallel);
 * // Result: CLDataContext or MetalDataContext (GPU)
 *
 * // Variable count -> GPU
 * Computation<PackedCollection> variable = multiply(
 *     v(shape(-1, 3), 0),  // count unknown
 *     v(shape(-1, 3), 1)
 * );
 * ComputeContext ctx3 = computer.getContext(variable);
 * // Result: GPU context (handles variable sizes better)
 * }</pre>
 *
 * <h2>ComputeRequirements Management</h2>
 *
 * <p>Requirements form a <strong>thread-local stack</strong> that allows nested execution
 * with different targets:</p>
 *
 * <h3>Stack-Based Requirements</h3>
 * <pre>{@code
 * DefaultComputer computer = Hardware.getLocalHardware().getComputer();
 *
 * // Default: No requirements (auto-select)
 * operation1.get().run();  // Auto-selected context
 *
 * // Push GPU requirement
 * computer.pushRequirements(List.of(ComputeRequirement.GPU));
 * try {
 *     operation2.get().run();  // Forces GPU context
 *
 *     // Nested: Push CPU requirement
 *     computer.pushRequirements(List.of(ComputeRequirement.CPU));
 *     try {
 *         operation3.get().run();  // Forces CPU context
 *     } finally {
 *         computer.popRequirements();  // Back to GPU
 *     }
 *
 *     operation4.get().run();  // GPU again
 * } finally {
 *     computer.popRequirements();  // Back to default
 * }
 * }</pre>
 *
 * <p><strong>Note:</strong> {@link OperationList#setComputeRequirements} automatically
 * manages the requirements stack, so manual push/pop is rarely needed.</p>
 *
 *
 * <h3>Scope Instructions Cache</h3>
 *
 * <p>{@link DefaultComputer} maintains caching to minimize compilation overhead</p>
 *
 * <p>Caches {@link ScopeInstructionsManager}s for scope-level compilation:</p>
 * <pre>{@code
 * // Manages compiled kernels for specific scope signatures
 * ScopeInstructionsManager mgr = computer.getScopeInstructionsManager(
 *     signature, computation, context, scopeSupplier
 * );
 * }</pre>
 *
 * <p>Entries are keyed by the operation signature <em>and</em> the compiling
 * {@link ComputeContext}, so structurally identical operations share one compiled kernel
 * only under the same context. A kernel dispatches through the command runner and memory
 * provider of the context it was compiled under. When that {@link ComputeContext} or its
 * {@link DataContext} has since been destroyed (a scoped context that has ended), the entry
 * is evicted on access and the request fails with an {@link IllegalStateException}.</p>
 *
 * <p><strong>Cache Properties:</strong></p>
 * <ul>
 *   <li>Type: {@link FrequencyCache} (LFU-based)</li>
 *   <li>Capacity: 500 entries</li>
 *   <li>Eviction Threshold: 0.4</li>
 *   <li>Eviction Listener: Calls {@code destroy()} on evicted managers to free resources</li>
 *   <li>Auto-Restore: Accessing an evicted entry recreates it</li>
 * </ul>
 *
 * <h3>Cache Access Patterns</h3>
 * <p>Using scope instructions triggers automatic cache management:</p>
 * <pre>{@code
 * // First access: Creates and caches manager
 * ScopeInstructionsManager mgr1 = computer.getScopeInstructionsManager(...);
 * mgr1.compile();  // Updates frequency count
 *
 * // Later: If evicted, accessing restores to cache
 * ScopeInstructionsManager mgr2 = computer.getScopeInstructionsManager(...);
 * // Either returns cached instance or creates new one
 * }</pre>
 *
 * <h2>Compilation Methods</h2>
 *
 * <h3>Runnable Compilation</h3>
 * <p>Compile void computations into executable {@link Runnable}s:</p>
 * <pre>{@code
 * Computation<Void> computation = a(memLength, destination, source);
 * Runnable executable = computer.compileRunnable(computation);
 * executable.run();  // Executes on hardware
 * }</pre>
 *
 * <h3>Producer Compilation</h3>
 * <p>Compile value-producing computations into {@link Evaluable}s:</p>
 * <pre>{@code
 * Computation<PackedCollection> computation = multiply(a, b);
 * Evaluable<PackedCollection> evaluable = computer.compileProducer(computation);
 * PackedCollection result = evaluable.evaluate();
 * }</pre>
 *
 * <p><strong>Note:</strong> Producer compilation bypasses {@code postProcessOutput} methods.
 * If post-processing is required, use {@link Producer#get()} instead.</p>
 *
 * <h2>Decompilation</h2>
 *
 * <p>Extract the original {@link Computation} from compiled operations:</p>
 * <pre>{@code
 * Runnable compiled = computer.compileRunnable(computation);
 *
 * // Later: Recover original computation
 * Optional<Computation<Void>> recovered = computer.decompile(compiled);
 * if (recovered.isPresent()) {
 *     Computation<Void> original = recovered.get();
 *     // Can analyze, recompile with different context, etc.
 * }
 * }</pre>
 *
 * <p><strong>Use Cases:</strong></p>
 * <ul>
 *   <li>Debugging: Inspect computation structure after compilation</li>
 *   <li>Recompilation: Compile same computation for different backend</li>
 *   <li>Analysis: Extract operation metadata and dependencies</li>
 * </ul>
 *
 * <h2>Common Usage Patterns</h2>
 *
 * <h3>Manual Context Selection</h3>
 * <pre>{@code
 * DefaultComputer computer = Hardware.getLocalHardware().getComputer();
 *
 * // Force GPU execution
 * computer.pushRequirements(List.of(ComputeRequirement.GPU));
 * try {
 *     largeMatrixMultiply.get().run();
 * } finally {
 *     computer.popRequirements();
 * }
 * }</pre>
 *
 * <h3>Inspecting Active Requirements</h3>
 * <pre>{@code
 * List<ComputeRequirement> active = computer.getActiveRequirements();
 * System.out.println("Current requirements: " + active);
 * // Output: [GPU] or [] if none
 * }</pre>
 *
 * <h2>Performance Considerations</h2>
 *
 * <h3>Cache Efficiency</h3>
 * <ul>
 *   <li><strong>FrequencyCache tuning:</strong> 500 entries @ 0.4 eviction works for most workloads</li>
 *   <li><strong>Cache hits are 1000x+ faster than compilation</strong></li>
 * </ul>
 *
 * <h3>Context Selection Overhead</h3>
 * <ul>
 *   <li>Context selection is lightweight (microseconds)</li>
 *   <li>Compilation is expensive (milliseconds to seconds)</li>
 *   <li>Caching amortizes compilation cost over many executions</li>
 * </ul>
 *
 * <h3>Requirements Stack Overhead</h3>
 * <ul>
 *   <li>Thread-local stack operations are very fast</li>
 *   <li>Always use try-finally to ensure pop operations</li>
 *   <li>Imbalanced push/pop can cause incorrect context selection</li>
 * </ul>
 *
 * <h2>Thread Safety</h2>
 *
 * <p>{@link DefaultComputer} uses {@link ThreadLocal} for the requirements stack, making
 * it thread-safe for concurrent access. Each thread maintains its own requirements stack.</p>
 *
 * <p>The instruction cache ({@code instructionsCache}) is shared across threads but uses
 * a thread-safe data structure.</p>
 *
 * <h2>Integration with Hardware</h2>
 *
 * <p>{@link DefaultComputer} is created and managed by {@link Hardware}:</p>
 * <pre>{@code
 * Hardware hw = Hardware.getLocalHardware();
 * DefaultComputer computer = hw.getComputer();
 *
 * // Computer delegates to Hardware for context retrieval
 * List<ComputeContext<MemoryData>> contexts = hw.getComputeContexts(...);
 * }</pre>
 *
 * <h2>Common Pitfalls</h2>
 *
 * <h3>Forgetting to Pop Requirements</h3>
 * <pre>{@code
 * // BAD: Unbalanced stack
 * computer.pushRequirements(List.of(ComputeRequirement.GPU));
 * operation.get().run();
 * // Missing popRequirements() - all subsequent operations use GPU
 *
 * // GOOD: Always use try-finally
 * computer.pushRequirements(List.of(ComputeRequirement.GPU));
 * try {
 *     operation.get().run();
 * } finally {
 *     computer.popRequirements();
 * }
 * }</pre>
 *
 * <h3>Assuming postProcessOutput is Applied</h3>
 * <pre>{@code
 * // compileProducer bypasses postProcessOutput
 * Computation<T> comp = ...;  // Has postProcessOutput method
 * Evaluable<T> eval = computer.compileProducer(comp);
 * T result = eval.evaluate();  // postProcessOutput NOT called
 *
 * // Use Producer.get() if post-processing is needed
 * Producer<T> producer = ...;
 * Evaluable<T> eval = producer.get();  // Includes postProcessOutput
 * }</pre>
 *
 * @see Computer
 * @see Hardware
 * @see ComputeContext
 * @see ComputeRequirement
 * @see FrequencyCache
 *
 * @author  Michael Murray
 */
public class DefaultComputer implements Computer<MemoryData>, ConsoleFeatures {
	/**
	 * When enabled, {@link #getContext(Computation)} logs the compute-target decision for every
	 * computation — its count/parallelism, the active {@link ComputeRequirement}s, the available
	 * contexts, and the chosen one — so the platform's per-operation provider selection can be
	 * inspected (e.g. on CI). TEMPORARY DIAGNOSTIC: defaults to OFF so it stays dormant on master;
	 * enable with {@code AR_LOG_COMPUTE_TARGETING=enabled} when investigating a routing question
	 * (e.g. the FourierTransform shared-JVM routing regression). Remove once that is diagnosed.
	 */
	public static boolean enableTargetingLog =
			SystemUtils.isEnabled("AR_LOG_COMPUTE_TARGETING").orElse(false);

	/** The hardware instance this computer is associated with. */
	private Hardware hardware;

	/** Thread-local stack of compute requirements for context selection. */
	private ThreadLocal<ArrayDeque<List<ComputeRequirement>>> requirements;

	/** Frequency-based cache of scope instruction managers with auto-destroy on eviction. */
	private FrequencyCache<String, ScopeInstructionsManager<ScopeSignatureExecutionKey>> instructionsCache;

	/**
	 * Identity of every {@link ComputeContext} that has compiled through the cache, part of
	 * each cache key so that a kernel is only shared by operations under the same context.
	 */
	private final Map<ComputeContext<?>, Integer> contextIds = new WeakHashMap<>();
	/** The identity the next previously unseen compute context receives. */
	private int nextContextId;

	/**
	 * Constructs a new DefaultComputer associated with the given hardware instance.
	 * Initializes all caches and sets up eviction listeners for resource cleanup.
	 *
	 * @param hardware the hardware instance to associate with this computer
	 */
	public DefaultComputer(Hardware hardware) {
		this.hardware = hardware;
		this.requirements = ThreadLocal.withInitial(ArrayDeque::new);
		this.instructionsCache = new FrequencyCache<>(
				SystemUtils.getInt("AR_INSTRUCTION_CACHE_SIZE").orElse(500), 0.4);
		this.instructionsCache.setEvictionListener(
				(key, mgr) -> mgr.destroy());
		// TODO(review): a static default set per instance means the last DefaultComputer constructed decides every pass
		ProcessContextBase.setDefaultArgumentLimits(this::getArgumentLimit);
	}

	/**
	 * Returns the argument limit of the {@link ComputeContext} that {@link #getContext(Computation)}
	 * selects for the given process, which is the context its kernel compiles for when the
	 * process is a {@link Computation}; any other process compiles no kernel of its own and has
	 * no limit. The constructor installs this as the
	 * {@link ProcessContextBase#setDefaultArgumentLimits default} of every optimization pass, so
	 * that {@link Process#optimize} decides kernel boundaries for the context that compiles each
	 * kernel, under the {@link ComputeRequirement}s active when it runs.
	 *
	 * @param process the process whose kernel is in question
	 * @return the argument limit of the context the process compiles for, if it has one
	 */
	public OptionalInt getArgumentLimit(Process<?, ?> process) {
		if (!(process instanceof Computation<?> computation)) return OptionalInt.empty();
		return getContext(computation).getArgumentLimit();
	}

	/**
	 * Selects the optimal {@link ComputeContext} for the given computation.
	 *
	 * <p>Implements intelligent context selection based on computation characteristics:</p>
	 * <ul>
	 *   <li>Sequential operations (count=1): Prefer CPU contexts</li>
	 *   <li>Parallel operations (count>128 or variable): Prefer GPU contexts</li>
	 *   <li>Active {@link ComputeRequirement}s are applied to filter contexts</li>
	 * </ul>
	 *
	 * @param c The computation to select a context for
	 * @return The optimal compute context
	 * @throws RuntimeException if no contexts are available
	 */
	@Override
	public ComputeContext<MemoryData> getContext(Computation<?> c) {
		long count = Countable.countLong(c);
		boolean fixed = Countable.isFixedCount(c);
		boolean sequential = fixed && count == 1;
		boolean accelerator = !fixed || count > 128;
		List<ComputeRequirement> active = getActiveRequirements();
		List<ComputeContext<MemoryData>> contexts = hardware
				.getComputeContexts(sequential, accelerator,
					active.toArray(ComputeRequirement[]::new));
		if (contexts.isEmpty()) throw new RuntimeException("No compute contexts available");

		ComputeContext<MemoryData> chosen;

		if (contexts.size() == 1) {
			chosen = contexts.get(0);
		} else if (!fixed || count > 1) {
			chosen = contexts.stream()
					.filter(cc -> !cc.isCPU())
					.findFirst()
					.orElse(contexts.get(0));
		} else {
			chosen = contexts.stream()
					.filter(cc -> cc.isCPU())
					.findFirst()
					.orElse(contexts.get(0));
		}

		if (enableTargetingLog) {
			StringBuilder avail = new StringBuilder();
			for (ComputeContext<MemoryData> cc : contexts) {
				if (avail.length() > 0) avail.append(",");
				avail.append(cc.getClass().getSimpleName()).append(cc.isCPU() ? "[cpu]" : "[gpu]");
			}

			log("computeTarget " + OperationInfo.name(c) + " count=" + count + " fixed=" + fixed
					+ " sequential=" + sequential + " accelerator=" + accelerator
					+ " requirements=" + active + " available=[" + avail + "]"
					+ " -> " + chosen.getClass().getSimpleName() + (chosen.isCPU() ? "[cpu]" : "[gpu]"));
		}

		return chosen;
	}

	/**
	 * Returns the currently active {@link ComputeRequirement}s for this thread.
	 *
	 * <p>Requirements are maintained in a thread-local stack. Returns the top
	 * of the stack, or an empty list if no requirements are active.</p>
	 *
	 * @return The active requirements, or empty list if none
	 */
	public List<ComputeRequirement> getActiveRequirements() {
		return requirements.get().isEmpty() ? Collections.emptyList() : requirements.get().peek();
	}

	/**
	 * Pushes new {@link ComputeRequirement}s onto the thread-local stack.
	 *
	 * <p>All subsequent context selections will respect these requirements
	 * until they are popped via {@link #popRequirements()}.</p>
	 *
	 * <p><strong>Always use try-finally to ensure balanced push/pop:</strong></p>
	 * <pre>{@code
	 * computer.pushRequirements(List.of(ComputeRequirement.GPU));
	 * try {
	 *     operation.get().run();
	 * } finally {
	 *     computer.popRequirements();
	 * }
	 * }</pre>
	 *
	 * @param requirements The requirements to activate
	 */
	public void pushRequirements(List<ComputeRequirement> requirements) {
		this.requirements.get().push(requirements);
	}

	/**
	 * Pops the most recently pushed {@link ComputeRequirement}s from the stack.
	 *
	 * <p>Restores the previous requirements (or no requirements if stack becomes empty).</p>
	 *
	 * <p><strong>Warning:</strong> Always call this in a finally block to avoid
	 * imbalanced stack state.</p>
	 */
	public void popRequirements() {
		this.requirements.get().pop();
	}

	/**
	 * Returns a {@link ScopeInstructionsManager} for the given signature, creating if absent.
	 *
	 * <p>Scope instruction managers compile and cache kernels for operations with matching
	 * signatures. This enables cross-instance kernel reuse when multiple operations share
	 * the same structure.</p>
	 *
	 * <p>Managers are cached with automatic eviction (capacity: 500, eviction: 0.4).
	 * Evicted managers are destroyed, but accessing them again recreates the manager.</p>
	 *
	 * <p>Access listener ensures that using any {@link io.almostrealism.code.InstructionSet}
	 * from the manager updates the cache frequency or restores an evicted entry.</p>
	 *
	 * <p>A manager is only ever handed out for the context it was compiled under. If that
	 * context has since been destroyed the entry is evicted and the request fails: the
	 * operation asking for it was placed under that context deliberately, and nothing
	 * here may move its work to another.</p>
	 *
	 * @param signature Unique signature identifying the operation structure
	 * @param computation The computation to manage (used for Process tree substitution if applicable)
	 * @param context The compute context for compilation
	 * @param scope Supplier of the scope to compile
	 * @return The instruction manager for this signature
	 * @throws IllegalStateException if {@code context} has been destroyed
	 */
	public ScopeInstructionsManager<ScopeSignatureExecutionKey> getScopeInstructionsManager(String signature,
																							Computation<?> computation,
																							ComputeContext<?> context,
																							Supplier<Scope<?>> scope) {
		String cacheKey = Objects.requireNonNull(signature) + ":" + contextId(context);

		Consumer<ScopeInstructionsManager<ScopeSignatureExecutionKey>>
				accessListener = mgr -> {
					// Ensure that usage of any InstructionSets updates
					// the access frequency in the cache if it is present
					// or restores it to the cache if it had previously
					// been evicted
					instructionsCache.computeIfAbsent(cacheKey, () -> mgr);
				};

		Supplier<ScopeInstructionsManager<ScopeSignatureExecutionKey>> create =
				() -> {
					ScopeInstructionsManager<ScopeSignatureExecutionKey> mgr =
							new ScopeInstructionsManager<>(context, scope, accessListener);

					if (computation instanceof Process<?, ?>) {
						mgr.setProcess((Process<?, ?>) computation);
					}

					return mgr;
				};

		if (!context.isLive()) {
			instructionsCache.evict(cacheKey);
			throw new IllegalStateException("Cannot compile signature \"" + signature +
					"\" because the compute context it was placed under has been destroyed");
		}

		return instructionsCache.computeIfAbsent(cacheKey, create);
	}

	/** Returns the number identifying a compute context in cache keys, assigning one on first use. */
	private synchronized int contextId(ComputeContext<?> context) {
		return contextIds.computeIfAbsent(context, c -> nextContextId++);
	}

	/**
	 * Removes and destroys the cached instruction manager for the given signature,
	 * exactly as capacity pressure would: the manager's compiled instructions are
	 * destroyed and every operation holding it is notified through its destroy
	 * listeners. The next operation with this signature compiles a fresh manager.
	 *
	 * <p>This exists so tests can exercise the eviction lifecycle deterministically
	 * instead of flooding the cache past capacity.</p>
	 *
	 * <p>Cache keys are {@code signature:contextId}, and a signature may itself
	 * contain a colon, so entries are matched by comparing everything before the
	 * final colon (the {@code contextId} suffix is always a plain integer) rather
	 * than by a prefix match, which would also evict an unrelated signature that
	 * happens to start with this one followed by {@code ':'}.</p>
	 *
	 * @param signature the computation signature whose manager should be evicted
	 */
	public void evictInstructions(String signature) {
		evictInstructions(key -> {
			int contextIdStart = key.lastIndexOf(':');
			return contextIdStart >= 0 && key.substring(0, contextIdStart).equals(signature);
		});
	}

	/**
	 * Removes and destroys every cached instruction manager, exactly as
	 * {@link #evictInstructions(String)} does for one signature, so the next
	 * operation of any signature compiles a fresh manager.
	 *
	 * <p>This exists so measurements of cache behaviour can start from a cache
	 * that holds nothing compiled by earlier work in the same JVM.</p>
	 */
	public void evictAllInstructions() {
		evictInstructions(key -> true);
	}

	/** Evicts every cached instruction manager whose cache key matches the given predicate. */
	private void evictInstructions(Predicate<String> keys) {
		List<String> matching = new ArrayList<>();
		instructionsCache.forEach((key, mgr) -> {
			if (keys.test(key)) matching.add(key);
		});
		matching.forEach(instructionsCache::evict);
	}

	/**
	 * Compiles a void {@link Computation} into an executable {@link Runnable}.
	 *
	 * <p>The computation is wrapped in an {@link AcceleratedComputationOperation} and
	 * registered with {@link Heap} for automatic cleanup. The runnable is compiled once
	 * and can be executed repeatedly. It compiles its kernel the first time it runs, so a
	 * caller that wants the compilation to happen now {@link AcceleratedComputationOperation#load()
	 * loads} the operation that is returned.</p>
	 *
	 * <p>Example:</p>
	 * <pre>{@code
	 * Computation<Void> assignment = a(memLength, destination, source);
	 * Runnable executable = computer.compileRunnable(assignment);
	 * executable.run();  // Executes on hardware
	 * }</pre>
	 *
	 * @param c The void computation to compile
	 * @return The operation that executes the compiled computation
	 */
	@Override
	public AcceleratedComputationOperation<Void> compileRunnable(Computation<Void> c) {
		return Heap.addCompiled(new AcceleratedComputationOperation<>(getContext(c), c));
	}

	/**
	 * Compiles a value-producing {@link Computation} into an {@link Evaluable}.
	 *
	 * <p><strong>Important:</strong> This method bypasses any {@code postProcessOutput}
	 * method defined in the computation. If post-processing is needed, use
	 * {@link io.almostrealism.relation.Producer#get()} instead.</p>
	 *
	 * <p>Example:</p>
	 * <pre>{@code
	 * Computation<PackedCollection> multiply = ...;
	 * Evaluable<PackedCollection> evaluable = computer.compileProducer(multiply);
	 * PackedCollection result = evaluable.evaluate();
	 * }</pre>
	 *
	 * @param c The computation to compile
	 * @param <T> The result type
	 * @return Evaluable that produces values
	 */
	// TODO  The Computation may have a postProcessOutput method that will not be called
	// TODO  when using this method of creating an Evaluable from it. Ideally, that feature
	// TODO  of the Computation would be recognized, and applied after evaluation, so that
	// TODO  the correct type is returned.
	@Override
	public <T extends MemoryData> Evaluable<T> compileProducer(Computation<T> c) {
		return new AcceleratedComputationEvaluable<>(getContext(c), c);
	}

	/**
	 * Extracts the original {@link Computation} from a compiled {@link Runnable}.
	 *
	 * <p>Only works for runnables created via {@link #compileRunnable(Computation)}.
	 * Other runnables return {@link Optional#empty()}.</p>
	 *
	 * <p>Use cases:</p>
	 * <ul>
	 *   <li>Debugging: Inspect computation structure after compilation</li>
	 *   <li>Recompilation: Compile same computation for different context</li>
	 *   <li>Analysis: Extract metadata and dependencies</li>
	 * </ul>
	 *
	 * @param r The runnable to decompile
	 * @param <T> The computation's result type
	 * @return The original computation, or empty if not available
	 */
	@Override
	public <T> Optional<Computation<T>> decompile(Runnable r) {
		if (r instanceof AcceleratedComputationOperation) {
			return Optional.of(((AcceleratedComputationOperation) r).getComputation());
		} else {
			return Optional.empty();
		}
	}

	/**
	 * Extracts the original {@link Computation} from a compiled {@link Evaluable}.
	 *
	 * <p>Only works for evaluables created via {@link #compileProducer(Computation)}.
	 * Other evaluables return {@link Optional#empty()}.</p>
	 *
	 * @param p The evaluable to decompile
	 * @param <T> The evaluable's result type
	 * @return The original computation, or empty if not available
	 */
	@Override
	public <T> Optional<Computation<T>> decompile(Evaluable<T> p) {
		if (p instanceof AcceleratedComputationEvaluable) {
			return Optional.of(((AcceleratedComputationEvaluable) p).getComputation());
		} else {
			return Optional.empty();
		}
	}

	/** Returns the console for logging output. */
	@Override
	public Console console() { return Hardware.console; }
}
