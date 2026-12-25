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

package org.almostrealism.persist.assets;

import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.List;

/**
 * A {@link GgmlType#MXFP4} tensor in the arrangement safetensors checkpoints publish it in, as
 * gpt-oss stores its expert weights: the scales and the packed codes of the blocks as two
 * separate tensors of byte values, rather than interleaved blocks of a GGUF file.
 * <ul>
 *   <li>{@code scales}, {@code [..., groups]}: the exponent byte {@code e} of each block, which is
 *       the type's {@code e} plane as it is stored;</li>
 *   <li>{@code blocks}, {@code [..., groups, 16]}: byte {@code j} of a block holds code
 *       {@code 2j} in its low four bits and code {@code 2j + 1} in its high four bits.</li>
 * </ul>
 * <p>The codes are split from their bytes on the device, by {@link #expand}, so the type's own
 * {@link GgmlType#dequantize} combines them with the scales: the format's arithmetic is that of
 * {@link GgmlType#MXFP4}, whichever arrangement the tensor was stored in. The tensor's shape is
 * that of the scales with the last axis widened to the {@value #BLOCK_SIZE} values of each
 * block.</p>
 *
 * <p>Like every {@link BlockQuantizedTensor}, the tensor holds its two collections as its planes
 * and destroying it releases them; a tensor built over the collections of a dictionary that owns
 * them is read, not destroyed.</p>
 */
public class Mxfp4Tensor extends BlockQuantizedTensor {
	/** The number of values that share one scale. */
	public static final int BLOCK_SIZE = 32;

	/** The number of bytes holding one block's codes. */
	public static final int BLOCK_BYTES = BLOCK_SIZE / 2;

	/** The position of the codes among the type's planes. */
	private static final int CODES = 1;

	/**
	 * Creates the tensor over its packed codes and scales.
	 *
	 * @param blocks the packed codes, {@code [..., groups, 16]}
	 * @param scales the scale exponents, {@code [..., groups]}
	 * @throws IllegalArgumentException if the blocks are not the scales' shape with an axis of
	 *                                  {@value #BLOCK_BYTES} bytes appended: a block of 16 bytes
	 *                                  for each scale
	 */
	public Mxfp4Tensor(PackedCollection blocks, PackedCollection scales) {
		super(GgmlType.MXFP4, decodedShape(scales), List.of(scales,
				Shape.requireShape("MXFP4 blocks", blocks, scales.getShape().appendDimension(BLOCK_BYTES))));
	}

	/**
	 * Returns the shape of the decoded tensor: the shape of the scales with the last axis, the
	 * blocks of a row, widened to the values they hold.
	 *
	 * @param scales the scale exponents, {@code [..., groups]}
	 * @return the decoded shape, {@code [..., groups * 32]}
	 */
	private static TraversalPolicy decodedShape(PackedCollection scales) {
		TraversalPolicy scaleShape = scales.getShape();
		int last = scaleShape.getDimensions() - 1;
		return scaleShape.replaceDimension(last, scaleShape.length(last) * BLOCK_SIZE);
	}

	/**
	 * Expands the scales as every block-quantised tensor does, and splits each byte of the
	 * blocks into its low and then its high code, so that the codes are one value per element
	 * in the order of the tensor's values.
	 *
	 * @param index    the plane's position in {@link GgmlType#getPlanes()} order
	 * @param elements the number of elements in the tensor
	 * @return a producer of shape {@code [elements]}
	 */
	@Override
	protected CollectionProducer expand(int index, int elements) {
		if (index != CODES) return super.expand(index, elements);

		CollectionProducer packed = cp(getPlanes().get(CODES)).reshape(shape(elements / 2, 1));
		CollectionProducer low = packed.mod(16.0);
		CollectionProducer high = floor(packed.divide(c(16.0)));
		return concat(1, low, high).reshape(shape(elements));
	}
}
