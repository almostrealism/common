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

package org.almostrealism.ml.audio;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Tests for {@link DiffusionSampler}, in particular that both entry points into the sampling loop
 * build a schedule consistent with the latent's actual sequence length.
 */
public class DiffusionSamplerTest extends TestSuiteBase {

	/** Batch dimension of the sampled latent. */
	private static final int BATCH = 1;
	/** Channel count of the sampled latent. */
	private static final int CHANNELS = 2;
	/** Sequence length (final axis) of the sampled latent. */
	private static final int SEQ_LEN = 32;

	/**
	 * {@link DiffusionSampler#sampleFrom} must build its initial schedule using the latent's actual
	 * sequence length rather than the two-argument {@link SamplingStrategy#getTimesteps(int, int)}
	 * overload, which a length-dependent {@link DistributionShift} (via
	 * {@link PingPongSamplingStrategy}) rejects for a sequence length of zero. Before this was fixed,
	 * img2img sampling with any length-dependent schedule threw before the sampling loop started.
	 */
	@Test(timeout = 60000)
	public void sampleFromSupportsLengthDependentSchedule() {
		TraversalPolicy latentShape = shape(BATCH, CHANNELS, SEQ_LEN);
		DiffusionSampler sampler = new DiffusionSampler(
				new ZeroDiffusionModel(latentShape), new PingPongSamplingStrategy(new LogSNRShift()),
				1000, latentShape)
				.setNumInferenceSteps(4)
				.setVerbose(false);

		PackedCollection startLatent = new PackedCollection(latentShape).randnFill();
		PackedCollection output = sampler.sampleFrom(startLatent, 0.5, 42L, null, null);

		assertEquals(latentShape.getTotalSize(), output.getShape().getTotalSize());
	}

	/**
	 * {@link DiffusionSampler#sample} already passed the latent's sequence length into the schedule
	 * before this fix; this is a regression guard confirming a length-dependent schedule keeps working
	 * from pure noise as well as from an existing latent.
	 */
	@Test(timeout = 60000)
	public void sampleSupportsLengthDependentSchedule() {
		TraversalPolicy latentShape = shape(BATCH, CHANNELS, SEQ_LEN);
		DiffusionSampler sampler = new DiffusionSampler(
				new ZeroDiffusionModel(latentShape), new PingPongSamplingStrategy(new LogSNRShift()),
				1000, latentShape)
				.setNumInferenceSteps(4)
				.setVerbose(false);

		PackedCollection output = sampler.sample(42L, null, null);

		assertEquals(latentShape.getTotalSize(), output.getShape().getTotalSize());
	}

	/**
	 * {@link DiffusionSampler#sampleFrom} at full strength starts at the top of the schedule, where
	 * the start latent's coefficient is zero and the noise's is one, so it must follow exactly the
	 * trajectory {@link DiffusionSampler#sample} follows from the same seed. The noising computation
	 * at {@code t = 1} can simplify to the noise collection itself; the sampler must then keep that
	 * collection as the loop's latent rather than releasing it, which previously failed the first
	 * step with released memory.
	 */
	@Test(timeout = 60000)
	public void sampleFromAtFullStrengthMatchesSample() {
		TraversalPolicy latentShape = shape(BATCH, CHANNELS, SEQ_LEN);
		DiffusionSampler sampler = new DiffusionSampler(
				new ConditioningSensitiveModel(latentShape), new PingPongSamplingStrategy(new LogSNRShift()),
				1000, latentShape)
				.setNumInferenceSteps(4)
				.setVerbose(false);

		PackedCollection positive = new PackedCollection(shape(1, 1)).fill(1.0);
		PackedCollection startLatent = new PackedCollection(latentShape).randnFill(new Random(7));
		PackedCollection plain = sampler.sample(42L, null, positive);
		PackedCollection full = sampler.sampleFrom(startLatent, 1.0, 42L, null, positive);

		for (int i = 0; i < latentShape.getTotalSize(); i++) {
			assertEquals("element " + i, plain.toDouble(i), full.toDouble(i), 1e-6);
		}
	}

	/**
	 * With guidance enabled the sampler runs the model twice per step, once with the sampling
	 * conditioning and once with the negative conditioning, and feeds the guided prediction into
	 * the sampling step. A model predicting one under conditioning and zero without it, guided
	 * with scale two and no projection, predicts two; a single ping-pong step from noise at
	 * {@code t = 1} to {@code t = 0} then yields {@code noise - 2}.
	 */
	@Test(timeout = 60000)
	public void guidanceCombinesConditionalAndNegativePredictions() {
		TraversalPolicy latentShape = shape(BATCH, CHANNELS, SEQ_LEN);
		ConditioningSensitiveModel model = new ConditioningSensitiveModel(latentShape);
		PingPongSamplingStrategy strategy = new PingPongSamplingStrategy(new LogSNRShift());
		PackedCollection negative = new PackedCollection(shape(1, 1));

		DiffusionSampler sampler = new DiffusionSampler(model, strategy, 1000, latentShape)
				.setNumInferenceSteps(1)
				.setVerbose(false)
				.setGuidance(new ClassifierFreeGuidance(2.0, 0.0), null, negative);

		PackedCollection positive = new PackedCollection(shape(1, 1)).fill(1.0);
		PackedCollection output = sampler.sample(42L, null, positive);
		PackedCollection noise = strategy.sampleInitialNoise(latentShape.extent(), new Random(42L));

		assertEquals(2, model.calls);
		assertEquals(1, model.conditionedCalls);
		for (int i = 0; i < latentShape.getTotalSize(); i++) {
			assertEquals(noise.toDouble(i) - 2.0, output.toDouble(i), 1e-5);
		}
	}

	/**
	 * Dual guidance runs the model once per conditioning it declares, each with the declared
	 * conditioning replaced by its null value. A model predicting one for the cross-attention
	 * condition plus ten for the global one predicts 11, 1, 10 and 0 for the four passes, so
	 * cross-attention weight two and global weight one half give {@code 11 + 0.5 * 10 + 2 * 1 = 18},
	 * and one ping-pong step from {@code t = 1} yields {@code noise - 18}. Swapping which null value
	 * stands in for which condition would give a different result.
	 */
	@Test(timeout = 60000)
	public void dualGuidanceSubstitutesEachNullConditioning() {
		TraversalPolicy latentShape = shape(BATCH, CHANNELS, SEQ_LEN);
		TwoConditionModel model = new TwoConditionModel(latentShape);
		PingPongSamplingStrategy strategy = new PingPongSamplingStrategy(new LogSNRShift());

		DiffusionSampler sampler = new DiffusionSampler(model, strategy, 1000, latentShape)
				.setNumInferenceSteps(1)
				.setVerbose(false)
				.setGuidance(new DualClassifierFreeGuidance(2.0, 0.5),
						new PackedCollection(shape(1, 1)), new PackedCollection(shape(1, 1)));

		PackedCollection cross = new PackedCollection(shape(1, 1)).fill(1.0);
		PackedCollection global = new PackedCollection(shape(1, 1)).fill(1.0);
		PackedCollection output = sampler.sample(42L, cross, global);
		PackedCollection noise = strategy.sampleInitialNoise(latentShape.extent(), new Random(42L));

		assertEquals(4, model.calls);
		for (int i = 0; i < latentShape.getTotalSize(); i++) {
			assertEquals(noise.toDouble(i) - 18.0, output.toDouble(i), 1e-5);
		}
	}

	/**
	 * Inactive guidance, or guidance replaced by null, leaves the sampler making a single model
	 * pass per step with the intended conditioning, and the result is the unguided one.
	 */
	@Test(timeout = 60000)
	public void inactiveOrClearedGuidanceRunsOnePass() {
		TraversalPolicy latentShape = shape(BATCH, CHANNELS, SEQ_LEN);
		PingPongSamplingStrategy strategy = new PingPongSamplingStrategy(new LogSNRShift());
		PackedCollection cross = new PackedCollection(shape(1, 1)).fill(1.0);
		PackedCollection global = new PackedCollection(shape(1, 1)).fill(1.0);
		PackedCollection noise = strategy.sampleInitialNoise(latentShape.extent(), new Random(42L));

		TwoConditionModel inactiveModel = new TwoConditionModel(latentShape);
		PackedCollection inactive = new DiffusionSampler(inactiveModel, strategy, 1000, latentShape)
				.setNumInferenceSteps(1)
				.setVerbose(false)
				.setGuidance(new DualClassifierFreeGuidance(0.0, 0.0), null, null)
				.sample(42L, cross, global);
		assertEquals(1, inactiveModel.calls);

		TwoConditionModel clearedModel = new TwoConditionModel(latentShape);
		PackedCollection cleared = new DiffusionSampler(clearedModel, strategy, 1000, latentShape)
				.setNumInferenceSteps(1)
				.setVerbose(false)
				.setGuidance(new ClassifierFreeGuidance(3.0, 0.0), null, null)
				.setGuidance(null, null, null)
				.sample(42L, cross, global);
		assertEquals(1, clearedModel.calls);

		for (int i = 0; i < latentShape.getTotalSize(); i++) {
			assertEquals(noise.toDouble(i) - 11.0, inactive.toDouble(i), 1e-5);
			assertEquals(noise.toDouble(i) - 11.0, cleared.toDouble(i), 1e-5);
		}
	}

	/**
	 * Each {@link DiffusionGuidance.Conditioning} selects the null value exactly for the inputs it
	 * names, and the two guidance kinds declare the passes their combinations read.
	 */
	@Test(timeout = 60000)
	public void conditioningsSelectTheirNullInputs() {
		PackedCollection intended = new PackedCollection(1);
		PackedCollection nullValue = new PackedCollection(1);

		assertTrue(intended == DiffusionGuidance.Conditioning.BOTH.crossAttn(intended, nullValue));
		assertTrue(intended == DiffusionGuidance.Conditioning.BOTH.global(intended, nullValue));
		assertTrue(nullValue == DiffusionGuidance.Conditioning.NULL_CROSS_ATTN.crossAttn(intended, nullValue));
		assertTrue(intended == DiffusionGuidance.Conditioning.NULL_CROSS_ATTN.global(intended, nullValue));
		assertTrue(intended == DiffusionGuidance.Conditioning.NULL_GLOBAL.crossAttn(intended, nullValue));
		assertTrue(nullValue == DiffusionGuidance.Conditioning.NULL_GLOBAL.global(intended, nullValue));
		assertTrue(nullValue == DiffusionGuidance.Conditioning.NEITHER.crossAttn(intended, nullValue));
		assertTrue(nullValue == DiffusionGuidance.Conditioning.NEITHER.global(intended, nullValue));

		assertEquals(List.of(DiffusionGuidance.Conditioning.BOTH, DiffusionGuidance.Conditioning.NEITHER),
				new ClassifierFreeGuidance(2.0).getConditionings());
		assertEquals(List.of(DiffusionGuidance.Conditioning.BOTH, DiffusionGuidance.Conditioning.NULL_GLOBAL,
						DiffusionGuidance.Conditioning.NULL_CROSS_ATTN, DiffusionGuidance.Conditioning.NEITHER),
				new DualClassifierFreeGuidance(1.0, 1.0).getConditionings());
	}

	/**
	 * {@link DiffusionSampler#runSamplingLoop} must never destroy the buffer {@link DiffusionModel#forward}
	 * returns, because {@link DiffusionModel#forward} is documented to hand back a buffer owned by the
	 * model — which a real implementation may reuse across every call. A model that always returns a
	 * freshly allocated buffer (like the {@link ZeroDiffusionModel} used by the schedule tests above)
	 * cannot expose a violation of that contract, since destroying one call's buffer does not affect
	 * the next. This test uses a model that reuses one buffer across every step, matching the reused-
	 * buffer implementations the sampler actually runs against, and confirms the model can still be
	 * called successfully after sampling completes.
	 */
	@Test(timeout = 60000)
	public void samplerNeverDestroysTheModelsOwnedOutputBuffer() {
		TraversalPolicy latentShape = shape(BATCH, CHANNELS, SEQ_LEN);
		ZeroDiffusionModel model = new ZeroDiffusionModel(latentShape);
		DiffusionSampler sampler = new DiffusionSampler(
				model, new PingPongSamplingStrategy(new LogSNRShift()),
				1000, latentShape)
				.setNumInferenceSteps(4)
				.setVerbose(false);

		sampler.sample(42L, null, null);

		PackedCollection output = model.forward(null, null, null, null);
		assertEquals(0.0, output.toDouble(0), 0.0);
	}

	/**
	 * {@link DiffusionSampler#sample(PackedCollection, long, PackedCollection, PackedCollection)} runs
	 * the whole schedule over a copy of the given start: the start itself is left unmodified, the same
	 * seed reproduces the same result, and a start of another shape is rejected rather than reshaped.
	 */
	@Test(timeout = 60000)
	public void sampleFromGivenStartKeepsStartAndRejectsWrongShape() {
		TraversalPolicy latentShape = shape(BATCH, CHANNELS, SEQ_LEN);
		DiffusionSampler sampler = new DiffusionSampler(
				new ConditioningSensitiveModel(latentShape), new PingPongSamplingStrategy(new LogSNRShift()),
				1000, latentShape)
				.setNumInferenceSteps(4)
				.setVerbose(false);

		PackedCollection positive = new PackedCollection(shape(1, 1)).fill(1.0);
		PackedCollection start = new PackedCollection(latentShape).randnFill(new Random(7));
		double[] original = start.toArray();

		double[] first = sampler.sample(start, 42L, null, positive).toArray();
		double[] again = sampler.sample(start, 42L, null, positive).toArray();

		assertEquals(latentShape.getTotalSize(), first.length);
		for (int i = 0; i < original.length; i++) {
			assertEquals("start element " + i, original[i], start.toDouble(i), 0.0);
			assertEquals("element " + i, first[i], again[i], 0.0);
		}

		try {
			sampler.sample(new PackedCollection(shape(BATCH, CHANNELS, SEQ_LEN / 2)), 42L, null, positive);
			Assert.fail("A start of the wrong shape must be rejected");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage().contains("does not match"));
		}
	}

	/**
	 * Every random draw of the sampling loop goes through {@link SamplingStrategy#sampleNoise} with the
	 * latent's shape: one per step whose target noise level is above zero. {@link DiffusionSampler#sampleFrom}
	 * additionally draws the noise it adds to the start latent and, to stay on the trajectory of a full
	 * run, discards one strategy draw for every step it skips.
	 */
	@Test(timeout = 60000)
	public void loopAndSkippedStepsDrawStrategyNoise() {
		TraversalPolicy latentShape = shape(BATCH, CHANNELS, SEQ_LEN);
		CountingStrategy strategy = new CountingStrategy(new PingPongSamplingStrategy(new LogSNRShift()));
		int steps = 4;
		DiffusionSampler sampler = new DiffusionSampler(
				new ZeroDiffusionModel(latentShape), strategy, 1000, latentShape)
				.setNumInferenceSteps(steps)
				.setVerbose(false);

		double[] timesteps = strategy.getTimesteps(1000, steps, SEQ_LEN);
		int startStep = steps / 2;

		sampler.sample(42L, null, null);
		assertEquals(noisyTargets(timesteps, 0, steps), strategy.draws);
		assertTrue(strategy.allLatentShaped(latentShape));

		strategy.draws = 0;
		sampler.sampleFrom(new PackedCollection(latentShape).randnFill(new Random(7)), 0.5, 42L, null, null);
		assertEquals(1 + startStep + noisyTargets(timesteps, startStep, steps), strategy.draws);
		assertTrue(strategy.allLatentShaped(latentShape));
	}

	/**
	 * Counts the steps in {@code [from, to)} whose target noise level is above zero, which are the
	 * steps that draw noise.
	 *
	 * @param timesteps the schedule
	 * @param from      the first step
	 * @param to        the step after the last
	 * @return the number of noisy targets
	 */
	private static int noisyTargets(double[] timesteps, int from, int to) {
		int count = 0;
		for (int step = from; step < to; step++) {
			if (timesteps[step + 1] > 0) count++;
		}

		return count;
	}

	/**
	 * A {@link SamplingStrategy} that delegates to another and records every call to
	 * {@link #sampleNoise}, so a test can tell which draws the sampler made.
	 */
	private static class CountingStrategy implements SamplingStrategy {
		/** The strategy doing the work. */
		private final SamplingStrategy delegate;

		/** Number of {@link #sampleNoise} calls since the last reset. */
		private int draws;

		/** The shape the most recent {@link #sampleNoise} call asked for. */
		private int[] lastShape;

		/** Whether every call asked for the same shape. */
		private boolean consistentShape = true;

		/**
		 * Creates the wrapper.
		 *
		 * @param delegate the strategy doing the work
		 */
		private CountingStrategy(SamplingStrategy delegate) {
			this.delegate = delegate;
		}

		/**
		 * Whether every draw so far asked for the given latent shape.
		 *
		 * @param latentShape the expected shape
		 * @return true if every draw had that shape
		 */
		private boolean allLatentShaped(TraversalPolicy latentShape) {
			return consistentShape && Arrays.equals(lastShape, latentShape.extent());
		}

		@Override
		public double[] getTimesteps(int numSteps, int numInferenceSteps) {
			return delegate.getTimesteps(numSteps, numInferenceSteps);
		}

		@Override
		public double[] getTimesteps(int numSteps, int numInferenceSteps, int sequenceLength) {
			return delegate.getTimesteps(numSteps, numInferenceSteps, sequenceLength);
		}

		@Override
		public CollectionProducer step(PackedCollection x, PackedCollection modelOutput,
									   double t, double tPrev, PackedCollection noise) {
			return delegate.step(x, modelOutput, t, tPrev, noise);
		}

		@Override
		public PackedCollection sampleInitialNoise(int[] shape, Random random) {
			return delegate.sampleInitialNoise(shape, random);
		}

		@Override
		public PackedCollection sampleNoise(int[] shape, Random random) {
			if (lastShape != null && !Arrays.equals(lastShape, shape)) consistentShape = false;
			lastShape = shape.clone();
			draws++;
			return delegate.sampleNoise(shape, random);
		}

		@Override
		public CollectionProducer addNoise(PackedCollection cleanSample, double t, PackedCollection noise) {
			return delegate.addNoise(cleanSample, t, noise);
		}
	}

	/**
	 * A {@link DiffusionModel} stub predicting one everywhere when the global conditioning is
	 * non-zero and zero everywhere otherwise, counting how it was called.
	 */
	private static class ConditioningSensitiveModel implements DiffusionModel {
		/** The buffer returned for every forward pass, refilled rather than reallocated so
		 * this stub honors {@link DiffusionModel#forward}'s model-owned-buffer contract the
		 * same way a real implementation does. */
		private final PackedCollection output;

		/** Number of forward passes made. */
		private int calls;

		/** Number of forward passes made with non-zero global conditioning. */
		private int conditionedCalls;

		/**
		 * Creates the stub.
		 *
		 * @param shape shape of the prediction to return
		 */
		private ConditioningSensitiveModel(TraversalPolicy shape) {
			this.output = new PackedCollection(shape);
		}

		@Override
		public PackedCollection forward(PackedCollection x, PackedCollection t,
										 PackedCollection crossAttnCond, PackedCollection globalCond) {
			calls++;
			boolean conditioned = globalCond != null && globalCond.toDouble(0) != 0.0;
			if (conditioned) conditionedCalls++;
			return output.fill(conditioned ? 1.0 : 0.0);
		}
	}

	/**
	 * A {@link DiffusionModel} stub predicting one when the cross-attention conditioning is
	 * non-zero plus ten when the global conditioning is non-zero, counting its passes.
	 */
	private static class TwoConditionModel implements DiffusionModel {
		/** The buffer returned for every forward pass, refilled on each call. */
		private final PackedCollection output;

		/** Number of forward passes made. */
		private int calls;

		/**
		 * Creates the stub.
		 *
		 * @param shape shape of the prediction to return
		 */
		private TwoConditionModel(TraversalPolicy shape) {
			this.output = new PackedCollection(shape);
		}

		@Override
		public PackedCollection forward(PackedCollection x, PackedCollection t,
										 PackedCollection crossAttnCond, PackedCollection globalCond) {
			calls++;
			double value = 0.0;
			if (crossAttnCond != null && crossAttnCond.toDouble(0) != 0.0) value += 1.0;
			if (globalCond != null && globalCond.toDouble(0) != 0.0) value += 10.0;
			return output.fill(value);
		}
	}

	/**
	 * Minimal {@link DiffusionModel} stub that always predicts zero, so the sampling loop's numerics
	 * are irrelevant to these schedule-focused tests.
	 */
	private static class ZeroDiffusionModel implements DiffusionModel {
		/** The zero-filled buffer returned for every forward pass. Allocated once and never
		 * written to again, so it stays zero without needing a refill per call; reusing it
		 * (rather than allocating a fresh buffer per call) honors {@link DiffusionModel#forward}'s
		 * model-owned-buffer contract the same way a real implementation does. */
		private final PackedCollection output;

		/**
		 * Creates a stub that predicts zero tensors of the given shape.
		 *
		 * @param shape shape of the prediction to return
		 */
		private ZeroDiffusionModel(TraversalPolicy shape) {
			this.output = new PackedCollection(shape);
		}

		@Override
		public PackedCollection forward(PackedCollection x, PackedCollection t,
										 PackedCollection crossAttnCond, PackedCollection globalCond) {
			return output;
		}
	}
}
