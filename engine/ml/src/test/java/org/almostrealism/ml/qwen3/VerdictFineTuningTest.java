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

package org.almostrealism.ml.qwen3;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.almostrealism.compute.Process;
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.mem.MemoryRegionList;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.hardware.mem.ReleaseOrigin;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.ml.BundleMismatchException;
import org.almostrealism.ml.ModelBundle;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.tokenization.ByteLevelEncoder;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.optimize.AdamOptimizer;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.MaskedTokenCrossEntropy;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.TrainingResult;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestSuiteBase;
import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongPredicate;
import java.util.stream.Collectors;

/**
 * Instruction fine-tuning of an audio-to-text captioner through {@link InstructionTuning}, on a
 * small synthetic checkpoint: a {@link Qwen3OmniCaptioner} whose audio tower and mixture-of-experts
 * decoder have random weights and whose tokenizer holds each byte as a token, loaded through
 * {@link Qwen3OmniCaptioner#load(StateDictionary, JsonNode, Qwen3Tokenizer, String, double, int)}.
 *
 * <p>The toy instruction set asks whether a tone is loud: a loud tone is answered {@code yes, it is
 * loud.} and a quiet one {@code no, it is quiet.}, so the verdict, the answer's first token, is
 * {@code y} or {@code n}. The tests check that</p>
 * <ul>
 *   <li>the training loss falls, and every weight of the checkpoint (the decoder's routers among
 *       them, and the audio tower) is bit-identical after training while every adapter has changed,
 *       and the evaluation figures are computed;</li>
 *   <li>the adapters round-trip through a {@link ModelBundle} that records the checkpoint, the
 *       layers and the provenance, and merged into the checkpoint through
 *       {@link StateDictionary#overlay} they compute what the adapted layers compute;</li>
 *   <li>training on cached lower-layer activations is exact: the upper layers over the cache give the
 *       logits, and the adapter gradients, of the whole decoder run on the example;</li>
 *   <li>an example longer than the tuning's sequence, and adapters of another checkpoint, are
 *       refused;</li>
 *   <li>destroying a tuning releases the state of the adapters' Adam updates;</li>
 *   <li>encoding a clip releases the layer buffers of the models built for it;</li>
 *   <li>the peak memory of the cache step and of a training step is recorded at the decoder depth of
 *       the published checkpoint, 48 layers with the top four adapted.</li>
 * </ul>
 */
public class VerdictFineTuningTest extends TestSuiteBase implements AllocationTestFeatures {

	/** Width of the decoder's residual stream. */
	private static final int DIM = 16;

	/** Number of query heads. */
	private static final int HEADS = 4;

	/** Number of key/value heads. */
	private static final int KV_HEADS = 2;

	/** Width of each attention head. */
	private static final int HEAD_SIZE = 6;

	/** Width of each expert's hidden layer. */
	private static final int HIDDEN = 12;

	/** Number of experts in each layer. */
	private static final int EXPERTS = 4;

	/** Number of experts each position is routed to. */
	private static final int EXPERTS_PER_TOKEN = 2;

	/** Number of decoder layers of the synthetic checkpoint. */
	private static final int LAYERS = 4;

	/** Number of top layers that carry adapters. */
	private static final int ADAPTED = 2;

	/** Rank of the adapters. */
	private static final int RANK = 2;

	/** Scale numerator of the adapters. */
	private static final double ALPHA = 4.0;

	/** Learning rate of the adapters' Adam updates. */
	private static final double LEARNING_RATE = 2e-2;

	/** Number of positions every example is padded to. */
	private static final int SEQ_LEN = 64;

	/** Number of epochs of training. */
	private static final int EPOCHS = 8;

	/** Number of mel bands of the synthetic audio features. */
	private static final int BANDS = 16;

	/** Number of channels of the synthetic audio tower's convolutions. */
	private static final int CHANNELS = 2;

	/** Width of the synthetic audio tower. */
	private static final int TOWER_WIDTH = 8;

	/** Width of the synthetic audio tower's feed-forward layer. */
	private static final int TOWER_HIDDEN = 16;

	/** Number of samples of every clip: 0.3 seconds at the Whisper rate. */
	private static final int SAMPLES = 4800;

	/** The identity given to the synthetic checkpoint. */
	private static final String CHECKPOINT_HASH = "synthetic-verdict-checkpoint";

	/** The question every toy example asks. */
	private static final String QUESTION = "Is it loud?";

	/** The answer to the question about a loud tone. */
	private static final String LOUD = "yes, it is loud.";

	/** The answer to the question about a quiet tone. */
	private static final String QUIET = "no, it is quiet.";

	/** The chat template's markers, added to the byte vocabulary in this order. */
	private static final String[] MARKERS = { "<|im_start|>", "<|im_end|>", "<|audio_start|>", "<|audio_pad|>",
			"<|audio_end|>" };

	/** The captioner shared by the tests, created on first use. */
	private static Qwen3OmniCaptioner captioner;

	/** The synthetic checkpoint, which {@link #captioner} owns. */
	private static StateDictionary checkpoint;

	/** Deterministic source of the synthetic weights. */
	private final Random random = new Random(7);

	/** Releases the shared captioner and with it the synthetic checkpoint. */
	@AfterClass
	public static void releaseCaptioner() {
		if (captioner != null) captioner.destroy();
		captioner = null;
		checkpoint = null;
	}

	/**
	 * Training over the cached toy set lowers the loss, leaves every weight of the checkpoint
	 * bit-identical and changes every adapter, and the held-out figures are computed.
	 */
	@Test(timeout = 30 * 60000)
	public void lossFallsAndFrozenWeightsAreUnchanged() {
		InstructionTuning tuning = tuning();
		Map<String, double[]> before = values(checkpoint().getAllWeights());
		Map<String, double[]> adaptersBefore = values(tuning.getUpperModel().getAdapterWeights());

		InstructionCache training = tuning.cache(trainingExamples());
		InstructionCache heldOut = tuning.cache(heldOutExamples());
		try {
			InstructionEvaluation fitBefore = tuning.score(training, training);
			List<Double> told = new ArrayList<>();
			tuning.setProgressCallback(progress -> told.add(progress.getTrainLoss()));
			TrainingResult result = tuning.train(training, EPOCHS);
			InstructionEvaluation fitAfter = tuning.score(training, training);
			InstructionEvaluation evaluation = tuning.score(heldOut, training);

			List<Double> losses = result.getTrainLossHistory();
			Assert.assertEquals("every epoch is told to the progress callback, with its loss", losses, told);
			log("trainLoss=" + losses + " fitBefore=" + fitBefore + " fitAfter=" + fitAfter
					+ " heldOut=" + evaluation);
			Assert.assertTrue("the training loss must fall: " + losses,
					losses.get(losses.size() - 1) < losses.get(0));
			Assert.assertTrue("the answers' likelihood on the training set must rise",
					fitAfter.meanNegativeLogLikelihood() < fitBefore.meanNegativeLogLikelihood());

			Map<String, double[]> after = values(checkpoint().getAllWeights());
			Assert.assertEquals(before.keySet(), after.keySet());
			Assert.assertTrue("the router is part of the checkpoint compared",
					after.containsKey("thinker.model.layers." + (LAYERS - 1) + ".mlp.gate.weight"));
			before.forEach((name, values) ->
					Assert.assertArrayEquals(name + " must be unchanged", values, after.get(name), 0.0));

			Map<String, double[]> adaptersAfter = values(tuning.getUpperModel().getAdapterWeights());
			Assert.assertEquals(2 * 4 * ADAPTED, adaptersAfter.size());
			adaptersBefore.forEach((name, values) -> Assert.assertNotEquals(name + " must have been trained",
					0.0, maxDifference(values, adaptersAfter.get(name)), 0.0));

			Assert.assertEquals(2, evaluation.examples());
			assertFraction("verdict accuracy", evaluation.verdictAccuracy());
			Assert.assertEquals("half the held-out verdicts are the majority's", 0.5,
					evaluation.majorityVerdictAccuracy(), 0.0);
			Assert.assertTrue(Double.isFinite(evaluation.meanNegativeLogLikelihood()));
			Assert.assertTrue(evaluation.perplexity() >= 1.0);
		} finally {
			training.destroy();
			heldOut.destroy();
			tuning.destroy();
		}
	}

	/**
	 * Trained adapters saved as a bundle record the checkpoint, the layers and the provenance, and
	 * loaded into a fresh tuning give the trained matrices at the single precision a bundle stores, and
	 * the figures the trained tuning gives with the stored matrices; merged into the
	 * checkpoint through an overlay, the plain upper layers compute what the adapted ones compute.
	 *
	 * @throws IOException if the bundle cannot be written or read
	 */
	@Test(timeout = 30 * 60000)
	public void adapterRoundTrips() throws IOException {
		InstructionTuning tuning = tuning();
		InstructionTuning loaded = tuning();
		InstructionCache training = tuning.cache(trainingExamples());
		InstructionCache heldOut = tuning.cache(heldOutExamples());
		Path file = Files.createTempFile("verdict-adapter", ".pb");
		try {
			tuning.train(training, 3);
			InstructionEvaluation evaluation = tuning.score(heldOut, training);
			tuning.save(file, Map.of("dataset_version", "toy-1", "template_version", "verdict-1"),
					evaluation.toMetrics(InstructionEvaluation.AFTER_PREFIX));

			try (ModelBundle bundle = ModelBundle.load(file)) {
				Assert.assertTrue(bundle.isAdapterBundle());
				Assert.assertEquals(CHECKPOINT_HASH, bundle.getBaseModelId());
				Assert.assertEquals(String.valueOf(ADAPTED), bundle.getConfig().get(InstructionTuning.ADAPTED_LAYERS));
				Assert.assertEquals(String.valueOf(LAYERS - ADAPTED),
						bundle.getConfig().get(InstructionTuning.FIRST_ADAPTED_LAYER));
				Assert.assertEquals(String.valueOf(RANK), bundle.getConfig().get("rank"));
				Assert.assertEquals("toy-1", bundle.getConfig().get("dataset_version"));
				Assert.assertEquals("verdict-1", bundle.getConfig().get("template_version"));
				Assert.assertEquals(evaluation.verdictAccuracy(),
						bundle.getMetrics().get(InstructionEvaluation.AFTER_PREFIX + InstructionEvaluation.VERDICT_ACCURACY), 0.0);
			}

			loaded.loadAdapter(file);
			Map<String, double[]> trained = values(tuning.getUpperModel().getAdapterWeights());
			Map<String, double[]> read = values(loaded.getUpperModel().getAdapterWeights());
			Assert.assertEquals(trained.keySet(), read.keySet());
			trained.forEach((name, values) -> Assert.assertArrayEquals(name + " is stored at single precision",
					singlePrecision(values), read.get(name), 0.0));

			tuning.loadAdapter(file);
			InstructionEvaluation stored = tuning.score(heldOut, training);
			InstructionEvaluation reloaded = loaded.score(heldOut, training);
			log("trained=" + evaluation + " stored=" + stored + " reloaded=" + reloaded);
			Assert.assertEquals(stored, reloaded);

			assertMergedOverlayMatches(tuning, heldOut);
		} finally {
			Files.deleteIfExists(file);
			training.destroy();
			heldOut.destroy();
			tuning.destroy();
			loaded.destroy();
		}
	}

	/**
	 * Training interrupted after an epoch and resumed in a fresh tuning from the bundle
	 * {@link InstructionTuning#saveTraining} wrote gives the losses and the adapters of a training
	 * that was not interrupted, bit for bit, while one resumed from the adapters alone does not. The
	 * bundle of finished adapters holds no training state.
	 *
	 * @throws IOException if a bundle cannot be written or read
	 */
	@Test(timeout = 30 * 60000)
	public void resumedTrainingEqualsUninterrupted() throws IOException {
		InstructionTuning whole = tuning();
		InstructionTuning first = tuning();
		InstructionTuning resumed = tuning();
		InstructionTuning restarted = tuning();
		InstructionCache training = whole.cache(trainingExamples());
		Path state = Files.createTempFile("verdict-training", ".pb");
		Path adapters = Files.createTempFile("verdict-adapter", ".pb");
		try {
			first.getUpperModel().loadAdapterWeights(new StateDictionary(whole.getUpperModel().getAdapterWeights()));
			List<Double> expected = whole.train(training, 3).getTrainLossHistory();

			List<Double> losses = new ArrayList<>(first.train(training, 1).getTrainLossHistory());
			first.saveTraining(state, Map.of());
			first.save(adapters, Map.of(), Map.of());
			try (ModelBundle bundle = ModelBundle.load(adapters)) {
				Assert.assertNull(bundle.getTrainingState());
			}

			resumed.loadAdapter(state);
			losses.addAll(resumed.train(training, 2).getTrainLossHistory());
			Assert.assertEquals(expected, losses);

			restarted.loadAdapter(adapters);
			restarted.train(training, 2);

			Map<String, double[]> restartedMatrices = values(restarted.getUpperModel().getAdapterWeights());
			Map<String, double[]> matrices = values(resumed.getUpperModel().getAdapterWeights());
			values(whole.getUpperModel().getAdapterWeights()).forEach((name, values) -> {
				Assert.assertArrayEquals(name, values, matrices.get(name), 0.0);
				Assert.assertTrue(name + " depends on the state of the updates",
						maxDifference(values, restartedMatrices.get(name)) > 1e-4);
			});
		} finally {
			Files.deleteIfExists(state);
			Files.deleteIfExists(adapters);
			training.destroy();
			whole.destroy();
			first.destroy();
			resumed.destroy();
			restarted.destroy();
		}
	}

	/**
	 * Training whose loss no longer changes, here because its updates are zero, stops by itself after
	 * the second epoch; interrupted after the first and resumed in a fresh tuning from the bundle
	 * {@link InstructionTuning#saveTraining} wrote, it stops after that same epoch rather than one later.
	 *
	 * @throws IOException if the bundle cannot be written or read
	 */
	@Test(timeout = 30 * 60000)
	public void resumedTrainingStopsWhereUninterruptedDoes() throws IOException {
		InstructionTuning whole = tuning(0.0);
		InstructionTuning first = tuning(0.0);
		InstructionTuning resumed = tuning(0.0);
		InstructionCache training = whole.cache(trainingExamples());
		Path state = Files.createTempFile("verdict-training", ".pb");
		try {
			first.getUpperModel().loadAdapterWeights(new StateDictionary(whole.getUpperModel().getAdapterWeights()));
			TrainingResult expected = whole.train(training, 4);
			Assert.assertEquals(2, expected.getEpochsCompleted());
			Assert.assertTrue(expected.isEarlyStopped());

			first.train(training, 1);
			first.saveTraining(state, Map.of());
			resumed.loadAdapter(state);
			TrainingResult rest = resumed.train(training, 3);
			Assert.assertEquals(1, rest.getEpochsCompleted());
			Assert.assertTrue(rest.isEarlyStopped());
			Assert.assertEquals(expected.getFinalTrainLoss(), rest.getFinalTrainLoss(), 0.0);
		} finally {
			Files.deleteIfExists(state);
			training.destroy();
			whole.destroy();
			first.destroy();
			resumed.destroy();
		}
	}

	/**
	 * A training state that names every collection of the adapters' updates but holds one of them
	 * with another shape is refused before anything is read, so the adapters of the tuning that
	 * refuses it keep their values rather than resuming from a partly copied state.
	 *
	 * @throws IOException if a bundle cannot be written or read
	 */
	@Test(timeout = 30 * 60000)
	public void aTrainingStateOfAnotherShapeIsRefused() throws IOException {
		InstructionTuning trained = tuning();
		InstructionTuning fresh = tuning();
		InstructionCache training = trained.cache(trainingExamples());
		Path state = Files.createTempFile("verdict-training", ".pb");
		Path reshaped = Files.createTempFile("verdict-reshaped", ".pb");
		try (PackedCollection shorter = new PackedCollection(shape(1))) {
			trained.train(training, 1);
			trained.saveTraining(state, Map.of());
			try (ModelBundle bundle = ModelBundle.load(state)) {
				Map<String, PackedCollection> altered = new LinkedHashMap<>(bundle.getTrainingState().getAllWeights());
				String moment = altered.entrySet().stream().filter(e -> e.getValue().getMemLength() > 1)
						.findFirst().orElseThrow().getKey();
				altered.put(moment, shorter);
				ModelBundle.Builder builder = ModelBundle.forAdapter(bundle.getWeights().getAllWeights(),
						bundle.toAdapterConfig(), bundle.getBaseModelId());
				bundle.getConfig().forEach(builder::config);
				builder.trainingState(altered).save(reshaped);
			}

			Map<String, double[]> before = values(fresh.getUpperModel().getAdapterWeights());
			Assert.assertThrows(IllegalArgumentException.class, () -> fresh.loadAdapter(reshaped));
			Map<String, double[]> after = values(fresh.getUpperModel().getAdapterWeights());
			before.forEach((name, values) -> Assert.assertArrayEquals(name, values, after.get(name), 0.0));
		} finally {
			Files.deleteIfExists(state);
			Files.deleteIfExists(reshaped);
			training.destroy();
			trained.destroy();
			fresh.destroy();
		}
	}

	/**
	 * A training bundle records the average loss to go on from only when it is a finite figure: an
	 * untrained tuning has none, and a tuning whose optimizer holds an infinite loss, as it does when a
	 * diverged epoch is reported to the progress callback, writes a bundle without one.
	 *
	 * @throws IOException if a bundle cannot be written or read
	 */
	@Test(timeout = 30 * 60000)
	public void aNonFiniteLossIsNotSavedToGoOnFrom() throws IOException {
		InstructionTuning untrained = tuning();
		InstructionTuning diverged = tuning();
		Path state = Files.createTempFile("verdict-training", ".pb");
		Path infinite = Files.createTempFile("verdict-infinite", ".pb");
		Path resaved = Files.createTempFile("verdict-resaved", ".pb");
		try {
			untrained.saveTraining(state, Map.of());
			try (ModelBundle bundle = ModelBundle.load(state)) {
				Assert.assertNotNull(bundle.getTrainingState());
				Assert.assertFalse(bundle.getMetrics().containsKey(InstructionTuning.AVERAGE_LOSS));

				ModelBundle.Builder builder = ModelBundle.forAdapter(bundle.getWeights().getAllWeights(),
						bundle.toAdapterConfig(), bundle.getBaseModelId());
				bundle.getConfig().forEach(builder::config);
				builder.trainingState(bundle.getTrainingState().getAllWeights())
						.withMetrics(Map.of(InstructionTuning.AVERAGE_LOSS, Double.POSITIVE_INFINITY))
						.save(infinite);
			}

			diverged.loadAdapter(infinite);
			diverged.saveTraining(resaved, Map.of());
			try (ModelBundle bundle = ModelBundle.load(resaved)) {
				Assert.assertNotNull(bundle.getTrainingState());
				Assert.assertFalse(bundle.getMetrics().containsKey(InstructionTuning.AVERAGE_LOSS));
			}
		} finally {
			Files.deleteIfExists(state);
			Files.deleteIfExists(infinite);
			Files.deleteIfExists(resaved);
			untrained.destroy();
			diverged.destroy();
		}
	}

	/**
	 * Training cancelled part way through its second epoch is refused as a state to go on from, and
	 * the bundle saved after the first epoch stays as it was; loading that bundle puts the same tuning
	 * back to the finished epoch, from which it saves again and trains on exactly as an uninterrupted
	 * training does. Loading a state that records no loss leaves none of the earlier training's.
	 *
	 * @throws IOException if a bundle cannot be written or read
	 */
	@Test(timeout = 30 * 60000)
	public void trainingCancelledWithinAnEpochGoesOnFromTheLastWholeOne() throws IOException {
		InstructionTuning whole = tuning();
		InstructionTuning cancelled = tuning();
		InstructionCache training = whole.cache(trainingExamples());
		Path untrained = Files.createTempFile("verdict-untrained", ".pb");
		Path state = Files.createTempFile("verdict-training", ".pb");
		try {
			cancelled.getUpperModel().loadAdapterWeights(new StateDictionary(whole.getUpperModel().getAdapterWeights()));
			cancelled.saveTraining(untrained, Map.of());
			List<Double> expected = whole.train(training, 3).getTrainLossHistory();

			List<Double> losses = new ArrayList<>(cancelled.train(training, 1).getTrainLossHistory());
			cancelled.saveTraining(state, Map.of());
			byte[] saved = Files.readAllBytes(state);

			AtomicInteger asked = new AtomicInteger();
			cancelled.setCancellation(() -> asked.incrementAndGet() > 2);
			Assert.assertThrows(CancellationException.class, () -> cancelled.train(training, 2));
			cancelled.setCancellation(() -> false);
			Assert.assertThrows(IllegalStateException.class, () -> cancelled.saveTraining(state, Map.of()));
			Assert.assertArrayEquals("nothing is written", saved, Files.readAllBytes(state));

			cancelled.loadAdapter(state);
			cancelled.saveTraining(state, Map.of());
			losses.addAll(cancelled.train(training, 2).getTrainLossHistory());
			Assert.assertEquals(expected, losses);
			Map<String, double[]> matrices = values(cancelled.getUpperModel().getAdapterWeights());
			values(whole.getUpperModel().getAdapterWeights()).forEach((name, values) ->
					Assert.assertArrayEquals(name, values, matrices.get(name), 0.0));

			cancelled.loadAdapter(untrained);
			cancelled.saveTraining(state, Map.of());
			try (ModelBundle bundle = ModelBundle.load(state)) {
				Assert.assertFalse(bundle.getMetrics().containsKey(InstructionTuning.AVERAGE_LOSS));
			}
		} finally {
			Files.deleteIfExists(untrained);
			Files.deleteIfExists(state);
			training.destroy();
			whole.destroy();
			cancelled.destroy();
		}
	}

	/**
	 * Adapters trained over one padded length load into a tuning of another and give the held-out
	 * examples, cached at that length, the figures they gave at their own: the padding comes after
	 * every position that is scored, which the causal decoder never lets those positions see.
	 *
	 * @throws IOException if the bundle cannot be written or read
	 */
	@Test(timeout = 30 * 60000)
	public void adaptersServeAnotherSequenceLength() throws IOException {
		InstructionTuning tuning = tuning();
		InstructionTuning longer = new InstructionTuning(captioner(), SEQ_LEN + 16, ADAPTED, adapters(), LEARNING_RATE);
		List<InstructionCache> caches = new ArrayList<>();
		Path file = Files.createTempFile("padded-adapter", ".pb");
		try {
			InstructionCache training = tuning.cache(trainingExamples());
			caches.add(training);
			InstructionCache heldOut = tuning.cache(heldOutExamples());
			caches.add(heldOut);
			InstructionCache longerHeldOut = longer.cache(heldOutExamples());
			caches.add(longerHeldOut);

			InstructionEvaluation untrained = longer.score(longerHeldOut, training);
			tuning.train(training, 3);
			tuning.save(file, Map.of(), Map.of());
			tuning.loadAdapter(file);
			longer.loadAdapter(file);

			InstructionEvaluation expected = tuning.score(heldOut, training);
			InstructionEvaluation actual = longer.score(longerHeldOut, training);
			log("seqLen=" + SEQ_LEN + " " + expected + " seqLen=" + longer.getSeqLen() + " " + actual);
			Assert.assertEquals(expected.verdictAccuracy(), actual.verdictAccuracy(), 0.0);
			Assert.assertEquals(expected.meanNegativeLogLikelihood(), actual.meanNegativeLogLikelihood(), 1e-5);
			Assert.assertTrue("the adapters loaded changed the figures",
					Math.abs(untrained.meanNegativeLogLikelihood() - actual.meanNegativeLogLikelihood()) > 1e-3);
		} finally {
			Files.deleteIfExists(file);
			caches.forEach(InstructionCache::destroy);
			tuning.destroy();
			longer.destroy();
		}
	}

	/**
	 * Cached examples outlive the tuning they were cached through: a fresh tuning of the same
	 * captioner, made once the first has trained and been released, scores them as the first did
	 * before it trained, and trains on them.
	 */
	@Test(timeout = 30 * 60000)
	public void cachedExamplesServeAFreshTuning() {
		InstructionTuning first = tuning();
		InstructionTuning fresh = null;
		InstructionCache training = first.cache(trainingExamples());
		InstructionCache heldOut = first.cache(heldOutExamples());
		try {
			InstructionEvaluation untrained = first.score(heldOut, training);
			first.train(training, 2);
			Assert.assertNotEquals("training changes the figures", untrained, first.score(heldOut, training));
			first.destroy();
			first = null;

			fresh = tuning();
			Assert.assertEquals("a fresh tuning starts untrained", untrained, fresh.score(heldOut, training));
			List<Double> losses = fresh.train(training, EPOCHS).getTrainLossHistory();
			Assert.assertTrue("the training loss must fall: " + losses, losses.get(losses.size() - 1) < losses.get(0));
		} finally {
			training.destroy();
			heldOut.destroy();
			if (first != null) first.destroy();
			if (fresh != null) fresh.destroy();
		}
	}

	/**
	 * A captioner {@link Qwen3OmniCaptioner#overlay overlaid} with a tuning's merged projections
	 * answers through them while leaving the checkpoint and the base captioner as they were: untrained
	 * adapters (whose second matrix is zero) merge to the checkpoint's own weights, so the overlaid
	 * captioner answers exactly as the base does; trained ones give an overlaid captioner that answers,
	 * after which the base still gives its own answer and every weight of the checkpoint is
	 * bit-identical. A replacement that names no weight of the decoder is refused.
	 */
	@Test(timeout = 30 * 60000)
	public void overlaidCaptionerAnswersThroughMergedAdapters() {
		InstructionTuning untrained = tuning();
		InstructionTuning tuning = tuning();
		InstructionCache training = tuning.cache(trainingExamples());
		InstructionExample probe = example("probe", 770.0, 0.8, LOUD);
		StateDictionary zero = untrained.getUpperModel().mergedProjections();
		StateDictionary merged = null;
		Qwen3OmniCaptioner same = null;
		Qwen3OmniCaptioner tuned = null;
		try {
			PackedCollection clip = probe.getClips().get(0);
			Map<String, double[]> before = values(checkpoint().getAllWeights());
			String base = captioner().caption(clip, 8);

			same = captioner().overlay(zero);
			Assert.assertEquals(CHECKPOINT_HASH, same.getCheckpointHash(() -> true));
			Assert.assertEquals("the identity needs no cancellation to ask for",
					CHECKPOINT_HASH, same.getCheckpointHash());
			Assert.assertEquals("untrained adapters merge to the checkpoint's own weights",
					base, same.caption(clip, 8));

			tuning.train(training, EPOCHS);
			merged = tuning.getUpperModel().mergedProjections();
			tuned = captioner().overlay(merged);
			String taught = tuned.caption(clip, 8);
			log("base=" + base + " taught=" + taught);
			Assert.assertNotNull(taught);

			tuned.destroy();
			tuned = null;
			Assert.assertEquals("the base answers as before", base, captioner().caption(clip, 8));
			Map<String, double[]> after = values(checkpoint().getAllWeights());
			before.forEach((name, values) ->
					Assert.assertArrayEquals(name + " must be unchanged", values, after.get(name), 0.0));

			Map<String, PackedCollection> strayWeights = new HashMap<>();
			strayWeights.put("model.layers.0.self_attn.no_proj.weight", new PackedCollection(1));
			StateDictionary stray = new StateDictionary(strayWeights);
			Assert.assertThrows(IllegalArgumentException.class, () -> captioner().overlay(stray));
			stray.destroy();
		} finally {
			if (same != null) same.destroy();
			if (tuned != null) tuned.destroy();
			if (merged != null) merged.destroy();
			zero.destroy();
			probe.destroy();
			training.destroy();
			tuning.destroy();
			untrained.destroy();
		}
	}

	/**
	 * The upper layers over an example's cached lower-layer activations give the logits of the whole
	 * decoder run on the example, and, for the same loss, the same gradient for every adapter matrix.
	 */
	@Test(timeout = 30 * 60000)
	public void cachedActivationsGiveTheFullModelsGradients() {
		Qwen3MoeConfig config = captioner().getConfig();
		int split = LAYERS - ADAPTED;
		InstructionTuning tuning = tuning();
		InstructionCache cache = tuning.cache(List.of(example("loud", 440.0, 0.8, LOUD)));

		Map<MemoryData, PackedCollection> fullGradients = new IdentityHashMap<>();
		Map<MemoryData, PackedCollection> upperGradients = new IdentityHashMap<>();
		Qwen3MoeSequenceModel full = new Qwen3MoeSequenceModel(config, captioner().getDecoderWeights(), SEQ_LEN,
				0, LAYERS, split, adapters());
		Qwen3MoeSequenceModel upper = new Qwen3MoeSequenceModel(config, captioner().getDecoderWeights(), SEQ_LEN,
				split, LAYERS, split, adapters());
		full.setParameterUpdate(capture(fullGradients));
		upper.setParameterUpdate(capture(upperGradients));
		upper.getAdapters().values().forEach(adapter -> fill(adapter.getLoraB(), 0.3));
		full.loadAdapterWeights(new StateDictionary(upper.getAdapterWeights()));

		PackedCollection embedded = embedded("loud", 440.0, 0.8, LOUD);
		CompiledModel fullCompiled = full.compile(true);
		CompiledModel upperCompiled = upper.compile(true);
		try {
			PackedCollection target = cache.iterator().next().getExpectedOutput();
			PackedCollection hidden = cache.iterator().next().getInput();
			double[] fullLogits = fullCompiled.forward(embedded).toArray(0, SEQ_LEN * config.vocabSize);
			double[] upperLogits = upperCompiled.forward(hidden).toArray(0, SEQ_LEN * config.vocabSize);
			log("logitsMaxDifference=" + maxDifference(fullLogits, upperLogits));
			Assert.assertArrayEquals("the cached run gives the whole decoder's logits", fullLogits, upperLogits, 1e-9);

			MaskedTokenCrossEntropy loss = new MaskedTokenCrossEntropy();
			PackedCollection gradient = loss.gradient(cp(upperCompiled.getOutput()), cp(target)).evaluate();
			fullCompiled.backward(gradient);
			upperCompiled.backward(gradient);

			Assert.assertEquals("gradients reach the adapter matrices and nothing else",
					upper.getAdapterWeights().size(), upperGradients.size());
			Assert.assertEquals(upperGradients.size(), fullGradients.size());
			Map<String, PackedCollection> fullMatrices = full.getAdapterWeights();
			upper.getAdapterWeights().forEach((name, matrix) -> {
				double[] cached = values(upperGradients.get(matrix.getRootDelegate()));
				double[] whole = values(fullGradients.get(fullMatrices.get(name).getRootDelegate()));
				double scale = Math.max(1e-12, maxAbs(whole));
				log(name + " gradientMaxDifference=" + maxDifference(cached, whole) + " scale=" + scale);
				Assert.assertTrue(name + " has a nonzero gradient", maxAbs(whole) > 0);
				Assert.assertArrayEquals(name + " gradient", whole, cached, 1e-9 * scale);
			});
			gradient.destroy();
		} finally {
			fullCompiled.destroy();
			upperCompiled.destroy();
			embedded.destroy();
			full.destroy();
			upper.destroy();
			cache.destroy();
			tuning.destroy();
		}
	}

	/**
	 * The labels the tuning computes on the device for a cached example are those the chat template
	 * implies: each position's target is the next token, counted in the loss exactly where that token
	 * belongs to the answer (its end marker included), and the verdict, the answer's first token, is
	 * expected at the prompt's last position and nowhere else.
	 */
	@Test(timeout = 10 * 60000)
	public void cachedLabelsMarkTheAnswer() {
		InstructionTuning tuning = tuning();
		InstructionExample example = example("loud", 440.0, 0.8, LOUD);
		int[] rows = captioner().rows(example.getClips());
		int[] tokens = captioner().exchange(QUESTION, LOUD, rows);
		int promptLength = captioner().prompt(QUESTION, rows).length;
		InstructionCache cache = tuning.cache(List.of(example));
		try {
			int width = MaskedTokenCrossEntropy.TARGET_WIDTH;
			double[] expectedTargets = new double[SEQ_LEN * width];
			double[] expectedVerdicts = new double[SEQ_LEN];
			Arrays.fill(expectedVerdicts, -1.0);
			for (int r = 0; r + 1 < tokens.length; r++) {
				expectedTargets[r * width + MaskedTokenCrossEntropy.TOKEN_COLUMN] = tokens[r + 1];
				expectedTargets[r * width + MaskedTokenCrossEntropy.MASK_COLUMN] = r + 1 >= promptLength ? 1.0 : 0.0;
			}
			expectedVerdicts[promptLength - 1] = tokens[promptLength];

			Assert.assertEquals((int) 'y', tokens[promptLength]);
			Assert.assertEquals(List.of(tokens[promptLength]), cache.getVerdictTokens());
			Assert.assertArrayEquals(expectedTargets, values(cache.iterator().next().getExpectedOutput()), 0.0);
			Assert.assertArrayEquals(expectedVerdicts, values(cache.getVerdicts().get(0)), 0.0);
		} finally {
			cache.destroy();
			tuning.destroy();
		}
	}

	/**
	 * An example whose prompt and answer do not fit in the tuning's sequence, or whose clip is too
	 * short, is refused with its name, and so are adapters trained on another checkpoint.
	 *
	 * @throws IOException if the bundle cannot be written
	 */
	@Test(timeout = 10 * 60000)
	public void oversizedExamplesAndForeignAdaptersAreRefused() throws IOException {
		InstructionTuning tuning = tuning();
		Path file = Files.createTempFile("foreign-adapter", ".pb");
		try {
			InstructionRefusedException oversized = Assert.assertThrows(
					"An example longer than the sequence was cached", InstructionRefusedException.class,
					() -> tuning.cache(List.of(example("long", 440.0, 0.8, "yes" + " and on".repeat(20)))).destroy());
			Assert.assertTrue(oversized.getMessage(), oversized.getMessage().contains("Example long takes"));

			InstructionExample tooShort = new InstructionExample("brief",
					List.of(new PackedCollection(1)), QUESTION, "yes");
			InstructionRefusedException refusal = Assert.assertThrows(InstructionRefusedException.class,
					() -> tuning.cache(List.of(tooShort)));
			Assert.assertTrue(refusal.getMessage(), refusal.getMessage().contains("Example brief has a clip"));

			ModelBundle.forAdapter(tuning.getUpperModel().getAdapterWeights(), adapters(), "another-checkpoint")
					.config(InstructionTuning.FIRST_ADAPTED_LAYER, String.valueOf(LAYERS - ADAPTED)).save(file);
			try {
				tuning.loadAdapter(file);
				Assert.fail("Adapters of another checkpoint were loaded");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("another-checkpoint"));
			}
		} finally {
			Files.deleteIfExists(file);
			tuning.destroy();
		}
	}

	/**
	 * A {@link InstructionTuning#setCancellation cancellation} stops caching before the example at
	 * which it answers {@code true}, releasing that example, and stops training and scoring before
	 * their first example, leaving the adapters untrained; it applies whether it is set before or
	 * after the optimizer is made, and once it answers {@code false} the same tuning works again.
	 */
	@Test(timeout = 30 * 60000)
	public void cancellationStopsEveryStep() {
		InstructionTuning tuning = tuning();
		InstructionCache training = null;
		InstructionCache heldOut = null;
		try {
			List<InstructionExample> examples = trainingExamples();
			AtomicInteger asked = new AtomicInteger();
			tuning.setCancellation(() -> asked.incrementAndGet() > 1);
			Assert.assertThrows(CancellationException.class, () -> tuning.cache(examples));
			Assert.assertEquals("asked before each of the first two examples", 2, asked.get());
			Assert.assertTrue("the example it stopped at is released",
					examples.get(1).getClips().get(0).isDestroyed());
			Assert.assertFalse("the next example was never reached",
					examples.get(2).getClips().get(0).isDestroyed());
			examples.subList(2, examples.size()).forEach(InstructionExample::destroy);

			tuning.setCancellation(() -> false);
			InstructionCache cachedTraining = training = tuning.cache(trainingExamples());
			InstructionCache cachedHeldOut = heldOut = tuning.cache(heldOutExamples());
			InstructionEvaluation untrained = tuning.score(heldOut, training);

			tuning.setCancellation(() -> true);
			Assert.assertThrows(CancellationException.class, () -> tuning.score(cachedHeldOut, cachedTraining));
			Assert.assertThrows(CancellationException.class, () -> tuning.train(cachedTraining, 1));

			tuning.setCancellation(() -> false);
			Assert.assertEquals("nothing was trained", untrained, tuning.score(heldOut, training));
			Assert.assertEquals(1, tuning.train(training, 1).getEpochsCompleted());

			tuning.setCancellation(() -> true);
			Assert.assertThrows("the optimizer already made is told too",
					CancellationException.class, () -> tuning.train(cachedTraining, 1));
		} finally {
			if (training != null) training.destroy();
			if (heldOut != null) heldOut.destroy();
			tuning.destroy();
		}
	}

	/**
	 * Adapters trained on another checkpoint, and adapters of another rank or other targets trained on
	 * this one, are refused as a {@link BundleMismatchException}, which tells a bundle that belongs to another model
	 * from any other refused argument.
	 *
	 * @throws IOException if a bundle cannot be written
	 */
	@Test(timeout = 10 * 60000)
	public void adaptersOfAnotherModelAreMismatches() throws IOException {
		InstructionTuning tuning = tuning();
		Path file = Files.createTempFile("mismatched-adapter", ".pb");
		int otherRank = adapters().getRank() + 1;
		Map<String, ModelBundle.Builder> mismatches = Map.of(
				"another-checkpoint", ModelBundle.forAdapter(tuning.getUpperModel().getAdapterWeights(),
						adapters(), "another-checkpoint"),
				"rank is " + otherRank, ModelBundle.forAdapter(tuning.getUpperModel().getAdapterWeights(),
						adapters().rank(otherRank), CHECKPOINT_HASH),
				"targets is [SELF_ATTENTION_QKV]", ModelBundle.forAdapter(tuning.getUpperModel().getAdapterWeights(),
						adapters().targets(AdapterConfig.TargetLayer.SELF_ATTENTION_QKV), CHECKPOINT_HASH));
		try {
			for (Map.Entry<String, ModelBundle.Builder> mismatch : mismatches.entrySet()) {
				mismatch.getValue().config(InstructionTuning.FIRST_ADAPTED_LAYER,
						String.valueOf(LAYERS - ADAPTED)).save(file);
				BundleMismatchException refused = Assert.assertThrows(BundleMismatchException.class,
						() -> tuning.loadAdapter(file));
				Assert.assertTrue(refused.getMessage(), refused.getMessage().contains(mismatch.getKey()));
			}
		} finally {
			Files.deleteIfExists(file);
			tuning.destroy();
		}
	}

	/**
	 * Destroying a tuning that has trained releases the state its Adam update keeps for every
	 * adapter matrix and the gradients its backward pass stores, along with the matrices. The rank
	 * is 5, a factor no other size of the synthetic decoder has, so a block of exactly a matrix's
	 * size belongs to an adapter. The Adam state is three such blocks per matrix (a gradient copy
	 * and two moments), which stay allocated while the tuning is reachable unless it releases them.
	 * The random values the first of each adapter's two matrices is initialized from are such a
	 * block too, and are released once the matrix holds them.
	 */
	@Test(timeout = 30 * 60000)
	public void destroyReleasesAdapterUpdateState() {
		Qwen3OmniCaptioner shared = captioner();
		Set<NativeRef<?>> baseline = allocatedBlocks();
		InstructionTuning tuning = new InstructionTuning(shared, SEQ_LEN, ADAPTED,
				adapters().rank(5), LEARNING_RATE);
		Map<String, PackedCollection> matrices = tuning.getUpperModel().getAdapterWeights();
		int matrixCount = matrices.size();
		long precision = Hardware.getLocalHardware().getPrecision().bytes();
		Set<Long> sizes = matrices.values().stream()
				.map(matrix -> matrix.getMemLength() * precision)
				.collect(Collectors.toSet());

		try (InstructionCache cache = tuning.cache(List.of(example("loud", 440.0, 0.8, LOUD)))) {
			tuning.train(cache, 1);
			long inUse = blocksSince(baseline, sizes::contains).size();
			log("matrices=" + matrixCount + " inUse=" + inUse);
			Assert.assertTrue("each matrix has a gradient copy and two moments: " + inUse,
					inUse >= 4L * matrixCount);
		} finally {
			tuning.destroy();
		}

		long left = settledBlocksSince(baseline, sizes::contains, 0, 2000);
		log("left=" + left);
		Assert.assertEquals("training state was left allocated", 0, left);
		Reference.reachabilityFence(tuning);
	}

	/**
	 * Encoding a clip releases the features and the encoder built for its length, with the buffers
	 * of their layers, and none of the checkpoint: encoding the clip again gives the same rows. A
	 * first encoding runs before the baseline is taken, so that what the compiler keeps for every
	 * later build is part of it.
	 *
	 * <p>Constants scaled while a graph is built belong to the graph rather than to a model, and
	 * are left to garbage collection. Only a constant of fewer than
	 * {@link ScopeSettings#maxConditionSize} elements is, so every block at least that large is a
	 * buffer the encoding must have released. The count is given a moment to settle, because the
	 * temporary destinations of the last kernels are released by completion callbacks that may run
	 * after the encoding has returned.</p>
	 *
	 * <p>The models that own the buffers exist only inside the encoding, so nothing here can keep a
	 * leaked one reachable until the count is taken. The buffers are therefore recorded while the
	 * encoding runs, and none of them may have been reclaimed by the garbage collector.</p>
	 */
	@Test(timeout = 30 * 60000)
	public void encodingReleasesLayerBuffers() {
		Qwen3OmniCaptioner shared = captioner();
		InstructionExample example = example("loud", 440.0, 0.8, LOUD);

		try {
			double[] first = encodeOnce(shared, example);
			Set<NativeRef<?>> baseline = allocatedBlocks();
			long bufferBytes = (long) ScopeSettings.maxConditionSize *
					Hardware.getLocalHardware().getPrecision().bytes();
			List<double[]> encoded = new ArrayList<>();
			Set<NativeRef<?>> used = blocksDuring(baseline, size -> size >= bufferBytes,
					() -> encoded.add(encodeOnce(shared, example)));
			double[] second = encoded.get(0);
			long left = settledBlocksSince(baseline, size -> size >= bufferBytes, 0, 2000);
			log("left=" + left + " leftBytes=" + allocatedSince(baseline));
			Assert.assertEquals("encoding a clip left layer buffers allocated: " +
					describeAllocatedMemory(5), 0, left);
			long collected = used.stream()
					.filter(block -> block.getFreedBy() == ReleaseOrigin.COLLECTED).count();
			log("used=" + used.size() + " collected=" + collected);
			Assert.assertFalse("no layer buffer was seen while encoding", used.isEmpty());
			Assert.assertEquals("layer buffers were left to garbage collection", 0, collected);
			Assert.assertArrayEquals(first, second, 0.0);
		} finally {
			example.destroy();
		}
	}

	/**
	 * Destroying a sequence model releases the buffers of every layer it was assembled from, the
	 * plain and adapted projections handed to its PDSL layers included, and none of the
	 * checkpoint: a second model over the same weights gives the same output. A first model is
	 * built and destroyed before the baseline is taken, so that what the compiler keeps for every
	 * later build is part of it. The sizes read are those {@link #encodingReleasesLayerBuffers()}
	 * reads, for the reason given there.
	 *
	 * <p>The adapter matrices, some of which may be smaller than the sizes counted, are also
	 * asserted destroyed by name.</p>
	 */
	@Test(timeout = 30 * 60000)
	public void destroyReleasesSequenceModelButNotCheckpoint() {
		StateDictionary decoder = captioner().getDecoderWeights();
		long precision = Hardware.getLocalHardware().getPrecision().bytes();
		long bufferBytes = ScopeSettings.maxConditionSize * precision;

		try (PackedCollection input = gaussian(1.0, 1, SEQ_LEN, DIM)) {
			double[] first = runSequenceModel(sequenceModel(decoder), input);

			Set<NativeRef<?>> baseline = allocatedBlocks();
			Qwen3MoeSequenceModel model = sequenceModel(decoder);
			Map<String, PackedCollection> matrices = model.getAdapterWeights();

			double[] second = runSequenceModel(model, input);
			long left = settledBlocksSince(baseline, size -> size >= bufferBytes, 0, 2000);
			log("left=" + left + " leftBytes=" + allocatedSince(baseline));
			Assert.assertEquals("destroying the model left layer buffers allocated", 0, left);
			Assert.assertFalse("the model has no adapters", matrices.isEmpty());
			matrices.forEach((name, matrix) ->
					Assert.assertTrue(name + " was left allocated", matrix.isDestroyed()));
			Reference.reachabilityFence(model);

			decoder.getAllWeights().forEach((name, weight) ->
					Assert.assertFalse(name + " was released", weight.isDestroyed()));
			Assert.assertArrayEquals(first, second, 0.0);
		}
	}

	/**
	 * Builds every layer of the synthetic decoder, the top ones with adapters.
	 *
	 * @param decoder the decoder's checkpoint
	 * @return the model
	 */
	private Qwen3MoeSequenceModel sequenceModel(StateDictionary decoder) {
		return new Qwen3MoeSequenceModel(captioner().getConfig(), decoder, SEQ_LEN,
				0, LAYERS, LAYERS - ADAPTED, adapters().rank(5));
	}

	/**
	 * Compiles a model for inference, runs it once and destroys it.
	 *
	 * @param model the model
	 * @param input the input of the run
	 * @return the values of the output
	 */
	private double[] runSequenceModel(Qwen3MoeSequenceModel model, PackedCollection input) {
		CompiledModel compiled = model.compile(false);
		try {
			return compiled.forward(input).toArray();
		} finally {
			compiled.destroy();
			model.destroy();
		}
	}

	/**
	 * Encodes the one clip of an example and releases the encoding.
	 *
	 * @param captioner the captioner
	 * @param example   the example
	 * @return the values of the encoding
	 */
	private double[] encodeOnce(Qwen3OmniCaptioner captioner, InstructionExample example) {
		try (PackedCollection encoding = captioner.encode(example.getClips()).get(0)) {
			return encoding.toArray();
		}
	}

	/**
	 * Runs {@code work} and returns the blocks allocated since {@code baseline} that were seen while
	 * it ran, whether or not they have been released, by looking every few milliseconds.
	 *
	 * @param baseline the blocks allocated before the work
	 * @param size     accepts the sizes to record, in bytes
	 * @param work     the work to run on the calling thread
	 * @return the blocks seen
	 */
	private Set<NativeRef<?>> blocksDuring(Set<NativeRef<?>> baseline, LongPredicate size, Runnable work) {
		Set<NativeRef<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		AtomicBoolean running = new AtomicBoolean(true);
		CompletableFuture<Void> recording = CompletableFuture.runAsync(() -> {
			while (running.get()) {
				seen.addAll(blocksSince(baseline, size));
				LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
			}
		});

		try {
			work.run();
		} finally {
			running.set(false);
			recording.join();
		}

		return seen;
	}

	/**
	 * Records the peak memory of the cache step (lower layers over one example) and of one training
	 * step (one Adam step of the upper layers over one cached example) at the published checkpoint's
	 * depth, 48 decoder layers with the top four adapted at rank 8, on synthetic weights of the toy
	 * width. The peak is the growth of the tracked memory of the hardware's memory providers over its
	 * settled value before the step, sampled every {@link MemoryPeakSampler#TICK_MILLIS} ms and once more at
	 * the step's end; it is a lower bound, since a spike between samples can be missed.
	 */
	@Test(timeout = 40 * 60000)
	public void peakMemoryOfCacheAndTrainingSteps() {
		if (skipLongTests) return;

		int layers = 48;
		int adapted = 4;
		StateDictionary deep = decoderWeights(layers);
		Qwen3MoeConfig config = new Qwen3MoeConfig(DIM, HIDDEN, layers, HEADS, KV_HEADS, HEAD_SIZE,
				vocabularySize(), SEQ_LEN, 10000.0, EXPERTS, EXPERTS_PER_TOKEN, true, 1e-6);
		AdapterConfig rank8 = new AdapterConfig().rank(8).alpha(16.0)
				.targets(AdapterConfig.TargetLayer.SELF_ATTENTION_QKV, AdapterConfig.TargetLayer.SELF_ATTENTION_OUT);
		int split = layers - adapted;
		Qwen3MoeSequenceModel lower = new Qwen3MoeSequenceModel(config, deep, SEQ_LEN, 0, split, split, rank8);
		Qwen3MoeSequenceModel upper = new Qwen3MoeSequenceModel(config, deep, SEQ_LEN, split, layers, split, rank8);
		PackedCollection input = gaussian(1.0, 1, SEQ_LEN, DIM);
		PackedCollection hidden = new PackedCollection(lower.getOutputShape());
		PackedCollection target = new PackedCollection(shape(SEQ_LEN, MaskedTokenCrossEntropy.TARGET_WIDTH));
		target.fill(1, 1);

		CompiledModel[] compiled = new CompiledModel[2];
		long cacheGrowth;
		long trainingGrowth;
		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			cacheGrowth = peakGrowth(sampler, "cache layers=" + layers + " seqLen=" + SEQ_LEN, () -> {
				compiled[0] = lower.compile(false);
				hidden.setFrom(0, compiled[0].forward(input));
			});

			double[] loss = new double[1];
			trainingGrowth = peakGrowth(sampler, "training adapted=" + adapted + " rank=8", () -> {
				upper.setParameterUpdate(new AdamOptimizer(1e-3, 0.9, 0.999));
				compiled[1] = upper.compile(true);
				ModelOptimizer optimizer = new ModelOptimizer(compiled[1]);
				optimizer.setLossFunction(new MaskedTokenCrossEntropy());
				optimizer.setDataset(() -> Dataset.of(List.of(ValueTarget.of(hidden, target))));
				loss[0] = optimizer.optimize(1).getFinalTrainLoss();
			});
			Assert.assertTrue(Double.isFinite(loss[0]));
		} finally {
			for (CompiledModel model : compiled) if (model != null) model.destroy();
			lower.destroy();
			upper.destroy();
			input.destroy();
			hidden.destroy();
			target.destroy();
			deep.destroy();
		}

		Assert.assertTrue("the cache step allocates its activations", cacheGrowth > 0);
		Assert.assertTrue("the training step allocates its activations", trainingGrowth > 0);
	}

	/**
	 * Runs one stage of work and logs and returns how far the tracked memory rose above its value
	 * before the stage. The heap is collected and settled first, so that memory released by
	 * collections created earlier does not mask what the stage allocates.
	 *
	 * @param sampler the running sampler
	 * @param stage   the stage's description, for the log
	 * @param work    the stage
	 * @return the growth of the peak tracked memory over the settled baseline, in bytes
	 */
	private long peakGrowth(MemoryPeakSampler sampler, String stage, Runnable work) {
		MemoryPeakSampler.Reading baseline = sampler.settle();
		sampler.resetPeaks();
		long start = System.nanoTime();
		work.run();
		sampler.sampleTracked();
		long peak = sampler.getPeakTracked();
		log(stage + " baselineTrackedMB=" + baseline.tracked() / MemoryPeakSampler.MB
				+ " peakTrackedMB=" + peak / MemoryPeakSampler.MB
				+ " peakGrowthMB=" + (peak - baseline.tracked()) / MemoryPeakSampler.MB
				+ " peakPhysicalMB=" + sampler.getPeakPhysical() / MemoryPeakSampler.MB
				+ " seconds=" + (System.nanoTime() - start) / 1e9);
		return peak - baseline.tracked();
	}

	/**
	 * Checks that the plain upper layers built over the checkpoint overlaid with the tuning's merged
	 * projections give, for a cached example, the logits the adapted upper layers give.
	 *
	 * @param tuning the trained tuning
	 * @param cache  cached examples
	 */
	private void assertMergedOverlayMatches(InstructionTuning tuning, InstructionCache cache) {
		Qwen3MoeSequenceModel adapted = tuning.getUpperModel();
		StateDictionary merged = adapted.mergedProjections();
		StateDictionary decoder = captioner().getDecoderWeights();
		Qwen3MoeSequenceModel plain = new Qwen3MoeSequenceModel(captioner().getConfig(), decoder.overlay(merged),
				SEQ_LEN, adapted.getFirstLayer(), LAYERS, LAYERS, adapters());
		Qwen3MoeSequenceModel copy = new Qwen3MoeSequenceModel(captioner().getConfig(), decoder,
				SEQ_LEN, adapted.getFirstLayer(), LAYERS, adapted.getFirstLayer(), adapters());
		copy.loadAdapterWeights(new StateDictionary(adapted.getAdapterWeights()));
		CompiledModel plainCompiled = plain.compile(false);
		CompiledModel copyCompiled = copy.compile(false);
		try {
			PackedCollection hidden = cache.iterator().next().getInput();
			int size = SEQ_LEN * captioner().getConfig().vocabSize;
			double[] expected = copyCompiled.forward(hidden).toArray(0, size);
			double[] actual = plainCompiled.forward(hidden).toArray(0, size);
			log("mergedOverlayMaxDifference=" + maxDifference(expected, actual));
			Assert.assertArrayEquals("merged adapters compute what the adapted layers compute",
					expected, actual, 1e-6 * Math.max(1.0, maxAbs(expected)));
		} finally {
			plainCompiled.destroy();
			copyCompiled.destroy();
			plain.destroy();
			copy.destroy();
			merged.destroy();
		}
	}

	/**
	 * Creates a tuning of the shared captioner with the toy settings.
	 *
	 * @return the tuning
	 */
	private InstructionTuning tuning() {
		return tuning(LEARNING_RATE);
	}

	/**
	 * Creates a tuning of the shared captioner with the toy settings but another learning rate.
	 *
	 * @param learningRate the learning rate of the adapters' updates
	 * @return the tuning
	 */
	private InstructionTuning tuning(double learningRate) {
		return new InstructionTuning(captioner(), SEQ_LEN, ADAPTED, adapters(), learningRate);
	}

	/**
	 * Returns the adapter configuration of the toy settings: rank {@value #RANK} on the attention's
	 * query, key, value and output projections.
	 *
	 * @return the adapter configuration
	 */
	private static AdapterConfig adapters() {
		return new AdapterConfig().rank(RANK).alpha(ALPHA)
				.targets(AdapterConfig.TargetLayer.SELF_ATTENTION_QKV, AdapterConfig.TargetLayer.SELF_ATTENTION_OUT);
	}

	/**
	 * Returns the toy training set: three loud and three quiet tones of different pitches.
	 *
	 * @return the examples
	 */
	private List<InstructionExample> trainingExamples() {
		List<InstructionExample> examples = new ArrayList<>();
		double[] pitches = { 220.0, 330.0, 550.0 };
		for (double pitch : pitches) {
			examples.add(example("loud-" + pitch, pitch, 0.8, LOUD));
			examples.add(example("quiet-" + pitch, pitch, 0.01, QUIET));
		}
		return examples;
	}

	/**
	 * Returns the toy held-out set: a loud and a quiet tone of a pitch not trained on.
	 *
	 * @return the examples
	 */
	private List<InstructionExample> heldOutExamples() {
		return List.of(example("loud-held-out", 770.0, 0.8, LOUD), example("quiet-held-out", 770.0, 0.01, QUIET));
	}

	/**
	 * Creates a toy example: a tone, the question and an answer.
	 *
	 * @param name      the example's name
	 * @param pitch     the tone's frequency, in Hz
	 * @param amplitude the tone's amplitude
	 * @param answer    the answer
	 * @return the example
	 */
	private InstructionExample example(String name, double pitch, double amplitude, String answer) {
		PackedCollection tone = sin(integers(0, SAMPLES)
				.multiply(c(2 * Math.PI * pitch / Qwen3OmniAudioConfig.WHISPER_SAMPLE_RATE)))
				.multiply(c(amplitude)).evaluate();
		return new InstructionExample(name, List.of(tone), QUESTION, answer);
	}

	/**
	 * Returns the decoder's input for a toy example, as the tuning embeds it.
	 *
	 * @param name      the example's name
	 * @param pitch     the tone's frequency, in Hz
	 * @param amplitude the tone's amplitude
	 * @param answer    the answer
	 * @return the {@code [1, SEQ_LEN, DIM]} input
	 */
	private PackedCollection embedded(String name, double pitch, double amplitude, String answer) {
		InstructionExample example = example(name, pitch, amplitude, answer);
		List<PackedCollection> encodings = captioner().encode(example.getClips());
		try {
			int[] tokens = captioner().exchange(QUESTION, answer, captioner().rows(example.getClips()));
			return captioner().embed(tokens, encodings, SEQ_LEN);
		} finally {
			encodings.forEach(PackedCollection::destroy);
			example.destroy();
		}
	}

	/**
	 * Returns the shared synthetic checkpoint, creating the captioner first if need be.
	 *
	 * @return the checkpoint
	 */
	private StateDictionary checkpoint() {
		captioner();
		return checkpoint;
	}

	/**
	 * Returns the captioner shared by the tests, creating it over a new synthetic checkpoint the first
	 * time.
	 *
	 * @return the captioner
	 */
	private Qwen3OmniCaptioner captioner() {
		synchronized (VerdictFineTuningTest.class) {
			if (captioner == null) {
				try {
					Map<String, PackedCollection> weights = new HashMap<>();
					decoderWeights(LAYERS).getAllWeights().forEach((key, value) -> weights.put("thinker." + key, value));
					towerWeights().forEach((key, value) -> weights.put("thinker.audio_tower." + key, value));
					checkpoint = new StateDictionary(weights);
					captioner = Qwen3OmniCaptioner.load(checkpoint, config(), tokenizer(), CHECKPOINT_HASH, 0.5, 8);
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			}

			return captioner;
		}
	}

	/**
	 * Returns the synthetic checkpoint's {@code config.json}.
	 *
	 * @return the configuration
	 * @throws IOException if it cannot be parsed
	 */
	private static JsonNode config() throws IOException {
		return new ObjectMapper().readTree("{\"thinker_config\": {\"audio_token_id\": " + (256 + 3) + ","
				+ " \"text_config\": {\"num_experts_per_tok\": " + EXPERTS_PER_TOKEN + ", \"norm_topk_prob\": true,"
				+ " \"rope_theta\": 10000.0, \"rms_norm_eps\": 1e-6},"
				+ " \"audio_config\": {\"num_mel_bins\": " + BANDS + ", \"encoder_attention_heads\": 2,"
				+ " \"n_window\": 8, \"n_window_infer\": 32}}}");
	}

	/**
	 * Returns the number of tokens of the synthetic vocabulary: every byte, then the markers.
	 *
	 * @return the vocabulary size
	 */
	private static int vocabularySize() {
		return 256 + MARKERS.length;
	}

	/**
	 * Writes the synthetic tokenizer's files, every byte-level character as a token and the chat
	 * template's markers as added tokens, and reads it back as the captioner would.
	 *
	 * @return the tokenizer
	 * @throws IOException if the files cannot be written or read
	 */
	private static Qwen3Tokenizer tokenizer() throws IOException {
		Path directory = Files.createTempDirectory("verdict-tokenizer");
		try {
			Map<String, Integer> vocab = new LinkedHashMap<>();
			ByteLevelEncoder.getByteToCharMapping().forEach((b, c) -> vocab.put(String.valueOf(c), b));
			Map<String, Object> added = new LinkedHashMap<>();
			for (int i = 0; i < MARKERS.length; i++) {
				added.put(String.valueOf(256 + i), Map.of("content", MARKERS[i], "special", true));
			}

			ObjectMapper json = new ObjectMapper();
			Files.writeString(directory.resolve("vocab.json"), json.writeValueAsString(vocab));
			Files.writeString(directory.resolve("merges.txt"), "#version: 0.2\n");
			Files.writeString(directory.resolve("tokenizer_config.json"),
					json.writeValueAsString(Map.of("added_tokens_decoder", added)));
			return Qwen3Tokenizer.fromCheckpoint(directory.toString());
		} finally {
			for (String file : List.of("vocab.json", "merges.txt", "tokenizer_config.json")) {
				Files.deleteIfExists(directory.resolve(file));
			}
			Files.delete(directory);
		}
	}

	/**
	 * Creates synthetic decoder weights under the names of a Hugging Face Qwen3 MoE decoder.
	 *
	 * @param layers the number of decoder layers
	 * @return the weights
	 */
	private StateDictionary decoderWeights(int layers) {
		int width = HEADS * HEAD_SIZE;
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("model.embed_tokens.weight", gaussian(1.0, vocabularySize(), DIM));
		weights.put("model.norm.weight", norm(DIM));
		weights.put("lm_head.weight", gaussian(1.0 / Math.sqrt(DIM), vocabularySize(), DIM));
		for (int l = 0; l < layers; l++) {
			String layer = "model.layers." + l + ".";
			weights.put(layer + "input_layernorm.weight", norm(DIM));
			weights.put(layer + "self_attn.q_proj.weight", gaussian(1.0 / Math.sqrt(DIM), width, DIM));
			weights.put(layer + "self_attn.k_proj.weight", gaussian(1.0 / Math.sqrt(DIM), KV_HEADS * HEAD_SIZE, DIM));
			weights.put(layer + "self_attn.v_proj.weight", gaussian(1.0 / Math.sqrt(DIM), KV_HEADS * HEAD_SIZE, DIM));
			weights.put(layer + "self_attn.o_proj.weight", gaussian(1.0 / Math.sqrt(width), DIM, width));
			weights.put(layer + "self_attn.q_norm.weight", norm(HEAD_SIZE));
			weights.put(layer + "self_attn.k_norm.weight", norm(HEAD_SIZE));
			weights.put(layer + "post_attention_layernorm.weight", norm(DIM));
			weights.put(layer + "mlp.gate.weight", gaussian(1.0, EXPERTS, DIM));
			for (int e = 0; e < EXPERTS; e++) {
				String expert = layer + "mlp.experts." + e + ".";
				weights.put(expert + "gate_proj.weight", gaussian(1.0 / Math.sqrt(DIM), HIDDEN, DIM));
				weights.put(expert + "up_proj.weight", gaussian(1.0 / Math.sqrt(DIM), HIDDEN, DIM));
				weights.put(expert + "down_proj.weight", gaussian(1.0 / Math.sqrt(HIDDEN), DIM, HIDDEN));
			}
		}
		return new StateDictionary(weights);
	}

	/**
	 * Creates synthetic audio tower weights under the names {@code /pdsl/qwen3_omni_audio.pdsl} reads,
	 * one encoder layer {@value #TOWER_WIDTH} wide, projecting into the decoder's width.
	 *
	 * @return the weights
	 */
	private Map<String, PackedCollection> towerWeights() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("conv2d1.weight", gaussian(0.5, CHANNELS, 1, 3, 3));
		weights.put("conv2d2.weight", gaussian(0.3, CHANNELS, CHANNELS, 3, 3));
		weights.put("conv2d3.weight", gaussian(0.3, CHANNELS, CHANNELS, 3, 3));
		for (String conv : List.of("conv2d1", "conv2d2", "conv2d3")) {
			weights.put(conv + ".bias", gaussian(0.1, CHANNELS));
		}

		weights.put("conv_out.weight", gaussian(0.5, TOWER_WIDTH, CHANNELS * BANDS / 8));
		String layer = "layers.0.";
		for (String norm : List.of("self_attn_layer_norm", "final_layer_norm")) {
			weights.put(layer + norm + ".weight", norm(TOWER_WIDTH));
			weights.put(layer + norm + ".bias", gaussian(0.1, TOWER_WIDTH));
		}
		for (String projection : List.of("q_proj", "k_proj", "v_proj", "out_proj")) {
			weights.put(layer + "self_attn." + projection + ".weight", gaussian(0.35, TOWER_WIDTH, TOWER_WIDTH));
			weights.put(layer + "self_attn." + projection + ".bias", gaussian(0.1, TOWER_WIDTH));
		}
		weights.put(layer + "fc1.weight", gaussian(0.35, TOWER_HIDDEN, TOWER_WIDTH));
		weights.put(layer + "fc1.bias", gaussian(0.1, TOWER_HIDDEN));
		weights.put(layer + "fc2.weight", gaussian(0.25, TOWER_WIDTH, TOWER_HIDDEN));
		weights.put(layer + "fc2.bias", gaussian(0.1, TOWER_WIDTH));
		weights.put("ln_post.weight", norm(TOWER_WIDTH));
		weights.put("ln_post.bias", gaussian(0.1, TOWER_WIDTH));
		weights.put("proj1.weight", gaussian(0.35, TOWER_WIDTH, TOWER_WIDTH));
		weights.put("proj1.bias", gaussian(0.1, TOWER_WIDTH));
		weights.put("proj2.weight", gaussian(0.35, DIM, TOWER_WIDTH));
		weights.put("proj2.bias", gaussian(0.1, DIM));
		return weights;
	}

	/**
	 * Returns a parameter update that leaves the weights unchanged and stores each gradient it is
	 * given in a new collection, keyed by the root memory of the weights it is the gradient of.
	 *
	 * @param captured the map receiving one gradient collection per weight
	 * @return the capturing parameter update
	 */
	private ParameterUpdate<PackedCollection> capture(Map<MemoryData, PackedCollection> captured) {
		return (name, weights, gradient) -> {
			PackedCollection destination = new PackedCollection(shape(gradient));
			for (MemoryData region : MemoryRegionList.providers(Process.asProcess(weights)).getRegions()) {
				captured.put(region.getRootDelegate(), destination);
			}
			return a(name + " capture", each(p(destination)), gradient);
		};
	}

	/**
	 * Reads every collection of a map to the host, for exact comparison.
	 *
	 * @param collections the collections, by name
	 * @return their values, by name
	 */
	private static Map<String, double[]> values(Map<String, PackedCollection> collections) {
		Map<String, double[]> values = new HashMap<>();
		collections.forEach((name, collection) -> values.put(name, values(collection)));
		return values;
	}

	/**
	 * Reads a collection to the host.
	 *
	 * @param collection the collection
	 * @return its values
	 */
	private static double[] values(PackedCollection collection) {
		return collection.toArray(0, collection.getShape().getTotalSize());
	}

	/**
	 * Rounds every value to the nearest single-precision value, the precision a bundle stores.
	 *
	 * @param values the values
	 * @return the rounded values
	 */
	private static double[] singlePrecision(double[] values) {
		double[] rounded = new double[values.length];
		for (int i = 0; i < values.length; i++) rounded[i] = (float) values[i];
		return rounded;
	}

	/**
	 * Returns the largest absolute difference between two arrays of the same length.
	 *
	 * @param a the first array
	 * @param b the second array
	 * @return the largest difference
	 */
	private static double maxDifference(double[] a, double[] b) {
		double max = 0.0;
		for (int i = 0; i < a.length; i++) max = Math.max(max, Math.abs(a[i] - b[i]));
		return max;
	}

	/**
	 * Returns the largest absolute value of an array.
	 *
	 * @param a the array
	 * @return the largest absolute value
	 */
	private static double maxAbs(double[] a) {
		double max = 0.0;
		for (double v : a) max = Math.max(max, Math.abs(v));
		return max;
	}

	/**
	 * Requires a figure to be a fraction, between zero and one.
	 *
	 * @param label the figure's name
	 * @param value the figure
	 */
	private static void assertFraction(String label, double value) {
		Assert.assertTrue(label + " is " + value, value >= 0.0 && value <= 1.0);
	}

	/**
	 * Creates normally distributed values with the given standard deviation.
	 *
	 * @param scale the standard deviation
	 * @param dims  the shape
	 * @return the values
	 */
	private PackedCollection gaussian(double scale, int... dims) {
		return fill(new PackedCollection(shape(dims)), scale);
	}

	/**
	 * Overwrites a collection with normally distributed values of the given standard deviation.
	 *
	 * @param values the collection to fill
	 * @param scale  the standard deviation
	 * @return {@code values}
	 */
	private PackedCollection fill(PackedCollection values, double scale) {
		randn(values.getShape(), random).multiply(scale).into(values.traverseEach()).evaluate();
		return values;
	}

	/**
	 * Creates normalization weights near one.
	 *
	 * @param size the number of weights
	 * @return the weights
	 */
	private PackedCollection norm(int size) {
		PackedCollection values = new PackedCollection(shape(size));
		randn(shape(size), random).multiply(0.1).add(1.0).into(values.traverseEach()).evaluate();
		return values;
	}
}
