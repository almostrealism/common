/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.dsl;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.Block;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The outermost scope of one build (one layer or model build, or the evaluation of one
 * {@code config}, {@code data} or {@code state} block), which also holds the state that every
 * layer interpreted during the build shares: the compute requirements the caller asked for, the
 * layers currently under construction, outermost first, the branches already consumed as a
 * {@code scaled_dot_product} operand, and where the state allocated by {@code zeros} is owned.
 * Every other scope of the build reaches it through {@link PdslEnvironment#programScope()}.
 */
final class PdslProgramScope extends PdslEnvironment {
	/** Compute requirements applied to every layer the build constructs; empty for none. */
	private final ComputeRequirement[] requirements;
	/** Names of the layers whose bodies are being interpreted, outermost first. */
	private final List<String> constructing = new ArrayList<>();
	/**
	 * Branch {@link Block}s already consumed as a {@code scaled_dot_product} operand in this
	 * build, identified by reference. {@code compose} wires a branch in by replacing its forward
	 * receptor, so a branch read by a second product would silently displace the first product's
	 * consumer; {@code scaled_dot_product} adds each branch operand here and rejects a second use.
	 */
	private final Set<Block> consumedBranchOperands =
			Collections.newSetFromMap(new IdentityHashMap<>());
	/**
	 * The blocks the caller of the build supplied as arguments, identified by reference. They
	 * belong to the caller, so a block that places one as a stage borrows it rather than owning it.
	 */
	private final Set<Block> argumentBlocks = Collections.newSetFromMap(new IdentityHashMap<>());
	/**
	 * Allocates the state {@link #zeros(TraversalPolicy)} creates, as state of the block or model
	 * the build returns, such as {@link org.almostrealism.model.Model#state}, so that it is owned
	 * and released by that result. An evaluation that builds no block returns what it allocates
	 * to its caller, who owns it.
	 */
	private final Function<TraversalPolicy, PackedCollection> stateOwner;

	/**
	 * Creates the program scope of an evaluation that builds no block, with no arguments. The
	 * state it allocates is part of the result of the evaluation and belongs to the caller.
	 */
	PdslProgramScope() {
		this(Collections.emptyList(), shape -> {
			PackedCollection storage = new PackedCollection(shape);
			storage.clear();
			return storage;
		});
	}

	/**
	 * Creates the program scope of a build.
	 *
	 * @param arguments    the values the caller supplied to the build
	 * @param stateOwner   allocates zero-filled state owned by the block or model the build returns
	 * @param requirements compute requirements applied to every layer the build constructs
	 */
	PdslProgramScope(Collection<?> arguments, Function<TraversalPolicy, PackedCollection> stateOwner,
					 ComputeRequirement... requirements) {
		this.requirements = requirements;
		this.stateOwner = stateOwner;
		recordArgumentBlocks(arguments);
	}

	/**
	 * Records every block the caller supplied: those that are arguments themselves and those that
	 * are entries of a record argument, which a program reads by field access.
	 *
	 * @param values the arguments, or the entries of a record argument
	 */
	private void recordArgumentBlocks(Collection<?> values) {
		for (Object value : values) {
			if (value instanceof Block) {
				argumentBlocks.add((Block) value);
			} else if (value instanceof Map) {
				recordArgumentBlocks(((Map<?, ?>) value).values());
			}
		}
	}

	/**
	 * Returns whether {@code value} is a block the caller of the build supplied as an argument,
	 * and therefore belongs to the caller rather than to anything the build constructs.
	 *
	 * @param value a value produced while interpreting the program
	 * @return {@code true} if it is one of the caller's blocks
	 */
	boolean isArgumentBlock(Object value) {
		return value instanceof Block && argumentBlocks.contains(value);
	}

	/** Returns this scope, the outermost scope of its own build. */
	@Override
	PdslProgramScope programScope() { return this; }

	/** Returns whether the layer {@code name} is under construction. */
	boolean isConstructing(String name) { return constructing.contains(name); }

	/** Records that the body of layer {@code name} is being interpreted. */
	void enter(String name) { constructing.add(name); }

	/** Records that the innermost layer under construction is complete. */
	void exit() { constructing.remove(constructing.size() - 1); }

	/** Describes the chain of layers under construction that leads back to {@code name}. */
	String cycle(String name) {
		List<String> chain = new ArrayList<>(constructing.subList(constructing.indexOf(name), constructing.size()));
		chain.add(name);
		return String.join(" -> ", chain);
	}

	/**
	 * Returns the branches already consumed as a {@code scaled_dot_product} operand in this build,
	 * the record that built-in adds each branch operand to so that a second use is rejected.
	 */
	Set<Block> consumedBranchOperands() { return consumedBranchOperands; }

	/**
	 * Allocates a new collection of the given shape with every element zero: the storage a
	 * stateful layer writes on one forward pass and reads on later ones, such as the key and
	 * value caches of autoregressive attention. Each call allocates a distinct collection, so a
	 * model that calls {@code zeros} once per layer gives every layer its own state. The block or
	 * model the build returns owns it and releases it when destroyed.
	 *
	 * @param shape the shape of the collection
	 * @return the zero-filled collection
	 */
	PackedCollection zeros(TraversalPolicy shape) { return stateOwner.apply(shape); }

	/** Applies the build's compute requirements, if any, to {@code block}. */
	void applyRequirements(Block block) {
		if (requirements.length > 0) {
			block.setComputeRequirements(requirements);
		}
	}
}
