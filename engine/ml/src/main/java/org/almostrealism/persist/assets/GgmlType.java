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

import io.almostrealism.code.NumberSystem;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The element types a tensor in a GGUF file can be stored as: the {@code ggml_type} codes of
 * {@code include/ggml.h} in the ggml repository, each with the block layout that
 * {@code src/ggml-common.h} defines for it.
 *
 * <p>A type stores its tensor as consecutive blocks of {@link #getBlockSize()} elements, each
 * occupying {@link #getTypeSize()} bytes. An unquantised type has blocks of one element. A
 * quantised type packs a block's elements as small integer codes together with one or more
 * scales.</p>
 *
 * <p>Reading a tensor is split at the file boundary. The host decodes each field of a block from
 * its bits into the number it denotes: a 4-bit or 6-bit code, a signed 8-bit code, a half-precision
 * scale. Those numbers are served, without arithmetic on them, as {@link Plane}s: one plane per
 * field, holding that field's value for every element or for every group of elements it applies
 * to. Every arithmetic step that combines them into the tensor's values (multiplying by a scale,
 * subtracting a code's bias, adding a minimum) is a {@link CollectionProducer} built by
 * {@link #dequantize}, so it runs on the device that reads the tensor.</p>
 *
 * <p>A type whose {@link #getPlanes() planes} are empty is one whose layout is known, so a file
 * holding it can be validated and its other tensors read, but whose values this reader cannot
 * decode; reading such a tensor fails with a message naming the type. A {@code ggml_type} code with
 * no constant here is rejected when the file is read, because without its layout the extent of
 * the tensor cannot be checked.</p>
 *
 * @see GgufFile
 * @see BlockQuantizedTensor
 */
public enum GgmlType implements CollectionFeatures {
	/** IEEE single precision. */
	F32(0, "F32", 1, 4, values("F32")),
	/** IEEE half precision. */
	F16(1, "F16", 1, 2, values("F16")),
	/** Blocks of 32: a half-precision scale {@code d} and 16 bytes of 4-bit codes; {@code x = d (q - 8)}. */
	Q4_0(2, "Q4_0", 32, 18, List.of(
			new Plane("d", 1, (data, block, i) -> NumberSystem.F16.decode(data, block)),
			new Plane("q", 32, (data, block, i) -> nibble(data, block + 2, i)))) {
		@Override
		public CollectionProducer dequantize(List<CollectionProducer> planes) {
			return planes.get(0).multiply(planes.get(1).subtract(8.0));
		}
	},
	/**
	 * Blocks of 32: a half-precision scale {@code d}, a half-precision minimum {@code m} and 16
	 * bytes of 4-bit codes; {@code x = d q + m}.
	 */
	Q4_1(3, "Q4_1", 32, 20, List.of(
			new Plane("d", 1, (data, block, i) -> NumberSystem.F16.decode(data, block)),
			new Plane("m", 1, (data, block, i) -> NumberSystem.F16.decode(data, block + 2)),
			new Plane("q", 32, (data, block, i) -> nibble(data, block + 4, i)))) {
		@Override
		public CollectionProducer dequantize(List<CollectionProducer> planes) {
			return planes.get(0).multiply(planes.get(2)).add(planes.get(1));
		}
	},
	/** Blocks of 32 with a fifth code bit; layout known, values not yet decoded. */
	Q5_0(6, "Q5_0", 32, 22, List.of()),
	/** Blocks of 32 with a fifth code bit and a minimum; layout known, values not yet decoded. */
	Q5_1(7, "Q5_1", 32, 24, List.of()),
	/** Blocks of 32: a half-precision scale {@code d} and 32 signed 8-bit codes; {@code x = d q}. */
	Q8_0(8, "Q8_0", 32, 34, List.of(
			new Plane("d", 1, (data, block, i) -> NumberSystem.F16.decode(data, block)),
			new Plane("q", 32, (data, block, i) -> data.get(block + 2 + i)))) {
		@Override
		public CollectionProducer dequantize(List<CollectionProducer> planes) {
			return planes.get(0).multiply(planes.get(1));
		}
	},
	/** Intermediate type of ggml's dot products; layout known, values not decoded. */
	Q8_1(9, "Q8_1", 32, 36, List.of()),
	/** 2-bit super-blocks of 256; layout known, values not yet decoded. */
	Q2_K(10, "Q2_K", 256, 84, List.of()),
	/** 3-bit super-blocks of 256; layout known, values not yet decoded. */
	Q3_K(11, "Q3_K", 256, 110, List.of()),
	/**
	 * Super-blocks of 256 in 8 groups of 32: half-precision super-block scales {@code d} and
	 * {@code dmin}, 12 bytes packing a 6-bit scale {@code sc} and a 6-bit minimum {@code m} for each
	 * group, and 128 bytes of 4-bit codes; {@code x = d sc q - dmin m}.
	 */
	Q4_K(12, "Q4_K", 256, 144, List.of(
			new Plane("d", 8, (data, block, i) -> NumberSystem.F16.decode(data, block)),
			new Plane("dmin", 8, (data, block, i) -> NumberSystem.F16.decode(data, block + 2)),
			new Plane("sc", 8, (data, block, i) -> scaleK4(data, block + 4, i)),
			new Plane("m", 8, (data, block, i) -> minK4(data, block + 4, i)),
			new Plane("q", 256, GgmlType::codeQ4K))) {
		@Override
		public CollectionProducer dequantize(List<CollectionProducer> planes) {
			return planes.get(0).multiply(planes.get(2)).multiply(planes.get(4))
					.subtract(planes.get(1).multiply(planes.get(3)));
		}
	},
	/** 5-bit super-blocks of 256; layout known, values not yet decoded. */
	Q5_K(13, "Q5_K", 256, 176, List.of()),
	/**
	 * Super-blocks of 256 in 16 groups of 16: 128 bytes of the low 4 bits of each code, 64 bytes
	 * of the high 2 bits, a signed 8-bit scale {@code sc} for each group and a half-precision
	 * super-block scale {@code d}; {@code x = d sc (q - 32)}.
	 */
	Q6_K(14, "Q6_K", 256, 210, List.of(
			new Plane("d", 16, (data, block, i) -> NumberSystem.F16.decode(data, block + 208)),
			new Plane("sc", 16, (data, block, i) -> data.get(block + 192 + i)),
			new Plane("q", 256, GgmlType::codeQ6K))) {
		@Override
		public CollectionProducer dequantize(List<CollectionProducer> planes) {
			return planes.get(0).multiply(planes.get(1)).multiply(planes.get(2).subtract(32.0));
		}
	},
	/** Intermediate type of ggml's dot products; layout known, values not decoded. */
	Q8_K(15, "Q8_K", 256, 292, List.of()),
	/** Signed 8-bit integer. */
	I8(24, "I8", 1, 1, List.of(new Plane("values", 1, (data, block, i) -> data.get(block)))),
	/** Signed 16-bit integer. */
	I16(25, "I16", 1, 2, List.of(new Plane("values", 1, (data, block, i) -> data.getShort(block)))),
	/** Signed 32-bit integer. */
	I32(26, "I32", 1, 4, values("I32")),
	/** Signed 64-bit integer, read exactly up to the limit {@link NumberSystem#I64} documents. */
	I64(27, "I64", 1, 8, values("I64")),
	/** IEEE double precision. */
	F64(28, "F64", 1, 8, values("F64")),
	/** Brain floating point: the upper 16 bits of an IEEE single-precision value. */
	BF16(30, "BF16", 1, 2, values("BF16")),
	/**
	 * MX 4-bit floating point (the Open Compute Project Microscaling format): blocks of 32 values
	 * sharing one power-of-two scale. A block is an exponent byte {@code e} (E8M0, biased by
	 * 127) and 16 bytes of 4-bit E2M1 codes, the first 16 in the low
	 * nibbles and the last 16 in the high nibbles; {@code x = fp4(q) 2^(e - 127)}, where
	 * {@code fp4} is the E2M1 value of a code.
	 *
	 * <p>The E2M1 value is computed on the device from the code: the low three bits {@code m}
	 * give the magnitude, {@code m / 2} for {@code m <= 4}, {@code m - 2} for {@code m} of 5 and
	 * 6, and 6 for {@code m = 7}, each exact; the high bit is the sign.</p>
	 *
	 * <p>The scale factor is also computed on the device, as a product of one power of two for each
	 * bit of the exponent byte: bit 0 gives 1 or 2, and bit {@code b} from 1 to 7 gives
	 * {@code 2^-(2^(b-1))} when clear and {@code 2^(2^(b-1))} when set. The exponents of the clear
	 * and set bits sum to {@code e - 127}, and since every factor is a power of two each product is
	 * exact, which a device {@code pow} is not in single precision.</p>
	 */
	MXFP4(39, "MXFP4", 32, 17, List.of(
			new Plane("e", 1, (data, block, i) -> data.get(block) & 0xFF),
			new Plane("qs", 32, (data, block, i) -> nibble(data, block + 1, i)))) {
		@Override
		public CollectionProducer dequantize(List<CollectionProducer> planes) {
			CollectionProducer code = planes.get(1);
			CollectionProducer m = code.mod(8.0);
			CollectionProducer magnitude = lessThan(m, c(4.0), m.multiply(0.5),
					lessThan(m, c(6.0), m.subtract(2.0), c(6.0), true), true);
			return lessThan(code, c(8.0), magnitude, magnitude.minus())
					.multiply(scale(planes.get(0), 0, 8));
		}

		/**
		 * Returns the product of the factors of some consecutive bits of each exponent byte; over
		 * all eight bits it is the scale factor {@code 2^(e - 127)}. The product is a balanced
		 * tree, which keeps the graph shallow and every partial product a normal number.
		 *
		 * @param e    the exponent bytes
		 * @param bit  the lowest of the bits
		 * @param bits the number of bits, a power of two
		 * @return the products, of the exponents' shape
		 */
		private CollectionProducer scale(CollectionProducer e, int bit, int bits) {
			if (bits > 1) {
				return scale(e, bit, bits / 2).multiply(scale(e, bit + bits / 2, bits / 2));
			}

			double weight = 1 << bit;
			double set = bit == 0 ? 2.0 : Math.scalb(1.0, 1 << (bit - 1));
			double clear = bit == 0 ? 1.0 : 1.0 / set;
			return lessThan(e.mod(2.0 * weight), c(weight), c(clear), c(set));
		}
	},
	/** 4-bit floating point blocks of 64 with E4M3 scales; layout known, values not yet decoded. */
	NVFP4(40, "NVFP4", 64, 36, List.of());

	/** The number of bytes holding the codes of one {@link #MXFP4} block, two codes to a byte. */
	public static final int MXFP4_BLOCK_BYTES = MXFP4.getBlockSize() / 2;

	/** The {@code ggml_type} code that identifies the type in a tensor descriptor. */
	private final int code;

	/** The type's name as {@code include/ggml.h} spells it, without the {@code GGML_TYPE_} prefix. */
	private final String displayName;

	/** Number of elements in one block. */
	private final int blockSize;

	/** Number of bytes one block occupies. */
	private final int typeSize;

	/** The decoded fields of a block, empty if this reader cannot decode the type's values. */
	private final List<Plane> planes;

	/**
	 * Creates a type.
	 *
	 * @param code        the {@code ggml_type} code
	 * @param displayName the type's name in {@code include/ggml.h}
	 * @param blockSize   elements per block
	 * @param typeSize    bytes per block
	 * @param planes      the decoded fields of a block
	 */
	GgmlType(int code, String displayName, int blockSize, int typeSize, List<Plane> planes) {
		this.code = code;
		this.displayName = displayName;
		this.blockSize = blockSize;
		this.typeSize = typeSize;
		this.planes = planes;
	}

	/** Returns the {@code ggml_type} code that identifies this type in a tensor descriptor. */
	public int getCode() { return code; }

	/** Returns the number of elements in one block. */
	public int getBlockSize() { return blockSize; }

	/** Returns the number of bytes one block occupies. */
	public int getTypeSize() { return typeSize; }

	/** Returns the decoded fields of a block, empty if this reader cannot decode the values. */
	public List<Plane> getPlanes() { return planes; }

	/** Returns whether this reader can decode the values of a tensor of this type. */
	public boolean isSupported() { return !planes.isEmpty(); }

	/** Returns whether this type stores more than one element per block. */
	public boolean isQuantized() { return blockSize > 1; }

	/**
	 * Returns the {@link NumberSystem} the values of an unquantised type are stored in, which is
	 * the encoding the state dictionary records for the tensor, or {@link NumberSystem#F32} for a
	 * type that is not one of the framework's number systems, whose values the device holds at its
	 * own precision.
	 *
	 * <p>The system is looked up here rather than held from construction: initialising
	 * {@link NumberSystem} before {@link io.almostrealism.code.Precision} leaves the
	 * {@code Precision} constants null, so this enum's own initialisation must not touch it.</p>
	 *
	 * @return the number system
	 */
	public NumberSystem getSystem() {
		return Arrays.stream(NumberSystem.values())
				.filter(s -> s.name().equals(displayName)).findFirst().orElse(NumberSystem.F32);
	}

	/**
	 * Combines a tensor's decoded planes into its values. Each producer holds one of
	 * {@link #getPlanes()}, in order, already expanded to one value per element of the tensor. The
	 * arithmetic is that of the type's {@code dequantize_row} function in {@code src/ggml-quants.c}.
	 * An unquantised type has a single plane, which is its values.
	 *
	 * @param planes the planes, one value per element each
	 * @return the tensor's values, one per element
	 */
	public CollectionProducer dequantize(List<CollectionProducer> planes) {
		return planes.get(0);
	}

	@Override
	public String toString() { return displayName; }

	/**
	 * Returns the type with the given {@code ggml_type} code.
	 *
	 * @param code the code read from a tensor descriptor
	 * @return the type
	 * @throws IllegalArgumentException if no type with a known layout has that code
	 */
	public static GgmlType of(long code) {
		for (GgmlType type : values()) {
			if (type.code == code) return type;
		}

		throw new IllegalArgumentException("ggml type code " + code + " is not one this reader "
				+ "knows the block layout of; known types are " + Arrays.stream(values())
				.map(t -> t.displayName + "=" + t.code).collect(Collectors.joining(", ")));
	}

	/**
	 * Returns the names of the types whose values this reader can decode, for messages that
	 * reject one it cannot.
	 *
	 * @return the supported type names, comma separated
	 */
	public static String supportedNames() {
		return Arrays.stream(values()).filter(GgmlType::isSupported)
				.map(GgmlType::toString).collect(Collectors.joining(", "));
	}

	/**
	 * The single plane of an unquantised type: each element's value, decoded by its number system.
	 *
	 * The number system is resolved on first use, for the reason {@link #getSystem()} gives.
	 *
	 * @param system the name of the {@link NumberSystem} each value is stored in
	 * @return the plane list
	 */
	private static List<Plane> values(String system) {
		return List.of(new Plane("values", 1, new Field() {
			private NumberSystem decoder;

			@Override
			public double read(ByteBuffer data, int block, int index) {
				if (decoder == null) decoder = NumberSystem.valueOf(system);
				return decoder.decode(data, block);
			}
		}));
	}

	/**
	 * Reads the 4-bit code of element {@code i} of a 32-element block whose 16 code bytes begin at
	 * {@code codes}: elements 0 to 15 are the low nibbles of those bytes, and elements 16 to 31 the
	 * high nibbles, as {@code dequantize_row_q4_0} reads them.
	 *
	 * @param data  the tensor's bytes
	 * @param codes position of the block's first code byte
	 * @param i     the element within the block
	 * @return the code, 0 to 15
	 */
	private static int nibble(ByteBuffer data, int codes, int i) {
		int b = data.get(codes + (i % 16)) & 0xFF;
		return i < 16 ? b & 0x0F : b >> 4;
	}

	/**
	 * Reads the 6-bit scale of group {@code j} of a {@code Q4_K} super-block, as
	 * {@code get_scale_min_k4} in {@code src/ggml-quants.c} reads it.
	 *
	 * @param data   the tensor's bytes
	 * @param scales position of the super-block's 12 scale bytes
	 * @param j      the group, 0 to 7
	 * @return the scale, 0 to 63
	 */
	private static int scaleK4(ByteBuffer data, int scales, int j) {
		if (j < 4) return data.get(scales + j) & 63;
		return (data.get(scales + j + 4) & 0x0F) | (((data.get(scales + j - 4) & 0xFF) >> 6) << 4);
	}

	/**
	 * Reads the 6-bit minimum of group {@code j} of a {@code Q4_K} super-block, as
	 * {@code get_scale_min_k4} in {@code src/ggml-quants.c} reads it.
	 *
	 * @param data   the tensor's bytes
	 * @param scales position of the super-block's 12 scale bytes
	 * @param j      the group, 0 to 7
	 * @return the minimum, 0 to 63
	 */
	private static int minK4(ByteBuffer data, int scales, int j) {
		if (j < 4) return data.get(scales + j + 4) & 63;
		return ((data.get(scales + j + 4) & 0xFF) >> 4) | (((data.get(scales + j) & 0xFF) >> 6) << 4);
	}

	/**
	 * Reads the 4-bit code of element {@code e} of a {@code Q4_K} super-block. Each run of 64
	 * elements reads 32 code bytes: its first 32 elements are their low nibbles and its last 32
	 * their high nibbles, as {@code dequantize_row_q4_K} reads them.
	 *
	 * @param data  the tensor's bytes
	 * @param block position of the super-block
	 * @param e     the element within the super-block, 0 to 255
	 * @return the code, 0 to 15
	 */
	private static int codeQ4K(ByteBuffer data, int block, int e) {
		int within = e % 64;
		int b = data.get(block + 16 + (e / 64) * 32 + within % 32) & 0xFF;
		return within < 32 ? b & 0x0F : b >> 4;
	}

	/**
	 * Reads the 6-bit code of element {@code e} of a {@code Q6_K} super-block, as
	 * {@code dequantize_row_q6_K} assembles it: each half of 128 elements reads 64 bytes of low
	 * bits and 32 bytes of high bits, and its four quarters of 32 take the low or high nibble of the
	 * first or second 32 low-bit bytes and successive pairs of bits of the high-bit bytes.
	 *
	 * @param data  the tensor's bytes
	 * @param block position of the super-block
	 * @param e     the element within the super-block, 0 to 255
	 * @return the code, 0 to 63
	 */
	private static int codeQ6K(ByteBuffer data, int block, int e) {
		int half = e / 128;
		int quarter = (e % 128) / 32;
		int l = e % 32;
		int low = data.get(block + half * 64 + l + (quarter % 2) * 32) & 0xFF;
		int high = data.get(block + 128 + half * 32 + l) & 0xFF;
		int lowBits = quarter < 2 ? low & 0x0F : low >> 4;
		return lowBits | (((high >> (2 * quarter)) & 3) << 4);
	}

	/**
	 * Decodes one field of a block from its bits.
	 */
	@FunctionalInterface
	public interface Field {
		/**
		 * Reads the field's value for one index of the plane within one block.
		 *
		 * @param data  the tensor's bytes, position 0 being its first block's first byte
		 * @param block position of the block within {@code data}
		 * @param index the index within the block's values for the plane
		 * @return the value the bits denote
		 */
		double read(ByteBuffer data, int block, int index);
	}

	/**
	 * One decoded field of a block type: the field's value for each of {@code perBlock} parts of
	 * every block, each part covering {@code blockSize / perBlock} consecutive elements. A plane
	 * with one value per element (codes) has {@code perBlock == blockSize}; a scale shared by a
	 * whole block has {@code perBlock == 1}.
	 *
	 * @param name     the field's name in {@code src/ggml-common.h}, for diagnostics
	 * @param perBlock the number of values the plane holds for each block
	 * @param field    decodes one value
	 */
	public record Plane(String name, int perBlock, Field field) { }
}
