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

package org.almostrealism.layers;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.uml.Named;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;

import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

/**
 * A linear layer that adapts a frozen base weight with trainable low-rank factors.
 *
 * <p>The base weight ({@code [out, in]}) and bias are the caller's: they are shared by reference,
 * never copied, trained or released, and never frozen here, since other layers may share them. A
 * model that owns the base {@link org.almostrealism.model.Model#freeze(java.util.Collection)
 * freezes} it. Subclasses hold the factors, which are the layer's only
 * {@link #getWeights() weights}, and build the {@link #getDelegate() delegate} that computes with
 * them; the cells, setup and parameter updates of this layer are those of the delegate.</p>
 *
 * <p>Each subclass builds its delegate, and so owns it: it declares the delegate field
 * {@link io.almostrealism.lifecycle.Owned Owned}, and the default
 * {@link io.almostrealism.lifecycle.Destroyable#destroy() destroy()} releases the delegate's
 * operations together with the factors it holds as its weights. The base weight and bias are
 * the caller's and are left untouched.</p>
 *
 * @see LoRALinear
 * @see LoRAVariantLinear
 * @see AdapterProjectionFactory
 */
public abstract class AdapterLinear implements CellularLayer, Named, LayerFeatures {

	/** Seeded random source of the factors that adapter layers start from. */
	private static final Random random = new Random(42);

	/** The human-readable name of this layer, including its form, dimensions and rank. */
	private final String name;

	/** The shape of data arriving at this layer's forward cell. */
	private final TraversalPolicy inputShape;

	/** The shape produced by this layer's forward cell. */
	private final TraversalPolicy outputShape;

	/** The frozen base weight, {@code [out, in]}, shared with the caller. */
	private final PackedCollection baseWeights;

	/** The frozen base bias, {@code [out]}, shared with the caller, or {@code null}. */
	private final PackedCollection baseBias;

	/**
	 * Creates the layer over the caller's base weight and bias.
	 *
	 * @param form what distinguishes this adapter from others of its class, for the layer's name,
	 *             or {@code null} when the class says it all
	 * @param rank the rank of the adapter, for the layer's name
	 * @param inputShape shape of the input (the last dimension is the input size)
	 * @param baseWeights the frozen base weight, {@code [out, in]}
	 * @param baseBias the frozen base bias, {@code [out]}, or {@code null}
	 * @throws IllegalArgumentException if the base weight is not a matrix
	 */
	protected AdapterLinear(String form, int rank, TraversalPolicy inputShape,
							PackedCollection baseWeights, PackedCollection baseBias) {
		if (baseWeights.getShape().getDimensions() != 2) {
			throw new IllegalArgumentException("Base weights must be 2D [outputSize, inputSize]");
		}

		this.baseWeights = baseWeights;
		this.baseBias = baseBias;
		this.inputShape = inputShape;
		this.outputShape = inputShape.replaceDimension(inputShape.getDimensions() - 1, getOutputSize());
		this.name = getClass().getSimpleName() + "[" + (form == null ? "" : form + ", ")
				+ getInputSize() + "->" + getOutputSize() + ", r=" + rank + "]";
	}

	/**
	 * Returns the layer that computes with the base weight and the factors, and that backs the
	 * forward and backward cells of this one.
	 *
	 * @return the delegate, whose weights are {@link #getWeights()}
	 */
	protected abstract CellularLayer getDelegate();

	/**
	 * Returns the trainable factors only. The base weight and bias are never among them, so
	 * training this layer leaves them unchanged.
	 *
	 * @return the trainable factors
	 */
	@Override
	public abstract List<PackedCollection> getWeights();

	/**
	 * Returns the seeded random source every adapter layer draws its initial factors from, so that
	 * adapters built in the same order start from the same factors on every run.
	 *
	 * @return the random source
	 */
	@Override
	public Random getInitializationRandom() { return random; }

	/**
	 * Returns the frozen base weight, which is the caller's.
	 *
	 * @return the base weight, {@code [out, in]}
	 */
	public PackedCollection getBaseWeights() { return baseWeights; }

	/**
	 * Returns the frozen base bias, which is the caller's.
	 *
	 * @return the base bias, or {@code null}
	 */
	public PackedCollection getBaseBias() { return baseBias; }

	/**
	 * Returns the number of values this layer produces from each input vector.
	 *
	 * @return the number of rows of the base weight
	 */
	protected int getOutputSize() { return baseWeights.getShape().length(0); }

	/**
	 * Returns the number of values of each input vector.
	 *
	 * @return the number of columns of the base weight
	 */
	protected int getInputSize() { return baseWeights.getShape().length(1); }

	@Override
	public String getName() { return name; }

	@Override
	public TraversalPolicy getInputShape() { return inputShape.traverseEach(); }

	@Override
	public TraversalPolicy getOutputShape() { return outputShape.traverseEach(); }

	@Override
	public Supplier<Runnable> setup() { return getDelegate().setup(); }

	@Override
	public Cell<PackedCollection> getForward() { return getDelegate().getForward(); }

	@Override
	public Cell<PackedCollection> getBackward() { return getDelegate().getBackward(); }

	@Override
	public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
		getDelegate().setParameterUpdate(update);
	}

	/**
	 * Sets compute requirements to apply to operations in the delegate layer.
	 *
	 * @param requirements the list of {@link ComputeRequirement} constraints, or {@code null}
	 *                     to use the defaults
	 */
	@Override
	public void setComputeRequirements(List<ComputeRequirement> requirements) {
		getDelegate().setComputeRequirements(requirements);
	}

	@Override
	public String describe() {
		return name + " " + inputShape + "->" + outputShape;
	}
}
