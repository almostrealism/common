package org.almostrealism.ml.qwen3;

import com.fasterxml.jackson.databind.JsonNode;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.ml.CheckpointJson;
import org.almostrealism.ml.tokenization.ByteLevelBPETokenizer;
import org.almostrealism.ml.tokenization.RegexPreTokenizer;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

/**
 * Qwen3-specific byte-level BPE tokenizer implementation.
 *
 * <p>This tokenizer extends {@link ByteLevelBPETokenizer} with Qwen3-specific
 * configuration including vocabulary, special tokens, and merge rules. It supports
 * both encoding (text to tokens) and decoding (tokens to text).</p>
 *
 * <h2>Qwen3 Tokenizer Specifications</h2>
 * <table>
 * <caption>Tokenizer Parameters</caption>
 *   <tr><th>Parameter</th><th>Value</th></tr>
 *   <tr><td>Vocabulary Size</td><td>151,669 tokens</td></tr>
 *   <tr><td>BOS Token</td><td>151643 (&lt;|endoftext|&gt;)</td></tr>
 *   <tr><td>EOS Token</td><td>151645 (&lt;|im_end|&gt;)</td></tr>
 *   <tr><td>PAD Token</td><td>151643 (same as BOS)</td></tr>
 *   <tr><td>UNK Token</td><td>128244</td></tr>
 *   <tr><td>Pre-tokenizer</td><td>GPT-2 regex pattern</td></tr>
 * </table>
 *
 * <h2>Binary Format</h2>
 * <p>The tokenizer.bin file format:</p>
 * <pre>
 * int32: vocab_size
 * For each token (vocab_size entries):
 *   float32: score (used for BPE prioritization)
 *   int32: token_length
 *   byte[]: token_bytes (UTF-8 encoded string)
 * </pre>
 *
 * <h2>Merges File</h2>
 * <p>BPE merges are loaded from merges.txt in HuggingFace format (space-separated pairs).
 * The merges file should be in the same directory as tokenizer.bin.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Load from tokenizer.bin
 * Qwen3Tokenizer tokenizer = new Qwen3Tokenizer("/path/to/tokenizer.bin");
 *
 * // Or load the files a Hugging Face checkpoint publishes beside its weights
 * Qwen3Tokenizer published = Qwen3Tokenizer.fromCheckpoint("/path/to/checkpoint");
 *
 * // Encode text with special tokens
 * int[] tokens = tokenizer.encode("Hello, world!", true, false);  // BOS, no EOS
 *
 * // Decode back to text
 * String text = tokenizer.decode(tokens);
 *
 * // Get vocabulary info
 * System.out.println("Vocab size: " + tokenizer.getVocabSize());
 * }</pre>
 *
 * <h2>Special Tokens and the {@link org.almostrealism.ml.Tokenizer} Contract</h2>
 * <p>Through its superclass this tokenizer is a {@link org.almostrealism.ml.Tokenizer}, whose
 * {@code encodeAsLong}/{@code encodeAsInt} views never add special tokens. A caller that wants
 * BOS and EOS uses {@link #encode(String, boolean)} with {@code true} (the behaviour of the
 * one-argument {@code encode(String)} this class formerly declared, which the contract's own
 * {@code encode(String)} now occupies), or {@link #encode(String, boolean, boolean)} to choose
 * each independently.</p>
 *
 * @see ByteLevelBPETokenizer
 * @see Qwen3
 * @author Michael Murray
 */
public class Qwen3Tokenizer extends ByteLevelBPETokenizer implements ConsoleFeatures {
	/** Beginning-of-sequence token ID ({@code <|endoftext|>}). */
	public static final int BOS_TOKEN = 151643;

	/** End-of-sequence token ID ({@code <|im_end|>}). */
	public static final int EOS_TOKEN = 151645;

	/** Padding token ID (same as {@link #BOS_TOKEN}). */
	public static final int PAD_TOKEN = 151643;

	/** Unknown token ID ({@code <unk>}). */
	public static final int UNK_TOKEN = 128244;

	/** BPE merge priority scores read from the tokenizer binary; higher is preferred. */
	private final float[] vocabScores;

	/** Map from space-separated merge pair key to merge priority (lower index = higher priority). */
	private final Map<String, Integer> mergePriorities;

	/**
	 * Load tokenizer from binary file.
	 *
	 * @param tokenizerPath Path to tokenizer.bin file
	 * @throws IOException If file cannot be read
	 */
	public Qwen3Tokenizer(String tokenizerPath) throws IOException {
		super(new RegexPreTokenizer());

		Path path = Paths.get(tokenizerPath);

		try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
			ByteBuffer bb = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size());
			bb.order(ByteOrder.LITTLE_ENDIAN);

			// Read vocab size
			int vocabSize = bb.getInt();
			this.vocab = new String[vocabSize];
			this.vocabScores = new float[vocabSize];
			this.vocabMap = new HashMap<>(vocabSize);

			// Read vocabulary
			for (int i = 0; i < vocabSize; i++) {
				vocabScores[i] = bb.getFloat();
				int len = bb.getInt();
				byte[] bytes = new byte[len];
				bb.get(bytes);
				vocab[i] = new String(bytes, StandardCharsets.UTF_8);
				vocabMap.put(vocab[i], i);
			}

			log("Loaded Qwen3 tokenizer: " + vocabSize + " tokens");
		}

		// Load BPE merges from merges.txt
		this.bpeMerges = new HashMap<>();
		this.mergePriorities = new HashMap<>();

		Path parentDir = path.getParent();
		if (parentDir != null) {
			Path mergesFile = parentDir.resolve("merges.txt");
			if (Files.exists(mergesFile)) {
				loadMergesFromFile(mergesFile);
			}
		}
	}

	/**
	 * Loads the tokenizer a Hugging Face checkpoint publishes beside its weights: the vocabulary
	 * of {@code vocab.json}, the merges of {@code merges.txt}, and the added tokens of
	 * {@code tokenizer_config.json} ({@code added_tokens_decoder}, such as {@code <|im_start|>} and
	 * {@code <|audio_pad|>}). Each added token is matched as a whole wherever its content appears
	 * in text being encoded, so a chat template's markers encode to their own ids.
	 *
	 * @param directory the checkpoint directory
	 * @return the tokenizer
	 * @throws IOException if one of the three files cannot be read
	 * @throws IllegalArgumentException if {@code vocab.json} is not an object of integer ids, or
	 *                                  {@code added_tokens_decoder} is not an object of token objects
	 *                                  keyed by non-negative integer id
	 */
	public static Qwen3Tokenizer fromCheckpoint(String directory) throws IOException {
		Path path = Paths.get(directory);
		JsonNode entries = CheckpointJson.read(path.resolve("vocab.json"));
		JsonNode added = CheckpointJson.object(
				CheckpointJson.read(path.resolve("tokenizer_config.json")), "added_tokens_decoder");

		Map<String, Integer> ids = new HashMap<>();
		entries.properties().forEach(e -> ids.put(e.getKey(), CheckpointJson.integer(entries, e.getKey())));
		added.properties().forEach(e -> ids.put(content(added, e.getKey()), tokenId(e.getKey())));

		String[] vocab = new String[ids.values().stream().mapToInt(Integer::intValue).max().orElse(-1) + 1];
		ids.forEach((token, id) -> vocab[id] = token);
		for (int i = 0; i < vocab.length; i++) {
			if (vocab[i] == null) {
				throw new IOException("Token id " + i + " has no entry in " + directory);
			}
		}

		Qwen3Tokenizer tokenizer = new Qwen3Tokenizer(vocab, new float[vocab.length]);
		for (String key : added.properties().stream().map(Map.Entry::getKey).toList()) {
			int id = tokenId(key);
			(flag(added, key, "normalized") ? tokenizer.normalizedAddedTokens : tokenizer.addedTokens)
					.put(content(added, key), id);
			if (flag(added, key, "special")) tokenizer.specialAddedTokens.add(id);
		}

		tokenizer.loadMergesFromFile(path.resolve("merges.txt"));
		return tokenizer;
	}

	/**
	 * Returns the one id this tokenizer encodes a marker to, such as a chat template's
	 * {@code <|im_end|>}, so a caller relies on the id the checkpoint's own vocabulary assigns
	 * rather than on a fixed one.
	 *
	 * @param marker the marker's text
	 * @return the marker's token id
	 * @throws IllegalArgumentException if this tokenizer does not encode the marker as one token
	 */
	public int singleToken(String marker) {
		int[] ids = encode(marker, false, false);
		if (ids.length != 1) {
			throw new IllegalArgumentException("The tokenizer encodes " + marker + " as " + ids.length
					+ " tokens rather than one");
		}

		return ids[0];
	}

	/**
	 * Reads the id an entry of {@code added_tokens_decoder} is keyed by.
	 *
	 * @param key the entry's key
	 * @return the token id
	 * @throws IllegalArgumentException if the key is not an integer, or is negative
	 */
	private static int tokenId(String key) {
		int id;
		try {
			id = Integer.parseInt(key);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Expected an integer token id in added_tokens_decoder but found "
					+ key, e);
		}

		if (id < 0) {
			throw new IllegalArgumentException("Expected a non-negative token id in added_tokens_decoder but found "
					+ key);
		}

		return id;
	}

	/**
	 * Returns the text of one entry of {@code added_tokens_decoder}.
	 *
	 * @param added the {@code added_tokens_decoder} object
	 * @param id    the entry's key, its token id
	 * @return its {@code content}
	 * @throws IllegalArgumentException if the entry is not an object or its content is not a string
	 */
	private static String content(JsonNode added, String id) {
		return CheckpointJson.text(CheckpointJson.object(added, id), "content");
	}

	/**
	 * Returns whether one entry of {@code added_tokens_decoder} sets a boolean property, such as
	 * {@code normalized} or {@code special}; an absent property is false.
	 *
	 * @param added    the {@code added_tokens_decoder} object
	 * @param id       the entry's key, its token id
	 * @param property the property's name
	 * @return the property's value, or false when it is absent
	 * @throws IllegalArgumentException if the entry is not an object or the property is not a boolean
	 */
	private static boolean flag(JsonNode added, String id, String property) {
		return CheckpointJson.optionalBool(CheckpointJson.object(added, id), property);
	}

	/**
	 * Load BPE merges from merges.txt file (HuggingFace format).
	 *
	 * Format:
	 * #version: 0.2
	 * token1 token2
	 * ...
	 *
	 * Priority is determined by order in file (earlier = higher priority).
	 */
	private void loadMergesFromFile(Path mergesFile) throws IOException {
		int loadedCount = 0;
		int priority = 0;

		try (BufferedReader reader = Files.newBufferedReader(mergesFile, StandardCharsets.UTF_8)) {
			String line;
			while ((line = reader.readLine()) != null) {
				// Skip header and empty lines
				if (line.startsWith("#") || line.trim().isEmpty()) {
					continue;
				}

				// Parse merge: "token1 token2"
				String[] parts = line.split(" ", 2);
				if (parts.length != 2) {
					continue;
				}

				String token1 = parts[0];
				String token2 = parts[1];

				// Verify tokens exist in vocabulary
				if (!vocabMap.containsKey(token1) || !vocabMap.containsKey(token2)) {
					priority++;
					continue;
				}

				// The merged token is token1 + token2 concatenated
				String merged = token1 + token2;

				if (!vocabMap.containsKey(merged)) {
					priority++;
					continue;
				}

				// Add merge rule: "token1 token2" -> "merged"
				String pairKey = token1 + " " + token2;
				bpeMerges.put(pairKey, merged);
				mergePriorities.put(pairKey, priority);

				loadedCount++;
				priority++;
			}
		}

		log("Loaded " + loadedCount + " BPE merges from merges.txt");
	}

	/**
	 * Constructor for testing with explicit vocab.
	 */
	public Qwen3Tokenizer(String[] vocab, float[] vocabScores) {
		super(new RegexPreTokenizer());

		this.vocab = vocab;
		this.vocabScores = vocabScores;
		this.vocabMap = new HashMap<>(vocab.length);

		for (int i = 0; i < vocab.length; i++) {
			vocabMap.put(vocab[i], i);
		}

		this.bpeMerges = new HashMap<>();
		this.mergePriorities = new HashMap<>();
	}

	// Special token methods

	@Override
	protected int getBOSToken() {
		return BOS_TOKEN;
	}

	@Override
	protected int getEOSToken() {
		return EOS_TOKEN;
	}

	@Override
	protected int getPADToken() {
		return PAD_TOKEN;
	}

	@Override
	protected int getUNKToken() {
		return UNK_TOKEN;
	}

	@Override
	protected int getMergePriority(String pair) {
		Integer priority = mergePriorities.get(pair);
		return priority != null ? priority : Integer.MAX_VALUE;
	}

	/**
	 * Returns the BPE merge priority scores read from the tokenizer binary.
	 *
	 * @return Array of vocab scores indexed by token ID
	 */
	public float[] getVocabScores() {
		return vocabScores;
	}

	/**
	 * Encode text to token IDs with control over special tokens.
	 *
	 * @param text Input text
	 * @param addBos Add BOS token at start
	 * @param addEos Add EOS token at end
	 * @return Array of token IDs
	 */
	public int[] encode(String text, boolean addBos, boolean addEos) {
		// Use base class encode, then add/remove special tokens as needed
		boolean addSpecialTokens = addBos || addEos;
		int[] baseTokens = super.encode(text, addSpecialTokens);

		if (addSpecialTokens) {
			// Base class adds both BOS and EOS - adjust if needed
			if (!addBos && baseTokens.length > 0 && baseTokens[0] == BOS_TOKEN) {
				// Remove BOS
				int[] result = new int[baseTokens.length - 1];
				System.arraycopy(baseTokens, 1, result, 0, result.length);
				baseTokens = result;
			}
			if (!addEos && baseTokens.length > 0 && baseTokens[baseTokens.length - 1] == EOS_TOKEN) {
				// Remove EOS
				int[] result = new int[baseTokens.length - 1];
				System.arraycopy(baseTokens, 0, result, 0, result.length);
				baseTokens = result;
			}
		}

		return baseTokens;
	}

	/**
	 * Simple encode method compatible with legacy BPE.encode signature.
	 */
	public static int encode(String text, String[] vocab, float[] vocabScores,
							 int vocabSize, int[] outputTokens) {
		// Create a temporary tokenizer
		Qwen3Tokenizer tokenizer = new Qwen3Tokenizer(vocab, vocabScores);

		// Encode without special tokens (for compatibility)
		int[] tokens = tokenizer.encode(text, false, false);

		// Copy to output array
		int count = Math.min(tokens.length, outputTokens.length);
		System.arraycopy(tokens, 0, outputTokens, 0, count);

		return count;
	}

	/**
	 * Create a simple test tokenizer with ASCII characters.
	 * For testing purposes only.
	 */
	public static Qwen3Tokenizer createTestTokenizer() {
		// Create a simple vocab with ASCII characters and some common subwords
		List<String> vocabList = new ArrayList<>();
		List<Float> scoresList = new ArrayList<>();

		// Add byte-level tokens (256)
		for (int i = 0; i < 256; i++) {
			vocabList.add(String.format("<0x%02X>", i));
			scoresList.add((float) i);
		}

		// Add common words and subwords
		String[] commonTokens = {
			" ", "the", "a", "an", "and", "or", "is", "in", "to", "of",
			"Hello", "World", "!", "?", ".", ",", "\n",
			"Once", "upon", "time", "there", "was"
		};
		for (int i = 0; i < commonTokens.length; i++) {
			vocabList.add(commonTokens[i]);
			scoresList.add(256.0f + i);
		}

		String[] vocab = vocabList.toArray(new String[0]);
		float[] scores = new float[scoresList.size()];
		for (int i = 0; i < scores.length; i++) {
			scores[i] = scoresList.get(i);
		}

		return new Qwen3Tokenizer(vocab, scores);
	}
}
