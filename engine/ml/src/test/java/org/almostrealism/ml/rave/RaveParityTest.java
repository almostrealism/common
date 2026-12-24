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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.ReferenceActivations;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;

/**
 * Numerical parity of the RAVE autoencoder against the reference implementation, over a fixture
 * that {@code engine/ml/scripts/dump_rave_references.py} writes on a host with published weights
 * (see {@code engine/ml/docs/rave.md}). The fixture directory holds the checkpoint's weights under
 * their published names and these reference activations of one seeded run:
 *
 * <ul>
 *   <li>{@code rave_input}: the {@code [1, 1, samples]} input audio;</li>
 *   <li>{@code rave_bands}: the multiband analysis of the input, {@code [1, 16, samples / 16]};</li>
 *   <li>{@code rave_resynthesis}: the multiband synthesis of {@code rave_bands};</li>
 *   <li>{@code rave_encoded}: the raw encoder output, {@code [1, 256, frames]};</li>
 *   <li>{@code rave_noise}: the uniform noise the reference decoder used;</li>
 *   <li>{@code rave_decoded}: the decoder's audio for the posterior mean, with that noise;</li>
 *   <li>{@code rave_use_noise}: 1 when the reference decoder added its noise branch, else 0.</li>
 * </ul>
 *
 * <p>The test is skipped, with a message saying where it looked and which setting names the
 * fixture's location, when no fixture is present; a host that declares the location and lacks
 * the fixture fails instead. No fixture is committed: it is produced from weights this
 * repository does not distribute.</p>
 */
public class RaveParityTest extends RaveTestBase {

	/** The setting naming the fixture directory. */
	private static final String FIXTURE_PROPERTY = "AR_RAVE_FIXTURE";

	/** Candidate locations of the fixture. */
	private static final String[] FIXTURE_DIRS = {
			System.getProperty(FIXTURE_PROPERTY, System.getenv(FIXTURE_PROPERTY)),
			"target/test-classes/rave-v1-references",
			"engine/ml/target/test-classes/rave-v1-references"
	};

	/** Permitted largest error of a stage, as a fraction of the reference's largest magnitude. */
	private static final double TOLERANCE = 1e-3;

	/**
	 * The multiband analysis and synthesis, the encoder and the decoder each reproduce the
	 * reference's output for the reference's input.
	 *
	 * @throws IOException if the fixture cannot be read
	 */
	@Test(timeout = 2400000)
	public void matchesTheReferenceImplementation() throws IOException {
		File dir = ReferenceActivations.firstExisting(FIXTURE_DIRS, "rave_encoded");
		requireLocalResource("RAVE parity fixture written by engine/ml/scripts/dump_rave_references.py (tried "
				+ Arrays.toString(FIXTURE_DIRS) + ")", FIXTURE_PROPERTY, dir != null);

		ReferenceActivations references = new ReferenceActivations(dir);
		StateDictionary weights = new StateDictionary(dir.getPath());
		try {
			boolean useNoise = references.collection("rave_use_noise").toDouble(0) > 0.5;
			RaveConfig published = RaveConfig.v1();
			RaveConfig config = new RaveConfig(published.getSampleRate(), published.getBands(),
					published.getCapacity(), published.getLatentSize(), published.getRatios(),
					published.getResidualKernel(), published.getDilations(), published.getNoiseRatios(),
					published.getNoiseBands(), useNoise);
			Rave rave = new Rave(config, weights);

			PackedCollection input = references.collection("rave_input");
			int samples = input.getShape().getTotalSize();
			int frames = rave.latentFrames(samples);
			input = input.reshape(shape(1, 1, samples));

			PdslLoader loader = new PdslLoader();
			Map<String, Object> bank = Map.of("bank", weights.require(RaveCodec.BANK));
			Block analysis = loader.buildLayer(loader.parseResource(RaveCodec.ASSET),
					"rave_multiband_analysis", input.getShape(), bank);
			PackedCollection bands = forward(analysis, input);
			assertMatches("bands", references.collection("rave_bands", bands.getShape()), bands);

			Block synthesis = loader.buildLayer(loader.parseResource(RaveCodec.ASSET),
					"rave_multiband_synthesis", bands.getShape(), bank);
			PackedCollection resynthesis = forward(synthesis, references.collection("rave_bands", bands.getShape()));
			assertMatches("resynthesis", references.collection("rave_resynthesis", input.getShape()), resynthesis);

			PackedCollection encoded = forward(rave.encoder(1, samples), input);
			assertMatches("encoded", references.collection("rave_encoded", encoded.getShape()), encoded);

			TraversalPolicy noiseShape = config.noiseShape(1, frames);
			PackedCollection noise = useNoise ? references.collection("rave_noise", noiseShape) : null;
			PackedCollection latent = rave.posteriorMean(cp(references.collection("rave_encoded",
					encoded.getShape()))).evaluate();
			PackedCollection decoded = forward(rave.decoder(1, frames, noise == null ? null : cp(noise)), latent);
			assertMatches("decoded", references.collection("rave_decoded", decoded.getShape()), decoded);
		} finally {
			references.destroy();
			weights.destroy();
		}
	}

	/**
	 * Logs and asserts the largest difference of a stage from its reference, relative to the
	 * reference's largest magnitude. Both are computed on the device.
	 *
	 * @param stage     the stage label
	 * @param reference the reference output
	 * @param actual    the computed output
	 */
	private void assertMatches(String stage, PackedCollection reference, PackedCollection actual) {
		double error = largestDeviation(reference, actual);
		double scale = largestDeviation(0.0, reference);
		log(stage + " largestError=" + error + " referenceMax=" + scale);
		assertAllFinite(stage, actual);
		assertTrue(stage + " differs from the reference by " + error + " (reference max " + scale + ")",
				error <= TOLERANCE * Math.max(scale, 1e-6));
	}
}
