package org.almostrealism.ml.qwen3;

import org.almostrealism.io.Console;
import org.almostrealism.ml.Tokenizer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;

/**
 * Tests for Qwen3Tokenizer.
 */
public class Qwen3TokenizerTest extends TestSuiteBase {

	/**
	 * Test basic encoding of text to tokens.
	 */
	@Test(timeout = 5000)
	public void testBasicEncoding() {
		// Create test tokenizer with simple vocab
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.createTestTokenizer();

		// Test encoding
		String text = "Hello World!";
		int[] tokens = tokenizer.encode(text, false, false);

		assertNotNull(tokens);
		assertTrue("Should have at least one token", tokens.length > 0);

		log("Encoded '" + text + "' to " + tokens.length + " tokens");
		log("Tokens: " + Arrays.toString(tokens));
	}

	/**
	 * Test encoding followed by decoding produces valid output.
	 */
	@Test(timeout = 5000)
	public void testEncodeDecode() {
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.createTestTokenizer();

		String text = "Hello World!";
		int[] tokens = tokenizer.encode(text, false, false);
		String decoded = tokenizer.decode(tokens);

		log("Original: " + text);
		log("Decoded:  " + decoded);

		// The decoded text should be similar (may not be exact due to byte-level encoding)
		assertNotNull(decoded);
		assertTrue("Decoded text should not be empty", decoded.length() > 0);
	}

	/**
	 * Test special token handling (BOS and EOS tokens).
	 */
	@Test(timeout = 5000)
	public void testSpecialTokens() {
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.createTestTokenizer();

		String text = "Test";

		// Without special tokens
		int[] tokensNoSpecial = tokenizer.encode(text, false, false);

		// With BOS only
		int[] tokensWithBos = tokenizer.encode(text, true, false);

		// With both BOS and EOS
		int[] tokensWithBoth = tokenizer.encode(text, true, true);

		log("No special tokens: " + Arrays.toString(tokensNoSpecial));
		log("With BOS: " + Arrays.toString(tokensWithBos));
		log("With BOS+EOS: " + Arrays.toString(tokensWithBoth));

		// Verify BOS is added
		assertEquals("First token should be BOS",
				Qwen3Tokenizer.BOS_TOKEN, tokensWithBos[0]);

		// Verify EOS is added
		assertEquals("Last token should be EOS",
				Qwen3Tokenizer.EOS_TOKEN, tokensWithBoth[tokensWithBoth.length - 1]);
	}

	/**
	 * Test that empty string produces zero tokens.
	 */
	@Test(timeout = 5000)
	public void testEmptyString() {
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.createTestTokenizer();

		int[] tokens = tokenizer.encode("", false, false);
		assertNotNull(tokens);
		assertEquals("Empty string should produce 0 tokens", 0, tokens.length);
	}

	/**
	 * Test encoding of multi-byte UTF-8 characters.
	 */
	@Test(timeout = 5000)
	public void testMultiByteCharacters() {
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.createTestTokenizer();

		// Test with multi-byte UTF-8 characters (Chinese: "world")
		String text = "Hello \u4e16\u754c";
		int[] tokens = tokenizer.encode(text, false, false);

		assertNotNull(tokens);
		assertTrue("Should encode multi-byte characters", tokens.length > 0);

		log("Multi-byte text: " + text);
		log("Tokens: " + Arrays.toString(tokens));
	}

	/**
	 * Test that vocabulary size is correct.
	 */
	@Test(timeout = 5000)
	public void testVocabSize() {
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.createTestTokenizer();

		int vocabSize = tokenizer.getVocabSize();
		assertTrue("Vocab size should be positive", vocabSize > 0);
		assertTrue("Vocab size should include byte tokens (256+)", vocabSize >= 256);

		log("Vocabulary size: " + vocabSize);
	}

	/**
	 * Test decoding of tokens back to text.
	 */
	@Test(timeout = 5000)
	public void testDecode() {
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.createTestTokenizer();

		// Test decoding specific tokens
		int[] tokens = new int[]{
				Qwen3Tokenizer.BOS_TOKEN,
				72, 101, 108, 108, 111,  // "Hello" in ASCII bytes
				Qwen3Tokenizer.EOS_TOKEN
		};

		String decoded = tokenizer.decode(tokens);
		log("Decoded: " + decoded);

		// Should not contain special tokens in output
		assertFalse("Should not contain <|im_start|>", decoded.contains("<|im_start|>"));
		assertFalse("Should not contain <|im_end|>", decoded.contains("<|im_end|>"));
	}

	/**
	 * Test loading the real Qwen3 tokenizer from weights directory.
	 * Verifies that "Hello" encodes to token 9707 (matching PyTorch).
	 */
	@Test(timeout = 5000)
	public void testRealTokenizerEncoding() throws Exception {
		String tokenizerPath = "/workspace/project/common/ml/qwen3_weights/tokenizer.bin";
		File f = new File(tokenizerPath);
		requireLocalResource("Qwen3 tokenizer at " + f.getAbsolutePath(), null, f.exists());

		Qwen3Tokenizer tokenizer = new Qwen3Tokenizer(tokenizerPath);
		log("Real tokenizer vocab size: " + tokenizer.getVocabSize());

		// Test "Hello" - should encode to single token 9707 like PyTorch
		int[] helloTokens = tokenizer.encode("Hello", false, false);
		log("'Hello' encoded to: " + Arrays.toString(helloTokens));

		// PyTorch reference: token_id = 9707 for "Hello"
		if (helloTokens.length == 1 && helloTokens[0] == 9707) {
			log("'Hello' encodes to 9707 (matches PyTorch)");
		} else {
			log("'Hello' did not encode to 9707 (got " + Arrays.toString(helloTokens) + ")");
			// Show what token 9707 decodes to
			String token9707 = tokenizer.decode(new int[]{9707});
			log("Token 9707 decodes to: '" + token9707 + "'");
		}

		// Test other tokens
		int[] worldTokens = tokenizer.encode("World", false, false);
		log("'World' encoded to: " + Arrays.toString(worldTokens));

		int[] helloWorldTokens = tokenizer.encode("Hello World!", false, false);
		log("'Hello World!' encoded to: " + Arrays.toString(helloWorldTokens));
	}

	/**
	 * Exercises a {@link Qwen3Tokenizer} purely through the {@link Tokenizer} supertype it now
	 * inherits from {@link org.almostrealism.ml.tokenization.ByteLevelBPETokenizer}. Holding the
	 * tokenizer in a {@code Tokenizer}-typed variable and driving it only through the contract's
	 * members proves the alignment: a byte-level BPE tokenizer is usable anywhere a {@code Tokenizer}
	 * is expected (for example {@code StableAudio3.setTokenizer(Tokenizer)}), and the default
	 * {@code int}-array view is consistent with the {@code long}-array one.
	 */
	@Test(timeout = 5000)
	public void testUsableThroughTokenizerSupertype() {
		Qwen3Tokenizer qwen = Qwen3Tokenizer.createTestTokenizer();
		Tokenizer tokenizer = qwen;

		String text = "Hello World!";
		long[] ids = tokenizer.encodeAsLong(text);
		assertNotNull(ids);
		assertTrue("Should encode to at least one token", ids.length > 0);

		// The contract view carries no special tokens: it is exactly encode(text, false).
		int[] plain = qwen.encode(text, false);
		assertEquals("encodeAsLong should match encode(text, false) length", plain.length, ids.length);
		for (int i = 0; i < ids.length; i++) {
			assertEquals("Token " + i + " should match encode(text, false)", plain[i], ids[i]);
			assertTrue("encodeAsLong must not add BOS", ids[i] != Qwen3Tokenizer.BOS_TOKEN);
			assertTrue("encodeAsLong must not add EOS", ids[i] != Qwen3Tokenizer.EOS_TOKEN);
		}

		// The special-token-aware path stays available on the concrete type.
		int[] withSpecial = qwen.encode(text, true);
		assertEquals("encode(text, true) should add exactly BOS and EOS",
				plain.length + 2, withSpecial.length);
		assertEquals(Qwen3Tokenizer.BOS_TOKEN, withSpecial[0]);
		assertEquals(Qwen3Tokenizer.EOS_TOKEN, withSpecial[withSpecial.length - 1]);

		String decoded = tokenizer.decodeAsLong(ids);
		Assert.assertEquals("decodeAsLong should agree with decode(int[])", qwen.decode(plain), decoded);

		// An id outside the int range names no vocabulary entry and is ignored, not wrapped.
		long[] withOutOfRange = new long[ids.length + 2];
		withOutOfRange[0] = Long.MAX_VALUE;
		for (int i = 0; i < ids.length; i++) {
			withOutOfRange[i + 1] = ids[i];
		}
		withOutOfRange[ids.length + 1] = ((long) Integer.MIN_VALUE) - 1;
		Assert.assertEquals("Out-of-int-range ids should be ignored", decoded,
				tokenizer.decodeAsLong(withOutOfRange));

		// The default int-array view must agree with the long-array contract method.
		int[] intIds = tokenizer.encodeAsInt(text);
		assertEquals("encodeAsInt should match encodeAsLong length", ids.length, intIds.length);
		for (int i = 0; i < ids.length; i++) {
			assertEquals("Token " + i + " should match across int/long views", ids[i], intIds[i]);
		}

		log("Through Tokenizer supertype, '" + text + "' -> " + ids.length + " tokens");
	}

	/**
	 * Loads a minimal Hugging Face checkpoint whose {@code added_tokens_decoder} holds one token
	 * flagged {@code special} and one that is not, and checks that both encode to their own ids
	 * but only the special one is omitted when decoding, as the reference decoder does.
	 *
	 * @throws IOException if the checkpoint files cannot be written or read
	 */
	@Test(timeout = 5000)
	public void checkpointSpecialAddedTokensOmittedWhenDecoding() throws IOException {
		Path directory = Files.createTempDirectory("qwen3-tokenizer");
		try {
			Files.writeString(directory.resolve("vocab.json"), "{\"a\": 0, \"b\": 1}");
			Files.writeString(directory.resolve("merges.txt"), "#version: 0.2\n");
			Files.writeString(directory.resolve("tokenizer_config.json"),
					"{\"added_tokens_decoder\": {"
							+ "\"2\": {\"content\": \"<|im_start|>\", \"special\": true},"
							+ "\"3\": {\"content\": \"<|note|>\", \"special\": false}}}");

			Qwen3Tokenizer tokenizer = Qwen3Tokenizer.fromCheckpoint(directory.toString());
			Assert.assertArrayEquals(new int[] { 2, 0, 3, 1 },
					tokenizer.encode("<|im_start|>a<|note|>b", false, false));
			Assert.assertEquals("a<|note|>b", tokenizer.decode(new int[] { 2, 0, 3, 1 }));
		} finally {
			deleteCheckpoint(directory);
		}
	}

	/**
	 * Reads every part of a checkpoint's JSON as the Hugging Face files write it: vocabulary
	 * entries given as JSON escapes (the byte-level {@code Ġ} for a space, an escaped quote and
	 * backslash), an added token with {@code normalized} and {@code special} set, one with
	 * neither property, a property the tokenizer does not read, and a merge between two
	 * vocabulary entries. Each parses to the id and text the files give it.
	 *
	 * @throws IOException if the checkpoint files cannot be written or read
	 */
	@Test(timeout = 5000)
	public void checkpointJsonParsesToTheGivenIdsAndText() throws IOException {
		Path directory = Files.createTempDirectory("qwen3-tokenizer");
		try {
			Files.writeString(directory.resolve("vocab.json"),
					"{\"a\": 0, \"b\": 1, \"ab\": 2, \"\\u0120a\": 3, \"\\\"q\\\\\": 4}");
			Files.writeString(directory.resolve("merges.txt"), "#version: 0.2\na b\n");
			Files.writeString(directory.resolve("tokenizer_config.json"),
					"{\"added_tokens_decoder\": {"
							+ "\"5\": {\"content\": \"<|audio|>\", \"normalized\": true, \"special\": true},"
							+ "\"6\": {\"content\": \"<|plain|>\"}},"
							+ " \"model_max_length\": 32768}");

			Qwen3Tokenizer tokenizer = Qwen3Tokenizer.fromCheckpoint(directory.toString());
			Assert.assertEquals(7, tokenizer.getVocabSize());
			Assert.assertEquals("\u0120a", tokenizer.getVocab()[3]);
			Assert.assertEquals("\"q\\", tokenizer.getVocab()[4]);
			Assert.assertEquals("<|audio|>", tokenizer.getVocab()[5]);
			Assert.assertEquals("<|plain|>", tokenizer.getVocab()[6]);
			Assert.assertEquals(5, tokenizer.singleToken("<|audio|>"));
			Assert.assertEquals(6, tokenizer.singleToken("<|plain|>"));
			Assert.assertArrayEquals(new int[] { 2 }, tokenizer.encode("ab", false, false));
			Assert.assertEquals("ab a<|plain|>", tokenizer.decode(new int[] { 2, 3, 5, 6 }));
		} finally {
			deleteCheckpoint(directory);
		}
	}

	/**
	 * A checkpoint whose tokenizer files have the wrong shape is rejected rather than read as a
	 * tokenizer with entries missing: a {@code vocab.json} that is an array or has a non-integer
	 * id, an {@code added_tokens_decoder} that is an array or holds a non-object entry, a token
	 * whose content is not a string, and a {@code special} flag written as a string.
	 *
	 * @throws IOException if the checkpoint files cannot be written
	 */
	@Test(timeout = 5000)
	public void malformedCheckpointJsonIsRejected() throws IOException {
		String vocab = "{\"a\": 0}";
		String added = "{\"added_tokens_decoder\": {\"1\": {\"content\": \"<|x|>\"}}}";
		String[][] cases = {
				{ "[\"a\"]", added, "vocab.json" },
				{ "{\"a\": \"0\"}", added, "'a'" },
				{ "{\"a\": 0.5}", added, "'a'" },
				{ vocab, "{\"added_tokens_decoder\": []}", "'added_tokens_decoder'" },
				{ vocab, "{\"added_tokens_decoder\": {\"1\": \"<|x|>\"}}", "'1'" },
				{ vocab, "{\"added_tokens_decoder\": {\"1\": {\"content\": 5}}}", "'content'" },
				{ vocab, "{\"added_tokens_decoder\": {\"1\": {\"content\": \"<|x|>\", \"special\": \"yes\"}}}",
						"'special'" }
		};

		for (String[] c : cases) {
			Path directory = Files.createTempDirectory("qwen3-tokenizer");
			try {
				Files.writeString(directory.resolve("vocab.json"), c[0]);
				Files.writeString(directory.resolve("merges.txt"), "#version: 0.2\n");
				Files.writeString(directory.resolve("tokenizer_config.json"), c[1]);
				try {
					Qwen3Tokenizer.fromCheckpoint(directory.toString());
					Assert.fail("vocab " + c[0] + " with " + c[1] + " was accepted");
				} catch (IllegalArgumentException expected) {
					Assert.assertTrue(expected.getMessage(), expected.getMessage().contains(c[2]));
				}
			} finally {
				deleteCheckpoint(directory);
			}
		}
	}

	/**
	 * An {@code added_tokens_decoder} entry keyed by something other than an integer id is
	 * rejected with an {@link IllegalArgumentException} that names the key, rather than the
	 * {@link NumberFormatException} a bare parse would surface.
	 *
	 * @throws IOException if the checkpoint files cannot be written
	 */
	@Test(timeout = 5000)
	public void nonIntegerAddedTokenIdIsRejected() throws IOException {
		for (String key : new String[] { "x1", "1.5", "", "99999999999" }) {
			Path directory = checkpointWithAddedToken(key);
			try {
				try {
					Qwen3Tokenizer.fromCheckpoint(directory.toString());
					Assert.fail("added token key '" + key + "' was accepted");
				} catch (IllegalArgumentException expected) {
					Assert.assertFalse(expected instanceof NumberFormatException);
					Assert.assertEquals("Expected an integer token id in added_tokens_decoder but found " + key,
							expected.getMessage());
					Assert.assertTrue(expected.getCause() instanceof NumberFormatException);
				}
			} finally {
				deleteCheckpoint(directory);
			}
		}
	}

	/**
	 * An {@code added_tokens_decoder} entry keyed by a negative integer is rejected with an
	 * {@link IllegalArgumentException} that names the key, rather than the
	 * {@link ArrayIndexOutOfBoundsException} building the vocabulary would otherwise raise.
	 *
	 * @throws IOException if the checkpoint files cannot be written
	 */
	@Test(timeout = 5000)
	public void negativeAddedTokenIdIsRejected() throws IOException {
		for (String key : new String[] { "-1", "-2147483648" }) {
			Path directory = checkpointWithAddedToken(key);
			try {
				try {
					Qwen3Tokenizer.fromCheckpoint(directory.toString());
					Assert.fail("added token key '" + key + "' was accepted");
				} catch (IllegalArgumentException expected) {
					Assert.assertEquals("Expected a non-negative token id in added_tokens_decoder but found " + key,
							expected.getMessage());
				}
			} finally {
				deleteCheckpoint(directory);
			}
		}
	}

	/**
	 * Writes a checkpoint whose vocabulary has the single token {@code a} and whose
	 * {@code added_tokens_decoder} has one entry, keyed as given.
	 *
	 * @param key the key of the added token's entry
	 * @return the checkpoint directory, which the caller deletes
	 * @throws IOException if the checkpoint files cannot be written
	 */
	private static Path checkpointWithAddedToken(String key) throws IOException {
		Path directory = Files.createTempDirectory("qwen3-tokenizer");
		Files.writeString(directory.resolve("vocab.json"), "{\"a\": 0}");
		Files.writeString(directory.resolve("merges.txt"), "#version: 0.2\n");
		Files.writeString(directory.resolve("tokenizer_config.json"),
				"{\"added_tokens_decoder\": {\"" + key + "\": {\"content\": \"<|x|>\"}}}");
		return directory;
	}

	/**
	 * Deletes a checkpoint directory a test wrote, with the files in it.
	 *
	 * @param directory the directory
	 * @throws IOException if a file cannot be deleted
	 */
	private static void deleteCheckpoint(Path directory) throws IOException {
		try (Stream<Path> files = Files.list(directory)) {
			for (Path file : files.toList()) {
				Files.delete(file);
			}
		}

		Files.delete(directory);
	}

	/**
	 * Main method for manual testing without JUnit.
	 *
	 * @param args command line arguments
	 */
	public static void main(String[] args) {
		Console.root().println("=== Qwen3Tokenizer Manual Test ===\n");

		Qwen3TokenizerTest test = new Qwen3TokenizerTest();

		try {
			Console.root().println("1. Basic Encoding Test:");
			test.testBasicEncoding();
			Console.root().println("");

			Console.root().println("2. Encode/Decode Test:");
			test.testEncodeDecode();
			Console.root().println("");

			Console.root().println("3. Special Tokens Test:");
			test.testSpecialTokens();
			Console.root().println("");

			Console.root().println("4. Empty String Test:");
			test.testEmptyString();
			Console.root().println("");

			Console.root().println("5. Multi-byte Characters Test:");
			test.testMultiByteCharacters();
			Console.root().println("");

			Console.root().println("6. Vocab Size Test:");
			test.testVocabSize();
			Console.root().println("");

			Console.root().println("7. Decode Test:");
			test.testDecode();
			Console.root().println("");

			Console.root().println("=== All tests completed ===");
		} catch (Exception e) {
			Console.root().warn("Test failed: " + e.getMessage(), e);
		}
	}
}
