/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.collect.computations.test;

import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Evaluation of a computation on each available backend, for tests that require a result to
 * be the same on the CPU and, when one is present, the GPU.
 */
public interface BackendTestFeatures {
	/**
	 * Returns the backends to evaluate on: the CPU, and the GPU when one is available.
	 *
	 * @return the compute requirements selecting each backend
	 */
	default List<ComputeRequirement> backends() {
		return Stream.of(ComputeRequirement.CPU, ComputeRequirement.GPU)
				.filter(r -> Hardware.getLocalHardware().isAvailable(r))
				.collect(Collectors.toList());
	}

	/**
	 * Evaluates the given computation with the given backend required.
	 *
	 * @param producer the computation
	 * @param backend  the backend
	 * @return the result
	 */
	default PackedCollection evaluate(CollectionProducer producer, ComputeRequirement backend) {
		return evaluate(producer, backend, true);
	}

	/**
	 * Evaluates the given computation with the given backend required, through
	 * {@link CollectionProducer#evaluateExplicit(Object...)}, which does not optimize, so that no
	 * kernel boundary is decided by {@link io.almostrealism.compute.Process#optimize}. A
	 * computation whose correctness depended on being isolated would give a wrong result here.
	 *
	 * @param producer the computation, which must not have been optimized before
	 * @param backend  the backend
	 * @return the result
	 */
	default PackedCollection evaluateUnoptimized(CollectionProducer producer, ComputeRequirement backend) {
		return evaluate(producer, backend, false);
	}

	/**
	 * Evaluates the given computation with the given backend required.
	 *
	 * @param producer the computation
	 * @param backend  the backend
	 * @param optimize true to evaluate through {@link CollectionProducer#evaluate(Object...)},
	 *                 false through {@link CollectionProducer#evaluateExplicit(Object...)}
	 * @return the result
	 */
	private PackedCollection evaluate(CollectionProducer producer, ComputeRequirement backend, boolean optimize) {
		Hardware.getLocalHardware().getComputer().pushRequirements(List.of(backend));

		try {
			return optimize ? producer.evaluate() : producer.evaluateExplicit();
		} finally {
			Hardware.getLocalHardware().getComputer().popRequirements();
		}
	}
}
