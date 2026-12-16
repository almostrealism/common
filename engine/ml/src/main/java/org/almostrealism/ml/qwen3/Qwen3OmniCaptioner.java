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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The thinker of a Qwen3-Omni captioner checkpoint (such as Qwen3-Omni-30B-A3B-Captioner): a
 * {@link Qwen3MoeConfig mixture-of-experts} {@link Qwen3} decoder whose prompts carry a clip of
 * audio, which it describes in prose.
 *
 * <p>{@link #caption(PackedCollection, int)} follows the reference processor and thinker for a
 * user message holding one clip and no text:</p>
 * <ol>
 *   <li>the clip's {@link Qwen3OmniAudioConfig#features Whisper features} are encoded by
 *       {@code /pdsl/qwen3_omni_audio.pdsl} over the checkpoint's {@code audio_tower}, giving
 *       {@link Qwen3OmniAudioConfig#positions(int) one row} per encoded position;</li>
 *   <li>the prompt is the checkpoint's chat template for that message, with one
 *       {@code <|audio_pad|>} per row: {@code <|im_start|>user\n<|audio_start|>},
 *       the placeholders, {@code <|audio_end|><|im_end|>\n<|im_start|>assistant\n};</li>
 *   <li>the decoder is fed each placeholder's row of the encoding in place of the placeholder's
 *       {@link #embedding(int) embedding}, in order. Positions are plain token indices, which is
 *       what the multimodal rotary positions reduce to when a prompt holds audio and no image or
 *       video;</li>
 *   <li>the caption is continued until {@code <|im_end|>}, greedily unless a
 *       {@link #setTemperature(double) temperature} is set.</li>
 * </ol>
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

	/** The chat template's text before the clip's placeholders. */
	private static final String PROMPT_START = "<|im_start|>user\n<|audio_start|>";

	/** The text of one audio placeholder. */
	private static final String AUDIO_PLACEHOLDER = "<|audio_pad|>";

	/** The chat template's marker that ends a message, and so the answer. */
	private static final String MESSAGE_END = "<|im_end|>";

	/** The chat template's text after the clip's placeholders, which opens the answer. */
	private static final String PROMPT_END = "<|audio_end|>" + MESSAGE_END + "\n<|im_start|>assistant\n";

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

	/** The encoding of the clip being captioned, {@code [positions, dim]}, or null. */
	private PackedCollection clip;

	/** Number of rows of {@link #clip}. */
	private int clipRows;

	/** Index of the row of {@link #clip} the next placeholder is fed. */
	private int clipRow;

	/**
	 * Loads a captioner from a checkpoint directory and compiles its decoder, with caches large
	 * enough to describe a clip of up to {@code seconds} seconds in up to {@code tokens} tokens.
	 *
	 * @param directory the checkpoint directory: {@code config.json}, the safetensors shards and
	 *                  the tokenizer's files
	 * @param seconds   the longest clip to be described, in seconds: positive and finite, long
	 *                  enough for the {@link Qwen3OmniAudioConfig#features features}, and no more
	 *                  than a clip of {@link Integer#MAX_VALUE} samples
	 * @param tokens    the most tokens a caption may have, at least one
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

		JsonObject thinker = JsonParser.parseString(Files.readString(
						Paths.get(directory, "config.json"), StandardCharsets.UTF_8))
				.getAsJsonObject().getAsJsonObject("thinker_config");
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.fromCheckpoint(directory);
		int audioToken = singleToken(tokenizer, AUDIO_PLACEHOLDER);
		int configuredAudioToken = thinker.get("audio_token_id").getAsInt();
		if (audioToken != configuredAudioToken) {
			throw new IllegalArgumentException("The tokenizer encodes " + AUDIO_PLACEHOLDER + " as " + audioToken
					+ " but the configuration's audio_token_id is " + configuredAudioToken);
		}

		int endToken = singleToken(tokenizer, MESSAGE_END);
		PdslNode.Program encoderProgram = new PdslLoader().parseResource(ENCODER_RESOURCE);
		StateDictionary checkpoint = new StateDictionary(directory);
		try {
			Qwen3OmniAudioConfig audio = Qwen3OmniAudioConfig.fromCheckpoint(
					checkpoint.group("thinker.audio_tower"), thinker.getAsJsonObject("audio_config"));
			double samples = Math.ceil(seconds * audio.sampleRate);
			if (samples > Integer.MAX_VALUE) {
				throw new IllegalArgumentException("A clip of " + seconds + " seconds has more than "
						+ Integer.MAX_VALUE + " samples at " + audio.sampleRate + " Hz");
			}

			int maxSamples = (int) samples;
			audio.features(Input.value(new TraversalPolicy(maxSamples), 0));
			int rows = audio.positions(audio.frames(maxSamples));
			int promptLength = tokenizer.encode(promptText(rows), false, false).length;
			if (tokens > Integer.MAX_VALUE - promptLength) {
				throw new IllegalArgumentException("A prompt of " + promptLength + " tokens and a caption of "
						+ tokens + " exceed " + Integer.MAX_VALUE + " positions");
			}

			int seqLen = promptLength + tokens;
			Qwen3MoeConfig decoder = Qwen3MoeConfig.fromCheckpoint(checkpoint.group("thinker"),
					thinker.getAsJsonObject("text_config"), seqLen);
			decoder.stackExperts(checkpoint, "thinker.");
			checkpoint.moveToKernelMemory("thinker");
			return new Qwen3OmniCaptioner(checkpoint, audio, decoder, tokenizer, encoderProgram,
					maxSamples, audioToken, endToken);
		} catch (RuntimeException e) {
			checkpoint.destroy();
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
	 * @param audioToken     the token id of an audio placeholder
	 * @param endToken       the token id that ends an answer
	 */
	private Qwen3OmniCaptioner(StateDictionary checkpoint, Qwen3OmniAudioConfig audio, Qwen3MoeConfig decoder,
							   Qwen3Tokenizer tokenizer, PdslNode.Program encoderProgram,
							   int maxSamples, int audioToken, int endToken) {
		super(decoder, checkpoint.group("thinker"), tokenizer);
		this.checkpoint = checkpoint;
		this.tower = checkpoint.group("thinker.audio_tower");
		this.audio = audio;
		this.maxSamples = maxSamples;
		this.encoderProgram = encoderProgram;
		this.audioToken = audioToken;
		this.endToken = endToken;
	}

	/**
	 * Returns the one id a tokenizer encodes a marker of the chat template to, so the captioner
	 * stops on the id the checkpoint's own vocabulary assigns rather than on a fixed one.
	 *
	 * @param tokenizer the checkpoint's tokenizer
	 * @param marker    the marker's text, such as {@code <|im_end|>}
	 * @return the marker's token id
	 * @throws IllegalArgumentException if the tokenizer does not encode the marker as one token
	 */
	static int singleToken(Qwen3Tokenizer tokenizer, String marker) {
		int[] ids = tokenizer.encode(marker, false, false);
		if (ids.length != 1) {
			throw new IllegalArgumentException("The tokenizer encodes " + marker + " as " + ids.length
					+ " tokens rather than one");
		}

		return ids[0];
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
	 * user message holding the clip, with one audio placeholder per row.
	 *
	 * @param rows the number of rows of the clip's encoding
	 * @return the prompt's token ids
	 */
	public int[] prompt(int rows) {
		return getTokenizer().encode(promptText(rows), false, false);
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
	 * Returns the text of the prompt for a clip whose encoding has {@code rows} rows.
	 *
	 * @param rows the number of rows of the clip's encoding
	 * @return the chat template's text, with one audio placeholder per row
	 */
	private static String promptText(int rows) {
		return PROMPT_START + AUDIO_PLACEHOLDER.repeat(rows) + PROMPT_END;
	}

	/**
	 * Describes a clip in prose. The features and encoder compiled for the clip, and the
	 * collections they write the clip's features and encoding into, are released before this
	 * returns, so a long-lived captioner holds no memory for clips it has finished.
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
		int samples = waveform.getShape().getTotalSize();
		int frames = audio.frames(samples);
		try (CompiledModel features = features(samples)) {
			int[] prompt = prompt(audio.positions(frames));
			requireFits(prompt.length, limit);

			try (CompiledModel encoder = encoder(frames);
				 PackedCollection input = features.forward(waveform.reshape(shape(samples)))) {
				clip = encoder.forward(input);
				clipRows = audio.positions(frames);
				clipRow = 0;
				return generate(prompt, limit, endToken);
			}
		} finally {
			Destroyable.destroy(clip);
			clip = null;
		}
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
		return getTokenizer().decode(captionTokens(waveform, limit)).trim();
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
	 * which is fed the next row of the clip's encoding.
	 *
	 * @param token the token fed at the current position
	 * @return the {@code [1, dim]} input
	 */
	@Override
	protected PackedCollection embedding(int token) {
		if (token != audioToken || clip == null || clipRow >= clipRows) {
			return super.embedding(token);
		}

		int dim = getConfig().dim;
		return clip.range(shape(1, dim), dim * clipRow++);
	}

	/**
	 * Releases the compiled decoder and the checkpoint.
	 */
	@Override
	public void destroy() {
		Destroyable.releaseAll(List.<Runnable>of(super::destroy, checkpoint::destroy));
	}
}
