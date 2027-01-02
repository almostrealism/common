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

package org.almostrealism.ml.audio;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.ResamplingConfig;
import org.almostrealism.ml.SAMEResamplingTestBase;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Pins the stage sequences of the {@link SAMEAutoEncoder} encoder and decoder.
 *
 * <p>Two references are used. The first is the Java assembly the encoder and decoder were built
 * with before their stage order moved into a PDSL asset: a {@link SequentialBlock} of the patch
 * fold ({@link PatchedPretransform}), the learned-resampling block, the per-frame latent projection
 * ({@code /pdsl/channel_projection.pdsl}, its biased or unbiased layer chosen by the presence of the
 * bias) and the bottleneck. That assembly is rebuilt here from the same public stages, so it does not
 * depend on {@link SAMEAutoEncoder} keeping it, and every stage of it is code the migration did not
 * change. The second reference is a set of output values captured from that Java assembly before the
 * migration, with the seeded weights of {@link SAMEAutoEncoderFixture} and the seeded inputs below, so
 * the pin holds even though the Java assembly no longer exists in production code.</p>
 *
 * <p>The configuration is the fixture's small one, which still runs every stage: a two-sample patch
 * fold of stereo audio, stride-two resampling blocks of two layers whose second layer runs on
 * midpoint-shifted chunks, a three-kernel decoder mapping, a biased and an unbiased latent projection,
 * and a SoftNorm bottleneck with a running standard deviation, so the decode side rescales too.</p>
 */
public class SAMEAutoEncoderAssetTest extends SAMEResamplingTestBase {

	/** Audio channels of the fixture. */
	private static final int CHANNELS = SAMEAutoEncoderFixture.CHANNELS;

	/** Samples the fixture folds into each frame. */
	private static final int PATCH = SAMEAutoEncoderFixture.PATCH;

	/** Latent channels of the fixture. */
	private static final int LATENT = SAMEAutoEncoderFixture.LATENT;

	/** Length of the encoded clip: sixteen frames, four encoder chunks, so both chunkings of the stack apply. */
	private static final int SAMPLES = 32;

	/** Latent frames of a {@link #SAMPLES}-sample clip (the downsampling ratio is four). */
	private static final int LATENT_LEN = 8;

	/** Weight key prefix of the encoder's learned-resampling block. */
	private static final String ENCODER_RESAMPLING = "encoder.layers.0";

	/** Weight key prefix of the encoder's latent projection. */
	private static final String ENCODER_PROJECTION = "encoder.layers.2";

	/** Weight key prefix of the decoder's latent projection. */
	private static final String DECODER_PROJECTION = "decoder.layers.1";

	/** Weight key prefix of the decoder's learned-resampling block. */
	private static final String DECODER_RESAMPLING = "decoder.layers.3";

	/** The latent projection asset the pre-migration assembly loaded for its projection stage. */
	private static final String PROJECTION_ASSET = "/pdsl/channel_projection.pdsl";

	/** Seed of the clip the encoder tests encode. */
	private static final long CLIP_SEED = 8191L;

	/** Seed of the latent the decoder tests decode. */
	private static final long LATENT_SEED = 6151L;

	/**
	 * Largest difference between the asset and the Java assembly, relative to the largest magnitude
	 * of the assembly's output. Both run the same stages in the same order, so they agree to rounding.
	 */
	private static final double ASSEMBLY_TOLERANCE = 1e-6;

	/**
	 * Largest difference from the values captured before the migration, relative to their largest
	 * magnitude. The values were computed in single precision, so this leaves room for a backend that
	 * rounds differently, and for one that computes in double precision.
	 */
	private static final double GOLDEN_TOLERANCE = 1e-4;

	/**
	 * The latent, {@code [1, LATENT, LATENT_LEN]} in row-major order, that the Java assembly of
	 * {@code SAMEAutoEncoder.encoder} produced for the fixture's weights and the clip of
	 * {@link #CLIP_SEED}, captured before the encoder's stage order moved into the
	 * {@code same_autoencoder.pdsl} asset.
	 */
	private static final double[] MASTER_LATENT = {
			-48.16611099243164, -45.19217300415039, -56.857669830322266, -21.11707305908203,
			-62.27202224731445, -45.96714401245117, -67.71965789794922, -81.37061309814453,
			-70.8219223022461, -71.15271759033203, -75.84976196289062, -19.495264053344727,
			-94.34453582763672, -68.2876968383789, -106.7811050415039, -139.67327880859375,
			55.422271728515625, 55.04246139526367, 63.35072708129883, 8.569873809814453,
			67.89000701904297, 38.32139205932617, 64.19934844970703, 90.62371826171875
	};

	/**
	 * The audio, {@code [1, CHANNELS, SAMPLES]} in row-major order, that the Java assembly of
	 * {@code SAMEAutoEncoder.decoder} produced for the fixture's weights and the latent of
	 * {@link #LATENT_SEED}, captured before the decoder's stage order moved into the
	 * {@code same_autoencoder.pdsl} asset.
	 */
	private static final double[] MASTER_AUDIO = {
			-170.3412628173828, 23.709457397460938, -122.95114135742188, 108.27593994140625,
			-118.1386947631836, 106.25187683105469, -108.91096496582031, 104.62665557861328,
			-98.01875305175781, 111.49014282226562, -91.43132781982422, 113.93932342529297,
			-103.21461486816406, 96.37832641601562, -120.5877456665039, 81.24543762207031,
			-139.6946563720703, 91.64996337890625, -128.5985870361328, 102.98777770996094,
			-114.76183319091797, 103.97432708740234, -112.96817779541016, 100.1181869506836,
			-115.17733001708984, 96.01715087890625, -123.6573486328125, 95.6375732421875,
			-134.2727813720703, 94.21896362304688, -55.56193542480469, 115.28663635253906,
			-19.7808780670166, 220.3291015625, -203.10813903808594, 265.5036926269531,
			-195.36334228515625, 264.1614990234375, -197.10072326660156, 284.20416259765625,
			-201.83895874023438, 273.2398681640625, -201.25308227539062, 280.85247802734375,
			-191.03981018066406, 277.491455078125, -180.8626708984375, 279.24029541015625,
			-186.4534912109375, 279.7481689453125, -201.910888671875, 266.8623046875,
			-200.13796997070312, 266.90130615234375, -197.8361053466797, 277.19110107421875,
			-194.6841583251953, 275.5814514160156, -194.19143676757812, 277.9284973144531,
			-191.72909545898438, 273.56658935546875, -168.5940704345703, 189.28790283203125
	};

	/** Builder of the small autoencoder and its seeded weights. */
	private final SAMEAutoEncoderFixture fixture = new SAMEAutoEncoderFixture();

	/**
	 * The encoder computes what the Java assembly of patch fold, resampling block, biased latent
	 * projection and bottleneck computed.
	 */
	@Test(timeout = 300000)
	public void encoderMatchesJavaAssembly() {
		StateDictionary weights = fixture.weights();
		PackedCollection clip = clip();

		PackedCollection expected = evalBlock(javaEncoder(weights), clip);
		PackedCollection actual = evalBlock(fixture.autoencoder(weights).encoder(1, SAMPLES), clip);
		assertMatches("encoder", actual, expected.toArray(), ASSEMBLY_TOLERANCE);
	}

	/**
	 * The decoder computes what the Java assembly of bottleneck decode, biased latent projection,
	 * resampling block and patch unfold computed.
	 */
	@Test(timeout = 300000)
	public void decoderMatchesJavaAssembly() {
		StateDictionary weights = fixture.weights();
		PackedCollection latent = latent();

		PackedCollection expected = evalBlock(javaDecoder(weights), latent);
		PackedCollection actual = evalBlock(fixture.autoencoder(weights).decoder(1, LATENT_LEN), latent);
		assertMatches("decoder", actual, expected.toArray(), ASSEMBLY_TOLERANCE);
	}

	/**
	 * With checkpoints whose latent projections carry no bias, the encoder and decoder compute what
	 * the Java assembly computed with the unbiased projection layer.
	 */
	@Test(timeout = 300000)
	public void unbiasedProjectionsMatchJavaAssembly() {
		StateDictionary weights = withoutProjectionBiases(fixture.weights());
		SAMEAutoEncoder autoencoder = fixture.autoencoder(weights);
		PackedCollection clip = clip();
		PackedCollection latent = latent();

		PackedCollection expectedLatent = evalBlock(javaEncoder(weights), clip);
		PackedCollection actualLatent = evalBlock(autoencoder.encoder(1, SAMPLES), clip);
		assertMatches("unbiased encoder", actualLatent, expectedLatent.toArray(), ASSEMBLY_TOLERANCE);

		PackedCollection expectedAudio = evalBlock(javaDecoder(weights), latent);
		PackedCollection actualAudio = evalBlock(autoencoder.decoder(1, LATENT_LEN), latent);
		assertMatches("unbiased decoder", actualAudio, expectedAudio.toArray(), ASSEMBLY_TOLERANCE);
	}

	/**
	 * The encoder produces the latent the Java assembly produced before the migration.
	 */
	@Test(timeout = 300000)
	public void encoderMatchesMasterGoldenValues() {
		SAMEAutoEncoder autoencoder = fixture.autoencoder(fixture.weights());
		PackedCollection latent = evalBlock(autoencoder.encoder(1, SAMPLES), clip());
		assertMatches("encoder golden", latent, MASTER_LATENT, GOLDEN_TOLERANCE);
	}

	/**
	 * The decoder produces the audio the Java assembly produced before the migration.
	 */
	@Test(timeout = 300000)
	public void decoderMatchesMasterGoldenValues() {
		SAMEAutoEncoder autoencoder = fixture.autoencoder(fixture.weights());
		PackedCollection audio = evalBlock(autoencoder.decoder(1, LATENT_LEN), latent());
		assertMatches("decoder golden", audio, MASTER_AUDIO, GOLDEN_TOLERANCE);
	}

	/**
	 * An encoder latent projection whose weight does not hold {@code latent * width} values is
	 * rejected before the layer is built, naming the key and the required shape, and so is one whose
	 * weight is missing.
	 */
	@Test(timeout = 60000)
	public void encoderRejectsMisshapenProjection() {
		assertProjectionRejected(withProjectionWeight(ENCODER_PROJECTION, shape(LATENT + 1, 4)),
				true, ENCODER_PROJECTION);
		assertProjectionRejected(withProjectionWeight(ENCODER_PROJECTION, null), true, ENCODER_PROJECTION);
	}

	/**
	 * A decoder latent projection whose weight does not hold {@code width * latent} values is
	 * rejected before the layer is built, naming the key and the required shape, and so is one whose
	 * weight is missing.
	 */
	@Test(timeout = 60000)
	public void decoderRejectsMisshapenProjection() {
		assertProjectionRejected(withProjectionWeight(DECODER_PROJECTION, shape(4, LATENT + 1)),
				false, DECODER_PROJECTION);
		assertProjectionRejected(withProjectionWeight(DECODER_PROJECTION, null), false, DECODER_PROJECTION);
	}

	/**
	 * Asserts that building the encoder or the decoder over {@code weights} throws an
	 * {@link IllegalArgumentException} whose message names {@code key} and the required shape.
	 *
	 * @param weights the weights, with a defective projection under {@code key}
	 * @param encoder whether to build the encoder (otherwise the decoder)
	 * @param key     the weight key prefix of the defective projection
	 */
	private void assertProjectionRejected(StateDictionary weights, boolean encoder, String key) {
		SAMEAutoEncoder autoencoder = fixture.autoencoder(weights);
		int width = fixture.config(encoder).getOutChannels();
		String required = encoder ? "(" + LATENT + ", " + width + ")"
				: "(" + fixture.config(false).getInChannels() + ", " + LATENT + ")";

		try {
			if (encoder) {
				autoencoder.encoder(1, SAMPLES);
			} else {
				autoencoder.decoder(1, LATENT_LEN);
			}
		} catch (IllegalArgumentException e) {
			PackedCollection weight = weights.get(key + ".weight");
			String expected = weight == null ? "Missing weight " + key + ".weight of shape " + required
					: "Weight " + key + ".weight has shape " + weight.getShape() + ", not " + required;
			assertEquals(expected, e.getMessage());
			return;
		}

		throw new AssertionError((encoder ? "encoder" : "decoder") + " must reject the projection under " + key);
	}

	/**
	 * A copy of the fixture's weights whose projection weight under {@code key} is replaced by a
	 * zero-filled collection of {@code shape}, or removed when {@code shape} is null.
	 *
	 * @param key   the weight key prefix of the projection
	 * @param shape the replacement weight shape, or null to remove the weight
	 * @return the modified weights
	 */
	private StateDictionary withProjectionWeight(String key, TraversalPolicy shape) {
		Map<String, PackedCollection> entries = new HashMap<>(fixture.weights().getAllWeights());
		if (shape == null) {
			entries.remove(key + ".weight");
		} else {
			entries.put(key + ".weight", new PackedCollection(shape));
		}

		return new StateDictionary(entries);
	}

	/**
	 * The Java assembly of the encoder, as {@code SAMEAutoEncoder.encoder} built it before its stage
	 * order moved into the {@code same_autoencoder.pdsl} asset.
	 *
	 * @param weights the autoencoder weights, in the layout of {@link SAMEAutoEncoderFixture#weights()}
	 * @return the encoder, {@code [1, CHANNELS, SAMPLES]} to {@code [1, LATENT, LATENT_LEN]}
	 */
	private Block javaEncoder(StateDictionary weights) {
		ResamplingConfig config = fixture.config(true);
		int frames = SAMPLES / PATCH;

		SequentialBlock encoder = new SequentialBlock(shape(1, CHANNELS, SAMPLES));
		encoder.add(new PatchedPretransform(CHANNELS, PATCH).encode(1, SAMPLES));
		encoder.add(transformerResamplingBlock(1, frames, config, weights, ENCODER_RESAMPLING));
		encoder.add(javaProjection(weights, ENCODER_PROJECTION,
				shape(1, config.getOutChannels(), LATENT_LEN)));
		encoder.add(new SoftNormBottleneck(weights, LATENT).bottleneck(1, LATENT_LEN));
		return encoder;
	}

	/**
	 * The Java assembly of the decoder, as {@code SAMEAutoEncoder.decoder} built it before its stage
	 * order moved into the {@code same_autoencoder.pdsl} asset.
	 *
	 * @param weights the autoencoder weights, in the layout of {@link SAMEAutoEncoderFixture#weights()}
	 * @return the decoder, {@code [1, LATENT, LATENT_LEN]} to {@code [1, CHANNELS, SAMPLES]}
	 */
	private Block javaDecoder(StateDictionary weights) {
		ResamplingConfig config = fixture.config(false);
		int frames = LATENT_LEN * config.getStride();

		SequentialBlock decoder = new SequentialBlock(shape(1, LATENT, LATENT_LEN));
		decoder.add(new SoftNormBottleneck(weights, LATENT).decode(1, LATENT_LEN));
		decoder.add(javaProjection(weights, DECODER_PROJECTION, shape(1, LATENT, LATENT_LEN)));
		decoder.add(transformerResamplingBlock(1, LATENT_LEN, config, weights, DECODER_RESAMPLING));
		decoder.add(new PatchedPretransform(CHANNELS, PATCH).decode(1, frames));
		return decoder;
	}

	/**
	 * The latent projection stage of the pre-migration assembly: the {@code channel_projection} layer,
	 * or {@code channel_projection_no_bias} when the checkpoint holds no bias, bound to the weights
	 * under {@code key}.
	 *
	 * @param weights    the autoencoder weights
	 * @param key        the weight key prefix of the projection
	 * @param inputShape the projection input, {@code [batch, in, length]}
	 * @return the projection block
	 */
	private Block javaProjection(StateDictionary weights, String key, TraversalPolicy inputShape) {
		Map<String, Object> args = new HashMap<>();
		args.put("projection", weights.group(key));

		String layer = weights.containsKey(key + ".bias") ? "channel_projection" : "channel_projection_no_bias";
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(PROJECTION_ASSET), layer, inputShape, args);
	}

	/**
	 * A copy of the given weights without the biases of the two latent projections.
	 *
	 * @param weights the weights to copy
	 * @return the weights, minus {@code encoder.layers.2.bias} and {@code decoder.layers.1.bias}
	 */
	private StateDictionary withoutProjectionBiases(StateDictionary weights) {
		Map<String, PackedCollection> entries = new HashMap<>(weights.getAllWeights());
		entries.remove(ENCODER_PROJECTION + ".bias");
		entries.remove(DECODER_PROJECTION + ".bias");
		return new StateDictionary(entries);
	}

	/**
	 * The seeded stereo clip the encoder tests encode.
	 *
	 * @return the clip, {@code [1, CHANNELS, SAMPLES]}
	 */
	private PackedCollection clip() {
		return new PackedCollection(shape(1, CHANNELS, SAMPLES)).randnFill(new Random(CLIP_SEED));
	}

	/**
	 * The seeded latent the decoder tests decode.
	 *
	 * @return the latent, {@code [1, LATENT, LATENT_LEN]}
	 */
	private PackedCollection latent() {
		return new PackedCollection(shape(1, LATENT, LATENT_LEN)).randnFill(new Random(LATENT_SEED));
	}

	/**
	 * Asserts that a computed output has the expected number of values, that every value is finite,
	 * and that it differs from the expected values by at most {@code relativeTolerance} times their
	 * largest magnitude. This runs at the top of the test stack, where reading a collection to host
	 * values is permitted.
	 *
	 * @param stage             the label reported on failure
	 * @param actual            the computed output
	 * @param expected          the expected values, in row-major order
	 * @param relativeTolerance the permitted difference as a fraction of the largest expected magnitude
	 */
	private void assertMatches(String stage, PackedCollection actual, double[] expected,
							   double relativeTolerance) {
		double[] computed = actual.toArray();
		assertEquals(stage + " size", expected.length, computed.length);

		double scale = Arrays.stream(expected).map(Math::abs).max().orElse(0.0);
		double largest = 0.0;
		for (int i = 0; i < expected.length; i++) {
			if (!Double.isFinite(computed[i])) {
				throw new AssertionError(stage + " value " + i + " is " + computed[i]);
			}

			largest = Math.max(largest, Math.abs(computed[i] - expected[i]));
		}

		log(stage + " maxAbsDiff=" + largest + " scale=" + scale);
		if (!(largest <= relativeTolerance * scale)) {
			throw new AssertionError(stage + " differs by " + largest + ", more than "
					+ relativeTolerance + " of " + scale);
		}
	}
}
