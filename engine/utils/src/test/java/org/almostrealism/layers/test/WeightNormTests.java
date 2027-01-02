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

package org.almostrealism.layers.test;

import io.almostrealism.compute.Process;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.ConvolutionLayerFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests that the device-computed weight normalization matches a host-computed reference
 * (W = g * v / ||v|| with per-channel norms), and that the per-channel broadcast used by
 * the learnable snake activation gathers the expected values.
 */
public class WeightNormTests extends TestSuiteBase implements ConvolutionLayerFeatures {

	/**
	 * Tests {@link #weightNorm} against the reference formula: for each leading channel,
	 * every element is scaled by its channel's magnitude over its channel's L2 norm (plus
	 * epsilon), however the dimensions after the leading one are laid out.
	 */
	@Test(timeout = 120000)
	public void weightNormReference() {
		int channels = 4;
		int other = 3;
		int kernel = 5;

		PackedCollection weightG = new PackedCollection(shape(channels, 1, 1));
		rand(weightG.getShape()).add(0.5).into(weightG.traverseEach()).evaluate();

		PackedCollection weightV = new PackedCollection(shape(channels, other, kernel));
		rand(weightV.getShape()).multiply(2.0).add(-1.0).into(weightV.traverseEach()).evaluate();

		PackedCollection standard = new PackedCollection(shape(channels, other, kernel));
		Process.optimized(weightNorm(weightG, weightV, standard)).get().run();

		PackedCollection flat = new PackedCollection(shape(channels, other * kernel));
		Process.optimized(weightNorm(weightG.reshape(shape(channels)), weightV, flat)).get().run();

		int vSize = other * kernel;

		for (int c = 0; c < channels; c++) {
			double normSq = 0.0;
			for (int i = 0; i < vSize; i++) {
				double v = weightV.toDouble(c * vSize + i);
				normSq += v * v;
			}

			double scale = weightG.toDouble(c) / (Math.sqrt(normSq) + 1e-12);

			for (int i = 0; i < vSize; i++) {
				double expected = weightV.toDouble(c * vSize + i) * scale;
				assertEquals(expected, standard.toDouble(c * vSize + i));
				assertEquals(expected, flat.toDouble(c * vSize + i));
			}
		}
	}

	/**
	 * A weight-normalized convolution refuses a bias that does not hold one value per output
	 * channel, both for the pointwise kernel and for a longer one.
	 */
	@Test(timeout = 60000)
	public void mismatchedBiasIsRejected() {
		for (int kernel : new int[] { 1, 3 }) {
			PackedCollection g = new PackedCollection(shape(4, 1, 1)).fill(1.0);
			PackedCollection v = new PackedCollection(shape(4, 2, kernel)).fill(1.0);
			PackedCollection bias = new PackedCollection(shape(3));

			Assert.assertThrows(IllegalArgumentException.class,
					() -> wnConv1d(1, 2, 4, 8, kernel, 1, kernel / 2, g, v, bias));
		}
	}

	/**
	 * Tests the per-channel gather used to broadcast snake activation parameters:
	 * element (b, c, s) of the expanded collection is parameter c.
	 */
	@Test(timeout = 120000)
	public void channelBroadcast() {
		int batch = 2;
		int channels = 5;
		int seqLen = 7;

		PackedCollection alpha = new PackedCollection(shape(channels));
		alpha.randFill();

		PackedCollection expanded = new PackedCollection(shape(batch, channels, seqLen));
		CollectionProducer channelIndex = mod(
				floor(integers(0, batch * channels * seqLen).divide(c((double) seqLen))),
				c((double) channels));
		a(cp(expanded), c(expanded.getShape(), cp(alpha), channelIndex)).get().run();

		for (int b = 0; b < batch; b++) {
			for (int ch = 0; ch < channels; ch++) {
				for (int s = 0; s < seqLen; s++) {
					assertEquals(alpha.toDouble(ch), expanded.valueAt(b, ch, s));
				}
			}
		}
	}
}
