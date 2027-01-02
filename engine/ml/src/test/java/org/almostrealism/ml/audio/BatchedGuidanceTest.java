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

package org.almostrealism.ml.audio;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.DiffusionTransformerWeightFixture;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;

/**
 * Tests that {@link DiffusionSampler} makes the two predictions of classifier-free guidance with
 * one call when the model accepts a batch of both, and that the latent it reaches is the one two
 * separate calls reach.
 */
public class BatchedGuidanceTest extends TestSuiteBase {

	/** Channels of the sampled latent. */
	private static final int CHANNELS = 2;

	/** Positions of the sampled latent. */
	private static final int LENGTH = 6;

	/** Tokens of the cross-attention conditioning. */
	private static final int TOKENS = 3;

	/** Width of a cross-attention conditioning token. */
	private static final int TOKEN_DIM = 8;

	/** Width of the global conditioning. */
	private static final int GLOBAL_DIM = 4;

	/** Sampling steps of every run. */
	private static final int STEPS = 3;

	/** Tolerance between the batched and the separate predictions. */
	private static final double TOLERANCE = 1e-5;

	/**
	 * Over a latent batch of two, whose entries have different conditioning, a model that accepts
	 * the batch of four is called once per step and one that does not is called twice, with the
	 * same result.
	 */
	@Test(timeout = 120000)
	public void batchedPredictionsMatchSeparateOnes() {
		int batch = 2;
		PerEntryModel separate = new PerEntryModel(batch);
		PerEntryModel together = new PerEntryModel(2 * batch);
		PackedCollection expected = sample(separate, batch, conditioning(batch, 3), conditioning(batch, 5));
		PackedCollection actual = sample(together, batch, conditioning(batch, 3), conditioning(batch, 5));

		Assert.assertEquals(2 * STEPS, separate.calls);
		Assert.assertEquals(STEPS, together.calls);
		Assert.assertArrayEquals(expected.toArray(), actual.toArray(), TOLERANCE);
	}

	/**
	 * Dual guidance, which declares four passes with a different conditioning each, reaches the same
	 * latent whether the model makes them in one call or in four. The two weights differ, so passes
	 * taken in another order would give another latent.
	 */
	@Test(timeout = 120000)
	public void batchedDualGuidanceMatchesSeparatePasses() {
		PerEntryModel separate = new PerEntryModel(1);
		PerEntryModel together = new PerEntryModel(4);
		PackedCollection[] positive = conditioning(1, 3);
		PackedCollection[] negative = conditioning(1, 5);
		DiffusionGuidance guidance = new DualClassifierFreeGuidance(5.0, 2.0);
		PackedCollection expected = sampler(separate, 1).setGuidance(guidance, negative[0], negative[1])
				.sample(42L, positive[0], positive[1]);
		PackedCollection actual = sampler(together, 1).setGuidance(guidance, negative[0], negative[1])
				.sample(42L, positive[0], positive[1]);

		Assert.assertEquals(4 * STEPS, separate.calls);
		Assert.assertEquals(STEPS, together.calls);
		Assert.assertArrayEquals(expected.toArray(), actual.toArray(), TOLERANCE);
	}

	/**
	 * Conditioning shared by every latent of a batch, given as a {@link PackedCollection#repeat(int)
	 * repeated} view that holds its values once, joins into the batch as the values it represents.
	 */
	@Test(timeout = 120000)
	public void repeatedConditioningJoinsAsItsValues() {
		int batch = 2;
		PackedCollection[] positive = conditioning(1, 3);
		PackedCollection[] negative = conditioning(1, 5);
		PerEntryModel together = new PerEntryModel(2 * batch);
		PackedCollection expected = sample(together, batch, written(positive, batch), written(negative, batch));
		PackedCollection actual = sample(together, batch, repeated(positive, batch), repeated(negative, batch));

		Assert.assertEquals(2 * STEPS, together.calls);
		Assert.assertArrayEquals(expected.toArray(), actual.toArray(), TOLERANCE);
	}

	/**
	 * Guidance that declares a single pass has nothing to join: a model that accepts a batch of one
	 * pass reaches the latent that one which accepts no batch does.
	 */
	@Test(timeout = 120000)
	public void singlePassGuidanceJoinsNothing() {
		DiffusionGuidance halved = new DiffusionGuidance() {
			@Override
			public boolean isActive() { return true; }

			@Override
			public List<Conditioning> getConditionings() { return List.of(Conditioning.BOTH); }

			@Override
			public CollectionProducer combine(PackedCollection x, double sigma, List<PackedCollection> predictions) {
				return cp(predictions.get(0)).multiply(0.5);
			}
		};

		PackedCollection[] positive = conditioning(1, 3);
		PackedCollection[] negative = conditioning(1, 5);
		PerEntryModel accepting = new PerEntryModel(1);
		PerEntryModel refusing = new PerEntryModel(1) {
			@Override
			public boolean supportsBatchSize(int batchSize) { return false; }
		};
		PackedCollection expected = sampler(refusing, 1).setGuidance(halved, negative[0], negative[1])
				.sample(42L, positive[0], positive[1]);
		PackedCollection actual = sampler(accepting, 1).setGuidance(halved, negative[0], negative[1])
				.sample(42L, positive[0], positive[1]);

		Assert.assertEquals(STEPS, accepting.calls);
		Assert.assertArrayEquals(expected.toArray(), actual.toArray(), TOLERANCE);
	}

	/** A model that takes no conditioning at all receives none in the batch either. */
	@Test(timeout = 120000)
	public void absentConditioningStaysAbsent() {
		PerEntryModel together = new PerEntryModel(2);
		PackedCollection[] none = { null, null };
		sample(together, 1, none, none);
		Assert.assertEquals(STEPS, together.calls);
	}

	/**
	 * Conditioning that cannot form one batch is rejected with the name of the input: a prompt of
	 * another length than its negative, or an input given for only one of the predictions.
	 */
	@Test(timeout = 120000)
	public void conditioningThatCannotFormABatchIsRejected() {
		PackedCollection[] positive = conditioning(1, 3);
		PackedCollection[] negative = conditioning(1, 5);
		PackedCollection shorter = new PackedCollection(shape(1, TOKENS - 1, TOKEN_DIM));

		assertRejected(positive, new PackedCollection[] { shorter, negative[1] }, "cross-attention conditioning");
		assertRejected(positive, new PackedCollection[] { negative[0], null }, "global conditioning");
	}

	/**
	 * An input given for only one of the predictions is rejected by a model run once per prediction, as
	 * it is by one that makes them together, whichever side lacks it, and before the model is run.
	 */
	@Test(timeout = 120000)
	public void conditioningForOnePredictionIsRejectedBySeparatePasses() {
		PackedCollection[] complete = conditioning(1, 3);
		PackedCollection[][] partial = { { null, complete[1] }, { complete[0], null } };
		String[] names = { "cross-attention conditioning", "global conditioning" };

		for (int i = 0; i < partial.length; i++) {
			PackedCollection[] incomplete = partial[i];
			PerEntryModel separate = new PerEntryModel(1);
			IllegalArgumentException missingNull = Assert.assertThrows(IllegalArgumentException.class,
					() -> sample(separate, 1, complete, incomplete));
			IllegalArgumentException missingIntended = Assert.assertThrows(IllegalArgumentException.class,
					() -> sample(separate, 1, incomplete, complete));

			Assert.assertTrue(missingNull.getMessage(), missingNull.getMessage().contains(names[i]));
			Assert.assertTrue(missingIntended.getMessage(), missingIntended.getMessage().contains(names[i]));
			Assert.assertEquals(0, separate.calls);
		}
	}

	/** Conditioning whose first axis is not the batch of the latent is rejected, even if both agree. */
	@Test(timeout = 120000)
	public void conditioningOfAnotherBatchSizeIsRejected() {
		assertRejected(conditioning(2, 3), conditioning(2, 5), "cross-attention conditioning");
	}

	/** A model that accepts both predictions in one batch but returns only one of them is rejected. */
	@Test(timeout = 120000)
	public void outputWithoutBothPredictionsIsRejected() {
		PerEntryModel incomplete = new PerEntryModel(2) {
			@Override
			public PackedCollection forward(PackedCollection x, PackedCollection t,
											PackedCollection crossAttnCond, PackedCollection globalCond) {
				return new PackedCollection(shape(1, CHANNELS, LENGTH));
			}
		};

		IllegalArgumentException rejection = Assert.assertThrows(IllegalArgumentException.class,
				() -> sample(incomplete, 1, conditioning(1, 3), conditioning(1, 5)));
		Assert.assertTrue(rejection.getMessage(), rejection.getMessage().contains("2 batches of"));
	}

	/**
	 * A {@link DiffusionTransformer} built for a batch of two makes both predictions of a latent
	 * with a batch of one in one call, with the result of the same weights built for a batch of
	 * one. Its self-attention, cross-attention, prepended tokens and adaptive normalization thus
	 * keep the entries of a batch apart.
	 */
	@Test(timeout = 300000)
	public void transformerPredictsBothBranchesInOneBatch() {
		DiffusionTransformerConfig config = config();
		Map<String, PackedCollection> weights = new DiffusionTransformerWeightFixture().weights(config);
		int batchSize = DiffusionTransformer.batchSize;

		double[][] latents = new double[2][];
		try {
			for (int batch : new int[] { 1, 2 }) {
				DiffusionTransformer.batchSize = batch;
				DiffusionTransformer model = new DiffusionTransformer(config, new StateDictionary(weights));
				Assert.assertTrue(model.supportsBatchSize(batch));
				Assert.assertFalse(model.supportsBatchSize(3 - batch));
				latents[batch - 1] = sample(model, 1, conditioning(1, 3), conditioning(1, 5)).toArray();
			}
		} finally {
			DiffusionTransformer.batchSize = batchSize;
		}

		Assert.assertArrayEquals(latents[0], latents[1], TOLERANCE);

		double[] unguided = unguided(config, weights);
		double difference = IntStream.range(0, unguided.length)
				.mapToDouble(i -> Math.abs(latents[1][i] - unguided[i])).max().orElseThrow();
		Assert.assertTrue("guidance changed nothing", difference > 100 * TOLERANCE);
	}

	/**
	 * A {@link DiffusionTransformer} built for a batch of two and given no global conditioning
	 * predicts what it predicts from zero conditioning for both entries.
	 */
	@Test(timeout = 300000)
	public void absentGlobalConditioningIsZeroForEveryEntry() {
		int batch = 2;
		DiffusionTransformerConfig config = config();
		Map<String, PackedCollection> weights = new DiffusionTransformerWeightFixture().weights(config);
		PackedCollection latent = new PackedCollection(shape(batch, CHANNELS, LENGTH)).randnFill(new Random(7));
		PackedCollection timestep = new PackedCollection(shape(batch, 1)).fill(0.5);
		PackedCollection crossAttn = conditioning(batch, 3)[0];
		int batchSize = DiffusionTransformer.batchSize;

		try {
			DiffusionTransformer.batchSize = batch;
			DiffusionTransformer model = new DiffusionTransformer(config, new StateDictionary(weights));
			double[] expected = model.forward(latent, timestep, crossAttn,
					new PackedCollection(shape(batch, GLOBAL_DIM))).toArray();
			double[] actual = model.forward(latent, timestep, crossAttn, null).toArray();
			Assert.assertEquals(latent.getMemLength(), actual.length);
			Assert.assertTrue("the prediction is trivially zero",
					IntStream.range(0, expected.length).anyMatch(i -> Math.abs(expected[i]) > 1e-3));
			Assert.assertArrayEquals(expected, actual, TOLERANCE);
		} finally {
			DiffusionTransformer.batchSize = batchSize;
		}
	}

	/** The configuration of a small transformer that takes both kinds of conditioning. */
	private DiffusionTransformerConfig config() {
		return new DiffusionTransformerConfig(
				CHANNELS, 16, 2, 2, 1, TOKEN_DIM, GLOBAL_DIM, "rf_denoiser", LENGTH, TOKENS)
				.withConditioningMode(ConditioningMode.ADALN)
				.withMemoryTokens(2)
				.withTimestepEncoding(TimestepEncoding.EXPO);
	}

	/**
	 * Samples with the conditional prediction alone.
	 *
	 * @param config  the transformer configuration
	 * @param weights the transformer weights
	 * @return the values of the latent
	 */
	private double[] unguided(DiffusionTransformerConfig config, Map<String, PackedCollection> weights) {
		PackedCollection[] positive = conditioning(1, 3);
		return sampler(new DiffusionTransformer(config, new StateDictionary(weights)), 1)
				.sample(42L, positive[0], positive[1]).toArray();
	}

	/**
	 * Samples a latent with guidance.
	 *
	 * @param model    the model
	 * @param batch    the batch size of the latent
	 * @param positive the cross-attention and global conditioning
	 * @param negative the negative cross-attention and global conditioning
	 * @return the latent
	 */
	private PackedCollection sample(DiffusionModel model, int batch,
									PackedCollection[] positive, PackedCollection[] negative) {
		return sampler(model, batch)
				.setGuidance(new ClassifierFreeGuidance(3.0), negative[0], negative[1])
				.sample(42L, positive[0], positive[1]);
	}

	/**
	 * A sampler without guidance.
	 *
	 * @param model the model
	 * @param batch the batch size of the latent
	 * @return the sampler
	 */
	private DiffusionSampler sampler(DiffusionModel model, int batch) {
		return new DiffusionSampler(model, new PingPongSamplingStrategy(new LogSNRShift()),
				1000, shape(batch, CHANNELS, LENGTH)).setNumInferenceSteps(STEPS).setVerbose(false);
	}

	/**
	 * Random conditioning, different for every entry of the batch.
	 *
	 * @param batch the batch size
	 * @param seed  the seed
	 * @return the cross-attention and the global conditioning
	 */
	private PackedCollection[] conditioning(int batch, long seed) {
		Random random = new Random(seed);
		return new PackedCollection[] {
				new PackedCollection(shape(batch, TOKENS, TOKEN_DIM)).randnFill(random),
				new PackedCollection(shape(batch, GLOBAL_DIM)).randnFill(random) };
	}

	/**
	 * Conditioning for one entry as a view that repeats it for every entry of a batch.
	 *
	 * @param single the cross-attention and the global conditioning of one entry
	 * @param batch  the batch size
	 * @return the repeated views
	 */
	private PackedCollection[] repeated(PackedCollection[] single, int batch) {
		return new PackedCollection[] {
				single[0].reshape(shape(TOKENS, TOKEN_DIM)).repeat(batch),
				single[1].reshape(shape(GLOBAL_DIM)).repeat(batch) };
	}

	/**
	 * Conditioning for one entry written out for every entry of a batch.
	 *
	 * @param single the cross-attention and the global conditioning of one entry
	 * @param batch  the batch size
	 * @return collections holding a copy for each entry
	 */
	private PackedCollection[] written(PackedCollection[] single, int batch) {
		PackedCollection[] copies = {
				new PackedCollection(shape(batch, TOKENS, TOKEN_DIM)), new PackedCollection(shape(batch, GLOBAL_DIM)) };
		for (int i = 0; i < batch; i++) {
			copies[0].setFrom(i * TOKENS * TOKEN_DIM, single[0]);
			copies[1].setFrom(i * GLOBAL_DIM, single[1]);
		}

		return copies;
	}

	/**
	 * Asserts that sampling rejects the conditioning, naming the input at fault.
	 *
	 * @param positive the cross-attention and global conditioning
	 * @param negative the negative cross-attention and global conditioning
	 * @param name     the input the message must name
	 */
	private void assertRejected(PackedCollection[] positive, PackedCollection[] negative, String name) {
		try {
			sample(new PerEntryModel(2), 1, positive, negative);
			Assert.fail("The " + name + " cannot form a batch and should be rejected");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(name));
		}
	}

	/**
	 * A model of one batch size that predicts every entry from that entry's own inputs: the latent
	 * scaled by one plus the timestep, plus the means of its two conditioning inputs. It returns
	 * the same buffer from every call, as a compiled model does.
	 */
	private class PerEntryModel implements DiffusionModel {
		/** The only batch size the model accepts. */
		private final int batch;

		/** The buffer every call returns. */
		private final PackedCollection output;

		/** Number of forward passes made. */
		private int calls;

		/**
		 * Creates the model.
		 *
		 * @param batch the only batch size it accepts
		 */
		private PerEntryModel(int batch) {
			this.batch = batch;
			this.output = new PackedCollection(shape(batch, CHANNELS, LENGTH));
		}

		@Override
		public boolean supportsBatchSize(int batchSize) { return batchSize == batch; }

		@Override
		public PackedCollection forward(PackedCollection x, PackedCollection t,
										PackedCollection crossAttnCond, PackedCollection globalCond) {
			calls++;
			Assert.assertEquals(output.getShape().getTotalSize(), x.getShape().getTotalSize());
			Assert.assertEquals(batch, t.getShape().getTotalSize());

			int size = CHANNELS * LENGTH;
			CollectionProducer scale = cp(t).reshape(shape(batch, 1)).repeat(1, size)
					.reshape(shape(batch, size)).add(1.0);
			CollectionProducer prediction = cp(x).reshape(shape(batch, size)).multiply(scale)
					.add(entryMeans(crossAttnCond, size)).add(entryMeans(globalCond, size));

			PackedCollection values = prediction.evaluate();
			output.setFrom(0, values);
			values.destroy();
			return output;
		}

		/**
		 * The mean of each entry of a conditioning input, repeated over that entry's latent values.
		 *
		 * @param conditioning the input, or null
		 * @param size         the number of latent values in each entry
		 * @return the {@code [batch, size]} means, zero if there is no input
		 */
		private CollectionProducer entryMeans(PackedCollection conditioning, int size) {
			if (conditioning == null) return zeros(shape(batch, size));

			TraversalPolicy shape = conditioning.getShape();
			Assert.assertEquals(batch, shape.length(0));
			return cp(conditioning).reshape(shape(batch, shape.getTotalSize() / batch)).traverse(1).mean()
					.reshape(shape(batch, 1)).repeat(1, size).reshape(shape(batch, size));
		}
	}
}
