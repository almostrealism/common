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
import org.almostrealism.model.CompiledModel;
import org.almostrealism.optimize.AdamOptimizer;
import org.almostrealism.optimize.MaskedTokenCrossEntropy;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.TrainingResult;
import org.almostrealism.optimize.ValueTarget;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Instruction fine-tuning of a decoder: low-rank adapters on the projections of the top {@code N}
 * decoder layers are trained to answer the questions of {@link InstructionExample examples}, while
 * every weight of the checkpoint stays as it is.
 *
 * <p>A subclass tunes one model. It builds the decoder's layers ({@link #decoder}), and overrides
 * how the model lays out an example as tokens ({@link #prompt} and {@link #answer}), what it feeds
 * the decoder for them ({@link #embed}), and how its checkpoint is identified
 * ({@link #getBaseModelId}). What the examples are about, whether text alone or images or audio,
 * matters only to those methods.</p>
 *
 * <p>The decoder is split where the adapters begin. The lower layers, {@code [0, layers - N)}, carry
 * no adapter and are frozen, so what they compute for an example never changes: {@link #cache}
 * runs each example through them once (its prompt and answer laid out as at inference, and padded
 * to {@link #getSeqLen()} positions) and keeps the
 * hidden state they leave. Training then runs only the upper layers and the head, over the cached
 * states, which is exact: the upper run of a {@link SequenceDecoderModel} over the lower run's
 * output computes what the whole decoder computes, and the gradients of the adapters are those of
 * the whole decoder. The memory a step needs is that of the upper {@code N} layers' activations, and
 * the lower layers' weights are read once per example rather than once per step.</p>
 *
 * <p>{@link #train} is a run of the {@link ModelOptimizer} over the cache, with
 * {@link AdamOptimizer Adam} updating the adapter matrices (the only weights that are not frozen)
 * and the {@link MaskedTokenCrossEntropy masked token cross-entropy} of the answer as the loss.
 * {@link #score} reports the {@link InstructionEvaluation figures} of held-out examples, and
 * {@link #save}/{@link #loadAdapter} write and read the adapters as a {@link ModelBundle} that names
 * the checkpoint they were trained on.</p>
 *
 * <p>The lower layers are built and compiled the first time an example is cached and the upper layers the
 * first time anything is trained or evaluated, so the two never hold their activations at the same
 * time unless both are in use. The checkpoint must outlive this tuning;
 * {@link #destroy()} releases what the tuning compiled and allocated, the adapters among them, and
 * leaves the checkpoint alone.</p>
 */
public abstract class InstructionTuning implements Destroyable, CodeFeatures {

	/** Bundle configuration key of the number of adapted layers, {@code N}. */
	public static final String ADAPTED_LAYERS = "adapted_layers";

	/** Bundle configuration key of the first adapted layer, {@code layers - N}. */
	public static final String FIRST_ADAPTED_LAYER = "first_adapted_layer";

	/** Bundle configuration key of the number of positions the adapters were trained over. */
	public static final String SEQ_LEN = "seq_len";

	/** The number of positions every example is padded to. */
	private final int seqLen;

	/** The number of layers of the decoder. */
	private final int layerCount;

	/** The first adapted layer, where the decoder is split. */
	private final int split;

	/** The frozen lower layers, whose output is cached, or null until first needed. */
	private SequenceDecoderModel lower;

	/** The adapted upper layers and the head, which are trained, or null until first needed. */
	private SequenceDecoderModel upper;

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
	 * The means, accumulated on the device over the examples being scored, of the verdict matches
	 * and of the answers' mean negative log likelihoods, in that order.
	 */
	private final PackedCollection totals;

	/** The prompt length, the length and the verdict token of the example being cached. */
	private final PackedCollection lengths;

	/**
	 * The one token id being loaded into {@link #nextTokens}: each id the tokenizer gave is written
	 * here and copied into place, as an autoregressive model loads the token of each step.
	 */
	private final PackedCollection token;

	/** The token that follows each position of the example being cached, and 0 past its end. */
	private final PackedCollection nextTokens;

	/** The targets {@link #labels} computes for the example being cached. */
	private final PackedCollection labelTargets;

	/** The verdicts {@link #labels} computes for the example being cached. */
	private final PackedCollection labelVerdicts;

	/**
	 * Prepares the tuning of a decoder.
	 *
	 * @param config        the decoder's configuration
	 * @param seqLen        the number of positions every example is padded to
	 * @param adaptedLayers the number {@code N} of top decoder layers that carry adapters, at least one
	 *                      and fewer than the decoder's layers
	 * @param learningRate  the learning rate of the adapters' Adam updates
	 * @throws IllegalArgumentException if {@code seqLen} is not positive or {@code adaptedLayers} is out
	 *                                  of range
	 */
	protected InstructionTuning(TransformerConfig config, int seqLen, int adaptedLayers, double learningRate) {
		if (seqLen <= 0) {
			throw new IllegalArgumentException("A sequence needs at least one position, not " + seqLen);
		} else if (adaptedLayers < 1 || adaptedLayers >= config.layerCount) {
			throw new IllegalArgumentException("Between 1 and " + (config.layerCount - 1) + " of the "
					+ config.layerCount + " layers can be adapted, not " + adaptedLayers);
		}

		this.seqLen = seqLen;
		this.layerCount = config.layerCount;
		this.split = config.layerCount - adaptedLayers;
		this.learningRate = learningRate;
		this.verdict = container(shape(seqLen).traverseEach());
		this.target = container(shape(seqLen, MaskedTokenCrossEntropy.TARGET_WIDTH).traverseEach());
		this.totals = new PackedCollection(2);
		this.lengths = new PackedCollection(3);
		this.token = new PackedCollection(1);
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
	 * Returns the identity of the checkpoint this tuning adapts, which {@link #save} records and
	 * {@link #loadAdapter} requires.
	 *
	 * @return the identity, such as a hash of the checkpoint's contents
	 */
	public abstract String getBaseModelId();

	/**
	 * Builds layers {@code [first, last)} of the decoder over {@link #getSeqLen()} positions, with
	 * adapters on layers {@code [adapted, last)}. Called once for each of the two runs the decoder is
	 * split into, when the run is first needed.
	 *
	 * @param first   the first layer of the run
	 * @param last    the layer after the last of the run
	 * @param adapted the first layer that carries adapters, {@code last} for none
	 * @return a new model of the run, which this tuning owns
	 */
	protected abstract SequenceDecoderModel decoder(int first, int last, int adapted);

	/**
	 * Returns the prompt of an example, exactly as the model is given it at inference.
	 *
	 * @param example the example
	 * @return the prompt's token ids
	 * @throws IllegalArgumentException if the model cannot be asked this example's question
	 */
	protected abstract int[] prompt(InstructionExample example);

	/**
	 * Returns what the model should generate after the {@link #prompt prompt} of an example: its
	 * answer, and whatever the model ends an answer with.
	 *
	 * @param example the example
	 * @return the answer's token ids, at least one
	 */
	protected abstract int[] answer(InstructionExample example);

	/**
	 * Returns the decoder's input for an example's sequence, as the decoder is fed it at inference.
	 *
	 * @param example the example
	 * @param tokens  the example's sequence, its {@link #prompt prompt} followed by its
	 *                {@link #answer answer}, of at most {@link #getSeqLen()} tokens
	 * @return a new {@code [1, seqLen, dim]} collection, owned by the caller
	 */
	protected abstract PackedCollection embed(InstructionExample example, int[] tokens);

	/**
	 * Returns the adapted upper layers and the head, whose adapters are what this tuning trains,
	 * building them on first use.
	 *
	 * @return the upper model
	 */
	public SequenceDecoderModel getUpperModel() {
		if (upper == null) upper = decoder(split, layerCount, split);
		return upper;
	}

	/**
	 * Returns the frozen lower layers, whose output {@link #cache} keeps, building them on first use.
	 *
	 * @return the lower model
	 */
	public SequenceDecoderModel getLowerModel() {
		if (lower == null) lower = decoder(0, split, split);
		return lower;
	}

	/**
	 * Returns the number of positions an example takes: its prompt, followed by its answer and
	 * whatever ends it.
	 *
	 * @param example the example
	 * @return the number of tokens of the example's sequence
	 */
	public int length(InstructionExample example) {
		return prompt(example).length + answer(example).length;
	}

	/**
	 * Runs examples through the frozen lower layers and keeps what the upper layers train on. Each
	 * example's sequence is {@link #embed embedded}, and the lower layers' output copied into the
	 * cache, with the {@link InstructionCache targets} of its answer. Each example is
	 * {@link InstructionExample#destroy() released} once it is cached, so an iterable that loads
	 * the examples as it is iterated holds one example's inputs at a time.
	 *
	 * @param examples the examples
	 * @return the cache, owned by the caller
	 * @throws IllegalArgumentException if an example's sequence is longer than {@link #getSeqLen()}
	 *                                  positions, or the model refuses the example
	 */
	public InstructionCache cache(Iterable<InstructionExample> examples) {
		Runnable labels = Process.optimized(labels()).get();
		try {
			return Try.initialize(new InstructionCache(), cache -> {
				for (InstructionExample example : examples) {
					try {
						append(cache, example, labels);
					} finally {
						example.destroy();
					}
				}
			});
		} finally {
			Destroyable.destroy(labels);
		}
	}

	/**
	 * Caches one example: see {@link #cache(Iterable)}.
	 *
	 * @param cache   the cache the example is added to
	 * @param example the example
	 * @param labels  the compiled {@link #labels} operation
	 */
	private void append(InstructionCache cache, InstructionExample example, Runnable labels) {
		int[] promptTokens = prompt(example);
		int promptLength = promptTokens.length;
		int[] tokens = IntStream.concat(IntStream.of(promptTokens), IntStream.of(answer(example))).toArray();
		if (tokens.length > seqLen) {
			throw new IllegalArgumentException("Example " + example.getName() + " takes " + tokens.length
					+ " positions, more than the " + seqLen + " the tuning was prepared for");
		}

		nextTokens.clear();
		for (int r = 0; r + 1 < tokens.length; r++) {
			int id = tokens[r + 1];
			token.fill((double) id);
			nextTokens.setFrom(r, token, 0, 1);
		}

		double answerStart = promptLength;
		double length = tokens.length;
		double verdictToken = tokens[promptLength];
		lengths.fill(answerStart, length, verdictToken);
		labels.run();

		List<TraversalPolicy> shapes = List.of(
				getLowerModel().getInputShape(), labelTargets.getShape(), labelVerdicts.getShape());
		try (PackedCollection embedded = embed(example, tokens)) {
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
	}

	/**
	 * Trains the adapters over cached examples for a number of epochs: a run of the
	 * {@link ModelOptimizer}, one Adam step per example.
	 *
	 * @param examples the cached training examples
	 * @param epochs   the most passes over the examples
	 * @return the optimizer's report of the run
	 */
	public TrainingResult train(InstructionCache examples, int epochs) {
		ModelOptimizer optimizer = optimizer();
		optimizer.setDataset(() -> examples);
		return optimizer.optimize(epochs);
	}

	/**
	 * Evaluates the decoder, with its adapters as they stand, on cached held-out examples. Both
	 * means are accumulated on the device, as each example is run through the upper layers, and
	 * read once all are scored, the one read back of this reporting boundary: the mean negative log likelihood of each answer, the loss the
	 * {@link ModelOptimizer} trains, and whether the token the decoder ranks highest at the position
	 * that predicts the answer's first token is that token. The baseline is the accuracy of always
	 * giving the training examples' most common verdict.
	 *
	 * @param heldOut  the cached held-out examples
	 * @param training the cached training examples, whose verdicts make the baseline
	 * @return the figures
	 * @throws IllegalArgumentException if either cache is empty
	 */
	public InstructionEvaluation score(InstructionCache heldOut, InstructionCache training) {
		if (heldOut.size() == 0 || training.size() == 0) {
			throw new IllegalArgumentException("Evaluation needs held-out and training examples");
		}

		totals.clear();
		Iterator<PackedCollection> verdicts = heldOut.getVerdicts().iterator();
		Runnable scores = Process.optimized(scores(heldOut.size())).get();
		try {
			for (ValueTarget<PackedCollection> sample : heldOut) {
				upperCompiled().forward(sample.getInput());
				verdict.set(verdicts.next());
				target.set(sample.getExpectedOutput());
				scores.run();
			}
		} finally {
			Destroyable.destroy(scores);
		}

		double[] means = totals.toArray(0, 2);
		return new InstructionEvaluation(heldOut.size(), means[0],
				heldOut.verdictFrequency(training.majorityVerdict()), means[1]);
	}

	/**
	 * Writes the adapters as a {@link ModelBundle} of type {@link ModelBundle#TYPE_LORA_ADAPTER},
	 * whose base model is {@link #getBaseModelId()} and whose configuration records the adapters'
	 * rank, scale and targets, the adapted layers and the sequence length, together with the given
	 * provenance (such as the versions of the dataset and of its question templates).
	 *
	 * @param file       the bundle file to write
	 * @param provenance further configuration entries to record
	 * @param metrics    figures to record, such as the {@link InstructionEvaluation#toMetrics} of an
	 *                   evaluation
	 * @throws IOException if the file cannot be written
	 */
	public void save(Path file, Map<String, String> provenance, Map<String, Double> metrics) throws IOException {
		SequenceDecoderModel upper = getUpperModel();
		AdapterConfig adapters = upper.getAdapterConfig();
		ModelBundle.Builder bundle = ModelBundle.forAdapter(upper.getAdapterWeights(), adapters,
						getBaseModelId())
				.config(ADAPTED_LAYERS, String.valueOf(upper.getLastLayer() - upper.getFirstLayer()))
				.config(FIRST_ADAPTED_LAYER, String.valueOf(upper.getFirstAdaptedLayer()))
				.config(SEQ_LEN, String.valueOf(seqLen))
				.withMetrics(metrics);
		provenance.forEach(bundle::config);
		bundle.save(file);
	}

	/**
	 * Reads adapters written by {@link #save} into this tuning's adapters, after checking that they
	 * were trained on the same checkpoint and the same layers with adapters of the same rank, scale
	 * and targets, as the bundle's adapter configuration records them.
	 *
	 * @param file the bundle file
	 * @throws IOException              if the file cannot be read or is not an adapter bundle
	 * @throws IllegalArgumentException if the bundle was trained on another checkpoint, other layers,
	 *                                  another rank, scale or targets, records no adapter configuration,
	 *                                  or its matrices do not match the adapters
	 */
	public void loadAdapter(Path file) throws IOException {
		ModelBundle bundle = ModelBundle.load(file);
		try {
			if (!bundle.isAdapterBundle()) {
				throw new IOException(file + " holds a " + bundle.getModelType() + " bundle, not adapters");
			} else if (!getBaseModelId().equals(bundle.getBaseModelId())) {
				throw new IllegalArgumentException("The adapters of " + file + " were trained on checkpoint "
						+ bundle.getBaseModelId() + ", not " + getBaseModelId());
			}

			SequenceDecoderModel upper = getUpperModel();
			bundle.requireConfig(FIRST_ADAPTED_LAYER, String.valueOf(upper.getFirstAdaptedLayer()));
			bundle.requireConfig("rank", String.valueOf(upper.getAdapterConfig().getRank()));
			bundle.requireConfig("alpha", String.valueOf(upper.getAdapterConfig().getAlpha()));
			AdapterConfig recorded = bundle.toAdapterConfig();
			if (recorded == null) {
				throw new IllegalArgumentException("The adapters of " + file + " record no adapter configuration");
			} else if (!upper.getAdapterConfig().getTargets().equals(recorded.getTargets())) {
				throw new IllegalArgumentException("The adapters of " + file + " wrap "
						+ recorded.getTargets() + ", not " + upper.getAdapterConfig().getTargets());
			}

			upper.loadAdapterWeights(bundle.getWeights());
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
		if (lowerCompiled == null) lowerCompiled = getLowerModel().compile(false);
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
			getUpperModel().setParameterUpdate(adapterUpdate);
			upperCompiled = getUpperModel().compile(true);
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
		}

		return optimizer;
	}

	/**
	 * Returns the operation that labels the example being cached. From {@link #nextTokens} and the
	 * three {@link #lengths} it computes on the device the {@link MaskedTokenCrossEntropy} targets,
	 * each position's next token with a mask that counts the positions whose next token belongs to
	 * the answer, and the verdicts, the verdict token at the last position of the prompt and
	 * {@code -1} everywhere else.
	 *
	 * @return the labelling operation, not yet compiled
	 */
	private Supplier<Runnable> labels() {
		TraversalPolicy column = shape(seqLen, 1);
		CollectionProducer next = integers(1, seqLen + 1);
		CollectionProducer prompt = cp(lengths.range(shape(1), 0)).repeat(seqLen).reshape(shape(seqLen));
		CollectionProducer length = cp(lengths.range(shape(1), 1)).repeat(seqLen).reshape(shape(seqLen));
		CollectionProducer token = cp(lengths.range(shape(1), 2)).repeat(seqLen).reshape(shape(seqLen));
		CollectionProducer mask = greaterThanOrEqual(next, prompt).multiply(lessThan(next, length));
		CollectionProducer targets = concat(1, cp(nextTokens).reshape(column), mask.reshape(column));

		OperationList labels = new OperationList("Instruction Labels");
		labels.add(a("Instruction Targets", cp(labelTargets), targets));
		labels.add(a("Instruction Verdicts", cp(labelVerdicts), equals(next, prompt, token, c(-1.0))));
		return labels;
	}

	/**
	 * Returns the operation that scores the example the upper layers last ran on, as one of
	 * {@code count} examples whose means are accumulated. It adds to the first of the
	 * {@link #totals} {@code 1 / count} when the token the decoder ranks highest at the position of
	 * the current {@link #verdict} is the verdict (every other position of the verdict collection
	 * holds {@code -1}, which no token equals), and to the second the example's loss, the mean
	 * negative log likelihood of its answer under the current {@link #target}, divided by
	 * {@code count}.
	 *
	 * @param count the number of examples scored, which every example's figures are divided by
	 * @return the scoring operation, not yet compiled
	 */
	private Supplier<Runnable> scores(int count) {
		CollectionProducer logits = cp(upperCompiled().getOutput());
		CollectionProducer predicted = traverse(1, logits).indexOfMax().reshape(shape(seqLen));
		CollectionProducer match = equals(predicted, verdict).reshape(shape(seqLen)).sum();
		CollectionProducer terms = new MaskedTokenCrossEntropy().loss(logits, target);
		CollectionProducer loss = terms.reshape(shape(terms.getShape().getTotalSize())).mean();
		return a("Instruction Scores", p(totals),
				cp(totals).add(concat(0, match.reshape(shape(1)), loss.reshape(shape(1))).divide(c((double) count))));
	}

	/**
	 * Releases what this tuning compiled and allocated: the training loop, the compiled layers, the
	 * state of the adapters' Adam updates, the collections examples are labelled and scored in, and
	 * the two models, with the adapters' matrices. The checkpoint is left alone.
	 */
	@Override
	public void destroy() {
		Try.runAll(List.<Runnable>of(
				() -> Destroyable.destroy(optimizer),
				() -> Destroyable.destroy(lowerCompiled),
				() -> Destroyable.destroy(upperCompiled),
				() -> Destroyable.destroy(adapterUpdate),
				() -> Destroyable.destroy(List.of(totals, lengths, token, nextTokens, labelTargets, labelVerdicts)),
				() -> Destroyable.destroy(lower),
				() -> Destroyable.destroy(upper)));
	}
}
