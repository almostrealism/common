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

package org.almostrealism.ml.rave;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;

import java.util.Arrays;
import java.util.Map;

/**
 * Shared base of the two halves of a RAVE autoencoder, {@link RaveEncoder} and
 * {@link RaveDecoder}. Both are chains of units described in the PDSL asset {@value #ASSET}; a
 * half reads each unit's weights from a checkpoint in the published naming
 * ({@link RaveConfig#checkpointShapes}), binds them and appends the unit built for the output
 * shape of the one before it, so the lengths every unit produces are those its convolutions
 * compute.
 *
 * @see RaveConfig
 */
public abstract class RaveCodec extends SequentialBlock {

	/** Classpath location of the asset describing the units. */
	protected static final String ASSET = "/pdsl/audio/rave.pdsl";

	/** Published name of the multiband filter bank. */
	protected static final String BANK = "pqmf.hk";

	/** The configuration. */
	protected final RaveConfig config;

	/** The weights, in the published naming. */
	protected final StateDictionary weights;

	/**
	 * Creates a half for the given input shape.
	 *
	 * @param inputShape the shape of the half's input
	 * @param config     the configuration
	 * @param weights    the weights, in the published naming
	 */
	protected RaveCodec(TraversalPolicy inputShape, RaveConfig config, StateDictionary weights) {
		super(inputShape);
		this.config = config;
		this.weights = weights;
	}

	/**
	 * Builds one unit of {@value #ASSET} for the current output shape and appends it.
	 *
	 * @param unit the layer name
	 * @param args the layer's argument bindings
	 */
	protected void addUnit(String unit, Map<String, Object> args) {
		add(buildUnit(unit, getOutputShape(), args));
	}

	/**
	 * Builds one unit of {@value #ASSET} for an input shape.
	 *
	 * @param unit       the layer name
	 * @param inputShape the unit's input shape
	 * @param args       the layer's argument bindings
	 * @return the unit
	 */
	protected Block buildUnit(String unit, TraversalPolicy inputShape, Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(ASSET), unit, inputShape, args);
	}

	/**
	 * Returns the multiband filter bank, {@code [bands, taps]}.
	 *
	 * @return the bank
	 * @throws IllegalArgumentException if the checkpoint's bank does not have one row per band
	 */
	protected PackedCollection bank() {
		PackedCollection bank = weights.require(BANK);
		if (bank.getShape().getDimensions() != 2 || bank.getShape().length(0) != config.getBands()) {
			throw new IllegalArgumentException(BANK + " has shape " + bank.getShape()
					+ " but the configuration has " + config.getBands() + " bands");
		}
		return bank;
	}

	/**
	 * Returns the weight of the convolution stored under {@code prefix}, checked against its
	 * expected shape. An exported checkpoint stores the weight itself as {@code <prefix>.weight};
	 * a training checkpoint stores a weight-normalized convolution as a {@code weight_g}
	 * magnitude per leading channel and a {@code weight_v} direction, which are folded here into
	 * the effective weight {@code g * v / ||v||}, on the device.
	 *
	 * @param prefix the convolution's key prefix
	 * @param shape  the expected weight shape
	 * @return the effective weight
	 * @throws IllegalArgumentException if the stored weight has another shape
	 */
	protected PackedCollection convolution(String prefix, int... shape) {
		PackedCollection weight = weights.containsKey(prefix + ".weight")
				? weights.get(prefix + ".weight")
				: weightNormWeights(weights.require(prefix + ".weight_g"),
						weights.require(prefix + ".weight_v"), shape(shape));
		if (weight.getShape().getTotalSize() != shape(shape).getTotalSize()) {
			throw new IllegalArgumentException(prefix + " has shape " + weight.getShape()
					+ " but " + Arrays.toString(shape) + " is expected");
		}
		return weight.reshape(shape(shape));
	}
}
