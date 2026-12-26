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

package org.almostrealism.ml;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.optimize.AdamOptimizer;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.NegativeLogLikelihood;
import org.almostrealism.optimize.TrainingResult;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * Training a {@link CausalLanguageModel} on batches of more than one window: a configuration of
 * {@link CausalLanguageModelConfig#batchSize batch size} {@code b} scores {@code b} windows per
 * forward pass, from {@code (b, seqLen)} token ids to {@code (b * seqLen, vocab)} rows, and
 * {@link NextTokenDataset#batch(int)} yields samples in exactly that layout.
 *
 * <p>The checks run on a miniature configuration (vocabulary 16, context 4, embed 8, 2 heads,
 * depth 2, feed-forward width 8) at batch size {@link #BATCH}. A batch must be nothing more than its
 * windows side by side: each of its output rows must equal the row a model of one window gives for
 * the same window over the same weights, and its gradient under the mean negative log-likelihood
 * must equal the mean of the windows' gradients.</p>
 */
public class CausalLanguageModelBatchTest extends TestSuiteBase
		implements ModelTestFeatures, SequenceAttentionFeatures {
	/** Vocabulary size. */
	private static final int VOCAB = 16;

	/** Positions per window. */
	private static final int SEQ_LEN = 4;

	/** Model dimension. */
	private static final int DIM = 8;

	/** Attention heads. */
	private static final int HEADS = 2;

	/** Transformer blocks. */
	private static final int DEPTH = 2;

	/** Hidden width of the gated feed-forward. */
	private static final int FF_DIM = 8;

	/** Windows per batch. */
	private static final int BATCH = 3;

	/** Rotary embedding base. */
	private static final double ROPE_BASE = 10000.0;

	/** Number of tokens of the synthetic sequence the windows are drawn from. */
	private static final int TOKENS = 64;

	/** Distance between consecutive window starts. */
	private static final int STRIDE = 3;

	/**
	 * Largest difference accepted between a batched output row and the same window's row from a
	 * model of one window: both compute the same single-precision values, in a different layout.
	 */
	private static final double ROW_TOLERANCE = 1e-5;

	/**
	 * Largest difference accepted between a batched weight gradient and the mean of the windows'
	 * gradients, relative to the largest entry of that gradient: the batch sums the same terms in
	 * one reduction instead of three, so the two differ only by single-precision rounding.
	 */
	private static final double GRADIENT_TOLERANCE = 1e-3;

	/** Absolute floor of {@link #GRADIENT_TOLERANCE}, for gradients whose entries are all tiny. */
	private static final double GRADIENT_FLOOR = 1e-6;

	/**
	 * A batched dataset yields whole batches of consecutive windows: each sample's input rows are the
	 * windows' inputs and its target rows the windows' target rows, in order; a pass yields only whole
	 * batches; and a rotating batched dataset continues where its previous pass stopped.
	 */
	@Test(timeout = 5 * 60000)
	public void batchedDatasetStacksConsecutiveWindows() {
		int[] tokens = tokens(new Random(11));
		NextTokenDataset windows = new NextTokenDataset(tokens, VOCAB, SEQ_LEN, STRIDE, 0);
		NextTokenDataset batches = windows.batch(BATCH).setRotating(true);
		try {
			Assert.assertEquals(BATCH, batches.getBatchSize());
			Assert.assertEquals(0, batches.getWindowCount() % BATCH);
			Assert.assertEquals(batches.getWindowCount() / BATCH, batches.getBatchCount());
			Assert.assertTrue(batches.getWindowCount() > windows.getAvailableWindowCount() - BATCH);

			List<double[]> windowInputs = new ArrayList<>();
			List<double[]> windowTargets = new ArrayList<>();
			for (ValueTarget<PackedCollection> window : windows) {
				windowInputs.add(window.getInput().toArray(0, SEQ_LEN));
				windowTargets.add(window.getExpectedOutput().toArray(0, SEQ_LEN * VOCAB));
			}

			int sample = 0;
			for (ValueTarget<PackedCollection> batch : batches) {
				Assert.assertArrayEquals(new int[] { BATCH, SEQ_LEN }, batch.getInput().getShape().extent());
				Assert.assertArrayEquals(new int[] { BATCH * SEQ_LEN, VOCAB },
						batch.getExpectedOutput().getShape().extent());
				assertHoldsWindows(batch, sample * BATCH, windowInputs, windowTargets);
				sample++;
			}

			Assert.assertEquals(batches.getBatchCount(), sample);

			Iterator<ValueTarget<PackedCollection>> secondPass = batches.iterator();
			assertHoldsWindows(secondPass.next(), batches.getWindowCount() % windowInputs.size(),
					windowInputs, windowTargets);
		} finally {
			batches.destroy();
			windows.destroy();
		}
	}

	/**
	 * The {@link NextTokenDataset#batch(int) batch-1} view of a batched dataset is the unbatched
	 * dataset again: it yields the same windows, one per sample, in the shape a model of one window
	 * reads, and keeps the window cap. This is how a model of one window scores held-out windows
	 * that a batched model scores in batches.
	 */
	@Test(timeout = 5 * 60000)
	public void batchOneViewOfBatchedDatasetYieldsEachWindow() {
		int cap = 2 * BATCH;
		int[] tokens = tokens(new Random(13));
		NextTokenDataset windows = new NextTokenDataset(tokens, 0, tokens.length, VOCAB, SEQ_LEN, STRIDE, cap);
		NextTokenDataset batches = windows.batch(BATCH);
		NextTokenDataset view = batches.batch(1);
		try {
			Assert.assertEquals(1, view.getBatchSize());
			Assert.assertEquals(cap, view.getWindowCount());
			Assert.assertEquals(cap, view.getBatchCount());

			Iterator<ValueTarget<PackedCollection>> expected = windows.iterator();
			int count = 0;
			for (ValueTarget<PackedCollection> sample : view) {
				ValueTarget<PackedCollection> window = expected.next();
				Assert.assertArrayEquals(window.getInput().getShape().extent(), sample.getInput().getShape().extent());
				Assert.assertArrayEquals(window.getExpectedOutput().getShape().extent(),
						sample.getExpectedOutput().getShape().extent());
				Assert.assertArrayEquals(window.getInput().toArray(0, SEQ_LEN), sample.getInput().toArray(0, SEQ_LEN), 0.0);
				Assert.assertArrayEquals(window.getExpectedOutput().toArray(0, SEQ_LEN * VOCAB),
						sample.getExpectedOutput().toArray(0, SEQ_LEN * VOCAB), 0.0);
				count++;
			}

			Assert.assertEquals(cap, count);
			Assert.assertFalse(expected.hasNext());
		} finally {
			view.destroy();
			batches.destroy();
			windows.destroy();
		}
	}

	/**
	 * Re-batching a batched dataset never yields the windows its whole batches left out: with a cap
	 * that is not a multiple of the batch size, the batch-1 view of the batched dataset yields only the
	 * windows the batched dataset scores, and a batched dataset with no whole batch has a batch-1
	 * view that yields nothing, rather than every window of the region.
	 */
	@Test(timeout = 5 * 60000)
	public void batchOneViewKeepsBatchedWindowCount() {
		int cap = BATCH + 2;
		int[] tokens = tokens(new Random(17));
		NextTokenDataset windows = new NextTokenDataset(tokens, 0, tokens.length, VOCAB, SEQ_LEN, STRIDE, cap);
		NextTokenDataset batches = windows.batch(BATCH);
		NextTokenDataset view = batches.batch(1);
		NextTokenDataset few = new NextTokenDataset(tokens, 0, SEQ_LEN + 1 + STRIDE, VOCAB, SEQ_LEN, STRIDE, 0);
		NextTokenDataset noBatches = few.batch(BATCH);
		NextTokenDataset emptyView = noBatches.batch(1);
		try {
			Assert.assertEquals(cap, windows.getWindowCount());
			Assert.assertEquals(BATCH, batches.getWindowCount());
			Assert.assertEquals(BATCH, view.getWindowCount());
			Assert.assertEquals(BATCH, view.getBatchCount());

			Iterator<ValueTarget<PackedCollection>> expected = windows.iterator();
			int count = 0;
			for (ValueTarget<PackedCollection> sample : view) {
				Assert.assertArrayEquals(expected.next().getInput().toArray(0, SEQ_LEN),
						sample.getInput().toArray(0, SEQ_LEN), 0.0);
				count++;
			}

			Assert.assertEquals(BATCH, count);

			Assert.assertEquals(2, few.getWindowCount());
			Assert.assertEquals(0, noBatches.getWindowCount());
			Assert.assertEquals(0, emptyView.getWindowCount());
			Assert.assertFalse(emptyView.iterator().hasNext());
		} finally {
			Destroyable.destroy(List.of(emptyView, noBatches, few, view, batches, windows));
		}
	}

	/**
	 * Choosing explicitly what happens to the windows that do not fill a batch, through
	 * {@link NextTokenDataset#batch(int, boolean)}, keeps the layout {@link NextTokenDataset#batch(int)}
	 * yields: inputs of {@code (windows, seqLen)} token ids and targets of
	 * {@code (windows * seqLen, vocab)} rows, one per position. Dropping the remainder yields only
	 * whole batches; keeping it yields a smaller final sample in the same layout.
	 */
	@Test(timeout = 5 * 60000)
	public void dropLastChoiceKeepsModelLayout() {
		int cap = 2 * BATCH + 1;
		int[] tokens = tokens(new Random(23));
		NextTokenDataset windows = new NextTokenDataset(tokens, 0, tokens.length, VOCAB, SEQ_LEN, STRIDE, cap);
		Dataset<PackedCollection> whole = windows.batch(BATCH, true);
		Dataset<PackedCollection> kept = windows.batch(BATCH, false);
		try {
			List<double[]> windowInputs = new ArrayList<>();
			List<double[]> windowTargets = new ArrayList<>();
			for (ValueTarget<PackedCollection> window : windows) {
				windowInputs.add(window.getInput().toArray(0, SEQ_LEN));
				windowTargets.add(window.getExpectedOutput().toArray(0, SEQ_LEN * VOCAB));
			}

			Assert.assertEquals(cap, windowInputs.size());
			assertBatchSizes(whole, 0, new int[] { BATCH, BATCH }, windowInputs, windowTargets);
			assertBatchSizes(kept, 0, new int[] { BATCH, BATCH, 1 }, windowInputs, windowTargets);
		} finally {
			Destroyable.destroy(List.of(kept, whole, windows));
		}
	}

	/**
	 * A rotating dataset that keeps its final partial batch yields the same sample sizes on every
	 * pass, each pass continuing where the previous one stopped, and its reused final sample is
	 * rewritten with the next pass's windows. Splitting such a dataset keeps the choice: each part
	 * yields a smaller final sample of the windows that do not fill a batch.
	 */
	@Test(timeout = 5 * 60000)
	public void keptPartialBatchRotatesAndSplits() {
		int cap = 2 * BATCH + 1;
		int[] tokens = tokens(new Random(29));
		NextTokenDataset all = new NextTokenDataset(tokens, VOCAB, SEQ_LEN, STRIDE, 0);
		NextTokenDataset windows = new NextTokenDataset(tokens, 0, tokens.length, VOCAB, SEQ_LEN, STRIDE, cap);
		NextTokenDataset kept = windows.batch(BATCH, false).setRotating(true);
		List<Dataset<PackedCollection>> parts = kept.split(0.5);
		try {
			List<double[]> windowInputs = new ArrayList<>();
			List<double[]> windowTargets = new ArrayList<>();
			for (ValueTarget<PackedCollection> window : all) {
				windowInputs.add(window.getInput().toArray(0, SEQ_LEN));
				windowTargets.add(window.getExpectedOutput().toArray(0, SEQ_LEN * VOCAB));
			}

			Assert.assertTrue(windowInputs.size() > 2 * cap);
			Assert.assertEquals(cap, kept.getWindowCount());
			Assert.assertEquals(3, kept.getBatchCount());

			int[] sizes = { BATCH, BATCH, 1 };
			assertBatchSizes(kept, 0, sizes, windowInputs, windowTargets);
			assertBatchSizes(kept, cap, sizes, windowInputs, windowTargets);

			for (Dataset<PackedCollection> part : parts) {
				NextTokenDataset windowsOfPart = (NextTokenDataset) part;
				int count = Math.min(windowsOfPart.getAvailableWindowCount(), cap);
				Assert.assertNotEquals(0, count % BATCH);
				Assert.assertEquals(BATCH, windowsOfPart.getBatchSize());
				Assert.assertEquals(count, windowsOfPart.getWindowCount());
				Assert.assertEquals((count + BATCH - 1) / BATCH, windowsOfPart.getBatchCount());

				ValueTarget<PackedCollection> last = null;
				int samples = 0;
				for (ValueTarget<PackedCollection> sample : windowsOfPart) {
					last = sample;
					samples++;
				}

				Assert.assertEquals(windowsOfPart.getBatchCount(), samples);
				Assert.assertNotNull(last);
				int remaining = count - (samples - 1) * BATCH;
				Assert.assertArrayEquals(new int[] { remaining, SEQ_LEN }, last.getInput().getShape().extent());
			}
		} finally {
			for (Dataset<PackedCollection> part : parts) {
				((NextTokenDataset) part).destroy();
			}

			Destroyable.destroy(List.of(kept, windows, all));
		}
	}

	/**
	 * Requires a dataset to yield samples of the given numbers of consecutive windows, from the
	 * given window on, each in the layout of a {@link CausalLanguageModel} of that many windows.
	 *
	 * @param batches       the batched dataset
	 * @param first         the index of the first window of the first sample
	 * @param sizes         the number of windows of every sample, in order
	 * @param windowInputs  the input of every window, in order
	 * @param windowTargets the target of every window, in order
	 */
	private void assertBatchSizes(Dataset<PackedCollection> batches, int first, int[] sizes,
								  List<double[]> windowInputs, List<double[]> windowTargets) {
		int sample = 0;
		int window = first;
		for (ValueTarget<PackedCollection> batch : batches) {
			Assert.assertTrue("more samples than expected", sample < sizes.length);
			int size = sizes[sample];
			Assert.assertArrayEquals(new int[] { size, SEQ_LEN }, batch.getInput().getShape().extent());
			Assert.assertArrayEquals(new int[] { size * SEQ_LEN, VOCAB },
					batch.getExpectedOutput().getShape().extent());
			assertHoldsWindows(batch, window, size, windowInputs, windowTargets);
			window += size;
			sample++;
		}

		Assert.assertEquals(sizes.length, sample);
	}

	/**
	 * Every output row of a batched forward pass is the row a model of one window gives for the same
	 * window over the same weights: the windows of a batch do not attend to each other.
	 */
	@Test(timeout = 10 * 60000)
	public void batchedForwardMatchesEachWindow() {
		CausalLanguageModelConfig config = new CausalLanguageModelConfig(VOCAB, SEQ_LEN, DIM, HEADS, DEPTH, FF_DIM, BATCH);
		StateDictionary weights = config.createWeights(ROPE_BASE, new Random(12));
		int[] tokens = tokens(new Random(13));
		NextTokenDataset windows = new NextTokenDataset(tokens, VOCAB, SEQ_LEN, STRIDE, BATCH);
		NextTokenDataset batches = windows.batch(BATCH);
		CompiledModel batched = null;
		CompiledModel single = null;
		try {
			batched = new CausalLanguageModel(config, weights).compile(false);
			single = new CausalLanguageModel(config.withBatchSize(1), weights).compile(false);
			Assert.assertArrayEquals(new int[] { BATCH * SEQ_LEN, VOCAB }, config.getOutputShape().extent());

			double[] rows = batched.forward(batches.iterator().next().getInput()).toArray(0, BATCH * SEQ_LEN * VOCAB);
			int w = 0;
			for (ValueTarget<PackedCollection> window : windows) {
				double[] expected = single.forward(window.getInput()).toArray(0, SEQ_LEN * VOCAB);
				for (int i = 0; i < expected.length; i++) {
					Assert.assertEquals("window " + w + " row " + i / VOCAB + " entry " + i % VOCAB,
							expected[i], rows[w * SEQ_LEN * VOCAB + i], ROW_TOLERANCE);
				}
				w++;
			}

			Assert.assertEquals(BATCH, w);
		} finally {
			Destroyable.destroy(batched);
			Destroyable.destroy(single);
			batches.destroy();
			windows.destroy();
			weights.destroy();
		}
	}

	/**
	 * The gradient a batch delivers to every weight under the mean negative log-likelihood is the
	 * mean of the gradients its windows deliver one at a time, so a step of batch size {@code b} is
	 * the average of {@code b} single-window steps taken from the same weights.
	 */
	@Test(timeout = 15 * 60000)
	public void batchedGradientIsMeanOfWindowGradients() {
		CausalLanguageModelConfig config = new CausalLanguageModelConfig(VOCAB, SEQ_LEN, DIM, HEADS, DEPTH, FF_DIM, BATCH);
		StateDictionary weights = config.createWeights(ROPE_BASE, new Random(14));
		int[] tokens = tokens(new Random(15));
		NextTokenDataset windows = new NextTokenDataset(tokens, VOCAB, SEQ_LEN, STRIDE, BATCH);
		NextTokenDataset batches = windows.batch(BATCH);
		NegativeLogLikelihood nll = new NegativeLogLikelihood();

		List<PackedCollection> batchGradients = new ArrayList<>();
		List<PackedCollection> windowGradients = new ArrayList<>();
		CompiledModel batched = null;
		CompiledModel single = null;
		try {
			CausalLanguageModel batchModel = new CausalLanguageModel(config, weights);
			batchModel.setParameterUpdate(gradientRecorder(batchGradients));
			batched = batchModel.compile(true);
			CausalLanguageModel singleModel = new CausalLanguageModel(config.withBatchSize(1), weights);
			singleModel.setParameterUpdate(gradientRecorder(windowGradients));
			single = singleModel.compile(true);

			backward(batched, nll, batches.iterator().next());
			List<double[]> expected = new ArrayList<>();
			for (ValueTarget<PackedCollection> window : windows) {
				backward(single, nll, window);
				for (int g = 0; g < windowGradients.size(); g++) {
					double[] gradient = windowGradients.get(g).toArray(0, windowGradients.get(g).getMemLength());
					if (expected.size() <= g) expected.add(new double[gradient.length]);
					for (int i = 0; i < gradient.length; i++) {
						expected.get(g)[i] += gradient[i] / BATCH;
					}
				}
			}

			Assert.assertFalse("no gradient was recorded", batchGradients.isEmpty());
			Assert.assertEquals(windowGradients.size(), batchGradients.size());
			for (int g = 0; g < batchGradients.size(); g++) {
				double[] actual = batchGradients.get(g).toArray(0, batchGradients.get(g).getMemLength());
				double maxAbs = 0.0;
				double maxDiff = 0.0;
				for (int i = 0; i < actual.length; i++) {
					maxAbs = Math.max(maxAbs, Math.abs(expected.get(g)[i]));
					maxDiff = Math.max(maxDiff, Math.abs(expected.get(g)[i] - actual[i]));
				}

				log("gradient=" + g + " size=" + actual.length + " maxMeanGradient=" + maxAbs + " maxDifference=" + maxDiff);
				Assert.assertTrue("gradient " + g + " is trivially zero", maxAbs > 1e-6);
				Assert.assertTrue("gradient " + g + " differs from the mean of the window gradients by " + maxDiff +
						" (max magnitude " + maxAbs + ")", maxDiff <= GRADIENT_TOLERANCE * maxAbs + GRADIENT_FLOOR);
			}
		} finally {
			Destroyable.destroy(batched);
			Destroyable.destroy(single);
			batches.destroy();
			windows.destroy();
			weights.destroy();
		}
	}

	/**
	 * {@link ModelOptimizer} trains a batched model from a batched rotating dataset: the mean loss of
	 * the last epoch is below that of the first, and the held-out loss the batched model reports for
	 * batched windows is the loss a model of one window reports for the same windows one at a time
	 * over the trained weights.
	 */
	@Test(timeout = 15 * 60000)
	public void optimizerTrainsBatchedModel() {
		CausalLanguageModelConfig config = new CausalLanguageModelConfig(VOCAB, SEQ_LEN, DIM, HEADS, DEPTH, FF_DIM, BATCH);
		StateDictionary weights = config.createWeights(ROPE_BASE, new Random(16));
		int[] tokens = tokens(new Random(17));
		NextTokenDataset train = new NextTokenDataset(tokens, 0, TOKENS / 2, VOCAB, SEQ_LEN, 1, 2 * BATCH)
				.batch(BATCH).setRotating(true);
		NextTokenDataset heldOut = new NextTokenDataset(tokens, TOKENS / 2, TOKENS, VOCAB, SEQ_LEN, SEQ_LEN, BATCH);
		NextTokenDataset heldOutBatches = heldOut.batch(BATCH);
		CompiledModel compiled = null;
		CompiledModel single = null;
		try {
			CausalLanguageModel lm = new CausalLanguageModel(config, weights);
			lm.setParameterUpdate(new AdamOptimizer(1e-2, 0.9, 0.999));
			compiled = lm.compile(true);

			ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> train);
			optimizer.setLossFunction(new NegativeLogLikelihood());
			TrainingResult result = optimizer.optimize(8);
			List<Double> losses = result.getTrainLossHistory();
			log("trainLosses=" + losses);
			Assert.assertTrue("training loss did not fall: " + losses,
					losses.get(losses.size() - 1) < losses.get(0));

			double batchedLoss = optimizer.evaluate(heldOutBatches);
			single = new CausalLanguageModel(config.withBatchSize(1), weights).compile(false);
			ModelOptimizer evaluator = new ModelOptimizer(single, () -> heldOut);
			evaluator.setLossFunction(new NegativeLogLikelihood());
			double singleLoss = evaluator.evaluate(heldOut);
			log("heldOutBatchedLoss=" + batchedLoss + " heldOutSingleWindowLoss=" + singleLoss);
			Assert.assertEquals(singleLoss, batchedLoss, 1e-4 * singleLoss);
		} finally {
			Destroyable.destroy(compiled);
			Destroyable.destroy(single);
			train.destroy();
			heldOutBatches.destroy();
			heldOut.destroy();
			weights.destroy();
		}
	}

	/**
	 * The causal logit mask is the same for every window of a batch: in each
	 * {@code (heads, queries, keys)} slice, exactly the keys after the query are penalized. An earlier
	 * revision laid the query and key indices out interleaved across the batch, which masked the
	 * wrong keys in every slice of a batch of more than one window while leaving a batch of one intact.
	 */
	@Test(timeout = 60000)
	public void causalMaskIsTheSameForEveryWindow() {
		int heads = 2;
		double[] mask = windowLogitMask(shape(BATCH, heads, SEQ_LEN, SEQ_LEN), SEQ_LEN - 1, 0).evaluate()
				.toArray(0, BATCH * heads * SEQ_LEN * SEQ_LEN);
		for (int i = 0; i < mask.length; i++) {
			int query = i / SEQ_LEN % SEQ_LEN;
			int key = i % SEQ_LEN;
			Assert.assertEquals("window " + i / (heads * SEQ_LEN * SEQ_LEN) + " query " + query + " key " + key,
					key > query ? -MASKED_LOGIT_PENALTY : 0.0, mask[i], 0.0);
		}
	}

	/** A batch size below one is rejected by the configuration and by the dataset. */
	@Test(timeout = 60000)
	public void rejectsNonPositiveBatchSize() {
		try {
			new CausalLanguageModelConfig(VOCAB, SEQ_LEN, DIM, HEADS, DEPTH, FF_DIM, 0);
			Assert.fail("a batch size of zero was accepted by the configuration");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		}

		NextTokenDataset windows = new NextTokenDataset(tokens(new Random(18)), VOCAB, SEQ_LEN, STRIDE, 0);
		try {
			windows.batch(0);
			Assert.fail("a batch size of zero was accepted by the dataset");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		} finally {
			windows.destroy();
		}
	}

	/**
	 * The sliding-window generator decodes one window, so it refuses a batched model; a model of the
	 * same weights at batch size one is what it decodes.
	 */
	@Test(timeout = 60000)
	public void slidingWindowGeneratorRefusesBatchedModel() {
		CausalLanguageModelConfig config = new CausalLanguageModelConfig(VOCAB, SEQ_LEN, DIM, HEADS, DEPTH, FF_DIM, BATCH);
		StateDictionary weights = config.createWeights(ROPE_BASE, new Random(19));
		try {
			new SlidingWindowAutoregressiveModel(new CausalLanguageModel(config, weights), null);
			Assert.fail("the sliding window accepted a model of " + BATCH + " windows");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		} finally {
			weights.destroy();
		}
	}

	/**
	 * Runs one forward and one backward pass of a sample, with the gradient of the mean negative
	 * log-likelihood of its targets as the output gradient.
	 *
	 * @param model  the compiled model, whose parameter update records the weight gradients
	 * @param nll    the loss
	 * @param sample the input and one-hot targets
	 */
	private void backward(CompiledModel model, NegativeLogLikelihood nll, ValueTarget<PackedCollection> sample) {
		PackedCollection output = model.forward(sample.getInput());
		try (PackedCollection gradient = nll.gradient(cp(output), cp(sample.getExpectedOutput())).evaluate()) {
			model.backward(gradient);
		}
	}

	/**
	 * Requires a batched sample to hold {@link #BATCH} consecutive windows from the given one,
	 * wrapping after the last window.
	 *
	 * @param batch         the batched sample
	 * @param first         the index of its first window
	 * @param windowInputs  the input of every window, in order
	 * @param windowTargets the target of every window, in order
	 */
	private void assertHoldsWindows(ValueTarget<PackedCollection> batch, int first,
									List<double[]> windowInputs, List<double[]> windowTargets) {
		assertHoldsWindows(batch, first, BATCH, windowInputs, windowTargets);
	}

	/**
	 * Requires a batched sample to hold {@code size} consecutive windows from the given one,
	 * wrapping after the last window.
	 *
	 * @param batch         the batched sample
	 * @param first         the index of its first window
	 * @param size          the number of windows the sample holds
	 * @param windowInputs  the input of every window, in order
	 * @param windowTargets the target of every window, in order
	 */
	private void assertHoldsWindows(ValueTarget<PackedCollection> batch, int first, int size,
									List<double[]> windowInputs, List<double[]> windowTargets) {
		double[] input = batch.getInput().toArray(0, size * SEQ_LEN);
		double[] target = batch.getExpectedOutput().toArray(0, size * SEQ_LEN * VOCAB);
		for (int w = 0; w < size; w++) {
			int window = (first + w) % windowInputs.size();
			for (int i = 0; i < SEQ_LEN; i++) {
				Assert.assertEquals("window " + window + " input " + i,
						windowInputs.get(window)[i], input[w * SEQ_LEN + i], 0.0);
			}
			for (int i = 0; i < SEQ_LEN * VOCAB; i++) {
				Assert.assertEquals("window " + window + " target " + i,
						windowTargets.get(window)[i], target[w * SEQ_LEN * VOCAB + i], 0.0);
			}
		}
	}

	/**
	 * Returns a synthetic token sequence of {@link #TOKENS} ids in {@code 0..VOCAB-1}.
	 *
	 * @param random the source of the ids
	 * @return the ids
	 */
	private int[] tokens(Random random) {
		int[] tokens = new int[TOKENS];
		for (int i = 0; i < TOKENS; i++) {
			tokens[i] = random.nextInt(VOCAB);
		}

		return tokens;
	}
}
