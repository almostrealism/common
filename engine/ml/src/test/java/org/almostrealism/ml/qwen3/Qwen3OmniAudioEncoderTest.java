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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.almostrealism.Ops;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.time.SignalTooShortException;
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
import java.util.function.Function;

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
 *
 * <p>The whole path from a waveform is checked the same way against the script's
 * {@code synthetic_wave}, whose expected rows were produced by</p>
 *
 * <pre>
 * python3 qwen3_omni_audio_reference.py &lt;checkpoint&gt; --synthetic-wave 152000 --rows 0 12 13 103 104 123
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

	/** Number of samples of the synthetic waveform encoded, 950 frames at Whisper's hop. */
	private static final int WAVE_SAMPLES = 152000;

	/** The reference's first four values of each of {@link #ROWS}, encoding the synthetic waveform. */
	private static final double[][] WAVE_VALUES = {
			{ 0.021810, 0.051760, 0.018328, -0.082093 },
			{ -0.001312, 0.006435, 0.013418, -0.054925 },
			{ -0.006246, 0.015167, -0.002993, -0.064322 },
			{ 0.002228, -0.004562, 0.009575, -0.061514 },
			{ 0.017336, -0.014550, 0.014880, -0.049764 },
			{ -0.000180, -0.006771, 0.030556, -0.018513 }
	};

	/** The reference's Euclidean norm of each of {@link #ROWS}, encoding the synthetic waveform. */
	private static final double[] WAVE_NORMS = { 1.396858, 1.180349, 1.235217, 1.191212, 1.054535, 0.986074 };

	/**
	 * Agreement required of the waveform's encoding, absolute for values and relative for norms:
	 * the features are computed in single precision here and in double precision by the reference,
	 * which leaves the norms about 3e-6 apart.
	 */
	private static final double WAVE_TOLERANCE = 2e-5;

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
	 * A waveform's features are its Whisper features, one frame per hop with the partial hop
	 * dropped, followed by zeros up to the encoder's input; a waveform too short for one hop, or
	 * for the reflect padding of half a 400-sample window, is rejected before anything is built.
	 */
	@Test(timeout = 120000)
	public void waveformFeaturesArePaddedWhisperFeatures() {
		Qwen3OmniAudioConfig config = new Qwen3OmniAudioConfig(128, 100, 480, 1280, 20, 8, 2048);
		Assert.assertEquals(3, config.frames(519));
		Assert.assertEquals(1, config.frames(201));
		Assert.assertEquals(0, config.frames(159));

		int samples = 519;
		int frames = config.frames(samples);
		PackedCollection wave = sin(integers(0, samples).multiply(c(0.37))).multiply(c(0.5)).evaluate();
		PackedCollection features = config.features(cp(wave)).evaluate();
		PackedCollection whisper = config.whisperLogMelSpectrogram(Qwen3OmniAudioConfig.WHISPER_FFT_SIZE,
				Qwen3OmniAudioConfig.WHISPER_HOP_SIZE, Qwen3OmniAudioConfig.WHISPER_SAMPLE_RATE, 128, cp(wave)).evaluate();

		int padded = config.paddedFrames(frames);
		Assert.assertEquals(config.inputShape(frames).getTotalSize(), features.getShape().getTotalSize());
		Assert.assertEquals(128 * padded, features.getShape().getTotalSize());
		for (int m = 0; m < 128; m++) {
			for (int t = 0; t < padded; t++) {
				double expected = t < frames ? whisper.toDouble(m * frames + t) : 0.0;
				Assert.assertEquals("band " + m + " frame " + t, expected, features.toDouble(m * padded + t), 1e-6);
			}
		}

		assertRejected("a waveform shorter than one hop", () -> config.features(integers(0, 159)));
		assertRejected("a waveform no longer than half a window", () -> config.features(integers(0, 200)));
	}

	/**
	 * A waveform of a clip too short for its features is refused as too short, whether it is short of
	 * one hop or of the reflect padding, and one sample more is accepted.
	 */
	@Test(timeout = 60000)
	public void shortWaveformsAreRefusedAsTooShort() {
		Qwen3OmniAudioConfig config = new Qwen3OmniAudioConfig(128, 100, 480, 1280, 20, 8, 2048);
		Qwen3OmniAudioConfig longHop = new Qwen3OmniAudioConfig(16000, 400, 320, 128, 100, 480, 1280, 20, 8, 2048);
		Assert.assertThrows(SignalTooShortException.class, () -> config.features(integers(0, 159)));
		Assert.assertThrows(SignalTooShortException.class, () -> config.features(integers(0, 200)));
		Assert.assertNotNull(config.features(integers(0, 201)));
		Assert.assertThrows(SignalTooShortException.class, () -> longHop.features(integers(0, 319)));
		Assert.assertNotNull(longHop.features(integers(0, 320)));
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

	/**
	 * The sizes the weights do not show are read from the encoder's section of
	 * {@code config.json}, and a section missing one of them is rejected.
	 *
	 * @throws JsonProcessingException if a test section cannot be parsed
	 */
	@Test(timeout = 60000)
	public void configSectionSuppliesWhatWeightsDoNotShow() throws JsonProcessingException {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("conv2d1.weight", new PackedCollection(shape(8, 1, 3, 3)));
		weights.put("conv_out.weight", new PackedCollection(shape(12, 8 * 16)));
		weights.put("proj2.weight", new PackedCollection(shape(24, 12)));

		try (StateDictionary tower = new StateDictionary(weights)) {
			Qwen3OmniAudioConfig config = Qwen3OmniAudioConfig.fromCheckpoint(tower, new ObjectMapper().readTree(
					"{\"num_mel_bins\":128,\"encoder_attention_heads\":4,\"n_window\":50,\"n_window_infer\":800}"));
			Assert.assertEquals(128, config.bands);
			Assert.assertEquals(100, config.chunkFrames);
			Assert.assertEquals(4, config.heads);
			Assert.assertEquals(8, config.windowChunks);

			JsonNode withoutWindow = new ObjectMapper().readTree(
					"{\"num_mel_bins\":128,\"encoder_attention_heads\":4,\"n_window_infer\":800}");
			assertRejected("a section without n_window",
					() -> Qwen3OmniAudioConfig.fromCheckpoint(tower, withoutWindow));
		}
	}

	/** The encoder's output rows agree with the reference encoder. */
	@Test(timeout = 2400000)
	@TestDepth(3)
	public void outputMatchesReference() throws Exception {
		Assume.assumeTrue("Skipping comparison test in pipeline profile", TestUtils.isComparisonTestEnabled());
		assertEncodingMatches(FRAMES, this::syntheticFeatures, VALUES, NORMS, TOLERANCE);
	}

	/**
	 * The whole audio path, from a waveform through {@link Qwen3OmniAudioConfig#features Whisper's
	 * features} to the encoder's output rows, agrees with the reference's {@code whisper_log_mel}
	 * followed by its encoder. The waveform is the script's {@code synthetic_wave} of
	 * {@link #WAVE_SAMPLES} samples, which yields the same 950 frames as the features of
	 * {@link #outputMatchesReference()}.
	 */
	@Test(timeout = 2400000)
	@TestDepth(3)
	public void waveformMatchesReference() throws Exception {
		Assume.assumeTrue("Skipping comparison test in pipeline profile", TestUtils.isComparisonTestEnabled());
		assertEncodingMatches(WAVE_SAMPLES / Qwen3OmniAudioConfig.WHISPER_HOP_SIZE,
				config -> config.features(cp(syntheticWave())).evaluate(), WAVE_VALUES, WAVE_NORMS, WAVE_TOLERANCE);
	}

	/**
	 * Encodes one clip with the checkpoint's audio tower and compares the output rows {@link #ROWS}
	 * with the reference: their first values absolutely, their norms relatively. Every difference is
	 * logged before any is asserted.
	 *
	 * @param frames    the clip's number of feature frames
	 * @param input     the encoder's input for the clip, given the configuration
	 * @param values    the reference's first values of each row
	 * @param norms     the reference's norm of each row
	 * @param tolerance the agreement required
	 * @throws Exception if the checkpoint cannot be read
	 */
	private void assertEncodingMatches(int frames, Function<Qwen3OmniAudioConfig, PackedCollection> input,
									   double[][] values, double[] norms, double tolerance) throws Exception {
		Assume.assumeTrue("Checkpoint not available at " + CHECKPOINT, Files.exists(Paths.get(CHECKPOINT)));
		try (StateDictionary checkpoint = new StateDictionary(CHECKPOINT)) {
			StateDictionary tower = checkpoint.group("thinker.audio_tower");
			Qwen3OmniAudioConfig config = Qwen3OmniAudioConfig.fromCheckpoint(tower, 128, 20, 50, 800);
			log("config=" + config);

			Map<String, Object> args = new HashMap<>();
			args.put("settings", config.toPdslSettings(frames));
			args.put("key_mask", config.keyMask(frames));

			long start = System.currentTimeMillis();
			PdslLoader loader = new PdslLoader();
			Model encoder = loader.buildModel(loader.parseResource("/pdsl/qwen3_omni_audio.pdsl"),
					"qwen3_omni_audio", config.inputShape(frames), tower, args);
			try (CompiledModel compiled = encoder.compile(false)) {
				log("buildMillis=" + (System.currentTimeMillis() - start));

				start = System.currentTimeMillis();
				double[] output = compiled.forward(input.apply(config)).toArray();
				log("encodeMillis=" + (System.currentTimeMillis() - start));
				Assert.assertEquals("output size", config.positions(frames) * config.output, output.length);

				double[] actualNorms = new double[ROWS.length];
				for (int r = 0; r < ROWS.length; r++) {
					int offset = ROWS[r] * config.output;
					double norm = 0;
					for (int i = 0; i < config.output; i++) norm += output[offset + i] * output[offset + i];
					actualNorms[r] = Math.sqrt(norm);
					log("row=" + ROWS[r] + " norm=" + actualNorms[r] + " expectedNorm=" + norms[r]);
					for (int i = 0; i < values[r].length; i++) {
						log("row=" + ROWS[r] + " i=" + i + " value=" + output[offset + i]
								+ " expected=" + values[r][i]);
					}
				}

				for (int r = 0; r < ROWS.length; r++) {
					int offset = ROWS[r] * config.output;
					for (int i = 0; i < values[r].length; i++) {
						Assert.assertEquals("row " + ROWS[r] + " value " + i,
								values[r][i], output[offset + i], tolerance);
					}
					Assert.assertEquals("row " + ROWS[r] + " norm", norms[r], actualNorms[r], tolerance * norms[r]);
				}
			}
		}
	}

	/**
	 * Asserts that an operation (creating a configuration, or computing features) throws
	 * {@link IllegalArgumentException}.
	 *
	 * @param description what makes the input invalid, for the failure message
	 * @param creation    the operation expected to fail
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
	 * Builds the reference script's {@code synthetic_wave} of {@link #WAVE_SAMPLES} samples.
	 *
	 * @return the waveform
	 */
	private PackedCollection syntheticWave() {
		return syntheticWave(WAVE_SAMPLES);
	}

	/**
	 * Builds the reference scripts' {@code synthetic_wave}:
	 * {@code 0.3 sin(0.0503 (i mod 1249)) + 0.2 sin(0.9 (i mod 331)) + 0.1 sin(2.1 (i mod 97))},
	 * scaled by 0.05 from sample 120000 on.
	 *
	 * @param samples the number of samples
	 * @return the waveform
	 */
	static PackedCollection syntheticWave(int samples) {
		Ops o = Ops.o();
		CollectionProducer i = o.integers(0, samples);
		CollectionProducer wave = o.sin(i.mod(1249.0).multiply(o.c(0.0503))).multiply(o.c(0.3))
				.add(o.sin(i.mod(331.0).multiply(o.c(0.9))).multiply(o.c(0.2)))
				.add(o.sin(i.mod(97.0).multiply(o.c(2.1))).multiply(o.c(0.1)));
		return o.greaterThan(o.c(120000.0), i, wave, wave.multiply(o.c(0.05))).evaluate();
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
