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
 * input would show up as a one-pass lag.
 */
public class DefaultLayerRecordingTest extends TestSuiteBase implements ModelTestFeatures {

	/** Inputs for each forward pass, one row of two values per pass. */
	private static final double[][] INPUTS = { { 2.0, 3.0 }, { 4.0, 6.0 }, { 8.0, 12.0 }, { -1.0, 0.0 } };

	/** Expected {@code 0.5 * x0 - 0.25 * x1 + 0.1} for each row of {@link #INPUTS}. */
	private static final double[] EXPECTED = { 0.35, 0.6, 1.1, -0.4 };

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
	 * Compiles a {@code dense(2, 1)} model with weights (0.5, -0.25) and bias 0.1
	 * with backpropagation (the configuration that records layer inputs) under the
	 * current recording mode and runs one forward pass per row of
	 * {@link #INPUTS}, reusing the same input buffer for every pass.
	 *
	 * @return the forward output of each pass, in order
	 */
	private double[] denseForward() {
		Model model = new Model(shape(2));
		model.add(dense(pack(0.5, -0.25).reshape(shape(1, 2)), pack(0.1)));

		CompiledModel compiled = model.compile(true);

		try {
			PackedCollection input = new PackedCollection(shape(2));
			double[] results = new double[INPUTS.length];

			for (int i = 0; i < INPUTS.length; i++) {
				input.set(0, INPUTS[i]);
				results[i] = compiled.forward(input).toDouble(0);
			}

			return results;
		} finally {
			compiled.destroy();
		}
	}
}
