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

package org.almostrealism.ml.gptoss;

import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.RotationFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Records the cost of one gpt-oss decoder layer at the sizes of gpt-oss-20b, on synthetic weights
 * with the published names and shapes: the time to decode its MXFP4 experts, the time to compile
 * the layer, the number of compiled kernels, the time of a token's forward pass, and the peak
 * growth of the device memory the framework tracks. The experts' codes are zero, which changes
 * none of these costs; the other weights are random.
 *
 * <p>The profile is saved to {@code results/gpt_oss_block.xml} for the profile analyzer. The
 * checkpoint's two layers take about 10 GB of device memory, so the measurement is a long,
 * high-memory test: run it with {@code AR_LONG_TESTS} enabled and
 * {@code AR_HARDWARE_MEMORY_SCALE=7}.</p>
 */
public class GptOssBlockProfileTest extends TestSuiteBase implements RotationFeatures {
	/** Positions the full-attention caches hold in this measurement. */
	private static final int SEQ_LEN = 4096;

	/** Tokens decoded after the first, whose times are recorded. */
	private static final int STEPS = 4;

	/**
	 * Returns the configuration of gpt-oss-20b with two layers (the checkpoint's minimum, one of
	 * each attention type), a small vocabulary the layer does not read, and {@link #SEQ_LEN}
	 * positions.
	 *
	 * @return the configuration
	 */
	private static GptOssConfig targetConfig() {
		return new GptOssConfig(2880, 2880, 2, 64, 8, 64, 1024, SEQ_LEN, 128,
				32, 4, GptOssConfig.SWIGLU_ALPHA, 7.0, 1e-5,
				150000, 32.0, 4096, 32.0, 1.0);
	}

	/** One full-attention layer at the published sizes compiles, runs, and has its cost logged. */
	@Test(timeout = 2400000)
	@TestDepth(3)
	@TestProperties(longRunning = true, highMemory = true)
	public void fullAttentionLayerAtPublishedSizes() throws Exception {
		GptOssConfig config = targetConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 41, false);
		PackedCollection position = new PackedCollection(1);
		PackedCollection rope = computeYarnRopeFreqs(config.seqLen, config.headSize, config.ropeTheta,
				config.ropeFactor, config.ropeOriginalContext, config.ropeBetaFast,
				config.ropeBetaSlow).evaluate();
		OperationProfileNode profile = new OperationProfileNode("gpt_oss_block");

		try (StateDictionary published = synthetic.toStateDictionary();
			 MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			long before = sampler.trackedBytes();
			GptOssCheckpoint checkpoint = new GptOssCheckpoint(published, config);
			CompiledModel compiled = null;
			try {
				long start = System.nanoTime();
				checkpoint.setup().get().run();
				long decodeMillis = (System.nanoTime() - start) / 1000000;

				Map<String, Object> args = new HashMap<>();
				args.put("settings", config.toPdslSettings());
				args.put("block", checkpoint.group("model.layers.1"));
				args.put("rows", config.seqLen);
				args.put("rope", rope);
				args.put("position", p(position));

				PdslLoader loader = new PdslLoader();
				Model model = new Model(shape(1, config.dim));
				model.add(loader.buildLayer(loader.parseResource("/pdsl/gpt_oss.pdsl"),
						"gpt_oss_block", shape(1, config.dim), args));

				start = System.nanoTime();
				compiled = model.compile(false, profile);
				long compileMillis = (System.nanoTime() - start) / 1000000;

				PackedCollection input = synthetic.normal(0.0, 1.0, 1, config.dim);
				start = System.nanoTime();
				double[] output = compiled.forward(input).toArray();
				long firstMillis = (System.nanoTime() - start) / 1000000;

				start = System.nanoTime();
				for (int step = 1; step <= STEPS; step++) {
					position.fill(step);
					output = compiled.forward(input).toArray();
				}
				long stepMillis = (System.nanoTime() - start) / 1000000 / STEPS;
				sampler.sampleTracked();
				long peak = sampler.getPeakTracked() - before;

				for (int i = 0; i < output.length; i++) {
					Assert.assertTrue("output " + i + " is not finite", Double.isFinite(output[i]));
				}

				profile.save("results/gpt_oss_block.xml");
				log("decodeMillis=" + decodeMillis + " compileMillis=" + compileMillis
						+ " firstForwardMillis=" + firstMillis + " stepMillis=" + stepMillis
						+ " profiledLeafOperations=" + leaves(profile)
						+ " peakTrackedGrowthMB=" + (peak / MemoryPeakSampler.MB));
			} finally {
				if (compiled != null) compiled.destroy();
				checkpoint.destroy();
			}
		}
	}

	/**
	 * Counts the operations of a profile that contain no other operations: the kernels and host
	 * operations the compiled model runs.
	 *
	 * @param node the profile, or a node of it
	 * @return the number of leaf operations under it
	 */
	private static int leaves(OperationProfileNode node) {
		if (node.getChildren().isEmpty()) return 1;
		return node.getChildren().stream().mapToInt(GptOssBlockProfileTest::leaves).sum();
	}
}
