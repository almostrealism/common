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
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.hardware.Input;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The thinker of a Qwen3-Omni captioner checkpoint (such as Qwen3-Omni-30B-A3B-Captioner): a
 * {@link Qwen3MoeConfig mixture-of-experts} {@link Qwen3} decoder whose prompts carry clips of
 * audio, which it describes in prose.
 *
 * <p>{@link #describeTokens(List, String, int)} follows the reference processor and thinker for a
 * user message holding one or more clips, optionally followed by a text question;
 * {@link #caption(PackedCollection, int)} is the message holding one clip and no text:</p>
 * <ol>
 *   <li>each clip's {@link Qwen3OmniAudioConfig#features Whisper features} are encoded by
 *       {@code /pdsl/qwen3_omni_audio.pdsl} over the checkpoint's {@code audio_tower}, giving
 *       {@link Qwen3OmniAudioConfig#positions(int) one row} per encoded position;</li>
 *   <li>the prompt is the checkpoint's chat template for that message: {@code <|im_start|>user\n},
 *       then for each clip in order {@code <|audio_start|>}, one {@code <|audio_pad|>} per row
 *       and {@code <|audio_end|>}, then the question's text as it is, then
 *       {@code <|im_end|>\n<|im_start|>assistant\n}. The template renders a message's audio and
 *       text items in their order, so a question placed after the clips is what a message of
 *       clips followed by text renders to;</li>
 *   <li>the decoder is fed the rows of the clips' encodings, clip after clip, in place of the
 *       placeholders' {@link #embedding(int) embeddings}, in order. Positions are plain token
 *       indices, which is what the multimodal rotary positions reduce to when a prompt holds
 *       audio and text and no image or video;</li>
 *   <li>the answer is continued until {@code <|im_end|>}, greedily unless a
 *       {@link #setTemperature(double) temperature} is set.</li>
 * </ol>
 *
 * <p>The published captioner checkpoint's model card describes it as taking one clip per
 * inference and no text prompt. The chat template and the processor accept a message of two
 * clips and a question, and this class builds it exactly as they do, but answers to such
 * prompts come from a fine-tune that was not described as trained for them; how useful they
 * are is a property of the checkpoint, not of this class.</p>
 *
 * <p>The sizes and token ids are read from the checkpoint's {@code config.json}, its weights from
 * the safetensors shards, and its tokenizer from {@code vocab.json}, {@code merges.txt} and
 * {@code tokenizer_config.json}. The decoder is compiled once, when the captioner is created; the
 * encoder is compiled for each clip, since its layout depends on the clip's length.</p>
 *
 * <p>The decoder's experts are widened to 32-bit floats as they are read, about 116 GB for the
 * published checkpoint, so the host needs that much memory.</p>
 */
public class Qwen3OmniCaptioner extends Qwen3 {

	/** The classpath resource of the audio encoder's PDSL model. */
	static final String ENCODER_RESOURCE = "/pdsl/qwen3_omni_audio.pdsl";

	/** The name of the audio encoder's model in {@link #ENCODER_RESOURCE}. */
	static final String ENCODER_MODEL = "qwen3_omni_audio";

	/** The chat template's text that opens the user message. */
	private static final String PROMPT_START = "<|im_start|>user\n";

	/** The chat template's marker before a clip's placeholders. */
	private static final String AUDIO_START = "<|audio_start|>";

	/** The text of one audio placeholder. */
	private static final String AUDIO_PLACEHOLDER = "<|audio_pad|>";

	/** The chat template's marker after a clip's placeholders. */
	private static final String AUDIO_END = "<|audio_end|>";

	/** The chat template's marker that ends a message, and so the answer. */
	private static final String MESSAGE_END = "<|im_end|>";

	/** The chat template's text that ends the user message and opens the answer. */
	private static final String PROMPT_END = MESSAGE_END + "\n<|im_start|>assistant\n";

	/** The checkpoint, which this captioner releases. */
	private final StateDictionary checkpoint;

	/** The weights of the audio encoder, the checkpoint's {@code thinker.audio_tower}. */
	private final StateDictionary tower;

	/** Sizes of the audio encoder and of its features. */
	private final Qwen3OmniAudioConfig audio;

	/** The most samples of a clip the decoder's caches were sized for, with a caption of the given length. */
	private final int maxSamples;

	/** The parsed audio encoder model. */
	private final PdslNode.Program encoderProgram;

	/** Token id of an audio placeholder. */
	private final int audioToken;

	/** Token id that ends an answer: the checkpoint tokenizer's id of {@link #MESSAGE_END}. */
	private final int endToken;

	/** The most tokens an answer may have, which the caches were sized for with the longest clip. */
	private final int maxTokens;

	/** The encodings of the clips of the prompt being answered, each {@code [positions, dim]}, in order. */
	private final List<PackedCollection> encodings;

	/** Index in {@link #encodings} of the clip the next placeholder is fed a row of. */
	private int encoding;

	/** Index of the row of the current clip's encoding the next placeholder is fed. */
	private int encodingRow;

	/**
	 * Loads a captioner from a checkpoint directory and compiles its decoder, with caches large
	 * enough to describe a clip of up to {@code seconds} seconds in up to {@code tokens} tokens.
	 *
	 * @param directory the checkpoint directory: {@code config.json}, the safetensors shards and
	 *                  the tokenizer's files
	 * @param seconds   the longest clip to be described, in seconds: positive and finite, long
	 *                  enough for the {@link Qwen3OmniAudioConfig#features features}, and no more
	 *                  than a clip of {@link Integer#MAX_VALUE} samples
	 * @param tokens    the most tokens a caption may have, at least one. The caches hold the
	 *                  prompt for one clip of {@code seconds} and this many more tokens, so a
	 *                  question, or the markers of a second clip, take positions from the answer
	 * @return the captioner
	 * @throws IOException              if a file of the checkpoint cannot be read
	 * @throws IllegalArgumentException if {@code seconds} or {@code tokens} is out of range, or the
	 *                                  prompt for the longest clip and {@code tokens} more exceed
	 *                                  {@link Integer#MAX_VALUE} positions, or the tokenizer does
	 *                                  not encode {@code <|audio_pad|>} and {@code <|im_end|>} as
	 *                                  one token each, or its {@code <|audio_pad|>} id is not the
	 *                                  configuration's {@code audio_token_id}; each is refused
	 *                                  before the decoder is built, and the token checks and a
	 *                                  non-positive or non-finite duration before any weight is
	 *                                  read
	 */
	public static Qwen3OmniCaptioner load(String directory, double seconds, int tokens) throws IOException {
		if (!(seconds > 0) || !Double.isFinite(seconds) || tokens <= 0) {
			throw new IllegalArgumentException("A captioner needs a positive finite duration and caption length, not "
					+ seconds + " seconds and " + tokens + " tokens");
		}

		JsonNode thinker = CheckpointJson.object(
				CheckpointJson.read(Paths.get(directory, "config.json")), "thinker_config");
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.fromCheckpoint(directory);
		int audioToken = tokenizer.singleToken(AUDIO_PLACEHOLDER);
		int configuredAudioToken = CheckpointJson.integer(thinker, "audio_token_id");
		if (audioToken != configuredAudioToken) {
			throw new IllegalArgumentException("The tokenizer encodes " + AUDIO_PLACEHOLDER + " as " + audioToken
					+ " but the configuration's audio_token_id is " + configuredAudioToken);
		}

		int endToken = tokenizer.singleToken(MESSAGE_END);
		PdslNode.Program encoderProgram = new PdslLoader().parseResource(ENCODER_RESOURCE);
		StateDictionary checkpoint = new StateDictionary(directory);
		try {
			Qwen3OmniAudioConfig audio = Qwen3OmniAudioConfig.fromCheckpoint(
					checkpoint.group("thinker.audio_tower"), CheckpointJson.object(thinker, "audio_config"));
			double samples = Math.ceil(seconds * audio.sampleRate);
			if (samples > Integer.MAX_VALUE) {
				throw new IllegalArgumentException("A clip of " + seconds + " seconds has more than "
						+ Integer.MAX_VALUE + " samples at " + audio.sampleRate + " Hz");
			}

			int maxSamples = (int) samples;
			audio.features(Input.value(new TraversalPolicy(maxSamples), 0));
			int rows = audio.positions(audio.frames(maxSamples));
			int promptLength = tokenizer.encode(promptText(null, rows), false, false).length;
			if (tokens > Integer.MAX_VALUE - promptLength) {
				throw new IllegalArgumentException("A prompt of " + promptLength + " tokens and a caption of "
						+ tokens + " exceed " + Integer.MAX_VALUE + " positions");
			}

			int seqLen = promptLength + tokens;
			Qwen3MoeConfig decoder = Qwen3MoeConfig.fromCheckpoint(checkpoint.group("thinker"),
					CheckpointJson.object(thinker, "text_config"), seqLen);
			decoder.stackExperts(checkpoint, "thinker.");
			return new Qwen3OmniCaptioner(checkpoint, audio, decoder, tokenizer, encoderProgram,
					maxSamples, tokens, audioToken, endToken);
		} catch (RuntimeException | Error e) {
			Destroyable.releaseOnFailure(e, checkpoint::destroy);
			throw e;
		}
	}

	/**
	 * Creates a captioner over a loaded checkpoint and compiles its decoder. The token ids and the
	 * encoder's program are resolved by {@link #load} before anything is compiled, so a checkpoint
	 * that lacks them, or an encoder resource that cannot be parsed, is refused without a decoder
	 * left to release.
	 *
	 * @param checkpoint     the checkpoint, released with this captioner
	 * @param audio          the audio encoder's configuration
	 * @param decoder        the decoder's configuration, whose experts are laid out in the checkpoint
	 * @param tokenizer      the checkpoint's tokenizer
	 * @param encoderProgram the parsed audio encoder model
	 * @param maxSamples     the most samples of a clip the caches are sized for
	 * @param maxTokens      the most tokens an answer may have
	 * @param audioToken     the token id of an audio placeholder
	 * @param endToken       the token id that ends an answer
	 */
	private Qwen3OmniCaptioner(StateDictionary checkpoint, Qwen3OmniAudioConfig audio, Qwen3MoeConfig decoder,
							   Qwen3Tokenizer tokenizer, PdslNode.Program encoderProgram,
							   int maxSamples, int maxTokens, int audioToken, int endToken) {
		super(decoder, checkpoint.group("thinker"), tokenizer);
		this.checkpoint = checkpoint;
		this.tower = checkpoint.group("thinker.audio_tower");
		this.audio = audio;
		this.maxSamples = maxSamples;
		this.maxTokens = maxTokens;
		this.encodings = new ArrayList<>();
		this.encoderProgram = encoderProgram;
		this.audioToken = audioToken;
		this.endToken = endToken;
	}

	/**
	 * Returns the sizes of the audio encoder and of its features, among them the
	 * {@link Qwen3OmniAudioConfig#sampleRate sample rate} a clip must have.
	 *
	 * @return the audio configuration
	 */
	public Qwen3OmniAudioConfig getAudioConfig() {
		return audio;
	}

	/**
	 * Returns the prompt for a clip whose encoding has {@code rows} rows: the chat template for a
	 * user message holding the clip and no text, with one audio placeholder per row.
	 *
	 * @param rows the number of rows of the clip's encoding
	 * @return the prompt's token ids
	 */
	public int[] prompt(int rows) {
		return prompt(null, rows);
	}

	/**
	 * Returns the prompt for a user message holding clips whose encodings have the given numbers
	 * of rows, in order, followed by a question: the chat template for that message, with one
	 * audio placeholder per row.
	 *
	 * @param question the question's text, or null or empty for a message of clips alone
	 * @param rows     the number of rows of each clip's encoding, at least one clip
	 * @return the prompt's token ids
	 * @throws IllegalArgumentException if there is no clip
	 */
	public int[] prompt(String question, int... rows) {
		return getTokenizer().encode(promptText(question, rows), false, false);
	}

	/**
	 * Returns the most samples of a clip the decoder's caches were sized for when this captioner
	 * was {@link #load loaded}; a longer clip may not fit with a caption of the full length.
	 *
	 * @return the number of samples, at the audio configuration's sample rate
	 */
	public int getMaxSamples() {
		return maxSamples;
	}

	/**
	 * Returns the most tokens an answer may have, as given when this captioner was
	 * {@link #load loaded}.
	 *
	 * @return the number of tokens
	 */
	public int getMaxTokens() {
		return maxTokens;
	}

	/**
	 * Returns the text of the prompt for a user message holding clips and a question.
	 *
	 * @param question the question's text, or null or empty for none
	 * @param rows     the number of rows of each clip's encoding, at least one clip
	 * @return the chat template's text, with one audio placeholder per row of each clip
	 * @throws IllegalArgumentException if there is no clip
	 */
	static String promptText(String question, int... rows) {
		if (rows.length == 0) {
			throw new IllegalArgumentException("A prompt needs at least one clip");
		}

		StringBuilder text = new StringBuilder(PROMPT_START);
		for (int clip : rows) {
			text.append(AUDIO_START).append(AUDIO_PLACEHOLDER.repeat(clip)).append(AUDIO_END);
		}

		if (question != null) text.append(question);
		return text.append(PROMPT_END).toString();
	}

	/**
	 * Answers a question about clips, or describes them when there is no question. Each clip's
	 * features are compiled before anything else, so a clip they reject as too short is refused
	 * with their reason; then the prompt is checked to {@link #requireFits fit} with
	 * {@code limit} more tokens before any clip is encoded. The features and encoders compiled for
	 * the clips, and the collections they write into, are released before this returns, so a
	 * long-lived captioner holds no memory for prompts it has finished.
	 *
	 * @param waveforms the clips, in the order the message holds them: mono samples at the audio
	 *                  configuration's {@link Qwen3OmniAudioConfig#sampleRate sample rate}, each
	 *                  long enough for its {@link Qwen3OmniAudioConfig#features features}
	 * @param question  the question's text, placed after the clips, or null for none
	 * @param limit     the most tokens the answer may have
	 * @return the answer's token ids, ending with the end of the answer unless the limit was
	 *         reached first
	 * @throws IllegalArgumentException if there is no clip, the features reject a clip as too
	 *                                  short, or the prompt and {@code limit} do not fit
	 */
	public int[] describeTokens(List<PackedCollection> waveforms, String question, int limit) {
		if (waveforms.isEmpty()) {
			throw new IllegalArgumentException("A prompt needs at least one clip");
		}

		List<CompiledModel> features = new ArrayList<>();
		List<CompiledModel> encoders = new ArrayList<>();
		List<PackedCollection> inputs = new ArrayList<>();
		try {
			int[] rows = new int[waveforms.size()];
			for (int i = 0; i < rows.length; i++) {
				features.add(features(waveforms.get(i).getShape().getTotalSize()));
				rows[i] = rows(waveforms.get(i));
			}

			int[] prompt = prompt(question, rows);
			requireFits(prompt.length, limit);

			for (int i = 0; i < rows.length; i++) {
				int samples = waveforms.get(i).getShape().getTotalSize();
				CompiledModel encoder = encoder(audio.frames(samples));
				encoders.add(encoder);
				PackedCollection input = features.get(i).forward(waveforms.get(i).reshape(shape(samples)));
				inputs.add(input);
				encodings.add(encoder.forward(input));
			}

			return generate(prompt, limit, endToken);
		} finally {
			Destroyable.destroy(encodings);
			encodings.clear();
			encoding = 0;
			encodingRow = 0;
			Destroyable.destroy(inputs);
			Destroyable.destroy(encoders);
			Destroyable.destroy(features);
		}
	}

	/**
	 * Returns the number of rows the audio encoder produces for a clip, and so the number of
	 * placeholders the prompt holds for it.
	 *
	 * @param waveform the clip, mono at the audio configuration's sample rate
	 * @return the number of rows of the clip's encoding
	 */
	public int rows(PackedCollection waveform) {
		return audio.positions(audio.frames(waveform.getShape().getTotalSize()));
	}

	/**
	 * Answers a question about a clip, as {@link #describeTokens(List, String, int)} does, and
	 * decodes the answer.
	 *
	 * @param waveform the clip, mono at the audio configuration's sample rate
	 * @param question the question's text, or null to describe the clip
	 * @param limit    the most tokens the answer may have
	 * @return the answer
	 */
	public String describe(PackedCollection waveform, String question, int limit) {
		return describe(List.of(waveform), question, limit);
	}

	/**
	 * Answers a question about a clip with as many tokens as fit after the prompt, at most
	 * {@link #getMaxTokens()}.
	 *
	 * @param waveform the clip, mono at the audio configuration's sample rate
	 * @param question the question's text, or null to describe the clip
	 * @return the answer
	 */
	public String describe(PackedCollection waveform, String question) {
		return describe(List.of(waveform), question);
	}

	/**
	 * Answers a question about two clips, held in this order by one user message, with as many
	 * tokens as fit after the prompt, at most {@link #getMaxTokens()}.
	 *
	 * @param first    the first clip, mono at the audio configuration's sample rate
	 * @param second   the second clip
	 * @param question the question's text, or null to describe the clips
	 * @return the answer
	 */
	public String describe(PackedCollection first, PackedCollection second, String question) {
		return describe(List.of(first, second), question);
	}

	/**
	 * Answers a question about clips with as many tokens as fit after the prompt, at most
	 * {@link #getMaxTokens()}. The caches were sized for one clip of the longest duration and
	 * {@link #getMaxTokens()} more tokens, so a question, or the markers of a second clip, leave
	 * fewer positions for the answer.
	 *
	 * @param waveforms the clips, in order
	 * @param question  the question's text, or null to describe the clips
	 * @return the answer
	 * @throws IllegalArgumentException if the prompt leaves no position for an answer
	 */
	public String describe(List<PackedCollection> waveforms, String question) {
		int[] prompt = prompt(question, waveforms.stream().mapToInt(this::rows).toArray());
		int remaining = getConfig().seqLen - prompt.length;
		return describe(waveforms, question, Math.max(1, Math.min(maxTokens, remaining)));
	}

	/**
	 * Answers a question about clips, as {@link #describeTokens(List, String, int)} does, and
	 * decodes the answer.
	 *
	 * @param waveforms the clips, in order
	 * @param question  the question's text, or null to describe the clips
	 * @param limit     the most tokens the answer may have
	 * @return the answer
	 */
	public String describe(List<PackedCollection> waveforms, String question, int limit) {
		return getTokenizer().decode(describeTokens(waveforms, question, limit)).trim();
	}

	/**
	 * Describes a clip in prose: {@link #describeTokens(List, String, int)} for a message holding
	 * the clip and no text.
	 *
	 * @param waveform the clip: mono samples at the audio configuration's
	 *                 {@link Qwen3OmniAudioConfig#sampleRate sample rate}, long enough for its
	 *                 {@link Qwen3OmniAudioConfig#features features}
	 * @param limit    the most tokens the caption may have
	 * @return the caption's token ids, ending with the end of the answer unless the limit was
	 *         reached first
	 * @throws IllegalArgumentException if the features reject the clip as too short, or
	 *                                  {@link #requireFits refuse} its prompt and {@code limit};
	 *                                  the features are checked first, and either is refused
	 *                                  before the clip is encoded
	 */
	public int[] captionTokens(PackedCollection waveform, int limit) {
		return describeTokens(List.of(waveform), null, limit);
	}

	/**
	 * Describes a clip in prose, as {@link #captionTokens(PackedCollection, int)} does, and
	 * decodes the description.
	 *
	 * @param waveform the clip, mono at the audio configuration's sample rate
	 * @param limit    the most tokens the caption may have
	 * @return the caption
	 */
	public String caption(PackedCollection waveform, int limit) {
		return describe(waveform, null, limit);
	}

	/**
	 * Returns the {@link Qwen3OmniAudioConfig#features Whisper features} compiled for a clip of
	 * the given length. The features are built for the length before anything else, so a clip
	 * they reject as too short is refused by them, with their reason.
	 *
	 * @param samples the clip's number of samples
	 * @return the compiled features, from the waveform {@code [samples]} to the encoder's padded
	 *         input
	 * @throws IllegalArgumentException if the features reject a clip of this length
	 */
	private CompiledModel features(int samples) {
		TraversalPolicy input = shape(samples);
		TraversalPolicy output = shape(audio.features(Input.value(input, 0)));
		Model features = new Model(input);
		features.add(layer("whisperFeatures", input, output, audio::features));
		return features.compile(false);
	}

	/**
	 * Returns the audio encoder compiled for a clip of the given length.
	 *
	 * @param frames the clip's number of feature frames
	 * @return the compiled encoder, from the padded features to {@code [positions, dim]}
	 */
	private CompiledModel encoder(int frames) {
		Map<String, Object> args = new HashMap<>();
		args.put("settings", audio.toPdslSettings(frames));
		args.put("key_mask", audio.keyMask(frames));
		return new PdslLoader().buildModel(encoderProgram, ENCODER_MODEL,
				audio.inputShape(frames), tower, args).compile(false);
	}

	/**
	 * Returns the token's embedding, except for an audio placeholder of the prompt being fed,
	 * which is fed the next row of the clips' encodings: the rows of the first clip, then those
	 * of the next.
	 *
	 * @param token the token fed at the current position
	 * @return the {@code [1, dim]} input
	 */
	@Override
	protected PackedCollection embedding(int token) {
		if (token != audioToken || encoding >= encodings.size()) {
			return super.embedding(token);
		}

		int dim = getConfig().dim;
		PackedCollection clip = encodings.get(encoding);
		PackedCollection row = clip.range(shape(1, dim), dim * encodingRow++);
		if (encodingRow * dim >= clip.getShape().getTotalSize()) {
			encoding++;
			encodingRow = 0;
		}

		return row;
	}

	/**
	 * Releases the compiled decoder and the checkpoint.
	 */
	@Override
	public void destroy() {
		Destroyable.releaseAll(List.<Runnable>of(super::destroy, checkpoint::destroy));
	}
}
