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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.persist.assets.GgmlType;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

/**
 * Measures loading a synthetic GGUF file whose tensors have the sizes of a small real language
 * model: a 30-layer decoder with a hidden size of 576, grouped-query attention with a key/value
 * size of 192, a feed-forward size of 1536 and a vocabulary of 49152 tokens, about 135 million
 * weights. Weights whose rows are a multiple of 256 are {@code Q4_K}, the others {@code Q8_0}, and
 * the norms {@code F32}, which is the mix a 4-bit conversion of such a model falls back to.
 *
 * <p>Three stages are timed: locating every tensor, which reads only the header, metadata and
 * descriptors and maps the data; dequantising every tensor once on the device, one at a time,
 * releasing each result before the next; and, within that, the largest single tensor. For each it
 * records the peak Java heap and the peak device memory the framework's memory providers account
 * for. The file is written to a temporary directory and deleted afterwards.</p>
 */
public class GgufLoadBenchmarkTest extends TestSuiteBase {
	/** Hidden size. */
	private static final int HIDDEN = 576;

	/** Key and value projection size. */
	private static final int KV = 192;

	/** Feed-forward size. */
	private static final int FFN = 1536;

	/** Vocabulary size. */
	private static final int VOCAB = 49152;

	/** Decoder layers. */
	private static final int LAYERS = 30;

	/** Bytes in a megabyte. */
	private static final double MB = 1024.0 * 1024.0;

	/**
	 * Builds the file, loads it, dequantises every tensor and reports the time and memory of each
	 * stage.
	 */
	@Test(timeout = 1200000)
	@TestDepth(2)
	public void loadSmallModel() throws IOException {
		Path file = write();
		long fileBytes = Files.size(file);

		try (MemoryPeakSampler sampler = new MemoryPeakSampler()) {
			sampler.start();
			sampler.settle();
			long heapBefore = usedHeap();

			resetHeapPeaks();
			sampler.resetPeaks();
			long start = System.nanoTime();
			StateDictionary weights = new StateDictionary(file.getParent().toString());
			long locate = System.nanoTime() - start;
			long locateHeap = peakHeap();
			long locateDevice = sampler.getPeakTracked();

			Assert.assertEquals(3 + 9 * LAYERS, weights.size());
			Assert.assertEquals("llama", weights.getMetadata().getArchitecture());

			resetHeapPeaks();
			sampler.resetPeaks();
			long largest = 0;
			long elements = 0;
			start = System.nanoTime();
			for (String key : weights.keySet()) {
				long t = System.nanoTime();
				PackedCollection values = weights.producer(key).evaluate();
				t = System.nanoTime() - t;
				elements += values.getMemLength();
				if ("token_embd.weight".equals(key)) largest = t;
				sampler.sampleTracked();
				values.destroy();
			}
			long dequantise = System.nanoTime() - start;
			long dequantiseHeap = peakHeap();
			long dequantiseDevice = sampler.getPeakTracked();

			Assert.assertEquals(2L * VOCAB * HIDDEN + HIDDEN
					+ LAYERS * (2L * HIDDEN * HIDDEN + 2L * HIDDEN * KV + 3L * HIDDEN * FFN + 2L * HIDDEN),
					elements);

			log(String.format(Locale.ROOT, "file=%.1f MB tensors=%d elements=%d heapBefore=%.1f MB",
					fileBytes / MB, weights.size(), elements, heapBefore / MB));
			log(String.format(Locale.ROOT, "locate seconds=%.3f peakHeap=%.1f MB peakDevice=%.1f MB",
					locate / 1e9, locateHeap / MB, locateDevice / MB));
			log(String.format(Locale.ROOT, "dequantiseAll seconds=%.3f peakHeap=%.1f MB peakDevice=%.1f MB "
					+ "tokenEmbedding seconds=%.3f", dequantise / 1e9, dequantiseHeap / MB,
					dequantiseDevice / MB, largest / 1e9));
			weights.destroy();
		} finally {
			Files.deleteIfExists(file);
			Files.deleteIfExists(file.getParent());
		}
	}

	/**
	 * Writes the synthetic model. Tensors of the same shape and type share their bytes, so the
	 * builder holds one copy of each kind rather than the whole model.
	 *
	 * @return the file
	 */
	private static Path write() throws IOException {
		Random random = new Random(7);
		Map<String, byte[]> data = new HashMap<>();

		GgufTestFile model = new GgufTestFile()
				.string("general.architecture", "llama")
				.uint32("llama.block_count", LAYERS)
				.uint32("llama.embedding_length", HIDDEN)
				.uint32("llama.feed_forward_length", FFN)
				.uint32("llama.attention.head_count", 9)
				.uint32("llama.attention.head_count_kv", 3)
				.uint32("general.quantization_version", 2);

		tensor(model, data, random, "token_embd.weight", HIDDEN, VOCAB);
		tensor(model, data, random, "output_norm.weight", HIDDEN);
		for (int i = 0; i < LAYERS; i++) {
			String blk = "blk." + i + ".";
			tensor(model, data, random, blk + "attn_norm.weight", HIDDEN);
			tensor(model, data, random, blk + "attn_q.weight", HIDDEN, HIDDEN);
			tensor(model, data, random, blk + "attn_k.weight", HIDDEN, KV);
			tensor(model, data, random, blk + "attn_v.weight", HIDDEN, KV);
			tensor(model, data, random, blk + "attn_output.weight", HIDDEN, HIDDEN);
			tensor(model, data, random, blk + "ffn_norm.weight", HIDDEN);
			tensor(model, data, random, blk + "ffn_gate.weight", HIDDEN, FFN);
			tensor(model, data, random, blk + "ffn_up.weight", HIDDEN, FFN);
			tensor(model, data, random, blk + "ffn_down.weight", FFN, HIDDEN);
		}

		tensor(model, data, random, "output.weight", HIDDEN, VOCAB);
		return model.writeFile();
	}

	/**
	 * Adds a tensor: {@code F32} if it has one dimension, otherwise {@code Q4_K} if its rows are a
	 * multiple of 256 and {@code Q8_0} if not.
	 *
	 * @param model      the file
	 * @param data       the bytes already generated, by type and size
	 * @param random     the source of codes
	 * @param name       the tensor name
	 * @param dimensions the dimensions, fastest-varying first
	 */
	private static void tensor(GgufTestFile model, Map<String, byte[]> data, Random random,
							   String name, long... dimensions) {
		GgmlType type = dimensions.length == 1 ? GgmlType.F32
				: dimensions[0] % 256 == 0 ? GgmlType.Q4_K : GgmlType.Q8_0;
		long count = 1;
		for (long d : dimensions) count *= d;
		long elements = count;
		byte[] bytes = data.computeIfAbsent(type + ":" + elements, k -> bytes(type, elements, random));
		model.tensor(name, dimensions, type.getCode(), bytes);
	}

	/**
	 * Generates the bytes of a tensor: random codes with a small half-precision scale in each block,
	 * so every value is finite, or values near one for an unquantised tensor.
	 *
	 * @param type   the type
	 * @param count  the element count
	 * @param random the source of codes
	 * @return the bytes
	 */
	private static byte[] bytes(GgmlType type, long count, Random random) {
		int blocks = (int) (count / type.getBlockSize());
		byte[] bytes = new byte[blocks * type.getTypeSize()];
		random.nextBytes(bytes);

		ByteBuffer buffer = ByteBuffer.wrap(bytes);
		byte[] scale = GgufTestFile.f16(1.0f / 64);
		for (int b = 0; b < blocks; b++) {
			int at = b * type.getTypeSize();
			if (type == GgmlType.F32) {
				buffer.put(at, GgufTestFile.f32(1.0f + random.nextFloat() / 16));
			} else {
				buffer.put(at, scale);
				if (type == GgmlType.Q4_K) buffer.put(at + 2, scale);
			}
		}
		return bytes;
	}

	/** Returns the heap pools. */
	private static List<MemoryPoolMXBean> heapPools() {
		return ManagementFactory.getMemoryPoolMXBeans().stream()
				.filter(p -> p.getType() == MemoryType.HEAP).collect(Collectors.toList());
	}

	/** Resets the peak usage of every heap pool to its current usage. */
	private static void resetHeapPeaks() {
		heapPools().forEach(MemoryPoolMXBean::resetPeakUsage);
	}

	/**
	 * Returns the sum of the heap pools' peak usage since the last reset, an upper bound on the
	 * heap in use at any moment, since the pools need not peak together.
	 *
	 * @return the peak, in bytes
	 */
	private static long peakHeap() {
		return heapPools().stream().mapToLong(p -> p.getPeakUsage().getUsed()).sum();
	}

	/** Returns the heap in use now. */
	private static long usedHeap() {
		return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
	}
}
