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

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.almostrealism.util.TestUtils;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

/**
 * Checks {@link Qwen3OmniAudioConfig} and runs the audio encoder of the published
 * Qwen3-Omni-30B-A3B-Captioner checkpoint through {@code /pdsl/qwen3_omni_audio.pdsl}, comparing its
 * output with that of {@code engine/ml/scripts/qwen3_omni_audio_reference.py}, a numpy transcription
 * of the reference encoder that shares no code with the framework.
 *
 * <p>Both encode the same synthetic features, the script's {@code synthetic_mel}, so the encoder is
 * checked apart from the feature extraction. 950 frames are nine full chunks and a half chunk: 124
 * positions over two attention windows, the second partly padding, so the chunking, the partial
 * chunk, the windowed attention and its mask are all exercised. The expected rows were produced
 * by</p>
 *
 * <pre>
 * python3 qwen3_omni_audio_reference.py &lt;checkpoint&gt; --synthetic-mel 950 --rows 0 12 13 103 104 123
 * </pre>
 */
public class Qwen3OmniAudioEncoderTest extends TestSuiteBase {

	/** Directory the published checkpoint was downloaded to. */
	private static final String CHECKPOINT = "/Users/Shared/models/Qwen3-Omni-30B-A3B-Captioner";

	/** Number of frames of synthetic features encoded. */
	private static final int FRAMES = 950;

	/** The output rows compared: each window's ends and a chunk boundary. */
	private static final int[] ROWS = { 0, 12, 13, 103, 104, 123 };

	/** The reference's first four values of each of {@link #ROWS}. */
	private static final double[][] VALUES = {
			{ -0.007530, 0.009733, 0.008020, -0.057480 },
			{ -0.027339, -0.027567, 0.034605, -0.027277 },
			{ -0.022148, 0.006083, 0.010975, -0.061173 },
			{ -0.008590, -0.018881, 0.030152, -0.046971 },
			{ -0.011049, 0.016150, -0.004334, -0.079983 },
			{ -0.020903, 0.023328, 0.021203, -0.017124 }
	};

	/**
	 * Agreement required of each value, absolute, and of each norm, relative: the expected values
	 * are rounded to six decimals, and the two computations differ in summation order.
	 */
	private static final double TOLERANCE = 1e-5;

	/** The reference's Euclidean norm of each of {@link #ROWS}. */
	private static final double[] NORMS = { 1.155292, 1.117670, 1.200111, 1.106788, 1.141266, 1.136367 };

	/** The layout of a clip follows the reference's chunk and window arithmetic. */
	@Test(timeout = 60000)
	public void clipLayoutFollowsReference() {
		Qwen3OmniAudioConfig config = new Qwen3OmniAudioConfig(128, 100, 480, 1280, 20, 8, 2048);
		Assert.assertEquals(13, config.chunkRows);
		Assert.assertEquals(124, config.positions(FRAMES));
		Assert.assertEquals(130, config.positions(1000));
		Assert.assertEquals(7, config.positions(50));
		Assert.assertEquals(1, config.positions(1));
		Assert.assertEquals(2, config.windows(FRAMES));
		Assert.assertEquals(1600, config.paddedFrames(FRAMES));

		Map<String, Object> settings = config.toPdslSettings(FRAMES);
		Assert.assertEquals(16, settings.get("chunks"));
		Assert.assertEquals(104, settings.get("window_rows"));
		Assert.assertEquals(480 * 16, settings.get("downsampled_features"));

		double[] mask = config.keyMask(FRAMES).evaluate().toArray();
		Assert.assertEquals(2 * 104, mask.length);
		for (int i = 0; i < mask.length; i++) {
			Assert.assertEquals("mask " + i, i < 124 ? 1.0 : 0.0, mask[i], 0.0);
		}
	}

	/** Sizes that cannot describe an encoder are rejected when the configuration is created. */
	@Test(timeout = 60000)
	public void invalidSizesAreRejected() {
		assertRejected("a zero band count", () -> new Qwen3OmniAudioConfig(0, 100, 480, 1280, 20, 8, 2048));
		assertRejected("a negative output width", () -> new Qwen3OmniAudioConfig(128, 100, 480, 1280, 20, 8, -1));
		assertRejected("heads not dividing the width", () -> new Qwen3OmniAudioConfig(128, 100, 480, 1280, 3, 8, 2048));
	}

	/**
	 * The channel counts are read from the shapes of the convolution, the projection into the
	 * encoder's width and the output projection; the chunk and window lengths from the frames.
	 */
	@Test(timeout = 60000)
	public void checkpointSizesAreReadFromWeights() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("conv2d1.weight", new PackedCollection(shape(8, 1, 3, 3)));
		weights.put("conv_out.weight", new PackedCollection(shape(12, 8 * 16)));
		weights.put("proj2.weight", new PackedCollection(shape(24, 12)));

		try (StateDictionary tower = new StateDictionary(weights)) {
			Qwen3OmniAudioConfig config = Qwen3OmniAudioConfig.fromCheckpoint(tower, 128, 4, 50, 800);
			Assert.assertEquals(128, config.bands);
			Assert.assertEquals(100, config.chunkFrames);
			Assert.assertEquals(13, config.chunkRows);
			Assert.assertEquals(8, config.channels);
			Assert.assertEquals(12, config.width);
			Assert.assertEquals(4, config.heads);
			Assert.assertEquals(8, config.windowChunks);
			Assert.assertEquals(24, config.output);

			assertRejected("a window that is not a whole number of chunks",
					() -> Qwen3OmniAudioConfig.fromCheckpoint(tower, 128, 4, 50, 750));
			assertRejected("a zero half-chunk length",
					() -> Qwen3OmniAudioConfig.fromCheckpoint(tower, 128, 4, 0, 800));
			assertRejected("a negative half-chunk length",
					() -> Qwen3OmniAudioConfig.fromCheckpoint(tower, 128, 4, -50, 800));
			assertRejected("a zero window length",
					() -> Qwen3OmniAudioConfig.fromCheckpoint(tower, 128, 4, 50, 0));
			assertRejected("a negative window length",
					() -> Qwen3OmniAudioConfig.fromCheckpoint(tower, 128, 4, 50, -800));
		}
	}

	/** The encoder's output rows agree with the reference encoder. */
	@Test(timeout = 2400000)
	@TestDepth(3)
	public void outputMatchesReference() throws Exception {
		Assume.assumeTrue("Skipping comparison test in pipeline profile", TestUtils.isComparisonTestEnabled());
		Assume.assumeTrue("Checkpoint not available at " + CHECKPOINT, Files.exists(Paths.get(CHECKPOINT)));

		try (StateDictionary checkpoint = new StateDictionary(CHECKPOINT)) {
			StateDictionary tower = checkpoint.group("thinker.audio_tower");
			Qwen3OmniAudioConfig config = Qwen3OmniAudioConfig.fromCheckpoint(tower, 128, 20, 50, 800);
			log("config=" + config);

			Map<String, Object> args = new HashMap<>();
			args.put("settings", config.toPdslSettings(FRAMES));
			args.put("key_mask", config.keyMask(FRAMES));

			long start = System.currentTimeMillis();
			PdslLoader loader = new PdslLoader();
			Model encoder = loader.buildModel(loader.parseResource("/pdsl/qwen3_omni_audio.pdsl"),
					"qwen3_omni_audio", config.inputShape(FRAMES), tower, args);
			try (CompiledModel compiled = encoder.compile(false)) {
				log("buildMillis=" + (System.currentTimeMillis() - start));

				start = System.currentTimeMillis();
				double[] output = compiled.forward(syntheticFeatures(config)).toArray();
				log("encodeMillis=" + (System.currentTimeMillis() - start));
				Assert.assertEquals("output size", 124 * config.output, output.length);

				for (int r = 0; r < ROWS.length; r++) {
					int offset = ROWS[r] * config.output;
					double norm = 0;
					for (int i = 0; i < config.output; i++) norm += output[offset + i] * output[offset + i];
					norm = Math.sqrt(norm);
					log("row=" + ROWS[r] + " norm=" + norm + " expectedNorm=" + NORMS[r]);
					for (int i = 0; i < VALUES[r].length; i++) {
						log("row=" + ROWS[r] + " i=" + i + " value=" + output[offset + i]
								+ " expected=" + VALUES[r][i]);
						Assert.assertEquals("row " + ROWS[r] + " value " + i,
								VALUES[r][i], output[offset + i], TOLERANCE);
					}
					Assert.assertEquals("row " + ROWS[r] + " norm", NORMS[r], norm, TOLERANCE * NORMS[r]);
				}
			}
		}
	}

	/**
	 * Asserts that creating a configuration throws {@link IllegalArgumentException}.
	 *
	 * @param description what makes the configuration invalid, for the failure message
	 * @param creation    the creation expected to fail
	 */
	private static void assertRejected(String description, Runnable creation) {
		try {
			creation.run();
			Assert.fail(description + " was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}

	/**
	 * Builds the reference script's {@code synthetic_mel} features for {@link #FRAMES} frames,
	 * zero-padded to the encoder's input: band {@code m} at frame {@code t} is
	 * {@code 0.6 sin(0.05 t + 0.17 m) + 0.1 ((7 t + 13 m) mod 11) / 11 - 0.2}.
	 *
	 * @param config the encoder's configuration
	 * @return the {@code [bands, paddedFrames]} input
	 */
	private PackedCollection syntheticFeatures(Qwen3OmniAudioConfig config) {
		int padded = config.paddedFrames(FRAMES);
		CollectionProducer index = integers(0, config.bands * padded);
		CollectionProducer band = floor(index.divide(c((double) padded)));
		CollectionProducer frame = index.mod((double) padded);
		CollectionProducer tick = frame.multiply(c(7.0)).add(band.multiply(c(13.0))).mod(11.0).divide(c(11.0));
		CollectionProducer feature = sin(frame.multiply(c(0.05)).add(band.multiply(c(0.17)))).multiply(c(0.6))
				.add(tick.multiply(c(0.1))).add(c(-0.2));
		return greaterThan(c((double) FRAMES), frame, feature, c(0.0))
				.reshape(config.inputShape(FRAMES)).evaluate();
	}
}
