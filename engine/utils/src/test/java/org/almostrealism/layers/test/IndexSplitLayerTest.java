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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.ActivationFeatures;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests the layers whose kernels locate each element by its row, run or channel, at sizes whose
 * single-precision reciprocal is not exact ({@code 41} and {@code 82}): a device that applies a
 * division by such a size as a multiplication by its rounded reciprocal puts the first element of
 * a row in the row before it. Each result is compared with a reference computed on the host.
 */
public class IndexSplitLayerTest extends TestSuiteBase implements LayerFeatures {

	/**
	 * {@link LayerFeatures#sinusoidalPositions(int, int)} with {@code 82} channels, so halves of
	 * {@code 41}, gives every position its own sines in the first half and cosines in the second.
	 */
	@Test(timeout = 60000)
	public void sinusoidalPositionsOfNonPowerOfTwoWidth() {
		int length = 4;
		int channels = 82;
		int half = channels / 2;
		PackedCollection table = sinusoidalPositions(length, channels).evaluate();

		for (int p = 0; p < length; p++) {
			for (int ch = 0; ch < channels; ch++) {
				double frequency = Math.exp((ch % half) * -Math.log(10000.0) / (half - 1));
				double expected = ch < half ? Math.sin(p * frequency) : Math.cos(p * frequency);
				Assert.assertEquals("position " + p + " channel " + ch,
						expected, table.toDouble(p * channels + ch), 1e-4);
			}
		}
	}

	/**
	 * {@link LayerFeatures#repeatEach} with runs of {@code 41} copies each run in order, without
	 * moving the first element of a run into the copy before it.
	 */
	@Test(timeout = 60000)
	public void repeatEachOfNonPowerOfTwoRuns() {
		int size = 41;
		int runs = 3;
		int n = 2;
		PackedCollection input = integers(0, runs * size).reshape(shape(1, runs * size)).evaluate();

		Model model = new Model(shape(1, runs * size));
		model.add(repeatEach(shape(1, runs * size), shape(1, runs * size * n), size, n));
		PackedCollection output = model.compile().forward(input);

		for (int r = 0; r < runs; r++) {
			for (int copy = 0; copy < n; copy++) {
				for (int e = 0; e < size; e++) {
					Assert.assertEquals("run " + r + " copy " + copy + " element " + e,
							r * size + e, output.toDouble((r * n + copy) * size + e), 0.0);
				}
			}
		}
	}

	/**
	 * {@link ActivationFeatures#snake} over sequences of {@code 41} applies each channel's own
	 * alpha and beta to every sample of that channel.
	 */
	@Test(timeout = 60000)
	public void learnableSnakeOfNonPowerOfTwoSequence() {
		int batch = 2;
		int channels = 3;
		int seqLen = 41;
		PackedCollection alpha = pack(0.5, 1.5, 2.5);
		PackedCollection beta = pack(1.0, 2.0, 4.0);

		PackedCollection input = new PackedCollection(shape(batch, channels, seqLen)).randFill();

		Model model = new Model(shape(batch, channels, seqLen));
		model.add(snake(shape(batch, channels, seqLen), alpha, beta));
		PackedCollection output = model.compile().forward(input);

		for (int i = 0; i < batch * channels * seqLen; i++) {
			int ch = (i / seqLen) % channels;
			double x = input.toDouble(i);
			double s = Math.sin(alpha.toDouble(ch) * x);
			Assert.assertEquals("element " + i + " (channel " + ch + ")",
					x + s * s / beta.toDouble(ch), output.toDouble(i), 1e-5);
		}
	}
}
