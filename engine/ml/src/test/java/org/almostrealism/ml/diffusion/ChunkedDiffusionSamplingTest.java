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

package org.almostrealism.ml.diffusion;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.audio.DistributionShift;
import org.almostrealism.ml.audio.PingPongSamplingStrategy;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Tests for {@link DiffusionSampler#sampleChunked}: sampling with a time per chunk of the latent's
 * sequence axis, as chunk-wise autoregressive diffusion does.
 */
public class ChunkedDiffusionSamplingTest extends TestSuiteBase {

	/** Shape of the sampled latent: batch, channels, sequence. */
	private static final TraversalPolicy LATENT = new TraversalPolicy(1, 2, 32);

	/** The velocity of the test model is this multiple of its input. */
	private static final double RATE = 0.5;

	/**
	 * Two chunks on staggered schedules: chunk 0 goes 1, 0.5, 0, 0 and chunk 1 (entering a step
	 * later) goes 1, 1, 0.25, 0. With a model predicting {@code v = RATE * x}, the Euler update of an
	 * element of chunk {@code c} over a step is {@code x * (1 + RATE * (tPrev[c] - t[c]))}, so the
	 * result is the initial noise times the product of those factors, computed here independently.
	 * The model must also receive each chunk's own time at every step, and a chunk whose time does
	 * not change over a step must be left as it is.
	 */
	@Test(timeout = 120000)
	public void eachChunkIsIntegratedByItsOwnTimes() {
		LinearVelocityModel model = new LinearVelocityModel(LATENT);
		FlowMatchingEulerSamplingStrategy strategy = new FlowMatchingEulerSamplingStrategy();
		DiffusionSampler sampler = new DiffusionSampler(model, strategy, 1000, LATENT).setVerbose(false);

		PackedCollection times = PackedCollection.of(
				1.0, 1.0,
				0.5, 1.0,
				0.0, 0.25,
				0.0, 0.0).reshape(new TraversalPolicy(4, 2));
		double[][] reference = { { 1.0, 1.0 }, { 0.5, 1.0 }, { 0.0, 0.25 }, { 0.0, 0.0 } };

		PackedCollection result = sampler.sampleChunked(11L, times, null, null);
		PackedCollection noise = strategy.sampleInitialNoise(LATENT.extent(), new Random(11L));

		double[] factor = { 1.0, 1.0 };
		for (int s = 0; s < 3; s++) {
			for (int c = 0; c < 2; c++) {
				factor[c] *= 1.0 + RATE * (reference[s + 1][c] - reference[s][c]);
			}
		}

		int sequence = LATENT.length(2);
		for (int i = 0; i < LATENT.getTotalSize(); i++) {
			int chunk = (i % sequence) / (sequence / 2);
			assertEquals("element " + i, noise.toDouble(i) * factor[chunk], result.toDouble(i), 1e-5);
		}

		Assert.assertEquals(3, model.times.size());
		for (int s = 0; s < 3; s++) {
			Assert.assertArrayEquals("model times at step " + s, reference[s], model.times.get(s), 1e-6);
		}
	}

	/**
	 * A single chunk following the scalar schedule of the strategy generalizes {@link
	 * DiffusionSampler#sample}: for the deterministic Euler strategy and for the stochastic
	 * ping-pong strategy (whose final step injects no noise), the chunk-wise run reproduces the
	 * scalar run from the same seed.
	 */
	@Test(timeout = 120000)
	public void oneChunkReproducesScalarSampling() {
		PackedCollection times = PackedCollection.of(1.0, 0.75, 0.5, 0.25, 0.0)
				.reshape(new TraversalPolicy(5, 1));

		SamplingStrategy[] strategies = {
				new FlowMatchingEulerSamplingStrategy(),
				new PingPongSamplingStrategy(DistributionShift.identity())
		};

		for (SamplingStrategy strategy : strategies) {
			DiffusionSampler sampler = new DiffusionSampler(new LinearVelocityModel(LATENT), strategy, 1000, LATENT)
					.setNumInferenceSteps(4)
					.setVerbose(false);

			Assert.assertArrayEquals(new double[] { 1.0, 0.75, 0.5, 0.25, 0.0 },
					strategy.getTimesteps(1000, 4, LATENT.length(2)), 1e-12);

			PackedCollection scalar = sampler.sample(5L, null, null);
			PackedCollection chunked = sampler.sampleChunked(5L, times, null, null);

			for (int i = 0; i < LATENT.getTotalSize(); i++) {
				assertEquals(strategy.getClass().getSimpleName() + " element " + i,
						scalar.toDouble(i), chunked.toDouble(i), 1e-5);
			}
		}
	}

	/**
	 * DDIM, whose update looks its schedule up at the training timestep each time stands for, makes
	 * the same step for a time per element as for one time: a single chunk following DDIM's scalar
	 * schedule reproduces the scalar run, and with a second chunk lagging a step behind it on the
	 * same schedule, the leading chunk still follows the scalar run exactly.
	 */
	@Test(timeout = 120000)
	public void ddimChunksFollowTheirOwnSchedules() {
		DDIMSamplingStrategy strategy = new DDIMSamplingStrategy(new DiffusionNoiseScheduler(1000, new Random(1)));
		DiffusionSampler sampler = new DiffusionSampler(new LinearVelocityModel(LATENT), strategy, 1000, LATENT)
				.setNumInferenceSteps(4)
				.setVerbose(false);

		Assert.assertArrayEquals(new double[] { 0.999, 0.666, 0.333, 0.0, -0.001 },
				strategy.getTimesteps(1000, 4, LATENT.length(2)), 1e-12);
		PackedCollection scalar = sampler.sample(3L, null, null);

		PackedCollection oneChunk = PackedCollection.of(0.999, 0.666, 0.333, 0.0, -0.001)
				.reshape(new TraversalPolicy(5, 1));
		PackedCollection chunked = sampler.sampleChunked(3L, oneChunk, null, null);
		for (int i = 0; i < LATENT.getTotalSize(); i++) {
			assertEquals("one chunk element " + i, scalar.toDouble(i), chunked.toDouble(i), 1e-5);
		}

		PackedCollection staggered = PackedCollection.of(
				0.999, 0.999,
				0.666, 0.999,
				0.333, 0.666,
				0.0, 0.333,
				-0.001, -0.001).reshape(new TraversalPolicy(5, 2));
		PackedCollection twoChunks = sampler.sampleChunked(3L, staggered, null, null);

		int sequence = LATENT.length(2);
		for (int i = 0; i < LATENT.getTotalSize(); i++) {
			if ((i % sequence) < sequence / 2) {
				assertEquals("leading chunk element " + i, scalar.toDouble(i), twoChunks.toDouble(i), 1e-5);
			}
		}
	}

	/**
	 * Chunk times must be a {@code (steps + 1, chunks)} collection whose chunk count divides the
	 * sequence length, and classifier-free guidance,
	 * which takes one time for the whole latent, cannot be combined with chunk times.
	 */
	@Test(timeout = 120000)
	public void invalidChunkSamplingIsRejected() {
		DiffusionSampler sampler = new DiffusionSampler(new LinearVelocityModel(LATENT),
				new FlowMatchingEulerSamplingStrategy(), 1000, LATENT).setVerbose(false);

		PackedCollection threeChunks = PackedCollection.of(1.0, 1.0, 1.0, 0.0, 0.0, 0.0)
				.reshape(new TraversalPolicy(2, 3));
		Assert.assertThrows(IllegalArgumentException.class, () -> sampler.sampleChunked(1L, threeChunks, null, null));

		PackedCollection oneRow = PackedCollection.of(1.0, 1.0).reshape(new TraversalPolicy(1, 2));
		Assert.assertThrows(IllegalArgumentException.class, () -> sampler.sampleChunked(1L, oneRow, null, null));

		PackedCollection staggered = PackedCollection.of(1.0, 1.0, 0.0, 0.5)
				.reshape(new TraversalPolicy(2, 2));
		sampler.setGuidance(new ClassifierFreeGuidance(2.0, 0.0), null, null);
		Assert.assertThrows(IllegalStateException.class, () -> sampler.sampleChunked(1L, staggered, null, null));
	}

	/**
	 * A {@link DiffusionModel} stub whose velocity is {@code RATE} times its input, recording the
	 * time tensor it receives at every call.
	 */
	private static class LinearVelocityModel implements DiffusionModel, CodeFeatures {
		/** The buffer returned for every forward pass, as a real model reuses its output. */
		private final PackedCollection output;

		/** The time tensor contents received by each call. */
		private final List<double[]> times = new ArrayList<>();

		/**
		 * Creates the stub.
		 *
		 * @param shape shape of the latent and the prediction
		 */
		private LinearVelocityModel(TraversalPolicy shape) {
			this.output = new PackedCollection(shape);
		}

		@Override
		public PackedCollection forward(PackedCollection x, PackedCollection t,
										 PackedCollection crossAttnCond, PackedCollection globalCond) {
			times.add(t.toArray());
			return cp(x).multiply(RATE).into(output).evaluate();
		}
	}
}
