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

import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.model.Block;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * The outermost scope of one build (one layer or model build, or the evaluation of one
 * {@code config}, {@code data} or {@code state} block), which also holds the state that every
 * layer interpreted during the build shares: the compute requirements the caller asked for, the
 * layers currently under construction, outermost first, and the branches already consumed as a
 * {@code scaled_dot_product} operand. Every other scope of the build reaches it through
 * {@link PdslEnvironment#programScope()}.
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

	/** Creates the program scope of a build with the given compute requirements. */
	PdslProgramScope(ComputeRequirement... requirements) { this.requirements = requirements; }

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
