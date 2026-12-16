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

import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.almostrealism.util.TestUtils;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/**
 * Captions a clip with the published Qwen3-Omni-30B-A3B-Captioner checkpoint through
 * {@link Qwen3OmniCaptioner} and compares the result with
 * {@code engine/ml/scripts/qwen3_omni_caption_reference.py}, a numpy transcription of the reference
 * processor, audio encoder and text decoder that shares no code with the framework.
 *
 * <p>The clip is the scripts' {@code synthetic_wave} of 48000 samples, three seconds at 16 kHz,
 * which the encoder turns into 39 rows. Greedy decoding must choose the reference's tokens at
 * every one of 32 steps; the closest pair of leading logits the reference meets along the way is
 * 0.034 apart, well beyond the agreement of the two decoders' logits. The expected values were
 * produced by</p>
 *
 * <pre>
 * python3 qwen3_omni_caption_reference.py &lt;checkpoint&gt; --synthetic-wave 48000 --generate 32
 * </pre>
 */
public class Qwen3OmniCaptionerTest extends TestSuiteBase {

	/** Directory the published checkpoint was downloaded to. */
	private static final String CHECKPOINT = "/Users/Shared/models/Qwen3-Omni-30B-A3B-Captioner";

	/** Number of samples of the synthetic clip. */
	private static final int SAMPLES = 48000;

	/** Number of rows the encoder produces for the clip. */
	private static final int ROWS = 39;

	/** The reference's greedy caption of the clip, as token ids. */
	private static final int[] CAPTION = {
			785, 7699, 12327, 12033, 448, 458, 42977, 40980, 315, 264, 17361, 11, 3347, 78312, 14346,
			16232, 11, 7069, 21274, 279, 10362, 5330, 2041, 894, 15016, 3419, 476, 34188, 16800, 13,
			1096, 16232
	};

	/** The chat template's audio placeholder. */
	private static final String AUDIO_PAD = "<|audio_pad|>";

	/**
	 * Entries of a {@code vocab.json} holding each character of {@link #AUDIO_PAD} and
	 * {@code <|im_end|>} with no merges, so a marker that is not an added token encodes one
	 * token per character.
	 */
	private static final String MARKER_PIECES = "\"<\": 0, \"|\": 1, \"a\": 2, \"u\": 3, \"d\": 4,"
			+ " \"i\": 5, \"o\": 6, \"_\": 7, \"p\": 8, \">\": 9, \"m\": 10, \"e\": 11, \"n\": 12";

	/** The reference's decoding of {@link #CAPTION}. */
	private static final String CAPTION_TEXT = "The audio clip begins with an abrupt onset of a loud,"
			+ " low-frequency electronic tone, immediately filling the soundscape without any fade-in"
			+ " or ambient introduction. This tone";

	/**
	 * The tokenizer read from the checkpoint encodes the chat template's prompt for a clip to the
	 * reference's ids, its markers each to their own added token, and decodes the reference's
	 * caption to the reference's text.
	 */
	@Test(timeout = 120000)
	public void tokenizerFollowsReference() throws Exception {
		Assume.assumeTrue("Checkpoint not available at " + CHECKPOINT,
				Files.exists(Paths.get(CHECKPOINT, "vocab.json")));
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.fromCheckpoint(CHECKPOINT);

		int[] expected = new int[ROWS + 10];
		System.arraycopy(new int[] { 151644, 872, 198, 151669 }, 0, expected, 0, 4);
		Arrays.fill(expected, 4, 4 + ROWS, 151675);
		System.arraycopy(new int[] { 151670, 151645, 198, 151644, 77091, 198 }, 0, expected, 4 + ROWS, 6);

		int[] prompt = tokenizer.encode("<|im_start|>user\n<|audio_start|>" + "<|audio_pad|>".repeat(ROWS)
				+ "<|audio_end|><|im_end|>\n<|im_start|>assistant\n", false, false);
		Assert.assertArrayEquals(expected, prompt);
		Assert.assertEquals(CAPTION_TEXT, tokenizer.decode(CAPTION));
		Assert.assertArrayEquals(CAPTION, tokenizer.encode(CAPTION_TEXT, false, false));
	}

	/**
	 * Decoding keeps its pace: over two sequences of 300 tokens with a clip captioned between them,
	 * timed in blocks of 50 steps, no block after the first of its sequence takes more than twice as
	 * long per step as any other. A library is captioned by one long-lived captioner, so a sequence
	 * that decodes several times slower than another makes some captions take many times longer.
	 */
	@Test(timeout = 2400000)
	@TestDepth(3)
	public void decodingKeepsItsPace() throws Exception {
		Assume.assumeTrue("Skipping comparison test in pipeline profile", TestUtils.isComparisonTestEnabled());
		Assume.assumeTrue("Checkpoint not available at " + CHECKPOINT, Files.exists(Paths.get(CHECKPOINT)));

		try (Qwen3OmniCaptioner captioner = Qwen3OmniCaptioner.load(CHECKPOINT, 30.0, 300)) {
			Integer[] prompt = Arrays.stream(captioner.getTokenizer().encode(
							"<|im_start|>user\nDescribe a bass loop.<|im_end|>\n<|im_start|>assistant\n", false, false))
					.boxed().toArray(Integer[]::new);

			List<Double> blocks = new ArrayList<>();
			for (int round = 0; round < 2; round++) {
				if (round > 0) captioner.captionTokens(Qwen3OmniAudioEncoderTest.syntheticWave(SAMPLES), 8);

				long[] start = { System.currentTimeMillis() };
				int[] step = { 0 };
				captioner.getAutoregressiveModel().generate(prompt, 300, token -> {
					if (++step[0] % 50 == 0) {
						long now = System.currentTimeMillis();
						blocks.add((now - start[0]) / 50.0);
						start[0] = now;
					}
					return false;
				});
			}

			log("msPerStep=" + blocks);
			List<Double> steady = new ArrayList<>(blocks);
			steady.remove(blocks.size() / 2);
			steady.remove(0);
			double fastest = steady.stream().mapToDouble(Double::doubleValue).min().orElseThrow();
			double slowest = steady.stream().mapToDouble(Double::doubleValue).max().orElseThrow();
			Assert.assertTrue("steps took from " + fastest + " to " + slowest + " ms", slowest <= 2 * fastest);
		}
	}

	/**
	 * {@link Qwen3OmniCaptioner#load} refuses a duration that is not positive and finite, or a caption length
	 * below one, before it reads the checkpoint: a directory that does not exist is never opened,
	 * so no {@link java.io.IOException} is thrown.
	 */
	@Test(timeout = 60000)
	public void loadRefusesInvalidDurationAndLength() throws Exception {
		String missing = Paths.get(System.getProperty("java.io.tmpdir"),
				"qwen3-omni-missing-" + System.nanoTime()).toString();
		Assert.assertFalse(Files.exists(Paths.get(missing)));
		double[][] refused = { { 0.0, 32 }, { -1.0, 32 }, { Double.NaN, 32 },
				{ Double.NEGATIVE_INFINITY, 32 }, { Double.POSITIVE_INFINITY, 32 }, { 3.0, 0 }, { 3.0, -1 } };
		for (double[] args : refused) {
			try {
				Qwen3OmniCaptioner.load(missing, args[0], (int) args[1]).destroy();
				Assert.fail("A captioner was loaded for " + args[0] + " seconds and " + (int) args[1] + " tokens");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(),
						expected.getMessage().contains(args[0] + " seconds and " + (int) args[1] + " tokens"));
			}
		}
	}

	/**
	 * The captioner stops on the id the checkpoint's tokenizer gives {@code <|im_end|>}, not on a
	 * fixed id: a vocabulary that assigns the marker an unusual id yields that id, and one that
	 * lacks the marker as an added token, so it encodes as several pieces, is refused.
	 */
	@Test(timeout = 60000)
	public void endTokenComesFromTheCheckpointTokenizer() throws IOException {
		String pieces = "\"<\": 0, \"|\": 1, \"i\": 2, \"m\": 3, \"_\": 4, \"e\": 5, \"n\": 6,"
				+ " \"d\": 7, \">\": 8";
		Assert.assertEquals(9, Qwen3OmniCaptioner.singleToken(checkpointTokenizer(pieces,
				"\"9\": {\"content\": \"<|im_end|>\", \"special\": true}"), "<|im_end|>"));

		Qwen3Tokenizer plain = checkpointTokenizer(pieces, "\"9\": {\"content\": \"<|other|>\", \"special\": true}");
		Assert.assertEquals(10, plain.encode("<|im_end|>", false, false).length);
		try {
			Qwen3OmniCaptioner.singleToken(plain, "<|im_end|>");
			Assert.fail("A marker that encodes as several tokens was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("as 10 tokens"));
		}
	}

	/**
	 * {@link Qwen3OmniCaptioner#load} refuses a checkpoint whose tokenizer does not encode
	 * {@code <|im_end|>} as one token before it reads any weight or compiles a decoder: the
	 * directory holds no weights at all, so the refusal can only come from the tokenizer check.
	 * The audio placeholder is a valid added token matching the configuration, so the end
	 * marker is the check that fails.
	 */
	@Test(timeout = 60000)
	public void loadRefusesTokenizerWithoutEndMarkerBeforeReadingWeights() throws IOException {
		assertLoadRefused("\"13\": " + added(AUDIO_PAD) + ", \"14\": " + added("<|other|>"), 13,
				"<|im_end|> as 10 tokens");
	}

	/**
	 * {@link Qwen3OmniCaptioner#load} refuses, before it reads any weight, a checkpoint whose
	 * tokenizer does not encode {@code <|audio_pad|>} as one token, and one whose configured
	 * {@code audio_token_id} is not the tokenizer's id for it: either way the clip's encoding would
	 * never replace the prompt's placeholders.
	 */
	@Test(timeout = 60000)
	public void loadRefusesAudioPlaceholderTheTokenizerDisagreesWith() throws IOException {
		String endAndPad = "\"13\": " + added(AUDIO_PAD) + ", \"14\": " + added("<|im_end|>");
		assertLoadRefused(endAndPad, 151646,
				"encodes " + AUDIO_PAD + " as 13 but the configuration's audio_token_id is 151646");
		assertLoadRefused(endAndPad, 14,
				"encodes " + AUDIO_PAD + " as 13 but the configuration's audio_token_id is 14");
		assertLoadRefused("\"13\": " + added("<|im_end|>"), 13, AUDIO_PAD + " as 13 tokens");
	}

	/**
	 * The encoder resource {@link Qwen3OmniCaptioner#load} parses before it reads any weight, so
	 * that a resource that cannot be parsed never leaves a compiled decoder behind, exists on the
	 * classpath and defines exactly one model with the name the captioner builds.
	 */
	@Test(timeout = 60000)
	public void encoderResourceDefinesTheEncoderModel() {
		PdslNode.Program program = new PdslLoader().parseResource(Qwen3OmniCaptioner.ENCODER_RESOURCE);
		long models = program.getDefinitions().stream()
				.filter(definition -> definition instanceof PdslNode.ModelDef)
				.filter(definition -> Qwen3OmniCaptioner.ENCODER_MODEL.equals(definition.getName()))
				.count();
		Assert.assertEquals(1, models);
	}

	/**
	 * Writes a checkpoint directory holding a config and the tokenizer's files but no weights, and
	 * checks that {@link Qwen3OmniCaptioner#load} refuses it with the given reason.
	 *
	 * @param added      the entries of {@code added_tokens_decoder}, without braces, over a vocabulary
	 *                   of the single characters of the chat template's markers
	 * @param audioToken the configuration's {@code audio_token_id}
	 * @param reason     text the refusal's message must contain
	 * @throws IOException if the directory cannot be written or deleted
	 */
	private static void assertLoadRefused(String added, int audioToken, String reason) throws IOException {
		Path directory = tokenizerDirectory(MARKER_PIECES, added);
		try {
			Files.writeString(directory.resolve("config.json"),
					"{\"thinker_config\": {\"audio_token_id\": " + audioToken + "}}");
			Qwen3OmniCaptioner.load(directory.toString(), 3.0, 32).destroy();
			Assert.fail("A captioner was loaded that should have been refused for: " + reason);
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains(reason));
		} finally {
			deleteDirectory(directory);
		}
	}

	/**
	 * Returns an {@code added_tokens_decoder} entry for a special token.
	 *
	 * @param content the token's text
	 * @return the entry's value
	 */
	private static String added(String content) {
		return "{\"content\": \"" + content + "\", \"special\": true}";
	}

	/**
	 * Reads a tokenizer from a checkpoint directory holding only its tokenizer files.
	 *
	 * @param vocab the entries of {@code vocab.json}, without braces
	 * @param added the entries of {@code added_tokens_decoder}, without braces
	 * @return the tokenizer
	 * @throws IOException if the files cannot be written or read
	 */
	private static Qwen3Tokenizer checkpointTokenizer(String vocab, String added) throws IOException {
		Path directory = tokenizerDirectory(vocab, added);
		try {
			return Qwen3Tokenizer.fromCheckpoint(directory.toString());
		} finally {
			deleteDirectory(directory);
		}
	}

	/**
	 * Writes a temporary checkpoint directory holding only a tokenizer's files.
	 *
	 * @param vocab the entries of {@code vocab.json}, without braces
	 * @param added the entries of {@code added_tokens_decoder}, without braces
	 * @return the directory, which the caller deletes with {@link #deleteDirectory(Path)}
	 * @throws IOException if the files cannot be written
	 */
	private static Path tokenizerDirectory(String vocab, String added) throws IOException {
		Path directory = Files.createTempDirectory("qwen3-omni-tokenizer");
		Files.writeString(directory.resolve("vocab.json"), "{" + vocab + "}");
		Files.writeString(directory.resolve("merges.txt"), "#version: 0.2\n");
		Files.writeString(directory.resolve("tokenizer_config.json"),
				"{\"added_tokens_decoder\": {" + added + "}}");
		return directory;
	}

	/**
	 * Deletes a flat temporary directory and the files in it.
	 *
	 * @param directory the directory
	 * @throws IOException if a file cannot be deleted
	 */
	private static void deleteDirectory(Path directory) throws IOException {
		try (Stream<Path> files = Files.list(directory)) {
			for (Path file : files.toList()) {
				Files.delete(file);
			}
		}

		Files.delete(directory);
	}

	/** The captioner's prompt for the clip and its greedy caption agree with the reference. */
	@Test(timeout = 2400000)
	@TestDepth(3)
	public void captionMatchesReference() throws Exception {
		Assume.assumeTrue("Skipping comparison test in pipeline profile", TestUtils.isComparisonTestEnabled());
		Assume.assumeTrue("Checkpoint not available at " + CHECKPOINT, Files.exists(Paths.get(CHECKPOINT)));

		long start = System.currentTimeMillis();
		try (Qwen3OmniCaptioner captioner = Qwen3OmniCaptioner.load(CHECKPOINT,
				SAMPLES / (double) Qwen3OmniAudioConfig.WHISPER_SAMPLE_RATE, CAPTION.length)) {
			log("loadMillis=" + (System.currentTimeMillis() - start));
			Assert.assertEquals(SAMPLES, captioner.getMaxSamples());
			Assert.assertEquals(ROWS + 10, captioner.prompt(ROWS).length);

			start = System.currentTimeMillis();
			int[] caption = captioner.captionTokens(Qwen3OmniAudioEncoderTest.syntheticWave(SAMPLES),
					CAPTION.length);
			log("captionMillis=" + (System.currentTimeMillis() - start));
			log("caption=" + Arrays.toString(caption));
			log("text=" + captioner.getTokenizer().decode(caption));
			Assert.assertArrayEquals(CAPTION, caption);
		}
	}
}
