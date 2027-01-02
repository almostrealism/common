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

package org.almostrealism.hardware.arguments;

import io.almostrealism.code.Computation;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.relation.Provider;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.InstructionCacheCollisionException;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.instructions.ProcessTreePositionKey;
import org.almostrealism.hardware.mem.MemoryDataDestinationProducer;
import org.almostrealism.hardware.mem.RootDelegateProviderSupplier;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * {@link ProcessArgumentEvaluator} that maps {@link ArrayVariable} arguments to {@link Process} tree positions with substitution support.
 *
 * <p>{@link ProcessArgumentMap} maintains bidirectional mappings between {@link ArrayVariable} instances
 * and their positions in a {@link Process} tree hierarchy, enabling:</p>
 * <ul>
 *   <li><strong>Position-based lookup:</strong> Find arguments by tree position</li>
 *   <li><strong>Argument-based lookup:</strong> Find tree position from argument</li>
 *   <li><strong>Dynamic substitution:</strong> Replace producers at specific positions</li>
 *   <li><strong>Process matching:</strong> Identify which Process corresponds to which argument</li>
 * </ul>
 *
 * <h2>Tree Position Mapping</h2>
 *
 * <p>Each node in a {@link Process} tree is identified by a {@link ProcessTreePositionKey}:</p>
 *
 * <pre>{@code
 * // Process tree:
 * //   add (root: [])
 * //   - matmul (position: [0])
 * //   -  - a (position: [0, 0])
 * //   -  - b (position: [0, 1])
 * //   - c (position: [1])
 *
 * Process<?, Matrix> a = constant(matrixA);
 * Process<?, Matrix> b = constant(matrixB);
 * Process<?, Matrix> c = constant(matrixC);
 * Process<?, Matrix> matmul = matmul(a, b);
 * Process<?, Matrix> add = add(matmul, c);
 *
 * // Create map
 * List<ArrayVariable<?>> args = scope.getArguments();
 * ProcessArgumentMap map = new ProcessArgumentMap(add, args);
 *
 * // Lookup by position
 * ArrayVariable<?> matmulArg = map.getArgumentsByPosition().get(new ProcessTreePositionKey(0));
 *
 * // Lookup position by argument
 * ProcessTreePositionKey pos = map.getPositionsForArguments().get(matmulArg);
 * }</pre>
 *
 * <h2>Producer Substitution</h2>
 *
 * <p>Replace producers at specific tree positions for operation reuse:</p>
 *
 * <pre>{@code
 * ProcessArgumentMap map = new ProcessArgumentMap(process, args);
 *
 * // Original: add(matmul(a, b), c)
 * // Substitute position [0] with different matmul
 * Producer<Matrix> newMatmul = matmul(x, y);
 * map.put(new ProcessTreePositionKey(0), newMatmul);
 *
 * // Now resolves to: add(matmul(x, y), c)
 * }</pre>
 *
 * <h2>Batch Substitution</h2>
 *
 * <p>Populate substitutions from an entire {@link Process} tree:</p>
 *
 * <pre>{@code
 * // New process tree with same structure
 * Process<?, Matrix> newTree = add(matmul(x, y), z);
 *
 * // Copy all producers from new tree to map
 * map.putSubstitutions(newTree);
 *
 * // All positions now use producers from newTree
 * }</pre>
 *
 * <h2>Process Matching</h2>
 *
 * <p>The {@code match()} method determines if a {@link Process} corresponds to an argument's producer:</p>
 *
 * <pre>{@code
 * // Direct equality match
 * Process<?, Matrix> process = matmul(a, b);
 * Supplier producer = argumentProducer;
 * boolean matches = ProcessArgumentMap.match(process, producer);
 *
 * // Special handling for:
 * // - RootDelegateProviderSupplier: Compares root delegates
 * // - MemoryDataDestinationProducer: Unwraps delegates
 * }</pre>
 *
 * <h2>Evaluable Resolution</h2>
 *
 * <p>Implements {@link ProcessArgumentEvaluator} to resolve arguments at runtime:</p>
 *
 * <pre>{@code
 * ArrayVariable<Matrix> arg = ...;
 *
 * // With substitution
 * Evaluable<? extends Multiple<Matrix>> eval = map.getEvaluable(arg);
 * // Returns substituted producer if available
 *
 * // Without substitution
 * // Returns original producer from argument
 * }</pre>
 *
 * <h2>Substitution Fallback</h2>
 *
 * <p>Control fallback behavior when substitutions are missing:</p>
 *
 * <pre>{@code
 * // Disable fallback (default): Throws exception if substitution missing
 * ProcessArgumentMap.enableSubstitutionFallback = false;
 *
 * // Enable fallback: Uses original producer if substitution missing
 * ProcessArgumentMap.enableSubstitutionFallback = true;
 * }</pre>
 *
 * <h2>RootDelegateProviderSupplier Handling</h2>
 *
 * <p>Special case for root delegate matching:</p>
 *
 * <pre>{@code
 * // When argument producer is RootDelegateProviderSupplier:
 * // 1. Evaluate substituted producer
 * // 2. Extract MemoryData
 * // 3. Return root delegate as Provider
 *
 * Evaluable ev = producer.get();
 * MemoryData data = (MemoryData) ev.evaluate();
 * return new Provider(data.getRootDelegate());
 * }</pre>
 *
 * <h2>Copy Constructor</h2>
 *
 * <p>Create independent copy with fresh substitution map:</p>
 *
 * <pre>{@code
 * ProcessArgumentMap original = ...;
 * ProcessArgumentMap copy = new ProcessArgumentMap(original);
 *
 * // Copy has same arguments and positions
 * // But independent substitutions map (empty)
 * }</pre>
 *
 * @see ProcessArgumentEvaluator
 * @see ProcessTreePositionKey
 * @see io.almostrealism.compute.Process
 */
public class ProcessArgumentMap implements ProcessArgumentEvaluator {
	/** If true, fall back to the original argument producer when no substitution is registered for a position. */
	public static boolean enableSubstitutionFallback = false;

	/** Ordered list of kernel arguments, one per slot in the argument array. */
	private List<ArrayVariable<?>> arguments;
	/** Maps process tree position keys to their corresponding argument variables. */
	private Map<ProcessTreePositionKey, ArrayVariable<?>> argumentsByPosition;
	/** Maps argument variables to their positions in the process tree. */
	private Map<ArrayVariable<?>, ProcessTreePositionKey> positionsForArguments;
	/** Dynamic substitutions replacing original producers at specific tree positions. */
	private Map<ProcessTreePositionKey, Producer> substitutions;
	/**
	 * Substitutions keyed directly by argument variable, for arguments that have no process tree
	 * position (e.g. a synthesized aggregate buffer argument folded in at compile time). Such an
	 * argument cannot be matched to a {@link Process} node, so a per-operation value is supplied
	 * here instead. Used to make instruction reuse safe when argument aggregation is active.
	 */
	private Map<ArrayVariable<?>, Producer<?>> directSubstitutions;

	/**
	 * Creates a copy of an existing argument map, sharing the same position mappings.
	 *
	 * @param existing The source map to copy
	 */
	public ProcessArgumentMap(ProcessArgumentMap existing) {
		this.arguments = new ArrayList<>(existing.getArguments());
		this.argumentsByPosition = new HashMap<>(existing.getArgumentsByPosition());
		this.positionsForArguments = new HashMap<>(existing.getPositionsForArguments());
		this.substitutions = new HashMap<>();
		this.directSubstitutions = new HashMap<>();
	}

	/**
	 * Creates an argument map by traversing the given process tree and mapping each process to its argument.
	 *
	 * @param process The root of the process tree to traverse
	 * @param arguments Ordered list of argument variables to map against the tree
	 */
	public ProcessArgumentMap(Process<?, ?> process, List<ArrayVariable<?>> arguments) {
		this.arguments = arguments;
		this.argumentsByPosition = new HashMap<>();
		this.positionsForArguments = new HashMap<>();
		this.substitutions = new HashMap<>();
		this.directSubstitutions = new HashMap<>();

		addPositions(process);
	}

	/** Returns the ordered list of argument variables for this map. */
	public List<ArrayVariable<?>> getArguments() { return arguments; }

	/**
	 * Returns the mapping from process tree positions to argument variables.
	 *
	 * @return Map from position key to argument variable
	 */
	public Map<ProcessTreePositionKey, ArrayVariable<?>> getArgumentsByPosition() {
		return argumentsByPosition;
	}

	/**
	 * Returns the mapping from argument variables to their process tree positions.
	 *
	 * @return Map from argument variable to position key
	 */
	public Map<ArrayVariable<?>, ProcessTreePositionKey> getPositionsForArguments() {
		return positionsForArguments;
	}

	/**
	 * Traverses the process tree rooted at {@code process}, recording the position of the node
	 * matching each argument variable.
	 *
	 * <p>A node that is a child of several others is at several positions, exponentially many when
	 * that is repeated at every level of the tree. One is enough to find the node again, so each
	 * node is visited once, at the last of its positions in a parent-first traversal: the tree is
	 * walked in exactly the reverse of that order, and the first position found is kept. The walk
	 * keeps its own stack, so the depth of the tree is not limited by that of the call stack.</p>
	 *
	 * @param process The root of the process tree
	 */
	private void addPositions(Process<?, ?> process) {
		Set<Process<?, ?>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		Deque<TreeNode> pending = new ArrayDeque<>();

		visited.add(process);
		pending.push(new TreeNode(null, 0, process));

		while (!pending.isEmpty()) {
			TreeNode node = pending.peek();

			if (node.hasNextChild()) {
				TreeNode child = node.nextChild();
				if (visited.add(child.getProcess())) pending.push(child);
				continue;
			}

			pending.pop();
			ArrayVariable<?> argument = getArgumentForProcess(node.getProcess());

			if (argument != null) {
				ProcessTreePositionKey key = node.position();
				argumentsByPosition.put(key, argument);
				positionsForArguments.putIfAbsent(argument, key);
			}
		}
	}

	/**
	 * Returns the direct children of a process node.
	 *
	 * @param process The process node
	 * @return Mutable list of child process nodes
	 */
	protected List<Process<?, ?>> children(Process<?, ?> process) {
		return new ArrayList<>(process.getChildren());
	}

	/**
	 * Returns the argument variable that matches the given process, or null if none matches.
	 *
	 * @param process The process to find an argument for
	 * @return The matching {@link ArrayVariable}, or null
	 */
	public ArrayVariable<?> getArgumentForProcess(Process<?, ?> process) {
		return arguments.stream()
				.filter(arg -> match(process, arg.getProducer()))
				.findFirst().orElse(null);
	}

	/**
	 * Returns the producer registered for the given tree position, or null if none is found.
	 *
	 * <p>If a substitution exists for the key, it is returned. If {@code allowFallback} is true
	 * and no substitution exists, the original argument producer is returned as a fallback.</p>
	 *
	 * @param key Tree position to look up
	 * @param allowFallback If true, fall back to the original argument producer when no substitution exists
	 * @return Producer for the position, or null if none is found
	 */
	public Supplier<Evaluable<?>> getProducerForPosition(ProcessTreePositionKey key, boolean allowFallback) {
		if (substitutions.containsKey(key)) {
			return substitutions.get(key);
		} else if (allowFallback && argumentsByPosition.containsKey(key)) {
			return (Supplier) argumentsByPosition.get(key).getProducer();
		}

		return null;
	}

	/**
	 * Registers a producer substitution for the given tree position.
	 *
	 * @param key Tree position to substitute at
	 * @param producer Replacement producer to use during argument evaluation
	 */
	public void put(ProcessTreePositionKey key, Producer producer) {
		substitutions.put(key, producer);
	}

	/**
	 * Registers a per-operation value for an argument that has no process tree position.
	 *
	 * <p>The synthesized aggregate buffer argument is not part of the {@link Process} tree, so it
	 * cannot be matched to a tree position and is never reached by {@link #putSubstitutions}. When
	 * a compiled scope is reused, each operation must supply its own aggregate buffer (populated
	 * with its own inputs); this registers that buffer's producer against the shared aggregate
	 * argument so {@link #getEvaluable} resolves it per operation rather than returning the
	 * originally compiled operation's buffer.</p>
	 *
	 * @param argument The argument variable to substitute (one with no tree position)
	 * @param producer The per-operation value producer for that argument
	 */
	public void putDirect(ArrayVariable<?> argument, Producer<?> producer) {
		directSubstitutions.put(argument, producer);
	}

	/**
	 * Registers the {@link Producer}s of the given process tree as substitutions at the positions
	 * the arguments of this map occupy. Each position is followed from the root, so only the nodes
	 * that lead to an argument are visited. The tree may have no {@link Producer} at a position,
	 * which leaves it without a substitution for {@link #verifySubstitutions(String)} to report.
	 *
	 * @param process Root of the process tree supplying the substitutions
	 */
	public void putSubstitutions(Process<?, ?> process) {
		putSubstitution(new ProcessTreePositionKey(), process);
		positionsForArguments.values().forEach(key -> putSubstitution(key, process));
	}

	/**
	 * Registers the {@link Producer} at one position of a process tree, if there is one, as the
	 * substitution for that position.
	 *
	 * @param key     Position to register
	 * @param process Root of the process tree supplying the substitution
	 */
	private void putSubstitution(ProcessTreePositionKey key, Process<?, ?> process) {
		Process<?, ?> node = process;

		for (int index : key.getPosition()) {
			List<Process<?, ?>> children = children(node);
			if (index >= children.size()) return;
			node = children.get(index);
		}

		if (node instanceof Producer) put(key, (Producer) node);
	}

	/**
	 * Verifies that every argument with a process tree position received a substitution,
	 * throwing when any did not.
	 *
	 * <p>When a compiled scope is reused, the reusing computation's tree must supply a producer
	 * for every positioned argument of the shared scope — the positions were derived from the
	 * originally compiled tree, so a position with no substitution means the two trees do not
	 * share the structure their common signature promised. That is an instruction cache
	 * collision, and it must surface here, at binding time, rather than whenever (or if ever)
	 * the unmatched argument happens to be evaluated: an argument that is never re-evaluated
	 * silently retains the originally compiled operation's data.</p>
	 *
	 * <p>No verification occurs when {@link #enableSubstitutionFallback} is set, since fallback
	 * explicitly permits unmatched positions to resolve to their original producers.</p>
	 *
	 * @param description Identifies the operation being bound, for the failure message
	 * @throws InstructionCacheCollisionException if any positioned argument has no substitution
	 */
	public void verifySubstitutions(String description) {
		if (enableSubstitutionFallback) return;

		List<String> missing = new ArrayList<>();
		for (Map.Entry<ArrayVariable<?>, ProcessTreePositionKey> entry : positionsForArguments.entrySet()) {
			if (!substitutions.containsKey(entry.getValue())) {
				missing.add(entry.getKey().getName() + " at " + entry.getValue().describe());
			}
		}

		if (!missing.isEmpty()) {
			throw new InstructionCacheCollisionException(InstructionCacheCollisionException.Kind.STRUCTURE,
					"Instruction cache collision reusing " + description + ": no substitution for " + missing +
					"; the reusing computation does not share the compiled scope's structure");
		}
	}

	@Override
	public <T> Evaluable<? extends Multiple<T>> getEvaluable(ArrayVariable<T> argument) {
		Supplier producer;

		if (positionsForArguments.containsKey(argument)) {
			producer = getProducerForPosition(positionsForArguments.get(argument),
						enableSubstitutionFallback || substitutions.isEmpty());

			Supplier original = argument.getProducer();

			if (original instanceof RootDelegateProviderSupplier) {
				// When matching with a RootDelegateProviderSupplier,
				// the assumption is that the correct substitution is
				// the root delegate of the MemoryData
				Evaluable ev = (Evaluable) producer.get();
				return new Provider(((MemoryData) ev.evaluate()).getRootDelegate());
			}
		} else if (directSubstitutions.containsKey(argument)) {
			// The argument has no process tree position but a per-operation value was registered
			// for it (e.g. a per-operation aggregate buffer during instruction reuse).
			producer = directSubstitutions.get(argument);
		} else {
			// The argument isn't associated with a position,
			// so no substitution should be expected
			producer = argument.getProducer();
		}

		if (producer == null) {
			throw new HardwareException("No producer available for argument " + argument.getName() +
					(positionsForArguments.containsKey(argument)
							? " at " + positionsForArguments.get(argument).describe() : "") +
					"; an argument of a reused scope that cannot be resolved for the reusing" +
					" computation indicates an instruction cache collision");
		}

		Evaluable evaluable = (Evaluable) producer.get();
		if (evaluable == null) {
			throw new HardwareException("No evaluable available for argument " + argument.getName() +
					(positionsForArguments.containsKey(argument)
							? " at " + positionsForArguments.get(argument).describe() : "") +
					" from " + producer.getClass().getSimpleName() +
					"; a reused scope still refers to a producer that no longer supplies one," +
					" as happens when that producer has been destroyed");
		}

		return evaluable;
	}

	/**
	 * Returns true if the given process supplier matches the given argument producer supplier.
	 *
	 * <p>Matching rules differ based on producer type: {@link RootDelegateProviderSupplier} arguments
	 * match by comparing the root delegate; {@link MemoryDataDestinationProducer} arguments are matched
	 * by destination identity; other arguments are matched by direct instance equality.</p>
	 *
	 * @param process Process node being tested
	 * @param argumentProducer Argument producer being matched against the process
	 * @return True if the process matches the argument producer
	 */
	public static boolean match(Supplier<?> process, Supplier<?> argumentProducer) {
		if (argumentProducer instanceof RootDelegateProviderSupplier) {
			if (process instanceof Computation) {
				// A Computation will never produce a Provider
				return false;
			}

			Provider p = ((RootDelegateProviderSupplier) argumentProducer).getDelegate();

			Evaluable<?> ev = (Evaluable) process.get();
			if (!(ev instanceof Provider<?>)) return false;

			MemoryData arg = (MemoryData) p.get();
			MemoryData proc = (MemoryData) ((Provider<?>) ev).get();
			return arg.getMem().equals(proc.getMem());
		}

		if (process instanceof MemoryDataDestinationProducer<?>) {
			process = (Supplier<?>) ((MemoryDataDestinationProducer<?>) process).getDelegate();
		}

		if (argumentProducer instanceof MemoryDataDestinationProducer<?>) {
			argumentProducer = (Supplier<?>) ((MemoryDataDestinationProducer<?>) argumentProducer).getDelegate();
		}

		if (process == null || argumentProducer == null) return false;
		return process.equals(argumentProducer);
	}

	/** A node of the process tree that is being traversed, along with the way it was reached. */
	private class TreeNode {
		/** The node this one was reached from, or null for the root. */
		private final TreeNode parent;
		/** The index of this node among the children of its parent. */
		private final int index;
		/** The process at this node. */
		private final Process<?, ?> process;
		/** The children of the process, or null until this node is first asked for one. */
		private List<Process<?, ?>> children;
		/** The number of children, counted from the first, that are still to be visited. */
		private int remaining;

		/**
		 * Creates a node none of whose children have been visited.
		 *
		 * @param parent  The node this one was reached from, or null for the root
		 * @param index   The index of this node among the children of its parent
		 * @param process The process at this node
		 */
		private TreeNode(TreeNode parent, int index, Process<?, ?> process) {
			this.parent = parent;
			this.index = index;
			this.process = process;
		}

		/** Returns the process at this node. */
		private Process<?, ?> getProcess() { return process; }

		/** Returns whether {@link #nextChild()} has a child to return. */
		private boolean hasNextChild() {
			if (children == null) {
				children = children(process);
				remaining = children.size();
			}

			return remaining > 0;
		}

		/** Returns the last of the children that have not been returned before. */
		private TreeNode nextChild() {
			remaining--;
			return new TreeNode(this, remaining, children.get(remaining));
		}

		/** Returns the position of this node, as the indices that lead to it from the root. */
		private ProcessTreePositionKey position() {
			Deque<Integer> indices = new ArrayDeque<>();
			for (TreeNode node = this; node.parent != null; node = node.parent) indices.push(node.index);
			return new ProcessTreePositionKey(indices.stream().mapToInt(Integer::intValue).toArray());
		}
	}
}
