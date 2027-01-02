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
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.model.Block;

import static org.almostrealism.dsl.PdslPrimitiveContext.toInt;

/**
 * Adapter from a PDSL {@link PdslEnvironment} to {@link PdslPrimitiveContext}, created
 * once per primitive call. Reads {@code channels} and {@code signal_size} from the
 * environment on demand and routes argument normalisation through the interpreter's
 * {@link PdslBuiltins} via
 * {@link PdslBuiltins#normalizeToProducer(Object, TraversalPolicy, String)} and
 * {@link PdslBuiltins#axisValues(String, Object, int)}. A branch operand is claimed in the
 * {@link PdslProgramScope} of the build, which the built-ins share.
 */
class PdslEnvContext implements PdslPrimitiveContext {
	/** The interpreter's environment from the layer being built. */
	private final PdslEnvironment env;
	/** The built-in library the owning interpreter dispatches argument normalisation to. */
	private final PdslBuiltins builtins;

	/**
	 * Creates a context over the scope of the layer being built, dispatching argument
	 * normalisation to the owning interpreter's built-in library.
	 *
	 * @param env      the environment from the layer being built
	 * @param builtins the built-in library argument normalisation routes through
	 */
	PdslEnvContext(PdslEnvironment env, PdslBuiltins builtins) {
		this.env = env;
		this.builtins = builtins;
	}

	@Override
	public int channels() {
		Object value = env.get("channels");
		if (value == null) {
			throw new PdslParseException(
					"Primitive requires `channels` to be defined in the PDSL environment");
		}
		return toInt(value);
	}

	@Override
	public int signalSize() {
		Object value = env.get("signal_size");
		if (value == null) {
			throw new PdslParseException(
					"Primitive requires `signal_size` to be defined in the PDSL environment");
		}
		return toInt(value);
	}

	@Override
	public void setChannels(int channels) {
		env.set("channels", channels);
	}

	@Override
	public CollectionProducer toProducer(Object value,
										 TraversalPolicy expectedShape,
										 String contextName) {
		return builtins.normalizeToProducer(value, expectedShape, contextName);
	}

	@Override
	public PdslAxisValues toAxisValues(String contextName, Object value, int axis) {
		return builtins.axisValues(contextName, value, axis);
	}

	@Override
	public Block claimBranch(String contextName, Block branch) {
		return builtins.claimBranch(contextName, branch, env.programScope().consumedBranchOperands());
	}
}
