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
import org.almostrealism.layers.DefaultCellularLayer;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Checks the element-wise layers whose definition is one short formula, leaky ReLU, exponentiated
 * sigmoid, inference batch normalization and the addition of a single value, against values worked
 * out from the formula.
 */
public class InferenceLayerValuesTest extends TestSuiteBase {

	/** Positive values pass, negative ones are scaled, and so are their gradients. */
	@Test(timeout = 120000)
	public void leakyReluScalesNegativeValues() {
		assertLayer(leakyRelu(shape(1, 5), 0.2), pack(-2, -0.5, 0, 1.5, 3), -0.4, -0.1, 0, 1.5, 3);
		assertLayer(leakyRelu(shape(1, 1), 0.2), pack(-2), -0.4);

		Model model = new Model(shape(1, 4));
		model.add(leakyRelu(0.2));
		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(pack(-2, -0.5, 1.5, 3).reshape(shape(1, 4)));
			Assert.assertArrayEquals(new double[] {0.2, 0.4, 3, 4},
					compiled.backward(pack(1, 2, 3, 4).reshape(shape(1, 4))).toArray(), 1e-5);
		}
	}

	/** Without a slope there is one ReLU layer, however it is asked for. */
	@Test(timeout = 60000)
	public void leakyReluWithoutSlopeIsTheReluLayer() {
		CellularLayer layer = leakyRelu(shape(1, 5), 0.0);
		Assert.assertEquals(((DefaultCellularLayer) relu(shape(1, 5))).getName(),
				((DefaultCellularLayer) layer).getName());
		assertLayer(layer, pack(-2, -0.5, 0, 1.5, 3), 0, 0, 0, 1.5, 3);
	}

	/** The exponentiated sigmoid approaches its floor and its maximum. */
	@Test(timeout = 120000)
	public void expSigmoidMapsToAnAmplitude() {
		assertLayer(expSigmoid(shape(1, 4), 2.3, 2.0, 1e-7), pack(0, 1, -3, 30),
				0.40612629, 0.97301615, 0.00180256, 2.0000001);
		assertLayer(expSigmoid(shape(1, 1), 2.3, 2.0, 0.5), pack(-60), 0.5);
	}

	/** Each channel uses its own statistics, whichever batch entry it belongs to. */
	@Test(timeout = 120000)
	public void batchNormUsesTheStatisticsOfEachChannel() {
		CellularLayer layer = batchNorm(shape(2, 2, 2), pack(2, 3), pack(0.5, -1),
				pack(1, 2), pack(3.75, 0), 0.25);
		assertLayer(layer, pack(1, 3, 2, 4, -1, 1, 0, 2), 0.5, 2.5, -1, 11, -1.5, 0.5, -13, -1);
	}

	/** Batch normalization needs one value of every parameter for each channel. */
	@Test(timeout = 60000)
	public void batchNormRejectsOtherParameterSizes() {
		Assert.assertThrows(IllegalArgumentException.class, () -> batchNorm(shape(1, 2, 3),
				pack(1, 1), pack(0, 0), pack(0, 0, 0), pack(1, 1), 1e-5));
	}

	/** A single value is added to an input of any shape. */
	@Test(timeout = 120000)
	public void oneValueIsAddedEverywhere() {
		assertLayer(addBroadcast(c(-5.0)).apply(shape(1, 2, 2)), pack(1, 2, 3, 9), -4, -3, -2, 4);
	}

	/**
	 * Runs a layer as a compiled model and compares its output.
	 *
	 * @param layer    the layer
	 * @param input    the input values
	 * @param expected the expected output values
	 */
	private void assertLayer(CellularLayer layer, PackedCollection input, double... expected) {
		Model model = new Model(layer.getInputShape().extentShape());
		model.add(layer);
		try (CompiledModel compiled = model.compile(false)) {
			Assert.assertArrayEquals(expected,
					compiled.forward(input.reshape(layer.getInputShape().extentShape())).toArray(), 1e-5);
		}
	}
}
