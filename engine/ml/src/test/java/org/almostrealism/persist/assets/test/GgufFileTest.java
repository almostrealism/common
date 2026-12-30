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

package org.almostrealism.persist.assets.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.persist.assets.GgmlType;
import org.almostrealism.persist.assets.GgufFile;
import org.almostrealism.persist.assets.GgufMetadata;
import org.almostrealism.persist.assets.GgufTensorInfo;
import org.almostrealism.persist.assets.GgufValueType;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Tests for reading the GGUF container: its header, its typed metadata, its tensor descriptors and
 * alignment, and its unquantised tensors through {@link StateDictionary}. Every file is written by
 * {@link GgufTestFile}; the invalid ones each break exactly one rule, and each must be rejected with
 * a message saying what is wrong rather than read.
 */
public class GgufFileTest extends TestSuiteBase {

	/** Returns the little-endian bytes of the given floats. */
	private static byte[] f32(float... values) { return GgufTestFile.f32(values); }

	/** Returns the little-endian half-precision bytes of the given floats. */
	private static byte[] f16(float... values) { return GgufTestFile.f16(values); }

	/**
	 * A small model file: architecture hyperparameters, a tokenizer vocabulary, and one tensor of
	 * each unquantised floating-point type.
	 */
	private static GgufTestFile model() {
		return new GgufTestFile()
				.string("general.architecture", "llama")
				.string("general.name", "tiny test model")
				.uint64("llama.context_length", 128)
				.uint32("llama.embedding_length", 3)
				.uint32("llama.block_count", 2)
				.float32("llama.attention.layer_norm_rms_epsilon", 1e-5f)
				.bool("llama.use_parallel_residual", 1)
				.string("tokenizer.ggml.model", "gpt2")
				.strings("tokenizer.ggml.tokens", List.of("<s>", "a", "é", "ab"))
				.floats("tokenizer.ggml.scores", 0.0f, -1.5f, -2.0f, -0.25f)
				.ints("tokenizer.ggml.token_type", 3, 1, 1, 1)
				.strings("tokenizer.ggml.merges", List.of("a b"))
				.uint32("tokenizer.ggml.bos_token_id", 0)
				// GGUF [3, 2]: two rows of three, read as a [2, 3] collection
				.tensor("blk.0.attn_q.weight", new long[] { 3, 2 }, GgmlType.F32.getCode(),
						f32(1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f))
				.tensor("blk.0.attn_norm.weight", new long[] { 3 }, GgmlType.F16.getCode(),
						f16(0.5f, -1.25f, 2048.0f))
				.tensor("output_norm.weight", new long[] { 2 }, GgmlType.BF16.getCode(),
						GgufTestFile.bf16(1.5f, -3.0f));
	}

	/** The unquantised tensors are read with their values, and GGUF dimensions are reversed into a shape. */
	@Test(timeout = 60000)
	public void readsUnquantisedTensors() throws IOException {
		StateDictionary weights = new StateDictionary(model().writeDirectory("model.gguf").toString());
		Assert.assertEquals(3, weights.size());

		PackedCollection q = weights.get("blk.0.attn_q.weight");
		Assert.assertEquals(2, q.getShape().length(0));
		Assert.assertEquals(3, q.getShape().length(1));
		Assert.assertArrayEquals(new double[] { 1, 2, 3, 4, 5, 6 }, q.toArray(), 0.0);
		Assert.assertArrayEquals(new double[] { 0.5, -1.25, 2048.0 },
				weights.get("blk.0.attn_norm.weight").toArray(), 0.0);
		Assert.assertArrayEquals(new double[] { 1.5, -3.0 },
				weights.get("output_norm.weight").toArray(), 0.0);

		Assert.assertArrayEquals(new double[] { 2, 4, 6 },
				weights.producer("blk.0.attn_q.weight").multiply(2.0).evaluate()
						.range(shape(3)).toArray(), 0.0);
		weights.destroy();
	}

	/** Copying the values into allocated memory gives the same values as reading the file. */
	@Test(timeout = 60000)
	public void materializedValuesMatchMapped() throws IOException {
		Path directory = model().writeDirectory("model.gguf");
		boolean previous = StateDictionary.enableMaterializeWeights;
		try {
			StateDictionary.enableMaterializeWeights = true;
			StateDictionary weights = new StateDictionary(directory.toString());
			Assert.assertArrayEquals(new double[] { 1, 2, 3, 4, 5, 6 },
					weights.get("blk.0.attn_q.weight").toArray(), 0.0);
			weights.destroy();
		} finally {
			StateDictionary.enableMaterializeWeights = previous;
		}
	}

	/** The GGUF file is the only source of its weights, even beside another file, and its digest identifies them. */
	@Test(timeout = 60000)
	public void recordsTheSourceFile() throws IOException {
		Path directory = model().writeDirectory("model.gguf");
		Path sidecar = Files.writeString(directory.resolve("config.json"), "{}");
		sidecar.toFile().deleteOnExit();
		File file = directory.resolve("model.gguf").toFile();
		StateDictionary weights = new StateDictionary(directory.toString());
		Assert.assertEquals(List.of(file.getAbsoluteFile()),
				weights.getSourceFiles().stream().map(File::getAbsoluteFile).toList());
		Assert.assertEquals(SystemUtils.digest(SystemUtils.SHA_256, file), weights.getChecksum());
		weights.destroy();
	}

	/** The descriptors carry each tensor's type, dimensions, offset and size, in file order. */
	@Test(timeout = 60000)
	public void locatesTensorDescriptors() throws IOException {
		File file = model().writeDirectory("model.gguf").resolve("model.gguf").toFile();
		GgufFile gguf = GgufFile.read(file);

		Assert.assertEquals(3, gguf.getVersion());
		Assert.assertEquals(GgufFile.DEFAULT_ALIGNMENT, gguf.getAlignment());
		Assert.assertEquals(0, gguf.getDataStart() % GgufFile.DEFAULT_ALIGNMENT);
		Assert.assertArrayEquals(new String[] { "blk.0.attn_q.weight", "blk.0.attn_norm.weight",
				"output_norm.weight" }, gguf.getTensors().keySet().toArray(new String[0]));

		GgufTensorInfo norm = gguf.getTensors().get("blk.0.attn_norm.weight");
		Assert.assertEquals(GgmlType.F16, norm.getType());
		Assert.assertArrayEquals(new long[] { 3 }, norm.getDimensions());
		Assert.assertEquals(32, norm.getOffset());
		Assert.assertEquals(6, norm.getByteLength());
	}

	/**
	 * A matrix written with all four dimensions, as the reference writer writes every tensor, has
	 * the shape of a matrix: trailing dimensions of length 1 are not axes of the collection.
	 */
	@Test(timeout = 60000)
	public void dropsTrailingUnitDimensions() throws IOException {
		StateDictionary weights = new StateDictionary(new GgufTestFile()
				.tensor("m", new long[] { 3, 2, 1, 1 }, GgmlType.F32.getCode(), GgufTestFile.f32(1, 2, 3, 4, 5, 6))
				.tensor("v", new long[] { 1, 1, 1, 1 }, GgmlType.F32.getCode(), GgufTestFile.f32(7))
				.tensor("c", new long[] { 1, 3 }, GgmlType.F32.getCode(), GgufTestFile.f32(8, 9, 10))
				.writeDirectory("model.gguf").toString());

		Assert.assertEquals(new TraversalPolicy(2, 3), weights.shapeOf("m"));
		Assert.assertEquals(new TraversalPolicy(1), weights.shapeOf("v"));
		Assert.assertEquals(new TraversalPolicy(3, 1), weights.shapeOf("c"));
		Assert.assertEquals(6.0, weights.get("m").toDouble(5), 0.0);
		weights.destroy();
	}

	/**
	 * The metadata a model needs to describe itself is readable with its type: architecture
	 * hyperparameters of either integer width, floats, booleans, and the tokenizer's vocabulary,
	 * scores, token types and merges.
	 */
	@Test(timeout = 60000)
	public void readsMetadata() throws IOException {
		StateDictionary weights = new StateDictionary(model().writeDirectory("model.gguf").toString());
		GgufMetadata metadata = weights.getMetadata();

		Assert.assertEquals("llama", metadata.getArchitecture());
		Assert.assertEquals(128, metadata.getLong(metadata.architectureKey("context_length")));
		Assert.assertEquals(GgufValueType.UINT64, metadata.getType("llama.context_length"));
		Assert.assertEquals(2, metadata.getInt(metadata.architectureKey("block_count")));
		Assert.assertEquals(1e-5f, metadata.getDouble("llama.attention.layer_norm_rms_epsilon"), 0.0);
		Assert.assertTrue(metadata.getBoolean("llama.use_parallel_residual"));
		Assert.assertEquals(List.of("<s>", "a", "é", "ab"), metadata.getTokens());
		Assert.assertArrayEquals(new float[] { 0.0f, -1.5f, -2.0f, -0.25f }, metadata.getTokenScores(), 0.0f);
		Assert.assertArrayEquals(new int[] { 3, 1, 1, 1 }, metadata.getTokenTypes());
		Assert.assertEquals(List.of("a b"), metadata.getMerges());
		Assert.assertEquals(0, metadata.getInt("tokenizer.ggml.bos_token_id"));

		assertFails(() -> metadata.getString("llama.block_count"), "holds UINT32, not a STRING");
		assertFails(() -> metadata.getLong("llama.rope.freq_base"), "has no key 'llama.rope.freq_base'");
		weights.destroy();
	}

	/** A vocabulary array whose length differs from the scores' is rejected when the scores are read. */
	@Test(timeout = 60000)
	public void rejectsMismatchedVocabularyArrays() throws IOException {
		GgufMetadata metadata = GgufFile.read(write(new GgufTestFile()
				.strings("tokenizer.ggml.tokens", List.of("a", "b"))
				.floats("tokenizer.ggml.scores", 1.0f))).getMetadata();
		assertFails(metadata::getTokenScores, "has 1 elements, but the vocabulary has 2 tokens");
	}

	/** An unsigned 64-bit value above the signed range is reported, not returned as negative. */
	@Test(timeout = 60000)
	public void rejectsUnsignedOverflowOnAccess() throws IOException {
		GgufMetadata metadata = GgufFile.read(write(new GgufTestFile().uint64("big", -1L))).getMetadata();
		assertFails(() -> metadata.getLong("big"), "18446744073709551615");
	}

	/** A declared alignment is used for the data section and every tensor. */
	@Test(timeout = 60000)
	public void honoursDeclaredAlignment() throws IOException {
		GgufFile gguf = GgufFile.read(write(new GgufTestFile().alignment(64)
				.tensor("a", new long[] { 1 }, GgmlType.F32.getCode(), f32(1.0f))
				.tensor("b", new long[] { 1 }, GgmlType.F32.getCode(), f32(2.0f))));
		Assert.assertEquals(64, gguf.getAlignment());
		Assert.assertEquals(0, gguf.getDataStart() % 64);
		Assert.assertEquals(64, gguf.getTensors().get("b").getOffset());
	}

	/** Version 2 has the same structure as version 3 and is read. */
	@Test(timeout = 60000)
	public void readsVersion2() throws IOException {
		Assert.assertEquals(2, GgufFile.read(write(new GgufTestFile().version(2))).getVersion());
	}

	/** A file that does not begin with the GGUF magic is rejected, naming the bytes it does begin with. */
	@Test(timeout = 60000)
	public void rejectsWrongMagic() throws IOException {
		assertRejected(new GgufTestFile().magic("ggjt".getBytes(StandardCharsets.US_ASCII)),
				"is not a GGUF file: it begins with bytes 0x67676a74");
	}

	/** A file too short to hold the magic is reported as truncated. */
	@Test(timeout = 60000)
	public void rejectsEmptyFile() throws IOException {
		assertRejected(new byte[] { 'G', 'G' }, "is truncated: magic needs 4 bytes");
	}

	/** Version 1 is obsolete and rejected. */
	@Test(timeout = 60000)
	public void rejectsVersion1() throws IOException {
		assertRejected(new GgufTestFile().version(1), "version 1 stored counts as uint32");
	}

	/** A version newer than the reader knows is rejected. */
	@Test(timeout = 60000)
	public void rejectsFutureVersion() throws IOException {
		assertRejected(new GgufTestFile().version(4), "is GGUF version 4; only versions 2 to 3");
	}

	/** A big-endian file presents a byte-swapped version, which is recognised and rejected. */
	@Test(timeout = 60000)
	public void rejectsBigEndian() throws IOException {
		assertRejected(new GgufTestFile().version(0x03000000L), "the file is big-endian");
	}

	/** A tensor count larger than the rest of the file could describe is rejected before anything is allocated. */
	@Test(timeout = 60000)
	public void rejectsAbsurdTensorCount() throws IOException {
		assertRejected(new GgufTestFile().declareTensorCount(Long.MAX_VALUE), "declares a tensor count of");
	}

	/** A count with its top bit set (negative as a signed value) is rejected. */
	@Test(timeout = 60000)
	public void rejectsNegativeMetadataCount() throws IOException {
		assertRejected(new GgufTestFile().declarePairCount(-1L), "metadata count of 18446744073709551615");
	}

	/** A metadata count larger than the pairs present runs off the end of the file and is reported. */
	@Test(timeout = 60000)
	public void rejectsTruncatedMetadata() throws IOException {
		assertRejected(new GgufTestFile().uint32("a", 1).uint32("b", 2).truncate(3), "is truncated");
	}

	/** A string longer than the rest of the file is rejected before it is allocated. */
	@Test(timeout = 60000)
	public void rejectsStringLongerThanFile() throws IOException {
		byte[] value = GgufTestFile.le(8).putLong(1L << 40).array();
		assertRejected(new GgufTestFile().pair("general.name", GgufValueType.STRING.getCode(), value),
				"has length 1099511627776");
	}

	/** A string that is not valid UTF-8 is rejected rather than decoded with replacement characters. */
	@Test(timeout = 60000)
	public void rejectsInvalidUtf8() throws IOException {
		ByteBuffer value = GgufTestFile.le(10).putLong(2).put((byte) 0xC3).put((byte) 0x28);
		assertRejected(new GgufTestFile().pair("general.name", GgufValueType.STRING.getCode(), value.array()),
				"is not valid UTF-8");
	}

	/** A key longer than the specification's limit is rejected. */
	@Test(timeout = 60000)
	public void rejectsOverlongKey() throws IOException {
		assertRejected(new GgufTestFile().uint32("k".repeat(GgufFile.MAX_KEY_BYTES + 1), 1),
				"may be at most 65535 bytes");
	}

	/** A key that appears twice is rejected. */
	@Test(timeout = 60000)
	public void rejectsDuplicateKey() throws IOException {
		assertRejected(new GgufTestFile().uint32("general.alignment", 32).uint32("general.alignment", 64),
				"appears more than once");
	}

	/** An unknown metadata value type is rejected, naming the type code. */
	@Test(timeout = 60000)
	public void rejectsUnknownValueType() throws IOException {
		assertRejected(new GgufTestFile().pair("x", 13, new byte[] { 0 }),
				"has value type 13, which is not a GGUF metadata value type");
	}

	/** A boolean other than 0 or 1 is rejected, as the specification calls it invalid. */
	@Test(timeout = 60000)
	public void rejectsInvalidBoolean() throws IOException {
		assertRejected(new GgufTestFile().bool("x", 2), "a GGUF boolean must be 0 or 1");
	}

	/** An array whose element count exceeds what the file could hold is rejected before allocation. */
	@Test(timeout = 60000)
	public void rejectsAbsurdArrayCount() throws IOException {
		byte[] value = GgufTestFile.arrayHeader(GgufValueType.FLOAT32, 1L << 40).toByteArray();
		assertRejected(new GgufTestFile().pair("x", GgufValueType.ARRAY.getCode(), value),
				"declares 1099511627776 elements of FLOAT32");
	}

	/** Arrays nested past the reader's limit are rejected rather than followed. */
	@Test(timeout = 60000)
	public void rejectsDeepArrayNesting() throws IOException {
		ByteArrayOutputStream value = new ByteArrayOutputStream();
		for (int i = 0; i <= GgufFile.MAX_ARRAY_DEPTH; i++) {
			value.writeBytes(GgufTestFile.arrayHeader(GgufValueType.ARRAY, 1).toByteArray());
		}
		value.writeBytes(GgufTestFile.arrayHeader(GgufValueType.UINT8, 0).toByteArray());
		assertRejected(new GgufTestFile().pair("x", GgufValueType.ARRAY.getCode(), value.toByteArray()),
				"nests arrays more than 8 deep");
	}

	/** Nested arrays within the limit are read. */
	@Test(timeout = 60000)
	public void readsNestedArrays() throws IOException {
		ByteArrayOutputStream value = GgufTestFile.arrayHeader(GgufValueType.ARRAY, 2);
		for (int i = 0; i < 2; i++) {
			value.writeBytes(GgufTestFile.arrayHeader(GgufValueType.INT32, 1).toByteArray());
			value.writeBytes(GgufTestFile.le(4).putInt(i + 7).array());
		}
		GgufMetadata metadata = GgufFile.read(write(new GgufTestFile()
				.pair("x", GgufValueType.ARRAY.getCode(), value.toByteArray()))).getMetadata();
		Assert.assertArrayEquals(new int[] { 8 }, metadata.getArray("x").toArrayList().get(1).toIntArray());
	}

	/** An alignment of another type than {@code uint32} is rejected. */
	@Test(timeout = 60000)
	public void rejectsAlignmentOfWrongType() throws IOException {
		assertRejected(new GgufTestFile().uint64("general.alignment", 32), "must be UINT32");
	}

	/** An alignment that is not a power of two is rejected. */
	@Test(timeout = 60000)
	public void rejectsNonPowerOfTwoAlignment() throws IOException {
		assertRejected(new GgufTestFile().uint32("general.alignment", 24), "must be a power of two");
	}

	/** An alignment that is not a multiple of eight is rejected. */
	@Test(timeout = 60000)
	public void rejectsSmallAlignment() throws IOException {
		assertRejected(new GgufTestFile().uint32("general.alignment", 4), "a multiple of 8");
	}

	/** A tensor name longer than the specification's 64 bytes is rejected. */
	@Test(timeout = 60000)
	public void rejectsOverlongTensorName() throws IOException {
		assertRejected(new GgufTestFile().tensor("t".repeat(65), new long[] { 1 },
				GgmlType.F32.getCode(), f32(1.0f)), "may be at most 64 bytes");
	}

	/** A tensor with more than four dimensions is rejected. */
	@Test(timeout = 60000)
	public void rejectsTooManyDimensions() throws IOException {
		assertRejected(new GgufTestFile().tensor("t", new long[] { 1, 1, 1, 1, 1 },
				GgmlType.F32.getCode(), f32(1.0f)), "has 5 dimensions, but a GGUF tensor has at most 4");
	}

	/** A dimension of length zero is rejected. */
	@Test(timeout = 60000)
	public void rejectsZeroDimension() throws IOException {
		assertRejected(new GgufTestFile().tensor("t", new long[] { 1, 0 },
				GgmlType.F32.getCode(), new byte[0]), "dimension 1 of length 0");
	}

	/** A dimension with its top bit set (negative as a signed value) is rejected. */
	@Test(timeout = 60000)
	public void rejectsNegativeDimension() throws IOException {
		assertRejected(new GgufTestFile().tensor("t", new long[] { -4 },
				GgmlType.F32.getCode(), f32(1.0f)), "dimension 0 of length 18446744073709551612");
	}

	/** Dimensions whose product overflows a 64-bit count are rejected. */
	@Test(timeout = 60000)
	public void rejectsOverflowingDimensions() throws IOException {
		assertRejected(new GgufTestFile().tensor("t", new long[] { 1L << 32, 1L << 32 },
				GgmlType.F32.getCode(), f32(1.0f)), "whose product overflows a 64-bit count");
	}

	/** A tensor with more elements than a collection can hold is rejected. */
	@Test(timeout = 60000)
	public void rejectsTooManyElements() throws IOException {
		assertRejected(new GgufTestFile().tensor("t", new long[] { 1L << 16, 1L << 16 },
				GgmlType.F32.getCode(), f32(1.0f)), "4294967296 elements");
	}

	/** A ggml type code with no known layout is rejected, naming the code. */
	@Test(timeout = 60000)
	public void rejectsUnknownTensorType() throws IOException {
		assertRejected(new GgufTestFile().tensor("t", new long[] { 1 }, 4, f32(1.0f)),
				"ggml type code 4 is not one this reader knows");
	}

	/** A row that is not a whole number of blocks is rejected. */
	@Test(timeout = 60000)
	public void rejectsPartialBlock() throws IOException {
		assertRejected(new GgufTestFile().tensor("t", new long[] { 16 }, GgmlType.Q8_0.getCode(),
				new byte[34]), "not a multiple of its block size 32");
	}

	/** Two tensors with the same name are rejected. */
	@Test(timeout = 60000)
	public void rejectsDuplicateTensorName() throws IOException {
		assertRejected(new GgufTestFile()
				.tensor("t", new long[] { 1 }, GgmlType.F32.getCode(), f32(1.0f))
				.tensor("t", new long[] { 1 }, GgmlType.F32.getCode(), f32(2.0f)),
				"defines the tensor t more than once");
	}

	/** A tensor whose offset is not a multiple of the alignment is rejected. */
	@Test(timeout = 60000)
	public void rejectsMisalignedTensor() throws IOException {
		assertRejected(new GgufTestFile().tensor("t".getBytes(StandardCharsets.UTF_8), new long[] { 1 },
				GgmlType.F32.getCode(), f32(1.0f), 4L), "is not a multiple of the alignment 32");
	}

	/** A tensor whose data lies beyond the end of the file is rejected. */
	@Test(timeout = 60000)
	public void rejectsTensorBeyondFile() throws IOException {
		assertRejected(new GgufTestFile().tensor("t".getBytes(StandardCharsets.UTF_8), new long[] { 1 },
				GgmlType.F32.getCode(), f32(1.0f), 1L << 40), "is truncated or corrupt: the tensor t");
	}

	/** Two tensors whose data overlaps are rejected. */
	@Test(timeout = 60000)
	public void rejectsOverlappingTensors() throws IOException {
		assertRejected(new GgufTestFile()
				.tensor("a".getBytes(StandardCharsets.UTF_8), new long[] { 16 },
						GgmlType.F32.getCode(), new byte[64], 0L)
				.tensor("b".getBytes(StandardCharsets.UTF_8), new long[] { 1 },
						GgmlType.F32.getCode(), f32(1.0f), 32L),
				"begins at offset 32, inside the tensor a");
	}

	/** A file whose tensor data has been cut short is rejected. */
	@Test(timeout = 60000)
	public void rejectsTruncatedData() throws IOException {
		assertRejected(new GgufTestFile().tensor("t", new long[] { 8 }, GgmlType.F32.getCode(),
				new byte[32]).truncate(8), "is truncated or corrupt: the tensor t occupies bytes 0..32");
	}

	/** More than one GGUF file in a directory is rejected rather than merged in an arbitrary order. */
	@Test(timeout = 60000)
	public void rejectsSeveralFiles() throws IOException {
		Path directory = model().writeDirectory("a.gguf");
		Files.write(directory.resolve("b.gguf"), model().toByteArray());
		assertFails(() -> new StateDictionary(directory.toString()), "Found 2 GGUF files");
	}

	/**
	 * Writes a file into a new directory.
	 *
	 * @param file the file
	 * @return the written file
	 */
	private static File write(GgufTestFile file) throws IOException {
		return file.writeDirectory("model.gguf").resolve("model.gguf").toFile();
	}

	/**
	 * Requires a file to be rejected, both by {@link GgufFile#read} and by {@link StateDictionary},
	 * with a message containing the given text.
	 *
	 * @param file     the file
	 * @param expected text the message must contain
	 */
	private static void assertRejected(GgufTestFile file, String expected) throws IOException {
		assertRejected(file.toByteArray(), expected);
	}

	/**
	 * Requires a file's bytes to be rejected, both by {@link GgufFile#read} and by
	 * {@link StateDictionary}, with a message containing the given text.
	 *
	 * @param bytes    the file's bytes
	 * @param expected text the message must contain
	 */
	private static void assertRejected(byte[] bytes, String expected) throws IOException {
		Path directory = Files.createTempDirectory("gguf");
		Path file = directory.resolve("model.gguf");
		Files.write(file, bytes);
		assertFails(() -> GgufFile.read(file.toFile()), expected);
		assertFails(() -> new StateDictionary(directory.toString()), expected);
	}

	/** An action that may throw. */
	private interface Action {
		/** Performs the action. */
		void run() throws Exception;
	}

	/**
	 * Requires an action to fail with an {@link IllegalArgumentException} or
	 * {@link IllegalStateException} whose message contains the given text.
	 *
	 * @param action   the action
	 * @param expected text the message must contain
	 */
	private static void assertFails(Action action, String expected) {
		try {
			action.run();
		} catch (IllegalArgumentException | IllegalStateException e) {
			Assert.assertTrue("message was: " + e.getMessage(), e.getMessage().contains(expected));
			return;
		} catch (Exception e) {
			throw new AssertionError("expected a failure mentioning \"" + expected + "\" but got " + e, e);
		}
		Assert.fail("expected a failure mentioning \"" + expected + "\"");
	}
}
