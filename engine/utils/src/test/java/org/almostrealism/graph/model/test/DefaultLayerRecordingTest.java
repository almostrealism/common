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
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies assignment-based layer recording in {@link DefaultCellularLayer}. A model
 * compiled with backpropagation records each layer's input and output with kernel
 * assignments and must still produce the correct forward output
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

	/** Main input of the composed-layer tests. */
	private static final double[] COMPOSED_INPUT = { 1.0, -2.0, 3.0, 0.5 };

	/** Auxiliary inputs of the composed-layer tests, one row per pass. */
	private static final double[][] AUX_INPUTS = {
			{ 1.0, 2.0, 3.0, 4.0 }, { -1.0, 0.5, 0.0, 2.0 }, { 10.0, -3.0, 1.0, 1.0 } };

	/**
	 * Layer recording is assignment-based: after each forward pass of a {@code dense(2, 1)}
	 * layer compiled with backpropagation, the layer's recorded input holds that pass's input
	 * and its recorded output holds that pass's output.
	 */
	@Test(timeout = 30000)
	public void assignmentRecordingRecordsEachPass() {
		try (PackedCollection weightValues = pack(0.5, -0.25);
			 PackedCollection bias = pack(0.1)) {
			DefaultCellularLayer layer = (DefaultCellularLayer)
					dense(weightValues.reshape(shape(1, 2)), bias).apply(shape(2));

			Model model = new Model(shape(2));
			model.add(layer);
			layer.retainOutput();
			CompiledModel compiled = model.compile(true);

			try (PackedCollection input = new PackedCollection(shape(2))) {
				for (int i = 0; i < INPUTS.length; i++) {
					input.set(0, INPUTS[i]);
					compiled.forward(input);

					Assert.assertArrayEquals("pass " + (i + 1) + " input",
							INPUTS[i], layer.getInput().toArray(), 1e-5);
					Assert.assertEquals("pass " + (i + 1) + " output",
							EXPECTED[i], layer.getOutput().toDouble(0), 1e-5);
				}
			} finally {
				compiled.destroy();
			}
		}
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
	 * A model compiled with backpropagation, which records each layer's input, produces the
	 * same forward outputs as the same model compiled for inference, which records no input.
	 */
	@Test(timeout = 120000)
	public void inputRecordingMatchesInference() {
		double[] recorded = denseForward();
		double[] inference = column(runDense(false, false));

		Assert.assertArrayEquals(recorded, inference, 1e-5);
		Assert.assertArrayEquals(EXPECTED, inference, 1e-5);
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
	 * Every forward output of the training trajectory equals the output of a separately
	 * compiled inference model given the weights and bias the training model held before that
	 * step, so the training model's forward pass never reads a stale recorded input or a
	 * parameter update that has not yet been applied.
	 */
	@Test(timeout = 120000)
	public void trainingForwardMatchesInference() {
		double[][] steps = denseTraining();

		double[] weights = { 0.5, -0.25 };
		double bias = 0.1;

		for (int i = 0; i < INPUTS.length; i++) {
			double expected = inferDense(weights, bias, INPUTS[i]);
			Assert.assertEquals("step " + (i + 1), expected, steps[i][0], 1e-5);
			weights = new double[] { steps[i][1], steps[i][2] };
			bias = steps[i][3];
		}
	}

	/**
	 * A composed layer whose operator reads every element of its auxiliary branch's output
	 * (the sum of the doubled auxiliary input, added to each main element) produces the exact
	 * output on every pass under the default recording mode, with a different auxiliary input
	 * on each pass, so the operator never reads a stale or partially written auxiliary record.
	 */
	@Test(timeout = 120000)
	public void composedAuxiliaryWithDefaultRecording() {
		double[][] results = composedForward();

		for (int i = 0; i < AUX_INPUTS.length; i++) {
			double auxSum = 0.0;
			for (double v : AUX_INPUTS[i]) auxSum += 2.0 * v;

			double[] expected = new double[COMPOSED_INPUT.length];
			for (int j = 0; j < expected.length; j++) expected[j] = COMPOSED_INPUT[j] + auxSum;

			Assert.assertArrayEquals("pass " + (i + 1), expected, results[i], 1e-5);
		}
	}

	/**
	 * The composed model compiled with backpropagation, which records its layers' inputs,
	 * produces the same outputs as the same model compiled for inference.
	 */
	@Test(timeout = 120000)
	public void composedRecordingMatchesInference() {
		double[][] recorded = composedForward();
		double[][] inference = composedForward(false);

		for (int i = 0; i < AUX_INPUTS.length; i++) {
			Assert.assertArrayEquals("pass " + (i + 1), recorded[i], inference[i], 1e-5);
		}
	}

	/**
	 * A layer that reads elements of the previous layer's recorded output written by other
	 * threads (it swaps the two halves of a doubled input) produces the exact output on every
	 * pass under the default recording mode, so the downstream layer never reads a stale or
	 * partially written output record.
	 */
	@Test(timeout = 120000)
	public void downstreamLayerReadsOutputRecordWithDefaultRecording() {
		double[][] results = swapHalvesForward();

		for (int i = 0; i < AUX_INPUTS.length; i++) {
			double[] in = AUX_INPUTS[i];
			double[] expected = { 2.0 * in[2], 2.0 * in[3], 2.0 * in[0], 2.0 * in[1] };
			Assert.assertArrayEquals("pass " + (i + 1), expected, results[i], 1e-5);
		}
	}

	/**
	 * The two-layer model whose second layer reads other elements of the first layer's output
	 * record produces the same outputs when compiled with backpropagation as when compiled for
	 * inference.
	 */
	@Test(timeout = 120000)
	public void downstreamRecordingMatchesInference() {
		double[][] recorded = swapHalvesForward();
		double[][] inference = swapHalvesForward(false);

		for (int i = 0; i < AUX_INPUTS.length; i++) {
			Assert.assertArrayEquals("pass " + (i + 1), recorded[i], inference[i], 1e-5);
		}
	}

	/**
	 * Compiles, with backpropagation, a model of two layers: one that doubles its input and one
	 * that swaps the two halves of the first layer's output, and runs one forward pass per row
	 * of {@link #AUX_INPUTS}, reusing the same input buffer for every pass.
	 *
	 * @return the forward output of each pass, in order
	 */
	private double[][] swapHalvesForward() {
		return swapHalvesForward(true);
	}

	/**
	 * Runs the two-layer model of {@link #swapHalvesForward()}, compiled with or without
	 * backpropagation.
	 *
	 * @param backprop whether to compile with backpropagation, which records layer inputs
	 * @return the forward output of each pass, in order
	 */
	private double[][] swapHalvesForward(boolean backprop) {
		int size = 4;
		int half = size / 2;

		Model model = new Model(shape(size));
		model.add(layer("double", shape(size), shape(size), in -> multiply(in, c(2.0))));
		model.add(layer("swap halves", shape(size), shape(size),
				in -> concat(subset(shape(half), in, half), subset(shape(half), in, 0))));

		CompiledModel compiled = model.compile(backprop);

		try (PackedCollection input = new PackedCollection(shape(size))) {
			double[][] results = new double[AUX_INPUTS.length][];

			for (int i = 0; i < AUX_INPUTS.length; i++) {
				input.set(0, AUX_INPUTS[i]);
				results[i] = compiled.forward(input).toArray();
			}

			return results;
		} finally {
			compiled.destroy();
		}
	}

	/**
	 * Compiles, with backpropagation, a model whose main chain is a composed layer reading an
	 * auxiliary input through a branch that doubles it, with the operator
	 * {@code x + sum(branch output)}, and runs one forward pass per row of {@link #AUX_INPUTS}
	 * with the main input {@link #COMPOSED_INPUT}, reusing the same input buffers for every pass.
	 *
	 * @return the forward output of each pass, in order
	 */
	private double[][] composedForward() {
		return composedForward(true);
	}

	/**
	 * Runs the composed model of {@link #composedForward()}, compiled with or without
	 * backpropagation.
	 *
	 * @param backprop whether to compile with backpropagation, which records layer inputs
	 * @return the forward output of each pass, in order
	 */
	private double[][] composedForward(boolean backprop) {
		int size = COMPOSED_INPUT.length;

		Model model = new Model(shape(size));
		SequentialBlock context = new SequentialBlock(shape(size));
		model.addInput(context);

		SequentialBlock branch = context.branch();
		branch.add(layer("double", shape(size), shape(size), in -> multiply(in, c(2.0))));
		model.add(compose("aux sum", branch,
				(in, other) -> add(in, repeat(size, sum(other)).reshape(size))));

		CompiledModel compiled = model.compile(backprop);

		try (PackedCollection input = new PackedCollection(shape(size));
			 PackedCollection aux = new PackedCollection(shape(size))) {
			input.set(0, COMPOSED_INPUT);
			double[][] results = new double[AUX_INPUTS.length][];

			for (int i = 0; i < AUX_INPUTS.length; i++) {
				aux.set(0, AUX_INPUTS[i]);
				results[i] = compiled.forward(input, aux).toArray();
			}

			return results;
		} finally {
			compiled.destroy();
		}
	}

	/**
	 * Compiles a {@code dense(2, 1)} model with weights (0.5, -0.25) and bias 0.1
	 * with backpropagation (the configuration that records layer inputs) and runs one
	 * forward pass per row of {@link #INPUTS}, reusing the same input buffer for every pass.
	 *
	 * @return the forward output of each pass, in order
	 */
	private double[] denseForward() {
		return column(runDense(false, true));
	}

	/**
	 * Returns the first value of each row.
	 *
	 * @param rows rows as returned by {@link #runDense(boolean, boolean)}
	 * @return the forward output of each pass, in order
	 */
	private static double[] column(double[][] rows) {
		double[] results = new double[rows.length];

		for (int i = 0; i < rows.length; i++) {
			results[i] = rows[i][0];
		}

		return results;
	}

	/**
	 * Compiles a {@code dense(2, 1)} model for inference with the given weights and bias and
	 * runs one forward pass of the given input.
	 *
	 * @param weights the weights {@code (w0, w1)}
	 * @param bias    the bias
	 * @param in      the two input values
	 * @return the forward output
	 */
	private double inferDense(double[] weights, double bias, double[] in) {
		try (PackedCollection weightValues = new PackedCollection(shape(2));
			 PackedCollection biasValue = pack(bias);
			 PackedCollection input = new PackedCollection(shape(2))) {
			weightValues.set(0, weights);
			input.set(0, in);

			Model model = new Model(shape(2));
			model.add(dense(weightValues.reshape(shape(1, 2)), biasValue));

			CompiledModel compiled = model.compile(false);

			try {
				return compiled.forward(input).toDouble(0);
			} finally {
				compiled.destroy();
			}
		}
	}

	/**
	 * Runs the {@code dense(2, 1)} model of {@link #denseForward()} as a training loop: each
	 * forward pass is followed by a backward pass of output gradient 1.0 at
	 * {@link #LEARNING_RATE}.
	 *
	 * @return for each step, the forward output followed by the updated (w0, w1, b)
	 */
	private double[][] denseTraining() {
		return runDense(true, true);
	}

	/**
	 * Builds and compiles the fixed {@code dense(2, 1)} model and runs one pass per row of
	 * {@link #INPUTS}, reusing the same input buffer for every pass and, when {@code train} is
	 * set, back-propagating an output gradient of 1.0 after each forward pass.
	 *
	 * @param train    whether each forward pass is followed by a backward pass
	 * @param backprop whether to compile with backpropagation, which records layer inputs;
	 *                 required when {@code train} is set
	 * @return for each pass, the forward output followed by the weights and bias read after it
	 */
	private double[][] runDense(boolean train, boolean backprop) {
		try (PackedCollection weightValues = pack(0.5, -0.25);
			 PackedCollection bias = pack(0.1)) {
			PackedCollection weights = weightValues.reshape(shape(1, 2));

			Model model = new Model(shape(2), LEARNING_RATE);
			model.add(dense(weights, bias));

			CompiledModel compiled = model.compile(backprop);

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
