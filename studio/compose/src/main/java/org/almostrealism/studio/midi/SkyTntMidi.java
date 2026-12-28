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

package org.almostrealism.studio.midi;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.ml.AttentionFeatures;
import org.almostrealism.ml.AutoregressiveModel;
import org.almostrealism.ml.RotationFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;

import org.almostrealism.music.midi.MidiNoteEvent;

/**
 * SkyTNT midi-model (tv2o-medium) inference implementation.
 *
 * <p>This class implements the dual-transformer LLaMA generation loop described in
 * the SkyTNT architecture. All transformer computation is defined in PDSL files;
 * this class is a pure orchestrator that:</p>
 * <ol>
 *   <li>Loads model weights from a {@link StateDictionary}</li>
 *   <li>Builds two PDSL-compiled transformers ({@code net} and {@code net_token})</li>
 *   <li>Implements the outer event-generation loop (net) and inner token-generation
 *       loop (net_token)</li>
 * </ol>
 *
 * <h2>Architecture Overview</h2>
 * <ul>
 *   <li>{@code net} — 12-layer main transformer; encodes the event sequence (one
 *       summed-embedding position per event).</li>
 *   <li>{@code net_token} — 3-layer token transformer; autoregressively generates
 *       up to 8 tokens per event.  Its KV cache is reset for every new event.</li>
 *   <li>{@code lm_head} — shared projection (no bias) applied after {@code net_token}'s
 *       final norm to produce vocabulary logits.</li>
 * </ul>
 * <p>Both transformers are LLaMA decoders (pre-RMSNorm, rotary position embeddings,
 * SwiGLU feed-forward, no biases) sharing one hidden size; their dimensions are given
 * by {@link SkyTntConfig}.</p>
 *
 * <h2>Tokenisation</h2>
 * <p>A piece is a sequence of <em>events</em>, each a row of {@code maxTokenSeq} (8)
 * token ids from a single 3406-token vocabulary ({@link SkyTntTokenizerV2}):
 * token 0 of a row is the event type (note, patch change, control change, tempo,
 * time signature, key signature), or BOS/EOS for the special rows, and the following
 * tokens are the event's parameters in a fixed order — delta beat ({@code time1}),
 * 1/16-beat offset ({@code time2}), track, then the type-specific values (for a note:
 * channel, pitch, velocity, duration) — each drawn from its own id range. Unused
 * positions hold PAD (0).</p>
 * <ul>
 *   <li>{@code net} sees one position per event: the sum of the embeddings of the
 *       row's tokens.</li>
 *   <li>{@code net_token} generates a new row token by token, starting from
 *       {@code net}'s hidden state for the previous event; at each step the logits
 *       are restricted to the ids that are valid for that position of the chosen
 *       event type ({@link SkyTntTokenizerV2#getValidTokenIds(int, int)}).</li>
 * </ul>
 *
 * <h2>Reference parity</h2>
 * <p>The raw logits of every inner step can be observed with
 * {@link #setTokenLogitsListener(TokenLogitsListener)}. The parity test
 * {@code SkyTntReferenceParityTest} compares them, and the greedy tokens, with
 * fixtures produced from the original Python model by
 * {@code engine/ml/src/main/python/reference_skytnt_logits.py}.</p>
 *
 * <h2>Memory</h2>
 * <p>An instance owns both transformers, compiled and uncompiled, with their key/value
 * caches, the buffers and compiled operations of a generation step and, when it loaded them
 * from a directory, its weights; {@link #destroy()} releases all of them. Weights supplied as
 * a {@link StateDictionary} are borrowed and stay the caller's to release.</p>
 *
 * <h2>Generation</h2>
 * <p>The event loop is an {@link AutoregressiveModel} whose token is a whole event. Everything
 * a step computes is compiled before the first step, with the token IDs as an argument, so
 * generation compiles nothing per token: the transformers and embeddings when the model is built,
 * and the filter of the logits, which is built for one top-k limit, when a generation starts, as
 * are the flags of the tokens that the event and track filters permit, computed once. The
 * validity mask and the top-k limit are applied on the device. A greedy token is selected there
 * too, and only its ID is read back; at a positive temperature the logits are read back once per
 * token, which is then drawn on the host.</p>
 *
 * <h2>PDSL Files</h2>
 * <ul>
 *   <li>{@code /pdsl/midi/skytnt_block.pdsl} — defines {@code skytnt_block} (shared
 *       by both transformers) and its helper {@code skytnt_ffn}.</li>
 *   <li>{@code /pdsl/midi/skytnt_lm_head.pdsl} — defines {@code skytnt_norm} (final
 *       norm for {@code net}) and {@code skytnt_lm_head} (final norm + projection for
 *       {@code net_token}).</li>
 * </ul>
 *
 * @see SkyTntConfig
 * @see SkyTntTokenizerV2
 * @see MidiNoteEvent
 */
public class SkyTntMidi implements AttentionFeatures, ConsoleFeatures, Destroyable {

	/** Default temperature for sampling (1.0 = no temperature scaling). */
	public static final double DEFAULT_TEMPERATURE = 1.0;

	/** Default nucleus sampling threshold. */
	public static final double DEFAULT_TOP_P = 0.98;

	/** Default top-k limit for sampling. */
	public static final int DEFAULT_TOP_K = 20;

	/** Default MIDI PPQ resolution (ticks per quarter-note beat). */
	public static final int DEFAULT_TICKS_PER_BEAT = 480;

	/** Model hyperparameters. */
	private final SkyTntConfig config;

	/** Tokenizer for converting between MIDI events and token sequences. */
	private final SkyTntTokenizerV2 tokenizer;

	/**
	 * The weights this instance loaded from a directory; {@code null} when it was built over a
	 * caller's {@link StateDictionary}, which stays the caller's to release. Released last,
	 * after everything that reads it.
	 */
	@Owned(order = 3)
	private StateDictionary loadedWeights;

	/**
	 * Main transformer (net) that {@link #netCompiledModel} was compiled from. It borrows its
	 * weights and the key/value caches of this instance.
	 */
	@Owned(order = 2)
	private Model netModel;

	/**
	 * Token transformer (net_token) with LM head that {@link #netTokenCompiledModel} was
	 * compiled from. It borrows its weights and the key/value caches of this instance.
	 */
	@Owned(order = 2)
	private Model netTokenModel;

	/**
	 * Compiled main transformer (net).
	 *
	 * <p>Input: {@code [1, hiddenSize]} (summed token embeddings for one event position).
	 * Output: {@code [1, hiddenSize]} (hidden state after N LLaMA blocks + final RMSNorm).
	 * Released before {@link #netModel}, whose cells it is attached to.</p>
	 */
	@Owned(order = 1)
	private CompiledModel netCompiledModel;

	/**
	 * Compiled token transformer (net_token) with LM head.
	 *
	 * <p>Input: {@code [1, hiddenSize]} (token embedding or hidden state from net).
	 * Output: {@code [1, vocabSize]} (logits after N LLaMA blocks + final norm + lm_head).
	 * Released before {@link #netTokenModel}, whose cells it is attached to.</p>
	 */
	@Owned(order = 1)
	private CompiledModel netTokenCompiledModel;

	/** Embeds an event's token row into {@link #netInput}: the sum of its tokens' embeddings. */
	@Owned
	private AutoregressiveModel.TokenLoader<int[]> eventLoader;

	/** Embeds one token of an event into {@link #netTokenInput}. */
	@Owned
	private AutoregressiveModel.TokenLoader<Integer> tokenLoader;

	/** The input of {@link #netCompiledModel}, shape {@code [1, hiddenSize]}. */
	@Owned(order = 2)
	private PackedCollection netInput;

	/** The input of {@link #netTokenCompiledModel} after the first step, shape {@code [1, hiddenSize]}. */
	@Owned(order = 2)
	private PackedCollection netTokenInput;

	/** The logits a token is sampled from, shape {@code [vocabSize]}. */
	@Owned(order = 2)
	private PackedCollection permittedLogits;

	/**
	 * Scalar position for the main transformer KV cache, which the {@link EventGenerator}
	 * advances by one for each event {@code net} processes.
	 */
	@Owned(order = 2)
	private PackedCollection netPosition;

	/**
	 * Scalar position for the token transformer KV cache.
	 *
	 * <p>Increments by one for each token step in the inner loop.
	 * Reset to 0 at the start of every new event position (clears the logical KV cache
	 * by overwriting positions 0..7 again on the next event).</p>
	 */
	@Owned(order = 2)
	private PackedCollection netTokenPosition;

	/**
	 * The key caches of every layer of {@link #netModel}, {@code [netLayers, maxEventSeqLen,
	 * hiddenSize]}, which it writes and reads across forward passes.
	 */
	@Owned(order = 2)
	private PackedCollection netKeyCaches;

	/** The value caches of every layer of {@link #netModel}, laid out as {@link #netKeyCaches}. */
	@Owned(order = 2)
	private PackedCollection netValueCaches;

	/**
	 * The key caches of every layer of {@link #netTokenModel}, {@code [netTokenLayers,
	 * maxEventSeqLen, hiddenSize]}.
	 */
	@Owned(order = 2)
	private PackedCollection netTokenKeyCaches;

	/** The value caches of every layer of {@link #netTokenModel}, laid out as {@link #netTokenKeyCaches}. */
	@Owned(order = 2)
	private PackedCollection netTokenValueCaches;

	/** Random number generator for sampling. */
	private final Random random;

	/** Receives the raw logits of every inner token step during generation; may be null. */
	private TokenLogitsListener tokenLogitsListener;

	/**
	 * Load a SkyTntMidi model from a weights directory.
	 *
	 * <p>The weights directory must contain protobuf files exported by
	 * {@code extract_skytnt_weights.py}.  Keys follow the HuggingFace naming convention:
	 * {@code net.layers.0.input_layernorm.weight}, etc.</p>
	 *
	 * @param weightsDirectory directory containing exported weight files
	 * @throws IOException if weight files cannot be read
	 */
	public SkyTntMidi(String weightsDirectory) throws IOException {
		this(weightsDirectory, new SkyTntConfig(), new Random());
	}

	/**
	 * Load a SkyTntMidi model with an explicit config and RNG.
	 *
	 * <p>The weights are loaded by this instance and are released by {@link #destroy()}.</p>
	 *
	 * @param weightsDirectory directory containing exported weight files
	 * @param config           model hyperparameters
	 * @param random           random number generator for sampling
	 * @throws IOException if weight files cannot be read
	 */
	public SkyTntMidi(String weightsDirectory, SkyTntConfig config, Random random)
			throws IOException {
		this(config, random);
		this.loadedWeights = new StateDictionary(weightsDirectory);
		Destroyable.initialize(this, model -> model.build(loadedWeights));
	}

	/**
	 * Build a SkyTntMidi model over weights the caller holds.
	 *
	 * <p>Both transformers are built and compiled from {@code weights} according to
	 * {@code config}, reading this instance's own position buffers. The weights are borrowed:
	 * {@link #destroy()} releases everything this instance built, and the caller releases
	 * {@code weights}, which must outlive this instance.</p>
	 *
	 * @param config  model hyperparameters
	 * @param weights the model weights, keyed as exported by {@code extract_skytnt_weights.py}
	 * @param random  random number generator for sampling
	 */
	public SkyTntMidi(SkyTntConfig config, StateDictionary weights, Random random) {
		this(config, random);
		Destroyable.initialize(this, model -> model.build(weights));
	}

	/**
	 * Creates an instance with no transformers, for {@link #build(StateDictionary)} to complete.
	 *
	 * @param config model hyperparameters
	 * @param random random number generator for sampling
	 */
	private SkyTntMidi(SkyTntConfig config, Random random) {
		this.config = config;
		this.random = random;
		this.tokenizer = new SkyTntTokenizerV2();
	}

	/**
	 * Builds both transformers from {@code weights}, and compiles everything a generation step
	 * runs whatever the settings of a generation: the transformers and the embedding of an event and
	 * of a token.
	 *
	 * @param weights the model weights, which are borrowed
	 */
	private void build(StateDictionary weights) {
		this.netPosition = new PackedCollection(1);
		this.netTokenPosition = new PackedCollection(1);
		this.netInput = new PackedCollection(shape(1, config.hiddenSize));
		this.netTokenInput = new PackedCollection(shape(1, config.hiddenSize));
		this.permittedLogits = new PackedCollection(config.vocabSize);
		this.netKeyCaches = keyValueCaches(config.netLayers);
		this.netValueCaches = keyValueCaches(config.netLayers);
		this.netTokenKeyCaches = keyValueCaches(config.netTokenLayers);
		this.netTokenValueCaches = keyValueCaches(config.netTokenLayers);

		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource("/pdsl/midi/skytnt_lm_head.pdsl");

		CollectionProducer netFreqCis = RotationFeatures.computeRopeFreqs(
				config.ropeTheta, config.netHeadSize, config.maxEventSeqLen);
		CollectionProducer netTokenFreqCis = RotationFeatures.computeRopeFreqs(
				config.ropeTheta, config.netTokenHeadSize, config.maxEventSeqLen);

		log("Building net model (" + config.netLayers + " layers, hiddenSize=" +
				config.hiddenSize + ", heads=" + config.netHeads + ")");
		this.netModel = buildTransformerModel(
				"net", weights, program,
				config.netLayers, config.netHeads, netFreqCis, netPosition,
				netKeyCaches, netValueCaches, false, config.rmsNormEps, null);
		this.netCompiledModel = netModel.compile(false);

		log("Building net_token model (" + config.netTokenLayers + " layers, hiddenSize=" +
				config.hiddenSize + ", heads=" + config.netTokenHeads + ")");
		this.netTokenModel = buildTransformerModel(
				"net_token", weights, program,
				config.netTokenLayers, config.netTokenHeads, netTokenFreqCis, netTokenPosition,
				netTokenKeyCaches, netTokenValueCaches, true, config.rmsNormEps,
				weights.get("lm_head.weight"));
		this.netTokenCompiledModel = netTokenModel.compile(false);

		PackedCollection eventTable = weights.get("net.embed_tokens.weight");
		PackedCollection tokenTable = weights.get("net_token.embed_tokens.weight");
		this.eventLoader = AutoregressiveModel.tokenLoader(netInput, config.maxTokenSeq,
				(row, ids) -> {
					int type = row[0], time1 = row[1], time2 = row[2], track = row[3];
					int param1 = row[4], param2 = row[5], param3 = row[6], param4 = row[7];
					ids.fill(type, time1, time2, track, param1, param2, param3, param4);
				},
				ids -> embedEvent(eventTable, ids));
		this.tokenLoader = AutoregressiveModel.tokenLoader(netTokenInput, 1,
				(token, id) -> id.fill(token),
				id -> rows(shape(1, config.hiddenSize), cp(tokenTable), id));
		log("SkyTntMidi model loaded successfully");
	}

	// -----------------------------------------------------------------------
	//  Public generation API
	// -----------------------------------------------------------------------

	/**
	 * Generate a MIDI event sequence from a prompt token sequence with no track filter.
	 *
	 * <p>Equivalent to calling
	 * {@link #generate(int[][], int, double, double, int, int[])} with
	 * {@code allowedTrackIds == null}.</p>
	 *
	 * @param promptTokens  token array of shape (promptLen x maxTokenSeq); must not be null
	 * @param maxNewEvents  maximum number of new events to generate
	 * @param temperature   sampling temperature (0 = greedy argmax)
	 * @param topP          nucleus sampling threshold (1.0 = no nucleus filtering)
	 * @param topK          top-k limit (0 = no top-k filtering)
	 * @return full token array including prompt, shape ((promptLen + generatedLen) x maxTokenSeq)
	 */
	public int[][] generate(int[][] promptTokens, int maxNewEvents,
							double temperature, double topP, int topK) {
		return generate(promptTokens, maxNewEvents, temperature, topP, topK, null);
	}

	/**
	 * Generate a MIDI event sequence from a prompt token sequence, optionally
	 * restricting generated events to a subset of MIDI track IDs.
	 *
	 * <p>The prompt is prefilled into the main transformer's KV cache before generation
	 * begins.  The first row of {@code promptTokens} should be the BOS event
	 * ({@code [1, 0, 0, 0, 0, 0, 0, 0]}).  Generation stops when the model produces
	 * an EOS token or {@code maxNewEvents} events have been generated.</p>
	 *
	 * <p>When {@code allowedTrackIds} is non-null the per-event track parameter
	 * (step 3 of the inner token loop) is constrained to the supplied set: only
	 * track values present in the array can be sampled.  Other event parameters
	 * (event-type, time, channel, pitch, velocity, duration, etc.) are unaffected.
	 * Prompt events are never filtered — they are prefilled verbatim — so events
	 * with disallowed tracks in the prompt remain in the returned sequence.</p>
	 *
	 * @param promptTokens    token array of shape (promptLen x maxTokenSeq); must not be null
	 * @param maxNewEvents    maximum number of new events to generate
	 * @param temperature     sampling temperature (0 = greedy argmax)
	 * @param topP            nucleus sampling threshold (1.0 = no nucleus filtering)
	 * @param topK            top-k limit (0 = no top-k filtering)
	 * @param allowedTrackIds when non-null, restricts generated events to the
	 *                        specified track IDs (0–127). {@code null} means
	 *                        no filter (preserves legacy behaviour). Empty array
	 *                        is rejected because it would block all generation.
	 * @return full token array including prompt, shape ((promptLen + generatedLen) x maxTokenSeq)
	 * @throws IllegalArgumentException if {@code allowedTrackIds} is a zero-length array
	 *         or contains a value outside the valid range [0, 127]
	 */
	public int[][] generate(int[][] promptTokens, int maxNewEvents,
							double temperature, double topP, int topK,
							int[] allowedTrackIds) {
		return generate(promptTokens, maxNewEvents, temperature, topP, topK,
				allowedTrackIds, false);
	}

	/**
	 * Variant of {@link #generate(int[][], int, double, double, int, int[])} that
	 * can additionally forbid the model from emitting {@code patch_change} events
	 * during generation.
	 *
	 * <p>When {@code disablePatchChange} is {@code true} the {@code PATCH_CHANGE}
	 * event type is masked out at the event-type step (step 0), so a channel's
	 * instrument binding established by a seeded prompt {@code patch_change} cannot
	 * be overwritten mid-generation.  This mirrors the SkyTNT reference's
	 * {@code disable_patch_change=True} behaviour.  All other filter semantics are
	 * identical to the {@code allowedTrackIds} overload.</p>
	 *
	 * @param promptTokens       token array of shape (promptLen x maxTokenSeq)
	 * @param maxNewEvents       maximum number of new events to generate
	 * @param temperature        sampling temperature (0 = greedy argmax)
	 * @param topP               nucleus sampling threshold (1.0 = no nucleus filtering)
	 * @param topK               top-k limit (0 = no top-k filtering)
	 * @param allowedTrackIds    when non-null, restricts generated events to the
	 *                           specified track IDs (0–127); {@code null} = no filter
	 * @param disablePatchChange when {@code true}, the model may not generate
	 *                           {@code patch_change} events
	 * @return full token array including prompt
	 * @throws IllegalArgumentException if {@code allowedTrackIds} is a zero-length
	 *         array or contains a value outside [0, 127], or {@code topP} is not in (0, 1]
	 */
	public int[][] generate(int[][] promptTokens, int maxNewEvents,
							double temperature, double topP, int topK,
							int[] allowedTrackIds, boolean disablePatchChange) {
		Set<Integer> allowedTrackTokens = validateAndExpandTrackFilter(allowedTrackIds);
		List<int[]> sequence = new ArrayList<>(Arrays.asList(promptTokens));

		if (promptTokens.length > 0 && maxNewEvents > 0) {
			try (PackedCollection samplingTemperature = new PackedCollection(1);
				 EventGenerator events = new EventGenerator(samplingTemperature, topK,
						 allowedTrackTokens, disablePatchChange)) {
				events.setTemperature(temperature);
				events.setTopP(topP);
				events.generate(promptTokens, maxNewEvents, this::isEnd).stream()
						.filter(row -> !isEnd(row)).forEach(sequence::add);
			}
		}

		return sequence.toArray(new int[0][]);
	}

	/**
	 * Returns whether {@code row} is the row that ends a piece.
	 *
	 * @param row the token row of an event
	 * @return true if its first token is EOS
	 */
	private boolean isEnd(int[] row) { return row[0] == config.eosId; }

	/**
	 * Compiles the operation that copies the most recent {@code net_token} logits into
	 * {@link #permittedLogits}, suppressing those a step may not sample. It is given the token IDs
	 * the step permits, of which it reads the first and the last (see {@link #candidates}).
	 *
	 * @param topK     the top-k limit (0 or negative for none)
	 * @param excluded the IDs of the tokens the filters of the generation exclude from every event,
	 *                 in ascending order, possibly none
	 * @return the filter, which the caller owns
	 */
	private AutoregressiveModel.TokenLoader<int[]> logitsFilter(int topK, int[] excluded) {
		boolean limited = topK > 0 && topK < config.vocabSize;
		return AutoregressiveModel.tokenLoader(permittedLogits, 2,
				(ids, limits) -> {
					int first = ids[0], last = ids[ids.length - 1];
					limits.fill(first, last);
				},
				limits -> limited ? largestCandidates(topK, limits, excluded) : candidates(limits, excluded));
	}

	/**
	 * The outer autoregressive loop, whose token is a whole event. The main transformer
	 * ({@code net}) is fed one event per step, and each new event is decoded from its hidden
	 * state by the token transformer ({@code net_token}), one token at a time.
	 */
	private final class EventGenerator extends AutoregressiveModel<int[]> {
		/**
		 * The filter of the logits every token is sampled from, compiled for the top-k limit and
		 * the token filters of this generation.
		 */
		private TokenLoader<int[]> logitsFilter;

		/** The vocabulary positions of the permitted tracks, or {@code null} for every track. */
		private final Set<Integer> allowedTrackTokens;

		/** Whether {@code patch_change} events are forbidden. */
		private final boolean disablePatchChange;

		/** The number of events decoded so far. */
		private int decoded;

		/**
		 * Creates a generator over the compiled transformers of the enclosing model.
		 *
		 * @param temperature        single-element collection holding the sampling temperature,
		 *                           which must outlive this generator
		 * @param topK               top-k limit (0 or negative for none)
		 * @param allowedTrackTokens the vocabulary positions of the permitted tracks, or
		 *                           {@code null} for every track
		 * @param disablePatchChange whether {@code patch_change} events are forbidden
		 */
		private EventGenerator(PackedCollection temperature, int topK,
							   Set<Integer> allowedTrackTokens, boolean disablePatchChange) {
			super(netPosition, temperature);
			this.allowedTrackTokens = allowedTrackTokens;
			this.disablePatchChange = disablePatchChange;
			Destroyable.initialize(this, generator ->
					generator.logitsFilter = logitsFilter(topK, generator.excludedTokens()));
		}

		/** Releases the logits filter, then the operations every generator compiles. */
		@Override
		public void destroy() {
			Try.runAll(List.<Runnable>of(
					() -> Destroyable.destroy(logitsFilter),
					super::destroy));
		}

		/**
		 * Returns the tokens that the tokenizer allows at some step and the filters of this
		 * generation exclude. Only the event type and the track are filtered, and the tokenizer
		 * allows the same track tokens for every event type, so those of a note stand for all of them.
		 *
		 * @return the IDs of the excluded tokens in ascending order, none for a generation without
		 *         filters
		 */
		private int[] excludedTokens() {
			return IntStream.concat(excludedTokens(0, -1),
					excludedTokens(3, SkyTntTokenizerV2.EVENT_NOTE)).toArray();
		}

		/**
		 * Returns the tokens that the tokenizer allows at one step and the filters of this generation
		 * exclude, as {@link #validTokenIds(int, int)}, which alone applies the filters, reports them.
		 *
		 * @param step        the position within the event's token row
		 * @param eventTypeId the event type chosen at step 0, ignored at that step
		 * @return the IDs of the excluded tokens
		 */
		private IntStream excludedTokens(int step, int eventTypeId) {
			int[] permitted = validTokenIds(step, eventTypeId);
			return IntStream.of(tokenizer.getValidTokenIds(step, eventTypeId))
					.filter(id -> !containsToken(permitted, id));
		}

		@Override
		protected void load(int[] event) { eventLoader.accept(event); }

		@Override
		protected PackedCollection forward() { return netCompiledModel.forward(netInput); }

		/**
		 * Decodes the next event. The first step feeds {@code net}'s hidden state to
		 * {@code net_token}, and every later step the token before it; decoding ends at the
		 * first PAD. The result is the EOS row when the model ends the piece.
		 *
		 * @param hidden the hidden state of the previous event
		 * @return the token row of the event
		 * @throws IllegalStateException if the sampled token is not one the step permits, which
		 *                               means the logits were invalid
		 */
		@Override
		protected int[] sample(PackedCollection hidden) {
			int[] end = new int[config.maxTokenSeq];
			end[0] = config.eosId;

			int event = decoded++;
			int[] row = new int[config.maxTokenSeq];
			int eventTypeId = -1;

			for (int step = 0; step < config.maxTokenSeq; step++) {
				if (step > 0) tokenLoader.accept(row[step - 1]);
				netTokenPosition.fill(step);
				PackedCollection logits = netTokenCompiledModel.forward(step == 0 ? hidden : netTokenInput);
				if (tokenLogitsListener != null) {
					tokenLogitsListener.tokenLogits(event, step, logits);
				}

				int[] validIds = validTokenIds(step, eventTypeId);
				logitsFilter.accept(validIds);
				int token = sampleToken(permittedLogits, config.vocabSize, random);

				if (!containsToken(validIds, token)) {
					throw new IllegalStateException("Sampled token " + token + " at step " + step
							+ " of event " + event + " is not permitted there");
				}

				if (step == 0) {
					if (token == config.eosId) return end;
					eventTypeId = token;
				} else if (token == config.padId) {
					break;
				}

				row[step] = token;
			}

			return row;
		}

		/**
		 * Returns the token IDs permitted at a step of the event being decoded: those the
		 * tokenizer allows, less the ones the filters of this generator exclude.
		 *
		 * @param step        the position within the event's token row
		 * @param eventTypeId the event type chosen at step 0, ignored at that step
		 * @return the permitted token IDs
		 */
		private int[] validTokenIds(int step, int eventTypeId) {
			int[] validIds = tokenizer.getValidTokenIds(step, eventTypeId);
			if (step == 0 && disablePatchChange) {
				return removeToken(validIds, SkyTntTokenizerV2.EVENT_PATCH_CHANGE);
			}
			if (step == 3 && allowedTrackTokens != null) {
				return intersectWithTokenSet(validIds, allowedTrackTokens);
			}
			return validIds;
		}
	}

	/**
	 * Generate complementary MIDI events from a list of existing events with no track filter.
	 *
	 * <p>Equivalent to calling
	 * {@link #generateFromEvents(List, int, double, double, int, int, int[])}
	 * with {@code allowedTrackIds == null}.</p>
	 *
	 * @param promptEvents   existing events to use as context (not returned in output)
	 * @param maxNewEvents   maximum number of new events to generate
	 * @param temperature    sampling temperature
	 * @param topP           nucleus sampling threshold
	 * @param topK           top-k limit (0 = disabled)
	 * @param ticksPerBeat   MIDI PPQ resolution for timing quantization
	 * @return newly generated MIDI events (does not include prompt events); {@code tick} fields
	 *         are measured from time 0 of the full sequence (prompt + generated).
	 *         Caller can locate the prompt/generated boundary at the last tick of the prompt's events.
	 */
	public List<MidiNoteEvent> generateFromEvents(List<MidiNoteEvent> promptEvents,
													int maxNewEvents, double temperature,
													double topP, int topK, int ticksPerBeat) {
		return generateFromEvents(promptEvents, maxNewEvents, temperature,
				topP, topK, ticksPerBeat, null);
	}

	/**
	 * Generate complementary MIDI events from a list of existing events, optionally
	 * restricting generated events to a subset of MIDI track IDs.
	 *
	 * <p>Converts the events to tokens (with BOS), generates up to
	 * {@code maxNewEvents} additional events, detokenizes the full token sequence
	 * (prompt + generated), and returns only the newly generated events (not the
	 * prompt events).</p>
	 *
	 * <p>The {@code tick} field of every returned event is measured from <em>time 0
	 * of the full sequence</em> (i.e., from the beginning of the prompt, not from the
	 * start of the generated portion).  Callers can locate the prompt/generated boundary
	 * at the last tick value in the prompt events.</p>
	 *
	 * <p>When {@code allowedTrackIds} is non-null, generated events are constrained
	 * to the supplied track IDs (see
	 * {@link #generate(int[][], int, double, double, int, int[])} for full filter
	 * semantics).  Prompt events are tokenized verbatim — the filter does not
	 * touch them — and are absent from the returned list either way.</p>
	 *
	 * @param promptEvents    existing events to use as context (not returned in output)
	 * @param maxNewEvents    maximum number of new events to generate
	 * @param temperature     sampling temperature
	 * @param topP            nucleus sampling threshold
	 * @param topK            top-k limit (0 = disabled)
	 * @param ticksPerBeat    MIDI PPQ resolution for timing quantization
	 * @param allowedTrackIds when non-null, restricts generated events to the
	 *                        specified track IDs (0–127). {@code null} means
	 *                        no filter. Empty array is rejected.
	 * @return newly generated MIDI events (does not include prompt events); {@code tick}
	 *         fields are absolute (measured from time 0 of the full sequence)
	 * @throws IllegalArgumentException if {@code allowedTrackIds} is a zero-length array
	 *         or contains a value outside the valid range [0, 127]
	 */
	public List<MidiNoteEvent> generateFromEvents(List<MidiNoteEvent> promptEvents,
													int maxNewEvents, double temperature,
													double topP, int topK, int ticksPerBeat,
													int[] allowedTrackIds) {
		return generateFromEvents(promptEvents, maxNewEvents, temperature, topP, topK,
				ticksPerBeat, allowedTrackIds, false);
	}

	/**
	 * Variant of
	 * {@link #generateFromEvents(List, int, double, double, int, int, int[])} that
	 * can additionally forbid the model from emitting {@code patch_change} events
	 * (see {@link #generate(int[][], int, double, double, int, int[], boolean)}).
	 *
	 * @param promptEvents       existing events to use as context (not returned)
	 * @param maxNewEvents       maximum number of new events to generate
	 * @param temperature        sampling temperature
	 * @param topP               nucleus sampling threshold
	 * @param topK               top-k limit (0 = disabled)
	 * @param ticksPerBeat       MIDI PPQ resolution for timing quantization
	 * @param allowedTrackIds    when non-null, restricts generated events to the
	 *                           supplied track IDs
	 * @param disablePatchChange when {@code true}, the model may not generate
	 *                           {@code patch_change} events
	 * @return newly generated MIDI events (does not include prompt events)
	 */
	public List<MidiNoteEvent> generateFromEvents(List<MidiNoteEvent> promptEvents,
													int maxNewEvents, double temperature,
													double topP, int topK, int ticksPerBeat,
													int[] allowedTrackIds,
													boolean disablePatchChange) {
		int[][] promptTokens = tokenizer.tokenize(promptEvents, ticksPerBeat);
		int promptLen = promptTokens.length;

		int[][] fullSequence = generate(promptTokens, maxNewEvents, temperature, topP, topK,
				allowedTrackIds, disablePatchChange);

		if (fullSequence.length <= promptLen) {
			return new ArrayList<>();
		}

		// Detokenize the full sequence so that the accumulated time1 state from the prompt
		// is carried through to the generated rows, producing absolute ticks throughout.
		List<MidiNoteEvent> allEvents = tokenizer.detokenize(fullSequence, ticksPerBeat);
		int promptEventCount = promptEvents.size();
		if (allEvents.size() <= promptEventCount) {
			return new ArrayList<>();
		}
		return new ArrayList<>(allEvents.subList(promptEventCount, allEvents.size()));
	}

	// -----------------------------------------------------------------------
	//  Accessors for testing
	// -----------------------------------------------------------------------

	/** Returns the model configuration. */
	public SkyTntConfig getConfig() { return config; }

	/** Returns the tokenizer. */
	public SkyTntTokenizerV2 getTokenizer() { return tokenizer; }

	/**
	 * Sets the listener that receives the raw logits of every inner token step of
	 * subsequent {@code generate} calls, or removes it when {@code listener} is null.
	 *
	 * @param listener the listener, or null for none
	 */
	public void setTokenLogitsListener(TokenLogitsListener listener) {
		this.tokenLogitsListener = listener;
	}

	/**
	 * Receives the raw {@code net_token} logits produced at each step of the inner
	 * token loop, before the validity mask, track filter or sampling is applied.
	 * This is how the logits are compared with the reference implementation.
	 */
	@FunctionalInterface
	public interface TokenLogitsListener {
		/**
		 * Called once per inner token step.
		 *
		 * @param eventIndex index of the event being generated, counted from 0 for
		 *                   the first event after the prompt
		 * @param step       position within the event's token row (0 = event type)
		 * @param logits     raw logits, shape {@code [1, vocabSize]}; the collection
		 *                   is the model's output buffer and is only valid for the
		 *                   duration of the call
		 */
		void tokenLogits(int eventIndex, int step, PackedCollection logits);
	}

	// -----------------------------------------------------------------------
	//  Model construction (static to keep the class orchestration-only)
	// -----------------------------------------------------------------------

	/**
	 * Allocates the zero-filled key or value caches of a transformer of {@code layers} layers,
	 * shaped by {@link SkyTntConfig#keyValueCacheShape}.
	 *
	 * @param layers the number of layers of the transformer
	 * @return the caches, which the caller owns
	 */
	private PackedCollection keyValueCaches(int layers) {
		PackedCollection caches = new PackedCollection(config.keyValueCacheShape(layers));
		caches.clear();
		return caches;
	}

	/**
	 * Requires {@code caches} to hold one cache of {@code cacheShape} per layer.
	 *
	 * @param name       the parameter name, for the error message
	 * @param caches     the caches given
	 * @param layers     the number of layers
	 * @param cacheShape the shape of one layer's cache
	 * @throws IllegalArgumentException if {@code caches} is null or not {@code [layers, cacheShape]}
	 */
	private static void requireCaches(String name, PackedCollection caches, int layers,
									  TraversalPolicy cacheShape) {
		TraversalPolicy expected = cacheShape.prependDimension(layers);
		if (caches == null || !expected.equalsIgnoreAxis(caches.getShape())) {
			throw new IllegalArgumentException(name + " must be " + expected + ", not "
					+ (caches == null ? "null" : caches.getShape()));
		}
	}

	/**
	 * Build a LLaMA-style transformer, for the caller to compile, using PDSL block definitions.
	 *
	 * <p>Each block is assembled via {@link PdslLoader#buildLayer} with layer-specific
	 * weights from the {@link StateDictionary}.  All neural-network computation
	 * (attention, RMSNorm, SwiGLU FFN, residual connections) is defined in the
	 * {@code skytnt_block.pdsl} and {@code skytnt_lm_head.pdsl} PDSL files; this
	 * method only assembles the block sequence and manages weight loading. The single
	 * {@code program} holds every layer of both files, because {@code skytnt_lm_head.pdsl}
	 * imports {@code skytnt_block.pdsl}, which in turn imports {@code /pdsl/attention.pdsl}
	 * for its decomposed {@code attention} stage.</p>
	 *
	 * <p>That decomposed stage takes its key and value caches as the {@code key_cache} and
	 * {@code value_cache} parameters of {@code skytnt_block}, so this method binds, for layer
	 * {@code i}, the {@code [seqLen, hiddenSize]} row {@code i} of {@code keyCaches} and of
	 * {@code valueCaches} under those names. They are state that persists across forward passes —
	 * row {@code position} is rewritten on every pass and every row up to {@code position} is
	 * read — and belong to the caller, who clears them for a new sequence and releases them after
	 * the model.</p>
	 *
	 * <p>The weights, {@code lmHeadWeight}, {@code position} and the caches are borrowed:
	 * destroying the returned model, or anything compiled from it, leaves them to their owners.
	 * The caller owns the returned model, and destroys whatever it compiles from it before the
	 * model. If the build fails, the layers built so far are released before the failure
	 * propagates.</p>
	 *
	 * @param prefix        weight key prefix ({@code "net"} or {@code "net_token"})
	 * @param stateDict     weight source
	 * @param program       parsed {@code skytnt_lm_head.pdsl}, which imports {@code skytnt_block.pdsl},
	 *                      so it defines {@code skytnt_block}, {@code skytnt_norm} and {@code skytnt_lm_head}
	 * @param numLayers     number of LLaMA blocks
	 * @param numHeads      number of attention heads
	 * @param freqCis       precomputed RoPE frequency table
	 * @param position      scalar position reference for KV cache indexing
	 * @param keyCaches     the key caches of every layer, {@code [numLayers, seqLen, hiddenSize]}
	 * @param valueCaches   the value caches of every layer, shaped as {@code keyCaches}
	 * @param withLmHead    if true, append an LM head after the final norm
	 * @param epsilon       RMSNorm epsilon
	 * @param lmHeadWeight  LM head weight (only used when withLmHead is true)
	 * @return the transformer, ready to be compiled
	 * @throws IllegalArgumentException if a cache is not {@code [numLayers, seqLen, hiddenSize]}
	 */
	public static Model buildTransformerModel(String prefix, StateDictionary stateDict,
											   PdslNode.Program program,
											   int numLayers, int numHeads,
											   CollectionProducer freqCis,
											   PackedCollection position,
											   PackedCollection keyCaches,
											   PackedCollection valueCaches,
											   boolean withLmHead,
											   double epsilon,
											   PackedCollection lmHeadWeight) {
		PdslLoader loader = new PdslLoader();
		int hiddenSize = freqCis.getShape().length(1) * 2 * numHeads;
		int headSize = hiddenSize / numHeads;
		int seqLen = freqCis.getShape().length(0);
		TraversalPolicy inputShape = new TraversalPolicy(1, hiddenSize);
		TraversalPolicy cacheShape = new TraversalPolicy(seqLen, hiddenSize);
		requireCaches("keyCaches", keyCaches, numLayers, cacheShape);
		requireCaches("valueCaches", valueCaches, numLayers, cacheShape);

		return Destroyable.initialize(new Model(inputShape), model -> {
			for (int i = 0; i < numLayers; i++) {
				String layerKey = prefix + ".layers." + i;

				PackedCollection keyCache = keyCaches.range(cacheShape, i * cacheShape.getTotalSize());
				PackedCollection valueCache = valueCaches.range(cacheShape, i * cacheShape.getTotalSize());

				Map<String, Object> args = new HashMap<>();
				args.put("heads", numHeads);
				args.put("head_size", headSize);
				args.put("rms_att_weight", stateDict.get(layerKey + ".input_layernorm.weight"));
				args.put("wq", stateDict.get(layerKey + ".self_attn.q_proj.weight"));
				args.put("wk", stateDict.get(layerKey + ".self_attn.k_proj.weight"));
				args.put("wv", stateDict.get(layerKey + ".self_attn.v_proj.weight"));
				args.put("wo", stateDict.get(layerKey + ".self_attn.o_proj.weight"));
				args.put("freq_cis", freqCis);
				args.put("position", position);
				args.put("key_cache", keyCache);
				args.put("value_cache", valueCache);
				args.put("rms_ffn_weight", stateDict.get(layerKey + ".post_attention_layernorm.weight"));
				args.put("gate_proj", stateDict.get(layerKey + ".mlp.gate_proj.weight"));
				args.put("up_proj", stateDict.get(layerKey + ".mlp.up_proj.weight"));
				args.put("down_proj", stateDict.get(layerKey + ".mlp.down_proj.weight"));
				args.put("epsilon", epsilon);

				Block block = loader.buildLayer(program, "skytnt_block", inputShape, args);
				model.add(block);
			}

			PackedCollection normWeight = stateDict.get(prefix + ".norm.weight");

			if (withLmHead) {
				Map<String, Object> headArgs = new HashMap<>();
				headArgs.put("norm_weights", normWeight);
				headArgs.put("lm_head_weight", lmHeadWeight);
				headArgs.put("epsilon", epsilon);

				Block lmHeadBlock = loader.buildLayer(program, "skytnt_lm_head",
						inputShape, headArgs);
				model.add(lmHeadBlock);
			} else {
				Map<String, Object> normArgs = new HashMap<>();
				normArgs.put("norm_weights", normWeight);
				normArgs.put("epsilon", epsilon);

				Block normBlock = loader.buildLayer(program, "skytnt_norm",
						inputShape, normArgs);
				model.add(normBlock);
			}
		});
	}

	// -----------------------------------------------------------------------
	//  Computations compiled once and run at every generation step
	// -----------------------------------------------------------------------

	/**
	 * The embedding of one event: the sum of the embeddings of its non-PAD tokens, which is
	 * the {@code embed_tokens(x).sum(dim=-2)} operation of the Python model.
	 *
	 * @param table the embedding table of {@code net}, shape {@code [vocabSize, hiddenSize]}
	 * @param ids   the event's token row, shape {@code [maxTokenSeq]}
	 * @return the summed embedding, {@code hiddenSize} values
	 */
	private CollectionProducer embedEvent(PackedCollection table, Producer<PackedCollection> ids) {
		CollectionProducer embeddings = rows(shape(config.maxTokenSeq, config.hiddenSize), cp(table), ids);
		return matmul(embeddings.permute(1, 0), equals(ids, c(config.padId), c(0.0), c(1.0)));
	}

	/**
	 * The most recent {@code net_token} logits, with a large negative value in place of every
	 * logit that is not a candidate at a step. The tokenizer permits one contiguous range of
	 * token IDs at each step, so a token is a candidate when its ID is in that range and the
	 * filters of the generation do not exclude it (see {@link #permitting(int[])}).
	 *
	 * @param limits   the first and the last token ID of the range
	 * @param excluded the IDs of the excluded tokens, in ascending order, possibly none
	 * @return the filtered logits, shape {@code [vocabSize]}
	 */
	private CollectionProducer candidates(Producer<PackedCollection> limits, int[] excluded) {
		TraversalPolicy vocabulary = shape(config.vocabSize);
		CollectionProducer ids = integers(0, config.vocabSize);
		CollectionProducer logits = cp(netTokenCompiledModel.getOutput()).reshape(vocabulary);
		CollectionProducer candidate = greaterThanOrEqual(ids, c(limits, 0))
				.and(lessThanOrEqual(ids, c(limits, 1)))
				.and(permitting(excluded));
		return greaterThan(candidate, c(0.0), logits, c(-MASKED_LOGIT_PENALTY));
	}

	/**
	 * The {@link #candidates}, with a large negative value in place of every one that is
	 * not among the {@code k} largest, which {@link #largestMask(Producer, int)} marks.
	 *
	 * @param k        the number of candidates to keep
	 * @param limits   the first and the last token ID of the range
	 * @param excluded the IDs of the excluded tokens, in ascending order, possibly none
	 * @return the filtered logits, shape {@code [vocabSize]}
	 */
	private CollectionProducer largestCandidates(int k, Producer<PackedCollection> limits, int[] excluded) {
		CollectionProducer candidates = candidates(limits, excluded);
		return greaterThan(largestMask(candidates, k), c(0.0), candidates, c(-MASKED_LOGIT_PENALTY));
	}

	/**
	 * One flag per vocabulary entry for the filters of a generation: zero for every excluded token
	 * and one for every other. The flags are part of the graph of the {@link #logitsFilter filter}
	 * that reads them, so whether they are computed once into a buffer or compared at every step
	 * is the optimizer's decision. Consecutive excluded IDs are compared as one range, so the
	 * computation has two comparisons for each run of them, however many tokens a run holds.
	 *
	 * @param excluded the IDs of the excluded tokens, in ascending order, possibly none
	 * @return the flags, shape {@code [vocabSize]}
	 */
	private CollectionProducer permitting(int[] excluded) {
		CollectionProducer ids = integers(0, config.vocabSize);
		List<Producer<?>> memberships = new ArrayList<>();
		memberships.add(zeros(shape(config.vocabSize)));

		int first = 0;
		for (int i = 1; i <= excluded.length; i++) {
			if (i == excluded.length || excluded[i] != excluded[i - 1] + 1) {
				memberships.add(greaterThanOrEqual(ids, c(excluded[first]))
						.and(lessThanOrEqual(ids, c(excluded[i - 1]))));
				first = i;
			}
		}

		return equals(add(memberships), c(0.0));
	}

	// -----------------------------------------------------------------------
	//  Track-filter helpers (orchestration over int[] vocabulary positions)
	// -----------------------------------------------------------------------

	/**
	 * Validates a caller-supplied {@code allowedTrackIds} array and expands it
	 * to the corresponding vocabulary token positions used at step 3 of the
	 * inner token loop.
	 *
	 * <p>The returned set is built once per call to {@code generate()} and
	 * re-used on every iteration of the inner token loop, so the per-event
	 * filter intersection at step 3 is O(|validIds|) rather than O(|validIds|
	 * + |filter|).</p>
	 *
	 * @param allowedTrackIds the raw track ID filter from the caller; may be null
	 * @return null when {@code allowedTrackIds} is null (no filter); otherwise a
	 *         set of vocabulary positions {@code TRACK_OFFSET + id} for each
	 *         allowed track ID
	 * @throws IllegalArgumentException if the array is empty or contains values
	 *         outside [0, 127]
	 */
	static Set<Integer> validateAndExpandTrackFilter(int[] allowedTrackIds) {
		if (allowedTrackIds == null) {
			return null;
		}
		if (allowedTrackIds.length == 0) {
			throw new IllegalArgumentException(
					"empty track filter would block all generation");
		}
		Set<Integer> tokens = new HashSet<>(allowedTrackIds.length * 2);
		for (int i = 0; i < allowedTrackIds.length; i++) {
			int id = allowedTrackIds[i];
			if (id < 0 || id >= SkyTntTokenizerV2.TRACK_RANGE) {
				throw new IllegalArgumentException(
						"allowedTrackIds[" + i + "] = " + id +
								" is out of range [0, " +
								(SkyTntTokenizerV2.TRACK_RANGE - 1) + "]");
			}
			tokens.add(SkyTntTokenizerV2.TRACK_OFFSET + id);
		}
		return tokens;
	}

	/**
	 * Returns the intersection of a tokenizer validity mask with a
	 * caller-supplied allow-list expressed as a {@link Set} of token IDs.
	 * The result preserves the order of the input {@code validIds}, which
	 * keeps the per-step distribution shape predictable.
	 *
	 * @param validIds   the base validity mask from the tokenizer
	 * @param filterSet  the supplemental allow-list (e.g. allowed track token IDs)
	 * @return new array containing only token IDs present in both inputs
	 */
	static int[] intersectWithTokenSet(int[] validIds, Set<Integer> filterSet) {
		int[] tmp = new int[validIds.length];
		int n = 0;
		for (int id : validIds) {
			if (filterSet.contains(id)) {
				tmp[n++] = id;
			}
		}
		return Arrays.copyOf(tmp, n);
	}

	/**
	 * Returns a copy of {@code validIds} with every occurrence of
	 * {@code excludedId} removed.  Used to forbid a specific event type (e.g.
	 * {@code PATCH_CHANGE}) at the event-type step.
	 *
	 * @param validIds   the candidate token IDs
	 * @param excludedId the token ID to drop
	 * @return a new array without {@code excludedId}
	 */
	static int[] removeToken(int[] validIds, int excludedId) {
		int[] tmp = new int[validIds.length];
		int n = 0;
		for (int id : validIds) {
			if (id != excludedId) {
				tmp[n++] = id;
			}
		}
		return Arrays.copyOf(tmp, n);
	}

	/**
	 * Reports whether {@code token} is one of {@code validIds}.
	 *
	 * <p>Used to check every sampled token against the mask that produced it.
	 * {@link #candidates} sets every disallowed position to a large negative
	 * logit before sampling, so a sample is found here unless the logits were invalid
	 * (not a number, for example), in which case generation fails rather than
	 * continuing from a token the event cannot hold.</p>
	 *
	 * @param validIds the token IDs the mask allowed at this step
	 * @param token    the token that was actually sampled
	 * @return true if {@code token} appears in {@code validIds}
	 */
	static boolean containsToken(int[] validIds, int token) {
		for (int id : validIds) {
			if (id == token) {
				return true;
			}
		}
		return false;
	}
}
