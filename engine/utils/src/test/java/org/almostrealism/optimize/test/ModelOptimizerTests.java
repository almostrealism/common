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

package org.almostrealism.optimize.test;

import io.almostrealism.relation.Evaluable;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.layers.LoRALinear;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.model.TrainableModel;
import org.almostrealism.optimize.AdamOptimizer;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.LossProvider;
import org.almostrealism.optimize.MeanAbsoluteError;
import org.almostrealism.optimize.MeanSquaredError;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.TrainingProgress;
import org.almostrealism.optimize.TrainingResult;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

/**
 * Tests for {@link ModelOptimizer} training functionality.
 *
 * <p>These tests use synthetic data to verify that training:
 * <ul>
 *   <li>Reduces loss over training epochs</li>
 *   <li>Updates LoRA weights (B matrix should become non-zero)</li>
 *   <li>Properly handles validation and early stopping</li>
 * </ul>
 */
public class ModelOptimizerTests extends TestSuiteBase implements LayerFeatures {

	/** Random number generator for test data generation. */
	private static final Random random = new Random(42);

	/**
	 * Test that training with LoRA reduces loss on a simple regression task.
	 *
	 * <p>This test creates a simple linear model with LoRA adapters, generates
	 * synthetic training data, and verifies that loss decreases after training.
	 */
	@Test(timeout = 60000)
	public void testTrainingReducesLoss() {
		int batchSize = 1;
		int inputSize = 16;
		int outputSize = 8;
		int rank = 4;
		double alpha = 8.0;

		// Create base weights (random initialization)
		PackedCollection baseWeights = new PackedCollection(shape(outputSize, inputSize));
		randn(baseWeights.getShape(), random).multiply(0.1).into(baseWeights.traverseEach()).evaluate();

		// Create a LoRA layer
		LoRALinear loraLayer = new LoRALinear(
				shape(batchSize, inputSize),
				baseWeights,
				null,  // No bias
				rank, alpha
		);

		// Build a simple model
		Model model = new Model(shape(batchSize, inputSize), 1e-3);
		model.add(loraLayer);

		// Compile with backprop enabled
		CompiledModel compiled = model.compile();

		// Constant target matrix A[j, k] = (j + k) % 3 == 0 ? 0.5 : -0.3; target = A * input
		int am = outputSize * inputSize;
		PackedCollection targetMatrix = c(1.0)
				.subtract(min(floor(integers(0, am).divide(inputSize))
						.add(integers(0, am).mod(inputSize)).mod(3), c(1.0)))
				.multiply(0.8).add(-0.3)
				.reshape(shape(outputSize, inputSize))
				.evaluate();

		List<ValueTarget<PackedCollection>> trainingSamples = new ArrayList<>();
		for (int i = 0; i < 20; i++) {
			PackedCollection input = new PackedCollection(shape(batchSize, inputSize));
			input.randnFill(random);

			PackedCollection target = new PackedCollection(shape(batchSize, outputSize));
			matmul(cp(targetMatrix), cp(input).reshape(shape(inputSize)))
					.into(target.traverseEach()).evaluate();
			trainingSamples.add(ValueTarget.of(input, target));
		}

		Dataset<PackedCollection> trainData = Dataset.of(trainingSamples);

		// Get initial loss before training
		double initialLoss = computeAverageLoss(compiled, trainData);
		log("Initial loss: " + initialLoss);

		// Create optimizer and run training
		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> trainData);
		optimizer.setLossFunction(new MeanSquaredError(shape(batchSize, outputSize).traverseEach()));
		optimizer.setLogFrequency(5);

		TrainingResult result = optimizer.optimize(5);

		// Get final loss after training
		double finalLoss = result.getFinalTrainLoss();
		log("Final loss: " + finalLoss);
		log("Epochs completed: " + result.getEpochsCompleted());
		log("Total steps: " + result.getTotalSteps());

		// Verify loss decreased
		Assert.assertTrue("Loss should decrease after training",
				finalLoss < initialLoss);

		// Verify we completed the expected number of epochs
		Assert.assertEquals("Should complete all epochs", 5, result.getEpochsCompleted());

		log("Training reduces loss test passed");
	}

	/**
	 * Test that LoRA B matrix is updated during training.
	 *
	 * <p>LoRA B matrix is initialized to zeros, so after training it should
	 * contain non-zero values if learning is occurring.
	 */
	@Test(timeout = 60000)
	public void testLoRAWeightsAreUpdated() {
		int batchSize = 1;
		int inputSize = 16;
		int outputSize = 8;
		int rank = 4;
		double alpha = 8.0;

		// Create base weights
		PackedCollection baseWeights = new PackedCollection(shape(outputSize, inputSize));
		randn(baseWeights.getShape(), random).multiply(0.1).into(baseWeights.traverseEach()).evaluate();

		// Create LoRA layer
		LoRALinear loraLayer = new LoRALinear(
				shape(batchSize, inputSize),
				baseWeights,
				null,
				rank, alpha
		);

		// Verify B matrix is initially zero
		PackedCollection loraBBefore = loraLayer.getLoraB();
		double sumBefore = 0;
		for (int i = 0; i < loraBBefore.getShape().getTotalSize(); i++) {
			sumBefore += Math.abs(loraBBefore.toDouble(i));
		}
		Assert.assertEquals("LoRA B should be initialized to zero", 0.0, sumBefore, 1e-10);

		// Build model
		Model model = new Model(shape(batchSize, inputSize), 1e-2);  // Higher LR to see updates
		model.add(loraLayer);
		CompiledModel compiled = model.compile();

		// Generate training data
		List<ValueTarget<PackedCollection>> trainingSamples = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			PackedCollection input = new PackedCollection(shape(batchSize, inputSize));
			input.randnFill(random);

			PackedCollection target = new PackedCollection(shape(batchSize, outputSize));
			randn(target.getShape(), random).multiply(0.5).into(target.traverseEach()).evaluate();
			trainingSamples.add(ValueTarget.of(input, target));
		}

		// Run training
		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(trainingSamples));
		optimizer.setLossFunction(new MeanSquaredError(shape(batchSize, outputSize).traverseEach()));
		optimizer.setLogFrequency(0);  // Disable logging for this test
		optimizer.optimize(3);

		// Check that B matrix has been updated
		PackedCollection loraBAfter = loraLayer.getLoraB();
		double sumAfter = 0;
		for (int i = 0; i < loraBAfter.getShape().getTotalSize(); i++) {
			sumAfter += Math.abs(loraBAfter.toDouble(i));
		}

		log("LoRA B sum before: " + sumBefore);
		log("LoRA B sum after: " + sumAfter);

		Assert.assertTrue("LoRA B should be updated during training",
				sumAfter > 1e-6);

		log("LoRA weights update test passed");
	}

	/**
	 * Test validation loss tracking during training.
	 *
	 * <p>This test verifies that validation loss is properly tracked
	 * and reported in the training result.
	 */
	@Test(timeout = 60000)
	public void testValidationLossTracking() {
		int batchSize = 1;
		int inputSize = 8;
		int outputSize = 4;

		// Create a simple dense layer (no LoRA for this test)
		PackedCollection weights = new PackedCollection(shape(outputSize, inputSize));
		randn(weights.getShape(), random).multiply(0.1).into(weights.traverseEach()).evaluate();

		Model model = new Model(shape(batchSize, inputSize), 1e-3);
		model.add(dense(shape(batchSize, inputSize), weights, null, false));
		CompiledModel compiled = model.compile();

		// Generate training data
		List<ValueTarget<PackedCollection>> trainSamples = new ArrayList<>();
		List<ValueTarget<PackedCollection>> valSamples = new ArrayList<>();

		for (int i = 0; i < 15; i++) {
			PackedCollection input = new PackedCollection(shape(batchSize, inputSize));
			input.randnFill(random);

			PackedCollection target = new PackedCollection(shape(batchSize, outputSize));
			randn(target.getShape(), random).multiply(0.2).into(target.traverseEach()).evaluate();

			if (i < 10) {
				trainSamples.add(ValueTarget.of(input, target));
			} else {
				valSamples.add(ValueTarget.of(input, target));
			}
		}

		// Configure optimizer with validation
		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(trainSamples));
		optimizer.setValidationDataset(() -> Dataset.of(valSamples));
		optimizer.setLossFunction(new MeanSquaredError(shape(batchSize, outputSize).traverseEach()));
		optimizer.setEarlyStoppingPatience(0);  // Disable early stopping
		optimizer.setLogFrequency(0);

		TrainingResult result = optimizer.optimize(5);

		log("Epochs completed: " + result.getEpochsCompleted());
		log("Validation loss history size: " + result.getValidationLossHistory().size());
		log("Best epoch: " + result.getBestEpoch());
		log("Best validation loss: " + result.getBestValidationLoss());

		// Verify validation loss was tracked
		Assert.assertEquals("Should complete 5 epochs", 5, result.getEpochsCompleted());
		Assert.assertEquals("Should have 5 validation loss entries",
				5, result.getValidationLossHistory().size());
		Assert.assertFalse("Final validation loss should not be NaN",
				Double.isNaN(result.getFinalValidationLoss()));
		Assert.assertTrue("Best validation loss should be finite",
				Double.isFinite(result.getBestValidationLoss()));

		log("Validation loss tracking test passed");
	}

	/**
	 * Test TrainingResult metrics calculation.
	 */
	@Test(timeout = 60000)
	public void testTrainingResultMetrics() {
		int batchSize = 1;
		int inputSize = 8;
		int outputSize = 4;

		PackedCollection weights = new PackedCollection(shape(outputSize, inputSize));
		randn(weights.getShape(), random).multiply(0.1).into(weights.traverseEach()).evaluate();

		Model model = new Model(shape(batchSize, inputSize), 1e-3);
		model.add(dense(shape(batchSize, inputSize), weights, null, false));
		CompiledModel compiled = model.compile();

		// Generate training data
		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			PackedCollection input = new PackedCollection(shape(batchSize, inputSize));
			input.randnFill(random);

			PackedCollection target = new PackedCollection(shape(batchSize, outputSize));
			randn(target.getShape(), random).multiply(0.2).into(target.traverseEach()).evaluate();

			samples.add(ValueTarget.of(input, target));
		}

		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(samples));
		optimizer.setLossFunction(new MeanSquaredError(shape(batchSize, outputSize).traverseEach()));
		optimizer.setEarlyStoppingPatience(0);  // Disable early stopping
		optimizer.setLogFrequency(0);

		TrainingResult result = optimizer.optimize(3);

		// Verify metrics
		Assert.assertEquals("Should complete 3 epochs", 3, result.getEpochsCompleted());
		Assert.assertEquals("Should have 3 loss history entries",
				3, result.getTrainLossHistory().size());
		Assert.assertFalse("Should not be early stopped", result.isEarlyStopped());
		Assert.assertTrue("Training time should be positive",
				result.getTrainingTime().toMillis() > 0);
		Assert.assertFalse("Final train loss should not be NaN",
				Double.isNaN(result.getFinalTrainLoss()));

		log("Result: " + result);
		log("Improvement ratio: " + result.getImprovementRatio());

		log("TrainingResult metrics test passed");
	}

	/**
	 * Passes of a {@link CompiledModel} issued as a chain produce exactly what the same passes
	 * produce when each one is waited for. Every forward pass here is issued after a backward pass
	 * that has not been waited for, so it must see that pass's parameter updates, and the input it
	 * records must not overwrite the one the earlier backward pass reads.
	 */
	@Test(timeout = 120000)
	public void chainedPassesMatchBlockingPasses() {
		List<ValueTarget<PackedCollection>> samples = regressionSamples(12);
		Evaluable<PackedCollection> gradient = new MeanSquaredError(shape(3).traverseEach())
				.gradient(cv(shape(3).traverseEach(), 0), cv(shape(3).traverseEach(), 1)).get();

		PackedCollection blockingWeights = initialWeights();
		CompiledModel blocking = denseModel(blockingWeights);
		for (ValueTarget<PackedCollection> sample : samples) {
			PackedCollection out = blocking.forward(sample.getInput());
			blocking.backward(gradient.evaluate(out.each(), sample.getExpectedOutput().each()));
		}

		PackedCollection chainedWeights = initialWeights();
		CompiledModel chained = denseModel(chainedWeights);
		Semaphore pending = null;
		for (ValueTarget<PackedCollection> sample : samples) {
			pending = chained.submitForward(pending, sample.getInput());
			if (pending != null) pending.waitFor();

			PackedCollection grad = gradient.evaluate(chained.getOutput().each(), sample.getExpectedOutput().each());
			pending = chained.submitBackward(pending, grad);
		}

		if (pending != null) pending.waitFor();

		Assert.assertTrue("Training did not change the weights", compare(initialWeights(), blockingWeights) > 1e-4);
		assertEquals(blockingWeights, chainedWeights);
	}

	/**
	 * An epoch of {@link ModelOptimizer} training, which issues the passes of each sample as one
	 * chain, leaves the model with the same parameters, and reports the same loss, as running the
	 * forward pass, the loss and its gradient, and the backward pass of each sample in turn and
	 * waiting for each of them.
	 */
	@Test(timeout = 120000)
	public void optimizerMatchesBlockingTrainingSteps() {
		List<ValueTarget<PackedCollection>> samples = regressionSamples(12);
		MeanSquaredError mse = new MeanSquaredError(shape(3).traverseEach());

		PackedCollection referenceWeights = initialWeights();
		CompiledModel reference = denseModel(referenceWeights);
		double referenceLoss = blockingEpoch(reference, mse, samples);

		PackedCollection trainedWeights = initialWeights();
		ModelOptimizer optimizer = new ModelOptimizer(denseModel(trainedWeights), () -> Dataset.of(samples));
		optimizer.setLossFunction(mse);
		optimizer.setLogFrequency(0);
		TrainingResult result = optimizer.optimize(1);

		assertEquals(referenceLoss / samples.size(), result.getFinalTrainLoss(), 1e-6);
		Assert.assertTrue("Training did not change the weights", compare(initialWeights(), referenceWeights) > 1e-4);
		assertEquals(referenceWeights, trainedWeights);
	}

	/**
	 * {@link ModelOptimizer} has one constructor family for a model it trains, taking a
	 * {@link TrainableModel}: no overload takes a {@link CompiledModel}, so a compiled layer graph
	 * reaches the same constructor as every other trainable model. An optimizer built through the
	 * one-argument constructor from a {@link CompiledModel}, given its dataset afterwards, trains
	 * the model exactly as the blocking reference does.
	 *
	 * @throws NoSuchMethodException if a {@link TrainableModel} constructor is missing
	 */
	@Test(timeout = 120000)
	public void compiledModelTrainsThroughTrainableModelConstructor() throws NoSuchMethodException {
		Assert.assertTrue(Arrays.stream(ModelOptimizer.class.getConstructors())
				.flatMap(c -> Arrays.stream(c.getParameterTypes()))
				.noneMatch(CompiledModel.class::equals));
		Assert.assertNotNull(ModelOptimizer.class.getConstructor(TrainableModel.class));
		Assert.assertNotNull(ModelOptimizer.class.getConstructor(TrainableModel.class, Supplier.class));

		List<ValueTarget<PackedCollection>> samples = regressionSamples(6);
		MeanSquaredError mse = new MeanSquaredError(shape(3).traverseEach());

		PackedCollection referenceWeights = initialWeights();
		double referenceLoss = blockingEpoch(denseModel(referenceWeights), mse, samples);

		PackedCollection trainedWeights = initialWeights();
		ModelOptimizer optimizer = new ModelOptimizer(denseModel(trainedWeights));
		optimizer.setDataset(() -> Dataset.of(samples));
		optimizer.setLossFunction(mse);
		optimizer.setLogFrequency(0);
		TrainingResult result = optimizer.optimize(1);

		assertEquals(referenceLoss / samples.size(), result.getFinalTrainLoss(), 1e-6);
		Assert.assertTrue("Training did not change the weights", compare(initialWeights(), referenceWeights) > 1e-4);
		assertEquals(referenceWeights, trainedWeights);
	}

	/**
	 * {@link TrainingResult#getTotalSteps()} and {@link TrainingProgress#getStep()} count training
	 * steps, one per dataset entry, not epochs: ten entries trained for three epochs are thirty
	 * steps, and the progress reported after each epoch is the number of steps completed so far.
	 */
	@Test(timeout = 120000)
	public void totalStepsCountsDatasetEntriesNotEpochs() {
		List<ValueTarget<PackedCollection>> samples = regressionSamples(10);

		ModelOptimizer optimizer = new ModelOptimizer(denseModel(initialWeights()), () -> Dataset.of(samples));
		optimizer.setLossFunction(new MeanSquaredError(shape(3).traverseEach()));
		optimizer.setLogFrequency(0);

		List<Integer> steps = new ArrayList<>();
		optimizer.setProgressCallback(progress -> steps.add(progress.getStep()));

		TrainingResult result = optimizer.optimize(3);

		Assert.assertFalse("Training stopped early", result.isEarlyStopped());
		Assert.assertEquals(30, result.getTotalSteps());
		Assert.assertEquals(Arrays.asList(10, 20, 30), steps);
	}

	/**
	 * The steps reported by a call to {@link ModelOptimizer#optimize(int)} are that call's own:
	 * a second call on the same optimizer starts counting from zero rather than continuing from
	 * the steps of the first, both in its {@link TrainingResult} and in its progress reports.
	 */
	@Test(timeout = 120000)
	public void totalStepsAreCountedPerOptimizeCall() {
		List<ValueTarget<PackedCollection>> samples = regressionSamples(10);

		ModelOptimizer optimizer = new ModelOptimizer(denseModel(initialWeights()), () -> Dataset.of(samples));
		optimizer.setLossFunction(new MeanSquaredError(shape(3).traverseEach()));
		optimizer.setLogFrequency(0);

		List<Integer> steps = new ArrayList<>();
		optimizer.setProgressCallback(progress -> steps.add(progress.getStep()));

		TrainingResult first = optimizer.optimize(3);
		Assert.assertEquals(30, first.getTotalSteps());

		steps.clear();
		TrainingResult second = optimizer.optimize(2);

		Assert.assertFalse("Training stopped early", second.isEarlyStopped());
		Assert.assertEquals(20, second.getTotalSteps());
		Assert.assertEquals(Arrays.asList(10, 20), steps);
	}

	/**
	 * A loss function set after the optimizer has already trained is the one the next epoch is
	 * trained with: the loss gradient operation compiled for the previous loss function is not
	 * reused. Training one epoch with mean squared error and then one with mean absolute error
	 * leaves the same parameters, and reports the same losses, as running those epochs one pass
	 * at a time.
	 */
	@Test(timeout = 120000)
	public void lossFunctionSetAfterTrainingIsUsed() {
		List<ValueTarget<PackedCollection>> samples = regressionSamples(8);
		MeanSquaredError mse = new MeanSquaredError(shape(3).traverseEach());
		MeanAbsoluteError mae = new MeanAbsoluteError(shape(3).traverseEach());

		PackedCollection referenceWeights = initialWeights();
		CompiledModel reference = denseModel(referenceWeights);
		double referenceMse = blockingEpoch(reference, mse, samples);
		double referenceMae = blockingEpoch(reference, mae, samples);

		PackedCollection trainedWeights = initialWeights();
		ModelOptimizer optimizer = new ModelOptimizer(denseModel(trainedWeights), () -> Dataset.of(samples));
		optimizer.setLossFunction(mse);
		optimizer.setLogFrequency(0);
		TrainingResult first = optimizer.optimize(1);

		optimizer.setLossFunction(mae);
		TrainingResult second = optimizer.optimize(1);

		assertEquals(referenceMse / samples.size(), first.getFinalTrainLoss(), 1e-6);
		assertEquals(referenceMae / samples.size(), second.getFinalTrainLoss(), 1e-6);
		Assert.assertNotEquals(first.getFinalTrainLoss(), second.getFinalTrainLoss(), 1e-6);
		assertEquals(referenceWeights, trainedWeights);
	}

	/**
	 * A compiled model refuses an input whose shape differs from the one it was compiled for,
	 * whether the pass is issued with {@link CompiledModel#submitForward} or run with
	 * {@link CompiledModel#forward}, and the same holds for the gradient of a backward pass.
	 */
	@Test(timeout = 60000)
	public void mismatchedInputShapeIsRejected() {
		CompiledModel model = denseModel(initialWeights());

		assertRejected("submitForward", () -> model.submitForward(null, new PackedCollection(shape(5))));
		assertRejected("forward", () -> model.forward(new PackedCollection(shape(2, 2))));
		assertRejected("submitBackward", () -> model.submitBackward(null, new PackedCollection(shape(4))));

		PackedCollection input = pack(1.0, 2.0, 3.0, 4.0);
		PackedCollection expected = matmul(cp(initialWeights()), cp(input))
				.add(cp(pack(0.05, -0.1, 0.02))).reshape(model.getOutputShape()).evaluate();
		assertEquals(expected, model.forward(input));
	}

	/**
	 * A sample whose loss is undefined is skipped by chained training: its loss gradient is
	 * computed, but no backward pass is issued for it and it does not count toward the average
	 * loss, so the epoch leaves the same parameters, and reports the same loss, as a blocking
	 * epoch over the remaining samples.
	 */
	@Test(timeout = 120000)
	public void undefinedLossSampleIsSkipped() {
		List<ValueTarget<PackedCollection>> samples = regressionSamples(8);
		MeanSquaredError mse = new MeanSquaredError(shape(3).traverseEach());

		PackedCollection referenceWeights = initialWeights();
		double referenceLoss = blockingEpoch(denseModel(referenceWeights), mse, samples);

		PackedCollection nanInput = new PackedCollection(shape(4));
		nanInput.randnFill(random);
		List<ValueTarget<PackedCollection>> withUndefined = new ArrayList<>(samples);
		withUndefined.add(3, ValueTarget.of(nanInput, pack(1.0, Double.NaN, 0.5)));

		PackedCollection trainedWeights = initialWeights();
		ModelOptimizer optimizer = new ModelOptimizer(denseModel(trainedWeights), () -> Dataset.of(withUndefined));
		optimizer.setLossFunction(mse);
		optimizer.setLogFrequency(0);
		TrainingResult result = optimizer.optimize(1);

		assertEquals(referenceLoss / samples.size(), result.getFinalTrainLoss(), 1e-6);
		Assert.assertFalse(Double.isNaN(result.getFinalTrainLoss()));
		assertEquals(referenceWeights, trainedWeights);
	}

	/**
	 * When a sample fails partway through a chained epoch, the failure reaches the caller, and
	 * the backward passes issued for the earlier samples, which were not waited for, have all
	 * completed by then: the parameters equal those of a blocking epoch over the samples before
	 * the failing one.
	 */
	@Test(timeout = 120000)
	public void failureMidEpochSettlesIssuedPasses() {
		List<ValueTarget<PackedCollection>> samples = regressionSamples(6);
		MeanSquaredError mse = new MeanSquaredError(shape(3).traverseEach());

		PackedCollection referenceWeights = initialWeights();
		blockingEpoch(denseModel(referenceWeights), mse, samples);

		List<ValueTarget<PackedCollection>> failing = new ArrayList<>(samples);
		failing.add(ValueTarget.of(new PackedCollection(shape(5)), pack(0.1, 0.2, 0.3)));
		failing.addAll(regressionSamples(2));

		PackedCollection trainedWeights = initialWeights();
		ModelOptimizer optimizer = new ModelOptimizer(denseModel(trainedWeights), () -> Dataset.of(failing));
		optimizer.setLossFunction(mse);
		optimizer.setLogFrequency(0);

		try {
			optimizer.optimize(1);
			Assert.fail("Training accepted an input of the wrong shape");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("shape mismatch"));
		}

		Assert.assertTrue("Training did not change the weights", compare(initialWeights(), referenceWeights) > 1e-4);
		assertEquals(referenceWeights, trainedWeights);
	}

	/**
	 * The expected output of a sample is read in the shape of the model output: a target with the
	 * same number of elements but another shape trains exactly as one of the output's shape, while
	 * a target with a different number of elements is rejected rather than partially read.
	 */
	@Test(timeout = 120000)
	public void expectedOutputIsReadInOutputShape() {
		List<ValueTarget<PackedCollection>> samples = regressionSamples(6);
		MeanSquaredError mse = new MeanSquaredError(shape(3).traverseEach());

		PackedCollection referenceWeights = initialWeights();
		double referenceLoss = blockingEpoch(denseModel(referenceWeights), mse, samples);

		List<ValueTarget<PackedCollection>> reshaped = new ArrayList<>();
		for (ValueTarget<PackedCollection> sample : samples) {
			reshaped.add(ValueTarget.of(sample.getInput(), sample.getExpectedOutput().reshape(shape(1, 3))));
		}

		PackedCollection trainedWeights = initialWeights();
		ModelOptimizer optimizer = new ModelOptimizer(denseModel(trainedWeights), () -> Dataset.of(reshaped));
		optimizer.setLossFunction(mse);
		optimizer.setLogFrequency(0);
		TrainingResult result = optimizer.optimize(1);

		assertEquals(referenceLoss / samples.size(), result.getFinalTrainLoss(), 1e-6);
		assertEquals(referenceWeights, trainedWeights);

		List<ValueTarget<PackedCollection>> oversized = new ArrayList<>();
		oversized.add(ValueTarget.of(samples.get(0).getInput(), pack(0.1, 0.2, 0.3, 0.4)));
		ModelOptimizer rejecting = new ModelOptimizer(denseModel(initialWeights()), () -> Dataset.of(oversized));
		rejecting.setLogFrequency(0);

		try {
			rejecting.optimize(1);
			Assert.fail("Training accepted a target with more elements than the model output");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("does not match collection size"));
		}
	}

	/**
	 * {@link ModelOptimizer#evaluate(Dataset)} computes the loss of each sample from the
	 * {@link LossProvider#loss loss} terms, submitted with the sample's forward pass, and reports
	 * their mean over the dataset: the same value as the mean squared error computed on the host
	 * from the outputs of the model. {@link ModelOptimizer#accuracy} computes the loss the same way,
	 * pushing the same values to the receptor, and passes the model output for each sample to the
	 * validator.
	 */
	@Test(timeout = 120000)
	public void evaluateAveragesLossTerms() {
		List<ValueTarget<PackedCollection>> samples = regressionSamples(6);
		Dataset<PackedCollection> data = Dataset.of(samples);
		CompiledModel model = denseModel(initialWeights());
		double expected = computeAverageLoss(model, data);

		ModelOptimizer optimizer = new ModelOptimizer(model, () -> data);
		optimizer.setLogFrequency(0);
		assertEquals(expected, optimizer.evaluate(data), 1e-6);

		List<Double> losses = new ArrayList<>();
		optimizer.setReceptor(protein -> () -> () -> losses.add(protein.get().evaluate()));
		List<Integer> outputSizes = new ArrayList<>();
		double accuracy = optimizer.accuracy((target, output) -> outputSizes.add(output.getMemLength()));
		Assert.assertEquals(1.0, accuracy, 0.0);
		Assert.assertEquals(Collections.nCopies(samples.size(), 3), outputSizes);
		Assert.assertEquals(samples.size(), losses.size());
		assertEquals(expected, losses.stream().mapToDouble(Double::doubleValue).average().orElse(0), 1e-6);
	}

	/**
	 * {@link ModelOptimizer#accuracy} runs each sample through the model with the sample's
	 * additional inputs, as {@link ModelOptimizer#evaluate(Dataset)} does: for a model whose output
	 * is offset by an auxiliary input, each sample's expected output is the output of the model for
	 * its own auxiliary input, so the validator sees exactly that output and the loss of every
	 * sample is zero. The auxiliary inputs differ between samples, so an output computed without
	 * them would not match.
	 */
	@Test(timeout = 120000)
	public void accuracyUsesSampleArguments() {
		PackedCollection offset = new PackedCollection(shape(3));
		Model model = new Model(shape(4), 1e-2);
		SequentialBlock auxiliary = new SequentialBlock(shape(3));
		model.addInput(auxiliary);
		auxiliary.andThen(into(offset));
		model.add(dense(initialWeights(), pack(0.05, -0.1, 0.02)));
		model.add(layer("offset", shape(3), in -> c(in).add(cp(offset))));
		CompiledModel compiled = model.compile();

		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			PackedCollection input = new PackedCollection(shape(4));
			input.randnFill(random);
			PackedCollection argument = pack(i + 1.0, -2.0 * (i + 1), 3.0 * (i + 1));
			PackedCollection expected = new PackedCollection(shape(3));
			cp(compiled.forward(input, argument)).into(expected.traverseEach()).evaluate();
			samples.add(ValueTarget.<PackedCollection>of(input, expected).withArguments(argument));
		}

		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(samples));
		optimizer.setLogFrequency(0);
		List<Double> losses = new ArrayList<>();
		optimizer.setReceptor(protein -> () -> () -> losses.add(protein.get().evaluate()));

		double accuracy = optimizer.accuracy((target, output) -> compare(target, output) < 1e-5);
		Assert.assertEquals(1.0, accuracy, 0.0);
		Assert.assertEquals(samples.size(), losses.size());
		for (double loss : losses) {
			Assert.assertEquals(0.0, loss, 1e-9);
		}
	}

	/**
	 * A single gradient step is not guaranteed to reduce the loss of the sample it was computed
	 * from. Training a one-parameter model {@code y = w * x} under mean squared error with a
	 * learning rate above {@code 1 / x^2} overshoots on its first step, so the sample's loss rises
	 * after its own update. Training must not abort on that per-sample increase: the run completes
	 * every requested epoch, is not reported as early stopped, and the divergence it produces is
	 * observable through the rising epoch averages.
	 */
	@Test(timeout = 60000)
	public void overshootingStepDoesNotAbortTraining() {
		double x = 2.0;
		double y = 1.0;

		// A learning rate of 0.5 exceeds 1 / x^2 = 0.25, so the first step overshoots the optimum
		PackedCollection weights = pack(0.0).reshape(shape(1, 1));
		Model model = new Model(shape(1), 0.5);
		model.add(dense(shape(1), weights, null, false));

		List<ValueTarget<PackedCollection>> samples =
				Collections.singletonList(ValueTarget.of(pack(x), pack(y)));

		ModelOptimizer optimizer = new ModelOptimizer(model.compile(), () -> Dataset.of(samples));
		optimizer.setLossFunction(new MeanSquaredError(shape(1).traverseEach()));
		optimizer.setLogFrequency(0);

		TrainingResult result = optimizer.optimize(4);

		Assert.assertEquals(4, result.getEpochsCompleted());
		Assert.assertFalse("A per-sample loss increase must not be reported as an early stop",
				result.isEarlyStopped());

		List<Double> history = result.getTrainLossHistory();
		Assert.assertTrue("Divergence is observable through the epoch averages",
				history.get(history.size() - 1) > history.get(0));
	}

	/**
	 * A small {@code dense -> tanh -> dense} regression model trained with {@link AdamOptimizer}
	 * over enough epochs to plateau completes training rather than aborting. Adam mixes earlier
	 * gradients into each step, so near the plateau the first sample's loss routinely rises after
	 * its own update; the run must still finish and report a loss well below its starting value.
	 */
	@Test(timeout = 120000)
	public void adamTrainingCompletesThroughPlateau() {
		int inputSize = 4;
		int hiddenSize = 6;
		int outputSize = 2;

		SequentialBlock block = new SequentialBlock(shape(inputSize));
		block.add(dense(inputSize, hiddenSize));
		block.add(tanh());
		block.add(dense(hiddenSize, outputSize));

		Model model = new Model(shape(inputSize), new AdamOptimizer(0.02, 0.9, 0.999));
		model.add(block);
		CompiledModel compiled = model.compile();

		PackedCollection targetMatrix =
				pack(0.4, -0.2, 0.1, 0.3, -0.1, 0.25, 0.15, -0.35).reshape(shape(outputSize, inputSize));

		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			PackedCollection input = new PackedCollection(shape(inputSize));
			input.randnFill(random);

			PackedCollection target = new PackedCollection(shape(outputSize));
			matmul(cp(targetMatrix), cp(input).reshape(shape(inputSize)))
					.into(target.traverseEach()).evaluate();
			samples.add(ValueTarget.of(input, target));
		}

		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(samples));
		optimizer.setLossFunction(new MeanSquaredError(shape(outputSize).traverseEach()));
		optimizer.setLogFrequency(0);

		TrainingResult result = optimizer.optimize(60);

		List<Double> history = result.getTrainLossHistory();
		Assert.assertFalse(Double.isNaN(result.getFinalTrainLoss()));
		Assert.assertTrue("Adam training should reduce the loss well below its starting value",
				result.getFinalTrainLoss() < history.get(0) * 0.5);
	}

	/**
	 * The opt-in divergence guard acts on the epoch average, not on any single sample, and reports
	 * the stop through the result rather than throwing. With a learning rate that overshoots, the
	 * epoch-average loss rises past the configured threshold, so training stops and the result is
	 * marked as early stopped.
	 */
	@Test(timeout = 60000)
	public void divergenceGuardStopsAndReportsThroughResult() {
		PackedCollection weights = pack(0.0).reshape(shape(1, 1));
		Model model = new Model(shape(1), 0.5);
		model.add(dense(shape(1), weights, null, false));

		List<ValueTarget<PackedCollection>> samples =
				Collections.singletonList(ValueTarget.of(pack(2.0), pack(1.0)));

		ModelOptimizer optimizer = new ModelOptimizer(model.compile(), () -> Dataset.of(samples));
		optimizer.setLossFunction(new MeanSquaredError(shape(1).traverseEach()));
		optimizer.setLogFrequency(0);
		optimizer.setDivergenceThreshold(0.5);

		TrainingResult result = optimizer.optimize(5);

		Assert.assertTrue("The divergence guard must report the stop through the result",
				result.isEarlyStopped());
		Assert.assertEquals(2, result.getEpochsCompleted());
	}

	/**
	 * When validation early stopping ends training, the progress callback still observes the final
	 * epoch: the stop decision is made after the epoch has been reported. With updates disabled the
	 * validation loss never improves, so a patience of one stops training at the second epoch, and
	 * the callback must have seen both epochs.
	 */
	@Test(timeout = 60000)
	public void progressCallbackSeesFinalEpochOnEarlyStop() {
		Model model = new Model(shape(4), ParameterUpdate.disabled());
		model.add(dense(initialWeights(), pack(0.05, -0.1, 0.02)));
		CompiledModel compiled = model.compile();

		List<ValueTarget<PackedCollection>> train = regressionSamples(4);
		List<ValueTarget<PackedCollection>> validation = regressionSamples(3);

		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(train));
		optimizer.setValidationDataset(() -> Dataset.of(validation));
		optimizer.setLossFunction(new MeanSquaredError(shape(3).traverseEach()));
		optimizer.setEarlyStoppingPatience(1);
		optimizer.setLogFrequency(0);

		List<Integer> epochsSeen = new ArrayList<>();
		optimizer.setProgressCallback(progress -> epochsSeen.add(progress.getEpoch()));

		TrainingResult result = optimizer.optimize(5);

		Assert.assertTrue(result.isEarlyStopped());
		Assert.assertEquals("The progress callback must observe the final epoch before stopping",
				Arrays.asList(0, 1), epochsSeen);
	}

	/**
	 * A run stopped by the divergence guard is an early stop, but not a converged one: the result
	 * reports that it diverged, and {@link TrainingResult#converged()} is false, while a run that
	 * stopped because its loss stopped changing is reported as converged and not diverged.
	 */
	@Test(timeout = 60000)
	public void divergedRunIsNotReportedAsConverged() {
		PackedCollection weights = pack(0.0).reshape(shape(1, 1));
		Model model = new Model(shape(1), 0.5);
		model.add(dense(shape(1), weights, null, false));

		List<ValueTarget<PackedCollection>> samples =
				Collections.singletonList(ValueTarget.of(pack(2.0), pack(1.0)));

		ModelOptimizer optimizer = new ModelOptimizer(model.compile(), () -> Dataset.of(samples));
		optimizer.setLossFunction(new MeanSquaredError(shape(1).traverseEach()));
		optimizer.setLogFrequency(0);
		optimizer.setDivergenceThreshold(0.5);

		TrainingResult diverged = optimizer.optimize(5);
		Assert.assertTrue(diverged.isEarlyStopped());
		Assert.assertTrue("The result must report the divergence", diverged.isDiverged());
		Assert.assertFalse("A diverged run must not be reported as converged", diverged.converged());

		Model still = new Model(shape(4), ParameterUpdate.disabled());
		still.add(dense(initialWeights(), pack(0.05, -0.1, 0.02)));
		List<ValueTarget<PackedCollection>> regression = regressionSamples(3);
		ModelOptimizer stillOptimizer = new ModelOptimizer(still.compile(), () -> Dataset.of(regression));
		stillOptimizer.setLogFrequency(0);

		TrainingResult converged = stillOptimizer.optimize(4);
		Assert.assertTrue(converged.isEarlyStopped());
		Assert.assertFalse(converged.isDiverged());
		Assert.assertTrue(converged.converged());
	}

	/**
	 * Accuracy over a dataset with no members is undefined; it is reported where it happens rather
	 * than returned as {@code NaN} for a caller to compare against a threshold.
	 */
	@Test(timeout = 60000)
	public void accuracyOfEmptyDatasetIsRejected() {
		CompiledModel compiled = denseModel(initialWeights());
		ModelOptimizer optimizer = new ModelOptimizer(compiled,
				() -> Dataset.of(new ArrayList<ValueTarget<PackedCollection>>()));
		optimizer.setLogFrequency(0);

		try {
			double accuracy = optimizer.accuracy((expected, output) -> true);
			Assert.fail("Accuracy of an empty dataset was reported as " + accuracy);
		} catch (IllegalStateException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("no members"));
		}
	}

	/**
	 * A validation dataset with no members yields no validation loss, which training must report
	 * where it happens, as it does for a training dataset with no members, instead of recording an
	 * undefined validation loss each epoch and stopping early for want of an improvement.
	 */
	@Test(timeout = 60000)
	public void emptyValidationDatasetIsRejected() {
		CompiledModel compiled = denseModel(initialWeights());
		List<ValueTarget<PackedCollection>> train = regressionSamples(3);

		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(train));
		optimizer.setValidationDataset(() -> Dataset.of(new ArrayList<ValueTarget<PackedCollection>>()));
		optimizer.setEarlyStoppingPatience(1);
		optimizer.setLogFrequency(0);

		try {
			TrainingResult result = optimizer.optimize(3);
			Assert.fail("Training with an empty validation dataset completed " +
					result.getEpochsCompleted() + " epochs with validation losses " +
					result.getValidationLossHistory());
		} catch (IllegalStateException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("validation"));
		}
	}

	/**
	 * A run that stops because the epoch-average loss stopped changing records the early stop rather
	 * than leaving the loop silently. With updates disabled the average loss is identical across
	 * epochs, so training stops at the second epoch with the result marked as early stopped.
	 */
	@Test(timeout = 60000)
	public void convergenceOnEqualLossRecordsEarlyStop() {
		Model model = new Model(shape(4), ParameterUpdate.disabled());
		model.add(dense(initialWeights(), pack(0.05, -0.1, 0.02)));

		List<ValueTarget<PackedCollection>> samples = regressionSamples(5);
		ModelOptimizer optimizer = new ModelOptimizer(model.compile(), () -> Dataset.of(samples));
		optimizer.setLossFunction(new MeanSquaredError(shape(3).traverseEach()));
		optimizer.setLogFrequency(0);

		TrainingResult result = optimizer.optimize(6);

		Assert.assertEquals(2, result.getEpochsCompleted());
		Assert.assertTrue("A converged run that stops must record the early stop",
				result.isEarlyStopped());
	}

	/**
	 * The divergence guard compares epochs within a single {@code optimize} call, never across
	 * calls. The average loss persists on the optimizer between calls, so a guard gated on the
	 * previous loss value would compare the first epoch of a second run against the final epoch of
	 * the first and stop spuriously. Two single-epoch runs, neither of which contains a prior epoch
	 * to diverge from, must therefore both complete without an early stop even though the second
	 * run's loss is higher than the first's.
	 */
	@Test(timeout = 60000)
	public void divergenceGuardDoesNotCompareAcrossRuns() {
		PackedCollection weights = pack(0.0).reshape(shape(1, 1));
		Model model = new Model(shape(1), 0.5);
		model.add(dense(shape(1), weights, null, false));

		List<ValueTarget<PackedCollection>> samples =
				Collections.singletonList(ValueTarget.of(pack(2.0), pack(1.0)));

		ModelOptimizer optimizer = new ModelOptimizer(model.compile(), () -> Dataset.of(samples));
		optimizer.setLossFunction(new MeanSquaredError(shape(1).traverseEach()));
		optimizer.setLogFrequency(0);
		optimizer.setDivergenceThreshold(0.5);

		TrainingResult first = optimizer.optimize(1);
		Assert.assertEquals(1, first.getEpochsCompleted());
		Assert.assertFalse("A single-epoch run has no prior epoch to diverge from",
				first.isEarlyStopped());

		TrainingResult second = optimizer.optimize(1);
		Assert.assertEquals(1, second.getEpochsCompleted());
		Assert.assertTrue("The second run's loss must rise above the first run's final loss",
				second.getFinalTrainLoss() > first.getFinalTrainLoss() + 0.5);
		Assert.assertFalse("The guard must not compare a run's first epoch against an earlier run",
				second.isEarlyStopped());
	}

	/**
	 * Asserts that {@code action}, which issues the named {@code pass}, throws an
	 * {@link IllegalArgumentException}.
	 */
	private void assertRejected(String pass, Runnable action) {
		try {
			action.run();
		} catch (IllegalArgumentException e) {
			return;
		}

		Assert.fail(pass + " accepted an input of the wrong shape");
	}

	/**
	 * Runs one epoch over the samples one pass at a time, waiting for each forward and backward
	 * pass, and returns the total loss of the samples before each was trained on.
	 */
	private double blockingEpoch(CompiledModel model, LossProvider loss, List<ValueTarget<PackedCollection>> samples) {
		Evaluable<PackedCollection> gradient = loss.gradient(
				cv(shape(3).traverseEach(), 0), cv(shape(3).traverseEach(), 1)).get();
		Evaluable<PackedCollection> terms = loss.loss(
				cv(shape(3).traverseEach(), 0), cv(shape(3).traverseEach(), 1)).get();

		double total = 0.0;
		for (ValueTarget<PackedCollection> sample : samples) {
			PackedCollection out = model.forward(sample.getInput());
			PackedCollection grad = gradient.evaluate(out.each(), sample.getExpectedOutput().each());
			total += terms.evaluate(out.each(), sample.getExpectedOutput().each())
					.doubleStream().average().orElse(0);
			model.backward(grad);
		}

		return total;
	}

	/**
	 * Returns fresh weights for {@link #denseModel(PackedCollection)}, the same values every call.
	 */
	private PackedCollection initialWeights() {
		return pack(0.12, -0.31, 0.25, 0.08, -0.17, 0.22, -0.05, 0.41, 0.33, -0.26, 0.14, -0.09)
				.reshape(shape(3, 4));
	}

	/**
	 * Compiles a model of one dense layer from four inputs to three outputs with the given weights.
	 */
	private CompiledModel denseModel(PackedCollection weights) {
		Model model = new Model(shape(4), 1e-2);
		model.add(dense(weights, pack(0.05, -0.1, 0.02)));
		return model.compile();
	}

	/**
	 * Creates regression samples with random inputs of size four and random targets of size three.
	 */
	private List<ValueTarget<PackedCollection>> regressionSamples(int count) {
		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			PackedCollection input = new PackedCollection(shape(4));
			input.randnFill(random);

			PackedCollection target = new PackedCollection(shape(3));
			target.randnFill(random);
			samples.add(ValueTarget.of(input, target));
		}

		return samples;
	}

	/**
	 * Computes average loss over a dataset without training.
	 */
	private double computeAverageLoss(CompiledModel model, Dataset<PackedCollection> data) {
		double totalLoss = 0;
		int count = 0;

		for (ValueTarget<?> target : data) {
			PackedCollection output = model.forward(target.getInput(), target.getArguments());
			PackedCollection expected = target.getExpectedOutput();

			// Compute MSE
			double loss = 0;
			for (int i = 0; i < expected.getShape().getTotalSize(); i++) {
				double diff = output.toDouble(i) - expected.toDouble(i);
				loss += diff * diff;
			}
			loss /= expected.getShape().getTotalSize();

			totalLoss += loss;
			count++;
		}

		return totalLoss / count;
	}
}
