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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.layers.LoRALinear;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.MeanSquaredError;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Random;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Tests for the {@link LoRALinear} layer implementation.
 */
public class LoRALinearTests extends TestSuiteBase implements LayerFeatures {

	/** Tolerance for floating-point comparisons. */
	private static final double TOLERANCE = 1e-4;
	/** Random generator for deterministic test data. */
	private static final Random random = new Random(42);

	/**
	 * Test that LoRA layer with zero-initialized B matrix produces same output as base layer.
	 * Since B is initialized to zeros, the LoRA contribution should be zero initially.
	 */
	@Test(timeout = 60000)
	public void testZeroInitializationPreservesBaseOutput() {
		int batchSize = 2;
		int inputSize = 64;
		int outputSize = 32;
		int rank = 8;

		PackedCollection baseWeights = new PackedCollection(shape(outputSize, inputSize));
		randn(baseWeights.getShape(), random).multiply(0.1).into(baseWeights.traverseEach()).evaluate();

		PackedCollection baseBias = new PackedCollection(shape(outputSize));
		randn(baseBias.getShape(), random).multiply(0.01).into(baseBias.traverseEach()).evaluate();

		LoRALinear loraLayer = new LoRALinear(
				shape(batchSize, inputSize),
				baseWeights, baseBias,
				rank, 16.0
		);

		CellularLayer baseLayer = dense(shape(batchSize, inputSize), baseWeights, baseBias, false);

		PackedCollection input = new PackedCollection(shape(batchSize, inputSize));
		input.randnFill(random);

		Model loraModel = new Model(shape(batchSize, inputSize));
		loraModel.add(loraLayer);
		CompiledModel loraCompiled = loraModel.compile();

		Model baseModel = new Model(shape(batchSize, inputSize));
		baseModel.add(baseLayer);
		CompiledModel baseCompiled = baseModel.compile();

		PackedCollection loraOutput = loraCompiled.forward(input);
		PackedCollection baseOutput = baseCompiled.forward(input);

		for (int i = 0; i < loraOutput.getShape().getTotalSize(); i++) {
			double loraVal = loraOutput.toDouble(i);
			double baseVal = baseOutput.toDouble(i);
			Assert.assertEquals("Output mismatch at index " + i, baseVal, loraVal, TOLERANCE);
		}

		log("Zero initialization test passed - LoRA output matches base output");
	}

	/**
	 * Test that LoRA layer produces different output after modifying B matrix.
	 */
	@Test(timeout = 60000)
	public void testNonZeroBProducesDifferentOutput() {
		int batchSize = 2;
		int inputSize = 64;
		int outputSize = 32;
		int rank = 8;

		PackedCollection baseWeights = new PackedCollection(shape(outputSize, inputSize));
		randn(baseWeights.getShape(), random).multiply(0.1).into(baseWeights.traverseEach()).evaluate();

		LoRALinear loraLayer = new LoRALinear(
				shape(batchSize, inputSize),
				baseWeights, null,
				rank, 16.0
		);

		randn(loraLayer.getLoraB().getShape(), random).multiply(0.1)
				.into(loraLayer.getLoraB().traverseEach()).evaluate();

		CellularLayer baseLayer = dense(shape(batchSize, inputSize), baseWeights, null, false);

		PackedCollection input = new PackedCollection(shape(batchSize, inputSize));
		input.randnFill(random);

		Model loraModel = new Model(shape(batchSize, inputSize));
		loraModel.add(loraLayer);
		CompiledModel loraCompiled = loraModel.compile();

		Model baseModel = new Model(shape(batchSize, inputSize));
		baseModel.add(baseLayer);
		CompiledModel baseCompiled = baseModel.compile();

		PackedCollection loraOutput = loraCompiled.forward(input);
		PackedCollection baseOutput = baseCompiled.forward(input);

		boolean anyDifferent = false;
		for (int i = 0; i < loraOutput.getShape().getTotalSize(); i++) {
			double loraVal = loraOutput.toDouble(i);
			double baseVal = baseOutput.toDouble(i);
			if (Math.abs(loraVal - baseVal) > TOLERANCE) {
				anyDifferent = true;
				break;
			}
		}

		Assert.assertTrue("LoRA with non-zero B should produce different output", anyDifferent);
		log("Non-zero B test passed - LoRA produces different output from base");
	}

	/**
	 * Test weight merging produces identical output to LoRA layer.
	 */
	@Test(timeout = 60000)
	public void testWeightMergingCorrectness() {
		int batchSize = 2;
		int inputSize = 64;
		int outputSize = 32;
		int rank = 8;

		PackedCollection baseWeights = new PackedCollection(shape(outputSize, inputSize));
		randn(baseWeights.getShape(), random).multiply(0.1).into(baseWeights.traverseEach()).evaluate();

		PackedCollection baseBias = new PackedCollection(shape(outputSize));
		randn(baseBias.getShape(), random).multiply(0.01).into(baseBias.traverseEach()).evaluate();

		LoRALinear loraLayer = new LoRALinear(
				shape(batchSize, inputSize),
				baseWeights, baseBias,
				rank, 16.0
		);

		randn(loraLayer.getLoraA().getShape(), random).multiply(0.1)
				.into(loraLayer.getLoraA().traverseEach()).evaluate();
		randn(loraLayer.getLoraB().getShape(), random).multiply(0.1)
				.into(loraLayer.getLoraB().traverseEach()).evaluate();

		PackedCollection mergedWeights = loraLayer.mergeWeights().evaluate();

		CellularLayer mergedLayer = dense(shape(batchSize, inputSize), mergedWeights, baseBias, false);

		PackedCollection input = new PackedCollection(shape(batchSize, inputSize));
		input.randnFill(random);

		Model loraModel = new Model(shape(batchSize, inputSize));
		loraModel.add(loraLayer);
		CompiledModel loraCompiled = loraModel.compile();

		Model mergedModel = new Model(shape(batchSize, inputSize));
		mergedModel.add(mergedLayer);
		CompiledModel mergedCompiled = mergedModel.compile();

		PackedCollection loraOutput = loraCompiled.forward(input);
		PackedCollection mergedOutput = mergedCompiled.forward(input);

		for (int i = 0; i < loraOutput.getShape().getTotalSize(); i++) {
			double loraVal = loraOutput.toDouble(i);
			double mergedVal = mergedOutput.toDouble(i);
			Assert.assertEquals("Merged output mismatch at index " + i, loraVal, mergedVal, TOLERANCE);
		}

		log("Weight merging test passed - merged layer produces identical output");
	}

	/**
	 * Test that only LoRA weights are exposed via getWeights().
	 */
	@Test(timeout = 60000)
	public void testOnlyLoraWeightsExposed() {
		int inputSize = 64;
		int outputSize = 32;
		int rank = 8;

		PackedCollection baseWeights = new PackedCollection(shape(outputSize, inputSize));
		PackedCollection baseBias = new PackedCollection(shape(outputSize));

		LoRALinear loraLayer = new LoRALinear(
				shape(1, inputSize),
				baseWeights, baseBias,
				rank, 16.0
		);

		List<PackedCollection> trainableWeights = loraLayer.getWeights();

		Assert.assertEquals("Should have exactly 2 weight sets (A and B)", 2, trainableWeights.size());

		Assert.assertEquals("LoRA A shape mismatch",
				inputSize * rank, trainableWeights.get(0).getShape().getTotalSize());
		Assert.assertEquals("LoRA B shape mismatch",
				rank * outputSize, trainableWeights.get(1).getShape().getTotalSize());

		log("Weight exposure test passed - only LoRA A and B are exposed");
	}

	/**
	 * Test LoRA parameters: rank and alpha.
	 */
	@Test(timeout = 60000)
	public void testLoraParameters() {
		int inputSize = 64;
		int outputSize = 32;
		int rank = 4;
		double alpha = 8.0;

		PackedCollection baseWeights = new PackedCollection(shape(outputSize, inputSize));

		LoRALinear loraLayer = new LoRALinear(
				shape(1, inputSize),
				baseWeights, null,
				rank, alpha
		);

		Assert.assertEquals("Rank mismatch", rank, loraLayer.getRank());
		Assert.assertEquals("Alpha mismatch", alpha, loraLayer.getAlpha(), 0.001);

		Assert.assertEquals("LoRA A should have [inputSize, rank] shape",
				inputSize * rank, loraLayer.getLoraA().getShape().getTotalSize());
		Assert.assertEquals("LoRA B should have [rank, outputSize] shape",
				rank * outputSize, loraLayer.getLoraB().getShape().getTotalSize());

		log("LoRA parameters test passed");
	}

	/**
	 * Test that LoRA can be used in a model that compiles successfully.
	 */
	@Test(timeout = 60000)
	public void testModelCompilation() {
		int batchSize = 4;
		int inputSize = 32;
		int hiddenSize = 64;
		int outputSize = 16;

		PackedCollection weights1 = new PackedCollection(shape(hiddenSize, inputSize));
		randn(weights1.getShape(), random).multiply(0.1).into(weights1.traverseEach()).evaluate();

		PackedCollection weights2 = new PackedCollection(shape(outputSize, hiddenSize));
		randn(weights2.getShape(), random).multiply(0.1).into(weights2.traverseEach()).evaluate();

		LoRALinear lora1 = new LoRALinear(shape(batchSize, inputSize), weights1, null, 4, 8.0);
		LoRALinear lora2 = new LoRALinear(shape(batchSize, hiddenSize), weights2, null, 4, 8.0);

		Model model = new Model(shape(batchSize, inputSize));
		model.add(lora1);
		model.add(relu(shape(batchSize, hiddenSize)));
		model.add(lora2);

		CompiledModel compiled = model.compile();

		PackedCollection input = new PackedCollection(shape(batchSize, inputSize));
		input.randnFill(random);

		PackedCollection output = compiled.forward(input);

		Assert.assertEquals("Output batch size mismatch", batchSize, output.getShape().length(0));
		Assert.assertEquals("Output feature size mismatch", outputSize, output.getShape().length(1));

		log("Model compilation test passed - multi-layer LoRA model compiles and runs");
	}

	/**
	 * Test loading pre-existing LoRA weights (simulating checkpoint loading).
	 */
	@Test(timeout = 60000)
	public void testLoadExistingLoraWeights() {
		int inputSize = 64;
		int outputSize = 32;
		int rank = 8;

		PackedCollection baseWeights = new PackedCollection(shape(outputSize, inputSize));
		randn(baseWeights.getShape(), random).multiply(0.1).into(baseWeights.traverseEach()).evaluate();

		PackedCollection savedLoraA = new PackedCollection(shape(inputSize, rank));
		randn(savedLoraA.getShape(), random).multiply(0.1).into(savedLoraA.traverseEach()).evaluate();

		PackedCollection savedLoraB = new PackedCollection(shape(rank, outputSize));
		randn(savedLoraB.getShape(), random).multiply(0.1).into(savedLoraB.traverseEach()).evaluate();

		LoRALinear loadedLayer = new LoRALinear(
				shape(1, inputSize),
				baseWeights, null,
				rank, 16.0,
				new PackedCollection[]{savedLoraA, savedLoraB}
		);

		for (int i = 0; i < savedLoraA.getShape().getTotalSize(); i++) {
			Assert.assertEquals("LoRA A mismatch at " + i,
					savedLoraA.toDouble(i), loadedLayer.getLoraA().toDouble(i), 1e-10);
		}
		for (int i = 0; i < savedLoraB.getShape().getTotalSize(); i++) {
			Assert.assertEquals("LoRA B mismatch at " + i,
					savedLoraB.toDouble(i), loadedLayer.getLoraB().toDouble(i), 1e-10);
		}

		log("Pre-existing weights loading test passed");
	}

	/**
	 * The forward pass equals {@code W x + b + (alpha / rank) * (x @ A @ B)}, computed here from the
	 * matrices, for shapes in which an axis could be mistaken for another: as many input rows as
	 * outputs, a single input feature, a single output, a single row and a rank of one. The merged
	 * weight {@code W + (alpha / rank) * (A @ B)^T} is checked for the same shapes.
	 */
	@Test(timeout = 120000)
	public void forwardFollowsTheFormulaForAmbiguousShapes() {
		int[][] cases = { { 4, 3, 4, 2 }, { 3, 1, 4, 2 }, { 4, 5, 1, 2 }, { 1, 5, 4, 2 }, { 2, 2, 2, 2 },
				{ 4, 3, 4, 1 }, { 1, 5, 4, 1 }, { 3, 1, 4, 1 }, { 4, 5, 1, 1 } };
		double alpha = 6.0;

		for (int[] sizes : cases) {
			int rows = sizes[0];
			int in = sizes[1];
			int out = sizes[2];
			int rank = sizes[3];
			String label = rows + " rows, " + in + " to " + out + ", rank " + rank;
			PackedCollection weights = new PackedCollection(shape(out, in)).randnFill(random);
			PackedCollection bias = new PackedCollection(shape(out)).randnFill(random);
			PackedCollection a = new PackedCollection(shape(in, rank)).randnFill(random);
			PackedCollection b = new PackedCollection(shape(rank, out)).randnFill(random);
			PackedCollection input = new PackedCollection(shape(rows, in)).randnFill(random);

			Model model = new Model(shape(rows, in));
			LoRALinear layer = new LoRALinear(shape(rows, in), weights, bias, rank, alpha,
					new PackedCollection[] { a, b });
			model.add(layer);
			double[] actual = model.compile().forward(input).toArray(0, rows * out);
			double[] merged = layer.mergeWeights().evaluate().toArray();
			Assert.assertEquals(label, out * in, merged.length);

			double[] w = weights.toArray();
			double[] offsets = bias.toArray();
			double[] down = a.toArray();
			double[] up = b.toArray();
			double[] x = input.toArray();
			for (int r = 0; r < rows; r++) {
				for (int o = 0; o < out; o++) {
					double expected = offsets[o];
					for (int i = 0; i < in; i++) {
						double weight = w[o * in + i];
						for (int k = 0; k < rank; k++) weight += alpha / rank * down[i * rank + k] * up[k * out + o];
						expected += weight * x[r * in + i];
						Assert.assertEquals(label + ", merged weight " + o + ", " + i, weight, merged[o * in + i],
								TOLERANCE * (1.0 + Math.abs(weight)));
					}

					Assert.assertEquals(label + ", row " + r + " output " + o,
							expected, actual[r * out + o], TOLERANCE * (1.0 + Math.abs(expected)));
				}
			}
		}
	}

	/**
	 * Test the toMergedLayer() method creates a functional dense layer.
	 */
	@Test(timeout = 60000)
	public void testToMergedLayer() {
		int batchSize = 2;
		int inputSize = 64;
		int outputSize = 32;
		int rank = 8;

		PackedCollection baseWeights = new PackedCollection(shape(outputSize, inputSize));
		randn(baseWeights.getShape(), random).multiply(0.1).into(baseWeights.traverseEach()).evaluate();

		PackedCollection baseBias = new PackedCollection(shape(outputSize));
		randn(baseBias.getShape(), random).multiply(0.01).into(baseBias.traverseEach()).evaluate();

		LoRALinear loraLayer = new LoRALinear(
				shape(batchSize, inputSize),
				baseWeights, baseBias,
				rank, 16.0
		);

		randn(loraLayer.getLoraA().getShape(), random).multiply(0.1)
				.into(loraLayer.getLoraA().traverseEach()).evaluate();
		randn(loraLayer.getLoraB().getShape(), random).multiply(0.1)
				.into(loraLayer.getLoraB().traverseEach()).evaluate();

		CellularLayer mergedLayer = loraLayer.toMergedLayer();

		PackedCollection input = new PackedCollection(shape(batchSize, inputSize));
		input.randnFill(random);

		Model loraModel = new Model(shape(batchSize, inputSize));
		loraModel.add(loraLayer);
		CompiledModel loraCompiled = loraModel.compile();

		Model mergedModel = new Model(shape(batchSize, inputSize));
		mergedModel.add(mergedLayer);
		CompiledModel mergedCompiled = mergedModel.compile();

		PackedCollection loraOutput = loraCompiled.forward(input);
		PackedCollection mergedOutput = mergedCompiled.forward(input);

		for (int i = 0; i < loraOutput.getShape().getTotalSize(); i++) {
			Assert.assertEquals("Merged layer output mismatch at index " + i,
					loraOutput.toDouble(i), mergedOutput.toDouble(i), TOLERANCE);
		}

		log("toMergedLayer() test passed");
	}

	/**
	 * Test shapes are correct throughout the layer.
	 */
	@Test(timeout = 60000)
	public void testShapes() {
		int batchSize = 4;
		int inputSize = 128;
		int outputSize = 64;
		int rank = 16;

		PackedCollection baseWeights = new PackedCollection(shape(outputSize, inputSize));

		LoRALinear loraLayer = new LoRALinear(
				shape(batchSize, inputSize),
				baseWeights, null,
				rank, 32.0
		);

		Assert.assertEquals("Input shape length mismatch", 2, loraLayer.getInputShape().getDimensions());
		Assert.assertEquals("Input batch size mismatch", batchSize, loraLayer.getInputShape().length(0));
		Assert.assertEquals("Input feature size mismatch", inputSize, loraLayer.getInputShape().length(1));

		Assert.assertEquals("Output shape length mismatch", 2, loraLayer.getOutputShape().getDimensions());
		Assert.assertEquals("Output batch size mismatch", batchSize, loraLayer.getOutputShape().length(0));
		Assert.assertEquals("Output feature size mismatch", outputSize, loraLayer.getOutputShape().length(1));

		log("Shape test passed");
	}
}
