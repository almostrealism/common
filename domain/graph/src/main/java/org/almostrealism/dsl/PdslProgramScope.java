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
import org.almostrealism.hardware.OperationList;
import org.almostrealism.model.Block;
import org.almostrealism.model.WeightedBlock;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The outermost scope of one build (one layer or model build, or the evaluation of one
 * {@code config}, {@code data} or {@code state} block), which also holds the state that every
 * layer interpreted during the build shares: the compute requirements the caller asked for, the
 * layers currently under construction, outermost first, the branches already consumed as a
 * {@code scaled_dot_product} operand, the blocks the caller supplied as arguments, and the block
 * the build returns, which owns the storage the program allocates. Every other scope of the build
 * reaches it through {@link PdslEnvironment#programScope()}.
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
	 * The outermost block of the build, which owns the storage the program allocates, or
	 * {@code null} for an evaluation that builds no block.
	 */
	private final WeightedBlock root;

	/** Creates the program scope of an evaluation that builds no block, with no arguments. */
	PdslProgramScope() {
		this(null, Collections.emptyList());
	}

	/**
	 * Creates the program scope of a build.
	 *
	 * @param root         the outermost block of the build, or {@code null} if it builds none
	 * @param arguments    the values the caller supplied to the build
	 * @param requirements compute requirements applied to every layer the build constructs
	 */
	PdslProgramScope(WeightedBlock root, Collection<?> arguments, ComputeRequirement... requirements) {
		this.root = root;
		this.requirements = requirements;
		argumentBlocks.addAll(argumentsOfType(Block.class, arguments));
	}

	/**
	 * Returns every value of one type among the arguments of a build: those that are arguments
	 * themselves and those that are entries of a record argument, which a program reads by field
	 * access.
	 *
	 * @param type   the type to look for
	 * @param values the arguments of the build
	 * @param <T>    the type to look for
	 * @return the values of that type, in the order they are reached
	 */
	static <T> List<T> argumentsOfType(Class<T> type, Collection<?> values) {
		List<T> found = new ArrayList<>();
		for (Object value : values) {
			if (type.isInstance(value)) {
				found.add(type.cast(value));
			} else if (value instanceof Map) {
				found.addAll(argumentsOfType(type, ((Map<?, ?>) value).values()));
			}
		}
		return found;
	}

	/**
	 * Allocates zero-filled storage for the program, which belongs to the block or model the build
	 * returns and is released with it, or with what a failed build had built.
	 *
	 * @param shape the shape of the storage
	 * @return the storage
	 * @throws PdslParseException if this scope builds no block, so nothing would release the storage
	 */
	PackedCollection allocate(TraversalPolicy shape) {
		if (root == null) {
			throw new PdslParseException("Storage can only be allocated while a layer or a model is built,"
					+ " which then owns it");
		}

		return root.weight(shape, storage -> new OperationList());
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

	/** Applies the build's compute requirements, if any, to {@code block}. */
	void applyRequirements(Block block) {
		if (requirements.length > 0) {
			block.setComputeRequirements(requirements);
		}
	}
}
