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

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.Computation;
import io.almostrealism.code.ComputeContext;
import io.almostrealism.code.Execution;
import io.almostrealism.code.OperationAdapter;
import io.almostrealism.code.ScopeLifecycle;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.concurrent.DefaultLatchSemaphore;
import io.almostrealism.concurrent.OperationSemaphore;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.relation.Countable;
import io.almostrealism.scope.Argument;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.almostrealism.hardware.arguments.ProcessArgumentEvaluator;
import org.almostrealism.hardware.instructions.ExecutionKey;
import org.almostrealism.hardware.instructions.InstructionSetManager;
import org.almostrealism.hardware.mem.AcceleratedProcessDetails;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.hardware.mem.MemoryReplacementManager;
import org.almostrealism.io.Console;
import org.almostrealism.io.TimingMetric;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Abstract base class for all hardware-accelerated operations, managing compilation, argument processing, and execution.
 *
 * <p>{@link AcceleratedOperation} coordinates the entire lifecycle of accelerated computations, from scope
 * preparation and kernel compilation through argument mapping, execution, and cleanup. It serves as the foundation
 * for both kernel-based operations (GPU/OpenCL/Metal) and JNI-based native code execution.</p>
 *
 * <h2>Operation Lifecycle</h2>
 *
 * <p>An accelerated operation progresses through several phases:</p>
 * <pre>
 * 1. Scope Preparation:  prepareScope() -> creates the argument map and prepares inputs
 * 2. Compilation:        load() -> compiles or retrieves cached kernel/native code
 * 3. Argument Setup:     getProcessDetails() -> prepares arguments for execution
 * 4. Execution:          operator.accept() -> runs kernel/native code
 * 5. Cleanup:            destroy() -> releases resources
 * </pre>
 *
 * <h2>Argument Mapping</h2>
 *
 * <p>For kernel operations, {@link AcceleratedOperation} automatically manages argument preparation
 * via {@link MemoryDataArgumentMap}:</p>
 * <pre>{@code
 * // When scope is prepared:
 * prepareScope() {
 *     // Creates a MemoryDataArgumentMap bound to this operation's ComputeContext
 *     argumentMap = createArgumentMap();
 * }
 * }</pre>
 *
 * <h2>Kernel vs Native Execution</h2>
 *
 * <p>Whether an operation is dispatched as a GPU/OpenCL/Metal kernel or as JNI/native code is
 * determined by the {@link ComputeContext} the operation was created within, not by the operation
 * itself:</p>
 * <pre>{@code
 * AcceleratedOperation op = new MyOperation(context);
 * op.prepareScope();  // Creates argumentMap
 * op.load();          // Compiles via the context (OpenCL/Metal kernel, or C/JNI)
 * }</pre>
 *
 * <h2>Instruction Set Management</h2>
 *
 * <p>Compilation and caching are delegated to {@link InstructionSetManager}, which provides
 * multi-level caching (operation container cache, process tree cache, scope cache):</p>
 * <pre>{@code
 * @Override
 * public InstructionSetManager getInstructionSetManager() {
 *     return getComputeContext().getKernelManager();  // The context this operation was created with
 * }
 *
 * @Override
 * public ExecutionKey getExecutionKey() {
 *     return new MyExecutionKey(getScope(), getArguments());
 * }
 *
 * // Load operator (compiles or retrieves from cache)
 * Execution operator = load();  // Uses instructionSetManager.getOperator(key)
 * }</pre>
 *
 * <h2>Asynchronous Execution</h2>
 *
 * <p>Operations coordinate asynchronous execution via {@link Semaphore}:</p>
 * <pre>{@code
 * // Synchronous execution
 * operation.run();  // Blocks until complete
 *
 * // Asynchronous execution
 * AcceleratedProcessDetails process = operation.apply(output, args);
 * process.awaitReady();              // Dispatch has been issued
 * process.getSemaphore().waitFor();  // Wait when needed
 *
 * // Chained async execution
 * process1.getSemaphore().andThen(() -> {
 *     return operation2.apply(...);
 * });
 * }</pre>
 *
 * <h2>Subclass Requirements</h2>
 *
 * <p>Concrete implementations must provide:</p>
 * <ul>
 *   <li>{@link #getInstructionSetManager()} - Provide the manager for this operation type</li>
 *   <li>{@link #getExecutionKey()} - Create a unique key for caching this operation</li>
 *   <li>{@link #getOutputArgumentIndex()} - Index of output argument in kernel signature</li>
 * </ul>
 *
 * <h2>Common Patterns</h2>
 *
 * <h3>Creating a Kernel Operation</h3>
 * <pre>{@code
 * public class VectorAddOperation extends AcceleratedComputationOperation {
 *     public VectorAddOperation(Computation<Void> computation) {
 *         // The Computer selects the context from the computation's characteristics;
 *         // never reach for the ambient/default context to make this choice
 *         super(Hardware.getLocalHardware().getComputer().getContext(computation), computation);
 *     }
 *
 *     @Override
 *     public ExecutionKey getExecutionKey() {
 *         return new DefaultExecutionKey(getScope(), getArguments());
 *     }
 * }
 * }</pre>
 *
 * <h3>Executing an Operation</h3>
 * <pre>{@code
 * // Compile and execute synchronously
 * VectorAddOperation op = new VectorAddOperation(a, b);
 * PackedCollection result = op.evaluate();  // Blocks until complete
 *
 * // Execute asynchronously
 * AcceleratedProcessDetails process = op.apply(output, args);
 * process.awaitReady();  // Dispatch has been issued
 * // ... do other work ...
 * process.getSemaphore().waitFor();  // Wait when needed
 * }</pre>
 *
 * @param <T> The type of {@link MemoryData} this operation works with
 * @see AcceleratedComputationOperation
 * @see AcceleratedComputationEvaluable
 * @see InstructionSetManager
 * @see MemoryDataArgumentMap
 * @see AcceleratedProcessDetails
 */
public abstract class AcceleratedOperation<T extends MemoryData> extends OperationAdapter<T>
							implements Runnable, Submittable, ScopeLifecycle, Countable, Aggregatable, HardwareFeatures {

	/** Console for logging accelerated operation events. */
	public static Console console = Computation.console.child();

	/** Timing metric for operator retrieval from instruction set managers. */
	public static TimingMetric retrieveOperatorMetric = console.timing("retrieveOperator");

	/** The {@link ComputeContext} this operation executes within (OpenCL, Metal, JNI, etc.). */
	private ComputeContext<MemoryData> context;

	/** Evaluator responsible for preparing and processing operation arguments. */
	private ProcessArgumentEvaluator evaluator;

	/** Factory for creating {@link AcceleratedProcessDetails} instances with operation metadata. */
	private ProcessDetailsFactory detailsFactory;

	/**
	 * Manages argument mapping, aggregation, and memory allocation for kernel operations.
	 * Handles input/output buffer preparation and automatic garbage collection.
	 */
	protected MemoryDataArgumentMap argumentMap;

	/**
	 * Observer of how operations obtain, bind and dispatch compiled kernels, or null (the default)
	 * to report nothing. It only observes (see {@link KernelBindingListener}).
	 */
	public static KernelBindingListener bindingListener;

	/**
	 * Creates a new accelerated operation within the specified compute context.
	 *
	 * @param context The {@link ComputeContext} for compilation and execution (OpenCL, Metal, JNI, etc.)
	 */
	protected AcceleratedOperation(ComputeContext<MemoryData> context) {
		this.context = context;
	}

	/**
	 * Returns the {@link ComputeContext} this operation executes within.
	 *
	 * @return The compute context (OpenCL, Metal, JNI, etc.)
	 */
	public ComputeContext<MemoryData> getComputeContext() { return context; }

	/**
	 * Fails when the compute context this operation was created under has been
	 * destroyed. The operation was placed under that context on purpose, by the
	 * caller's requirements and the computer's choice for the computation, and
	 * nothing here may move it elsewhere; work that cannot run where it was put
	 * is an error for the caller to see.
	 *
	 * @throws IllegalStateException if the context, or its data context, is destroyed
	 */
	protected void requireLiveContext() {
		if (!context.isLive()) {
			throw new IllegalStateException("The compute context for " + getName() +
					" has been destroyed");
		}
	}

	/**
	 * Returns the {@link InstructionSetManager} responsible for compiling and caching this operation.
	 *
	 * <p>The instruction set manager coordinates kernel compilation, caching, and retrieval of
	 * compiled {@link Execution}s. Implementations determine whether instruction sets are
	 * reused across instances or operation-specific.</p>
	 *
	 * @param <K> The execution key type
	 * @return The instruction set manager for this operation
	 */
	public abstract <K extends ExecutionKey> InstructionSetManager<K> getInstructionSetManager();

	/**
	 * Returns the {@link ExecutionKey} that uniquely identifies this operation's compiled form.
	 *
	 * <p>The execution key is used to look up compiled {@link Execution}s within the
	 * {@link InstructionSetManager}. Different key types support different caching strategies:
	 * {@link io.almostrealism.hardware.instructions.ScopeSignatureExecutionKey} for signature-based
	 * reuse, {@link io.almostrealism.hardware.instructions.DefaultExecutionKey} for per-operation caching.</p>
	 *
	 * @param <K> The execution key type
	 * @return The execution key for this operation
	 */
	public abstract <K extends ExecutionKey> K getExecutionKey();

	/**
	 * Returns the argument list for this operation.
	 *
	 * <p>Implements {@link io.almostrealism.relation.Producer#getChildren()} by delegating
	 * to {@link #getArguments()}.</p>
	 *
	 * @return The list of arguments
	 */
	@Override
	public List<Argument<? extends T>> getChildren() {
		return getArguments();
	}

	/**
	 * Creates aggregated input memory for kernel execution.
	 *
	 * <p>Aggregated inputs combine multiple separate small inputs into a single contiguous
	 * buffer, reducing the kernel's argument count. The buffer is allocated on the kernel's
	 * target memory provider ({@link io.almostrealism.code.DataContext#getKernelMemoryProvider()})
	 * so that {@link org.almostrealism.hardware.mem.MemoryReplacementManager} leaves it in place
	 * — that manager only reserves arguments not already on the target provider — avoiding a
	 * redundant copy of the aggregate into a per-op reservation temp around every aggregated
	 * kernel. (The previous {@code deviceMemory()} allocation routed small buffers to a different,
	 * size-selected provider, which forced that redundant reservation under the auto-select
	 * compute context.)</p>
	 *
	 * @param memLength Total element count of the aggregate buffer
	 * @param atomicLength Atomic element size; expected equal to {@code memLength} for the aggregate
	 * @return Aggregated input memory allocated on the kernel's target provider
	 */
	public MemoryData createAggregatedInput(int memLength, int atomicLength) {
		// The aggregate is a flat buffer; all callers pass atomicLength == memLength.
		if (atomicLength != memLength) {
			throw new IllegalArgumentException("Aggregate atomicLength must equal memLength");
		}

		// Allocate on the kernel's target provider so MemoryReplacementManager leaves it in place
		// (no reservation temp); the kernel reads/writes it directly. See method javadoc.
		return Bytes.of(getComputeContext().getDataContext()
				.getKernelMemoryProvider().allocate(memLength), memLength);
	}

	/**
	 * Returns the index of the output argument in the argument list.
	 *
	 * @return The output argument index
	 */
	protected abstract int getOutputArgumentIndex();

	/**
	 * Returns the offset of this operation's result within its
	 * {@link #getOutputArgumentIndex() output argument}. This implementation reports {@code 0};
	 * an operation whose result can start part-way into the output argument overrides it.
	 *
	 * <p>Like the output argument index, the offset is a property of the compiled instructions
	 * the argument bindings were derived from. It is read once, when the
	 * {@link ProcessDetailsFactory} for those bindings is created, and carried on every
	 * {@link AcceleratedProcessDetails} that factory produces, so a caller reading a dispatch's
	 * result uses the location of the instructions that dispatch actually ran.</p>
	 *
	 * @return The offset of the result within the output argument
	 */
	protected int getOutputOffset() {
		return 0;
	}

	/**
	 * Creates a {@link MemoryDataArgumentMap} bound to this operation's {@link ComputeContext}.
	 *
	 * <p>When this operation {@link #isArgumentAggregationSupported() supports argument
	 * aggregation} and {@link #isArgumentFoldingRequired() needs it}, the map is given an
	 * aggregate-buffer factory ({@link #createAggregatedInput}) so that small input arguments can
	 * be folded into a single kernel argument, keeping the kernel's argument count under the
	 * compute context's limit; eligibility is decided per argument by size inside the map. An
	 * operation that opts out, or whose kernel provably fits its context's argument limit, gets a
	 * map that folds nothing.</p>
	 *
	 * <p>Every map this operation folds its arguments through comes from here, so a fold replayed
	 * against an already compiled scope lays its aggregate out exactly as the compilation did.</p>
	 *
	 * @return a new argument map for this operation
	 */
	protected MemoryDataArgumentMap createArgumentMap() {
		return MemoryDataArgumentMap.create(getComputeContext(),
				isArgumentFoldingEnabled() ? memLength -> createAggregatedInput(memLength, memLength) : null);
	}

	/**
	 * Returns whether this operation's kernel actually folds its eligible arguments into an
	 * aggregate argument: argument aggregation is
	 * {@link MemoryDataArgumentMap#enableArgumentAggregation enabled}, this operation
	 * {@link #isArgumentAggregationSupported() supports it}, and its kernel
	 * {@link #isArgumentFoldingRequired() needs it}. When this is {@code false} every argument of
	 * the kernel is declared standalone.
	 *
	 * @return {@code true} if the argument map of this operation folds eligible arguments
	 */
	protected boolean isArgumentFoldingEnabled() {
		return MemoryDataArgumentMap.enableArgumentAggregation
				&& isArgumentAggregationSupported() && isArgumentFoldingRequired();
	}

	/**
	 * Returns whether this operation's kernel must fold its eligible arguments into an aggregate
	 * argument to compile under its {@link ComputeContext}: it does unless the context
	 * {@link ComputeContext#fitsArgumentLimit(int) reports a limit} that this operation's
	 * {@link #getArgumentBound(int) structural argument bound} does not exceed. The bound is
	 * computed only when the context reports a limit, capped at that limit.
	 *
	 * @return {@code true} unless the context reports a limit that the kernel provably fits
	 */
	protected boolean isArgumentFoldingRequired() {
		ComputeContext<MemoryData> context = getComputeContext();
		OptionalInt limit = context.getArgumentLimit();
		return limit.isEmpty() || !context.fitsArgumentLimit(getArgumentBound(limit.getAsInt()));
	}

	/**
	 * Returns how many kernel arguments compilation may add beyond this operation's
	 * {@link #getArgumentBound(int) structural argument bound} without the kernel exceeding its
	 * {@link ComputeContext}'s argument limit.
	 *
	 * <p>A kernel that {@link #isArgumentFoldingRequired() needs no folding} is compiled with every
	 * argument standalone on the strength of its structural bound, so any argument created while
	 * it is generated (such as those of the kernel structure resources) must fit in the room the
	 * bound leaves: the limit less the bound. A kernel that folds was never judged to fit, so
	 * nothing limits what compilation adds to it, and {@link Integer#MAX_VALUE} is returned.</p>
	 *
	 * @return the limit less the structural bound when the kernel provably fits, otherwise
	 *         {@link Integer#MAX_VALUE}
	 */
	protected int getArgumentAllowance() {
		if (isArgumentFoldingRequired()) {
			return Integer.MAX_VALUE;
		}

		int limit = getComputeContext().getArgumentLimit().getAsInt();
		return limit - getArgumentBound(limit);
	}

	/**
	 * Verifies that a compiled kernel declares no more arguments than its {@link ComputeContext}'s
	 * argument limit, when that limit is known.
	 *
	 * <p>A kernel can exceed the limit in three ways, and each is reported with its cause rather
	 * than left to fail at the backend far from it. A kernel that
	 * {@link #isArgumentFoldingEnabled() folds} may still be over the limit when too few of its
	 * arguments are small enough to fold. A kernel that folds nothing because folding is
	 * unavailable to it (aggregation is disabled, or the operation does not support it) is over
	 * whenever its arguments are. A kernel that folds nothing because its
	 * {@link #getArgumentBound(int) structural argument bound} fits the limit is over only when a
	 * component obtains an argument during scope preparation that is neither a leaf of the process
	 * tree nor reported by its {@link ScopeLifecycle#getScopeArgumentCount(int) scope argument
	 * count}, so the bound fell below the real count. A kernel compiled for a context with no
	 * known limit is not verified.</p>
	 *
	 * @param argumentCount the number of arguments the compiled kernel declares
	 * @throws HardwareException if the kernel declares more arguments than the known limit
	 */
	protected void verifyArgumentLimit(int argumentCount) {
		OptionalInt limit = getComputeContext().getArgumentLimit();
		if (limit.isEmpty() || argumentCount <= limit.getAsInt()) return;

		String cause;
		if (isArgumentFoldingEnabled()) {
			cause = "argument folding is enabled for it, but too few of its arguments are small enough to fold";
		} else if (isArgumentFoldingRequired()) {
			cause = "its structural argument bound exceeds the limit but argument folding is" +
					" disabled or unsupported for it";
		} else {
			cause = "its structural argument bound " + getArgumentBound(limit.getAsInt()) +
					" fits the limit, so a component obtains an argument during scope preparation" +
					" that its scope argument count does not report";
		}

		throw new HardwareException(getName() + " declares " + argumentCount +
				" kernel arguments, past the argument limit " + limit.getAsInt() + ": " + cause);
	}

	/**
	 * Returns an upper bound on the arguments this operation's kernel declares when none of them
	 * is folded, computed from the operation's structure alone, or any value greater than
	 * {@code cap} once the bound is known to exceed it.
	 *
	 * <p>The bound must never be lower than the real argument count, because a kernel judged to
	 * fit is compiled with every argument standalone. It must also depend only on structure the
	 * operation's signature encodes, so that every operation sharing a compiled kernel reaches the
	 * same decision. This implementation knows no structure and reports
	 * {@link Integer#MAX_VALUE}, so an operation that does not override it always folds.</p>
	 *
	 * @param cap the count past which the exact bound does not matter
	 * @return the structural argument bound, or a value greater than {@code cap}
	 */
	protected int getArgumentBound(int cap) {
		return Integer.MAX_VALUE;
	}

	/**
	 * Prepares the scope for compilation by creating argument mappings and input managers.
	 *
	 * <p>This method initializes the {@link MemoryDataArgumentMap} (see {@link #createArgumentMap()})
	 * and delegates to {@link #prepareScope(ArgumentProvider)} for scope-specific setup.</p>
	 *
	 * @throws UnsupportedOperationException if prepareScope has already been called
	 */
	protected void prepareScope() {
		if (argumentMap != null) {
			throw new UnsupportedOperationException("Redundant call to prepareScope");
		}

		resetArguments();

		argumentMap = createArgumentMap();
		prepareScope(argumentMap);
	}

	/**
	 * Prepares the scope with the specified input manager.
	 *
	 * @param manager The {@link ArgumentProvider} for handling input registration
	 */
	protected void prepareScope(ArgumentProvider manager) {
		prepareScope(manager, null);
	}

	/**
	 * Prepare the {@link Execution} for this {@link AcceleratedOperation}.
	 * This will obtain the {@link #getInstructionSetManager() InstructionSetManager}
	 * and either compile the operation or prepare the
	 * operation to use an {@link Execution} from a previously compiled
	 * {@link io.almostrealism.code.InstructionSet}.
	 *
	 * <p>An interrupted thread does not start a new compilation. If the operation
	 * has not been compiled yet and the calling thread's interrupt status is set,
	 * this fails with a {@link CompilationInterruptedException} (passed through
	 * unwrapped, as is any {@link HardwareException}) and the interrupt status is
	 * left set. Reusing an operation that is already compiled is not affected.</p>
	 *
	 * @return  An {@link Execution} for performing this operation
	 * @throws CompilationInterruptedException if a compilation is needed and the
	 *                                         calling thread is interrupted
	 */
	public Execution load() {
		try {
			long start = System.nanoTime();
			InstructionSetManager<?> manager = getInstructionSetManager();
			Execution operator = manager.getOperator(getExecutionKey());
			retrieveOperatorMetric.addEntry(System.nanoTime() - start);
			return operator;
		} catch (HardwareException e) {
			throw e;
		} catch (Exception e) {
			throw new HardwareException("Could not obtain operator", e);
		}
	}

	/**
	 * Executes this operation synchronously.
	 *
	 * <p>Applies any compute requirements, dispatches the kernel with no arguments,
	 * and waits for completion. This is the primary entry point for executing
	 * compiled operations.</p>
	 *
	 * <p>This is an interruptible blocking call: an interrupted calling thread fails
	 * rather than returning as though the work had finished (see
	 * {@link #awaitCompletion(AcceleratedProcessDetails)}).</p>
	 *
	 * @throws HardwareException if the calling thread is interrupted
	 */
	@Override
	public void run() {
		try {
			if (getComputeRequirements() != null) {
				Hardware.getLocalHardware().getComputer().pushRequirements(getComputeRequirements());
			}

			awaitCompletion(apply(null, new Object[0]));
		} finally {
			if (getComputeRequirements() != null) {
				Hardware.getLocalHardware().getComputer().popRequirements();
			}
		}
	}

	/**
	 * Waits until the dispatch described by {@code process} has been issued and has
	 * completed, so that its outputs may be read.
	 *
	 * <p>This is an interruptible blocking call. A completion wait that observes an interrupt
	 * returns early, with the interrupt status set, rather than throwing, so its return alone
	 * cannot establish that the work finished. Returning normally in that case would let the
	 * caller read outputs the kernel may still be writing, and a caller driving many
	 * dispatches (a per-tick loop, for example) would keep issuing work it never waits for.
	 * An interrupt is therefore reported as a failure. The status is only inspected after the
	 * wait returns, so a thread whose interrupt status is already set on entry fails the same
	 * way, as it would for any other interruptible blocking call; the interrupt status is left
	 * set for the caller.</p>
	 *
	 * <p>Whether an interrupt cuts the wait itself short depends on the backend's
	 * {@link Semaphore}: a wait that cannot observe interrupts (an
	 * OpenCL event wait, for example) blocks until the dispatch completes. Either way the
	 * interrupt is reported once the wait returns, so no caller proceeds past an interrupt
	 * as though nothing had happened, and a dispatch loop stops at the dispatch in progress
	 * when the interrupt arrives.</p>
	 *
	 * @param process the details returned by {@link #apply(MemoryBank, Object[])}
	 * @throws HardwareException if the calling thread's interrupt status is set once the
	 *                           completion wait returns
	 */
	protected void awaitCompletion(AcceleratedProcessDetails process) {
		process.awaitReady();
		waitFor(process.getSemaphore());

		if (Thread.currentThread().isInterrupted()) {
			throw new HardwareException("Interrupted before " + getName() + " completed");
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Dispatches this operation chaining on {@code dependsOn} (via
	 * {@link #apply(MemoryBank, Object[], Semaphore)}) and returns its completion
	 * {@link Semaphore} <em>without</em> blocking the host. This is the non-blocking
	 * counterpart to {@link #run()} (which is {@code submit(null)} followed by a wait); it
	 * lets a composite chain operations and defer the completion wait into the provider.</p>
	 */
	@Override
	public Semaphore submit(Semaphore dependsOn) {
		return dispatch(dependsOn).getSemaphore();
	}

	/**
	 * Dispatches this operation, with no arguments, ordered after {@code dependsOn}, under this
	 * operation's {@link #getComputeRequirements() compute requirements}, and returns the details
	 * of the dispatch once it has been issued, without waiting for it to complete.
	 *
	 * <p>This is the single step behind {@link #submit(Semaphore)}. A subclass whose submission
	 * must also act on the dispatch (registering work on its completion, for example) calls this
	 * rather than repeating the dispatch, so every submission runs under the same requirements.
	 * The dispatch has been issued ({@link AcceleratedProcessDetails#awaitReady()}) when this
	 * returns, so an operation chained after it is encoded after it.</p>
	 *
	 * @param dependsOn completion that must fire before the dispatch reads memory, or
	 *                  {@code null} to begin a chain
	 * @return the details of the issued dispatch, carrying its completion
	 */
	protected AcceleratedProcessDetails dispatch(Semaphore dependsOn) {
		try {
			if (getComputeRequirements() != null) {
				Hardware.getLocalHardware().getComputer().pushRequirements(getComputeRequirements());
			}

			AcceleratedProcessDetails process = apply(null, new Object[0], dependsOn);
			process.awaitReady();
			return process;
		} finally {
			if (getComputeRequirements() != null) {
				Hardware.getLocalHardware().getComputer().popRequirements();
			}
		}
	}

	/**
	 * Sets the argument evaluator for argument substitution.
	 *
	 * <p>The evaluator allows runtime substitution of arguments when reusing
	 * compiled operations with different input data (e.g., in instruction containers).</p>
	 *
	 * @param evaluator The argument evaluator to use
	 * @throws UnsupportedOperationException if a details factory is already set
	 */
	public void setEvaluator(ProcessArgumentEvaluator evaluator) {
		this.evaluator = evaluator;

		if (detailsFactory != null) {
			throw new UnsupportedOperationException();
		}
	}

	/**
	 * Clears the argument list along with every piece of state derived from it:
	 * the substitution evaluator, the per-operation aggregate copy plan, and the
	 * process details factory that caches both.
	 *
	 * <p>All of that state is derived from a single compiled scope. When the
	 * compiled instructions this operation was bound to are destroyed, a
	 * replacement compilation may lay out its arguments or aggregate differently,
	 * and executing through the old state silently reads and writes the wrong
	 * memory — so the whole set is discarded together and rebuilt by the next
	 * {@link #load()}.</p>
	 */
	@Override
	public void resetArguments() {
		super.resetArguments();

		this.evaluator = null;

		if (detailsFactory != null) {
			detailsFactory.destroy();
			detailsFactory = null;
		}

		if (argumentMap != null) {
			argumentMap.destroy();
			argumentMap = null;
		}
	}

	/**
	 * Creates a {@link MemoryReplacementManager} for managing memory aggregation and replacement
	 * during kernel execution. The manager handles input/output buffer allocation and consolidation,
	 * and copies a staged argument back after the kernel only when the kernel
	 * {@link #isArgumentWritten(int) may write} it.
	 *
	 * @return A new {@link MemoryReplacementManager} configured for this operation
	 */
	protected MemoryReplacementManager createMemoryReplacementManager() {
		return new MemoryReplacementManager(getComputeContext(),
				getComputeContext().getDataContext().getKernelMemoryProvider(),
				this::createAggregatedInput, this::isArgumentWritten);
	}

	/**
	 * Returns whether the kernel this operation dispatches may write the argument at the given
	 * position of its argument list. Memory staged for an argument it cannot write is not copied
	 * back after the kernel (see {@link MemoryReplacementManager}).
	 *
	 * <p>Only the compiled code can answer, so this operation, which does not hold it, answers that
	 * any argument may be written; an operation that compiles its kernel answers from the compiled
	 * code.</p>
	 *
	 * @param index the position of the argument
	 * @return true if the kernel may write the argument
	 */
	protected boolean isArgumentWritten(int index) {
		return true;
	}

	/**
	 * Creates and initializes the {@link ProcessDetailsFactory} for this operation.
	 *
	 * <p>The factory produces {@link AcceleratedProcessDetails} instances that contain
	 * argument metadata, memory configuration, and execution context for each operation invocation.
	 * This method is synchronized to ensure only one factory is created even under concurrent access.</p>
	 */
	protected synchronized void createDetailsFactory() {
		if (detailsFactory != null) return;

		detailsFactory = new ProcessDetailsFactory<>(
				isFixedCount(), getCount(),
				getArgumentVariables(), getOutputArgumentIndex(), getOutputOffset(),
				this::createMemoryReplacementManager,
				getComputeContext()::runLater,
				AbstractComputeContext::isAnyExecutorThread);

		if (evaluator != null) {
			detailsFactory.setEvaluator(evaluator);
		}
	}

	/**
	 * Returns the {@link ProcessDetailsFactory} for this operation, creating it if necessary.
	 *
	 * <p>The factory is lazily initialized on first access. It produces {@link AcceleratedProcessDetails}
	 * instances containing argument metadata and execution context for each operation invocation.</p>
	 *
	 * @return The process details factory
	 */
	public ProcessDetailsFactory getDetailsFactory() {
		if (detailsFactory == null) {
			createDetailsFactory();
		}

		return detailsFactory;
	}

	/**
	 * Retains the compiled instructions the arguments of this operation are bound from, first
	 * obtaining them if this operation does not have them or if they have been evicted, so that the
	 * {@link #getDetailsFactory() details factory} is not replaced until a matching
	 * {@link InstructionSetManager#releaseAfterDispatch()}. An {@link EvaluationPass} retains every
	 * kernel it reads the factory of for as long as the pass lasts, so that each invocation it
	 * prepares with a factory is constructed by that same factory.
	 *
	 * @return the retained manager, which the caller releases
	 * @throws UnsupportedOperationException if the operation was not compiled
	 */
	synchronized InstructionSetManager<?> retainForEvaluation() {
		requireLiveContext();
		return retainInstructions();
	}

	/**
	 * Retains the {@link InstructionSetManager} the arguments of this operation are bound from, so
	 * that it is not destroyed until a matching {@link InstructionSetManager#releaseAfterDispatch()}.
	 * If the bindings are absent, or are cleared before the manager is retained, they are obtained
	 * again, so the manager retained is always the one the bindings come from.
	 *
	 * @return the retained manager
	 * @throws UnsupportedOperationException if the operation was not compiled
	 */
	private InstructionSetManager<?> retainInstructions() {
		while (true) {
			if (getArguments() == null) {
				if (getInstructionSetManager() == null) {
					throw new UnsupportedOperationException("Operation was not compiled");
				}

				load();
			}

			InstructionSetManager<?> manager = getInstructionSetManager();
			manager.retainForDispatch();
			if (getArguments() != null) return manager;
			manager.releaseAfterDispatch();
		}
	}

	/**
	 * Creates {@link AcceleratedProcessDetails} for executing this operation with the specified arguments.
	 *
	 * <p>Process details contain all information needed for execution: argument arrays, memory buffers,
	 * output destination, and semaphore for synchronization. This method prepares arguments according to
	 * the operation's configuration (kernel vs JNI, aggregated vs non-aggregated).</p>
	 *
	 * @param output The destination memory bank for operation results
	 * @param args   The input arguments for the operation
	 * @return Process details ready for execution
	 */
	protected AcceleratedProcessDetails getProcessDetails(MemoryBank output, Object[] args) {
		return getProcessDetails(output, args, null);
	}

	/**
	 * Creates process details with argument configuration, ordering every argument
	 * evaluation after the given completion.
	 *
	 * <p>Arguments backed by a hardware dispatch chain the dependency through the
	 * provider; arguments evaluated on the host wait for the completion on their
	 * evaluation thread before reading. This guarantees that argument preparation
	 * never observes memory from before the work this operation depends on.</p>
	 *
	 * @param output    The destination memory bank for operation results
	 * @param args      The input arguments for the operation
	 * @param dependsOn completion that must fire before argument evaluation reads
	 *                  memory, or {@code null} when there is no dependency
	 * @return Process details ready for execution
	 */
	protected AcceleratedProcessDetails getProcessDetails(MemoryBank output, Object[] args, Semaphore dependsOn) {
		return getDetailsFactory().construct(output, args, dependsOn);
	}

	/**
	 * Applies this operation with the specified output destination and arguments.
	 *
	 * <p>This method orchestrates the full execution lifecycle:</p>
	 * <ol>
	 *   <li>Creates process details with argument configuration</li>
	 *   <li>Sets up a semaphore for synchronization</li>
	 *   <li>Registers a completion listener that:
	 *       <ul>
	 *         <li>Loads and configures the operator</li>
	 *         <li>Runs preprocessing (if required)</li>
	 *         <li>Executes the kernel</li>
	 *         <li>Runs postprocessing (if required)</li>
	 *       </ul>
	 *   </li>
	 * </ol>
	 *
	 * @param output The destination memory bank for operation results, or null
	 * @param args   The input arguments for the operation
	 * @return Process details containing execution state and semaphore for synchronization
	 * @throws UnsupportedOperationException if the operation was not compiled
	 */
	protected AcceleratedProcessDetails apply(MemoryBank output, Object[] args) {
		return apply(output, args, null);
	}

	/**
	 * Applies this operation, chaining on a prior operation's completion.
	 *
	 * <p>Equivalent to {@link #apply(MemoryBank, Object[])} except that {@code dependsOn},
	 * when non-null, is passed to the operator so the provider can make this dispatch wait
	 * on the prior operation's completion <em>inside the provider</em> (e.g. an OpenCL
	 * {@code cl_event} wait-list) rather than blocking the host. The returned details'
	 * {@link AcceleratedProcessDetails#getSemaphore() completion semaphore} is this
	 * operation's completion, suitable for use as the next operation's {@code dependsOn}.
	 * Completions of asynchronously produced arguments (delivered via
	 * {@link AcceleratedProcessDetails#result(int, Object, Semaphore)}) are merged with
	 * {@code dependsOn} through {@link OperationSemaphore#all}, so the kernel is ordered after the
	 * work producing its inputs the same way.</p>
	 *
	 * <p><strong>Execution model.</strong> Two independent memory mechanisms may wrap
	 * the kernel. Every copy on both sides is a {@link Submittable} over the operation's
	 * {@link io.almostrealism.code.ComputeContext#copy(Object, Object, Semaphore) ComputeContext copy},
	 * chained on the completion it must be ordered after — nothing in this method blocks the
	 * host; the operation's completion semaphore is the tail of the chain, waited only at a
	 * genuine boundary (the {@code OperationList} runner's trailing wait, or a top-level
	 * {@code run()}/{@code evaluate()}):</p>
	 * <ul>
	 *   <li><strong>Cross-provider replacement</strong> (active when {@code !process.isEmpty()};
	 *   managed by {@link org.almostrealism.hardware.mem.MemoryReplacementManager}). Arguments not
	 *   already on the kernel's provider are reserved into a provider-owned temp:
	 *   {@code process.getPrepareOperations()} copies them in before the kernel (chained ahead of
	 *   it), {@code process.getPostprocessOperations()} copies the results back chained on the
	 *   kernel's completion. A context with no asynchronous copy mechanism waits for the kernel
	 *   inside the copy's submit, so behavior degrades to the previous per-operation wait only
	 *   where the hardware cannot do better.</li>
	 *   <li><strong>Compile-time argument aggregation</strong> (active when the argument map has
	 *   replacements; managed by {@link MemoryDataArgumentMap}). Small inputs are folded into one
	 *   aggregate kernel buffer; their data is copied in before the kernel, except that a read-only
	 *   slice the kernel does not write is copied in by the first dispatch only, and a slice the
	 *   kernel does not read is not copied in by a dispatch that does not copy it back (the map's
	 *   {@link MemoryDataArgumentMap#getPrepareOperations(boolean) prepare operations} make that
	 *   decision, so this method submits whatever the map selects). Only a slice the
	 *   compiled kernel's scope may write is ever copied back (see
	 *   {@link MemoryDataArgumentMap#getWrittenSlices}); the staged copy of a slice it only reads
	 *   is unchanged. Whether each such slice is copied back afterward follows the side-effect
	 *   policy: {@code output == null} copies every one back; {@code output != null} (default) copies none (the caller's explicit output is
	 *   taken to be the only result of interest); {@code output != null} with
	 *   {@link MemoryDataArgumentMap#enableStrictSideEffects strict side-effects} copies back every
	 *   slice except the one aliasing {@code output} (so an in-place {@code x = x + y} is not
	 *   overwritten by the stale read copy of {@code x}). Both {@code output != null} policies rely
	 *   on the kernel having written {@code output}'s own memory, and it always has: the explicit
	 *   {@code output} is bound directly at the output argument index (see
	 *   {@link ProcessDetailsFactory}), and that argument is the operation's own destination,
	 *   which is never folded. A slice of the aggregate that happens to alias {@code output} is
	 *   therefore only ever the pre-kernel read copy of an input, and copying it back would
	 *   discard the result &mdash; which is why the aliasing slice is skipped, never copied.</li>
	 * </ul>
	 *
	 * <p>When both apply, they move disjoint memory. The aggregate is allocated on the kernel's
	 * provider (see {@link #createAggregatedInput}), which is the provider the replacement stages
	 * onto, so the replacement never stages the aggregate; and an argument folded into the
	 * aggregate is no longer a kernel argument the replacement could stage. Each group of copies is
	 * therefore ordered after exactly the work it depends on and nothing else: both groups of
	 * copy-ins after {@code dependsOn} (and the delivered arguments), both groups of copy-outs after
	 * the kernel, with the kernel ordered after both copy-ins and the operation's completion
	 * covering the kernel and both copy-outs. Ordering one group behind the other would add nothing
	 * to correctness, but on a context that queues its own copies while a copy of memory it does
	 * not own runs on the host (Metal, for an argument in native memory), a host copy chained on a
	 * queued copy commits the command buffer to wait for it, and the work queued after the host
	 * copy then waits for the host copy in turn: a dispatch with both kinds of argument would make
	 * a round trip to the device for each group instead of one. The aggregate copies are submitted
	 * before the replacement's on each side, so that they join the command buffer of the kernel
	 * before a host copy chained on the kernel commits it.</p>
	 *
	 * <p><strong>Thread-local propagation.</strong> The dispatch below is registered as a
	 * {@link AcceleratedProcessDetails#whenReady(Runnable) whenReady} listener. Once every
	 * argument is available it runs on whichever thread takes it first: the thread waiting for
	 * it in {@link AcceleratedProcessDetails#awaitReady() awaitReady} (ordinarily the one that
	 * called this method), or the thread it is handed to &mdash; a {@code ComputeContext}
	 * executor thread when hardware is asynchronous, otherwise the thread that delivered the
	 * last argument. The active {@link ComputeRequirement}s and
	 * the active {@link Heap} are both thread-local, so both are captured on the calling
	 * thread and re-established inside the listener. Skipping the {@link Heap} half of this
	 * would make {@link Heap#addPendingKernel(Semaphore)} a silent no-op whenever the listener
	 * runs on the executor thread (its {@link Heap#getDefault()} is unset there), so the
	 * dispatched kernel's completion would never be registered with the {@link Heap.HeapStage}
	 * that owns its argument memory, and that memory could be freed and reused while the
	 * kernel is still running.</p>
	 *
	 * <p><strong>Eviction safety.</strong> The instruction cache can evict (and destroy) the manager
	 * whose compiled instructions this dispatch binds to, on another thread, at any time &mdash;
	 * including after this method returns, while the kernel is still running. This method retains
	 * that manager ({@link InstructionSetManager#retainForDispatch()}) before reading any binding and
	 * releases it only when the dispatch's completion settles, so the destroy is deferred until the
	 * dispatch finishes rather than clearing the bindings or freeing the instruction set out from
	 * under it. The retain is matched to the manager the bindings actually come from: if an eviction
	 * clears the bindings in the narrow window before the retain, they are rebuilt and the retain is
	 * retried.</p>
	 *
	 * <p>The retain is released on every terminal path so the manager is never pinned: the dispatch's
	 * completion settling on success, the dispatch listener failing, a synchronous failure before the
	 * dispatch is registered, and &mdash; via {@link AcceleratedProcessDetails#whenReadyFailed} &mdash;
	 * the case where argument processing fails and the dispatch listener is discarded without running.</p>
	 *
	 * @param output    The destination memory bank for operation results, or null
	 * @param args      The input arguments for the operation
	 * @param dependsOn The prior operation's completion {@link Semaphore} to chain on, or null
	 * @return Process details containing execution state and the completion semaphore
	 * @throws UnsupportedOperationException if the operation was not compiled
	 */
	protected synchronized AcceleratedProcessDetails apply(MemoryBank output, Object[] args, Semaphore dependsOn) {
		return apply(output, dependsOn, () -> getProcessDetails(output, args, dependsOn));
	}

	/**
	 * Applies this operation to arguments that have already been prepared, some of which an
	 * {@link EvaluationPass} may have evaluated, exactly as
	 * {@link #apply(MemoryBank, Object[], Semaphore)} applies it to arguments it prepares itself.
	 *
	 * @param prepared  the arguments, prepared by the {@link #getDetailsFactory() details factory}
	 *                  while its instructions were {@link #retainForEvaluation() retained}
	 * @param dependsOn the prior operation's completion to chain on, or null
	 * @return process details containing execution state and the completion semaphore
	 * @throws UnsupportedOperationException if the operation was not compiled
	 */
	synchronized AcceleratedProcessDetails apply(ProcessDetailsFactory.PreparedArguments prepared, Semaphore dependsOn) {
		return apply(prepared.getOutput(), dependsOn, () -> getDetailsFactory().construct(prepared, dependsOn));
	}

	/**
	 * Performs {@link #apply(MemoryBank, Object[], Semaphore)} for the invocation the given supplier
	 * constructs. The instructions the invocation binds to are retained before it is constructed.
	 *
	 * @param output    the destination memory bank of the invocation, or null
	 * @param dependsOn the prior operation's completion to chain on, or null
	 * @param details   constructs the invocation
	 * @return the invocation, with its dispatch registered
	 */
	private AcceleratedProcessDetails apply(MemoryBank output, Semaphore dependsOn,
											Supplier<AcceleratedProcessDetails> details) {
		requireLiveContext();

		// An eviction firing mid-dispatch defers destroying the manager until completion
		InstructionSetManager<?> manager = retainInstructions();

		AtomicBoolean dispatchReleased = new AtomicBoolean();
		boolean registered = false;

		try {
		// Load the inputs, ordering argument evaluation after the prior completion
		AcceleratedProcessDetails process = details.get();
		process.setReadyLatch(new DefaultLatchSemaphore(getMetadata(), 1));

		// See the class/method javadoc above for why both of these are captured here.
		List<ComputeRequirement> activeRequirements =
				Hardware.getLocalHardware().getComputer().getActiveRequirements();
		Heap.HeapStage activeHeapStage = Heap.getDefault() == null ? null : Heap.getDefault().getStage();

		InstructionSetManager<?> retained = manager;

		process.whenReady(() -> {
			if (!activeRequirements.isEmpty()) {
				Hardware.getLocalHardware().getComputer().pushRequirements(activeRequirements);
			}

			// Latest submitted work; the catch settles resource release after it on a synchronous failure.
			Semaphore inflight = null;

			try {
				MemoryData input[] = process.getArguments(MemoryData[]::new);

				// Prepare the operator
				Execution operator = setupOperator(process);

				boolean aggregating = argumentMap != null && argumentMap.hasReplacements();
				boolean aggregateCopyOut = aggregating
						&& (output == null || MemoryDataArgumentMap.enableStrictSideEffects);
				boolean processing = !process.isEmpty();

				if (bindingListener != null) bindingListener.dispatched(getMetadata(), aggregating);

				// Each copy group follows only what it depends on, merged with no host wait (see javadoc).
				List<Semaphore> pending = process.getArgumentCompletions();
				pending.add(dependsOn);
				Semaphore arguments = OperationSemaphore.all(getMetadata(), pending);

				List<Semaphore> prepared = new ArrayList<>(Collections.singletonList(arguments));
				if (aggregating) {
					// Tracked at once, so a failure submitting the staging copies still waits for this group.
					Semaphore copyIn = Submittable.submit(argumentMap.getPrepareOperations(aggregateCopyOut), arguments);
					prepared.add(copyIn);
					if (copyIn != null) inflight = copyIn;
				}

				if (processing) prepared.add(Submittable.submit(process.getPrepareOperations(), arguments));

				Semaphore ready = OperationSemaphore.all(getMetadata(), prepared);
				if (ready != arguments) inflight = ready;

				Semaphore nextSemaphore = operator.accept(input, ready);
				if (nextSemaphore != null) inflight = nextSemaphore;

				// activeHeapStage avoids Heap.addPendingKernel()'s thread-local lookup; see javadoc above.
				if (activeHeapStage != null) activeHeapStage.addPendingKernel(nextSemaphore);

				List<Semaphore> finished = new ArrayList<>(Collections.singletonList(nextSemaphore));
				if (aggregateCopyOut) {
					// Follows the kernel, so tracking it alone still covers the kernel if the next submission fails.
					Semaphore copyOut = Submittable.submit(argumentMap.getPostprocessOperations(output), nextSemaphore);
					finished.add(copyOut);
					if (copyOut != null) inflight = copyOut;
				}

				if (processing) finished.add(Submittable.submit(process.getPostprocessOperations(), nextSemaphore));

				Semaphore completion = OperationSemaphore.all(getMetadata(), finished);
				if (completion != nextSemaphore) inflight = completion;

				// Callers wait on (and chain via dependsOn) the kernel and its copy-outs; a fully
				// synchronous provider returns no completion, leaving the host latch in place.
				process.setSemaphore(completion);

				if (completion != null && completion != nextSemaphore && activeHeapStage != null) {
					// The trailing copy-out runs after the kernel, so heap lifecycle must wait for it too.
					activeHeapStage.addPendingKernel(completion);
				}

				if (process.hasResources()) {
					// The details are destroyed once their completion settles, failed or not, since
					// nothing reads their memory after; MetalSemaphore attaches whenSettled passively.
					if (completion == null) {
						process.destroy();
					} else {
						completion.whenSettled(process::destroy);
					}
				}

				// Release the manager retention once the dispatch's work has completed, so the
				// compiled instructions survive an eviction that fires mid-dispatch.
				if (completion == null) {
					if (dispatchReleased.compareAndSet(false, true)) retained.releaseAfterDispatch();
				} else {
					completion.whenSettled(() -> {
						if (dispatchReleased.compareAndSet(false, true)) retained.releaseAfterDispatch();
					});
				}
			} catch (RuntimeException | Error e) {
				// A synchronous failure never installs the completion-driven release above
				process.releaseResourcesAfterFailure(e, inflight);

				// A failure here precedes the completion-driven manager release and leaves no kernel
				// in flight, so release the retain now (whether this listener ran on the calling
				// thread or an executor thread, where the throw never reaches apply).
				if (dispatchReleased.compareAndSet(false, true)) retained.releaseAfterDispatch();

				throw e;
			} finally {
				if (!activeRequirements.isEmpty()) {
					Hardware.getLocalHardware().getComputer().popRequirements();
				}
			}
		});

			// Discarded (never-run) listeners release the retain here; see whenReadyFailed.
			process.whenReadyFailed(t -> {
				if (dispatchReleased.compareAndSet(false, true)) retained.releaseAfterDispatch();
			});

			registered = true;
			return process;
		} finally {
			// A synchronous failure before the dispatch was registered never reaches the
			// completion-driven release above, so balance the retain here.
			if (!registered && dispatchReleased.compareAndSet(false, true)) manager.releaseAfterDispatch();
		}
	}

	/**
	 * Prepares the {@link Execution} operator for running the kernel with the specified process details.
	 *
	 * <p>This method loads the compiled kernel/native code and sets the work range it is dispatched
	 * over (see {@link io.almostrealism.kernel.KernelWork}) to the process details' kernel size,
	 * starting from the first work item.</p>
	 *
	 * @param process The process details containing kernel size and execution metadata
	 * @return The configured {@link Execution} operator ready to accept arguments
	 * @throws HardwareException if the operator has been destroyed, or cannot be dispatched over
	 *                           the kernel size
	 */
	protected Execution setupOperator(AcceleratedProcessDetails process) {
		try {
			Execution operator = load();

			if (operator.isDestroyed()) {
				throw new HardwareException("Operator has already been destroyed");
			}

			operator.setGlobalWorkOffset(0);
			operator.setGlobalWorkSize(process.getKernelSize());

			return operator;
		} catch (HardwareException e) {
			throw e;
		} catch (Exception e) {
			throw new HardwareException("Could not setup operator", e);
		}
	}

	/**
	 * Destroys this operation and releases associated resources.
	 *
	 * <p>Calls the parent destroy method and cleans up the argument map and the
	 * details factory's destination reuse slots.</p>
	 */
	@Override
	public void destroy() {
		super.destroy();
		resetArguments();
	}

	/** Returns the console for logging operations. */
	@Override
	public Console console() { return console; }
}
