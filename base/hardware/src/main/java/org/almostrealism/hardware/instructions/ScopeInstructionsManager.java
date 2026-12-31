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

package org.almostrealism.hardware.instructions;

import io.almostrealism.code.Computation;
import io.almostrealism.code.ComputeContext;
import io.almostrealism.code.Execution;
import io.almostrealism.code.InstructionSet;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.scope.Argument;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Scope;
import org.almostrealism.hardware.CompilationInterruptedException;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareOperator;
import org.almostrealism.hardware.arguments.ProcessArgumentMap;
import org.almostrealism.hardware.kernel.CompiledKernelStructureContext;
import org.almostrealism.hardware.mem.AggregateLayout;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Standard {@link InstructionSetManager} implementation that compiles {@link Scope} to {@link InstructionSet} and caches compiled operators.
 *
 * <p>{@link ScopeInstructionsManager} manages the full lifecycle of operation compilation and execution:</p>
 * <ol>
 *   <li><strong>Lazy compilation:</strong> Compile {@link Scope} on first {@code getOperator()} call</li>
 *   <li><strong>Instruction caching:</strong> Store compiled {@link InstructionSet} for reuse</li>
 *   <li><strong>Argument mapping:</strong> Track {@link ProcessArgumentMap} for Process trees</li>
 *   <li><strong>Output tracking:</strong> Maintain output argument indices and offsets per key</li>
 *   <li><strong>Destroy listeners:</strong> Notify dependents when resources are released</li>
 * </ol>
 *
 * <h2>Compilation Lifecycle</h2>
 *
 * <p>The manager uses a {@code Supplier<Scope<?>>} for lazy compilation:</p>
 *
 * <pre>{@code
 * // Create compiler
 * ComputationScopeCompiler<Matrix> compiler = new ComputationScopeCompiler<>(computation);
 *
 * // Create manager with scope supplier (NOT YET COMPILED!)
 * ScopeInstructionsManager<ScopeSignatureExecutionKey> manager =
 *     new ScopeInstructionsManager<>(
 *         computeContext,
 *         () -> compiler.compile(),  // Lazy compilation
 *         null
 *     );
 *
 * // First call triggers compilation
 * Execution op = manager.getOperator(key);  // Compiles here
 *
 * // Subsequent calls reuse cached instructions
 * Execution op2 = manager.getOperator(key);  // No compilation, uses cache
 * }</pre>
 *
 * <h2>Thread Safety</h2>
 *
 * <p>The {@code getOperator()} method is {@code synchronized} to ensure only one compilation occurs,
 * even under concurrent access:</p>
 *
 * <pre>{@code
 * @Override
 * public synchronized Execution getOperator(K key) {
 *     if (operators == null || operators.isDestroyed()) {
 *         // An interrupted thread never starts a compilation
 *         CompilationInterruptedException.throwIfInterrupted(name);
 *         operators = getComputeContext().deliver(getScope());  // Compile once
 *     }
 *     return operators.get(scopeName, arguments.size());
 * }
 * }</pre>
 *
 * <h2>Output Argument Tracking</h2>
 *
 * <p>As a {@link ComputableInstructionSetManager}, tracks output locations for each operation:</p>
 *
 * <pre>{@code
 * ScopeInstructionsManager<K> manager = ...;
 *
 * // Set output location for this operation
 * manager.setOutputArgumentIndex(key, 2);   // Output is 3rd argument
 * manager.setOutputOffset(key, 1024);       // Offset 1024 bytes into buffer
 *
 * // Retrieve output location
 * int argIndex = manager.getOutputArgumentIndex(key);  // Returns 2
 * int offset = manager.getOutputOffset(key);           // Returns 1024
 * }</pre>
 *
 * <h2>Process Argument Mapping</h2>
 *
 * <p>When used with {@link Process} trees, populates a {@link ProcessArgumentMap} for argument routing:</p>
 *
 * <pre>{@code
 * ScopeInstructionsManager<K> manager = ...;
 * manager.setProcess(process);  // Associate with Process
 *
 * // After getScope() is called, argument map is populated
 * ProcessArgumentMap argMap = manager.getArgumentMap();
 * }</pre>
 *
 * <h2>Access Listeners</h2>
 *
 * <p>Supports notification when operations are accessed, useful for profiling or resource tracking:</p>
 *
 * <pre>{@code
 * ScopeInstructionsManager<K> manager = new ScopeInstructionsManager<>(
 *     computeContext,
 *     scopeSupplier,
 *     mgr -> System.out.println("Operation accessed: " + mgr.getScopeArguments())
 * );
 * }</pre>
 *
 * <h2>Destroy Listeners</h2>
 *
 * <p>Register callbacks to be notified when the manager is destroyed:</p>
 *
 * <pre>{@code
 * manager.addDestroyListener(() -> {
 *     System.out.println("Manager destroyed, cleaning up...");
 *     // Release dependent resources
 * });
 * }</pre>
 *
 * <h2>Resource Management</h2>
 *
 * <p>When destroyed, releases all resources and notifies listeners:</p>
 *
 * <pre>{@code
 * manager.destroy();
 * // - Destroys InstructionSet (releases native code)
 * // - Executes all destroy listeners
 * // - Clears cached operators
 * }</pre>
 *
 * TODO(review): this example omits that destroy() also destroys the manager-owned
 * CompiledKernelStructureContext (see the destroy() method below) — update to match.
 *
 * @param <K> The {@link ExecutionKey} type used for operation lookup
 * @see InstructionSetManager
 * @see ComputableInstructionSetManager
 * @see ComputationScopeCompiler
 * @see ProcessArgumentMap
 */
public class ScopeInstructionsManager<K extends ExecutionKey>
		extends AbstractInstructionSetManager<K>
		implements ComputableInstructionSetManager<K>, ConsoleFeatures {

	/** Supplier that lazily provides the scope for compilation. */
	private Supplier<Scope<?>> scope;

	/** Optional listener invoked when an operator is accessed. */
	private Consumer<ScopeInstructionsManager<K>> accessListener;

	/** List of callbacks to invoke when this manager is destroyed. */
	private List<Runnable> destroyListeners;

	/**
	 * Dedicated monitor guarding the dispatch-retention lifecycle &mdash; {@link #retainForDispatch()},
	 * {@link #releaseAfterDispatch()}, {@link #destroy()} and the {@link #performDestroy()} they run.
	 *
	 * <p>It is deliberately <em>not</em> the instance monitor that {@link #getOperator(ExecutionKey)}
	 * (and {@link #getInstructionSet()}/{@link #getKernelStructureContext(Computation)}) hold. That
	 * method holds {@code this} while its access listener inserts into the shared instruction cache,
	 * and a capacity-pressure insertion evicts another manager and calls its {@link #destroy()} from
	 * within the cache monitor. Synchronizing {@code destroy()} on {@code this} would therefore order
	 * [manager monitor &rarr; cache monitor] against [cache monitor &rarr; manager monitor] and two
	 * threads evicting each other's managers would deadlock. This monitor is a leaf &mdash; nothing it
	 * guards acquires the cache monitor, the instance monitor, or an operation monitor (the destroy
	 * listeners reset operation-local state without locking) &mdash; so the retain/destroy coordination
	 * stays atomic without joining that cycle.</p>
	 */
	private final Object dispatchLock = new Object();

	/**
	 * The number of dispatches currently using this manager's compiled instructions (see
	 * {@link #retainForDispatch()}). While it is positive a {@link #destroy()} is deferred so a
	 * running dispatch never has its instructions released out from under it. Guarded by
	 * {@link #dispatchLock}.
	 */
	private int dispatchesInFlight;

	/**
	 * Whether a {@link #destroy()} has been requested (see {@link #releaseAfterDispatch()}). Set
	 * as soon as a destroy arrives, whether it runs immediately or is deferred because dispatches
	 * are in flight, so a concurrent access never restores this manager to the instruction cache
	 * once its destruction has begun. Guarded by {@link #dispatchLock}.
	 */
	private boolean destroyRequested;

	/**
	 * Whether {@link #performDestroy()} has completed. Once set this manager is spent — its
	 * compiled instructions are released and every operation bound to it has been reset — so it
	 * must never restore itself to the instruction cache. Guarded by {@link #dispatchLock}.
	 */
	private boolean destroyed;

	/** The Process associated with this manager for argument mapping. */
	private Process<?, ?> process;

	/** The name of the compiled scope. */
	private String scopeName;

	/** The input suppliers from the compiled scope. */
	private List<Supplier<Evaluable<?>>> inputs;

	/** The arguments from the compiled scope. */
	private List<Argument<?>> arguments;

	/** Map for routing arguments from Process tree to scope arguments. */
	private ProcessArgumentMap argumentMap;

	/**
	 * The layout of the compiled kernel's aggregate argument, as recorded by the operation that
	 * compiled the scope (see {@link MemoryDataArgumentMap#limitCopiesTo(Scope)}). The generated
	 * source bakes its positions in, so any operation reusing this manager's instructions must
	 * reproduce them exactly; a difference means the signature matched two distinct kernels
	 * (an instruction cache collision) and is grounds for failing the reuse with an exception.
	 */
	private AggregateLayout aggregateLayout;

	/**
	 * The positions of the {@link #arguments} that the compiled scope may write (see
	 * {@link Scope#getWrittenArguments()}), read off the scope along with its arguments when it is
	 * retrieved for compilation, or null before then.
	 */
	private BitSet writtenArguments;

	/**
	 * The positions of the {@link #arguments} that the compiled scope may read apart from its output
	 * (see {@link Scope#getArgumentsReadApart(io.almostrealism.scope.ArrayVariable)}), recorded by
	 * the operation that compiles the scope, or null when none has been recorded.
	 */
	private BitSet argumentsReadApart;

	/**
	 * The structure context of this manager's compiled instructions, owning the kernel
	 * structure resources the compiled code references. Created on first request and
	 * destroyed with the instructions.
	 */
	private CompiledKernelStructureContext kernelStructureContext;

	/** Map of execution keys to their output argument indices. */
	private Map<K, Integer> outputArgIndices;

	/** Map of execution keys to their output offsets. */
	private Map<K, Integer> outputOffsets;

	/** The compiled instruction set containing operators. */
	private InstructionSet operators;

	/**
	 * Creates a new scope instructions manager.
	 *
	 * @param computeContext the compute context for compilation
	 * @param scope          supplier providing the scope to compile (lazily invoked)
	 * @param accessListener optional listener invoked when operators are accessed, or null
	 */
	public ScopeInstructionsManager(ComputeContext<?> computeContext,
									Supplier<Scope<?>> scope,
									Consumer<ScopeInstructionsManager<K>> accessListener) {
		super(computeContext);
		this.scope = scope;
		this.accessListener = accessListener;
		this.destroyListeners = new ArrayList<>();
		this.outputArgIndices = new HashMap<>();
		this.outputOffsets = new HashMap<>();
	}

	/**
	 * Returns the Process associated with this manager.
	 *
	 * @return the associated Process
	 */
	public Process<?, ?> getProcess() { return process; }

	/**
	 * Associates a Process with this manager for argument mapping.
	 *
	 * @param process the Process to associate
	 */
	public void setProcess(Process<?, ?> process) { this.process = process; }

	/**
	 * Populates the argument map by mapping the inputs of the {@link #getProcess() associated
	 * Process} to scope arguments.
	 */
	private void populateArgumentMap() {
		this.argumentMap = new ProcessArgumentMap(process,
				arguments.stream().map(Argument::getVariable)
						.map(arg -> arg instanceof ArrayVariable<?> ? (ArrayVariable<?>) arg : null)
						.filter(Objects::nonNull)
						.collect(Collectors.toList()));
	}

	/**
	 * Returns the argument map for this manager.
	 *
	 * @return the argument map
	 */
	public ProcessArgumentMap getArgumentMap() { return argumentMap; }

	/** {@inheritDoc} */
	@Override
	public void setAggregateLayout(AggregateLayout layout) { this.aggregateLayout = layout; }

	/** {@inheritDoc} */
	@Override
	public AggregateLayout getAggregateLayout() { return aggregateLayout; }

	/** {@inheritDoc} */
	@Override
	public boolean isArgumentWritten(int index) {
		BitSet written = writtenArguments;
		return written == null || written.get(index);
	}

	/** {@inheritDoc} */
	@Override
	public boolean isArgumentReadApart(int index) {
		BitSet apart = argumentsReadApart;
		return apart == null || apart.get(index);
	}

	/**
	 * Records which arguments the compiled scope may read apart from its output (see
	 * {@link #isArgumentReadApart(int)}).
	 *
	 * @param argumentsReadApart the positions of those arguments
	 */
	public void setArgumentsReadApart(BitSet argumentsReadApart) {
		this.argumentsReadApart = argumentsReadApart;
	}

	/** {@inheritDoc} */
	@Override
	public synchronized CompiledKernelStructureContext getKernelStructureContext(Computation<?> computation) {
		if (kernelStructureContext == null) {
			kernelStructureContext = new CompiledKernelStructureContext(computation,
					getComputeContext().getLaneCount());
		}

		return kernelStructureContext;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public int getOutputArgumentIndex(K key) {
		Integer argIndex = outputArgIndices.get(key);
		if (argIndex == null) {
			return -1;
		}

		return argIndex;
	}

	/**
	 * Sets the output argument index for the specified key.
	 *
	 * @param key            the execution key
	 * @param outputArgIndex the index of the output argument
	 */
	public void setOutputArgumentIndex(K key, int outputArgIndex) {
		this.outputArgIndices.put(key, outputArgIndex);
	}

	/** {@inheritDoc} */
	@Override
	public int getOutputOffset(K key) {
		return outputOffsets.get(key);
	}

	/**
	 * Sets the output offset for the specified key.
	 *
	 * @param key          the execution key
	 * @param outputOffset the output offset in bytes
	 */
	public void setOutputOffset(K key, int outputOffset) {
		this.outputOffsets.put(key, outputOffset);
	}

	/**
	 * Returns the scope inputs.
	 *
	 * @return the list of scope inputs
	 */
	public List<Supplier<Evaluable<?>>> getScopeInputs() { return inputs; }

	/**
	 * Returns the scope arguments.
	 *
	 * @return the list of scope arguments
	 */
	public List<Argument<?>> getScopeArguments() { return arguments; }

	/**
	 * Adds a listener to be notified when this manager is destroyed.
	 *
	 * <p>Used by operations bound to shared instructions to reset themselves when
	 * the instructions are released, so they recompile rather than execute through
	 * bindings derived from a destroyed scope.</p>
	 *
	 * @param listener the destroy listener
	 */
	public void addDestroyListener(Runnable listener) {
		destroyListeners.add(listener);
	}

	/**
	 * Retrieves and initializes the scope for compilation.
	 *
	 * <p>This method invokes the scope supplier and caches metadata including
	 * the scope name, inputs, arguments, and which of the arguments the scope
	 * may write (see {@link #isArgumentWritten(int)}). If a Process is associated
	 * with this manager, the argument map is also populated.</p>
	 *
	 * @return the scope to compile
	 */
	protected Scope<?> getScope() {
		if (scopeName != null) {
			warn("Repeated attempt to retrieve Scope");
		}

		Scope<?> s = scope.get();
		scopeName = s.getName();
		inputs = s.getInputs();
		arguments = s.getArguments();
		writtenArguments = s.getWrittenArguments();

		if (process != null) {
			populateArgumentMap();
		}

		return s;
	}

	/**
	 * Compiles the scope if no usable instruction set is cached.
	 *
	 * <p>An interrupted thread does not start a compilation: when one is needed and the
	 * calling thread's interrupt status is set, a {@link CompilationInterruptedException}
	 * is thrown before {@link #getScope()} is called or anything is delivered to the
	 * {@link ComputeContext}, and the interrupt status is left set. Nothing is cached
	 * for the cancelled attempt, so a later call on an uninterrupted thread compiles
	 * normally. When a compiled instruction set is already cached, no check is made and
	 * the cached instructions are reused exactly as they would be otherwise.</p>
	 *
	 * @throws CompilationInterruptedException if a compilation is needed and the calling
	 *                                         thread is interrupted
	 */
	private void compileIfNecessary() {
		if (operators == null || operators.isDestroyed()) {
			CompilationInterruptedException.throwIfInterrupted(
					scopeName == null ? "a scope" : scopeName);
			operators = getComputeContext().deliver(getScope());
			HardwareOperator.recordCompilation(!getComputeContext().isCPU());
		}
	}

	/**
	 * Returns the compiled instruction set, compiling if necessary.
	 *
	 * <p>This method is synchronized to ensure only one compilation occurs
	 * even under concurrent access. A compilation is never started on an
	 * interrupted thread (see {@link #compileIfNecessary()}).</p>
	 *
	 * @return the compiled instruction set
	 * @throws CompilationInterruptedException if a compilation is needed and the calling
	 *                                         thread is interrupted
	 */
	protected synchronized InstructionSet getInstructionSet() {
		compileIfNecessary();
		return operators;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Compiles the scope on first call and caches the result. Subsequent calls
	 * return the cached operator. Notifies the access listener if one is registered.
	 * A compilation is never started on an interrupted thread: if one is needed and
	 * the calling thread's interrupt status is set, a
	 * {@link CompilationInterruptedException} is thrown with the status left set (see
	 * {@link #compileIfNecessary()}). Reusing an already compiled operator is not
	 * affected.</p>
	 *
	 * @throws CompilationInterruptedException if a compilation is needed and the calling
	 *                                         thread is interrupted
	 */
	@Override
	public synchronized Execution getOperator(K key) {
		try {
			compileIfNecessary();
			return operators.get(scopeName, arguments.size());
		} finally {
			if (accessListener != null && !isDestroyRequestedOrDone()) {
				accessListener.accept(this);
			}
		}
	}

	/**
	 * Whether a {@link #destroy()} has been requested or has already run.
	 *
	 * <p>A manager in either state must not restore itself to the instruction cache through its
	 * {@link #accessListener}: it is about to have (or has already had) its compiled instructions
	 * released and the operations bound to it reset, so a later lookup that obtained it would
	 * recompile through an operation whose instruction set manager has been cleared. The destroy
	 * that removes the manager from the cache may be deferred while a dispatch is retained (see
	 * {@link #destroy()}), and during that window a concurrent access would otherwise re-insert the
	 * manager and leave it resident after the deferred destroy completes.</p>
	 *
	 * @return {@code true} if destruction has been requested or completed
	 */
	private boolean isDestroyRequestedOrDone() {
		synchronized (dispatchLock) {
			return destroyRequested || destroyed;
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Marks a dispatch as reading this manager's compiled instructions. A {@link #destroy()}
	 * that arrives while any dispatch is retained is deferred until the last completes, so an
	 * eviction firing mid-dispatch never releases the native instruction set or the kernel
	 * structure resources the running kernel reads.</p>
	 */
	@Override
	public void retainForDispatch() {
		synchronized (dispatchLock) {
			dispatchesInFlight++;
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Releases a dispatch's hold on this manager's compiled instructions, performing a
	 * {@link #destroy()} that was deferred while dispatches were in flight once the last completes.</p>
	 */
	@Override
	public void releaseAfterDispatch() {
		synchronized (dispatchLock) {
			if (--dispatchesInFlight == 0 && destroyRequested) {
				destroyRequested = false;
				performDestroy();
			}
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Destroys the compiled instruction set and notifies all destroy listeners, unless a dispatch
	 * is currently using the instructions ({@link #retainForDispatch()}), in which case the destroy
	 * is deferred until the last such dispatch completes (see {@link #releaseAfterDispatch()}).</p>
	 */
	@Override
	public void destroy() {
		synchronized (dispatchLock) {
			destroyRequested = true;

			if (dispatchesInFlight > 0) {
				return;
			}

			performDestroy();
		}
	}

	/**
	 * Releases the compiled instruction set and the kernel structure resources, then notifies every
	 * destroy listener. Called immediately by {@link #destroy()} when no dispatch is in flight, or
	 * deferred to the last {@link #releaseAfterDispatch()} when one is. Idempotent: once it has run,
	 * the manager is marked {@link #destroyed} and a repeat call returns without releasing or
	 * notifying again.
	 */
	private void performDestroy() {
		if (destroyed) return;
		destroyed = true;

		if (operators != null) {
			operators.destroy();
			operators = null;
		}

		if (kernelStructureContext != null) {
			kernelStructureContext.destroy();
			kernelStructureContext = null;
		}

		destroyListeners.forEach(Runnable::run);
	}

	/** Returns the console for logging. */
	@Override
	public Console console() { return Hardware.console; }
}
