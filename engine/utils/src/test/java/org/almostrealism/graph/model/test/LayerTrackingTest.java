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
import org.almostrealism.layers.DefaultCellularLayer;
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
	/**
	 * The most measurement rounds {@link #testInferenceTrackingPerformance()} takes before it
	 * accepts that inference is slower than training by more than
	 * {@link #INFERENCE_SLOWDOWN_MARGIN}.
	 */
	private static final int MEASUREMENT_ROUNDS = 3;

	/**
	 * How much slower than training, as a fraction of the training time, inference may be in
	 * {@link #testInferenceTrackingPerformance()} and still pass. The modes differ only by the
	 * per-layer "Input Record" copies the inference compile skips (and its memory sharing), which
	 * on Metal costs about as much as it saves, so a difference within this margin is negligible.
	 *
	 * <p>Derived from the run-to-run behaviour of the scaled measurement on a Metal host (Apple
	 * silicon), over 16 runs with the default inference memory sharing: the first-round speedup of
	 * inference over training ranged from -0.5% to -5.0% (mean -3.3%, standard deviation about
	 * 1.2%), with one further round at -11.4% that a retry absorbed. With memory sharing disabled
	 * the range was -1.6% to -6.7%. Over 8 runs of the whole class, the first rounds ranged from
	 * -6.7% to +0.03%; 2 of them missed the margin and passed on their second round. Inference
	 * therefore runs a few percent slower than training on Metal, not only by noise. 5% is the
	 * largest margin allowed for this comparison and the smallest that covers most of that spread.
	 * A 10% slowdown injected into inference failed every round (-8.7% to -16.1%).</p>
	 */
	private static final double INFERENCE_SLOWDOWN_MARGIN = 0.05;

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
	 * Tests inference vs training tracking performance.
	 *
	 * <p>Recording each layer's input for the backward pass is the work a training forward pass
	 * does that an inference forward pass must not. That property is asserted directly, from the
	 * operations each compiled forward pass ran as its {@link OperationProfileNode} recorded them:
	 * the training pass runs one "Input Record" operation per layer and the inference pass none.
	 * Unlike the timing comparison below, this check is deterministic on every backend.</p>
	 *
	 * <p>A single forward pass of this model takes well under a millisecond, far too little to
	 * compare reliably, so each timed sample is a batch of {@code passesPerSample} consecutive
	 * forward passes of one mode, and each mode is timed for {@code samples} such batches: a few
	 * seconds of measured time per mode. The model is not enlarged instead, because the dense
	 * kernels grow quadratically with the layer size while the "Input Record" copies inference
	 * skips grow linearly, so a larger model would dilute the difference being measured.</p>
	 *
	 * <p>Both models are compiled up front and their samples are interleaved, alternating which
	 * mode runs first, so that load from other activity on the machine falls on both modes alike
	 * rather than on whichever block of samples it happens to overlap. Each mode is then
	 * represented by the median of its samples, which a few samples slowed by interference cannot
	 * move.</p>
	 *
	 * <p>Inference passes when it is no slower than training by more than
	 * {@link #INFERENCE_SLOWDOWN_MARGIN}. A machine saturated by other work can still starve one
	 * mode for long enough to move its median, so a round that misses the margin is measured
	 * again, up to {@link #MEASUREMENT_ROUNDS} times in all. A genuine regression, where inference
	 * is meaningfully slower, misses the margin in every round and still fails.</p>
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

		Assert.assertEquals("The training forward pass should record the input of every layer",
				layers, trainingRecords);
		Assert.assertEquals("The inference forward pass should not record the input of any layer",
				0, inferenceRecords);

		double trainingMs = 0;
		double inferenceMs = 0;

		for (int round = 1; round <= MEASUREMENT_ROUNDS; round++) {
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

			trainingMs = median(trainingTimes) / 1_000_000.0;
			inferenceMs = median(inferenceTimes) / 1_000_000.0;
			double speedup = (trainingMs - inferenceMs) / trainingMs * 100.0;

			log("Round " + round + " training mode:  " + String.format("%.3f", trainingMs) +
					" ms (median of " + samples + " samples of " + passesPerSample + " passes, total " +
					String.format("%.2f", Arrays.stream(trainingTimes).sum() / 1e9) + " s)");
			log("Round " + round + " inference mode: " + String.format("%.3f", inferenceMs) +
					" ms (median of " + samples + " samples of " + passesPerSample + " passes, total " +
					String.format("%.2f", Arrays.stream(inferenceTimes).sum() / 1e9) + " s)");
			log("Speedup: " + String.format("%.2f", speedup) + "%");

			if (withinSlowdownMargin(trainingMs, inferenceMs)) break;
		}

		trainingCompiled.destroy();
		inferenceCompiled.destroy();

		try {
			trainingProfile.save("results/layer-tracking-training.xml");
			inferenceProfile.save("results/layer-tracking-inference.xml");
		} catch (Exception e) {
			log("Could not save profiles: " + e.getMessage());
		}

		Assert.assertTrue(
				"Inference mode should not be slower than training mode by more than " +
						String.format("%.1f", INFERENCE_SLOWDOWN_MARGIN * 100.0) + "% (training=" +
						String.format("%.2f", trainingMs) + "ms, inference=" +
						String.format("%.2f", inferenceMs) + "ms)",
				withinSlowdownMargin(trainingMs, inferenceMs));
	}

	/**
	 * Returns whether {@code inferenceMs} is no slower than {@code trainingMs} by more than
	 * {@link #INFERENCE_SLOWDOWN_MARGIN} of {@code trainingMs}.
	 */
	private static boolean withinSlowdownMargin(double trainingMs, double inferenceMs) {
		return inferenceMs <= trainingMs * (1.0 + INFERENCE_SLOWDOWN_MARGIN);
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

	/**
	 * Tests that a tracking layer creates its input buffer only when it is first needed, and that
	 * a destroyed layer returns no input or output instead of creating buffers nothing releases.
	 */
	@Test(timeout = 120000)
	public void testDestroyedLayerCreatesNoTrackingBuffers() {
		CellularLayer created = dense(4, 3).apply(shape(4));
		Assert.assertTrue("dense() should create a DefaultCellularLayer",
				created instanceof DefaultCellularLayer);
		DefaultCellularLayer layer = (DefaultCellularLayer) created;

		layer.setInputTracking(true);
		Assert.assertTrue(layer.isInputTracking());
		Assert.assertNotNull("A tracking layer should provide an input buffer", layer.getInput());
		Assert.assertNotNull("A tracking layer should provide an output buffer", layer.getOutput());

		layer.destroy();
		Assert.assertFalse("A destroyed layer should not track its input", layer.isInputTracking());
		Assert.assertNull("A destroyed layer should not create an input buffer", layer.getInput());
		Assert.assertNull("A destroyed layer should not create an output buffer", layer.getOutput());
	}

	/**
	 * Tests that turning input tracking off releases the input buffer and provides none, and that
	 * turning it on again provides a new buffer, which is kept until tracking is turned off.
	 */
	@Test(timeout = 120000)
	public void testInputBufferFollowsTracking() {
		DefaultCellularLayer layer = (DefaultCellularLayer) dense(4, 3).apply(shape(4));

		try {
			layer.setInputTracking(true);
			PackedCollection first = layer.getInput();
			Assert.assertEquals(shape(4).getTotalSize(), first.getMemLength());
			Assert.assertSame("The input buffer should be created once", first, layer.getInput());

			layer.setInputTracking(false);
			Assert.assertTrue("The input buffer should be released", first.isDestroyed());
			Assert.assertNull("An untracked layer should not provide an input buffer", layer.getInput());

			layer.setInputTracking(true);
			PackedCollection second = layer.getInput();
			Assert.assertNotSame("A released input buffer should be replaced", first, second);
			Assert.assertFalse("The new input buffer should have memory", second.isDestroyed());
		} finally {
			layer.destroy();
		}
	}

	/** Initializing a layer again for inputs of another shape records them in a buffer of that shape. */
	@Test(timeout = 60000)
	public void testInitializedAgainRecordsNewShape() {
		DefaultCellularLayer layer = (DefaultCellularLayer) dense(4, 3).apply(shape(4));

		try {
			layer.init(shape(4), true, true);
			PackedCollection previous = layer.getInput();
			Assert.assertEquals(shape(4), previous.getShape());

			layer.init(shape(2, 4), true, true);
			Assert.assertEquals(shape(2, 4), layer.getInput().getShape());
			Assert.assertTrue("The buffer of the previous shape was kept", previous.isDestroyed());
		} finally {
			layer.destroy();
		}
	}
}
