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
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.ModelBundle;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.persist.assets.BlockQuantizedTensor;
import org.almostrealism.persist.assets.GgmlType;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntToDoubleFunction;

/**
 * Tests for dequantising the block-quantised GGUF types on the device. Each test builds a tiny
 * tensor block by block: it chooses the codes and scales, packs them into the type's bytes exactly
 * as {@code src/ggml-common.h} lays them out, and checks the values the dequantisation computes
 * against values worked out from the chosen codes and scales by the type's formula, independently
 * of the bytes. A few elements are also checked against literals worked out by hand, with the
 * arithmetic written beside them. Scales are powers of two and codes are small integers, so every
 * value is exact in single precision and the comparisons are exact.
 */
public class GgufQuantizationTest extends TestSuiteBase {

	/**
	 * Writes a model file holding one tensor and loads it.
	 *
	 * @param type       the tensor's type
	 * @param dimensions the dimensions, fastest-varying first
	 * @param data       the tensor's bytes
	 * @return the loaded dictionary
	 */
	private static StateDictionary load(GgmlType type, long[] dimensions, byte[] data) throws IOException {
		return new StateDictionary(new GgufTestFile()
				.string("general.architecture", "llama")
				.uint32("general.quantization_version", 2)
				.tensor("w", dimensions, type.getCode(), data)
				.writeDirectory("model.gguf").toString());
	}

	/**
	 * Dequantises the tensor {@code w} on the device and checks every value.
	 *
	 * @param weights  the dictionary
	 * @param expected the expected value of each element
	 * @return the values
	 */
	private double[] assertValues(StateDictionary weights, IntToDoubleFunction expected) {
		PackedCollection values = weights.producer("w").evaluate();
		double[] actual = values.toArray();
		for (int i = 0; i < actual.length; i++) {
			Assert.assertEquals("element " + i, expected.applyAsDouble(i), actual[i], 0.0);
		}
		return actual;
	}

	/**
	 * Q8_0: two blocks of 32 signed 8-bit codes, each with a half-precision scale, {@code x = d q}.
	 * The tensor is GGUF {@code [32, 2]}: two rows of one block each.
	 */
	@Test(timeout = 120000)
	public void q8_0() throws IOException {
		float[] d = { 0.5f, -2.0f };
		int[] q = new int[64];
		for (int i = 0; i < 32; i++) q[i] = i - 16;
		for (int i = 0; i < 32; i++) q[32 + i] = (byte) (i * 9 - 128);

		ByteBuffer data = GgufTestFile.le(68);
		for (int b = 0; b < 2; b++) {
			data.put(GgufTestFile.f16(d[b]));
			for (int i = 0; i < 32; i++) data.put((byte) q[b * 32 + i]);
		}

		StateDictionary weights = load(GgmlType.Q8_0, new long[] { 32, 2 }, data.array());
		Assert.assertEquals(new TraversalPolicy(2, 32), weights.shapeOf("w"));
		double[] x = assertValues(weights, i -> d[i / 32] * q[i]);

		Assert.assertEquals(-8.0, x[0], 0.0);    // 0.5 * (0 - 16)
		Assert.assertEquals(7.5, x[31], 0.0);    // 0.5 * (31 - 16)
		Assert.assertEquals(238.0, x[33], 0.0);  // -2 * (9 - 128)
		weights.destroy();
	}

	/**
	 * Q4_0: one block of 32 4-bit codes, the first 16 in the low nibbles of 16 bytes and the last
	 * 16 in the high nibbles, with a half-precision scale; {@code x = d (q - 8)}.
	 */
	@Test(timeout = 120000)
	public void q4_0() throws IOException {
		float d = 0.25f;
		int[] q = new int[32];
		for (int i = 0; i < 32; i++) q[i] = (i * 5) % 16;

		ByteBuffer data = GgufTestFile.le(18).put(GgufTestFile.f16(d));
		for (int j = 0; j < 16; j++) data.put((byte) (q[j] | (q[j + 16] << 4)));

		StateDictionary weights = load(GgmlType.Q4_0, new long[] { 32 }, data.array());
		double[] x = assertValues(weights, i -> d * (q[i] - 8));

		Assert.assertEquals(-2.0, x[0], 0.0);    // 0.25 * (0 - 8)
		Assert.assertEquals(-0.75, x[17], 0.0);  // code 85 % 16 = 5: 0.25 * (5 - 8)
		weights.destroy();
	}

	/**
	 * MXFP4: two blocks of 32 E2M1 codes, each block an exponent byte {@code e} followed by 16
	 * bytes holding the first 16 codes in their low nibbles and the last 16 in their high nibbles;
	 * {@code x = fp4(q) 2^(e - 127)}.
	 */
	@Test(timeout = 120000)
	public void mxfp4() throws IOException {
		double[] fp4 = { 0.0, 0.5, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0,
				-0.0, -0.5, -1.0, -1.5, -2.0, -3.0, -4.0, -6.0 };
		int[] e = { 127, 129 };
		int[] q = new int[64];
		for (int i = 0; i < 64; i++) q[i] = (i * 7) % 16;

		ByteBuffer data = GgufTestFile.le(34);
		for (int b = 0; b < 2; b++) {
			data.put((byte) e[b]);
			for (int j = 0; j < 16; j++) data.put((byte) (q[b * 32 + j] | (q[b * 32 + j + 16] << 4)));
		}

		StateDictionary weights = load(GgmlType.MXFP4, new long[] { 64 }, data.array());
		double[] x = assertValues(weights, i -> fp4[q[i]] * Math.pow(2.0, e[i / 32] - 127));

		Assert.assertEquals(6.0, x[1], 0.0);     // code 7 = 6.0, scale 2^0
		Assert.assertEquals(-4.0, x[2], 0.0);    // code 14 = -4.0, scale 2^0
		Assert.assertEquals(24.0, x[33], 0.0);   // code 231 % 16 = 7 = 6.0, scale 2^2
		weights.destroy();
	}

	/**
	 * {@link BlockQuantizedTensor#mxfp4} reads the safetensors arrangement: scales and packed codes
	 * in separate tensors, with the codes of a byte adjacent (low four bits first) rather than half
	 * a block apart. Its shape is the scales' with the last axis widened to 32 values per block.
	 */
	@Test(timeout = 120000)
	public void mxfp4FromSeparateBlocksAndScales() {
		double[] fp4 = { 0.0, 0.5, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0,
				-0.0, -0.5, -1.0, -1.5, -2.0, -3.0, -4.0, -6.0 };
		int[] e = { 127, 129, 120, 126 };
		PackedCollection blocks = integers(0, 64).multiply(37.0).mod(256.0).evaluate().reshape(shape(2, 2, 16));
		PackedCollection scales = pack(127.0, 129.0, 120.0, 126.0).reshape(shape(2, 2));
		BlockQuantizedTensor tensor = BlockQuantizedTensor.mxfp4(blocks, scales);
		Assert.assertEquals(shape(2, 64), tensor.getShape());

		double[] x = tensor.dequantize().evaluate().toArray();
		Assert.assertEquals(128, x.length);
		for (int i = 0; i < x.length; i++) {
			int packed = (37 * (i / 2)) % 256;
			int code = i % 2 == 0 ? packed & 0xF : packed >> 4;
			Assert.assertEquals("element " + i, fp4[code] * Math.pow(2.0, e[i / 32] - 127), x[i], 0.0);
		}
		tensor.destroy();
	}

	/**
	 * Every scale byte whose factor is a normal single-precision number, 1 to 254, scales exactly:
	 * a block of codes 2 (the value one) decodes to {@code 2^(e - 127)} with no tolerance.
	 */
	@Test(timeout = 120000)
	public void mxfp4ScalesAreExactPowersOfTwo() {
		PackedCollection blocks = new PackedCollection(shape(254, 16));
		blocks.fill(0x22);
		PackedCollection scales = integers(1, 255).evaluate();
		BlockQuantizedTensor tensor = BlockQuantizedTensor.mxfp4(blocks, scales);

		double[] x = tensor.dequantize().evaluate().toArray();
		Assert.assertEquals(254 * 32, x.length);
		for (int i = 0; i < x.length; i++) {
			int e = 1 + i / 32;
			Assert.assertEquals("scale byte " + e, Math.scalb(1.0, e - 127), x[i], 0.0);
		}
		tensor.destroy();
	}

	/**
	 * Blocks that are not the scales' shape with 16 bytes appended are rejected, even with the right
	 * number of bytes, and so is a tensor given a storage for only some of its planes.
	 */
	@Test(timeout = 60000)
	public void mismatchedPlanesAreRejected() {
		try (PackedCollection blocks = new PackedCollection(shape(4, 16));
			 PackedCollection scales = new PackedCollection(shape(2, 2))) {
			IllegalArgumentException misshapen = Assert.assertThrows(IllegalArgumentException.class,
					() -> BlockQuantizedTensor.mxfp4(blocks, scales));
			Assert.assertTrue(misshapen.getMessage(), misshapen.getMessage().contains("MXFP4 blocks"));

			IllegalArgumentException unstated = Assert.assertThrows(IllegalArgumentException.class,
					() -> new BlockQuantizedTensor(GgmlType.MXFP4, shape(2, 64), List.of(scales, blocks),
							List.of(BlockQuantizedTensor.PlaneStorage.DECODED)));
			Assert.assertTrue(unstated.getMessage(), unstated.getMessage().contains("2 planes but 1 storages"));
		}
	}

	/**
	 * Q4_1: one block of 32 4-bit codes with a half-precision scale and minimum;
	 * {@code x = d q + m}.
	 */
	@Test(timeout = 120000)
	public void q4_1() throws IOException {
		float d = 0.5f;
		float m = -1.0f;
		int[] q = new int[32];
		for (int i = 0; i < 32; i++) q[i] = (i * 3 + 1) % 16;

		ByteBuffer data = GgufTestFile.le(20).put(GgufTestFile.f16(d)).put(GgufTestFile.f16(m));
		for (int j = 0; j < 16; j++) data.put((byte) (q[j] | (q[j + 16] << 4)));

		StateDictionary weights = load(GgmlType.Q4_1, new long[] { 32 }, data.array());
		double[] x = assertValues(weights, i -> d * q[i] + m);

		Assert.assertEquals(-0.5, x[0], 0.0);   // 0.5 * 1 - 1
		Assert.assertEquals(6.0, x[31], 0.0);   // code 94 % 16 = 14: 0.5 * 14 - 1
		weights.destroy();
	}

	/**
	 * Q4_K: one super-block of 256 4-bit codes in 8 groups of 32, with half-precision super-block
	 * scales {@code d} and {@code dmin} and a 6-bit scale and minimum per group packed into 12
	 * bytes; {@code x = d sc q - dmin m}. The scales and minimums of groups 4 to 7 are at least 16,
	 * so their upper two bits, which the packing stores apart from the lower four, are exercised.
	 */
	@Test(timeout = 120000)
	public void q4_K() throws IOException {
		float d = 0.5f;
		float dmin = 0.25f;
		int[] sc = { 1, 2, 3, 4, 17, 33, 50, 63 };
		int[] mn = { 0, 5, 10, 63, 16, 20, 40, 61 };
		int[] q = new int[256];
		for (int e = 0; e < 256; e++) q[e] = (e * 7 + 3) % 16;

		byte[] scales = new byte[12];
		for (int j = 0; j < 4; j++) {
			scales[j] = (byte) (sc[j] | ((sc[j + 4] >> 4) << 6));
			scales[j + 4] = (byte) (mn[j] | ((mn[j + 4] >> 4) << 6));
			scales[j + 8] = (byte) ((sc[j + 4] & 0x0F) | ((mn[j + 4] & 0x0F) << 4));
		}

		ByteBuffer data = GgufTestFile.le(144).put(GgufTestFile.f16(d)).put(GgufTestFile.f16(dmin)).put(scales);
		for (int chunk = 0; chunk < 4; chunk++) {
			for (int l = 0; l < 32; l++) {
				data.put((byte) (q[chunk * 64 + l] | (q[chunk * 64 + 32 + l] << 4)));
			}
		}

		StateDictionary weights = load(GgmlType.Q4_K, new long[] { 256 }, data.array());
		double[] x = assertValues(weights, e -> d * sc[e / 32] * q[e] - dmin * mn[e / 32]);

		Assert.assertEquals(1.5, x[0], 0.0);       // code 3, group 0: 0.5 * 1 * 3 - 0.25 * 0
		Assert.assertEquals(265.0, x[200], 0.0);   // code 1403 % 16 = 11, group 6: 0.5 * 50 * 11 - 0.25 * 40
		Assert.assertEquals(362.75, x[255], 0.0);  // code 1788 % 16 = 12, group 7: 0.5 * 63 * 12 - 0.25 * 61
		weights.destroy();
	}

	/**
	 * Q6_K: one super-block of 256 6-bit codes in 16 groups of 16, the low four bits of each code
	 * in 128 bytes and the high two in 64, with a signed 8-bit scale per group and a half-precision
	 * super-block scale; {@code x = d sc (q - 32)}. Some group scales are negative.
	 */
	@Test(timeout = 120000)
	public void q6_K() throws IOException {
		float d = 0.125f;
		int[] sc = new int[16];
		for (int g = 0; g < 16; g++) sc[g] = (g - 8) * 3;
		int[] q = new int[256];
		for (int e = 0; e < 256; e++) q[e] = (e * 13 + 5) % 64;

		byte[] ql = new byte[128];
		byte[] qh = new byte[64];
		for (int n = 0; n < 2; n++) {
			for (int l = 0; l < 32; l++) {
				int q1 = q[n * 128 + l];
				int q2 = q[n * 128 + 32 + l];
				int q3 = q[n * 128 + 64 + l];
				int q4 = q[n * 128 + 96 + l];
				ql[n * 64 + l] = (byte) ((q1 & 0x0F) | ((q3 & 0x0F) << 4));
				ql[n * 64 + 32 + l] = (byte) ((q2 & 0x0F) | ((q4 & 0x0F) << 4));
				qh[n * 32 + l] = (byte) ((q1 >> 4) | ((q2 >> 4) << 2) | ((q3 >> 4) << 4) | ((q4 >> 4) << 6));
			}
		}

		ByteBuffer data = GgufTestFile.le(210).put(ql).put(qh);
		for (int g = 0; g < 16; g++) data.put((byte) sc[g]);
		data.put(GgufTestFile.f16(d));

		StateDictionary weights = load(GgmlType.Q6_K, new long[] { 256 }, data.array());
		double[] x = assertValues(weights, e -> d * sc[e / 16] * (q[e] - 32));

		Assert.assertEquals(81.0, x[0], 0.0);     // code 5, group 0: 0.125 * -24 * (5 - 32)
		Assert.assertEquals(5.25, x[100], 0.0);   // code 1305 % 64 = 25, group 6: 0.125 * -6 * (25 - 32)
		Assert.assertEquals(63.0, x[255], 0.0);   // code 3320 % 64 = 56, group 15: 0.125 * 21 * (56 - 32)
		weights.destroy();
	}

	/**
	 * A quantised tensor is a producer like any other: a computation that reads it embeds the
	 * dequantisation, here scaled by a constant in the same graph.
	 */
	@Test(timeout = 120000)
	public void dequantisationComposes() throws IOException {
		ByteBuffer data = GgufTestFile.le(34).put(GgufTestFile.f16(0.5f));
		for (int i = 0; i < 32; i++) data.put((byte) i);

		StateDictionary weights = load(GgmlType.Q8_0, new long[] { 32 }, data.array());
		double[] x = weights.producer("w").multiply(4.0).add(1.0).evaluate().toArray();
		for (int i = 0; i < 32; i++) {
			Assert.assertEquals(0.5 * i * 4.0 + 1.0, x[i], 0.0);
		}
		weights.destroy();
	}

	/**
	 * A quantised tensor has no collection of values, so reading it as one fails with a message
	 * that names its type and how to read it, rather than returning its codes or nothing.
	 */
	@Test(timeout = 120000)
	public void quantisedTensorIsNotACollection() throws IOException {
		StateDictionary weights = load(GgmlType.Q8_0, new long[] { 32 }, new byte[34]);
		Assert.assertTrue(weights.containsKey("w"));
		Assert.assertEquals(GgmlType.Q8_0, weights.getQuantized("w").getType());
		try {
			weights.get("w");
			Assert.fail("a quantised tensor was returned as a collection");
		} catch (IllegalStateException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("is stored as Q8_0"));
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("producer(\"w\")"));
		}
		weights.destroy();
	}

	/**
	 * Every operation that represents the whole dictionary as collections refuses one holding a
	 * quantised tensor, rather than silently writing or returning a model that lacks it: the map
	 * of all weights, saving the dictionary, and saving a {@link ModelBundle} of it.
	 */
	@Test(timeout = 120000)
	public void quantisedDictionaryIsNotWrittenWithoutItsQuantisedWeights() throws IOException {
		StateDictionary weights = load(GgmlType.Q8_0, new long[] { 32 }, new byte[34]);
		Path out = Files.createTempDirectory("gguf-quantised");
		try {
			assertQuantisedRefused(weights::getAllWeights, "returned as a map of collections");
			assertQuantisedRefused(() -> weights.save(out.resolve("weights.pb")), "saved as protobuf collections");
			assertQuantisedRefused(() -> ModelBundle.forBaseModel(weights).build().save(out.resolve("bundle.pb")),
					"returned as a map of collections");
			Assert.assertFalse(Files.exists(out.resolve("weights.pb")));
			Assert.assertFalse(Files.exists(out.resolve("bundle.pb")));
		} finally {
			weights.destroy();
		}
	}

	/**
	 * A GGUF dictionary holding no quantised tensor still returns all of its weights as
	 * collections, with their values.
	 */
	@Test(timeout = 120000)
	public void unquantisedDictionaryReturnsAllWeights() throws IOException {
		ByteBuffer data = GgufTestFile.le(16);
		for (int i = 0; i < 4; i++) data.putFloat(i * 1.5f);

		StateDictionary weights = load(GgmlType.F32, new long[] { 4 }, data.array());
		try {
			Map<String, PackedCollection> all = weights.getAllWeights();
			Assert.assertEquals(Set.of("w"), all.keySet());
			Assert.assertArrayEquals(new double[] { 0.0, 1.5, 3.0, 4.5 }, all.get("w").toArray(), 0.0);
		} finally {
			weights.destroy();
		}
	}

	/**
	 * Putting a collection under the name of a quantised tensor replaces it: the name then reads
	 * the collection everywhere and is counted once. A computation built from the quantised tensor
	 * before the replacement still reads it, and the replaced tensor is released with the
	 * dictionary. Putting a new name leaves the quantised tensor in place.
	 */
	@Test(timeout = 120000)
	public void putReplacesQuantisedWeight() throws IOException {
		ByteBuffer data = GgufTestFile.le(34).put(GgufTestFile.f16(0.5f));
		for (int i = 0; i < 32; i++) data.put((byte) i);

		StateDictionary weights = load(GgmlType.Q8_0, new long[] { 32 }, data.array());
		BlockQuantizedTensor original = weights.getQuantized("w");
		CollectionProducer earlier = weights.producer("w");

		PackedCollection other = new PackedCollection(4);
		weights.put("v", other);
		Assert.assertEquals(2, weights.size());
		Assert.assertSame(original, weights.getQuantized("w"));
		Assert.assertEquals(Set.of("v", "w"), weights.keySet());

		PackedCollection replacement = new PackedCollection(32);
		replacement.fill(3.0);
		weights.put("w", replacement);

		Assert.assertSame(replacement, weights.get("w"));
		Assert.assertSame(replacement, weights.require("w"));
		Assert.assertNull(weights.getQuantized("w"));
		Assert.assertEquals(2, weights.size());
		Assert.assertEquals(Set.of("v", "w"), weights.keySet());
		Assert.assertEquals(Set.of("v", "w"), weights.getAllWeights().keySet());
		double[] after = weights.producer("w").evaluate().toArray();
		double[] before = earlier.evaluate().toArray();
		for (int i = 0; i < 32; i++) {
			Assert.assertEquals("element " + i, 3.0, after[i], 0.0);
			Assert.assertEquals("element " + i, 0.5 * i, before[i], 0.0);
		}

		weights.destroy();
		Assert.assertNull("the replaced quantised tensor was not released", original.getPlanes());
	}

	/**
	 * {@link BlockQuantizedTensor#decodeTo} writes nothing until its operation runs, then writes
	 * the dequantised values into the destination; a destination of another shape, even one with
	 * the same number of elements, is rejected when the operation is built.
	 */
	@Test(timeout = 120000)
	public void decodeToWritesDequantisedValues() throws IOException {
		ByteBuffer data = GgufTestFile.le(34).put(GgufTestFile.f16(0.5f));
		for (int i = 0; i < 32; i++) data.put((byte) i);

		StateDictionary weights = load(GgmlType.Q8_0, new long[] { 32 }, data.array());
		try (PackedCollection destination = new PackedCollection(32);
			 PackedCollection misshapen = new PackedCollection(4, 8)) {
			BlockQuantizedTensor tensor = weights.getQuantized("w");
			destination.fill(-1.0);

			Runnable decode = tensor.decodeTo("decode w", destination).get();
			Assert.assertEquals(-1.0, destination.toDouble(5), 0.0);

			decode.run();
			double[] values = destination.toArray();
			for (int i = 0; i < 32; i++) {
				Assert.assertEquals("element " + i, 0.5 * i, values[i], 0.0);
			}

			try {
				tensor.decodeTo("decode w", misshapen);
				Assert.fail("accepted a destination of shape " + misshapen.getShape());
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("decode w"));
			}
		} finally {
			weights.destroy();
		}
	}

	/**
	 * The key set behaves the same whether or not the dictionary holds a quantised tensor: it is
	 * sorted, it cannot remove weights from the dictionary, and it is a snapshot that does not grow
	 * when a weight is added afterwards.
	 */
	@Test(timeout = 120000)
	public void keySetIsTheSameFormWithAndWithoutQuantisedWeights() throws IOException {
		ByteBuffer floats = GgufTestFile.le(16);
		for (int i = 0; i < 4; i++) floats.putFloat(i);

		StateDictionary plain = load(GgmlType.F32, new long[] { 4 }, floats.array());
		StateDictionary quantised = load(GgmlType.Q8_0, new long[] { 32 }, new byte[34]);
		try {
			for (StateDictionary weights : new StateDictionary[] { plain, quantised }) {
				weights.put("b", new PackedCollection(2));
				weights.put("a", new PackedCollection(2));

				Set<String> keys = weights.keySet();
				Assert.assertEquals(List.of("a", "b", "w"), new ArrayList<>(keys));
				Assert.assertThrows(UnsupportedOperationException.class, () -> keys.remove("w"));
				Assert.assertThrows(UnsupportedOperationException.class, keys::clear);
				Assert.assertTrue(weights.containsKey("w"));
				Assert.assertEquals(3, weights.size());

				weights.put("c", new PackedCollection(2));
				Assert.assertEquals(Set.of("a", "b", "w"), keys);
				Assert.assertEquals(Set.of("a", "b", "c", "w"), weights.keySet());
			}
		} finally {
			plain.destroy();
			quantised.destroy();
		}
	}

	/**
	 * A group of a GGUF dictionary carries the quantised tensors under its name, renamed without
	 * that name, alongside the unquantised ones; tensors outside the name are left out. The group
	 * is a view, so destroying it does not release the quantised tensor the root dictionary holds.
	 */
	@Test(timeout = 120000)
	public void groupCarriesQuantisedWeights() throws IOException {
		ByteBuffer codes = GgufTestFile.le(34).put(GgufTestFile.f16(0.25f));
		for (int i = 0; i < 32; i++) codes.put((byte) (i - 16));
		ByteBuffer floats = GgufTestFile.le(16);
		for (int i = 0; i < 4; i++) floats.putFloat(i + 0.5f);

		StateDictionary weights = new StateDictionary(new GgufTestFile()
				.string("general.architecture", "llama")
				.tensor("blk.0.w", new long[] { 32 }, GgmlType.Q8_0.getCode(), codes.array())
				.tensor("blk.0.n", new long[] { 4 }, GgmlType.F32.getCode(), floats.array())
				.tensor("out", new long[] { 4 }, GgmlType.F32.getCode(), floats.array())
				.writeDirectory("model.gguf").toString());
		try {
			Assert.assertEquals(List.of("blk", "out"), weights.members());
			BlockQuantizedTensor original = weights.getQuantized("blk.0.w");

			StateDictionary group = weights.group("blk.0");
			Assert.assertEquals(List.of("n", "w"), new ArrayList<>(group.keySet()));
			Assert.assertEquals(2, group.size());
			Assert.assertTrue(group.containsKey("w"));
			Assert.assertFalse(group.containsKey("out"));
			Assert.assertSame(original, group.getQuantized("w"));
			Assert.assertEquals(new TraversalPolicy(32), group.shapeOf("w"));
			Assert.assertSame(weights.getMetadata(), group.getMetadata());
			Assert.assertThrows(IllegalStateException.class, () -> group.get("w"));

			double[] x = group.producer("w").evaluate().toArray();
			for (int i = 0; i < 32; i++) {
				Assert.assertEquals("element " + i, 0.25 * (i - 16), x[i], 0.0);
			}
			Assert.assertArrayEquals(new double[] { 0.5, 1.5, 2.5, 3.5 }, group.get("n").toArray(), 0.0);

			group.destroy();
			Assert.assertNotNull("destroying a group released the root's tensor", original.getPlanes());
			Assert.assertSame(original, weights.getQuantized("blk.0.w"));
		} finally {
			weights.destroy();
		}
	}

	/**
	 * Overlaying replaces a weight whichever form either side holds it in: a collection over a
	 * quantised tensor leaves only the collection under the name, a quantised tensor over a
	 * collection leaves only the quantised tensor, and a replacement of another size is refused.
	 */
	@Test(timeout = 120000)
	public void overlayReplacesAcrossForms() throws IOException {
		ByteBuffer data = GgufTestFile.le(34).put(GgufTestFile.f16(0.5f));
		for (int i = 0; i < 32; i++) data.put((byte) i);

		StateDictionary quantised = load(GgmlType.Q8_0, new long[] { 32 }, data.array());
		PackedCollection values = new PackedCollection(32);
		values.fill(2.0);
		Map<String, PackedCollection> plainWeights = new HashMap<>();
		plainWeights.put("w", values);
		StateDictionary plain = new StateDictionary(plainWeights);
		Map<String, PackedCollection> shortWeights = new HashMap<>();
		shortWeights.put("w", new PackedCollection(16));
		StateDictionary mismatched = new StateDictionary(shortWeights);
		try {
			StateDictionary collectionOver = quantised.overlay(plain);
			Assert.assertSame(values, collectionOver.get("w"));
			Assert.assertNull(collectionOver.getQuantized("w"));
			Assert.assertEquals(1, collectionOver.size());
			Assert.assertEquals(Set.of("w"), collectionOver.getAllWeights().keySet());

			StateDictionary quantisedOver = plain.overlay(quantised);
			Assert.assertSame(quantised.getQuantized("w"), quantisedOver.getQuantized("w"));
			Assert.assertEquals(1, quantisedOver.size());
			Assert.assertThrows(IllegalStateException.class, () -> quantisedOver.get("w"));
			double[] x = quantisedOver.producer("w").evaluate().toArray();
			for (int i = 0; i < 32; i++) {
				Assert.assertEquals("element " + i, 0.5 * i, x[i], 0.0);
			}

			IllegalArgumentException e = Assert.assertThrows(IllegalArgumentException.class,
					() -> quantised.overlay(mismatched));
			Assert.assertTrue(e.getMessage(), e.getMessage().startsWith("Cannot replace w of shape"));
			Assert.assertNotNull(quantised.getQuantized("w"));
		} finally {
			quantised.destroy();
			plain.destroy();
			mismatched.destroy();
		}
	}

	/**
	 * Requires an operation to fail because the dictionary holds a quantised tensor.
	 *
	 * @param operation the operation
	 * @param expected  text the failure's message must contain
	 */
	private static void assertQuantisedRefused(ThrowingRunnable operation, String expected) {
		UnsupportedOperationException e = Assert.assertThrows(UnsupportedOperationException.class, operation);
		Assert.assertTrue(e.getMessage(), e.getMessage().startsWith("1 weights are held in a block-quantised form"));
		Assert.assertTrue(e.getMessage(), e.getMessage().contains(expected));
	}

	/**
	 * A tensor of a type whose layout is known but whose values this reader cannot decode is
	 * rejected when the file is loaded, naming the tensor and its type, rather than being read as
	 * zeros.
	 */
	@Test(timeout = 120000)
	public void rejectsUnsupportedType() throws IOException {
		try {
			load(GgmlType.Q5_K, new long[] { 256 }, new byte[176]);
			Assert.fail("a Q5_K tensor was loaded");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("The tensor w is stored as Q5_K"));
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("Q4_K"));
		}
	}
}
