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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.stream.IntStream;

/**
 * A tensor stored in the MXFP4 format of the Open Compute Project Microscaling (MX) specification,
 * as published checkpoints of mixture-of-experts models (gpt-oss) store their expert weights.
 *
 * <p>Each row of the tensor is divided into blocks of {@link #BLOCK_SIZE} values that share one
 * scale. A value is a 4-bit floating-point number (E2M1: a sign bit, two exponent bits and one
 * mantissa bit), so a block is 16 bytes, and the scale is an 8-bit power-of-two exponent (E8M0,
 * biased by 127). The tensor is held as two collections of byte values:</p>
 * <ul>
 *   <li>{@code blocks}, {@code [..., groups, 16]}: byte {@code j} of a block holds value {@code 2j}
 *       in its low four bits and value {@code 2j + 1} in its high four bits;</li>
 *   <li>{@code scales}, {@code [..., groups]}: the exponent byte {@code e} of each block, whose
 *       values are multiplied by {@code 2^(e - 127)}.</li>
 * </ul>
 * <p>The decoded tensor is {@code [..., groups * 32]}. A four-bit code {@code v} decodes to
 * {@code [0, 0.5, 1, 1.5, 2, 3, 4, 6]} at {@code v mod 8}, negated when {@code v >= 8}.</p>
 *
 * <p>{@link #decoded()} is a producer, so decoding runs on the device as part of whatever graph
 * reads it, or once into a collection when it is evaluated. No value of the tensor is decoded on
 * the host: the two tables the decoding gathers from, the E2M1 code values and the 256 scale
 * factors, are constants of the format that do not depend on any tensor's data.</p>
 */
public class Mxfp4Tensor implements CollectionFeatures {
	/** The number of values that share one scale. */
	public static final int BLOCK_SIZE = 32;

	/** The number of bytes holding one block's values. */
	public static final int BLOCK_BYTES = BLOCK_SIZE / 2;

	/** The exponent bias of a scale byte. */
	public static final int SCALE_BIAS = 127;

	/** The value of each four-bit code, by code. */
	private static final double[] FP4_VALUES = {
			0.0, 0.5, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0,
			-0.0, -0.5, -1.0, -1.5, -2.0, -3.0, -4.0, -6.0
	};

	/**
	 * The factor of each scale byte, {@code 2^(e - 127)} by {@code e}. A table rather than a
	 * device {@code pow}, which is not exact in single precision, keeps every decoded value the
	 * exact power-of-two multiple of its code that the format defines.
	 */
	private static final double[] SCALE_VALUES = IntStream.range(0, 256)
			.mapToDouble(e -> Math.scalb(1.0, e - SCALE_BIAS)).toArray();

	/** The packed values, {@code [..., groups, 16]} byte values. */
	private final PackedCollection blocks;

	/** The shared exponents, {@code [..., groups]} byte values. */
	private final PackedCollection scales;

	/**
	 * Creates the tensor over its packed values and scales.
	 *
	 * @param blocks the packed values, {@code [..., groups, 16]}
	 * @param scales the scale exponents, {@code [..., groups]}
	 * @throws IllegalArgumentException if the blocks do not hold 16 bytes each, or there is not one
	 *                                  scale for every block
	 */
	public Mxfp4Tensor(PackedCollection blocks, PackedCollection scales) {
		TraversalPolicy blockShape = blocks.getShape();
		TraversalPolicy scaleShape = scales.getShape();
		if (blockShape.getDimensions() < 2 || blockShape.length(blockShape.getDimensions() - 1) != BLOCK_BYTES) {
			throw new IllegalArgumentException("MXFP4 blocks must be [..., groups, " + BLOCK_BYTES
					+ "], not " + blockShape);
		}

		boolean matching = scaleShape.getDimensions() == blockShape.getDimensions() - 1;
		for (int axis = 0; matching && axis < scaleShape.getDimensions(); axis++) {
			matching = scaleShape.length(axis) == blockShape.length(axis);
		}

		if (!matching) {
			throw new IllegalArgumentException("MXFP4 scales " + scaleShape
					+ " do not hold one exponent for each block of " + blockShape);
		}

		this.blocks = blocks;
		this.scales = scales;
	}

	/**
	 * Returns the shape of the decoded tensor: the shape of the scales with the last axis, the
	 * blocks of a row, widened to the values they hold.
	 *
	 * @return the decoded shape, {@code [..., groups * 32]}
	 */
	public TraversalPolicy getShape() {
		TraversalPolicy scaleShape = scales.getShape();
		int last = scaleShape.getDimensions() - 1;
		return scaleShape.replaceDimension(last, scaleShape.length(last) * BLOCK_SIZE);
	}

	/**
	 * Returns the producer of the decoded values. Each byte is split into its low and high code
	 * (in that order), each code is looked up in the E2M1 table, and every value of a block is
	 * multiplied by its block's power of two.
	 *
	 * @return the decoded tensor, of shape {@link #getShape()}
	 */
	public CollectionProducer decoded() {
		int count = scales.getShape().getTotalSize();
		int bytes = count * BLOCK_BYTES;
		int values = count * BLOCK_SIZE;

		CollectionProducer packed = cp(blocks).reshape(shape(bytes, 1));
		CollectionProducer high = floor(packed.divide(c(16.0)));
		CollectionProducer low = packed.mod(16.0);
		CollectionProducer codes = concat(1, low, high).reshape(shape(values, 1));
		CollectionProducer magnitudes = rows(shape(values, 1),
				c(shape(FP4_VALUES.length, 1), FP4_VALUES), codes).reshape(shape(count, BLOCK_SIZE));

		CollectionProducer factors = rows(shape(count, 1),
				c(shape(SCALE_VALUES.length, 1), SCALE_VALUES), cp(scales).reshape(shape(count, 1)));
		CollectionProducer blockFactors = repeat(BLOCK_SIZE, factors.reshape(shape(count, 1)).traverse(1))
				.reshape(shape(count, BLOCK_SIZE));
		return magnitudes.multiply(blockFactors).reshape(getShape());
	}
}
