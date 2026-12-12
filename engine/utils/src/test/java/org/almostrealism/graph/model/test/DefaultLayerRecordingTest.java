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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.DefaultCellularLayer;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the layer recording mode {@link DefaultCellularLayer} uses by default.
 * Assignment-based recording is the default, so a model compiled without touching
 * {@link DefaultCellularLayer#enableMemoryDataCopy} must record each layer's input
 * and output with kernel assignments and still produce the correct forward output
 * on every pass. That includes the passes after the first, where a stale recorded
 * input would show up as a one-pass lag. The recorded input also feeds the backward
 * pass, so the training tests check that each step's parameter update is computed
 * from that step's own input.
 */
public class DefaultLayerRecordingTest extends TestSuiteBase implements ModelTestFeatures {

	/** Inputs for each forward pass, one row of two values per pass. */
	private static final double[][] INPUTS = { { 2.0, 3.0 }, { 4.0, 6.0 }, { 8.0, 12.0 }, { -1.0, 0.0 } };

	/** Expected {@code 0.5 * x0 - 0.25 * x1 + 0.1} for each row of {@link #INPUTS}. */
	private static final double[] EXPECTED = { 0.35, 0.6, 1.1, -0.4 };

	/** Learning rate of the training tests, applied as plain scaled gradient descent. */
	private static final double LEARNING_RATE = 0.1;

	/**
	 * Expected forward output of each training step for {@link #INPUTS}, when every step
	 * back-propagates an output gradient of 1.0 and so moves each weight by
	 * {@code -LEARNING_RATE * x_i} and the bias by {@code -LEARNING_RATE} before the next step.
	 */
	private static final double[] EXPECTED_TRAINING_OUTPUT = { 0.35, -2.1, -14.7, 0.7 };

	/**
	 * Expected weights and bias {@code (w0, w1, b)} after each training step. A backward pass
	 * that read a stale recorded input would apply the previous step's input instead.
	 */
	private static final double[][] EXPECTED_TRAINING_PARAMETERS = {
			{ 0.3, -0.55, 0.0 }, { -0.1, -1.15, -0.1 }, { -0.9, -2.35, -0.2 }, { -0.8, -2.35, -0.3 } };

	/**
	 * Copy-based recording is opt-in: the default is assignment-based recording.
	 */
	@Test(timeout = 30000)
	public void assignmentRecordingIsDefault() {
		Assert.assertFalse(DefaultCellularLayer.enableMemoryDataCopy);
	}

	/**
	 * A {@code dense(2, 1)} model compiled with the default recording mode produces
	 * the exact forward output for every pass, with a different input on each pass.
	 */
	@Test(timeout = 120000)
	public void denseForwardWithDefaultRecording() {
		double[] results = denseForward();

		for (int i = 0; i < EXPECTED.length; i++) {
			Assert.assertEquals("pass " + (i + 1), EXPECTED[i], results[i], 1e-5);
		}
	}

	/**
	 * Copy-based recording, still available through the flag, produces the same
	 * forward outputs as the default assignment-based recording.
	 */
	@Test(timeout = 120000)
	public void copyRecordingMatchesDefault() {
		double[] assignment = denseForward();

		boolean original = DefaultCellularLayer.enableMemoryDataCopy;
		DefaultCellularLayer.enableMemoryDataCopy = true;

		double[] copy;

		try {
			copy = denseForward();
		} finally {
			DefaultCellularLayer.enableMemoryDataCopy = original;
		}

		Assert.assertArrayEquals(assignment, copy, 1e-5);
		Assert.assertArrayEquals(EXPECTED, copy, 1e-5);
	}

	/**
	 * A {@code dense(2, 1)} model trained with the default recording mode applies, on every
	 * step, the gradient computed from that step's own input, so both the forward outputs and
	 * the updated weights and bias follow the exact gradient descent trajectory.
	 */
	@Test(timeout = 120000)
	public void denseTrainingWithDefaultRecording() {
		double[][] steps = denseTraining();

		for (int i = 0; i < INPUTS.length; i++) {
			Assert.assertEquals("step " + (i + 1) + " output",
					EXPECTED_TRAINING_OUTPUT[i], steps[i][0], 1e-5);
			Assert.assertArrayEquals("step " + (i + 1) + " parameters",
					EXPECTED_TRAINING_PARAMETERS[i],
					new double[] { steps[i][1], steps[i][2], steps[i][3] }, 1e-5);
		}
	}

	/**
	 * Copy-based recording, still available through the flag, follows the same training
	 * trajectory as the default assignment-based recording.
	 */
	@Test(timeout = 120000)
	public void copyRecordingTrainingMatchesDefault() {
		double[][] assignment = denseTraining();

		boolean original = DefaultCellularLayer.enableMemoryDataCopy;
		DefaultCellularLayer.enableMemoryDataCopy = true;

		double[][] copy;

		try {
			copy = denseTraining();
		} finally {
			DefaultCellularLayer.enableMemoryDataCopy = original;
		}

		for (int i = 0; i < INPUTS.length; i++) {
			Assert.assertArrayEquals("step " + (i + 1), assignment[i], copy[i], 1e-5);
		}
	}

	/**
	 * Compiles a {@code dense(2, 1)} model with weights (0.5, -0.25) and bias 0.1
	 * with backpropagation (the configuration that records layer inputs) under the
	 * current recording mode and runs one forward pass per row of
	 * {@link #INPUTS}, reusing the same input buffer for every pass.
	 *
	 * @return the forward output of each pass, in order
	 */
	private double[] denseForward() {
		double[][] steps = runDense(false);
		double[] results = new double[steps.length];

		for (int i = 0; i < steps.length; i++) {
			results[i] = steps[i][0];
		}

		return results;
	}

	/**
	 * Runs the {@code dense(2, 1)} model of {@link #denseForward()} as a training loop: each
	 * forward pass is followed by a backward pass of output gradient 1.0 at
	 * {@link #LEARNING_RATE}.
	 *
	 * @return for each step, the forward output followed by the updated (w0, w1, b)
	 */
	private double[][] denseTraining() {
		return runDense(true);
	}

	/**
	 * Builds and compiles the fixed {@code dense(2, 1)} model under the current recording
	 * mode and runs one pass per row of {@link #INPUTS}, reusing the same input buffer for
	 * every pass and, when {@code train} is set, back-propagating an output gradient of 1.0
	 * after each forward pass.
	 *
	 * @param train whether each forward pass is followed by a backward pass
	 * @return for each pass, the forward output followed by the weights and bias read after it
	 */
	private double[][] runDense(boolean train) {
		try (PackedCollection weightValues = pack(0.5, -0.25);
			 PackedCollection bias = pack(0.1)) {
			PackedCollection weights = weightValues.reshape(shape(1, 2));

			Model model = new Model(shape(2), LEARNING_RATE);
			model.add(dense(weights, bias));

			CompiledModel compiled = model.compile(true);

			try (PackedCollection input = new PackedCollection(shape(2));
				 PackedCollection gradient = pack(1.0)) {
				double[][] results = new double[INPUTS.length][];

				for (int i = 0; i < INPUTS.length; i++) {
					input.set(0, INPUTS[i]);
					double output = compiled.forward(input).toDouble(0);
					if (train) compiled.backward(gradient);

					results[i] = new double[] { output, weights.toDouble(0), weights.toDouble(1), bias.toDouble(0) };
				}

				return results;
			} finally {
				compiled.destroy();
			}
		}
	}
}
