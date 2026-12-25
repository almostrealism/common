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

import org.almostrealism.io.Bits;
import org.almostrealism.persist.assets.GgufFile;
import org.almostrealism.persist.assets.GgufValueType;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A GGUF file built in a test, for tests only: the reader is exercised against files written byte
 * by byte in the layout of the GGUF specification, valid ones and ones broken in exactly one way.
 * No model file is committed or downloaded.
 *
 * <p>Every structural value can be overridden, so a test can write a count, a length, a version, an
 * offset or a type that a well-formed file never holds. Metadata pairs are encoded as they are
 * added; tensors are laid out at aligned offsets in the order they are added unless a test gives an
 * offset explicitly.</p>
 */
public class GgufTestFile {
	/** The magic bytes written. */
	private byte[] magic = GgufFile.MAGIC;

	/** The version written. */
	private long version = 3;

	/** The alignment tensors are laid out at; the file declares it only if {@link #alignment} is called. */
	private int alignment = GgufFile.DEFAULT_ALIGNMENT;

	/** The encoded metadata pairs. */
	private final ByteArrayOutputStream pairs = new ByteArrayOutputStream();

	/** The number of metadata pairs added. */
	private long pairCount;

	/** The metadata count written in place of {@link #pairCount}, if set. */
	private Long declaredPairCount;

	/** The tensors added. */
	private final List<Tensor> tensors = new ArrayList<>();

	/** The tensor count written in place of the number of tensors, if set. */
	private Long declaredTensorCount;

	/** The number of bytes removed from the end of the file. */
	private int truncate;

	/**
	 * A tensor to be written.
	 *
	 * @param name       the name's bytes
	 * @param dimensions the dimensions, fastest-varying first
	 * @param type       the ggml type code
	 * @param data       the data
	 * @param offset     the offset to declare, or {@code null} to lay the tensor out after the previous one
	 */
	private record Tensor(byte[] name, long[] dimensions, long type, byte[] data, Long offset) { }

	/** Sets the magic bytes. */
	public GgufTestFile magic(byte[] magic) { this.magic = magic; return this; }

	/** Sets the version, which may be any 32-bit pattern. */
	public GgufTestFile version(long version) { this.version = version; return this; }

	/** Overrides the declared metadata count. */
	public GgufTestFile declarePairCount(long count) { this.declaredPairCount = count; return this; }

	/** Overrides the declared tensor count. */
	public GgufTestFile declareTensorCount(long count) { this.declaredTensorCount = count; return this; }

	/** Removes bytes from the end of the written file. */
	public GgufTestFile truncate(int bytes) { this.truncate = bytes; return this; }

	/**
	 * Declares the alignment as {@code general.alignment} and lays tensors out at it.
	 *
	 * @param alignment the alignment
	 * @return this file
	 */
	public GgufTestFile alignment(int alignment) {
		this.alignment = alignment;
		return uint32("general.alignment", alignment);
	}

	/**
	 * Adds a metadata pair whose value is already encoded.
	 *
	 * @param key   the key
	 * @param type  the value type code, which need not be a valid one
	 * @param value the encoded value
	 * @return this file
	 */
	public GgufTestFile pair(String key, long type, byte[] value) {
		writeString(pairs, key.getBytes(StandardCharsets.UTF_8));
		pairs.writeBytes(le(4).putInt((int) type).array());
		pairs.writeBytes(value);
		pairCount++;
		return this;
	}

	/** Adds a {@code uint32} pair. */
	public GgufTestFile uint32(String key, long value) {
		return pair(key, GgufValueType.UINT32.getCode(), le(4).putInt((int) value).array());
	}

	/** Adds a {@code uint64} pair. */
	public GgufTestFile uint64(String key, long value) {
		return pair(key, GgufValueType.UINT64.getCode(), le(8).putLong(value).array());
	}

	/** Adds an {@code int32} pair. */
	public GgufTestFile int32(String key, int value) {
		return pair(key, GgufValueType.INT32.getCode(), le(4).putInt(value).array());
	}

	/** Adds a {@code float32} pair. */
	public GgufTestFile float32(String key, float value) {
		return pair(key, GgufValueType.FLOAT32.getCode(), le(4).putFloat(value).array());
	}

	/** Adds a {@code bool} pair holding the given byte, which may be other than 0 or 1. */
	public GgufTestFile bool(String key, int value) {
		return pair(key, GgufValueType.BOOL.getCode(), new byte[] { (byte) value });
	}

	/** Adds a {@code string} pair. */
	public GgufTestFile string(String key, String value) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		writeString(out, value.getBytes(StandardCharsets.UTF_8));
		return pair(key, GgufValueType.STRING.getCode(), out.toByteArray());
	}

	/** Adds an array-of-strings pair. */
	public GgufTestFile strings(String key, List<String> values) {
		ByteArrayOutputStream out = arrayHeader(GgufValueType.STRING, values.size());
		values.forEach(v -> writeString(out, v.getBytes(StandardCharsets.UTF_8)));
		return pair(key, GgufValueType.ARRAY.getCode(), out.toByteArray());
	}

	/** Adds an array-of-{@code float32} pair. */
	public GgufTestFile floats(String key, float... values) {
		ByteArrayOutputStream out = arrayHeader(GgufValueType.FLOAT32, values.length);
		for (float v : values) out.writeBytes(le(4).putFloat(v).array());
		return pair(key, GgufValueType.ARRAY.getCode(), out.toByteArray());
	}

	/** Adds an array-of-{@code int32} pair. */
	public GgufTestFile ints(String key, int... values) {
		ByteArrayOutputStream out = arrayHeader(GgufValueType.INT32, values.length);
		for (int v : values) out.writeBytes(le(4).putInt(v).array());
		return pair(key, GgufValueType.ARRAY.getCode(), out.toByteArray());
	}

	/**
	 * Encodes the header of an array value: its element type and count.
	 *
	 * @param type  the element type
	 * @param count the element count
	 * @return a stream holding the header, to which the elements are appended
	 */
	public static ByteArrayOutputStream arrayHeader(GgufValueType type, long count) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(le(4).putInt(type.getCode()).array());
		out.writeBytes(le(8).putLong(count).array());
		return out;
	}

	/**
	 * Adds a tensor laid out after the previous one.
	 *
	 * @param name       the name
	 * @param dimensions the dimensions, fastest-varying first
	 * @param type       the ggml type code
	 * @param data       the data
	 * @return this file
	 */
	public GgufTestFile tensor(String name, long[] dimensions, long type, byte[] data) {
		return tensor(name.getBytes(StandardCharsets.UTF_8), dimensions, type, data, null);
	}

	/**
	 * Adds a tensor with every field given explicitly.
	 *
	 * @param name       the name's bytes
	 * @param dimensions the dimensions, fastest-varying first
	 * @param type       the ggml type code
	 * @param data       the data
	 * @param offset     the offset to declare, or {@code null} to lay the tensor out after the previous one
	 * @return this file
	 */
	public GgufTestFile tensor(byte[] name, long[] dimensions, long type, byte[] data, Long offset) {
		tensors.add(new Tensor(name, dimensions, type, data, offset));
		return this;
	}

	/**
	 * Returns the file's bytes.
	 *
	 * @return the bytes
	 */
	public byte[] toByteArray() {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try {
			write(out);
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
		byte[] bytes = out.toByteArray();
		return Arrays.copyOf(bytes, bytes.length - truncate);
	}

	/**
	 * Writes the file into a new directory.
	 *
	 * @param name the file's name
	 * @return the directory
	 * @throws IOException if the file cannot be written
	 */
	public Path writeDirectory(String name) throws IOException {
		Path directory = Files.createTempDirectory("gguf");
		Files.write(directory.resolve(name), toByteArray());
		return directory;
	}

	/**
	 * Writes the file as {@code model.gguf} in a new directory, without holding it in memory
	 * twice, which matters for a file the size of a small model.
	 *
	 * @return the file
	 * @throws IOException if the file cannot be written
	 */
	public Path writeFile() throws IOException {
		Path file = Files.createTempDirectory("gguf").resolve("model.gguf");
		try (OutputStream out = Files.newOutputStream(file)) {
			write(out);
		}
		return file;
	}

	/**
	 * Writes the header, the metadata, the descriptors, the padding and the data.
	 *
	 * @param out where to write
	 * @throws IOException if writing fails
	 */
	private void write(OutputStream out) throws IOException {
		ByteArrayOutputStream header = new ByteArrayOutputStream();
		header.writeBytes(magic);
		header.writeBytes(le(4).putInt((int) version).array());
		header.writeBytes(le(8).putLong(declaredTensorCount == null ? tensors.size() : declaredTensorCount).array());
		header.writeBytes(le(8).putLong(declaredPairCount == null ? pairCount : declaredPairCount).array());
		header.writeBytes(pairs.toByteArray());

		List<Long> offsets = new ArrayList<>();
		long next = 0;
		for (Tensor tensor : tensors) {
			long offset = tensor.offset() == null ? next : tensor.offset();
			offsets.add(offset);
			next = Math.max(next, align(offset + tensor.data().length));

			writeString(header, tensor.name());
			header.writeBytes(le(4).putInt(tensor.dimensions().length).array());
			for (long d : tensor.dimensions()) header.writeBytes(le(8).putLong(d).array());
			header.writeBytes(le(4).putInt((int) tensor.type()).array());
			header.writeBytes(le(8).putLong(offset).array());
		}

		byte[] head = header.toByteArray();
		out.write(head);
		if (tensors.isEmpty()) return;

		out.write(new byte[(int) (align(head.length) - head.length)]);
		long written = 0;
		for (int i = 0; i < tensors.size(); i++) {
			long offset = offsets.get(i);
			if (offset < written || offset > (1L << 31)) continue;
			out.write(new byte[(int) (offset - written)]);
			out.write(tensors.get(i).data());
			written = offset + tensors.get(i).data().length;
		}
		out.write(new byte[(int) (align(written) - written)]);
	}

	/**
	 * Rounds a position up to the alignment.
	 *
	 * @param position the position
	 * @return the aligned position
	 */
	private long align(long position) {
		return position + (alignment - position % alignment) % alignment;
	}

	/**
	 * Writes a GGUF string: its length and its bytes.
	 *
	 * @param out   where to write
	 * @param bytes the string's bytes
	 */
	private static void writeString(ByteArrayOutputStream out, byte[] bytes) {
		out.writeBytes(le(8).putLong(bytes.length).array());
		out.writeBytes(bytes);
	}

	/**
	 * Encodes values as little-endian single-precision floats, the layout of an {@code F32} tensor.
	 *
	 * @param values the values
	 * @return their bytes
	 */
	public static byte[] f32(float... values) {
		ByteBuffer buffer = le(4 * values.length);
		for (float v : values) buffer.putFloat(v);
		return buffer.array();
	}

	/**
	 * Encodes values as little-endian half-precision floats, the layout of an {@code F16} tensor
	 * and of the scales of most quantised blocks.
	 *
	 * @param values the values
	 * @return their bytes
	 */
	public static byte[] f16(float... values) {
		ByteBuffer buffer = le(2 * values.length);
		for (float v : values) buffer.putShort(Bits.floatToFloat16(v));
		return buffer.array();
	}

	/**
	 * Encodes values as little-endian brain floats, the upper halves of their single-precision
	 * bit patterns, the layout of a {@code BF16} tensor.
	 *
	 * @param values the values
	 * @return their bytes
	 */
	public static byte[] bf16(float... values) {
		ByteBuffer buffer = le(2 * values.length);
		for (float v : values) buffer.putShort((short) (Float.floatToIntBits(v) >>> 16));
		return buffer.array();
	}

	/**
	 * Returns a little-endian buffer of the given size.
	 *
	 * @param size the size
	 * @return the buffer
	 */
	public static ByteBuffer le(int size) {
		return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
	}
}
