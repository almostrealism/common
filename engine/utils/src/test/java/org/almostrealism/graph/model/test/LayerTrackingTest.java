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

package org.almostrealism.graph.model.test;

import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;

/**
 * Tests for the layer IO tracking mechanism, verifying that inference-mode
 * compilation (backprop=false) correctly eliminates input tracking copies
 * while preserving correct output values.
 */
public class LayerTrackingTest extends TestSuiteBase {
	/** Text in the name of the operation each layer uses to record its forward-pass input. */
	private static final String INPUT_RECORD = "(Input Record)";

	/**
	 * Creates a dense model with two layers.
	 *
	 * @param inputSize Input size
	 * @param hiddenSize Hidden layer size
	 * @param outputSize Output size
	 * @return Created model
	 */
	private Model createDenseModel(int inputSize, int hiddenSize, int outputSize) {
		Model model = new Model(shape(inputSize));
		CellularLayer dense1 = dense(inputSize, hiddenSize).apply(shape(inputSize));
		CellularLayer dense2 = dense(hiddenSize, outputSize).apply(shape(hiddenSize));

		PackedCollection w1 = dense1.getWeights().get(0);
		PackedCollection b1 = dense1.getWeights().get(1);
		PackedCollection w2 = dense2.getWeights().get(0);
		PackedCollection b2 = dense2.getWeights().get(1);

		floor(integers(0, w1.getMemLength()).divide(w1.getShape().length(1)))
				.add(1.0).multiply(0.01).into(w1.traverseEach()).evaluate();
		b1.fill(0.1);
		floor(integers(0, w2.getMemLength()).divide(w2.getShape().length(1)))
				.add(1.0).multiply(0.02).into(w2.traverseEach()).evaluate();
		b2.fill(0.05);

		model.add(dense1);
		model.add(dense2);
		return model;
	}

	/**
	 * Tests that inference mode produces correct output.
	 */
	@Test(timeout = 120000)
	public void testInferenceProducesCorrectOutput() {
		int inputSize = 4;
		int hiddenSize = 3;
		int outputSize = 2;

		Model model = createDenseModel(inputSize, hiddenSize, outputSize);
		CompiledModel compiled = model.compile(false);

		PackedCollection input = new PackedCollection(shape(inputSize));
		integers(0, inputSize).multiply(0.5).add(1.0).into(input.traverseEach()).evaluate();

		PackedCollection output = compiled.forward(input);
		Assert.assertNotNull("Output should not be null", output);
		Assert.assertEquals("Output size should match", outputSize, output.getMemLength());

		for (int i = 0; i < outputSize; i++) {
			Assert.assertFalse("Output should not be NaN",
					Double.isNaN(output.valueAt(i)));
			Assert.assertFalse("Output should not be infinite",
					Double.isInfinite(output.valueAt(i)));
		}

		log("Inference output: " + Arrays.toString(output.toArray(0, outputSize)));
		compiled.destroy();
	}

	/**
	 * Tests that training mode produces correct output.
	 */
	@Test(timeout = 120000)
	public void testTrainingProducesCorrectOutput() {
		int inputSize = 4;
		int hiddenSize = 3;
		int outputSize = 2;

		Model trainingModel = createDenseModel(inputSize, hiddenSize, outputSize);
		CompiledModel trainingCompiled = trainingModel.compile(true);

		PackedCollection input = new PackedCollection(shape(inputSize));
		integers(0, inputSize).multiply(0.5).add(1.0).into(input.traverseEach()).evaluate();

		PackedCollection trainingOutput = trainingCompiled.forward(input);

		log("Training output: " + Arrays.toString(trainingOutput.toArray(0, outputSize)));

		Assert.assertNotNull("Training output should not be null", trainingOutput);
		Assert.assertEquals("Training output size should match", outputSize, trainingOutput.getMemLength());

		for (int i = 0; i < outputSize; i++) {
			Assert.assertFalse("Training output should not be NaN",
					Double.isNaN(trainingOutput.valueAt(i)));
			Assert.assertFalse("Training output should not be infinite",
					Double.isInfinite(trainingOutput.valueAt(i)));
		}

		PackedCollection gradient = pack(0.1, -0.1);
		trainingCompiled.backward(gradient);

		trainingCompiled.destroy();
	}

	/**
	 * Tests that an inference compile drops the per-layer input recording a training compile
	 * performs, and reports how the two modes compare in speed.
	 *
	 * <p>Recording each layer's input for the backward pass is the work a training forward pass
	 * does that an inference forward pass must not. That property is asserted directly, from the
	 * operations each compiled forward pass ran as its {@link OperationProfileNode} recorded them:
	 * the training pass runs one "Input Record" operation per layer and the inference pass none.</p>
	 *
	 * <p>The wall-clock comparison is measured and logged, not asserted. The skipped records are
	 * 512-element copies beside four 512x512 dense kernels; on a GPU backend such as Metal that is
	 * below run-to-run noise, so which mode is faster there says nothing about whether the
	 * recording was dropped. Each timed sample is a batch of {@code passesPerSample} consecutive
	 * forward passes of one mode, the samples of the two modes are interleaved, alternating which
	 * runs first, and each mode is represented by the median of its samples.</p>
	 */
	@Test(timeout = 300000)
	@TestDepth(1)
	public void testInferenceTrackingPerformance() {
		int inputSize = 512;
		int hiddenSize = 512;
		int layers = 4;
		int warmup = 2000;
		int samples = 40;
		int passesPerSample = 150;

		Model trainingModel = new Model(shape(inputSize));
		Model inferenceModel = new Model(shape(inputSize));
		for (int l = 0; l < layers; l++) {
			trainingModel.add(dense(hiddenSize, hiddenSize).apply(shape(hiddenSize)));
			inferenceModel.add(dense(hiddenSize, hiddenSize).apply(shape(hiddenSize)));
		}

		OperationProfileNode trainingProfile = new OperationProfileNode("Training");
		CompiledModel trainingCompiled = trainingModel.compile(true, trainingProfile);

		OperationProfileNode inferenceProfile = new OperationProfileNode("Inference");
		CompiledModel inferenceCompiled = inferenceModel.compile(false, inferenceProfile);

		PackedCollection input = new PackedCollection(shape(inputSize));
		integers(0, inputSize).multiply(0.01).into(input.traverseEach()).evaluate();

		for (int i = 0; i < warmup; i++) {
			trainingCompiled.forward(input);
			inferenceCompiled.forward(input);
		}

		long trainingRecords = trainingProfile.getMetadata().values().stream()
				.filter(detail -> detail.contains(INPUT_RECORD)).count();
		long inferenceRecords = inferenceProfile.getMetadata().values().stream()
				.filter(detail -> detail.contains(INPUT_RECORD)).count();
		log("inputRecordOperations training=" + trainingRecords + " inference=" + inferenceRecords);

		long[] trainingTimes = new long[samples];
		long[] inferenceTimes = new long[samples];
		for (int i = 0; i < samples; i++) {
			if (i % 2 == 0) {
				trainingTimes[i] = timeForward(trainingCompiled, input, passesPerSample);
				inferenceTimes[i] = timeForward(inferenceCompiled, input, passesPerSample);
			} else {
				inferenceTimes[i] = timeForward(inferenceCompiled, input, passesPerSample);
				trainingTimes[i] = timeForward(trainingCompiled, input, passesPerSample);
			}
		}

		double trainingMs = median(trainingTimes) / 1_000_000.0;
		double inferenceMs = median(inferenceTimes) / 1_000_000.0;
		double speedup = (trainingMs - inferenceMs) / trainingMs * 100.0;

		log("Training mode:  " + String.format("%.3f", trainingMs) +
				" ms (median of " + samples + " samples of " + passesPerSample + " passes, total " +
				String.format("%.2f", Arrays.stream(trainingTimes).sum() / 1e9) + " s)");
		log("Inference mode: " + String.format("%.3f", inferenceMs) +
				" ms (median of " + samples + " samples of " + passesPerSample + " passes, total " +
				String.format("%.2f", Arrays.stream(inferenceTimes).sum() / 1e9) + " s)");
		log("Speedup: " + String.format("%.2f", speedup) + "%");

		trainingCompiled.destroy();
		inferenceCompiled.destroy();

		try {
			trainingProfile.save("results/layer-tracking-training.xml");
			inferenceProfile.save("results/layer-tracking-inference.xml");
		} catch (Exception e) {
			log("Could not save profiles: " + e.getMessage());
		}

		Assert.assertEquals("The training forward pass should record the input of every layer",
				layers, trainingRecords);
		Assert.assertEquals("The inference forward pass should not record the input of any layer",
				0, inferenceRecords);
	}

	/** Returns the median of {@code times}. */
	private static double median(long[] times) {
		long[] sorted = times.clone();
		Arrays.sort(sorted);
		int mid = sorted.length / 2;
		return sorted.length % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2.0;
	}

	/**
	 * Returns the wall-clock time, in nanoseconds, of {@code passes} consecutive forward passes
	 * of {@code model}.
	 */
	private static long timeForward(CompiledModel model, PackedCollection input, int passes) {
		long start = System.nanoTime();
		for (int p = 0; p < passes; p++) {
			model.forward(input);
		}
		return System.nanoTime() - start;
	}

	/**
	 * Tests inference operation count is less than training.
	 */
	@Test(timeout = 120000)
	public void testInferenceOperationCount() {
		int inputSize = 8;
		int hiddenSize = 4;
		int outputSize = 2;

		Model trainingModel = createDenseModel(inputSize, hiddenSize, outputSize);
		OperationProfileNode trainingProfile = new OperationProfileNode("Training");
		CompiledModel trainingCompiled = trainingModel.compile(true, trainingProfile);

		PackedCollection input = new PackedCollection(shape(inputSize));
		input.fill(1.0);
		trainingCompiled.forward(input);

		Model inferenceModel = createDenseModel(inputSize, hiddenSize, outputSize);
		OperationProfileNode inferenceProfile = new OperationProfileNode("Inference");
		CompiledModel inferenceCompiled = inferenceModel.compile(false, inferenceProfile);
		inferenceCompiled.forward(input);

		int trainingOps = trainingProfile.getChildren().size();
		int inferenceOps = inferenceProfile.getChildren().size();

		log("Training operation count:  " + trainingOps);
		log("Inference operation count: " + inferenceOps);

		Assert.assertTrue(
				"Inference mode should have fewer operations (training=" +
						trainingOps + ", inference=" + inferenceOps + ")",
				inferenceOps < trainingOps);

		trainingCompiled.destroy();
		inferenceCompiled.destroy();
	}
}
