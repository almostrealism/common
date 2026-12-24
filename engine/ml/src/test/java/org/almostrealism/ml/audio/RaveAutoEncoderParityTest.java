/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.ml.audio;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

/**
 * Numerical parity of {@link RaveAutoEncoder} with the published model, against the weights and the
 * reference activations that {@code engine/ml/scripts/dump_rave_references.py} writes on a host that
 * has a published checkpoint. Without them the test is skipped with a message naming what is missing.
 *
 * <p>The stages are compared one at a time, each given the reference output of the one before it, so
 * that a failure names the first stage that differs, and then the encoder and the decoder are
 * compared as a whole. The noise the reference decoder drew is part of the dump and is the
 * excitation here, so the noise branch is compared sample by sample too.</p>
 */
public class RaveAutoEncoderParityTest extends RaveTestBase {

	/** Candidate locations of the weights. */
	private static final String[] WEIGHT_DIRS = {
			System.getProperty("AR_RAVE_WEIGHTS", System.getenv("AR_RAVE_WEIGHTS")),
			"target/test-classes/rave-weights",
			"engine/ml/target/test-classes/rave-weights"
	};

	/** Candidate locations of the reference activations. */
	private static final String[] REFERENCE_DIRS = {
			System.getProperty("AR_RAVE_REFERENCES", System.getenv("AR_RAVE_REFERENCES")),
			"target/test-classes/rave-references",
			"engine/ml/target/test-classes/rave-references"
	};

	/** The number of latent frames of the reference dump. */
	private static final int FRAMES = 8;

	/** Permitted largest error of one stage, as a fraction of the largest reference value. */
	private static final double STAGE_TOLERANCE = 1e-3;

	/** Permitted largest error of a whole encoder or decoder, as a fraction likewise. */
	private static final double MODEL_TOLERANCE = 1e-2;

	/**
	 * Every stage, and the whole encoder and decoder, reproduce the reference.
	 *
	 * @throws IOException if a weight or reference file cannot be read
	 */
	@Test(timeout = 1200000)
	public void matchesReference() throws IOException {
		File weightDir = firstExisting(WEIGHT_DIRS, RaveConfig.FILTER_BANK);
		File referenceDir = firstExisting(REFERENCE_DIRS, "audio");
		requireLocalResource("RAVE weights (tried " + Arrays.toString(WEIGHT_DIRS)
				+ "; see engine/ml/scripts/README.md)", "AR_RAVE_WEIGHTS", weightDir != null);
		requireLocalResource("RAVE reference activations (tried " + Arrays.toString(REFERENCE_DIRS)
				+ "; see engine/ml/scripts/README.md)", "AR_RAVE_REFERENCES", referenceDir != null);

		RaveConfig config = RaveConfig.published();
		int samples = FRAMES * config.getDownsamplingRatio();
		StateDictionary weights = new StateDictionary(weightDir.getPath());

		try {
			RaveAutoEncoder autoencoder = autoencoder(config, weights);
			PackedCollection audio = loadShaped(referenceDir, "audio", 1, 1, samples);
			PackedCollection latent = loadShaped(referenceDir, "latent", 1, config.getLatentDim(), FRAMES);
			PackedCollection excitation = loadShaped(referenceDir, "excitation",
					config.excitationShape(1, FRAMES).extent());

			assertStages(referenceDir, "encoder", autoencoder.encoder(1, samples), audio);
			assertStages(referenceDir, "decoder", autoencoder.decoder(1, FRAMES, cp(excitation)), latent);

			assertWithinRelative("latent", evalBlock(autoencoder.encoder(1, samples), audio),
					loadFlat(referenceDir, "latent"), MODEL_TOLERANCE);
			assertWithinRelative("output", evalBlock(autoencoder.decoder(1, FRAMES, cp(excitation)), latent),
					loadFlat(referenceDir, "output"), MODEL_TOLERANCE);
		} finally {
			weights.destroy();
		}
	}

	/**
	 * Compares every stage of a chain with its reference, giving each the reference output of the one
	 * before it. The references are named {@code <half>.<index>}.
	 *
	 * @param directory the reference directory
	 * @param half      {@code encoder} or {@code decoder}
	 * @param chain     the stages
	 * @param input     the input of the first
	 * @throws IOException if a reference cannot be read
	 */
	private void assertStages(File directory, String half, SequentialBlock chain,
							  PackedCollection input) throws IOException {
		int index = 0;
		for (Block stage : chain.getBlocks()) {
			String name = half + "." + index++;
			assertWithinRelative(name, evalBlock(stage, input), loadFlat(directory, name), STAGE_TOLERANCE);
			input = loadShaped(directory, name, stage.getOutputShape().extentShape().extent());
		}
	}
}
