package org.almostrealism.persist.assets.test;

import io.almostrealism.code.NumberSystem;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.mem.FileMapping;
import org.almostrealism.io.Bits;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.persist.assets.CollectionDataMemoryProvider;
import org.almostrealism.persist.assets.CollectionEncoder;
import org.almostrealism.persist.assets.SafetensorsReference;
import org.almostrealism.protobuf.Collections;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Tests for reading safetensors checkpoints: a small file is written byte by byte in the
 * format's layout (header length, JSON header, little-endian values), next to a configuration
 * file of the kind a published checkpoint directory holds, and read back through
 * {@link StateDictionary}. Every value is chosen to be exactly representable in the element type
 * it is stored as, so the values read back must equal the values written.
 */
public class SafetensorsReferenceTest extends TestSuiteBase {

	/** The header of the test checkpoint: one tensor of each element type, and a scalar. */
	private static final String HEADER = "{"
			+ "\"__metadata__\":{\"format\":\"pt\"},"
			+ "\"model.layers.0.weight\":{\"dtype\":\"BF16\",\"shape\":[2,2],\"data_offsets\":[0,8]},"
			+ "\"model.layers.0.bias\":{\"dtype\":\"F16\",\"shape\":[2],\"data_offsets\":[8,12]},"
			+ "\"model.norm.weight\":{\"dtype\":\"F32\",\"shape\":[3],\"data_offsets\":[12,24]},"
			+ "\"model.scale\":{\"dtype\":\"F32\",\"shape\":[],\"data_offsets\":[24,28]}"
			+ "}";

	/** Unsigned byte values on both sides of the point where a signed byte would turn negative. */
	private static final double[] U8_VALUES = { 0, 1, 127, 128, 200, 255 };

	/**
	 * Writes the test checkpoint into a new directory, together with a {@code config.json} that
	 * must not be read as weights.
	 *
	 * @return the checkpoint directory
	 */
	private Path writeCheckpoint() throws IOException {
		byte[] header = HEADER.getBytes(StandardCharsets.UTF_8);
		ByteBuffer file = ByteBuffer.allocate(Long.BYTES + header.length + 28).order(ByteOrder.LITTLE_ENDIAN);
		file.putLong(header.length);
		file.put(header);

		// BF16 [[1.5, -2.0], [0.25, 3.0]]: the upper halves of the FP32 bit patterns
		for (float value : new float[] { 1.5f, -2.0f, 0.25f, 3.0f }) {
			file.putShort((short) (Float.floatToIntBits(value) >>> 16));
		}

		// F16 [0.5, -1.25]
		file.putShort(Bits.floatToFloat16(0.5f));
		file.putShort(Bits.floatToFloat16(-1.25f));

		// F32 [0.1, 0.2, 0.3] and the scalar 7.0
		file.putFloat(0.1f).putFloat(0.2f).putFloat(0.3f);
		file.putFloat(7.0f);

		Path directory = Files.createTempDirectory("safetensors");
		Files.write(directory.resolve("model.safetensors"), file.array());
		Files.writeString(directory.resolve("config.json"), "{\"hidden_size\": 2}");
		return directory;
	}

	/** Every tensor is read with its shape and its values, whatever element type it is stored as. */
	@Test(timeout = 60000)
	public void readsEveryElementType() throws IOException {
		StateDictionary weights = new StateDictionary(writeCheckpoint().toString());
		Assert.assertEquals(4, weights.size());

		PackedCollection bf16 = weights.get("model.layers.0.weight");
		Assert.assertEquals(2, bf16.getShape().length(0));
		Assert.assertEquals(2, bf16.getShape().length(1));
		Assert.assertArrayEquals(new double[] { 1.5, -2.0, 0.25, 3.0 }, bf16.toArray(), 0.0);

		Assert.assertArrayEquals(new double[] { 0.5, -1.25 },
				weights.get("model.layers.0.bias").toArray(), 0.0);
		Assert.assertArrayEquals(new double[] { 0.1f, 0.2f, 0.3f },
				weights.get("model.norm.weight").toArray(), 0.0);
		Assert.assertArrayEquals(new double[] { 7.0 }, weights.get("model.scale").toArray(), 0.0);
	}

	/** Copying the values into allocated memory gives the same values as reading the file. */
	@Test(timeout = 60000)
	public void materializedValuesMatchMapped() throws IOException {
		Path directory = writeCheckpoint();
		boolean previous = StateDictionary.enableMaterializeWeights;
		try {
			StateDictionary.enableMaterializeWeights = true;
			StateDictionary weights = new StateDictionary(directory.toString());
			Assert.assertArrayEquals(new double[] { 1.5, -2.0, 0.25, 3.0 },
					weights.get("model.layers.0.weight").toArray(), 0.0);
		} finally {
			StateDictionary.enableMaterializeWeights = previous;
		}
	}

	/** The header is read in its own order, and each tensor records how it is stored. */
	@Test(timeout = 60000)
	public void locatesTensorsInHeaderOrder() throws IOException {
		File file = writeCheckpoint().resolve("model.safetensors").toFile();
		Map<String, SafetensorsReference> tensors = SafetensorsReference.locate(file);

		Assert.assertArrayEquals(new String[] { "model.layers.0.weight", "model.layers.0.bias",
						"model.norm.weight", "model.scale" },
				tensors.keySet().toArray(new String[0]));
		Assert.assertEquals(NumberSystem.BF16,
				tensors.get("model.layers.0.weight").getEncoding());
		Assert.assertEquals(NumberSystem.F16,
				tensors.get("model.layers.0.bias").getEncoding());
	}

	/**
	 * An element type the reader cannot decode is named in the failure. {@code I16} is one of
	 * the integer types the reader does not accept; {@code U8}, {@code I32} and {@code I64} are
	 * readable, so they are not rejected.
	 */
	@Test(timeout = 60000)
	public void rejectsUnsupportedElementType() throws IOException {
		assertRejected("{\"ids\":{\"dtype\":\"I16\",\"shape\":[1],\"data_offsets\":[0,2]}}", 2, "I16");
	}

	/** A byte range past the end of the file is rejected when the header is read, not when the tensor is. */
	@Test(timeout = 60000)
	public void rejectsRangeOutsideData() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[100,104]}}", 4, "100..104");
	}

	/** A byte range that ends one byte past the data is rejected; one that ends exactly at the end is not. */
	@Test(timeout = 60000)
	public void rejectsRangeOneBytePastData() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[1,5]}}", 4, "1..5");

		Map<String, SafetensorsReference> tensors = SafetensorsReference.locate(
				writeFile("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", 4));
		Assert.assertEquals(1, tensors.size());
		Assert.assertEquals(1, tensors.get("w").getCount());
	}

	/** A byte range whose end precedes its beginning is rejected. */
	@Test(timeout = 60000)
	public void rejectsReversedRange() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[8,4]}}", 8, "8..4");
	}

	/** A byte range starting before the tensor data is rejected. */
	@Test(timeout = 60000)
	public void rejectsNegativeRange() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[-4,0]}}", 4, "-4..0");
	}

	/** A byte range whose length does not match the tensor's shape and element type is rejected. */
	@Test(timeout = 60000)
	public void rejectsRangeNotMatchingShape() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[2],\"data_offsets\":[0,4]}}", 8, "occupy 8");
	}

	/** A header length larger than the file is rejected before any of the header is parsed. */
	@Test(timeout = 60000)
	public void rejectsHeaderLongerThanFile() throws IOException {
		ByteBuffer bytes = ByteBuffer.allocate(Long.BYTES + 4).order(ByteOrder.LITTLE_ENDIAN);
		bytes.putLong(1000);
		Path file = Files.createTempFile("truncated", ".safetensors");
		Files.write(file, bytes.array());

		try {
			SafetensorsReference.locate(file.toFile());
			Assert.fail("A header longer than the file should be rejected");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("not a safetensors file"));
		}
	}

	/**
	 * A file too short to hold the 8-byte header length is rejected as not a safetensors file,
	 * rather than escaping as an {@link java.io.EOFException}; one byte short of the length is
	 * rejected just as an empty file is.
	 */
	@Test(timeout = 60000)
	public void rejectsFileShorterThanHeaderLength() throws IOException {
		for (int length : new int[] { 0, 1, Long.BYTES - 1 }) {
			Path file = Files.createTempFile("short", ".safetensors");
			Files.write(file, new byte[length]);

			try {
				SafetensorsReference.locate(file.toFile());
				Assert.fail("A file of " + length + " bytes should be rejected");
			} catch (IllegalArgumentException e) {
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("its " + length + " bytes cannot hold"));
			} finally {
				Files.delete(file);
			}
		}
	}

	/** A file holding exactly the header length and nothing else is rejected for its header length. */
	@Test(timeout = 60000)
	public void rejectsFileWithOnlyHeaderLength() throws IOException {
		ByteBuffer bytes = ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
		bytes.putLong(2);
		Path file = Files.createTempFile("lengthOnly", ".safetensors");
		Files.write(file, bytes.array());

		try {
			SafetensorsReference.locate(file.toFile());
			Assert.fail("A file with no header after its header length should be rejected");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("header length 2 does not fit"));
		} finally {
			Files.delete(file);
		}
	}

	/**
	 * A header length that fits in the file but is longer than any header that can be decoded is
	 * rejected before the header is read, rather than overflowing the array allocated for it. The
	 * file is sparse, so it occupies almost no disk space despite its length.
	 */
	@Test(timeout = 60000)
	public void rejectsHeaderBeyondMaximumLength() throws IOException {
		long headerLength = SafetensorsReference.MAX_HEADER_LENGTH + 1;
		Path file = Files.createTempFile("huge", ".safetensors");

		try {
			try (RandomAccessFile out = new RandomAccessFile(file.toFile(), "rw")) {
				out.write(ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN)
						.putLong(headerLength).array());
				out.setLength(Long.BYTES + headerLength);
			}

			SafetensorsReference.locate(file.toFile());
			Assert.fail("A header of " + headerLength + " bytes should be rejected");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("header of " + headerLength + " bytes"));
		} finally {
			Files.delete(file);
		}
	}

	/**
	 * A header that fits in the file and is within {@link SafetensorsReference#MAX_HEADER_LENGTH},
	 * but exceeds the smaller {@link SafetensorsReference#MAX_SAFE_HEADER_LENGTH} this reader will
	 * allocate, is rejected before the buffer is allocated. The file is sparse, so it occupies
	 * almost no disk space despite declaring a header larger than the heap could hold.
	 */
	@Test(timeout = 60000)
	public void rejectsHeaderBeyondSafetyCap() throws IOException {
		long headerLength = SafetensorsReference.MAX_SAFE_HEADER_LENGTH + 1;
		Assert.assertTrue(headerLength <= SafetensorsReference.MAX_HEADER_LENGTH);
		Path file = Files.createTempFile("unsafe", ".safetensors");

		try {
			try (RandomAccessFile out = new RandomAccessFile(file.toFile(), "rw")) {
				out.write(ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN)
						.putLong(headerLength).array());
				out.setLength(Long.BYTES + headerLength);
			}

			SafetensorsReference.locate(file.toFile());
			Assert.fail("A header of " + headerLength + " bytes should be rejected");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("header of " + headerLength + " bytes"));
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(
					SafetensorsReference.MAX_SAFE_HEADER_LENGTH + "-byte limit"));
		} finally {
			Files.delete(file);
		}
	}

	/** A tensor with an axis of length zero holds no values and is left out; the others are kept. */
	@Test(timeout = 60000)
	public void omitsEmptyTensor() throws IOException {
		Map<String, SafetensorsReference> tensors = SafetensorsReference.locate(writeFile("{"
				+ "\"empty\":{\"dtype\":\"F32\",\"shape\":[0,3],\"data_offsets\":[0,0]},"
				+ "\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", 4));
		Assert.assertEquals(List.of("w"), List.copyOf(tensors.keySet()));
	}

	/** An axis of negative length is rejected. */
	@Test(timeout = 60000)
	public void rejectsNegativeAxis() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[-1,2],\"data_offsets\":[0,0]}}", 4, "length -1");
	}

	/**
	 * An empty tensor whose range is not itself empty is rejected rather than silently omitted:
	 * a zero-length axis does not excuse a malformed {@code data_offsets}.
	 */
	@Test(timeout = 60000)
	public void rejectsEmptyTensorWithNonEmptyRange() throws IOException {
		assertRejected("{\"empty\":{\"dtype\":\"F32\",\"shape\":[0,3],\"data_offsets\":[0,4]}}", 4,
				"holds no values");
	}

	/** An empty tensor whose range falls outside the data region is rejected, not omitted. */
	@Test(timeout = 60000)
	public void rejectsEmptyTensorWithOutOfRangeOffsets() throws IOException {
		assertRejected("{\"empty\":{\"dtype\":\"F32\",\"shape\":[0,3],\"data_offsets\":[100,100]}}", 4,
				"100..100");
	}

	/** A tensor entry missing its {@code dtype} is rejected with a message naming the field. */
	@Test(timeout = 60000)
	public void rejectsMissingDtype() throws IOException {
		assertRejected("{\"w\":{\"shape\":[1],\"data_offsets\":[0,4]}}", 4, "no dtype");
	}

	/** A tensor entry missing its {@code shape} is rejected with a message naming the field. */
	@Test(timeout = 60000)
	public void rejectsMissingShape() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"data_offsets\":[0,4]}}", 4, "no shape");
	}

	/** A tensor entry missing its {@code data_offsets} is rejected with a message naming the field. */
	@Test(timeout = 60000)
	public void rejectsMissingDataOffsets() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1]}}", 4, "no data_offsets");
	}

	/** A {@code data_offsets} that is not a two-element [begin, end] range is rejected. */
	@Test(timeout = 60000)
	public void rejectsDataOffsetsWrongLength() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4,8]}}", 8,
				"3 data offsets");
	}

	/** A header that is not a JSON object is rejected as not a safetensors file. */
	@Test(timeout = 60000)
	public void rejectsNonObjectHeader() throws IOException {
		assertRejected("[1,2,3]", 4, "not a JSON object");
	}

	/** Syntactically invalid JSON in the header is rejected as not a safetensors file. */
	@Test(timeout = 60000)
	public void rejectsMalformedJsonHeader() throws IOException {
		assertRejected("{not json", 4, "not a JSON object");
	}

	/** A tensor described by something other than a JSON object is rejected, naming the tensor. */
	@Test(timeout = 60000)
	public void rejectsNonObjectTensorEntry() throws IOException {
		assertRejected("{\"w\":42}", 4, "is not described by a JSON object");
	}

	/** A {@code dtype} that is not a JSON string is rejected, naming the field. */
	@Test(timeout = 60000)
	public void rejectsNonStringDtype() throws IOException {
		assertRejected("{\"w\":{\"dtype\":{\"x\":1},\"shape\":[1],\"data_offsets\":[0,4]}}", 4,
				"malformed dtype");
		assertRejected("{\"w\":{\"dtype\":[\"F32\"],\"shape\":[1],\"data_offsets\":[0,4]}}", 4,
				"malformed dtype");
	}

	/** A {@code shape} that is a scalar rather than an array is rejected, naming the field. */
	@Test(timeout = 60000)
	public void rejectsScalarShape() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":1,\"data_offsets\":[0,4]}}", 4,
				"malformed shape");
	}

	/** A {@code shape} whose axes are not integers is rejected, naming the field. */
	@Test(timeout = 60000)
	public void rejectsNonIntegerAxis() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[\"a\"],\"data_offsets\":[0,4]}}", 4,
				"malformed shape");
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1.5],\"data_offsets\":[0,4]}}", 4,
				"malformed shape");
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[[1]],\"data_offsets\":[0,4]}}", 4,
				"malformed shape");
	}

	/** A numeric string is not a JSON integer, so a quoted axis is rejected, naming the field. */
	@Test(timeout = 60000)
	public void rejectsNumericStringAxis() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[\"1\"],\"data_offsets\":[0,4]}}", 4,
				"malformed shape");
	}

	/** An axis longer than any collection can be is rejected rather than truncated. */
	@Test(timeout = 60000)
	public void rejectsAxisBeyondIntRange() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[4294967297],\"data_offsets\":[0,4]}}", 4,
				"length 4294967297");
	}

	/**
	 * Header integers are read exactly however large they are, rather than through a
	 * {@code double}: lengths and offsets just past 2<sup>53</sup>, which a {@code double} rounds
	 * to a neighbour, are reported with their exact values.
	 */
	@Test(timeout = 60000)
	public void readsLargeIntegersExactly() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[9007199254740993],\"data_offsets\":[0,4]}}", 4,
				"length 9007199254740993");
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,9007199254740993]}}", 4,
				"bytes 0..9007199254740993");
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[-9007199254740993,4]}}", 4,
				"bytes -9007199254740993..4");
	}

	/**
	 * A fractional shape or offset is rejected as malformed even when a {@code double} would
	 * round it to an integer, including literals just above or below an integer and one that
	 * underflows to zero.
	 */
	@Test(timeout = 60000)
	public void rejectsFractionsThatRoundToIntegers() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1.0000000000000001],\"data_offsets\":[0,4]}}", 4,
				"malformed shape");
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[0.99999999999999999],\"data_offsets\":[0,4]}}", 4,
				"malformed shape");
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,3.99999999999999999]}}", 4,
				"malformed data_offsets");
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[1e-324,4]}}", 4,
				"malformed data_offsets");
	}

	/**
	 * A number whose exact value is an integer is read as that integer however it is written:
	 * with a trailing zero fraction, or with a positive or negative exponent.
	 */
	@Test(timeout = 60000)
	public void readsIntegersWrittenAsDecimals() throws IOException {
		Map<String, SafetensorsReference> tensors = SafetensorsReference.locate(writeFile(
				"{\"w\":{\"dtype\":\"F32\",\"shape\":[2.0],\"data_offsets\":[0e0,80e-1]}}", 8));
		Assert.assertEquals(1, tensors.size());
		Assert.assertEquals(2, tensors.get("w").getShape().getTotalSize());
	}

	/** A {@code data_offsets} that is a scalar rather than an array is rejected, naming the field. */
	@Test(timeout = 60000)
	public void rejectsScalarDataOffsets() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":4}}", 4,
				"malformed data_offsets");
	}

	/** A {@code data_offsets} holding something other than integers is rejected, naming the field. */
	@Test(timeout = 60000)
	public void rejectsNonIntegerDataOffsets() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,null]}}", 4,
				"malformed data_offsets");
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,3.5]}}", 4,
				"malformed data_offsets");
	}

	/** A quoted offset is not a JSON integer and is rejected, naming the field. */
	@Test(timeout = 60000)
	public void rejectsNumericStringDataOffsets() throws IOException {
		assertRejected("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[\"0\",\"4\"]}}", 4,
				"malformed data_offsets");
	}

	/**
	 * Double-precision values are read eight bytes at a time, with their encoding recorded. The
	 * values are exactly representable in single precision too, so they read back exactly
	 * whatever precision the collection is held in.
	 */
	@Test(timeout = 60000)
	public void readsDoublePrecision() throws IOException {
		byte[] data = ByteBuffer.allocate(2 * Double.BYTES).order(ByteOrder.LITTLE_ENDIAN)
				.putDouble(0.375).putDouble(-1024.5).array();
		File file = writeFile("{\"d\":{\"dtype\":\"F64\",\"shape\":[2],\"data_offsets\":[0,16]}}", data);

		SafetensorsReference reference = SafetensorsReference.locate(file).get("d");
		Assert.assertEquals(NumberSystem.F64, reference.getEncoding());
		Assert.assertEquals(2, reference.getCount());

		Path directory = Files.createTempDirectory("safetensors");
		Files.copy(file.toPath(), directory.resolve("model.safetensors"));
		StateDictionary weights = new StateDictionary(directory.toString());
		Assert.assertArrayEquals(new double[] { 0.375, -1024.5 }, weights.get("d").toArray(), 0.0);
	}

	/**
	 * An {@code I32} tensor holding negative values, zero and the extremes of the type reads back
	 * exactly through the mapped (deferred) collection: every {@code int32} is exact in a double.
	 */
	@Test(timeout = 60000)
	public void readsI32Exactly() throws IOException {
		File file = writeFile("{\"ids\":{\"dtype\":\"I32\",\"shape\":[4],\"data_offsets\":[0,16]}}",
				intBytes(-7, 0, Integer.MIN_VALUE, Integer.MAX_VALUE));

		SafetensorsReference reference = SafetensorsReference.locate(file).get("ids");
		Assert.assertEquals(NumberSystem.I32, reference.getEncoding());

		PackedCollection mapped = CollectionEncoder.decode(reference, file, false);
		Assert.assertEquals("PROTOBUF",
				mapped.getRootDelegate().getMem().getProvider().getName());
		Assert.assertArrayEquals(new double[] { -7, 0, Integer.MIN_VALUE, Integer.MAX_VALUE },
				mapped.toArray(), 0.0);
	}

	/**
	 * A {@code U8} tensor reads back as the values of its bytes, 0 to 255: the upper half of the
	 * range is not read as negative numbers. The values are the same whether they are read from the
	 * file or copied into allocated memory.
	 */
	@Test(timeout = 60000)
	public void readsU8AsUnsigned() throws IOException {
		File file = writeU8();
		SafetensorsReference reference = SafetensorsReference.locate(file).get("bytes");
		Assert.assertEquals(NumberSystem.U8, reference.getEncoding());
		Assert.assertEquals(6, reference.getCount());

		for (boolean materialize : new boolean[] { false, true }) {
			PackedCollection bytes = CollectionEncoder.decode(reference, file, materialize);
			Assert.assertEquals(2, bytes.getShape().length(0));
			Assert.assertEquals(3, bytes.getShape().length(1));
			Assert.assertArrayEquals(U8_VALUES, bytes.toArray(), 0.0);
		}
	}

	/**
	 * A {@code U8} tensor loaded with a checkpoint and saved in the project's own format is stored
	 * as integers and reads back unchanged.
	 */
	@Test(timeout = 60000)
	public void u8SurvivesSaving() throws IOException {
		Path directory = Files.createTempDirectory("safetensors");
		Files.copy(writeU8().toPath(), directory.resolve("model.safetensors"));
		StateDictionary weights = new StateDictionary(directory.toString());
		Assert.assertArrayEquals(U8_VALUES, weights.get("bytes").toArray(), 0.0);

		Path saved = Files.createTempDirectory("protobuf");
		weights.save(saved.resolve("weights.pb"));
		Assert.assertArrayEquals(U8_VALUES,
				new StateDictionary(saved.toString()).get("bytes").toArray(), 0.0);
	}

	/** A {@code U8} tensor whose range is longer than one byte per value is rejected. */
	@Test(timeout = 60000)
	public void rejectsU8RangeNotMatchingShape() throws IOException {
		assertRejected("{\"b\":{\"dtype\":\"U8\",\"shape\":[2],\"data_offsets\":[0,8]}}", 8, "occupy 2");
	}

	/**
	 * Writes a file holding {@link #U8_VALUES} as a {@code [2, 3]} tensor of unsigned bytes.
	 *
	 * @return the file
	 */
	private File writeU8() throws IOException {
		byte[] data = new byte[U8_VALUES.length];
		for (int i = 0; i < data.length; i++) data[i] = (byte) U8_VALUES[i];
		return writeFile("{\"bytes\":{\"dtype\":\"U8\",\"shape\":[2,3],\"data_offsets\":[0,6]}}", data);
	}

	/**
	 * An {@code I64} tensor holding values past 2<sup>31</sup> and up to &plusmn;2<sup>53</sup> reads
	 * back exactly: these are the largest integers a double represents without loss.
	 */
	@Test(timeout = 60000)
	public void readsI64Exactly() throws IOException {
		File file = writeFile("{\"ids\":{\"dtype\":\"I64\",\"shape\":[4],\"data_offsets\":[0,32]}}",
				longBytes(-(1L << 40), 1L << 35, NumberSystem.MAX_EXACT_INTEGER,
						-NumberSystem.MAX_EXACT_INTEGER));

		SafetensorsReference reference = SafetensorsReference.locate(file).get("ids");
		Assert.assertEquals(NumberSystem.I64, reference.getEncoding());

		PackedCollection mapped = CollectionEncoder.decode(reference, file, false);
		Assert.assertArrayEquals(new double[] { -(1L << 40), 1L << 35, 1L << 53, -(1L << 53) },
				mapped.toArray(), 0.0);
	}

	/**
	 * An {@code I64} value past 2<sup>53</sup> cannot be represented exactly as a double and is
	 * rejected when it is read, rather than silently rounded to a nearby value.
	 */
	@Test(timeout = 60000)
	public void rejectsI64BeyondExactDouble() throws IOException {
		long tooLarge = NumberSystem.MAX_EXACT_INTEGER + 1;
		File file = writeFile("{\"ids\":{\"dtype\":\"I64\",\"shape\":[1],\"data_offsets\":[0,8]}}",
				longBytes(tooLarge));

		SafetensorsReference reference = SafetensorsReference.locate(file).get("ids");
		PackedCollection mapped = CollectionEncoder.decode(reference, file, false);

		try {
			mapped.toDouble(0);
			Assert.fail("An I64 value past 2^53 should be rejected when read");
		} catch (ArithmeticException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(String.valueOf(tooLarge)));
		}
	}

	/**
	 * Copying integer tensors (with values below 2<sup>24</sup>) into allocated memory gives the
	 * same values as reading the file, so the result holds on any backend.
	 */
	@Test(timeout = 60000)
	public void materializedIntegerValuesMatchMapped() throws IOException {
		File i32 = writeFile("{\"ids\":{\"dtype\":\"I32\",\"shape\":[3],\"data_offsets\":[0,12]}}",
				intBytes(-5, 100, 16_000_000));
		SafetensorsReference r32 = SafetensorsReference.locate(i32).get("ids");
		Assert.assertArrayEquals(CollectionEncoder.decode(r32, i32, false).toArray(),
				CollectionEncoder.decode(r32, i32, true).toArray(), 0.0);

		File i64 = writeFile("{\"ids\":{\"dtype\":\"I64\",\"shape\":[3],\"data_offsets\":[0,24]}}",
				longBytes(-5, 100, 16_000_000));
		SafetensorsReference r64 = SafetensorsReference.locate(i64).get("ids");
		Assert.assertArrayEquals(CollectionEncoder.decode(r64, i64, false).toArray(),
				CollectionEncoder.decode(r64, i64, true).toArray(), 0.0);
	}

	/** An integer tensor whose byte range does not match its shape and element width is rejected. */
	@Test(timeout = 60000)
	public void rejectsIntegerRangeNotMatchingShape() throws IOException {
		assertRejected("{\"ids\":{\"dtype\":\"I32\",\"shape\":[2],\"data_offsets\":[0,12]}}", 12, "occupy 8");
		assertRejected("{\"ids\":{\"dtype\":\"I64\",\"shape\":[2],\"data_offsets\":[0,12]}}", 12, "occupy 16");
	}

	/**
	 * A dictionary loaded from a safetensors file with an {@code I32} tensor is saved and reloaded,
	 * and the entry is still an {@code sfixed32} payload holding the same values. The save uses the
	 * default FP32 precision, which the integer source must override: the chosen value
	 * 2<sup>24</sup>&nbsp;+&nbsp;1 is not representable in FP32, so a save that ignored the integer
	 * source would read back as 2<sup>24</sup> instead.
	 */
	@Test(timeout = 60000)
	public void stateDictionaryKeepsIntegerPayloadThroughSave() throws IOException {
		int inexactInFloat = (1 << 24) + 1;
		Path checkpoint = Files.createTempDirectory("safetensors");
		Files.copy(writeFile("{\"ids\":{\"dtype\":\"I32\",\"shape\":[4],\"data_offsets\":[0,16]}}",
						intBytes(-7, 0, 100, inexactInFloat)).toPath(),
				checkpoint.resolve("model.safetensors"));

		double[] expected;
		Path saved = Files.createTempDirectory("protobuf").resolve("weights.pb");
		StateDictionary loaded = new StateDictionary(checkpoint.toString());
		try {
			expected = loaded.get("ids").toArray();
			loaded.save(saved);
		} finally {
			loaded.destroy();
		}

		Collections.CollectionData data = Collections.CollectionLibraryData
				.parseFrom(Files.readAllBytes(saved)).getCollections(0).getCollection();
		Assert.assertEquals("the integer source overrides the FP32 precision argument",
				4, data.getDataI32Count());
		Assert.assertEquals(0, data.getData32Count());
		Assert.assertEquals(0, data.getDataCount());

		StateDictionary reloaded = new StateDictionary(saved.getParent().toString());
		try {
			Assert.assertArrayEquals(expected, reloaded.get("ids").toArray(), 0.0);
			Assert.assertEquals(inexactInFloat, reloaded.get("ids").toDouble(3), 0.0);
		} finally {
			reloaded.destroy();
		}
	}

	/**
	 * A {@link StateDictionary#group(String) group} carries the integer source encoding of the
	 * entries it exposes, so saving the group keeps those entries integer payloads. The chosen value
	 * 2<sup>24</sup>&nbsp;+&nbsp;1 is not representable in FP32, so a save that dropped the group's
	 * encoding and fell back to the default precision would read back as 2<sup>24</sup> instead.
	 */
	@Test(timeout = 60000)
	public void groupKeepsIntegerPayloadThroughSave() throws IOException {
		int inexactInFloat = (1 << 24) + 1;
		Path checkpoint = Files.createTempDirectory("safetensors");
		Files.copy(writeFile("{\"model.ids\":{\"dtype\":\"I32\",\"shape\":[4],\"data_offsets\":[0,16]}}",
						intBytes(-7, 0, 100, inexactInFloat)).toPath(),
				checkpoint.resolve("model.safetensors"));

		double[] expected;
		Path saved = Files.createTempDirectory("protobuf").resolve("weights.pb");
		StateDictionary loaded = new StateDictionary(checkpoint.toString());
		try {
			StateDictionary group = loaded.group("model");
			expected = group.get("ids").toArray();
			group.save(saved);
		} finally {
			loaded.destroy();
		}

		Collections.CollectionData data = Collections.CollectionLibraryData
				.parseFrom(Files.readAllBytes(saved)).getCollections(0).getCollection();
		Assert.assertEquals("the group preserves the integer source encoding",
				4, data.getDataI32Count());
		Assert.assertEquals(0, data.getData32Count());
		Assert.assertEquals(0, data.getDataCount());

		StateDictionary reloaded = new StateDictionary(saved.getParent().toString());
		try {
			Assert.assertArrayEquals(expected, reloaded.get("ids").toArray(), 0.0);
			Assert.assertEquals(inexactInFloat, reloaded.get("ids").toDouble(3), 0.0);
		} finally {
			reloaded.destroy();
		}
	}

	/**
	 * Two tensors whose byte ranges overlap are rejected, so the same bytes are never exposed as
	 * two different weights; this includes two names given the very same range.
	 */
	@Test(timeout = 60000)
	public void rejectsOverlappingRanges() throws IOException {
		assertRejected("{\"a\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]},"
				+ "\"b\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[2,6]}}", 6, "overlap a");
		assertRejected("{\"a\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]},"
				+ "\"b\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", 4, "overlap");
		assertRejected("{\"a\":{\"dtype\":\"F32\",\"shape\":[2],\"data_offsets\":[0,8]},"
				+ "\"e\":{\"dtype\":\"F32\",\"shape\":[0],\"data_offsets\":[4,4]}}", 8, "4..4, which overlap a");
	}

	/** Bytes between two tensors that belong to neither are rejected. */
	@Test(timeout = 60000)
	public void rejectsGapBetweenRanges() throws IOException {
		assertRejected("{\"a\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]},"
				+ "\"b\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[8,12]}}", 12, "bytes 4..8");
		assertRejected("{\"b\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[4,8]}}", 8, "bytes 0..4");
	}

	/** Tensor data that continues past the last tensor is rejected. */
	@Test(timeout = 60000)
	public void rejectsTrailingBytes() throws IOException {
		assertRejected("{\"a\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", 5, "bytes 4..5");
		assertRejected("{\"__metadata__\":{}}", 1, "bytes 0..1");
	}

	/**
	 * Ranges that tile the data are accepted whatever order the header lists them in, and the
	 * tensors keep the header's order.
	 */
	@Test(timeout = 60000)
	public void acceptsTiledRangesInAnyOrder() throws IOException {
		Map<String, SafetensorsReference> tensors = SafetensorsReference.locate(writeFile("{"
				+ "\"second\":{\"dtype\":\"F32\",\"shape\":[2],\"data_offsets\":[4,12]},"
				+ "\"empty\":{\"dtype\":\"F32\",\"shape\":[0],\"data_offsets\":[4,4]},"
				+ "\"first\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", 12));
		Assert.assertEquals(List.of("second", "first"), List.copyOf(tensors.keySet()));
		Assert.assertEquals(2, tensors.get("second").getCount());
		Assert.assertEquals(1, tensors.get("first").getCount());
	}

	/** A header listing no tensors is accepted when there is no tensor data. */
	@Test(timeout = 60000)
	public void acceptsHeaderWithNoTensors() throws IOException {
		Assert.assertTrue(SafetensorsReference.locate(writeFile("{\"__metadata__\":{}}", 0)).isEmpty());
	}

	/**
	 * The metadata of a header is read as strings, in the order the header lists them, and is not
	 * mistaken for a tensor.
	 */
	@Test(timeout = 60000)
	public void readsMetadataInHeaderOrder() throws IOException {
		File file = writeFile("{\"__metadata__\":{\"zeta\":\"1\",\"alpha\":\"{\\\"rank\\\": 4}\",\"empty\":\"\"},"
				+ "\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", 4);

		Map<String, String> metadata = SafetensorsReference.metadata(file);
		Assert.assertEquals(List.of("zeta", "alpha", "empty"), List.copyOf(metadata.keySet()));
		Assert.assertEquals("1", metadata.get("zeta"));
		Assert.assertEquals("{\"rank\": 4}", metadata.get("alpha"));
		Assert.assertEquals("", metadata.get("empty"));
		Assert.assertEquals(List.of("w"), List.copyOf(SafetensorsReference.locate(file).keySet()));
	}

	/** A header without metadata, or with an empty metadata object, has no metadata entries. */
	@Test(timeout = 60000)
	public void readsAbsentMetadataAsEmpty() throws IOException {
		Assert.assertTrue(SafetensorsReference.metadata(
				writeFile("{\"w\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", 4)).isEmpty());
		Assert.assertTrue(SafetensorsReference.metadata(writeFile("{\"__metadata__\":{}}", 0)).isEmpty());
	}

	/** Metadata that is not an object of strings, or a header that is not an object, is rejected. */
	@Test(timeout = 60000)
	public void rejectsMalformedMetadata() throws IOException {
		assertMetadataRejected("{\"__metadata__\":[\"a\"]}", "is not a JSON object");
		assertMetadataRejected("{\"__metadata__\":\"text\"}", "is not a JSON object");
		assertMetadataRejected("{\"__metadata__\":{\"rank\":4}}", "The metadata entry rank");
		assertMetadataRejected("{\"__metadata__\":{\"config\":{\"rank\":\"4\"}}}", "The metadata entry config");
		assertMetadataRejected("{\"__metadata__\":{\"missing\":null}}", "The metadata entry missing");
		assertMetadataRejected("[1,2,3]", "not a JSON object");
	}

	/** The tensors of every shard in a checkpoint directory are read into one dictionary. */
	@Test(timeout = 60000)
	public void readsEveryShard() throws IOException {
		Path directory = writeShards(
				"{\"a\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", 1.5f,
				"{\"b\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", -2.0f);

		StateDictionary weights = new StateDictionary(directory.toString());
		Assert.assertEquals(2, weights.size());
		Assert.assertArrayEquals(new double[] { 1.5 }, weights.get("a").toArray(), 0.0);
		Assert.assertArrayEquals(new double[] { -2.0 }, weights.get("b").toArray(), 0.0);
	}

	/**
	 * A tensor defined by two shards is rejected, naming both, rather than letting the order the
	 * shards happen to be read in decide which definition is kept; this holds whether or not the
	 * two definitions agree.
	 */
	@Test(timeout = 60000)
	public void rejectsTensorDefinedByTwoShards() throws IOException {
		String header = "{\"a\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}";

		for (float second : new float[] { 3.0f, 1.5f }) {
			Path directory = writeShards(header, 1.5f, header, second);
			try {
				new StateDictionary(directory.toString());
				Assert.fail("A tensor defined by two shards should be rejected");
			} catch (IllegalArgumentException e) {
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("The tensor a is defined by both"));
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("model-00001-of-00002.safetensors"));
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("model-00002-of-00002.safetensors"));
			}
		}
	}

	/**
	 * A checkpoint that fails to load part way through releases the shards it had already mapped:
	 * the dictionary is never returned to a caller who could destroy it, so nothing else would.
	 * This holds whether the later shard is rejected for redefining a tensor or for being malformed.
	 */
	@Test(timeout = 60000)
	public void failedLoadReleasesMappedShards() throws IOException {
		String first = "{\"a\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}";
		String[] seconds = {
				first,
				"{\"b\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,8]}}"
		};

		for (String second : seconds) {
			Path directory = writeShards(first, 1.5f, second, 3.0f);
			int mapped = FileMapping.getMappedFileCount();
			try {
				new StateDictionary(directory.toString());
				Assert.fail("The second shard should be rejected");
			} catch (IllegalArgumentException e) {
				Assert.assertEquals(e.getMessage(), mapped, FileMapping.getMappedFileCount());
			}
		}
	}

	/** Destroying a dictionary read from shards releases every shard it mapped. */
	@Test(timeout = 60000)
	public void destroyReleasesMappedShards() throws IOException {
		Path directory = writeShards(
				"{\"a\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", 1.5f,
				"{\"b\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", -2.0f);

		int mapped = FileMapping.getMappedFileCount();
		StateDictionary weights = new StateDictionary(directory.toString());
		Assert.assertEquals(mapped + 2, FileMapping.getMappedFileCount());
		weights.destroy();
		Assert.assertEquals(mapped, FileMapping.getMappedFileCount());
	}

	/**
	 * Memory over values that lie outside the file they are read from is not created, and the
	 * reader of the file's mapping obtained for it is released rather than left holding the
	 * mapping with nothing able to release it. The reference is located in a file holding two
	 * values and then read against a file holding one, as when a shard is truncated or replaced.
	 */
	@Test(timeout = 60000)
	public void valuesOutsideTheFileReleaseTheMapping() throws IOException {
		File located = writeFile("{\"t\":{\"dtype\":\"F32\",\"shape\":[2],\"data_offsets\":[0,8]}}", 8);
		File shorter = writeFile("{\"t\":{\"dtype\":\"F32\",\"shape\":[1],\"data_offsets\":[0,4]}}", 4);
		SafetensorsReference reference = SafetensorsReference.locate(located).get("t");
		Assert.assertTrue(reference.getValueOffset() + reference.getValueLength() > shorter.length());

		int mapped = FileMapping.getMappedFileCount();
		try {
			CollectionDataMemoryProvider.getInstance().allocate(reference, shorter);
			Assert.fail("Values beyond the end of the file should be rejected");
		} catch (IndexOutOfBoundsException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("is outside"));
		}

		Assert.assertEquals(mapped, FileMapping.getMappedFileCount());
	}

	/**
	 * Writes a checkpoint directory of two single-value shards, named as a published sharded
	 * checkpoint names them.
	 *
	 * @param firstHeader  the JSON header of the first shard
	 * @param firstValue   the single F32 value of the first shard
	 * @param secondHeader the JSON header of the second shard
	 * @param secondValue  the single F32 value of the second shard
	 * @return the checkpoint directory
	 */
	private Path writeShards(String firstHeader, float firstValue,
							 String secondHeader, float secondValue) throws IOException {
		Path directory = Files.createTempDirectory("safetensors");
		Files.copy(writeFile(firstHeader, floatBytes(firstValue)).toPath(),
				directory.resolve("model-00001-of-00002.safetensors"));
		Files.copy(writeFile(secondHeader, floatBytes(secondValue)).toPath(),
				directory.resolve("model-00002-of-00002.safetensors"));
		return directory;
	}

	/**
	 * Encodes a single value as little-endian F32 tensor data.
	 *
	 * @param value the value
	 * @return its four bytes
	 */
	private byte[] floatBytes(float value) {
		return ByteBuffer.allocate(Float.BYTES).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array();
	}

	/**
	 * Encodes the given values as little-endian {@code I32} tensor data.
	 *
	 * @param values the values
	 * @return their bytes
	 */
	private byte[] intBytes(int... values) {
		ByteBuffer bytes = ByteBuffer.allocate(values.length * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
		for (int value : values) bytes.putInt(value);
		return bytes.array();
	}

	/**
	 * Encodes the given values as little-endian {@code I64} tensor data.
	 *
	 * @param values the values
	 * @return their bytes
	 */
	private byte[] longBytes(long... values) {
		ByteBuffer bytes = ByteBuffer.allocate(values.length * Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
		for (long value : values) bytes.putLong(value);
		return bytes.array();
	}

	/**
	 * Writes a safetensors file with the given header followed by {@code dataBytes} zero bytes of
	 * tensor data.
	 *
	 * @param header    the JSON header
	 * @param dataBytes number of bytes of tensor data after the header
	 * @return the file
	 */
	private File writeFile(String header, int dataBytes) throws IOException {
		return writeFile(header, new byte[dataBytes]);
	}

	/**
	 * Writes a safetensors file with the given header followed by the given tensor data.
	 *
	 * @param header the JSON header
	 * @param data   the tensor data after the header
	 * @return the file
	 */
	private File writeFile(String header, byte[] data) throws IOException {
		byte[] headerBytes = header.getBytes(StandardCharsets.UTF_8);
		ByteBuffer bytes = ByteBuffer.allocate(Long.BYTES + headerBytes.length + data.length)
				.order(ByteOrder.LITTLE_ENDIAN);
		bytes.putLong(headerBytes.length).put(headerBytes).put(data);

		Path file = Files.createTempFile("tensors", ".safetensors");
		Files.write(file, bytes.array());
		return file.toFile();
	}

	/**
	 * Asserts that locating the tensors of a file with the given header fails, and that the
	 * failure mentions {@code expected}.
	 *
	 * @param header    the JSON header
	 * @param dataBytes number of bytes of tensor data after the header
	 * @param expected  text the failure message must contain
	 */
	private void assertRejected(String header, int dataBytes, String expected) throws IOException {
		File file = writeFile(header, dataBytes);
		try {
			SafetensorsReference.locate(file);
			Assert.fail("The header " + header + " should be rejected");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(expected));
		}
	}

	/**
	 * Asserts that reading the metadata of a file with the given header and no tensor data fails,
	 * and that the failure names the problem.
	 *
	 * @param header   the JSON header
	 * @param expected text the failure message must contain
	 */
	private void assertMetadataRejected(String header, String expected) throws IOException {
		File file = writeFile(header, 0);
		try {
			SafetensorsReference.metadata(file);
			Assert.fail("The metadata of " + header + " should be rejected");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(expected));
		}
	}
}
