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
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.hardware.Input;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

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

	/** The configuration file every checkpoint directory has, the first of its {@link #checkpointFiles}. */
	public static final String CHECKPOINT_CONFIG = "config.json";

	/** The name of the audio encoder's model in {@link #ENCODER_RESOURCE}. */
	static final String ENCODER_MODEL = "qwen3_omni_audio";

	/** The most bytes of a checkpoint file hashed between two looks at the cancellation. */
	private static final int HASH_BLOCK = 1 << 20;

	/** The checkpoint's group holding the decoder's weights, and the audio encoder's under its own group. */
	private static final String DECODER_GROUP = "thinker";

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

	/** The configuration of the decoder, the checkpoint's mixture-of-experts thinker. */
	private final Qwen3MoeConfig decoder;

	/** The checkpoint's directory, whose contents identify it, or null for a checkpoint held in memory. */
	private final Path directory;

	/** The checkpoint's identity, given at loading or computed from {@link #directory} on first request. */
	private String checkpointHash;

	/**
	 * The {@link #checkpointFingerprint fingerprint} of the files of {@link #directory} taken before
	 * they were read, or null for a checkpoint held in memory.
	 */
	private final String fingerprint;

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
		requireDuration(seconds, tokens);
		// Taken before anything is read, so it can never be that of files put there later
		String fingerprint = checkpointFingerprint(Paths.get(directory));
		JsonNode config = CheckpointJson.read(Paths.get(directory, CHECKPOINT_CONFIG));
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.fromCheckpoint(directory);
		int[] markers = markers(CheckpointJson.object(config, "thinker_config"), tokenizer);
		PdslNode.Program encoderProgram = new PdslLoader().parseResource(ENCODER_RESOURCE);
		StateDictionary checkpoint = new StateDictionary(directory);
		try {
			return create(checkpoint, config, tokenizer, markers, encoderProgram, Paths.get(directory), fingerprint,
					null, seconds, tokens);
		} catch (RuntimeException | Error e) {
			Try.runAfterFailure(e, checkpoint::destroy);
			throw e;
		}
	}

	/**
	 * Creates a captioner over a checkpoint already held in memory, such as one assembled from
	 * synthetic weights, and compiles its decoder, as {@link #load(String, double, int)} does for a
	 * checkpoint directory. On success the captioner owns the checkpoint and releases it; on failure
	 * it is left to the caller.
	 *
	 * @param checkpoint     the checkpoint's weights, under the names of its safetensors shards
	 *                       ({@code thinker.model.layers...}, {@code thinker.audio_tower...})
	 * @param config         the checkpoint's {@code config.json}
	 * @param tokenizer      the checkpoint's tokenizer
	 * @param checkpointHash the identity of the checkpoint, returned by {@link #getCheckpointHash}
	 * @param seconds        the longest clip to be described, in seconds, as for
	 *                       {@link #load(String, double, int)}
	 * @param tokens         the most tokens a caption may have, as for
	 *                       {@link #load(String, double, int)}
	 * @return the captioner
	 * @throws IllegalArgumentException for the reasons {@link #load(String, double, int)} gives
	 */
	public static Qwen3OmniCaptioner load(StateDictionary checkpoint, JsonNode config, Qwen3Tokenizer tokenizer,
										  String checkpointHash, double seconds, int tokens) {
		requireDuration(seconds, tokens);
		int[] markers = markers(CheckpointJson.object(config, "thinker_config"), tokenizer);
		return create(checkpoint, config, tokenizer, markers, new PdslLoader().parseResource(ENCODER_RESOURCE),
				null, null, checkpointHash, seconds, tokens);
	}

	/**
	 * Refuses a duration or caption length a captioner cannot be sized for.
	 *
	 * @param seconds the longest clip, in seconds
	 * @param tokens  the most tokens of a caption
	 * @throws IllegalArgumentException if either is not positive, or the duration is not finite
	 */
	private static void requireDuration(double seconds, int tokens) {
		if (!(seconds > 0) || !Double.isFinite(seconds) || tokens <= 0) {
			throw new IllegalArgumentException("A captioner needs a positive finite duration and caption length, not "
					+ seconds + " seconds and " + tokens + " tokens");
		}
	}

	/**
	 * Resolves the token ids of the audio placeholder and of the end of a message, checking that the
	 * tokenizer encodes each as one token and agrees with the configuration about the placeholder.
	 *
	 * @param thinker   the {@code thinker_config} section of {@code config.json}
	 * @param tokenizer the checkpoint's tokenizer
	 * @return the placeholder's id followed by the end marker's id
	 * @throws IllegalArgumentException if a marker is not one token, or the placeholder's id is not the
	 *                                  configuration's {@code audio_token_id}
	 */
	private static int[] markers(JsonNode thinker, Qwen3Tokenizer tokenizer) {
		int audioToken = tokenizer.singleToken(AUDIO_PLACEHOLDER);
		int configuredAudioToken = CheckpointJson.integer(thinker, "audio_token_id");
		if (audioToken != configuredAudioToken) {
			throw new IllegalArgumentException("The tokenizer encodes " + AUDIO_PLACEHOLDER + " as " + audioToken
					+ " but the configuration's audio_token_id is " + configuredAudioToken);
		}

		return new int[] { audioToken, tokenizer.singleToken(MESSAGE_END) };
	}

	/**
	 * Sizes the caches for the longest clip and the caption length, and creates the captioner.
	 *
	 * @param checkpoint     the checkpoint, released with the captioner
	 * @param config         the checkpoint's {@code config.json}
	 * @param tokenizer      the checkpoint's tokenizer
	 * @param markers        the ids {@link #markers} resolved
	 * @param encoderProgram the parsed audio encoder model
	 * @param directory      the checkpoint's directory, whose contents are hashed on request, or null
	 * @param fingerprint    the fingerprint of the directory's files before they were read, or null
	 * @param checkpointHash the checkpoint's identity, or null to hash {@code directory}
	 * @param seconds        the longest clip, in seconds
	 * @param tokens         the most tokens of a caption
	 * @return the captioner
	 */
	private static Qwen3OmniCaptioner create(StateDictionary checkpoint, JsonNode config, Qwen3Tokenizer tokenizer,
											 int[] markers, PdslNode.Program encoderProgram, Path directory,
											 String fingerprint, String checkpointHash, double seconds, int tokens) {
		JsonNode thinker = CheckpointJson.object(config, "thinker_config");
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

		Qwen3MoeConfig decoder = Qwen3MoeConfig.fromCheckpoint(checkpoint.group(DECODER_GROUP),
				CheckpointJson.object(thinker, "text_config"), promptLength + tokens);
		return new Qwen3OmniCaptioner(checkpoint, audio, decoder, tokenizer, encoderProgram,
				maxSamples, tokens, markers[0], markers[1], directory, fingerprint, checkpointHash);
	}

	/**
	 * Creates a captioner over a loaded checkpoint and compiles its decoder. The token ids and the
	 * encoder's program are resolved by {@link #load} before anything is compiled, so a checkpoint
	 * that lacks them, or an encoder resource that cannot be parsed, is refused without a decoder
	 * left to release.
	 *
	 * @param checkpoint     the checkpoint, released with this captioner
	 * @param audio          the audio encoder's configuration
	 * @param decoder        the decoder's configuration
	 * @param tokenizer      the checkpoint's tokenizer
	 * @param encoderProgram the parsed audio encoder model
	 * @param maxSamples     the most samples of a clip the caches are sized for
	 * @param maxTokens      the most tokens an answer may have
	 * @param audioToken     the token id of an audio placeholder
	 * @param endToken       the token id that ends an answer
	 * @param directory      the checkpoint's directory, or null for a checkpoint held in memory
	 * @param fingerprint    the fingerprint of the directory's files before they were read, or null
	 * @param checkpointHash the checkpoint's identity, or null to hash {@code directory} on request
	 */
	private Qwen3OmniCaptioner(StateDictionary checkpoint, Qwen3OmniAudioConfig audio, Qwen3MoeConfig decoder,
							   Qwen3Tokenizer tokenizer, PdslNode.Program encoderProgram,
							   int maxSamples, int maxTokens, int audioToken, int endToken,
							   Path directory, String fingerprint, String checkpointHash) {
		super(decoder, checkpoint.group(DECODER_GROUP), tokenizer);
		this.checkpoint = checkpoint;
		this.decoder = decoder;
		this.tower = checkpoint.group("thinker.audio_tower");
		this.audio = audio;
		this.maxSamples = maxSamples;
		this.maxTokens = maxTokens;
		this.encodings = new ArrayList<>();
		this.encoderProgram = encoderProgram;
		this.audioToken = audioToken;
		this.endToken = endToken;
		this.directory = directory;
		this.fingerprint = fingerprint;
		this.checkpointHash = checkpointHash;
	}

	/**
	 * Returns the configuration of the decoder, the checkpoint's mixture-of-experts thinker.
	 *
	 * @return the decoder's configuration
	 */
	@Override
	public Qwen3MoeConfig getConfig() {
		return decoder;
	}

	/**
	 * Returns the decoder's weights: the checkpoint's {@code thinker} group, holding
	 * {@code model.embed_tokens.weight}, {@code model.layers}, {@code model.norm.weight} and
	 * {@code lm_head.weight}. They are the checkpoint's own tensors, released with this captioner.
	 *
	 * @return the decoder's weights
	 */
	public StateDictionary getDecoderWeights() {
		return checkpoint.group(DECODER_GROUP);
	}

	/**
	 * Returns a captioner whose decoder reads some weights in place of this captioner's, such as the
	 * projections an {@link InstructionTuning} adapted, merged with their adapters by
	 * {@link Qwen3MoeSequenceModel#mergedProjections()}. Its decoder is built over this captioner's
	 * checkpoint {@link StateDictionary#overlay overlaid} with the replacements, so every other weight,
	 * the audio encoder's among them, is read where this captioner reads it, at no further memory;
	 * only the compiled decoder and its caches are its own. It describes clips of the same length in
	 * answers of the same length, and has the same {@link #getCheckpointHash identity}: that of the
	 * checkpoint the replacements were made for.
	 *
	 * <p>Destroying it releases its compiled decoder and nothing of the checkpoint. This captioner and
	 * {@code replacements} keep owning their tensors and must outlive it; the replacements are read,
	 * never copied or modified.</p>
	 *
	 * @param replacements weights of the decoder under the names {@link #getDecoderWeights()} uses, such
	 *                     as {@code model.layers.47.self_attn.q_proj.weight}
	 * @return the captioner
	 * @throws IllegalArgumentException if a replacement names no weight of the decoder, or has another
	 *                                  shape than the weight it replaces; nothing is compiled then
	 */
	public Qwen3OmniCaptioner overlay(StateDictionary replacements) {
		Map<String, PackedCollection> named = new HashMap<>();
		for (String key : replacements.keySet()) {
			named.put(DECODER_GROUP + "." + key, replacements.require(key));
		}

		StateDictionary view = checkpoint.overlay(new StateDictionary(named));
		return new Qwen3OmniCaptioner(view, audio, decoder, getTokenizer(), encoderProgram, maxSamples, maxTokens,
				audioToken, endToken, directory, fingerprint, checkpointHash);
	}

	/**
	 * Returns the identity of the checkpoint: the hash given when it was loaded from memory, or for a
	 * checkpoint loaded from a directory the hexadecimal SHA-256 of {@code config.json} followed by
	 * every {@code .safetensors} shard in name order. The shards are read in full the first time this
	 * is called, which takes as long as reading the checkpoint once; the result is kept. Only that
	 * reading can be cancelled: once the hash is known it is returned without asking.
	 *
	 * <p>The hash is that of the files this captioner was loaded from as far as their
	 * {@link #checkpointFingerprint fingerprint} can tell: when it tells they have been replaced
	 * since, their identity can no longer be worked out, and the identity of the files that replaced
	 * them is never given instead. The fingerprint reads no contents, so a file rewritten in place to
	 * the same size and then given back its old modification time is not told apart; see
	 * {@link #checkpointFingerprint} for why that is accepted.</p>
	 *
	 * @param cancellation asked before each block of a shard is read whether to stop, and not asked
	 *                     at all when the hash is already known
	 * @return the checkpoint's hash
	 * @throws UncheckedIOException  if a file of the checkpoint cannot be read
	 * @throws CancellationException if the cancellation asked for the reading to stop; nothing is kept
	 *                               of it, and the next call starts again
	 * @throws IllegalStateException if the hash is not known yet and the files are no longer the ones
	 *                               this captioner was loaded from
	 */
	public synchronized String getCheckpointHash(BooleanSupplier cancellation) {
		if (checkpointHash == null) {
			checkpointHash = contentHash(directory, fingerprint, cancellation);
		}

		return checkpointHash;
	}

	/**
	 * Returns the identity of the checkpoint as {@link #getCheckpointHash(BooleanSupplier)} does, but
	 * without a way to stop: the first call for a checkpoint loaded from a directory reads every
	 * shard in full before it returns, and cannot be cancelled.
	 *
	 * @return the checkpoint's hash
	 * @throws UncheckedIOException  if a file of the checkpoint cannot be read
	 * @throws IllegalStateException if the hash is not known yet and the files are no longer the ones
	 *                               this captioner was loaded from
	 */
	public synchronized String getCheckpointHash() {
		return getCheckpointHash(() -> false);
	}

	/**
	 * Returns the fingerprint of the files this captioner was loaded from, taken before they were
	 * read: while {@link #checkpointFingerprint} still returns it for their directory, the directory
	 * holds the checkpoint this captioner answers with, as far as a fingerprint, which reads no
	 * contents, can tell.
	 *
	 * @return the fingerprint, or null for a checkpoint held in memory
	 */
	public String getCheckpointFingerprint() {
		return fingerprint;
	}

	/**
	 * Returns a fingerprint of the files of a checkpoint directory whose contents make its
	 * {@link #getCheckpointHash identity}: the hexadecimal SHA-256 of the name, size and modification
	 * time of each, in the order they are hashed. No file's contents are read, so a program can tell
	 * cheaply whether the checkpoint was replaced.
	 *
	 * <p>Reading no contents is a deliberate trade. The fingerprint exists so that a checkpoint's
	 * {@link #getCheckpointHash identity}, which takes reading every shard in full to work out (tens
	 * of gigabytes for a published checkpoint), is worked out once and can be relied on afterwards
	 * without reading the shards again; a fingerprint that detected every change of content would
	 * have to read them all each time, and so cost what it is there to save. It detects what
	 * replacing a checkpoint does: a shard added, removed, renamed, resized or written again, each
	 * of which changes a name, a size or a modification time. It does not detect a file whose bytes
	 * were rewritten in place to the same size and whose modification time was then set back to the
	 * old one, which only a deliberate change of the time does; a program that must rule that out
	 * compares {@link #getCheckpointHash identities} instead, at the cost of reading the
	 * checkpoint.</p>
	 *
	 * @param directory the checkpoint directory
	 * @return the fingerprint
	 * @throws IOException if the directory cannot be listed, or has no {@value #CHECKPOINT_CONFIG}
	 */
	public static String checkpointFingerprint(Path directory) throws IOException {
		StringBuilder files = new StringBuilder();
		for (Path file : checkpointFiles(directory)) {
			files.append(file.getFileName()).append('\t').append(Files.size(file)).append('\t')
					.append(Files.getLastModifiedTime(file).toMillis()).append('\n');
		}

		return Signature.sha256(files.toString());
	}

	/**
	 * Returns the files of a checkpoint directory whose contents make its
	 * {@link #getCheckpointHash identity}: {@value #CHECKPOINT_CONFIG} followed by every
	 * {@code .safetensors} shard in name order. Nothing is read but the directory's listing.
	 *
	 * @param directory the checkpoint directory
	 * @return the files, in the order their contents are hashed
	 * @throws IOException if the directory cannot be listed
	 */
	static List<Path> checkpointFiles(Path directory) throws IOException {
		try (Stream<Path> files = Files.list(directory)) {
			List<Path> contents = new ArrayList<>(List.of(directory.resolve(CHECKPOINT_CONFIG)));
			contents.addAll(files.filter(file -> file.getFileName().toString().endsWith(".safetensors"))
					.sorted().toList());
			return contents;
		}
	}

	/**
	 * Hashes the {@link #checkpointFiles files} of a checkpoint directory, provided they are the ones
	 * a fingerprint was taken of, before the first is read and still after the last.
	 *
	 * @param directory    the checkpoint directory
	 * @param fingerprint  the {@link #checkpointFingerprint fingerprint} the files must have
	 * @param cancellation asked before each block is read whether to stop; once it asks, nothing
	 *                     more is read
	 * @return the hexadecimal SHA-256 of the files' contents, in that order
	 * @throws UncheckedIOException  if a file cannot be read
	 * @throws CancellationException if the cancellation asked for the reading to stop
	 * @throws IllegalStateException if the files are not, or are no longer, the ones of the fingerprint
	 */
	static String contentHash(Path directory, String fingerprint, BooleanSupplier cancellation) {
		try {
			requireFingerprint(directory, fingerprint);
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			byte[] block = new byte[HASH_BLOCK];
			for (Path file : checkpointFiles(directory)) {
				try (InputStream in = Files.newInputStream(file)) {
					digest(in, digest, block, cancellation);
				}
			}

			requireFingerprint(directory, fingerprint);
			return HexFormat.of().formatHex(digest.digest());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * Adds everything left in a stream to a digest, one block at a time, asking the cancellation
	 * before every read (the one that finds the end among them), so that a cancelled hashing reads
	 * nothing more.
	 *
	 * @param in           the stream, which is not closed
	 * @param digest       the digest to update
	 * @param block        the buffer each read fills
	 * @param cancellation asked before each read whether to stop
	 * @throws IOException           if the stream cannot be read
	 * @throws CancellationException if the cancellation asked for the reading to stop
	 */
	static void digest(InputStream in, MessageDigest digest, byte[] block, BooleanSupplier cancellation)
			throws IOException {
		while (true) {
			if (cancellation.getAsBoolean()) {
				throw new CancellationException("Hashing the checkpoint was cancelled");
			}

			int read = in.read(block);
			if (read < 0) return;
			digest.update(block, 0, read);
		}
	}

	/**
	 * Refuses a checkpoint directory whose files are not the ones a fingerprint was taken of.
	 *
	 * @param directory   the checkpoint directory
	 * @param fingerprint the fingerprint the files must have
	 * @throws IOException           if the directory cannot be listed
	 * @throws IllegalStateException if the files were replaced
	 */
	private static void requireFingerprint(Path directory, String fingerprint) throws IOException {
		if (!checkpointFingerprint(directory).equals(fingerprint)) {
			throw new IllegalStateException("The checkpoint in " + directory + " was replaced since it was loaded");
		}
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
	 * features are built before anything else, so a clip they reject as too short is refused
	 * with their reason; then the prompt is checked to {@link #requireFits fit} with
	 * {@code limit} more tokens before any clip is encoded. The features and encoders built and
	 * compiled for the clips, and the collections they write into, are released before this
	 * returns, so a long-lived captioner holds no memory for prompts it has finished.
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

		List<Model> features = features(waveforms);
		try {
			int[] prompt = prompt(question, rows(waveforms));
			requireFits(prompt.length, limit);
			encodings.addAll(encode(waveforms, features));
			return generate(prompt, limit, endToken);
		} finally {
			Destroyable.destroy(encodings);
			encodings.clear();
			encoding = 0;
			encodingRow = 0;
			Destroyable.destroy(features);
		}
	}

	/**
	 * Encodes clips with the audio encoder: for each, in order, its
	 * {@link Qwen3OmniAudioConfig#features features} and then the encoder, giving the rows that take
	 * the place of the clip's placeholders in a prompt. The features and encoders built for the
	 * clips are released before this returns; the encodings are new collections the caller owns.
	 *
	 * @param waveforms the clips: mono samples at the audio configuration's
	 *                  {@link Qwen3OmniAudioConfig#sampleRate sample rate}, each long enough for its
	 *                  features
	 * @return each clip's encoding, {@code [rows, dim]}, in order
	 * @throws IllegalArgumentException if the features reject a clip as too short
	 */
	public List<PackedCollection> encode(List<PackedCollection> waveforms) {
		List<Model> features = features(waveforms);
		try {
			return encode(waveforms, features);
		} finally {
			Destroyable.destroy(features);
		}
	}

	/**
	 * Builds the features of every clip, so that a clip they reject as too short is refused
	 * before anything is encoded. What was built is released if a later clip is refused.
	 *
	 * @param waveforms the clips
	 * @return the features of each clip, in order, owned by the caller
	 * @throws IllegalArgumentException if the features reject a clip
	 */
	private List<Model> features(List<PackedCollection> waveforms) {
		List<Model> features = new ArrayList<>();
		Try.initialize(waveforms.size(),
				i -> features(waveforms.get(i).getShape().getTotalSize()), features::addAll);
		return features;
	}

	/**
	 * Runs each clip through its features and an encoder built for its length, and copies the
	 * encoder's output into a new collection; each encoder and everything compiled for a clip are
	 * released as soon as it is encoded.
	 *
	 * @param waveforms the clips
	 * @param features  the features of each clip, in order, which stay the caller's
	 * @return the clips' encodings, owned by the caller
	 */
	private List<PackedCollection> encode(List<PackedCollection> waveforms, List<Model> features) {
		List<PackedCollection> encoded = new ArrayList<>();
		Try.initialize(waveforms.size(),
				i -> encode(waveforms.get(i), features.get(i)), encoded::addAll);
		return encoded;
	}

	/**
	 * Compiles one clip's features and an encoder built for its length, runs the clip through both,
	 * and copies the encoder's output into a new collection. The encoder, whose layers hold buffers
	 * of their own but borrow the audio tower's weights, and both compiled models, which own their
	 * outputs, are released before this returns.
	 *
	 * @param waveform the clip
	 * @param features the clip's features, which stay the caller's
	 * @return the clip's encoding, owned by the caller
	 */
	private PackedCollection encode(PackedCollection waveform, Model features) {
		int samples = waveform.getShape().getTotalSize();
		try (CompiledModel compiledFeatures = features.compile(false);
			 Model encoder = encoder(audio.frames(samples));
			 CompiledModel compiledEncoder = encoder.compile(false)) {
			PackedCollection input = compiledFeatures.forward(waveform.reshape(shape(samples)));
			PackedCollection output = compiledEncoder.forward(input);
			return Try.initialize(new PackedCollection(output.getShape()),
					copy -> copy.setFrom(0, output));
		}
	}

	/**
	 * Returns the number of rows the audio encoder produces for each clip.
	 *
	 * @param waveforms the clips
	 * @return the number of rows of each clip's encoding, in order
	 */
	public int[] rows(List<PackedCollection> waveforms) {
		return waveforms.stream().mapToInt(this::rows).toArray();
	}

	/**
	 * Returns the tokens of one exchange as a training example lays it out: the {@link #prompt prompt}
	 * for clips with the given numbers of rows and a question, then the answer's tokens and the end of
	 * the message, which is what the decoder would generate in answering. The prompt is tokenized as
	 * it is at inference, so the first {@code prompt(question, rows).length} tokens are the prompt.
	 *
	 * @param question the question's text, or null for none
	 * @param answer   the answer's text
	 * @param rows     the number of rows of each clip's encoding, at least one clip
	 * @return the exchange's token ids
	 * @throws IllegalArgumentException if there is no clip
	 */
	public int[] exchange(String question, String answer, int... rows) {
		return IntStream.concat(IntStream.concat(IntStream.of(prompt(question, rows)),
						IntStream.of(getTokenizer().encode(answer, false, false))), IntStream.of(endToken))
				.toArray();
	}

	/**
	 * Returns the decoder's input for a sequence of tokens, as the decoder is fed it at generation:
	 * each token's row of {@code model.embed_tokens.weight}, except that the audio placeholders take
	 * the rows of the clips' encodings, the first clip's rows in its placeholders and so on. As at
	 * generation, a token selects its row by offset and the row is copied on the device, so no token
	 * value is written from the host; positions after the tokens hold the embedding of token 0, which
	 * a causal decoder never lets an earlier position see.
	 *
	 * @param tokens    the token ids, at most {@code length}
	 * @param encodings the clips' encodings, {@code [rows, dim]} each, as many rows in all as there are
	 *                  placeholders among the tokens
	 * @param length    the number of positions of the sequence
	 * @return a new {@code [1, length, dim]} collection, owned by the caller
	 * @throws IllegalArgumentException if there are more tokens than positions, a token is not in the
	 *                                  vocabulary, or the placeholders and the encodings' rows differ in
	 *                                  number
	 */
	public PackedCollection embed(int[] tokens, List<PackedCollection> encodings, int length) {
		int dim = decoder.dim;
		if (tokens.length > length) {
			throw new IllegalArgumentException(tokens.length + " tokens do not fit in " + length + " positions");
		}

		int rows = encodings.stream().mapToInt(e -> e.getShape().getTotalSize() / dim).sum();
		long placeholders = IntStream.of(tokens).filter(token -> token == audioToken).count();
		if (placeholders != rows) {
			throw new IllegalArgumentException(placeholders + " audio placeholders cannot take the "
					+ rows + " rows of the encodings");
		} else if (IntStream.of(tokens).anyMatch(token -> token < 0 || token >= decoder.vocabSize)) {
			throw new IllegalArgumentException("A token is outside the vocabulary of " + decoder.vocabSize);
		}

		int[] starts = new int[encodings.size()];
		int position = 0;
		for (int clip = 0; clip < starts.length; clip++) {
			int clipRows = encodings.get(clip).getShape().getTotalSize() / dim;
			while (tokens[position] != audioToken) position++;
			int start = position;
			if (IntStream.range(start, start + clipRows).anyMatch(p -> tokens[p] != audioToken)) {
				throw new IllegalArgumentException("The " + clipRows + " placeholders of clip " + clip
						+ " are not consecutive from position " + start);
			}

			starts[clip] = start;
			position = start + clipRows;
		}

		PackedCollection table = getDecoderWeights().require("model.embed_tokens.weight");
		PackedCollection embedded = new PackedCollection(shape(1, length, dim));
		for (int p = 0; p < length; p++) {
			embedded.setFrom(dim * p, table, dim * (p < tokens.length ? tokens[p] : 0), dim);
		}

		for (int clip = 0; clip < encodings.size(); clip++) {
			PackedCollection encoding = encodings.get(clip);
			embedded.setFrom(dim * starts[clip], encoding, 0, encoding.getShape().getTotalSize());
		}

		return embedded;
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
		int[] prompt = prompt(question, rows(waveforms));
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
	 * Returns the {@link Qwen3OmniAudioConfig#features Whisper features} built for a clip of
	 * the given length. The features are built for the length before anything else, so a clip
	 * they reject as too short is refused by them, with their reason.
	 *
	 * @param samples the clip's number of samples
	 * @return the features, from the waveform {@code [samples]} to the encoder's padded input,
	 *         owned by the caller
	 * @throws IllegalArgumentException if the features reject a clip of this length
	 */
	private Model features(int samples) {
		TraversalPolicy input = shape(samples);
		TraversalPolicy output = shape(audio.features(Input.value(input, 0)));
		Model features = new Model(input);
		features.add(layer("whisperFeatures", input, output, audio::features));
		return features;
	}

	/**
	 * Returns the audio encoder built for a clip of the given length. Its layers borrow the audio
	 * tower's weights, so destroying it leaves the checkpoint alive.
	 *
	 * @param frames the clip's number of feature frames
	 * @return the encoder, from the padded features to {@code [positions, dim]}, owned by the
	 *         caller
	 */
	private Model encoder(int frames) {
		Map<String, Object> args = new HashMap<>();
		args.put("settings", audio.toPdslSettings(frames));
		args.put("key_mask", audio.keyMask(frames));
		return new PdslLoader().buildModel(encoderProgram, ENCODER_MODEL,
				audio.inputShape(frames), tower, args);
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
		Try.runAll(List.<Runnable>of(super::destroy, checkpoint::destroy));
	}
}
