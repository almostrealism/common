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
import org.almostrealism.ml.audio.PingPongSamplingStrategy;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

/**
 * Tests for {@link DiffusionSampler#sampleChunked}: sampling with a time per chunk of the latent's
 * sequence axis, as chunk-wise autoregressive diffusion does.
 */
public class ChunkedDiffusionSamplingTest extends TestSuiteBase implements CompilationMeasurementFeatures {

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
		PackedCollection noise = strategy.sampleInitialNoise(LATENT.extent(), new Random(11L)).evaluate();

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
	 * The loop builds the graph of its step anew for every step, and the kernels compiled for the
	 * first run serve every later one: a run from another seed, a chunk-wise run on another schedule
	 * of the same shape, a guided run, and noising to another strength compile nothing.
	 */
	@Test(timeout = 240000)
	public void laterRunsCompileNoKernels() {
		PackedCollection conditioning = new PackedCollection(shape(1, 1)).fill(1.0);
		PackedCollection start = new PackedCollection(LATENT).randnFill(new Random(2));
		PackedCollection first = PackedCollection.of(0.9, 0.9, 0.5, 0.9, 0.2, 0.5, 0.0, 0.0)
				.reshape(new TraversalPolicy(4, 2));
		PackedCollection second = PackedCollection.of(0.8, 0.8, 0.6, 0.7, 0.1, 0.4, 0.0, 0.0)
				.reshape(new TraversalPolicy(4, 2));

		SamplingStrategy[] strategies = {
				new FlowMatchingEulerSamplingStrategy(),
				new PingPongSamplingStrategy(DistributionShift.identity()),
				new DDIMSamplingStrategy(new DiffusionNoiseScheduler(1000, new Random(1)), 1.0)
		};

		for (SamplingStrategy strategy : strategies) {
			String name = strategy.getClass().getSimpleName();
			DiffusionSampler sampler = new DiffusionSampler(new LinearVelocityModel(LATENT), strategy, 1000, LATENT)
					.setNumInferenceSteps(8).setVerbose(false);
			assertLaterRunCompilesNothing(name + " sample",
					() -> sampler.sample(1L, null, null), () -> sampler.sample(2L, null, null));
			assertLaterRunCompilesNothing(name + " sampleFrom",
					() -> sampler.sampleFrom(start, 0.5, 1L, null, null),
					() -> sampler.sampleFrom(start, 0.75, 1L, null, null));
			assertLaterRunCompilesNothing(name + " sampleChunked",
					() -> sampler.sampleChunked(1L, first, null, null),
					() -> sampler.sampleChunked(1L, second, null, null));

			sampler.setGuidance(new ClassifierFreeGuidance(2.0), conditioning, conditioning);
			assertLaterRunCompilesNothing(name + " guided",
					() -> sampler.sample(1L, null, null), () -> sampler.sample(2L, null, null));
		}
	}

	/**
	 * Asserts that a run compiles kernels and that a later one is served by them.
	 *
	 * @param label the label of the runs
	 * @param first the run that compiles the kernels
	 * @param later the run that must find them
	 */
	private void assertLaterRunCompilesNothing(String label, Supplier<PackedCollection> first,
											   Supplier<PackedCollection> later) {
		int compiled = measureCompilation(label, first).getKernels();
		int added = measureWarmCompilation(label + " again", later).getKernels();
		log(label + " kernels=" + compiled + " laterKernels=" + added);
		Assert.assertTrue(label + " must compile kernels when none are cached", compiled > 0);
		Assert.assertEquals(label + " must reuse them", 0, added);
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
	 * Stochastic DDIM receives fresh noise for every step, including the one that arrives at training
	 * timestep zero, where {@code sigma} is not zero: the scalar run equals the steps made here one
	 * by one from the sampler's own noise sequence, and equals the run of a single chunk.
	 */
	@Test(timeout = 120000)
	public void stochasticDdimGetsNoiseAtEveryStep() {
		DDIMSamplingStrategy strategy = new DDIMSamplingStrategy(
				new DiffusionNoiseScheduler(1000, new Random(1)), 1.0);
		DiffusionSampler sampler = new DiffusionSampler(new LinearVelocityModel(LATENT), strategy, 1000, LATENT)
				.setNumInferenceSteps(4)
				.setVerbose(false);

		double[] times = strategy.getTimesteps(1000, 4);
		Random random = new Random(19L);
		PackedCollection expected = strategy.sampleInitialNoise(LATENT.extent(), random).evaluate();
		for (int i = 0; i < 4; i++) {
			PackedCollection output = cp(expected).multiply(RATE).evaluate();
			PackedCollection noise = new PackedCollection(LATENT).randnFill(random);
			expected = strategy.step(cp(expected), cp(output), c(times[i]), c(times[i + 1]), cp(noise)).evaluate();
		}

		PackedCollection chunkTimes = PackedCollection.of(0.999, 0.666, 0.333, 0.0, -0.001)
				.reshape(new TraversalPolicy(5, 1));
		Assert.assertArrayEquals(expected.toArray(), sampler.sample(19L, null, null).toArray(), 1e-4);
		Assert.assertArrayEquals(expected.toArray(),
				sampler.sampleChunked(19L, chunkTimes, null, null).toArray(), 1e-4);
	}

	/**
	 * Classifier-free guidance applies to a run of a single chunk exactly as it does to the scalar
	 * run, whose one time it is.
	 */
	@Test(timeout = 120000)
	public void oneChunkCanBeGuided() {
		DiffusionSampler sampler = new DiffusionSampler(new LinearVelocityModel(LATENT),
				new FlowMatchingEulerSamplingStrategy(), 1000, LATENT)
				.setNumInferenceSteps(2)
				.setVerbose(false)
				.setGuidance(new ClassifierFreeGuidance(2.0), null, null);

		PackedCollection times = PackedCollection.of(1.0, 0.5, 0.0).reshape(new TraversalPolicy(3, 1));
		Assert.assertArrayEquals(sampler.sample(23L, null, null).toArray(),
				sampler.sampleChunked(23L, times, null, null).toArray(), 1e-5);
	}

	/**
	 * The Euler strategy in the convention in which a larger time is cleaner: the schedule runs from
	 * zero to one, {@code addNoise} at a time {@code t} keeps the fraction {@code t} of the clean
	 * sample, and integrating {@code v = RATE * x} over four steps of a quarter multiplies the
	 * initial noise by {@code (1 + RATE / 4)^4}. In the default convention {@code addNoise} keeps the
	 * fraction {@code 1 - t}. Equal noise and clean times are rejected.
	 */
	@Test(timeout = 120000)
	public void eulerTimeConventions() {
		FlowMatchingEulerSamplingStrategy rising = new FlowMatchingEulerSamplingStrategy(0.0, 1.0);
		Assert.assertArrayEquals(new double[] { 0.0, 0.25, 0.5, 0.75, 1.0 }, rising.getTimesteps(1000, 4), 1e-12);

		PackedCollection clean = PackedCollection.of(2.0, -4.0);
		PackedCollection noise = PackedCollection.of(10.0, 8.0);
		Assert.assertArrayEquals(new double[] { 8.0, 5.0 },
				rising.addNoise(cp(clean), c(0.25), cp(noise)).evaluate().toArray(), 1e-5);
		Assert.assertArrayEquals(new double[] { 4.0, -1.0 },
				new FlowMatchingEulerSamplingStrategy()
						.addNoise(cp(clean), c(0.25), cp(noise)).evaluate().toArray(), 1e-5);

		PackedCollection result = new DiffusionSampler(new LinearVelocityModel(LATENT), rising, 1000, LATENT)
				.setNumInferenceSteps(4).setVerbose(false).sample(17L, null, null);
		PackedCollection initial = rising.sampleInitialNoise(LATENT.extent(), new Random(17L)).evaluate();
		for (int i = 0; i < LATENT.getTotalSize(); i++) {
			assertEquals("element " + i, initial.toDouble(i) * Math.pow(1.0 + RATE / 4, 4), result.toDouble(i), 1e-5);
		}

		Assert.assertThrows(IllegalArgumentException.class, () -> new FlowMatchingEulerSamplingStrategy(1.0, 1.0));
	}

	/**
	 * DDIM leaves a chunk whose time does not change over a step exactly as it is, for every
	 * prediction type and with or without stochasticity: here chunk 0 is already finished (at the
	 * final-step marker) and chunk 1 waits at the noisiest timestep, where the clean-sample estimate
	 * of the test model lies outside the range it is clipped to.
	 */
	@Test(timeout = 120000)
	public void ddimLeavesIdleChunksUnchanged() {
		PackedCollection idle = PackedCollection.of(-0.001, 0.999, -0.001, 0.999)
				.reshape(new TraversalPolicy(2, 2));

		for (PredictionType prediction : PredictionType.values()) {
			for (double eta : new double[] { 0.0, 1.0 }) {
				DDIMSamplingStrategy strategy = new DDIMSamplingStrategy(
						new DiffusionNoiseScheduler(1000, new Random(1)), eta, prediction, TimestepSpacing.LINSPACE, 0);
				DiffusionSampler sampler = new DiffusionSampler(new LinearVelocityModel(LATENT), strategy, 1000, LATENT)
						.setVerbose(false);

				PackedCollection result = sampler.sampleChunked(13L, idle, null, null);
				PackedCollection noise = strategy.sampleInitialNoise(LATENT.extent(), new Random(13L)).evaluate();
				Assert.assertArrayEquals(prediction + " eta=" + eta, noise.toArray(), result.toArray(), 0.0);
			}
		}
	}

	/**
	 * Chunk times must be a {@code (steps + 1, chunks)} collection whose chunk count divides the
	 * sequence length, and projected guidance, whether full or blended with plain guidance, takes
	 * one time for the whole latent, so it cannot be combined with more than one chunk.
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
		for (double apgScale : new double[] { 1.0, 0.5 }) {
			sampler.setGuidance(new ClassifierFreeGuidance(2.0, apgScale), null, null);
			Assert.assertThrows(IllegalStateException.class, () -> sampler.sampleChunked(1L, staggered, null, null));
		}
	}

	/**
	 * Plain classifier-free guidance does not depend on the noise level, so it applies to chunks at
	 * different times. The conditional and unconditional predictions of the test model are
	 * {@code RATE * x} and {@code 3 * RATE * x}, so at a scale of two the guided velocity is
	 * {@code RATE * x + (2 - 1) * (RATE - 3 * RATE) * x = -RATE * x}, and an Euler step of chunk
	 * {@code c} multiplies it by {@code 1 - RATE * (tPrev[c] - t[c])}.
	 */
	@Test(timeout = 120000)
	public void plainGuidanceAppliesToStaggeredChunks() {
		PackedCollection output = new PackedCollection(LATENT);
		DiffusionModel model = (x, t, crossAttnCond, globalCond) ->
				cp(x).multiply(crossAttnCond == null ? RATE : 3 * RATE).into(output).evaluate();
		FlowMatchingEulerSamplingStrategy strategy = new FlowMatchingEulerSamplingStrategy();
		DiffusionSampler sampler = new DiffusionSampler(model, strategy, 1000, LATENT)
				.setVerbose(false)
				.setGuidance(new ClassifierFreeGuidance(2.0, 0.0), new PackedCollection(1), null);

		PackedCollection staggered = PackedCollection.of(1.0, 1.0, 0.0, 0.5)
				.reshape(new TraversalPolicy(2, 2));
		PackedCollection result = sampler.sampleChunked(29L, staggered, null, null);
		PackedCollection noise = strategy.sampleInitialNoise(LATENT.extent(), new Random(29L)).evaluate();

		int sequence = LATENT.length(2);
		for (int i = 0; i < LATENT.getTotalSize(); i++) {
			double change = (i % sequence) < sequence / 2 ? -1.0 : -0.5;
			assertEquals("element " + i, noise.toDouble(i) * (1.0 - RATE * change), result.toDouble(i), 1e-5);
		}
	}

	/**
	 * The sampler projects guidance against the clean estimate of its strategy. With a DDIM model that
	 * predicts the clean sample, the single step of a one-step run returns the guided prediction
	 * itself, {@code d_c + orthogonal(d_c - d_u, d_c)} at a scale of two, where the test model
	 * predicts {@code d_c = RATE * x + 1} and {@code d_u = 2 * x}.
	 */
	@Test(timeout = 120000)
	public void projectedGuidanceUsesTheStrategyEstimate() {
		PackedCollection output = new PackedCollection(LATENT);
		DiffusionModel model = (x, t, crossAttnCond, globalCond) ->
				(crossAttnCond == null ? cp(x).multiply(RATE).add(c(1.0)) : cp(x).multiply(2.0))
						.into(output).evaluate();
		DDIMSamplingStrategy strategy = new DDIMSamplingStrategy(new DiffusionNoiseScheduler(1000, new Random(1)),
				0.0, PredictionType.SAMPLE, TimestepSpacing.LINSPACE, 0);
		double[] result = new DiffusionSampler(model, strategy, 1000, LATENT)
				.setNumInferenceSteps(1).setVerbose(false)
				.setGuidance(new ClassifierFreeGuidance(2.0), new PackedCollection(1), null)
				.sample(37L, null, null).toArray();
		double[] x = strategy.sampleInitialNoise(LATENT.extent(), new Random(37L)).evaluate().toArray();

		double normSq = 0.0;
		double dot = 0.0;
		for (double value : x) {
			double conditional = RATE * value + 1.0;
			normSq += conditional * conditional;
			dot += (conditional - 2.0 * value) * conditional;
		}

		for (int i = 0; i < x.length; i++) {
			double conditional = RATE * x[i] + 1.0;
			double orthogonal = conditional - 2.0 * x[i] - dot / normSq * conditional;
			assertEquals("element " + i, conditional + orthogonal, result[i], 1e-4);
		}
	}

	/**
	 * DDIM's times are fractions of its scheduler's training timesteps, so the timesteps it samples
	 * do not depend on the step count the sampler was given.
	 */
	@Test(timeout = 120000)
	public void ddimFollowsItsSchedulerStepCount() {
		DDIMSamplingStrategy strategy = new DDIMSamplingStrategy(new DiffusionNoiseScheduler(1000, new Random(1)));
		Assert.assertArrayEquals(new double[] { 0.999, 0.666, 0.333, 0.0, -0.001 },
				strategy.getTimesteps(50, 4), 1e-12);

		PackedCollection expected = new DiffusionSampler(new LinearVelocityModel(LATENT), strategy, 1000, LATENT)
				.setNumInferenceSteps(4).setVerbose(false).sample(31L, null, null);
		PackedCollection actual = new DiffusionSampler(new LinearVelocityModel(LATENT), strategy, 50, LATENT)
				.setNumInferenceSteps(4).setVerbose(false).sample(31L, null, null);
		Assert.assertArrayEquals(expected.toArray(), actual.toArray(), 0.0);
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
