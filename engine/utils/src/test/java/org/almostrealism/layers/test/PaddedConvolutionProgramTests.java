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

package org.almostrealism.layers.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pins the one structure of a padded convolution: {@code convolution1d} and
 * {@code convolution2d} both compose the zero padding into the convolution layer's operator, so
 * a padded convolution of either dimensionality is one layer whose input is the unpadded data.
 * The structure {@code convolution2d} used to build, a pad layer ahead of the convolution layer
 * in a {@link SequentialBlock}, is constructed directly here as the reference it is compared with.
 */
public class PaddedConvolutionProgramTests extends TestSuiteBase
		implements LayerFeatures, CompilationMeasurementFeatures {

	/**
	 * Builds the structure a padded 2-D convolution used to be: a pad layer, then the convolution
	 * of the padded data by the given filters.
	 *
	 * @param inputShape the unpadded input shape {@code (batch, channels, height, width)}
	 * @param filters    the filters
	 * @param biases     the biases
	 * @param padding    the padding of each spatial axis
	 * @return the two-layer block
	 */
	private Block padLayerThenConvolution(TraversalPolicy inputShape, PackedCollection filters,
										  PackedCollection biases, int padding) {
		TraversalPolicy padded = shape(inputShape.length(0), inputShape.length(1),
				inputShape.length(2) + 2 * padding, inputShape.length(3) + 2 * padding);
		int size = filters.getShape().length(2);
		TraversalPolicy outputShape = shape(inputShape.length(0), filters.getShape().length(0),
				padded.length(2) - size + 1, padded.length(3) - size + 1);

		SequentialBlock block = new SequentialBlock(inputShape);
		block.add(pad(inputShape, padded, 0, 0, padding, padding));
		block.add(layer("convolution2d", padded.traverse(1), outputShape.traverse(1),
				convolution2dOperator(padded, filters, biases, 1), List.of(filters, biases)));
		return block;
	}

	/**
	 * Returns a collection of the given shape holding a fixed sequence of values.
	 *
	 * @param shape  the shape
	 * @param offset a phase that makes each collection different
	 * @return the values
	 */
	private PackedCollection values(TraversalPolicy shape, double offset) {
		return sin(integers(0, shape.getTotalSize()).multiply(0.37).add(offset)).reshape(shape).evaluate();
	}

	/** A padded convolution of one or two dimensions is a single layer over the unpadded input. */
	@Test(timeout = 60000)
	public void paddedConvolutionIsOneLayer() {
		TraversalPolicy inputShape = shape(1, 2, 5, 5);
		Block conv2d = convolution2d(inputShape, values(shape(3, 2, 3, 3), 0.1), values(shape(3), 0.2), 1, 1);
		Block conv1d = convolution1d(1, 2, 3, 7, 3, 1, 1,
				values(shape(3, 2, 3), 0.3), values(shape(3), 0.4));

		Assert.assertTrue(conv2d instanceof CellularLayer);
		Assert.assertTrue(conv1d instanceof CellularLayer);
		Assert.assertTrue(inputShape.equalsIgnoreAxis(conv2d.getInputShape()));
		Assert.assertTrue(shape(1, 3, 5, 5).equalsIgnoreAxis(conv2d.getOutputShape()));
		Assert.assertTrue(shape(1, 3, 7).equalsIgnoreAxis(conv1d.getOutputShape()));
	}

	/**
	 * The fused layer and the pad layer followed by the convolution compute the same output, the
	 * border positions (which read padding) included. Their kernels are compared on this fixed
	 * case by generated source size and by the time of a build and run: on the CPU backend both
	 * compile two kernels, and the fused layer's are slightly smaller in total (the pad is
	 * embedded in the convolution's reads rather than materialized by a layer of its own).
	 * The outputs are copied out before the compiled models, the models and the collections the
	 * test supplied to them are released; the layers borrow those collections rather than own them.
	 */
	@Test(timeout = 180000)
	public void fusedPaddingMatchesAPadLayer() {
		TraversalPolicy inputShape = shape(2, 3, 12, 12);
		AtomicReference<CompiledModel> fusedCompiled = new AtomicReference<>();
		AtomicReference<CompiledModel> separateCompiled = new AtomicReference<>();
		Model fused = new Model(inputShape);
		Model separate = new Model(inputShape);

		try (PackedCollection filters = values(shape(4, 3, 3, 3), 0.5);
			 PackedCollection biases = values(shape(4), 0.6);
			 PackedCollection input = values(inputShape, 0.7)) {
			fused.add(convolution2d(inputShape, filters, biases, 1, 1));
			separate.add(padLayerThenConvolution(inputShape, filters, biases, 1));

			CompilationMeasurement one = measureCompilation("padded-conv/fused", () -> {
				fusedCompiled.set(fused.compile(false));
				return fusedCompiled.get().forward(input);
			});
			log(one.summary());
			CompilationMeasurement two = measureCompilation("padded-conv/pad-layer", () -> {
				separateCompiled.set(separate.compile(false));
				return separateCompiled.get().forward(input);
			});
			log(two.summary());

			double[] expected = two.getOutput().toArray();
			double[] actual = one.getOutput().toArray();
			Assert.assertEquals(2 * 4 * 12 * 12, actual.length);
			Assert.assertArrayEquals(expected, actual, 1e-5);
		} finally {
			Destroyable.destroy(fusedCompiled.get());
			Destroyable.destroy(separateCompiled.get());
			fused.destroy();
			separate.destroy();
		}
	}
}
