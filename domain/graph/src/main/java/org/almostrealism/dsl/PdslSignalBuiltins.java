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

package org.almostrealism.dsl;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.Block;

import java.util.List;
import java.util.function.Function;

import static org.almostrealism.dsl.PdslPrimitiveContext.toDouble;

/**
 * The domain-agnostic built-ins of convolutional signal networks — the leaky and exponentiated
 * sigmoid activations, inference-mode batch normalization, the two halves of a multiband filter
 * bank and frame-wise convolution — kept beside {@link PdslBuiltins}, which consults this library
 * for every name it does not define itself. They are part of the core built-in catalog, available
 * to every program, and documented with it in {@code docs/internals/pdsl-language.md}.
 *
 * <p>Like {@link PdslBuiltins}, the library holds no state: each built-in consumes evaluated
 * arguments and returns a block factory. It reads producer arguments through the
 * {@link PdslBuiltins} that owns it, so there is one conversion rule for every built-in.</p>
 *
 * @see org.almostrealism.layers.SignalLayerFeatures
 */
final class PdslSignalBuiltins implements LayerFeatures {

	/** The library that owns this one, whose producer conversion this library uses. */
	private final PdslBuiltins builtins;

	/**
	 * Creates the library for the {@link PdslBuiltins} that consults it.
	 *
	 * @param builtins the owning library
	 */
	PdslSignalBuiltins(PdslBuiltins builtins) {
		this.builtins = builtins;
	}

	/**
	 * Resolves and executes one of this library's built-ins.
	 *
	 * @param name the function name
	 * @param args the evaluated arguments
	 * @return the block factory, or {@code null} if the name is not one of these built-ins
	 */
	Object call(String name, List<Object> args) {
		switch (name) {
			case "leaky_relu": return callLeakyRelu(args);
			case "exp_sigmoid": return callExpSigmoid(args);
			case "batch_norm": return callBatchNorm(args);
			case "multiband_analysis": return callMultiband(name, args, true);
			case "multiband_synthesis": return callMultiband(name, args, false);
			case "frame_convolve": return callFrameConvolve(args);
			default: return null;
		}
	}

	/**
	 * Builds a leaky ReLU, {@code leaky_relu(slope)}: {@code x} where {@code x >= 0} and
	 * {@code slope * x} elsewhere.
	 *
	 * @param args {@code (slope)}
	 * @return the activation factory
	 * @see LayerFeatures#leakyRelu(double, io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, CellularLayer> callLeakyRelu(List<Object> args) {
		requireCount("leaky_relu", "(slope)", 1, args);
		return leakyRelu(toDouble(args.get(0)));
	}

	/**
	 * Builds the exponentiated sigmoid, {@code exp_sigmoid(power, max_value, threshold)}:
	 * {@code max_value * sigmoid(x)^power + threshold}.
	 *
	 * @param args {@code (power, max_value, threshold)}
	 * @return the activation factory
	 * @see LayerFeatures#expSigmoid(double, double, double, io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, CellularLayer> callExpSigmoid(List<Object> args) {
		requireCount("exp_sigmoid", "(power, max_value, threshold)", 3, args);
		return expSigmoid(toDouble(args.get(0)), toDouble(args.get(1)), toDouble(args.get(2)));
	}

	/**
	 * Builds inference-mode batch normalization over axis 1 of a {@code [batch, channels, ...]}
	 * input, {@code batch_norm(weight, bias, running_mean, running_var, epsilon)}; the weight and
	 * the bias may be {@code null}.
	 *
	 * @param args {@code (weight, bias, running_mean, running_var, epsilon)}
	 * @return the normalization factory
	 * @see LayerFeatures#batchNorm(PackedCollection, PackedCollection, PackedCollection,
	 *      PackedCollection, double, io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, CellularLayer> callBatchNorm(List<Object> args) {
		requireCount("batch_norm", "(weight, bias, running_mean, running_var, epsilon)", 5, args);
		return batchNorm((PackedCollection) args.get(0), (PackedCollection) args.get(1),
				(PackedCollection) args.get(2), (PackedCollection) args.get(3), toDouble(args.get(4)));
	}

	/**
	 * Builds one half of a multiband filter bank from its {@code [bands, taps]} bank:
	 * {@code multiband_analysis(bank)} turns {@code [batch, 1, T]} into
	 * {@code [batch, bands, T / bands]}, and {@code multiband_synthesis(bank)} turns it back.
	 *
	 * @param name     the built-in name, for error messages
	 * @param args     {@code (bank)}
	 * @param analysis whether to build the analysis half rather than the synthesis half
	 * @return a factory that builds the half for the input shape where it is placed
	 * @see org.almostrealism.layers.SignalLayerFeatures#multibandAnalysis
	 * @see org.almostrealism.layers.SignalLayerFeatures#multibandSynthesis
	 */
	private Function<TraversalPolicy, Block> callMultiband(String name, List<Object> args, boolean analysis) {
		requireCount(name, "(bank)", 1, args);
		PackedCollection bank = (PackedCollection) args.get(0);
		return inputShape -> {
			try {
				return analysis ? multibandAnalysis(inputShape, bank) : multibandSynthesis(inputShape, bank);
			} catch (IllegalArgumentException e) {
				throw new PdslParseException(name + "() " + e.getMessage());
			}
		};
	}

	/**
	 * Builds a frame-wise convolution with an operand of the input's shape,
	 * {@code frame_convolve(other)}: every frame (run of the last axis) of the input is convolved
	 * with the same frame of {@code other} and truncated to the frame length.
	 *
	 * @param args {@code (other)}, a collection or producer
	 * @return the convolution factory
	 * @see org.almostrealism.layers.SignalLayerFeatures#frameConvolution
	 */
	private Function<TraversalPolicy, Block> callFrameConvolve(List<Object> args) {
		requireCount("frame_convolve", "(other)", 1, args);
		Function<TraversalPolicy, Block> factory =
				frameConvolution(builtins.normalizeToProducer(args.get(0), null, "frame_convolve() operand"));
		return inputShape -> {
			try {
				return factory.apply(inputShape);
			} catch (IllegalArgumentException e) {
				throw new PdslParseException("frame_convolve() " + e.getMessage());
			}
		};
	}

	/**
	 * Checks a built-in's argument count.
	 *
	 * @param name      the built-in name
	 * @param signature the expected arguments, for the error message
	 * @param count     the expected number of arguments
	 * @param args      the arguments
	 * @throws PdslParseException if the count differs
	 */
	private static void requireCount(String name, String signature, int count, List<Object> args) {
		if (args.size() != count) {
			throw new PdslParseException(name + "() expects " + signature + ", got "
					+ args.size() + " arguments");
		}
	}
}
