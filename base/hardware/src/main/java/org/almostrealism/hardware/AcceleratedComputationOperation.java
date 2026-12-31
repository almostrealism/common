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
import io.almostrealism.code.NamedFunction;
import io.almostrealism.code.ScopeLifecycle;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.Process;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationInfo;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.scope.Argument;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.ExpressionCache;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.ScopeSettings;
import io.almostrealism.uml.Named;
import io.almostrealism.uml.Signature;
import org.almostrealism.hardware.arguments.ProcessArgumentMap;
import org.almostrealism.io.Describable;
import org.almostrealism.hardware.instructions.ComputableInstructionSetManager;
import org.almostrealism.hardware.instructions.ComputationInstructionsManager;
import org.almostrealism.hardware.instructions.ComputationScopeCompiler;
import org.almostrealism.hardware.instructions.DefaultExecutionKey;
import org.almostrealism.hardware.instructions.ExecutionKey;
import org.almostrealism.hardware.instructions.ScopeInstructionsManager;
import org.almostrealism.hardware.kernel.CompiledKernelStructureContext;
import org.almostrealism.hardware.instructions.ScopeSignatureExecutionKey;
import org.almostrealism.hardware.mem.AcceleratedProcessDetails;
import org.almostrealism.hardware.mem.AggregateLayout;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.io.Describable;
import org.almostrealism.lifecycle.WeakRunnable;

import java.util.List;
import java.util.function.Supplier;

/**
 * Accelerated operation that wraps a {@link Computation} for compilation and execution on hardware accelerators.
 *
 * <p>{@link AcceleratedComputationOperation} bridges the gap between high-level {@link Computation} abstractions
 * and low-level hardware execution by compiling computations into {@link Scope} objects, managing instruction set
 * caching via signatures, and coordinating execution through the {@link AcceleratedOperation} framework.</p>
 *
 * <h2>Computation Compilation</h2>
 *
 * <p>The wrapped {@link Computation} is compiled into executable code via {@link ComputationScopeCompiler}:</p>
 * <pre>{@code
 * // Create computation
 * Computation<PackedCollection> multiply = c -> c.multiply(2.0);
 *
 * // Wrap for acceleration; the Computer selects the context for the computation
 * AcceleratedComputationOperation op = new AcceleratedComputationOperation(
 *     Hardware.getLocalHardware().getComputer().getContext(multiply),
 *     multiply
 * );
 *
 * // Compilation happens during prepareScope or first execution
 * op.prepareScope();  // Compiles Computation -> Scope -> Kernel/Native
 * }</pre>
 *
 * <h2>Instruction Set Reuse via Signatures</h2>
 *
 * <p>When {@link ScopeSettings#enableInstructionSetReuse} is true and the computation provides
 * a signature, compiled kernels are cached and shared across multiple instances:</p>
 * <pre>{@code
 * // First computation with signature "vectorAdd"
 * Computation<PackedCollection> add1 = ...;
 * add1.getMetadata().setSignature("vectorAdd");
 * AcceleratedComputationOperation op1 = new AcceleratedComputationOperation(..., add1);
 * op1.prepareScope();  // Compiles and caches under signature "vectorAdd"
 *
 * // Second computation with same signature
 * Computation<PackedCollection> add2 = ...;
 * add2.getMetadata().setSignature("vectorAdd");
 * AcceleratedComputationOperation op2 = new AcceleratedComputationOperation(..., add2);
 * op2.prepareScope();  // Reuses cached kernel from "vectorAdd"
 * }</pre>
 *
 * <p>This significantly reduces compilation overhead for repeated operations with the same structure.</p>
 *
 * <h2>Instruction Set Management</h2>
 *
 * <p>Two instruction set managers are used depending on signature availability:</p>
 * <ul>
 *   <li><b>{@link ScopeInstructionsManager}:</b> When signature is available, enables cross-instance caching</li>
 *   <li><b>{@link ComputationInstructionsManager}:</b> When no signature, creates operation-specific instruction set</li>
 * </ul>
 *
 * <pre>{@code
 * @Override
 * public ComputableInstructionSetManager getInstructionSetManager() {
 *     String signature = signature();
 *
 *     if (ScopeSettings.enableInstructionSetReuse && signature != null) {
 *         // Reusable instruction set shared across operations
 *         return computer.getScopeInstructionsManager(signature, ...);
 *     } else {
 *         // Operation-specific instruction set
 *         return new ComputationInstructionsManager(...);
 *     }
 * }
 * }</pre>
 *
 * <h2>Execution Keys</h2>
 *
 * <p>Execution keys uniquely identify compiled kernels within an instruction set:</p>
 * <ul>
 *   <li><b>{@link ScopeSignatureExecutionKey}:</b> When signature-based caching is enabled</li>
 *   <li><b>{@link DefaultExecutionKey}:</b> Based on function name and argument count otherwise</li>
 * </ul>
 *
 * <h2>Integration with Computation</h2>
 *
 * <p>Properties are delegated to the wrapped {@link Computation}:</p>
 * <ul>
 *   <li><b>Metadata:</b> {@link #getMetadata()} delegates to {@link OperationInfo#getMetadata()}</li>
 *   <li><b>Count:</b> {@link #getCountLong()} delegates to {@link Countable#getCountLong()} or {@link ParallelProcess#getParallelism()}</li>
 *   <li><b>Compute Requirements:</b> {@link #getComputeRequirements()} from {@link ComputationScopeCompiler}</li>
 *   <li><b>Name:</b> {@link #getName()} via {@link Named}</li>
 * </ul>
 *
 * <h2>Lifecycle</h2>
 *
 * <pre>{@code
 * // Create operation
 * AcceleratedComputationOperation op = new AcceleratedComputationOperation(context, computation);
 *
 * // Prepare scope (triggers compilation if needed)
 * op.prepareScope();
 *
 * // Execute (uses cached kernel if available)
 * AcceleratedProcessDetails process = op.apply(output, args);
 * process.awaitReady();              // Dispatch has been issued
 * process.getSemaphore().waitFor();  // Kernel has completed
 *
 * // Cleanup
 * op.destroy();
 * }</pre>
 *
 * <h2>Common Patterns</h2>
 *
 * <h3>Creating from Computation</h3>
 * <pre>{@code
 * // Define computation
 * Computation<PackedCollection> normalize = c -> c.divide(c.max());
 *
 * // Wrap for execution; the Computer selects the context for the computation
 * AcceleratedComputationOperation normalizeOp = new AcceleratedComputationOperation(
 *     Hardware.getLocalHardware().getComputer().getContext(normalize),
 *     normalize
 * );
 * }</pre>
 *
 * <h3>Using with Signature-Based Caching</h3>
 * <pre>{@code
 * // Instruction set reuse is on unless AR_INSTRUCTION_SET_REUSE disables it for the JVM
 * // Create computation with signature
 * Computation<PackedCollection> op = ...;
 * op.getMetadata().setSignature("myOperation");
 *
 * // All operations with this signature share compiled kernels
 * AcceleratedComputationOperation acc = new AcceleratedComputationOperation(context, op);
 * }</pre>
 *
 * @param <T> The type of data produced by the wrapped {@link Computation}
 * @see AcceleratedOperation
 * @see Computation
 * @see ComputationScopeCompiler
 * @see ScopeInstructionsManager
 * @see ComputableInstructionSetManager
 */
public class AcceleratedComputationOperation<T> extends AcceleratedOperation<MemoryData>
		implements Countable, Signature {

	/** The high-level computation to be compiled and executed on hardware accelerators. */
	private Computation<T> computation;

	/** Compiler that transforms the computation into executable {@link Scope} objects. */
	private ComputationScopeCompiler<T> compiler;

	/** Manages compiled instruction sets and caching for this computation. */
	private ComputableInstructionSetManager<?> instructions;

	/**
	 * True when {@link #instructions} is a shared, signature-cached manager owned by the
	 * {@link DefaultComputer}. A privately created manager is this operation's own asset
	 * and is destroyed with it (see {@link #destroy()}); a shared manager is not.
	 */
	private boolean sharedInstructions;

	/**
	 * Creates an accelerated operation for the specified computation.
	 *
	 * <p>Wraps the {@link Computation} for hardware execution, initializing the function
	 * name and preparing for compilation. The operation is not compiled until first use.</p>
	 *
	 * @param context The {@link ComputeContext} to execute on (OpenCL, Metal, JNI, etc.)
	 * @param c The {@link Computation} to accelerate
	 */
	public AcceleratedComputationOperation(ComputeContext<MemoryData> context, Computation<T> c) {
		super(context);
		this.computation = c;
		init();
	}

	/**
	 * Initializes the function name from the wrapped {@link Computation}.
	 *
	 * <p>If the computation implements {@link NamedFunction}, uses its function name.
	 * Otherwise, generates a name from the computation's class.</p>
	 */
	public void init() {
		if (getComputation() instanceof NamedFunction) {
			setFunctionName(((NamedFunction) getComputation()).getFunctionName());
		} else {
			setFunctionName(functionName(getComputation().getClass()));
		}
	}

	/**
	 * Returns the wrapped {@link Computation} being accelerated.
	 *
	 * @return The computation
	 */
	public Computation<T> getComputation() { return computation; }

	/**
	 * Returns the {@link ComputationScopeCompiler} for this operation.
	 *
	 * <p>Creates the compiler on first access. The compiler translates the
	 * {@link Computation} into a {@link Scope} suitable for hardware execution.</p>
	 *
	 * @return The computation scope compiler
	 */
	public ComputationScopeCompiler<T> getCompiler() {
		if (compiler == null) {
			compiler = new ComputationScopeCompiler<>(getComputation());
		}

		return compiler;
	}

	/**
	 * Returns the {@link OperationMetadata} for this operation.
	 *
	 * <p>Delegates to the wrapped computation if it implements {@link OperationInfo}.</p>
	 *
	 * @return The operation metadata
	 * @throws UnsupportedOperationException if computation does not provide metadata
	 */
	@Override
	public OperationMetadata getMetadata() {
		if (computation instanceof OperationInfo) {
			return ((OperationInfo) computation).getMetadata();
		}

		throw new UnsupportedOperationException();
	}

	/**
	 * Returns the parallelism count for this operation.
	 *
	 * <p>Determines how many parallel work items to dispatch:</p>
	 * <ul>
	 *   <li>If computation is a {@link ParallelProcess}, returns its parallelism</li>
	 *   <li>If computation is {@link Countable}, returns its count</li>
	 *   <li>Otherwise returns 1 (sequential execution)</li>
	 * </ul>
	 *
	 * @return The number of parallel work items
	 */
	@Override
	public long getCountLong() {
		if (getComputation() instanceof ParallelProcess) {
			return ((ParallelProcess) getComputation()).getParallelism();
		}

		return getComputation() instanceof Countable ? ((Countable) getComputation()).getCountLong() : 1;
	}

	/**
	 * Returns whether the parallelism count is fixed at compile time.
	 *
	 * <p>Fixed counts allow kernel optimizations. Returns true unless the
	 * computation is a {@link Countable} with variable count.</p>
	 *
	 * @return true if count is fixed, false if dynamic
	 */
	@Override
	public boolean isFixedCount() {
		return !(getComputation() instanceof Countable) || ((Countable) getComputation()).isFixedCount();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Defers to the wrapped computation when it is {@link Aggregatable}, so a computation whose
	 * arguments must not be aggregated (for example a pure memory-to-memory copy) can opt out.</p>
	 */
	@Override
	public boolean isArgumentAggregationSupported() {
		return Aggregatable.isArgumentAggregationSupported(getComputation());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The bound is one for the output plus the computation's
	 * {@link Computation#getInputArgumentBound(int) input argument bound}: the leaf positions of
	 * its process tree plus the {@link ScopeLifecycle#getScopeArgumentCount(int) scope argument
	 * count} of every position of that tree. Every argument the computation's own inputs
	 * contribute is reached through a leaf of that tree, and every argument a node obtains while
	 * its scope is prepared for a value that is not one of its inputs (a derivative's target, a
	 * collection an ordering reads, the branches of a switch) is reported by that node's scope
	 * argument count. The arguments the kernel structure resources add while the kernel is
	 * generated are not leaves; {@link #prepareScope(ArgumentProvider)} keeps them within the
	 * {@link #getArgumentAllowance() allowance} the bound leaves under the limit. A computation
	 * that is not a {@link Process} has no structure to count and always folds.</p>
	 */
	@Override
	protected int getArgumentBound(int cap) {
		return (int) Math.min(Integer.MAX_VALUE, 1L + getComputation().getInputArgumentBound(cap - 1));
	}

	/**
	 * Returns the human-readable name of this operation.
	 *
	 * <p>Delegates to {@link Named#nameOf(Object)} on the wrapped computation.</p>
	 *
	 * @return The operation name
	 */
	@Override
	public String getName() {
		return Named.nameOf(getComputation());
	}

	/**
	 * Returns the compute requirements for this operation.
	 *
	 * <p>Requirements specify hardware constraints (GPU-only, CPU-only, memory limits, etc.)
	 * that filter context selection. Delegates to the {@link ComputationScopeCompiler}.</p>
	 *
	 * @return The list of compute requirements
	 */
	@Override
	public List<ComputeRequirement> getComputeRequirements() {
		return getCompiler().getComputeRequirements();
	}

	/**
	 * Returns the instruction set manager for compiled kernels.
	 *
	 * <p>Creates the manager on first access, choosing between:</p>
	 * <ul>
	 *   <li><b>{@link ScopeInstructionsManager}:</b> When signature-based reuse is enabled,
	 *       allows kernel sharing across operations with the same signature</li>
	 *   <li><b>{@link ComputationInstructionsManager}:</b> Operation-specific manager
	 *       when reuse is disabled or no signature is available</li>
	 * </ul>
	 *
	 * <p>The manager handles kernel compilation, caching, and lifecycle.</p>
	 *
	 * @param <K> The execution key type
	 * @return The instruction set manager
	 */
	@Override
	public <K extends ExecutionKey> ComputableInstructionSetManager<K> getInstructionSetManager() {
		if (instructions == null) {
			String signature = signature();

			if (ScopeSettings.enableInstructionSetReuse && signature != null) {
				DefaultComputer computer = Hardware.getLocalHardware().getComputer();

				ScopeInstructionsManager<?> shared = computer.getScopeInstructionsManager(
						signature, getComputation(), getComputeContext(), this::getScope);
				shared.addDestroyListener(new WeakRunnable<>(this, AcceleratedComputationOperation::resetInstructions));
				instructions = shared;
				sharedInstructions = true;
			} else {
				instructions = new ComputationInstructionsManager(
						getComputeContext(), this::getScope);
				if (!compiler.isCompiled()) compile();
			}
		}

		return (ComputableInstructionSetManager) instructions;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The answer is the one the compiled instructions this operation dispatches give (see
	 * {@link ComputableInstructionSetManager#isArgumentWritten(int)}), read off the scope they are
	 * compiled from, so an operation reusing shared instructions answers as the operation that
	 * compiled them does. Without instructions every argument counts as written.</p>
	 */
	@Override
	protected boolean isArgumentWritten(int index) {
		return instructions == null || instructions.isArgumentWritten(index);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The answer is the one the compiled instructions this operation dispatches give (see
	 * {@link ComputableInstructionSetManager#isArgumentReadApart(int)}), on the same terms as
	 * {@link #isArgumentWritten(int)}.</p>
	 */
	@Override
	protected boolean isArgumentReadApart(int index) {
		return instructions == null || instructions.isArgumentReadApart(index);
	}

	/**
	 * Returns the execution key uniquely identifying this operation's kernel.
	 *
	 * <p>The execution key type depends on whether signature-based caching is enabled:</p>
	 * <ul>
	 *   <li><b>{@link ScopeSignatureExecutionKey}:</b> When signature is available,
	 *       enables cross-operation kernel sharing</li>
	 *   <li><b>{@link DefaultExecutionKey}:</b> Based on function name and argument count,
	 *       unique to this operation instance</li>
	 * </ul>
	 *
	 * @return The execution key
	 */
	@Override
	public ExecutionKey getExecutionKey() {
		String signature = getMetadata().getSignature();

		if (ScopeSettings.enableInstructionSetReuse && signature != null) {
			return new ScopeSignatureExecutionKey(signature);
		} else {
			return new DefaultExecutionKey(getFunctionName(), getArgsCount());
		}
	}

	/**
	 * Returns the index of the output argument in the argument list.
	 *
	 * <p>Delegates to the instruction set manager to determine which argument
	 * contains the operation's output based on the execution key.</p>
	 *
	 * @return The index of the output argument
	 */
	@Override
	protected int getOutputArgumentIndex() {
		return getInstructionSetManager().getOutputArgumentIndex(getExecutionKey());
	}

	/**
	 * Prepares the scope for compilation by registering inputs.
	 *
	 * <p>Delegates to the {@link ComputationScopeCompiler} to prepare the scope's
	 * input variables.</p>
	 *
	 * <p>The kernel structure context belongs to the instruction set manager — the
	 * owner of the compiled instructions and of the kernel structure resources their
	 * generated code references. Its resources are materialized here, at the start
	 * of compilation, through the argument provider of this compilation pass, and add
	 * no more kernel arguments than the {@link #getArgumentAllowance() allowance} left
	 * under the compute context's argument limit.</p>
	 *
	 * @param manager The scope input manager
	 */
	@Override
	protected void prepareScope(ArgumentProvider manager) {
		CompiledKernelStructureContext context =
				getInstructionSetManager().getKernelStructureContext(getComputation());
		context.prepareResources(manager, getArgumentAllowance());
		getCompiler().prepareScope(manager, context);
	}

	/**
	 * Prepares the scope for compilation with kernel structure context.
	 *
	 * <p>Delegates to both the superclass and the {@link ComputationScopeCompiler}
	 * to prepare the scope with kernel structure information (memory layout, alignment, etc.).</p>
	 *
	 * @param manager The scope input manager
	 * @param context The kernel structure context
	 */
	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		super.prepareScope(manager, context);
		getCompiler().prepareScope(manager, context);
	}

	/**
	 * Resets argument mappings to allow recompilation.
	 *
	 * <p>Clears argument state in both the operation and the compiler, allowing
	 * fresh argument preparation for a new compilation pass. The compiler is
	 * left alone when it does not exist, rather than being created just to be
	 * reset.</p>
	 */
	@Override
	public void resetArguments() {
		super.resetArguments();
		if (compiler != null) compiler.resetArguments();
	}

	/**
	 * Loads the compiled kernel and prepares it for execution.
	 *
	 * <p>If using shared instructions via signature-based caching and the computation
	 * is a {@link Process}, sets up argument substitutions to map this operation's
	 * arguments to the shared kernel's parameters. Otherwise, compiles the operation
	 * from scratch.</p>
	 *
	 * <p>This method enables efficient instruction set reuse while allowing each
	 * operation instance to maintain its own argument bindings.</p>
	 *
	 * <p>The evaluables of the operation's arguments are then resolved, compiling the kernels
	 * of those that are computations ({@link ProcessDetailsFactory#prepareEvaluables()}), so
	 * an operation that was loaded does no compilation when it first runs.</p>
	 *
	 * @return The loaded execution operator
	 */
	@Override
	public Execution load() {
		Execution operator = super.load();

		if (getArguments() == null) {
			if (getComputation() instanceof Process<?,?>) {
				// If the Computation is a Process, the structure of the Process
				// tree can be used to substitute arguments from this Computation
				// for those in the shared Execution
				ScopeInstructionsManager manager = (ScopeInstructionsManager) getInstructionSetManager();
				if (bindingListener != null) {
					bindingListener.reused(getMetadata(), signature(), manager.getScopeArguments().size());
				}

				setupArguments(manager.getScopeInputs(), manager.getScopeArguments());

				ProcessArgumentMap map = new ProcessArgumentMap(manager.getArgumentMap());
				map.putSubstitutions((Process<?,?>) getComputation());
				map.verifySubstitutions(getFunctionName());
				setEvaluator(map);

				rebindAggregateForReuse(manager, map);
			} else {
				warn("Unable to reuse instructions for " + getFunctionName() +
						" because " + getComputation() + " is not a Process");
				compile();
			}
		}

		// Loading is what get() does to compile an operation, so the evaluables of its
		// arguments, and their kernels, are prepared here rather than by the first run
		getDetailsFactory().prepareEvaluables();
		return operator;
	}

	/**
	 * Rebinds argument aggregation for a reused instruction set so that this operation reads its
	 * own inputs rather than those of the operation that originally compiled the scope.
	 *
	 * <p>A scope compiled with argument aggregation folds small inputs into a single aggregate
	 * buffer that the kernel reads at fixed offsets. The standard reuse substitution cannot rebind
	 * that buffer because it is synthesized and has no {@link Process} tree position, so a reused
	 * operation would otherwise read the originally compiled operation's stale buffer. This method
	 * replays the fold over this operation's own computation to obtain an equivalently laid-out
	 * per-operation copy plan and aggregate buffer, installs it as this operation's
	 * {@link #argumentMap} (so {@link AcceleratedOperation#apply} performs the copy-in/out), and
	 * binds the shared scope's aggregate argument to the per-operation buffer. The per-operation
	 * copy-back and copy-in are limited to the slices the shared kernel was found to write and read
	 * when it was compiled (its {@link AggregateLayout}), which are the same replacements here
	 * because the positions are the same.</p>
	 *
	 * <p>The generated source addresses each folded argument at a fixed position within the single
	 * aggregate parameter, so the sequence of replacement positions is part of the compiled
	 * kernel's identity: two computations whose folds produce different position sequences are two
	 * different kernels, whatever their signatures claim. Per-argument element counts are not part
	 * of that identity — they are marshaled with every dispatch, which is what lets a deliberately
	 * size-generic kernel (such as a single-statement assignment dispatched over its count) serve
	 * computations of different sizes through one signature. The positions obtained by replaying
	 * the fold over this operation's inputs are therefore compared against the positions recorded
	 * when the shared scope was compiled, and any difference — including a replay that folds
	 * nothing while the compiled kernel reads an aggregate — is an instruction cache collision and
	 * throws {@link InstructionCacheCollisionException}. A collision must never be absorbed by
	 * recompiling quietly or otherwise routing around the cache, because that hides the fact that
	 * the cache matched two distinct kernels to one signature. Verification is unconditional: when aggregation is
	 * disabled, or when neither party folds anything, it confirms that both position sequences
	 * are empty.</p>
	 *
	 * <p>The fold is replayed only when this operation's argument map
	 * {@link MemoryDataArgumentMap#isAggregationEnabled() performs aggregation}. A map without
	 * aggregation describes no positions whatever scope is prepared against it, so the
	 * verification is then that the compiled kernel reads no aggregate either. Preparing a scope
	 * walks the whole computation and repeats analysis that only compilation needs, so a kernel
	 * within its context's argument limit, which never aggregates, is reused by every new
	 * operation without its computation ever being prepared. Nothing the reused kernel reads
	 * depends on that preparation: every argument with a process tree position is bound to the
	 * reusing computation's own producer by substitution, and an argument without one is bound
	 * to the producer the shared scope was compiled with. A replay against a map without
	 * aggregation changed neither binding; it only left argument variables on the computation,
	 * which only compilation reads.</p>
	 *
	 * @param manager The shared instruction set manager whose scope is being reused
	 * @param map     The per-operation argument map for this reused operation
	 * @throws InstructionCacheCollisionException if the replayed aggregate positions differ from the
	 *         positions the shared scope was compiled against
	 * @throws HardwareException if the reference positions were never recorded
	 */
	private void rebindAggregateForReuse(ScopeInstructionsManager<?> manager, ProcessArgumentMap map) {
		ArrayVariable<?> sharedAggregate = null;
		for (Argument<?> arg : manager.getScopeArguments()) {
			if (arg.getVariable() instanceof ArrayVariable<?> variable
					&& MemoryDataArgumentMap.isAggregateArgument(variable)) {
				if (sharedAggregate != null) {
					throw new HardwareException("Multiple aggregate arguments in the shared scope for " +
							getFunctionName() + "; a compiled scope can fold arguments into at most one aggregate");
				}

				sharedAggregate = variable;
			}
		}

		AggregateLayout compiled = manager.getAggregateLayout();
		if (compiled == null) {
			throw new HardwareException("No aggregate positions were recorded when the shared scope for " +
					getFunctionName() + " was compiled; reuse cannot be verified against it");
		}

		MemoryDataArgumentMap perOperation = createArgumentMap();
		if (perOperation.isAggregationEnabled()) {
			getCompiler().prepareScope(perOperation,
					manager.getKernelStructureContext(getComputation()));
		}

		if (!perOperation.reproduces(compiled)) {
			throw new InstructionCacheCollisionException(InstructionCacheCollisionException.Kind.AGGREGATE_LAYOUT,
					"Instruction cache collision reusing " + getFunctionName() +
					": the compiled kernel was built against aggregate positions " + compiled.getPositions() +
					" but this computation produces " + perOperation.describeAggregate() +
					"; the signature matched two distinct kernels (compiled from " +
					Describable.describe(manager.getProcess()) + "; reused by " +
					Describable.describe(getComputation()) + ")");
		}

		if (sharedAggregate == null) {
			return;
		}

		perOperation.limitCopiesTo(compiled);
		this.argumentMap = perOperation;

		// Bind the shared scope's aggregate argument to this operation's buffer so the reused
		// kernel reads the data this operation copies in.
		map.putDirect(sharedAggregate, perOperation.getAggregateSupplier());
	}

	/**
	 * Returns the compiled scope for this operation.
	 *
	 * <p>If the scope has not been compiled yet, triggers compilation
	 * before returning. This ensures the scope is always available.</p>
	 *
	 * @return The compiled scope
	 */
	protected Scope<T> getScope() {
		if (getCompiler().getScope() == null) {
			compile();
		}

		return getCompiler().getScope();
	}

	/**
	 * Compiles the wrapped {@link Computation} into a hardware-executable {@link Scope}.
	 *
	 * <p>Compilation process:</p>
	 * <ol>
	 *   <li>Creates an {@link ExpressionCache} for optimizing repeated sub-expressions</li>
	 *   <li>Prepares the scope by registering inputs</li>
	 *   <li>Delegates to {@link ComputationScopeCompiler#compile()} to translate the computation</li>
	 *   <li>Performs post-compilation setup via {@link #postCompile()}</li>
	 * </ol>
	 *
	 * <p>This method is synchronized to prevent concurrent compilation of the same operation.</p>
	 *
	 * <p>The instruction set manager must already exist when this is called: it owns the
	 * compiled instructions and the kernel structure resources their generated code
	 * references, so compiling without one would produce results with no owner. The
	 * normal execution path establishes it ({@link #load()} obtains the operator through
	 * the manager); a caller compiling eagerly must obtain
	 * {@link #getInstructionSetManager()} first.</p>
	 *
	 * @return The compiled scope
	 * @throws HardwareException if no instruction set manager has been established
	 */
	public synchronized Scope<T> compile() {
		if (instructions == null) {
			throw new HardwareException("compile() invoked for " + getFunctionName() +
					" before an instruction set manager was established; the manager owns" +
					" the compiled instructions and their kernel structure resources, so" +
					" it must exist before compilation begins");
		}

		if (getCompiler().getScope() == null) {
			if (argumentMap != null) {
				// The Scope creation was either previously unsuccessful,
				// or later destroyed and the argumentMap should have
				// been destroyed as well
				// TODO  a temporary solution is to destroy the argumentMap now instead
				warn("Operation was not destroyed proactively");
				argumentMap.destroy();
				argumentMap = null;
			}

			new ExpressionCache().use(getMetadata(), () -> {
				prepareScope();
				getCompiler().compile();
				postCompile();
			});
		}

		return getCompiler().getScope();
	}

	/**
	 * Resets the instruction set manager.
	 *
	 * <p>Clears cached instructions, resets all argument state, and destroys
	 * the compiler, allowing the operation to be recompiled. Called when the
	 * shared instruction set is destroyed.</p>
	 *
	 * <p>Resetting the arguments here is essential: they were derived from the
	 * destroyed manager's compiled {@link Scope}, and a replacement manager may
	 * compile a scope with a different argument or aggregate layout — retaining
	 * them would let {@link #load()} skip rebinding and execute the new kernel
	 * through the old bindings, which silently reads and writes the wrong
	 * memory.</p>
	 */
	protected void resetInstructions() {
		instructions = null;
		sharedInstructions = false;

		resetArguments();

		if (compiler != null) {
			compiler.destroy();
			compiler = null;
		}
	}

	/**
	 * Performs post-compilation setup after the scope is compiled.
	 *
	 * <p>Sets up argument mappings from the compiled scope and delegates to
	 * {@link ComputationScopeCompiler#postCompile()} for additional compiler-specific
	 * post-processing.</p>
	 *
	 * <p>Records the aggregate positions this kernel was compiled against on the
	 * instruction set manager, so every operation reusing these instructions can be
	 * verified against them. Alongside them it records which of the aggregated slices the
	 * compiled scope may write and which it may read, read off the scope itself, and limits this
	 * operation's copy-back and copy-in to them (see {@link MemoryDataArgumentMap#getWrittenSlices}
	 * and {@link MemoryDataArgumentMap#getReadSlices}).</p>
	 *
	 * <p>The compilation is then reported to the {@link #bindingListener}, if there is one.</p>
	 *
	 * <p>The compiled scope is first {@link #verifyArgumentLimit(int) verified} against the
	 * compute context's argument limit. A scope that fails the check is discarded together with
	 * the arguments prepared for it before the failure propagates, so the operation is left
	 * uncompiled: a later {@link #compile()} compiles and verifies again rather than returning the
	 * rejected scope as though it had compiled.</p>
	 *
	 * <p>This method is synchronized to ensure thread-safe argument setup.</p>
	 *
	 * @throws HardwareException if the compiled scope declares more arguments than the limit
	 */
	public synchronized void postCompile() {
		try {
			verifyArgumentLimit(getCompiler().getScope().getArguments().size());
		} catch (HardwareException e) {
			resetArguments();
			getCompiler().destroy();
			throw e;
		}

		setupArguments(getCompiler().getScope());
		getCompiler().postCompile();

		if (instructions != null && argumentMap != null) {
			getInstructionSetManager().setAggregateLayout(
					argumentMap.limitCopiesTo(getCompiler().getScope()));
		}

		if (bindingListener != null) {
			bindingListener.compiled(getMetadata(), sharedInstructions ? signature() : null,
					getCompiler().getScope().getArguments().size(),
					argumentMap == null ? 0 : argumentMap.getFoldedArgumentCount(),
					argumentMap == null ? 0 : argumentMap.getAggregateLength());
		}
	}

	/**
	 * Sets up argument mappings from the given scope.
	 *
	 * @param scope The scope containing inputs and arguments
	 */
	protected void setupArguments(Scope<?> scope) {
		setupArguments(scope.getInputs(), scope.getArguments());
	}

	/**
	 * Sets up argument mappings from the given inputs and arguments lists.
	 *
	 * @param inputs The list of input suppliers
	 * @param arguments The list of arguments
	 */
	protected void setupArguments(List<Supplier<Evaluable<? extends MemoryData>>> inputs,
								  List<Argument<? extends MemoryData>> arguments) {
		setInputs(inputs);
		setArguments(arguments);
	}

	/**
	 * Creates process details for kernel execution.
	 *
	 * <p>Validates that the computed kernel size is acceptable for the
	 * compiler before returning the process details.</p>
	 *
	 * @param output The output memory bank
	 * @param args The input arguments
	 * @return The process details for execution
	 * @throws UnsupportedOperationException if the kernel size is invalid
	 */
	@Override
	protected AcceleratedProcessDetails getProcessDetails(MemoryBank output, Object[] args) {
		AcceleratedProcessDetails process = super.getProcessDetails(output, args);

		if (!getInstructionSetManager().getKernelStructureContext(getComputation())
				.isValidKernelSize(process.getKernelSize())) {
			throw new UnsupportedOperationException();
		}

		return process;
	}

	/**
	 * Returns the output variable from the wrapped computation.
	 *
	 * <p>The output variable identifies which argument contains the result after
	 * kernel execution. Used by evaluables to extract results.</p>
	 *
	 * @return The output variable
	 */
	public ArrayVariable<?> getOutputVariable() {
		return getComputation().getOutputVariable();
	}

	/**
	 * Returns the signature for instruction set caching.
	 *
	 * <p>The signature uniquely identifies the computation structure, enabling
	 * kernel sharing across operations with identical signatures. Delegates to
	 * {@link ComputationScopeCompiler#signature()}.</p>
	 *
	 * @return The signature string, or null if no signature is available
	 */
	@Override
	public String signature() { return getCompiler().signature(); }

	/**
	 * Waits for the given semaphore to complete.
	 *
	 * <p>Prevents deadlock by checking if called from the executor thread,
	 * which would block the compute context.</p>
	 *
	 * @param semaphore The semaphore to wait on
	 * @throws IllegalStateException if called from the compute context executor thread
	 */
	@Override
	protected void waitFor(Semaphore semaphore) {
		if (getComputeContext().isExecutorThread()) {
			throw new IllegalStateException("Attempting to block the ComputeContext executor");
		}

		super.waitFor(semaphore);
	}

	/**
	 * Returns a human-readable description of this operation.
	 *
	 * <p>If the wrapped computation implements {@link Describable}, delegates to
	 * its {@link Describable#describe()} method. Otherwise, returns the default
	 * description from {@link AcceleratedOperation#describe()}.</p>
	 *
	 * @return A description of this operation
	 */
	@Override
	public String describe() {
		if (getComputation() instanceof Describable) {
			return ((Describable) getComputation()).describe();
		} else {
			return super.describe();
		}
	}

	/**
	 * Destroys this operation and releases all associated resources.
	 *
	 * <p>Cleanup process:</p>
	 * <ol>
	 *   <li>Destroys superclass resources ({@link AcceleratedOperation#destroy()})</li>
	 *   <li>Clears input references</li>
	 *   <li>Destroys the wrapped computation if it's {@link Destroyable}</li>
	 *   <li>Destroys the privately created instruction set manager, when there is one —
	 *       along with the compiled products it owns; a shared manager belongs to the
	 *       {@link DefaultComputer} and is left alone</li>
	 *   <li>Destroys the {@link ComputationScopeCompiler} (its products are owned by
	 *       the instruction set manager and are not affected)</li>
	 * </ol>
	 *
	 * <p>After calling this method, the operation should not be used again.</p>
	 */
	@Override
	public void destroy() {
		super.destroy();

		setInputs((List) null);

		if (getComputation() instanceof Destroyable) {
			((Destroyable) getComputation()).destroy();
		}

		if (!sharedInstructions && instructions != null) {
			instructions.destroy();
			instructions = null;
		}

		if (compiler != null) {
			compiler.destroy();
			compiler = null;
		}
	}
}
