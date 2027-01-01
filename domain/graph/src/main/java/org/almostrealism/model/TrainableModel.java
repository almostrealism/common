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

package org.almostrealism.model;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.collect.PackedCollection;

/**
 * A model that a training loop owner drives one sample at a time: a forward pass that writes
 * {@link #getOutput()}, then a backward pass given the gradient of the loss with respect to that
 * output, which applies the model's parameter updates.
 *
 * <p>These are exactly the members {@code ModelOptimizer} uses. {@link CompiledModel} implements
 * them for a compiled layer graph, and {@link TrajectoryModel} for a recurrent system trained by
 * backpropagation through time.</p>
 *
 * <p>Inputs and the output gradient are bound to a pass as it is issued, so a caller may hand the
 * next pass other collections as soon as a call returns; their contents must not change, and the
 * output must not be read, until the returned completion has fired.</p>
 *
 * @see CompiledModel
 * @see TrajectoryModel
 *
 * @author Michael Murray
 */
public interface TrainableModel extends Destroyable {
	/**
	 * Returns the shape of the output collection.
	 *
	 * @return the output shape
	 */
	TraversalPolicy getOutputShape();

	/**
	 * Returns the collection the forward pass writes the output into. It is the same collection
	 * for every pass, and holds a pass's result once that pass has completed.
	 *
	 * @return the output collection, owned by the model
	 */
	PackedCollection getOutput();

	/**
	 * Issues the forward pass with the given inputs, ordered after {@code dependsOn}.
	 *
	 * @param dependsOn the completion the pass must be ordered after, or {@code null}
	 * @param input     the primary input
	 * @param args      additional inputs
	 * @return the completion of the pass, or {@code null} if nothing it issued remains in flight
	 */
	Semaphore submitForward(Semaphore dependsOn, PackedCollection input, PackedCollection... args);

	/**
	 * Issues the backward pass with the gradient of the loss with respect to the output, ordered
	 * after {@code dependsOn}. The parameter updates of the pass are made by the time the
	 * completion fires.
	 *
	 * @param dependsOn the completion the pass must be ordered after, or {@code null}
	 * @param gradient  the gradient of the loss with respect to the output
	 * @return the completion of the pass, or {@code null} if nothing it issued remains in flight
	 */
	Semaphore submitBackward(Semaphore dependsOn, PackedCollection gradient);
}
