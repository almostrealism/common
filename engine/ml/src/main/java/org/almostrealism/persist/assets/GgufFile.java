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

package org.almostrealism.persist.assets;

import org.almostrealism.collect.PackedCollection;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A GGUF model file, located but not read: its header, its typed metadata, and a descriptor of
 * each tensor, with every tensor's data left in the file until something reads it.
 *
 * <p>GGUF is the container of the GGML family that published quantised language models are
 * distributed in (the specification is {@code docs/gguf.md} in the ggml repository). Its layout:
 * the magic bytes {@code GGUF}, a {@code uint32} version, a {@code uint64} tensor count and a
 * {@code uint64} metadata count; that many typed key-value pairs; that many tensor descriptors;
 * padding to the file's alignment; and the tensor data, each tensor at an aligned offset relative
 * to the start of that data. Only versions 2 and 3 are read: version 1 stored counts as
 * {@code uint32} and the reference reader ({@code src/gguf.cpp}) no longer accepts it. The
 * older GGML, GGMF and GGJT formats that GGUF replaced are not read at all.</p>
 *
 * <p>A model file is untrusted input. Every length, count, offset and dimension read from it is
 * validated before it is used to allocate, seek or index, and every failure is an
 * {@link IllegalArgumentException} naming the file and what is wrong with it. Reading is bounded:
 * the header, metadata and descriptors are read sequentially through a small buffer, no more than
 * {@link #MAX_HEADER_BYTES} of them, and the tensor data is never read here at all.</p>
 *
 * <p>Only little-endian files are read. The specification allows big-endian files but gives no way
 * to recognise one; like the reference reader, this one recognises the byte-swapped version number
 * a big-endian file presents and rejects it with a message that says so.</p>
 */
public class GgufFile {
	/** The magic bytes every GGUF file begins with. */
	public static final byte[] MAGIC = { 'G', 'G', 'U', 'F' };

	/** The oldest version read: version 1 stored counts as {@code uint32}. */
	public static final int MIN_VERSION = 2;

	/** The newest version read, the one the specification describes. */
	public static final int MAX_VERSION = 3;

	/** The alignment the specification says to assume when {@code general.alignment} is absent. */
	public static final int DEFAULT_ALIGNMENT = 32;

	/** The most dimensions a tensor has ({@code GGML_MAX_DIMS} in {@code include/ggml.h}). */
	public static final int MAX_DIMENSIONS = 4;

	/** The longest tensor name the specification allows, in bytes. */
	public static final int MAX_TENSOR_NAME_BYTES = 64;

	/** The longest metadata key the specification allows, in bytes. */
	public static final int MAX_KEY_BYTES = 65535;

	/**
	 * The most bytes of header, metadata and tensor descriptors this reader will read. This is not
	 * a limit of the format; it bounds what an untrusted file can make the reader hold on the Java
	 * heap. Published models' metadata, vocabulary included, is a few tens of megabytes.
	 */
	public static final long MAX_HEADER_BYTES = 1L << 30;

	/**
	 * The most array elements, across all metadata, this reader will hold. A vocabulary has at
	 * most a few hundred thousand tokens; this bounds the per-element heap overhead an untrusted
	 * file can cause, which {@link #MAX_HEADER_BYTES} alone does not, since a string element costs
	 * more on the heap than its eight-byte length prefix costs in the file.
	 */
	public static final long MAX_METADATA_ELEMENTS = 1L << 26;

	/** The deepest nesting of metadata arrays this reader will follow. */
	public static final int MAX_ARRAY_DEPTH = 8;

	/** The fewest bytes a metadata pair occupies: a key length, one key byte, a type and one value byte. */
	private static final int MIN_PAIR_BYTES = 8 + 1 + 4 + 1;

	/** The fewest bytes a tensor descriptor occupies: a name length, a dimension count, a type and an offset. */
	private static final int MIN_DESCRIPTOR_BYTES = 8 + 4 + 4 + 8;

	/** The file. */
	private final File file;

	/** The format version. */
	private final int version;

	/** The typed metadata. */
	private final GgufMetadata metadata;

	/** The alignment of the data section and of each tensor's data within it. */
	private final int alignment;

	/** Byte position where the data section begins. */
	private final long dataStart;

	/** The tensor descriptors by name, in the order the file lists them. */
	private final Map<String, GgufTensorInfo> tensors;

	/**
	 * Creates a located file.
	 *
	 * @param file      the file
	 * @param version   the format version
	 * @param metadata  the typed metadata
	 * @param alignment the data alignment
	 * @param dataStart byte position where the data section begins
	 * @param tensors   the tensor descriptors by name
	 */
	private GgufFile(File file, int version, GgufMetadata metadata, int alignment,
					 long dataStart, Map<String, GgufTensorInfo> tensors) {
		this.file = file;
		this.version = version;
		this.metadata = metadata;
		this.alignment = alignment;
		this.dataStart = dataStart;
		this.tensors = tensors;
	}

	/** Returns the file. */
	public File getFile() { return file; }

	/** Returns the format version. */
	public int getVersion() { return version; }

	/** Returns the typed metadata. */
	public GgufMetadata getMetadata() { return metadata; }

	/** Returns the alignment of the data section and of each tensor's data. */
	public int getAlignment() { return alignment; }

	/** Returns the byte position where the data section begins. */
	public long getDataStart() { return dataStart; }

	/** Returns the tensor descriptors by name, in the order the file lists them. */
	public Map<String, GgufTensorInfo> getTensors() { return Collections.unmodifiableMap(tensors); }

	/**
	 * Returns references to each plane of the named tensor's data, as
	 * {@link GgufTensorInfo#planes} describes.
	 *
	 * @param name the tensor's name
	 * @return the planes
	 * @throws IllegalArgumentException if there is no such tensor, or its type cannot be decoded
	 */
	public List<GgufPlaneReference> planes(String name) {
		GgufTensorInfo info = tensors.get(name);
		if (info == null) {
			throw new IllegalArgumentException(file + " has no tensor named " + name);
		}
		return info.planes(dataStart);
	}

	/**
	 * Locates the named block-quantised tensor without reading its data: each of its
	 * {@link #planes(String) planes} is read through a mapping of this file when something reads it.
	 *
	 * @param name the tensor's name
	 * @return the tensor, which owns its planes
	 * @throws IllegalArgumentException if there is no such tensor, or its type cannot be decoded
	 */
	public BlockQuantizedTensor quantized(String name) {
		List<GgufPlaneReference> references = planes(name);
		GgufTensorInfo info = tensors.get(name);
		List<PackedCollection> planes = new ArrayList<>();
		try {
			for (GgufPlaneReference reference : references) {
				planes.add(CollectionEncoder.decode(reference, file, false));
			}
		} catch (RuntimeException e) {
			planes.forEach(PackedCollection::destroy);
			throw e;
		}
		return new BlockQuantizedTensor(info.getType(), info.getShape(), planes);
	}

	/**
	 * Reads a GGUF file's header, metadata and tensor descriptors, and checks where every tensor's
	 * data is.
	 *
	 * @param file the file
	 * @return the located file
	 * @throws IOException if the file cannot be read
	 * @throws IllegalArgumentException if the file is not a GGUF file this reader can read, or any
	 *         of its structure is invalid: an unknown version, a count, length or dimension that is
	 *         negative or larger than the file can hold, a dimension product that overflows, an
	 *         unknown value or tensor type, a duplicate key or tensor name, an alignment that is not
	 *         a power of two and a multiple of eight, a tensor offset that is misaligned or beyond
	 *         the end of the file, tensors that overlap, or a file that ends early
	 */
	public static GgufFile read(File file) throws IOException {
		try (FileChannel channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)) {
			Cursor in = new Cursor(file, channel);
			try {
				return read(file, in);
			} catch (UncheckedIOException e) {
				throw e.getCause();
			}
		}
	}

	/**
	 * Reads the structure of a file through a cursor at its start.
	 *
	 * @param file the file, for failure messages
	 * @param in   the cursor
	 * @return the located file
	 */
	private static GgufFile read(File file, Cursor in) {
		byte[] magic = in.bytes(MAGIC.length, "magic");
		if (!Arrays.equals(magic, MAGIC)) {
			throw new IllegalArgumentException(file + " is not a GGUF file: it begins with bytes "
					+ hex(magic) + " rather than " + hex(MAGIC) + " (\"GGUF\")");
		}

		long version = in.i32("version") & 0xFFFFFFFFL;
		if (version != 0 && (version & 0xFFFF) == 0) {
			throw new IllegalArgumentException(file + " has version 0x" + Long.toHexString(version)
					+ ", which is a small version number with its bytes swapped: the file is"
					+ " big-endian, and only little-endian GGUF files can be read");
		} else if (version < MIN_VERSION || version > MAX_VERSION) {
			throw new IllegalArgumentException(file + " is GGUF version " + version
					+ "; only versions " + MIN_VERSION + " to " + MAX_VERSION + " can be read"
					+ (version == 1 ? " (version 1 stored counts as uint32 and is obsolete)" : ""));
		}

		long tensorCount = in.count("tensor count", MIN_DESCRIPTOR_BYTES);
		long pairCount = in.count("metadata count", MIN_PAIR_BYTES);

		GgufMetadata metadata = new GgufMetadata();
		for (long i = 0; i < pairCount; i++) {
			String key = in.string("metadata key " + i, MAX_KEY_BYTES);
			if (key.isEmpty() || !StandardCharsets.US_ASCII.newEncoder().canEncode(key)) {
				throw new IllegalArgumentException(file + ": metadata key " + i + " ('" + key
						+ "') is not a non-empty ASCII string");
			}
			GgufValueType type = GgufValueType.of(in.i32("type of '" + key + "'") & 0xFFFFFFFFL,
					"metadata key '" + key + "'");
			metadata.put(key, type, type.parse(in, "metadata value '" + key + "'", 0));
		}

		int alignment;
		try {
			alignment = metadata.getAlignment();
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException(file + ": " + e.getMessage(), e);
		}

		Map<String, GgufTensorInfo> tensors = new LinkedHashMap<>();
		for (long i = 0; i < tensorCount; i++) {
			GgufTensorInfo info = GgufTensorInfo.parse(in, i);
			if (tensors.put(info.getName(), info) != null) {
				throw new IllegalArgumentException(file + " defines the tensor " + info.getName()
						+ " more than once");
			}
		}

		long dataStart = align(in.position(), alignment);
		long dataLength = in.length() - dataStart;
		if (tensorCount > 0 && dataLength < 0) {
			throw new IllegalArgumentException(file + " is truncated: its data section would begin"
					+ " at byte " + dataStart + ", past its end at byte " + in.length());
		}

		requirePlaced(file, tensors, alignment, dataLength);
		return new GgufFile(file, (int) version, metadata, alignment, dataStart, tensors);
	}

	/**
	 * Rounds a position up to the next multiple of the alignment, as {@code align_offset} in the
	 * specification does.
	 *
	 * @param position  the position
	 * @param alignment the alignment
	 * @return the aligned position
	 */
	private static long align(long position, int alignment) {
		return position + (alignment - (position % alignment)) % alignment;
	}

	/**
	 * Requires every tensor's data to be where the specification says it must be: at an offset
	 * that is a multiple of the alignment, wholly within the data section, and overlapping no other
	 * tensor's data. The specification says the space between tensors should be padded but does
	 * not require tensors to be packed in order; the reference reader does require that, but a
	 * file with gaps is still unambiguous, so gaps are accepted here.
	 *
	 * @param file       the file, for failure messages
	 * @param tensors    the descriptors
	 * @param alignment  the alignment
	 * @param dataLength the number of bytes in the data section
	 * @throws IllegalArgumentException if a tensor is misaligned, outside the data section, or
	 *                                  overlaps another
	 */
	private static void requirePlaced(File file, Map<String, GgufTensorInfo> tensors,
									  int alignment, long dataLength) {
		List<GgufTensorInfo> ordered = new ArrayList<>(tensors.values());
		for (GgufTensorInfo info : ordered) {
			long offset = info.getOffset();
			if (offset < 0 || offset % alignment != 0) {
				throw new IllegalArgumentException(file + ": the tensor " + info.getName()
						+ " is at offset " + Long.toUnsignedString(offset)
						+ ", which is not a multiple of the alignment " + alignment);
			} else if (offset > dataLength || info.getByteLength() > dataLength - offset) {
				throw new IllegalArgumentException(file + " is truncated or corrupt: the tensor "
						+ info.getName() + " occupies bytes " + offset + ".."
						+ (offset + info.getByteLength()) + " of a data section of "
						+ dataLength + " bytes");
			}
		}

		ordered.sort(Comparator.comparingLong(GgufTensorInfo::getOffset));
		for (int i = 1; i < ordered.size(); i++) {
			GgufTensorInfo previous = ordered.get(i - 1);
			GgufTensorInfo current = ordered.get(i);
			if (current.getOffset() < previous.getOffset() + previous.getByteLength()) {
				throw new IllegalArgumentException(file + ": the tensor " + current.getName()
						+ " begins at offset " + current.getOffset() + ", inside the tensor "
						+ previous.getName() + ", which occupies " + previous.getOffset() + ".."
						+ (previous.getOffset() + previous.getByteLength()));
			}
		}
	}

	/**
	 * Formats bytes as hexadecimal, for a message about bytes that are not what was expected.
	 *
	 * @param bytes the bytes
	 * @return their hexadecimal form
	 */
	private static String hex(byte[] bytes) {
		StringBuilder out = new StringBuilder();
		for (byte b : bytes) out.append(String.format("%02x", b & 0xFF));
		return "0x" + out;
	}

	/**
	 * A position in a GGUF file that refuses every read the rest of the file, or the reader's
	 * bounds, cannot satisfy. Reads are served from a small buffer refilled from the file, so the
	 * header is never read whole; a read larger than the buffer is read directly into the array
	 * that holds it, which is allocated only after its length has been checked against what is left
	 * of the file.
	 */
	static final class Cursor {
		/** Size of the read buffer. */
		private static final int BUFFER_BYTES = 1 << 16;

		/** The file, for failure messages. */
		private final File file;

		/** The channel the file is read through. */
		private final FileChannel channel;

		/** The file's length. */
		private final long length;

		/** Bytes read from the file, positioned at the cursor. */
		private final ByteBuffer buffer;

		/** File position of the byte after the last byte in {@link #buffer}. */
		private long bufferEnd;

		/** Array elements claimed so far, against {@link #MAX_METADATA_ELEMENTS}. */
		private long elements;

		/**
		 * Creates a cursor at the start of a file.
		 *
		 * @param file    the file
		 * @param channel the channel to read it through
		 * @throws IOException if the file's length cannot be read
		 */
		Cursor(File file, FileChannel channel) throws IOException {
			this.file = file;
			this.channel = channel;
			this.length = channel.size();
			this.buffer = ByteBuffer.allocate(BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
			this.buffer.limit(0);
		}

		/** Returns the file's length. */
		long length() { return length; }

		/** Returns the file position of the next byte to be read. */
		long position() { return bufferEnd - buffer.remaining(); }

		/** Returns the bytes left between the cursor and the end of the file. */
		long remaining() { return length - position(); }

		/**
		 * Requires {@code n} more bytes to be readable: present in the file, and within the
		 * {@link #MAX_HEADER_BYTES} this reader will read.
		 *
		 * @param n    the number of bytes
		 * @param what what is being read, for the failure message
		 * @throws IllegalArgumentException if they are not
		 */
		void require(long n, String what) {
			long position = position();
			if (n > length - position) {
				throw new IllegalArgumentException(file + " is truncated: " + what + " needs "
						+ n + " bytes at byte " + position + ", but only " + (length - position)
						+ " remain");
			} else if (position + n > MAX_HEADER_BYTES) {
				throw new IllegalArgumentException(file + ": " + what + " would extend the header"
						+ " past " + MAX_HEADER_BYTES + " bytes, the most this reader will read");
			}
		}

		/**
		 * Ensures {@code n} bytes, no more than the buffer holds, are in the buffer.
		 *
		 * @param n    the number of bytes
		 * @param what what is being read, for the failure message
		 * @return the buffer, positioned at them
		 */
		private ByteBuffer take(int n, String what) {
			require(n, what);
			if (buffer.remaining() < n) {
				buffer.compact();
				try {
					while (buffer.position() < n) {
						int read = channel.read(buffer, bufferEnd);
						if (read < 0) {
							throw new IllegalArgumentException(file + " ended while reading " + what);
						}
						bufferEnd += read;
					}
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
				buffer.flip();
			}
			return buffer;
		}

		/**
		 * Reads one byte.
		 *
		 * @param what what is being read
		 * @return the byte
		 */
		byte u8(String what) { return take(1, what).get(); }

		/**
		 * Reads a little-endian 16-bit integer.
		 *
		 * @param what what is being read
		 * @return the value
		 */
		short i16(String what) { return take(2, what).getShort(); }

		/**
		 * Reads a little-endian 32-bit integer.
		 *
		 * @param what what is being read
		 * @return the value
		 */
		int i32(String what) { return take(4, what).getInt(); }

		/**
		 * Reads a little-endian 64-bit integer.
		 *
		 * @param what what is being read
		 * @return the value
		 */
		long i64(String what) { return take(8, what).getLong(); }

		/**
		 * Reads a little-endian IEEE single-precision value.
		 *
		 * @param what what is being read
		 * @return the value
		 */
		float f32(String what) { return take(4, what).getFloat(); }

		/**
		 * Reads a little-endian IEEE double-precision value.
		 *
		 * @param what what is being read
		 * @return the value
		 */
		double f64(String what) { return take(8, what).getDouble(); }

		/**
		 * Reads a boolean byte.
		 *
		 * @param what what is being read
		 * @return the boolean
		 * @throws IllegalArgumentException if the byte is neither 0 nor 1
		 */
		boolean bool(String what) { return requireBool(u8(what), what); }

		/**
		 * Interprets a boolean byte, which the specification allows to be only 0 or 1 and
		 * otherwise calls invalid.
		 *
		 * @param value the byte
		 * @param what  what is being read
		 * @return the boolean
		 * @throws IllegalArgumentException if the byte is neither 0 nor 1
		 */
		boolean requireBool(byte value, String what) {
			if (value != 0 && value != 1) {
				throw new IllegalArgumentException(file + ": " + what + " is a boolean stored as "
						+ (value & 0xFF) + ", but a GGUF boolean must be 0 or 1");
			}
			return value == 1;
		}

		/**
		 * Reads a {@code uint64} count of items, each at least {@code minimumBytes} long, requiring
		 * it to be no more than the rest of the file could hold.
		 *
		 * @param what         what is being counted
		 * @param minimumBytes the fewest bytes one item occupies
		 * @return the count
		 * @throws IllegalArgumentException if the count is negative or more than the file holds
		 */
		long count(String what, int minimumBytes) {
			long count = i64(what);
			long limit = remaining() / minimumBytes;
			if (count < 0 || count > limit) {
				throw new IllegalArgumentException(file + " declares a " + what + " of "
						+ Long.toUnsignedString(count) + ", but the " + remaining()
						+ " bytes that follow hold at most " + limit);
			}
			return count;
		}

		/**
		 * Claims array elements against {@link #MAX_METADATA_ELEMENTS}, before they are allocated.
		 *
		 * @param count the number of elements
		 * @param what  what is being read
		 * @throws IllegalArgumentException if the metadata would hold too many elements
		 */
		void claimElements(long count, String what) {
			if (count > MAX_METADATA_ELEMENTS - elements) {
				throw new IllegalArgumentException(file + ": " + what + " would bring the metadata to more than "
						+ MAX_METADATA_ELEMENTS + " array elements, the most this reader will hold");
			}
			elements += count;
		}

		/**
		 * Reads {@code n} bytes, whose count the caller has bounded.
		 *
		 * @param n    the number of bytes
		 * @param what what is being read
		 * @return the bytes
		 * @throws IllegalArgumentException if the file does not hold them
		 */
		byte[] bytes(int n, String what) {
			require(n, what);
			byte[] bytes = new byte[n];
			int copied = Math.min(n, buffer.remaining());
			buffer.get(bytes, 0, copied);

			ByteBuffer rest = ByteBuffer.wrap(bytes, copied, n - copied);
			try {
				while (rest.hasRemaining()) {
					int read = channel.read(rest, bufferEnd);
					if (read < 0) {
						throw new IllegalArgumentException(file + " ended while reading " + what);
					}
					bufferEnd += read;
				}
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
			return bytes;
		}

		/**
		 * Reads a GGUF string: a {@code uint64} byte length and that many bytes of UTF-8. The
		 * length is checked against {@code maxBytes} and the rest of the file before anything is
		 * allocated for it, and bytes that are not valid UTF-8 are rejected rather than replaced.
		 *
		 * @param what     what is being read
		 * @param maxBytes the longest the string may be
		 * @return the string
		 * @throws IllegalArgumentException if the length is negative, too long, longer than the
		 *                                  rest of the file, or the bytes are not UTF-8
		 */
		String string(String what, int maxBytes) {
			long n = i64(what + " length");
			if (n < 0 || n > maxBytes) {
				throw new IllegalArgumentException(file + ": " + what + " has length "
						+ Long.toUnsignedString(n) + ", but may be at most " + maxBytes + " bytes");
			}
			byte[] bytes = bytes((int) n, what);
			try {
				CharBuffer chars = StandardCharsets.UTF_8.newDecoder()
						.onMalformedInput(CodingErrorAction.REPORT)
						.onUnmappableCharacter(CodingErrorAction.REPORT)
						.decode(ByteBuffer.wrap(bytes));
				return chars.toString();
			} catch (CharacterCodingException e) {
				throw new IllegalArgumentException(file + ": " + what + " is not valid UTF-8", e);
			}
		}
	}
}
