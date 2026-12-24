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
import org.almostrealism.ml.SAMEResamplingTestBase;
import org.almostrealism.ml.StateDictionary;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

/**
 * Numerical parity of the released medium Stable Audio 3 components against reference outputs of
 * the published implementation: the medium transformer ({@link StableAudio3#mediumTransformer})
 * over one forward pass, and SAME-L ({@link SAMEAutoEncoder#large}) over an encode and a decode.
 * The comparisons are those of {@link StableAudio3TransformerParityTest} and
 * {@link SAMEAutoEncoderParityTest} for the small components, at the same thresholds; they have
 * not yet been run against the released medium weights.
 *
 * <p>Each test needs the extracted weights and a reference directory, located by a system property
 * or environment variable and otherwise skipped with a message naming what is missing. No weights or
 * references are bundled; {@code engine/ml/scripts/README.md} describes producing them on a host with
 * access to the gated release:</p>
 * <ul>
 *   <li>{@code AR_SA3_MEDIUM_DIT_WEIGHTS}: {@code extract_sa3_weights.py --target dit --variant medium}</li>
 *   <li>{@code AR_SA3_MEDIUM_DIT_REFERENCES}: {@code dump_sa3_dit_reference.py --variant medium}</li>
 *   <li>{@code AR_SAME_L_WEIGHTS}: {@code extract_sa3_weights.py --target ae --variant medium}</li>
 *   <li>{@code AR_SAME_L_REFERENCES}: {@code dump_same_references.py --variant large}</li>
 * </ul>
 */
public class StableAudio3MediumParityTest extends SAMEResamplingTestBase {

	/** Candidate locations for the extracted medium transformer weights. */
	private static final String[] DIT_WEIGHT_DIRS = {
			System.getProperty("AR_SA3_MEDIUM_DIT_WEIGHTS", System.getenv("AR_SA3_MEDIUM_DIT_WEIGHTS"))
	};

	/** Candidate locations for the medium transformer references. */
	private static final String[] DIT_REFERENCE_DIRS = {
			System.getProperty("AR_SA3_MEDIUM_DIT_REFERENCES", System.getenv("AR_SA3_MEDIUM_DIT_REFERENCES")),
			"target/test-classes/sa3-medium-dit-references",
			"engine/ml/target/test-classes/sa3-medium-dit-references"
	};

	/** Candidate locations for the extracted SAME-L weights. */
	private static final String[] AE_WEIGHT_DIRS = {
			System.getProperty("AR_SAME_L_WEIGHTS", System.getenv("AR_SAME_L_WEIGHTS"))
	};

	/** Candidate locations for the SAME-L references. */
	private static final String[] AE_REFERENCE_DIRS = {
			System.getProperty("AR_SAME_L_REFERENCES", System.getenv("AR_SAME_L_REFERENCES")),
			"target/test-classes/same-l-references",
			"engine/ml/target/test-classes/same-l-references"
	};

	/** Width of the conditioner's context tokens and global conditioning. */
	private static final int COND_DIM = 768;

	/** Context tokens: the padded prompt plus the duration token. */
	private static final int COND_SEQ_LEN = 257;

	/** Latent channels of the medium model and of SAME-L. */
	private static final int LATENT_DIM = 256;

	/** Latent length of the transformer reference dump (the dump script's default). */
	private static final int DIT_LATENT_LEN = 64;

	/** Audio channels of SAME-L. */
	private static final int CHANNELS = 2;

	/** Input length of the autoencoder reference dump (the dump script's default). */
	private static final int SAMPLES = 24576;

	/** Latent length corresponding to {@link #SAMPLES}. */
	private static final int AE_LATENT_LEN = 6;

	/** Permitted largest absolute error relative to the largest reference magnitude. */
	private static final double RELATIVE_TOLERANCE = 2e-2;

	/** Permitted relative error of the decoded RMS level. */
	private static final double LEVEL_TOLERANCE = 0.1;

	/** Required correlation between the decoded audio and the reference. */
	private static final double MINIMUM_CORRELATION = 0.9;

	/**
	 * The medium transformer reproduces the reference output, and the state entering the block
	 * stack, within a small fraction of the reference magnitude, and the tail of the state leaving it
	 * (see {@link StableAudio3TransformerParityTest#forwardMatchesReference()} for why only the tail).
	 *
	 * @throws IOException if a reference file cannot be read
	 */
	@Test(timeout = 2400000)
	public void transformerMatchesReference() throws IOException {
		File weightDir = firstExisting(DIT_WEIGHT_DIRS, "dit");
		File refDir = firstExisting(DIT_REFERENCE_DIRS, "dit_output");
		requireLocalResource("medium SA3 DiT weights (tried " + Arrays.toString(DIT_WEIGHT_DIRS) + ")",
				"AR_SA3_MEDIUM_DIT_WEIGHTS", weightDir != null);
		requireLocalResource("medium SA3 DiT references (tried " + Arrays.toString(DIT_REFERENCE_DIRS) + ")",
				"AR_SA3_MEDIUM_DIT_REFERENCES", refDir != null);

		DiffusionTransformerConfig config = StableAudio3.mediumTransformer(COND_DIM, COND_SEQ_LEN)
				.withSequenceLengths(DIT_LATENT_LEN, COND_SEQ_LEN);
		StateDictionary weights = new StateDictionary(weightDir.getPath());
		DiffusionTransformer transformer = new DiffusionTransformer(config, weights);
		try (PackedCollection x = loadShaped(refDir, "dit_x", 1, LATENT_DIM, DIT_LATENT_LEN);
			 PackedCollection t = loadShaped(refDir, "dit_t", 1, 1);
			 PackedCollection context = loadShaped(refDir, "dit_cross_attn_cond", 1, COND_SEQ_LEN, COND_DIM);
			 PackedCollection global = loadShaped(refDir, "dit_global_cond", 1, COND_DIM)) {
			PackedCollection output = transformer.forward(x, t, context, global);
			assertWithinRelative("output", output, loadFlat(refDir, "dit_output"), RELATIVE_TOLERANCE);
			assertWithinRelative("preTransformer", transformer.getPreTransformerState(),
					loadFlat(refDir, "dit_pre_transformer"), RELATIVE_TOLERANCE);

			PackedCollection post = transformer.getPostTransformerState();
			int prepended = post.getShape().length(1) - DIT_LATENT_LEN;
			try (PackedCollection tail = eval(cp(post).subset(shape(1, DIT_LATENT_LEN, LATENT_DIM), 0, prepended, 0))) {
				assertWithinRelative("postTransformer", tail, loadFlat(refDir, "dit_post_transformer"),
						RELATIVE_TOLERANCE);
			}
		} finally {
			transformer.destroy();
			weights.destroy();
		}
	}

	/**
	 * SAME-L reproduces the reference latent from the reference input and decodes the reference
	 * latent into audio that tracks the reference output (see {@link SAMEAutoEncoderParityTest} for
	 * why the decode is asserted on its agreement in level and shape rather than per sample).
	 *
	 * @throws IOException if a weight or reference file cannot be read
	 */
	@Test(timeout = 2400000)
	public void autoencoderMatchesReference() throws IOException {
		File weightDir = firstExisting(AE_WEIGHT_DIRS, "encoder.layers.0.mapping.weight");
		File refDir = firstExisting(AE_REFERENCE_DIRS, "ae_latent");
		requireLocalResource("SAME-L weights (tried " + Arrays.toString(AE_WEIGHT_DIRS) + ")",
				"AR_SAME_L_WEIGHTS", weightDir != null);
		requireLocalResource("SAME-L references (tried " + Arrays.toString(AE_REFERENCE_DIRS) + ")",
				"AR_SAME_L_REFERENCES", refDir != null);

		StateDictionary weights = new StateDictionary(weightDir.getPath());
		try (PackedCollection input = loadShaped(refDir, "ae_input", 1, CHANNELS, SAMPLES);
			 PackedCollection latent = loadShaped(refDir, "ae_latent", 1, LATENT_DIM, AE_LATENT_LEN)) {
			SAMEAutoEncoder autoencoder = SAMEAutoEncoder.large(weights);
			assertWithinRelative("runningStd", weights.get("bottleneck.running_std"),
					loadFlat(refDir, "ae_running_std"), 1e-4);

			PackedCollection encoded = evalBlock(autoencoder.encoder(1, SAMPLES), input);
			assertWithinRelative("latent", encoded, loadFlat(refDir, "ae_latent"), RELATIVE_TOLERANCE);

			float[] refOutput = loadFlat(refDir, "ae_output");
			PackedCollection decoded = evalBlock(autoencoder.decoder(1, AE_LATENT_LEN), latent);
			report("output", decoded, refOutput);
			assertTracksReference("output", decoded, refOutput, LEVEL_TOLERANCE, MINIMUM_CORRELATION);
		} finally {
			weights.destroy();
		}
	}
}
