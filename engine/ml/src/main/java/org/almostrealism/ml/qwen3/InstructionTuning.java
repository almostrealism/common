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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionContainer;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.ml.BundleMismatchException;
import org.almostrealism.ml.ModelBundle;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.optimize.AdamOptimizer;
import org.almostrealism.optimize.MaskedTokenCrossEntropy;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.TrainingProgress;
import org.almostrealism.optimize.TrainingResult;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.time.SignalTooShortException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Instruction fine-tuning of an audio-to-text {@link Qwen3OmniCaptioner}: low-rank adapters on the
 * attention projections of the top {@code N} decoder layers are trained to answer questions about
 * clips, while every weight of the checkpoint stays as it is.
 *
 * <p>The decoder is split where the adapters begin. The lower layers, {@code [0, layers - N)}, carry
 * no adapter and are frozen, so what they compute for an example never changes: {@link #cache}
 * runs each example through them once (its clips encoded, its prompt and answer laid out as the
 * chat template lays them out at inference, and padded to {@code seqLen} positions) and keeps the
 * hidden state they leave. Training then runs only the upper layers and the head, over the cached
 * states, which is exact: the upper run of a {@link Qwen3MoeSequenceModel} over the lower run's
 * output computes what the whole decoder computes, and the gradients of the adapters are those of
 * the whole decoder. The memory a step needs is that of the upper {@code N} layers' activations, and
 * the lower layers' weights are read once per example rather than once per step.</p>
 *
 * <p>{@link #train} is a run of the {@link ModelOptimizer} over the cache, with
 * {@link AdamOptimizer Adam} updating the adapter matrices (the only weights that are not frozen)
 * and the {@link MaskedTokenCrossEntropy masked token cross-entropy} of the answer as the loss.
 * {@link #score} reports the {@link InstructionEvaluation figures} of held-out examples, and
 * {@link #save}/{@link #loadAdapter} write and read the adapters as a {@link ModelBundle} that names
 * the checkpoint they were trained on. A bundle written between two epochs of a training with
 * {@link #saveTraining} also holds the state of the Adam updates, so that a tuning that loads it
 * trains on as the one that wrote it would have.</p>
 *
 * <p>The lower layers are compiled the first time an example is cached and the upper layers the
 * first time anything is trained or evaluated, so the two never hold their activations at the same
 * time unless both are in use. The captioner owns the checkpoint and must outlive this tuning;
 * {@link #destroy()} releases what the tuning compiled and allocated, the adapters among them, and
 * leaves the checkpoint alone.</p>
 */
public class InstructionTuning implements Destroyable, CodeFeatures {

	/** Bundle configuration key of the number of adapted layers, {@code N}. */
	public static final String ADAPTED_LAYERS = "adapted_layers";

	/** Bundle configuration key of the first adapted layer, {@code layers - N}. */
	public static final String FIRST_ADAPTED_LAYER = "first_adapted_layer";

	/** Bundle configuration key of the number of positions the adapters were trained over. */
	public static final String SEQ_LEN = "seq_len";

	/** Bundle configuration key of the projections the adapters wrap. */
	public static final String TARGETS = "targets";

	/** Bundle metric of the average loss of the last epoch trained, beside the training state. */
	public static final String AVERAGE_LOSS = "average_loss";

	/** The captioner whose decoder is tuned, which encodes the clips and lays out the prompts. */
	private final Qwen3OmniCaptioner captioner;

	/** The number of positions every example is padded to. */
	private final int seqLen;

	/** The frozen lower layers, whose output is cached. */
	private final Qwen3MoeSequenceModel lower;

	/** The adapted upper layers and the head, which are trained. */
	private final Qwen3MoeSequenceModel upper;

	/** The learning rate of the adapters' Adam updates. */
	private final double learningRate;

	/** The compiled lower layers, or null until an example is first cached. */
	private CompiledModel lowerCompiled;

	/** The compiled upper layers, with their backward pass, or null until first needed. */
	private CompiledModel upperCompiled;

	/**
	 * The Adam update installed on the upper layers, or null until they are first compiled. It owns
	 * the state it keeps for every adapter matrix, and is released after {@link #upperCompiled}.
	 */
	private AdamOptimizer adapterUpdate;

	/** The training loop over the compiled upper layers, or null until first needed. */
	private ModelOptimizer optimizer;

	/** The verdict collection of the example being scored. */
	private final CollectionContainer verdict;

	/** The token targets of the example being scored. */
	private final CollectionContainer target;

	/**
	 * The sums over the examples scored so far of the verdict matches and of the answers' mean
	 * negative log likelihoods, in that order.
	 */
	private final PackedCollection totals;

	/** The operation that adds the scores of the current example to {@link #totals}. */
	private Runnable scoring;

	/**
	 * Every token id of the vocabulary, in order, computed on the device, from which an example's
	 * targets copy their tokens by offset so that no token value is written from the host.
	 */
	private final PackedCollection tokenIds;

	/** The prompt length, the length and the verdict token of the example being cached. */
	private final PackedCollection lengths;

	/** The token that follows each position of the example being cached, and 0 past its end. */
	private final PackedCollection nextTokens;

	/** The targets {@link #labelling} computes for the example being cached. */
	private final PackedCollection labelTargets;

	/** The verdicts {@link #labelling} computes for the example being cached. */
	private final PackedCollection labelVerdicts;

	/** The operation that computes {@link #labelTargets} and {@link #labelVerdicts}, or null until first needed. */
	private Runnable labelling;

	/** Whether {@link #tokenIds} has been computed. */
	private boolean tokenIdsReady;

	/** Whether the caller has asked the work in progress to stop; see {@link #setCancellation}. */
	private BooleanSupplier cancellation = () -> false;

	/** What is told of each finished epoch of training, or null; see {@link #setProgressCallback}. */
	private Consumer<TrainingProgress> progress;

	/**
	 * Prepares the tuning of a captioner's decoder.
	 *
	 * @param captioner     the captioner, which must outlive this tuning
	 * @param seqLen        the number of positions every example is padded to; an example whose
	 *                      prompt and answer are longer is refused when it is cached
	 * @param adaptedLayers the number {@code N} of top decoder layers that carry adapters, at least one
	 *                      and fewer than the decoder's layers
	 * @param adapters      the rank, scale and targeted projections of the adapters
	 * @param learningRate  the learning rate of the adapters' Adam updates
	 * @throws IllegalArgumentException if {@code adaptedLayers} or {@code seqLen} is out of range
	 */
	public InstructionTuning(Qwen3OmniCaptioner captioner, int seqLen, int adaptedLayers,
							 AdapterConfig adapters, double learningRate) {
		Qwen3MoeConfig config = captioner.getConfig();
		if (adaptedLayers < 1 || adaptedLayers >= config.layerCount) {
			throw new IllegalArgumentException("Between 1 and " + (config.layerCount - 1) + " of the "
					+ config.layerCount + " layers can be adapted, not " + adaptedLayers);
		}

		int split = config.layerCount - adaptedLayers;
		this.captioner = captioner;
		this.seqLen = seqLen;
		this.learningRate = learningRate;
		this.lower = new Qwen3MoeSequenceModel(config, captioner.getDecoderWeights(), seqLen, 0, split, split, adapters);
		this.upper = new Qwen3MoeSequenceModel(config, captioner.getDecoderWeights(), seqLen, split,
				config.layerCount, split, adapters);
		this.verdict = container(shape(seqLen).traverseEach());
		this.target = container(shape(seqLen, MaskedTokenCrossEntropy.TARGET_WIDTH).traverseEach());
		this.totals = new PackedCollection(2);
		this.tokenIds = new PackedCollection(shape(config.vocabSize));
		this.lengths = new PackedCollection(3);
		this.nextTokens = new PackedCollection(shape(seqLen));
		this.labelTargets = new PackedCollection(shape(seqLen, MaskedTokenCrossEntropy.TARGET_WIDTH));
		this.labelVerdicts = new PackedCollection(shape(seqLen));
	}

	/**
	 * Returns the number of positions every example is padded to.
	 *
	 * @return the sequence length
	 */
	public int getSeqLen() { return seqLen; }

	/**
	 * Returns the captioner whose decoder this tuning adapts, for which its examples are prepared.
	 *
	 * @return the captioner
	 */
	public Qwen3OmniCaptioner getCaptioner() { return captioner; }

	/**
	 * Returns the adapted upper layers and the head, whose adapters are what this tuning trains.
	 *
	 * @return the upper model
	 */
	public Qwen3MoeSequenceModel getUpperModel() { return upper; }

	/**
	 * Returns the frozen lower layers, whose output {@link #cache} keeps.
	 *
	 * @return the lower model
	 */
	public Qwen3MoeSequenceModel getLowerModel() { return lower; }

	/**
	 * Sets what tells {@link #cache}, {@link #train} and {@link #score} to stop. It is asked
	 * before each example (each sample, for training), and while {@link #cache}, {@link #save} or
	 * {@link #loadAdapter} reads a checkpoint not hashed yet; once it answers {@code true}, the work
	 * stops with a {@link CancellationException}. A cache being built is released; training
	 * leaves the adapters with the updates of the examples trained so far, part way through an
	 * epoch.
	 *
	 * @param cancellation answers whether to stop; never null
	 */
	public void setCancellation(BooleanSupplier cancellation) {
		this.cancellation = Objects.requireNonNull(cancellation, "cancellation");
		if (optimizer != null) optimizer.setCancellation(cancellation);
	}

	/**
	 * Sets what {@link #train} tells at the end of each epoch: the {@link ModelOptimizer}'s
	 * {@link ModelOptimizer#setProgressCallback progress}, given once the epoch's work has finished
	 * and before any decision to stop, so that the adapters can be {@link #save saved} as that epoch
	 * left them. A caller that keeps every epoch this way trains in one run, which is the same
	 * computation as a run without the callback. A runtime exception the callback throws ends
	 * {@link #train} after that epoch and is passed on unchanged, as the optimizer documents.
	 *
	 * @param progress told of each finished epoch, or null for none
	 */
	public void setProgressCallback(Consumer<TrainingProgress> progress) {
		this.progress = progress;
		if (optimizer != null) optimizer.setProgressCallback(progress);
	}

	/**
	 * Stops the work in progress if the {@link #setCancellation cancellation} asks for it.
	 *
	 * @throws CancellationException if it does
	 */
	private void checkCancelled() {
		if (cancellation.getAsBoolean()) throw new CancellationException("Instruction tuning was cancelled");
	}

	/**
	 * Returns the number of positions an example takes: its prompt, as the chat template lays it out
	 * for its clips and question, followed by its answer and the end of the message.
	 *
	 * @param example the example
	 * @return the number of tokens of the example's sequence
	 */
	public int length(InstructionExample example) {
		return captioner.exchange(example.getQuestion(), example.getAnswer(), captioner.rows(example.getClips())).length;
	}

	/**
	 * Runs examples through the frozen lower layers and keeps what the upper layers train on. Each
	 * example's clips are {@link Qwen3OmniCaptioner#encode encoded}, its tokens
	 * {@link Qwen3OmniCaptioner#embed embedded} with the encodings in place of the audio
	 * placeholders, and the lower layers' output copied into the cache, with the
	 * {@link InstructionCache targets} of its answer. Each example is
	 * {@link InstructionExample#destroy() released} once it is cached, so an iterable that loads
	 * the examples as it is iterated holds one example's clips at a time.
	 *
	 * <p>The checkpoint's {@link Qwen3OmniCaptioner#getCheckpointHash identity}, which
	 * {@link #save} records and {@link #loadAdapter} requires, is worked out before the first example
	 * unless it is known already. A checkpoint loaded from a directory is read once for it, so files
	 * replaced since they were loaded are refused here, rather than when adapters trained for hours
	 * are to be saved.</p>
	 *
	 * <p>Any failure, a {@link #setCancellation cancellation} or an exception thrown by the
	 * iterable itself among them, releases the cache built so far before it is passed on.</p>
	 *
	 * @param examples the examples
	 * @return the cache, owned by the caller
	 * @throws InstructionRefusedException if an example's sequence is longer than {@link #getSeqLen()}
	 *                                     positions, or one of its clips is too short for the
	 *                                     captioner's features
	 * @throws CancellationException       if the cancellation asked for caching to stop
	 * @throws UncheckedIOException        if the checkpoint cannot be read for its identity
	 * @throws IllegalStateException       if the checkpoint's identity is not known yet and its files
	 *                                     are no longer the ones the captioner was loaded from
	 */
	public InstructionCache cache(Iterable<InstructionExample> examples) {
		captioner.getCheckpointHash(cancellation);
		return Try.initialize(new InstructionCache(), cache -> {
			for (InstructionExample example : examples) {
				try {
					checkCancelled();
					append(cache, example);
				} finally {
					example.destroy();
				}
			}
		});
	}

	/**
	 * Caches one example: see {@link #cache(Iterable)}.
	 *
	 * @param cache   the cache the example is added to
	 * @param example the example
	 */
	private void append(InstructionCache cache, InstructionExample example) {
		int[] rows = captioner.rows(example.getClips());
		int[] tokens = captioner.exchange(example.getQuestion(), example.getAnswer(), rows);
		int promptLength = captioner.prompt(example.getQuestion(), rows).length;
		if (tokens.length > seqLen) {
			throw new InstructionRefusedException("Example " + example.getName() + " takes " + tokens.length
					+ " positions, more than the " + seqLen + " the tuning was prepared for");
		}

		List<PackedCollection> encodings;
		try {
			encodings = captioner.encode(example.getClips());
		} catch (SignalTooShortException e) {
			throw new InstructionRefusedException("Example " + example.getName()
					+ " has a clip that is too short: " + e.getMessage(), e);
		}

		List<TraversalPolicy> shapes = List.of(
				lower.getInputShape(), labelTargets.getShape(), labelVerdicts.getShape());
		try {
			nextTokens.clear();
			// Each next token is copied on the device from its offset in tokenIds, one copy per position.
			for (int r = 0; r + 1 < tokens.length; r++) {
				nextTokens.setFrom(r, tokenIds(), tokens[r + 1], 1);
			}

			double prompt = promptLength;
			double length = tokens.length;
			double verdictToken = tokens[promptLength];
			lengths.fill(prompt, length, verdictToken);
			labelling().run();

			try (PackedCollection embedded = captioner.embed(tokens, encodings, seqLen)) {
				Try.initialize(shapes.size(), i -> new PackedCollection(shapes.get(i)), cached -> {
					PackedCollection hidden = cached.get(0);
					PackedCollection targets = cached.get(1);
					PackedCollection verdict = cached.get(2);
					hidden.setFrom(0, lowerCompiled().forward(embedded));
					targets.setFrom(0, labelTargets);
					verdict.setFrom(0, labelVerdicts);
					cache.add(hidden, targets, verdict, tokens[promptLength]);
				});
			}
		} finally {
			Destroyable.destroy(encodings);
		}
	}

	/**
	 * Trains the adapters over cached examples for a number of epochs: a run of the
	 * {@link ModelOptimizer}, one Adam step per example. The
	 * {@link #setProgressCallback progress callback}, if any, is told of each epoch as it finishes.
	 *
	 * @param examples the cached training examples
	 * @param epochs   the most passes over the examples
	 * @return the optimizer's report of the run
	 * @throws CancellationException if the {@link #setCancellation cancellation} asked for
	 *                               training to stop
	 */
	public TrainingResult train(InstructionCache examples, int epochs) {
		ModelOptimizer optimizer = optimizer();
		optimizer.setDataset(() -> examples);
		return optimizer.optimize(epochs);
	}

	/**
	 * Evaluates the decoder, with its adapters as they stand, on cached held-out examples. Both
	 * figures are accumulated on the device, as each example is run through the upper layers, and
	 * read once all are scored: the mean negative log likelihood of each answer, the loss the
	 * {@link ModelOptimizer} trains, and whether the token the decoder ranks highest at the position
	 * that predicts the answer's first token is that token. The baseline is the accuracy of always
	 * giving the training examples' most common verdict.
	 *
	 * @param heldOut  the cached held-out examples
	 * @param training the cached training examples, whose verdicts make the baseline
	 * @return the figures
	 * @throws IllegalArgumentException if either cache is empty
	 * @throws CancellationException    if the {@link #setCancellation cancellation} asked for
	 *                                  scoring to stop
	 */
	public InstructionEvaluation score(InstructionCache heldOut, InstructionCache training) {
		if (heldOut.size() == 0 || training.size() == 0) {
			throw new IllegalArgumentException("Evaluation needs held-out and training examples");
		}

		totals.clear();
		Iterator<PackedCollection> verdicts = heldOut.getVerdicts().iterator();
		for (ValueTarget<PackedCollection> sample : heldOut) {
			checkCancelled();
			upperCompiled().forward(sample.getInput());
			verdict.set(verdicts.next());
			target.set(sample.getExpectedOutput());
			scoring().run();
		}

		double[] sums = totals.toArray(0, 2);
		return new InstructionEvaluation(heldOut.size(), sums[0] / heldOut.size(),
				heldOut.verdictFrequency(training.majorityVerdict()), sums[1] / heldOut.size());
	}

	/**
	 * Writes the adapters as a {@link ModelBundle} of type {@link ModelBundle#TYPE_LORA_ADAPTER},
	 * whose base model is the captioner's {@link Qwen3OmniCaptioner#getCheckpointHash checkpoint
	 * hash} and whose configuration records the adapters' rank, scale and targets, the adapted
	 * layers and the sequence length, together with the given provenance (such as the versions of
	 * the dataset and of its question templates).
	 *
	 * @param file       the bundle file to write
	 * @param provenance further configuration entries to record
	 * @param metrics    figures to record, such as the {@link InstructionEvaluation#toMetrics} of an
	 *                   evaluation
	 * @throws IOException if the file cannot be written
	 * @throws CancellationException if the {@link #setCancellation cancellation} asked for the
	 *                               checkpoint's hashing, needed the first time, to stop
	 */
	public void save(Path file, Map<String, String> provenance, Map<String, Double> metrics) throws IOException {
		bundle(provenance).withMetrics(metrics).save(file);
	}

	/**
	 * Writes the adapters as {@link #save} does, with the state of their Adam updates as the bundle's
	 * {@link ModelBundle#getTrainingState() training state} and, as its only figure, the average loss
	 * of the last epoch trained ({@link #AVERAGE_LOSS}) when it is finite, such as at the end of
	 * an epoch from the {@link #setProgressCallback progress callback}. Once {@link #loadAdapter} has
	 * read the bundle, into this tuning or a fresh one, {@link #train} updates the adapters for the
	 * epochs left exactly as it would have without the interruption, and ends early where it would
	 * have: its first epoch is compared with the last one trained before ({@link ModelOptimizer#resume}).
	 * The bundle is written before the optimizer decides whether that last epoch itself ended the
	 * training, so a caller that needs to know keeps it from {@link TrainingResult#isEarlyStopped()}.
	 *
	 * <p>Only whole epochs can be gone on from. After a {@link #setCancellation cancellation} or a
	 * failure stopped {@link #train} part way through an epoch, the adapters hold updates of examples
	 * that the next {@link #train}, which starts at the first example, would repeat, so nothing is
	 * written; save each epoch from the progress callback, and load the last one to go on.</p>
	 *
	 * @param file       the bundle file to write
	 * @param provenance further configuration entries to record
	 * @throws IOException if the file cannot be written
	 * @throws IllegalStateException if the adapters are part way through an epoch
	 * @throws CancellationException if the {@link #setCancellation cancellation} asked for the
	 *                               checkpoint's hashing, needed the first time, to stop
	 */
	public void saveTraining(Path file, Map<String, String> provenance) throws IOException {
		if (optimizer().isEpochUnfinished()) {
			throw new IllegalStateException("Training stopped part way through an epoch, which cannot be gone on from");
		}

		ModelBundle.Builder bundle = bundle(provenance).trainingState(trainingState());
		double loss = optimizer().getLoss();
		// The progress callback is told of an epoch before the optimizer decides that a non-finite
		// average ended training as divergent, so only a finite loss is kept to go on from
		if (Double.isFinite(loss) && loss >= 0) bundle.withMetrics(Map.of(AVERAGE_LOSS, loss));
		bundle.save(file);
	}

	/**
	 * Returns the state of the Adam updates of every adapter matrix, compiling the upper layers if
	 * they are not compiled yet. The collections are the optimizer's own, not copies.
	 *
	 * @return the state, each collection named by its matrix and its {@link AdamOptimizer#getState
	 *         name in the matrix's state}
	 */
	private Map<String, PackedCollection> trainingState() {
		upperCompiled();
		Map<String, PackedCollection> state = new LinkedHashMap<>();
		upper.getAdapterWeights().forEach((matrix, weights) -> adapterUpdate.getState(weights)
				.forEach((name, values) -> state.put(matrix + "." + name, values)));
		return state;
	}

	/**
	 * Starts a bundle of the adapters that names the checkpoint and records how they were made.
	 *
	 * @param provenance further configuration entries to record
	 * @return the bundle's builder
	 */
	private ModelBundle.Builder bundle(Map<String, String> provenance) {
		AdapterConfig adapters = upper.getAdapterConfig();
		ModelBundle.Builder bundle = ModelBundle.forAdapter(upper.getAdapterWeights(), adapters,
						captioner.getCheckpointHash(cancellation))
				.config(ADAPTED_LAYERS, String.valueOf(upper.getLastLayer() - upper.getFirstLayer()))
				.config(FIRST_ADAPTED_LAYER, String.valueOf(upper.getFirstAdaptedLayer()))
				.config(SEQ_LEN, String.valueOf(seqLen))
				.config(TARGETS, adapters.getTargets().stream().map(Enum::name).sorted()
						.collect(Collectors.joining(",")));
		provenance.forEach(bundle::config);
		return bundle;
	}

	/**
	 * Reads adapters written by {@link #save} or {@link #saveTraining} into this tuning's adapters,
	 * and the state of their Adam updates, with the loss training goes on from, when the bundle holds
	 * them, after checking that they were trained on the same checkpoint and the same layers with
	 * adapters of the same rank, scale and targets. The sequence length the bundle records ({@link #SEQ_LEN}) is not checked: it is
	 * only how far the training examples were padded, and under the decoder's causal mask no
	 * position sees the padding after it, so the adapters compute the same over any length that
	 * holds the example. A bundle without a training state leaves the state of this tuning's Adam
	 * updates as it is.
	 *
	 * @param file the bundle file
	 * @throws IOException              if the file cannot be read or is not an adapter bundle
	 * @throws BundleMismatchException  if the bundle was trained on another checkpoint, other layers,
	 *                                  or adapters of another rank, scale or targets
	 * @throws IllegalArgumentException if its matrices, or its training state, do not match the
	 *                                  adapters although its configuration does
	 * @throws CancellationException    if the {@link #setCancellation cancellation} asked for the
	 *                                  checkpoint's hashing, needed the first time, to stop
	 */
	public void loadAdapter(Path file) throws IOException {
		ModelBundle bundle = ModelBundle.load(file);
		try {
			if (!bundle.isAdapterBundle()) {
				throw new IOException(file + " holds a " + bundle.getModelType() + " bundle, not adapters");
			}

			String checkpoint = captioner.getCheckpointHash(cancellation);
			if (!checkpoint.equals(bundle.getBaseModelId())) {
				throw new BundleMismatchException("The adapters of " + file + " were trained on checkpoint "
						+ bundle.getBaseModelId() + ", not " + checkpoint);
			}

			bundle.requireConfig(FIRST_ADAPTED_LAYER, String.valueOf(upper.getFirstAdaptedLayer()));
			bundle.requireAdapterConfig(upper.getAdapterConfig());

			StateDictionary saved = bundle.getTrainingState();
			Map<String, PackedCollection> state = saved == null ? Map.of() : trainingState();
			if (saved != null) {
				if (!saved.keySet().equals(state.keySet())) {
					throw new IllegalArgumentException("The training state of " + file + " is not that of these adapters");
				}

				Map<String, TraversalPolicy> shapes = new LinkedHashMap<>();
				state.forEach((name, values) -> shapes.put(name, values.getShape()));
				saved.requireShapes(shapes);
			}

			upper.loadAdapterWeights(bundle.getWeights());
			state.forEach((name, values) -> values.setFrom(0, saved.require(name)));

			// Without a saved loss there is no epoch to go on from, whatever this tuning trained before
			if (saved != null) optimizer().resume(bundle.getMetrics().getOrDefault(AVERAGE_LOSS, -1.0));
		} finally {
			bundle.destroy();
		}
	}

	/**
	 * Returns the compiled lower layers, compiling them for inference on first use.
	 *
	 * @return the compiled lower layers
	 */
	private CompiledModel lowerCompiled() {
		if (lowerCompiled == null) lowerCompiled = lower.compile(false);
		return lowerCompiled;
	}

	/**
	 * Returns the compiled upper layers, compiling them with their backward pass on first use, with
	 * Adam installed as the parameter update.
	 *
	 * @return the compiled upper layers
	 */
	private CompiledModel upperCompiled() {
		if (upperCompiled == null) {
			if (adapterUpdate == null) adapterUpdate = new AdamOptimizer(learningRate, 0.9, 0.999);
			upper.setParameterUpdate(adapterUpdate);
			upperCompiled = upper.compile(true);
		}

		return upperCompiled;
	}

	/**
	 * Returns the training loop over the compiled upper layers, with the masked token
	 * cross-entropy as its loss, creating it on first use.
	 *
	 * @return the optimizer
	 */
	private ModelOptimizer optimizer() {
		if (optimizer == null) {
			optimizer = new ModelOptimizer(upperCompiled());
			optimizer.setLossFunction(new MaskedTokenCrossEntropy());
			optimizer.setLogFrequency(1);
			optimizer.setCancellation(cancellation);
			optimizer.setProgressCallback(progress);
		}

		return optimizer;
	}

	/**
	 * Returns {@link #tokenIds}, computing it on the device the first time.
	 *
	 * @return every token id of the vocabulary, in order
	 */
	private PackedCollection tokenIds() {
		if (!tokenIdsReady) {
			int vocabSize = tokenIds.getShape().getTotalSize();
			Process.optimized(a("Token Ids", cp(tokenIds), integers(0, vocabSize))).get().run();
			tokenIdsReady = true;
		}

		return tokenIds;
	}

	/**
	 * Returns the operation that labels the example being cached, compiling it on first use. From
	 * {@link #nextTokens} and the three {@link #lengths} it computes on the device the
	 * {@link MaskedTokenCrossEntropy} targets, each position's next token with a mask that counts
	 * the positions whose next token belongs to the answer, and the verdicts, the verdict token at
	 * the last position of the prompt and {@code -1} everywhere else.
	 *
	 * @return the labelling operation
	 */
	private Runnable labelling() {
		if (labelling == null) {
			TraversalPolicy column = shape(seqLen, 1);
			CollectionProducer next = integers(1, seqLen + 1);
			CollectionProducer prompt = cp(lengths.range(shape(1), 0)).repeat(seqLen).reshape(shape(seqLen));
			CollectionProducer length = cp(lengths.range(shape(1), 1)).repeat(seqLen).reshape(shape(seqLen));
			CollectionProducer token = cp(lengths.range(shape(1), 2)).repeat(seqLen).reshape(shape(seqLen));
			CollectionProducer mask = greaterThanOrEqual(next, prompt).multiply(lessThan(next, length));
			CollectionProducer targets = concat(1, cp(nextTokens).reshape(column), mask.reshape(column));

			TraversalPolicy flat = shape(seqLen * MaskedTokenCrossEntropy.TARGET_WIDTH);
			OperationList labels = new OperationList("Instruction Labels");
			labels.add(a("Instruction Targets", cp(labelTargets.reshape(flat)), targets.reshape(flat)));
			labels.add(a("Instruction Verdicts", cp(labelVerdicts), equals(next, prompt, token, c(-1.0))));
			labelling = labels.get();
		}

		return labelling;
	}

	/**
	 * Returns the operation that scores the example the upper layers last ran on, compiling it on
	 * first use. It adds to the first of the {@link #totals} one when the token the decoder ranks
	 * highest at the position of the current {@link #verdict} is the verdict (every other position of
	 * the verdict collection holds {@code -1}, which no token equals), and to the second the
	 * example's loss, the mean negative log likelihood of its answer under the current
	 * {@link #target}.
	 *
	 * @return the scoring operation
	 */
	private Runnable scoring() {
		if (scoring == null) {
			CollectionProducer logits = cp(upperCompiled().getOutput());
			CollectionProducer predicted = traverse(1, logits).indexOfMax().reshape(shape(seqLen));
			CollectionProducer match = equals(predicted, verdict).reshape(shape(seqLen)).sum();
			CollectionProducer terms = new MaskedTokenCrossEntropy().loss(logits, target);
			CollectionProducer loss = terms.reshape(shape(terms.getShape().getTotalSize())).mean();
			scoring = Process.optimized(a("Instruction Scores", p(totals),
					cp(totals).add(concat(0, match.reshape(shape(1)), loss.reshape(shape(1)))))).get();
		}

		return scoring;
	}

	/**
	 * Releases what this tuning compiled and allocated: the training loop, the compiled layers, the
	 * state of the adapters' Adam updates, the scoring operation and its totals, and the two
	 * models, with the adapters' matrices. The captioner and its checkpoint are left alone.
	 */
	@Override
	public void destroy() {
		Try.runAll(List.<Runnable>of(
				() -> Destroyable.destroy(optimizer),
				() -> Destroyable.destroy(lowerCompiled),
				() -> Destroyable.destroy(upperCompiled),
				() -> Destroyable.destroy(adapterUpdate),
				() -> Destroyable.destroy(scoring),
				() -> Destroyable.destroy(labelling),
				() -> Destroyable.destroy(List.of(totals, tokenIds, lengths, nextTokens, labelTargets, labelVerdicts)),
				lower::destroy,
				upper::destroy));
	}
}
