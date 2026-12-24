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

package org.almostrealism.ml.rave;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

/**
 * The RAVE encoder and decoder assembled for inference on small synthetic weights: the shape at
 * every stage, reconstruction by the multiband decomposition alone, determinism, and the
 * posterior read from the encoder's output.
 */
public class RaveSyntheticTest extends RaveTestBase {

	/** Audio samples of the small configuration's tests: eight latent frames of 16 samples. */
	private static final int SAMPLES = 128;

	/**
	 * Every unit of the encoder has the documented output shape: the bands at a quarter of the
	 * rate, the capacity, two stages that halve the length and double the width, and the
	 * posterior's mean and scale.
	 */
	@Test(timeout = 600000)
	public void encoderShapesAtEveryStage() {
		RaveConfig config = smallConfig();
		Rave rave = new Rave(config, syntheticWeights(config, bank(config), 1));
		RaveEncoder encoder = rave.encoder(1, SAMPLES);

		assertShapes(encoder.getBlocks(), "[1, 4, 32]", "[1, 4, 32]", "[1, 8, 16]", "[1, 16, 8]", "[1, 8, 8]");

		PackedCollection output = forward(encoder, audio(1, SAMPLES, 3));
		assertEquals("[1, 8, 8]", dims(output.getShape()));
		assertAllFinite("encoder output", output);
	}

	/**
	 * Every unit of the decoder has the documented output shape: the projection to the widest
	 * width, an upsampling unit and three residual layers per stage, the synthesis of the bands
	 * and the multiband synthesis back to audio.
	 */
	@Test(timeout = 600000)
	public void decoderShapesAtEveryStage() {
		RaveConfig config = smallConfig();
		Rave rave = new Rave(config, syntheticWeights(config, bank(config), 2));
		RaveDecoder decoder = rave.decoder(1, 8, rave.uniformNoise(1, 8, new Random(4)));

		assertShapes(decoder.getBlocks(), "[1, 16, 8]",
				"[1, 8, 16]", "[1, 8, 16]", "[1, 8, 16]", "[1, 8, 16]",
				"[1, 4, 32]", "[1, 4, 32]", "[1, 4, 32]", "[1, 4, 32]",
				"[1, 4, 32]", "[1, 1, 128]");
		assertEquals("[1, 8, 4, 4]", dims(config.noiseShape(1, 8)));

		PackedCollection output = forward(decoder, uniform(new Random(5), -1, 1, 1, 4, 8));
		assertEquals("[1, 1, 128]", dims(output.getShape()));
		assertAllFinite("decoder output", output);
	}

	/**
	 * The multiband decomposition alone, as the autoencoder's own analysis and synthesis units
	 * build it with the published band count and attenuation (16 bands, 100 dB), reconstructs
	 * audio delayed by 16 samples, away from the ends.
	 */
	@Test(timeout = 900000)
	public void multibandDecompositionAloneReconstructs() {
		PackedCollection bank = pseudoQmfBank(16, 511, 100);
		int samples = 8192;
		PdslLoader loader = new PdslLoader();
		Map<String, Object> args = Map.of("bank", bank);
		Block analysis = loader.buildLayer(loader.parseResource(RaveCodec.ASSET), "rave_multiband_analysis",
				shape(1, 1, samples), args);
		Block synthesis = loader.buildLayer(loader.parseResource(RaveCodec.ASSET), "rave_multiband_synthesis",
				analysis.getOutputShape(), args);

		PackedCollection input = audio(1, samples, 9);
		PackedCollection bands = forward(analysis, input);
		assertEquals("[1, 16, 512]", dims(bands.getShape()));
		PackedCollection output = forward(synthesis, bands);

		int margin = bank.getShape().length(1);
		int span = samples - 2 * margin - 16;
		PackedCollection original = cp(input).reshape(shape(samples)).subset(shape(span), margin).evaluate();
		PackedCollection reconstructed = cp(output).reshape(shape(samples)).subset(shape(span), margin + 16).evaluate();
		double error = largestDeviation(original, reconstructed);
		log("multiband reconstruction error " + error);
		assertAllFinite("reconstruction", output);
		assertTrue("reconstruction error " + error, error >= 0 && error < 2.5e-3);
	}

	/**
	 * The encoder is deterministic, and so is the decoder given the same noise; different noise
	 * changes the decoded audio, so the noise branch contributes to it.
	 */
	@Test(timeout = 900000)
	public void encoderAndDecoderAreDeterministic() {
		RaveConfig config = smallConfig();
		StateDictionary weights = syntheticWeights(config, bank(config), 3);
		Rave rave = new Rave(config, weights);

		PackedCollection input = audio(1, SAMPLES, 6);
		PackedCollection first = forward(rave.encoder(1, SAMPLES), input);
		PackedCollection second = forward(rave.encoder(1, SAMPLES), input);
		assertEquals(0.0, largestDeviation(first, second), 0.0);

		PackedCollection latent = rave.posteriorMean(cp(first)).evaluate();
		PackedCollection decoded = forward(rave.decoder(1, 8, rave.uniformNoise(1, 8, new Random(8))), latent);
		PackedCollection again = forward(rave.decoder(1, 8, rave.uniformNoise(1, 8, new Random(8))), latent);
		assertEquals(0.0, largestDeviation(decoded, again), 0.0);

		PackedCollection otherNoise = forward(rave.decoder(1, 8, rave.uniformNoise(1, 8, new Random(9))), latent);
		assertTrue("the noise branch does not reach the output", largestDeviation(decoded, otherNoise) > 1e-6);
	}

	/**
	 * Without the noise branch the decoder is the waveform scaled by the loudness alone; with
	 * zero noise the noise branch adds nothing, so both decoders agree.
	 */
	@Test(timeout = 900000)
	public void zeroNoiseMatchesTheDecoderWithoutNoise() {
		RaveConfig noisy = smallConfig(true);
		RaveConfig quiet = smallConfig(false);
		StateDictionary weights = syntheticWeights(noisy, bank(noisy), 4);

		PackedCollection latent = uniform(new Random(12), -1, 1, 1, 4, 8);
		PackedCollection silent = new PackedCollection(noisy.noiseShape(1, 8));
		PackedCollection withZeroNoise = forward(new Rave(noisy, weights).decoder(1, 8, cp(silent)), latent);
		PackedCollection withoutNoise = forward(new Rave(quiet, weights).decoder(1, 8, null), latent);
		assertEquals(0.0, largestDeviation(withoutNoise, withZeroNoise), 1e-6);
	}

	/**
	 * The noise synthesis unit shapes the noise by the magnitudes it predicts: with a zero
	 * convolution weight every magnitude is the exponentiated sigmoid of the -5 offset, a flat
	 * spectrum, whose impulse response is that magnitude at sample 0, so every frame of every band
	 * is the matching frame of the noise scaled by it, laid end to end. The expectation is gathered
	 * from the noise by index on the device.
	 */
	@Test(timeout = 600000)
	public void noiseSynthesisScalesFlatSpectrumNoise() {
		int bands = 4;
		int noiseBands = 3;
		int frameLength = 4;
		int frames = 8;
		Map<String, Object> args = new HashMap<>();
		args.put("conv_weight", new PackedCollection(shape(bands * noiseBands, 4, 3)));
		args.put("conv_bias", new PackedCollection(shape(bands * noiseBands)).fill(RaveConfig.NOISE_OFFSET));
		args.put("kernel", 3);
		args.put("ratio", 2);
		args.put("batch", 1);
		args.put("frames", frames);
		args.put("bands", bands);
		args.put("noise_bands", noiseBands);
		args.put("frame_length", frameLength);
		args.put("basis", zeroPhaseImpulseResponseBasis(noiseBands, frameLength));
		PackedCollection noise = uniform(new Random(14), -1, 1, 1, frames, bands, frameLength);
		args.put("noise", cp(noise));

		PdslLoader loader = new PdslLoader();
		Block unit = loader.buildLayer(loader.parseResource(RaveCodec.ASSET), "rave_noise_synthesis",
				shape(1, 4, 16), args);
		PackedCollection output = forward(unit, uniform(new Random(15), -1, 1, 1, 4, 16));
		assertEquals("[1, 4, 32]", dims(output.getShape()));

		int total = bands * frames * frameLength;
		CollectionProducer index = integers(0, total);
		CollectionProducer band = floor(index.divide(c((double) frames * frameLength)));
		CollectionProducer within = mod(index, c((double) frames * frameLength));
		CollectionProducer source = floor(within.divide(c((double) frameLength))).multiply(c((double) bands * frameLength))
				.add(band.multiply(c((double) frameLength))).add(mod(within, c((double) frameLength)));
		CollectionProducer magnitude = pow(c(1.0).divide(exp(c(5.0)).add(c(1.0))), c(2.3)).multiply(c(2.0)).add(c(1e-7));
		PackedCollection expected = c(shape(total), cp(noise.reshape(shape(total))), source)
				.multiply(magnitude).reshape(shape(1, bands, frames * frameLength)).evaluate();
		assertEquals(0.0, largestDeviation(expected, output), 1e-6);
	}

	/**
	 * The posterior read from the encoder output splits the mean from the scale, and the standard
	 * deviation is the softplus of the scale plus the floor, so it is never below the floor.
	 */
	@Test(timeout = 600000)
	public void posteriorSplitsMeanAndScale() {
		RaveConfig config = smallConfig();
		Rave rave = new Rave(config, syntheticWeights(config, bank(config), 5));
		PackedCollection encoded = uniform(new Random(13), -3, 3, 1, 8, 8);

		PackedCollection mean = rave.posteriorMean(cp(encoded)).evaluate();
		PackedCollection std = rave.posteriorStd(cp(encoded)).evaluate();
		assertEquals("[1, 4, 8]", dims(mean.getShape()));
		assertEquals("[1, 4, 8]", dims(std.getShape()));

		assertEquals(0.0, largestDeviation(cp(encoded).subset(shape(1, 4, 8), 0, 0, 0).evaluate(), mean), 0.0);
		PackedCollection scale = cp(encoded).subset(shape(1, 4, 8), 0, 4, 0).evaluate();
		PackedCollection expected = log(exp(cp(scale)).add(c(1.0))).add(c(Rave.MINIMUM_STD)).evaluate();
		assertEquals(0.0, largestDeviation(expected, std), 1e-5);
	}

	/**
	 * Asserts the output shape of every block of a chain.
	 *
	 * @param blocks   the blocks
	 * @param expected the expected shapes, as {@code [d0, d1, ...]}
	 */
	private void assertShapes(List<Block> blocks, String... expected) {
		List<String> actual = blocks.stream().map(b -> dims(b.getOutputShape())).collect(Collectors.toList());
		log("stage shapes " + actual);
		assertEquals(List.of(expected), actual);
	}

	/**
	 * Formats the dimensions of a shape as {@code [d0, d1, ...]}.
	 *
	 * @param shape the shape
	 * @return the dimensions
	 */
	private String dims(TraversalPolicy shape) {
		return Arrays.toString(shape.extent());
	}

	/**
	 * Returns {@code [batch, 1, samples]} audio uniform in {@code [-1, 1)}.
	 *
	 * @param batch   the batch size
	 * @param samples the number of samples
	 * @param seed    the seed
	 * @return the audio
	 */
	private PackedCollection audio(int batch, int samples, long seed) {
		return uniform(new Random(seed), -1, 1, batch, 1, samples);
	}
}
