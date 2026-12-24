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
import org.almostrealism.collect.PackedCollection;

import java.util.List;

/**
 * The evaluated arguments of a convolution built-in: the weight, with two channel axes and one
 * axis per spatial axis of the convolution, the bias, which a call may leave out, and the
 * integer settings that follow them, such as the stride and padding, and for a transposed
 * convolution its output padding. A call carries the bias exactly when it has one argument more
 * than the weight and the settings alone.
 */
final class PdslConvolutionArguments {
	/** The built-in name, for error messages. */
	private final String name;

	/** The number of spatial axes the convolution slides along: 1 or 2. */
	private final int spatialAxes;

	/** The weight, whose axes give the channel counts and the kernel size. */
	private final PackedCollection weights;

	/** The bias, or {@code null} for a convolution without one. */
	private final PackedCollection bias;

	/** The integer settings, in call order. */
	private final int[] settings;

	/**
	 * Reads a convolution call's arguments.
	 *
	 * @param name         the built-in name, for error messages
	 * @param spatialAxes  the number of spatial axes the convolution slides along
	 * @param args         the evaluated arguments
	 * @param weightLayout the weight's axes, for error messages
	 * @param settingNames the integer settings that follow the weight and the bias, in order
	 * @throws PdslParseException if the argument count fits neither form, or the weight does
	 *                            not have two axes more than the spatial axes
	 */
	PdslConvolutionArguments(String name, int spatialAxes, List<Object> args,
							 String weightLayout, String... settingNames) {
		String settingList = String.join(", ", settingNames);
		if (args.size() != settingNames.length + 1 && args.size() != settingNames.length + 2) {
			throw new PdslParseException(name + "() expects (weight, bias, " + settingList
					+ ") or (weight, " + settingList + "), got " + args.size());
		}

		this.name = name;
		this.spatialAxes = spatialAxes;
		this.weights = (PackedCollection) args.get(0);
		this.bias = args.size() == settingNames.length + 2 ? (PackedCollection) args.get(1) : null;
		this.settings = new int[settingNames.length];
		int first = args.size() - settingNames.length;
		for (int i = 0; i < settings.length; i++) {
			settings[i] = PdslPrimitiveContext.toInt(args.get(first + i));
		}

		if (weights.getShape().getDimensions() != spatialAxes + 2) {
			throw new PdslParseException(name + "() weight must be " + weightLayout
					+ ", got " + weights.getShape());
		}
	}

	/**
	 * Returns the weight, whose axes give the channel counts and the kernel size.
	 *
	 * @return the weight
	 */
	PackedCollection weights() {
		return weights;
	}

	/**
	 * Returns the bias.
	 *
	 * @return the bias, or {@code null} for a convolution without one
	 */
	PackedCollection bias() {
		return bias;
	}

	/**
	 * Returns the weight's length along one axis.
	 *
	 * @param axis the axis
	 * @return the weight's length along {@code axis}
	 */
	int weightLength(int axis) {
		return weights.getShape().length(axis);
	}

	/**
	 * Returns one of the integer settings.
	 *
	 * @param index the setting's position among the settings, in call order
	 * @return the setting
	 */
	int setting(int index) {
		return settings[index];
	}

	/**
	 * Checks a stage's input shape: {@code [batch, channels, length]} for one spatial axis and
	 * {@code [batch, channels, height, width]} for two, with as many channels as the weight
	 * takes.
	 *
	 * @param inputShape the stage's input shape
	 * @param channels   the number of input channels the weight takes
	 * @throws PdslParseException if the shape does not have two axes more than the spatial
	 *                            axes, or its channel count differs
	 */
	void checkInput(TraversalPolicy inputShape, int channels) {
		if (inputShape.getDimensions() != spatialAxes + 2) {
			throw new PdslParseException(name + "() expects a "
					+ (spatialAxes == 1 ? "[batch, channels, length]" : "[batch, channels, height, width]")
					+ " input shape, got " + inputShape);
		}
		if (inputShape.length(1) != channels) {
			throw new PdslParseException(name + "() weight expects " + channels
					+ " input channels but the input shape " + inputShape + " has " + inputShape.length(1));
		}
	}
}
