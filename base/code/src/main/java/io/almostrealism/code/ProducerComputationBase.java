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

package io.almostrealism.code;

import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.uml.Signature;
import io.almostrealism.util.DescribableParent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Abstract base for producer computations that produce typed output values and implement {@link Operator}.
 *
 * <p>{@code ProducerComputationBase} extends {@link ComputationBase} with output-variable tracking
 * and unique signature generation. The first argument (index 0) is treated as the output/destination
 * variable, and the remaining arguments are inputs that contribute to the signature.</p>
 *
 * @param <I> the input element type
 * @param <O> the output element type
 *
 * @see ComputationBase
 * @see Operator
 * @see ProducerComputation
 */
public abstract class ProducerComputationBase<I, O> extends ComputationBase<I, O, Evaluable<? extends O>> implements Operator<O> {

	/**
	 * {@inheritDoc}
	 *
	 * <p>Returns the first argument (index 0), which is the output variable by convention.
	 * Every argument of a computation is an {@link ArrayVariable}, so the output variable is
	 * declared as one and subclasses address its elements without a cast.
	 *
	 * @return the output variable
	 */
	@Override
	public ArrayVariable<?> getOutputVariable() { return getArgument(0); }

	/**
	 * Returns the destination evaluable for this computation, which is the first input producer's value.
	 *
	 * @return the destination evaluable
	 */
	public Evaluable<O> getDestination() {
		return (Evaluable<O>) getInputs().get(0).get();
	}

	/**
	 * Generates a unique signature for this {@link Computation} based on its name
	 * the signatures of its inputs.
	 * The signature is created by combining the computation name with the signatures
	 * of all inputs except the first one (assumed to be the destination), joined
	 * with colons.
	 *
	 * @return An MD5 hash of the combined signature string, or null if any input signature is null
	 *
	 * @see Signature#of(Object)
	 * @see Signature#md5(String)
	 */
	@Override
	public String signature() {
		List<String> signatures = Signature.signatureTraversal.during(this::collectInputSignatures);
		if (signatures.stream().anyMatch(Objects::isNull)) {
			// If any of the inputs do not provide signatures,
			// it is not possible to be certain about the signature
			// of this computation
			return null;
		}

		String requirements = Optional.ofNullable(getComputeRequirements())
				.map(r -> r.stream().map(ComputeRequirement::name)
						.distinct().sorted().collect(Collectors.toList()).toString())
				.orElse("");

		return Signature.md5(getName() + "/" + requirements +
				"|" + String.join(":", signatures));
	}

	/**
	 * Returns the signature of each input except the first (assumed to be the destination). The
	 * recursion through the inputs of a deep computation passes through here, so the inputs are
	 * visited directly: a stream would more than double the stack every level requires.
	 *
	 * @return the signatures, with null for an input that does not provide one
	 */
	private List<String> collectInputSignatures() {
		List<String> signatures = new ArrayList<>();
		for (int i = 1; i < getInputs().size(); i++) {
			signatures.add(Signature.of(getInputs().get(i)));
		}

		return signatures;
	}

	@Override
	public String description() {
		Collection<Process<?, ?>> children = getChildren();
		if (children == null) return super.description();

		// The first child is normally the destination and not useful to include
		return description(children.stream().map(DescribableParent::description)
				.skip(1).collect(Collectors.toList()));
	}
}
