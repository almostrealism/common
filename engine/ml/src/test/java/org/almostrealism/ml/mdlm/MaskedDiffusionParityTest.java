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

package org.almostrealism.ml.mdlm;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.ReferenceActivations;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

/**
 * Numerical parity of the masked diffusion language model with the released
 * {@code kuleshov-group/mdlm-owt} checkpoint. The reference outputs come from
 * {@code engine/ml/scripts/dump_mdlm_reference.py} and the weights are the checkpoint snapshot
 * itself, read under their published names; neither is committed, so the test is skipped, with a
 * message naming what is missing and where it was looked for, unless both are present. Setting
 * {@code AR_MDLM_WEIGHTS} or {@code AR_MDLM_REFERENCES} declares that a host carries them, and the
 * test then fails rather than skips when they cannot be found. See the package's {@code README.md}
 * for how to produce the fixture.
 *
 * <p>The denoiser is compared on its logits. The reverse process is compared on the reference's
 * own logits, so that its checks do not depend on the denoiser's rounding: the SUBS
 * log-probabilities, one ancestral step with the uniform values the reference's draw consumed,
 * which must choose the same token at every position, and the noise-removal step.</p>
 */
public class MaskedDiffusionParityTest extends TestSuiteBase {
	/** Candidate locations of the checkpoint snapshot (first existing wins). */
	private static final String[] WEIGHT_DIRS = {
			System.getProperty("AR_MDLM_WEIGHTS", System.getenv("AR_MDLM_WEIGHTS")),
			"/workspace/mdlm-owt"
	};

	/** Candidate locations of the reference outputs (first existing wins). */
	private static final String[] REFERENCE_DIRS = {
			System.getProperty("AR_MDLM_REFERENCES", System.getenv("AR_MDLM_REFERENCES")),
			"target/test-classes/mdlm-references",
			"engine/ml/target/test-classes/mdlm-references"
	};

	/** Largest logit error, relative to the largest reference logit, of a single-precision reference. */
	private static final double SINGLE_PRECISION_TOLERANCE = 2e-3;

	/** Largest logit error, relative to the largest reference logit, of a bfloat16 reference. */
	private static final double HALF_PRECISION_TOLERANCE = 5e-2;

	/**
	 * The denoiser reproduces the reference logits, and the reverse process reproduces the
	 * reference's SUBS log-probabilities, its ancestral step and its noise removal.
	 *
	 * @throws IOException if the weights or the references cannot be read
	 */
	@Test(timeout = 30 * 60000)
	public void matchesReference() throws IOException {
		File weightDir = ReferenceActivations.firstExisting(WEIGHT_DIRS, "model.safetensors");
		ReferenceActivations references = ReferenceActivations.locate(REFERENCE_DIRS, "mdlm_logits");
		requireLocalResource("MDLM checkpoint snapshot holding model.safetensors (tried "
				+ Arrays.toString(WEIGHT_DIRS) + ")", "AR_MDLM_WEIGHTS", weightDir != null);
		requireLocalResource("MDLM reference outputs from dump_mdlm_reference.py (tried "
				+ Arrays.toString(REFERENCE_DIRS) + ")", "AR_MDLM_REFERENCES", references != null);

		try {
			PackedCollection ids = references.collection("mdlm_input_ids");
			int seqLen = ids.getShape().getTotalSize();
			MaskedDiffusionConfig config = MaskedDiffusionConfig.mdlmOwt(seqLen, 1);
			PackedCollection tokens = ids.reshape(config.getInputShape());
			PackedCollection expectedLogits = references.collection("mdlm_logits", config.getOutputShape());
			boolean half = references.collection("mdlm_half_precision").toDouble(0) > 0.5;

			MaskedDiffusionLanguageModel model = new MaskedDiffusionLanguageModel(config,
					new StateDictionary(weightDir.getPath()));
			try {
				double[] actual = model.forward(tokens, new PackedCollection(config.getNoiseLevelShape()),
						null, null).toArray();
				assertRelative("logits", expectedLogits.toArray(), actual,
						half ? HALF_PRECISION_TOLERANCE : SINGLE_PRECISION_TOLERANCE);
			} finally {
				model.destroy();
			}

			checkReverseProcess(config, references, tokens, expectedLogits);
		} finally {
			references.destroy();
		}
	}

	/**
	 * Checks the reverse process on the reference logits.
	 *
	 * @param config     the configuration
	 * @param references the reference outputs
	 * @param tokens     the token ids the reference read
	 * @param logits     the reference logits
	 * @throws IOException if a reference cannot be read
	 */
	private void checkReverseProcess(MaskedDiffusionConfig config, ReferenceActivations references,
									 PackedCollection tokens, PackedCollection logits) throws IOException {
		MaskedDiffusionSamplingStrategy strategy = new MaskedDiffusionSamplingStrategy(config);

		double[] logProbs = strategy.substitutionLogProbabilities(cp(logits), cp(tokens)).evaluate().toArray();
		double[] expectedLogProbs = references.collection("mdlm_log_probs", config.getOutputShape()).toArray();
		for (int i = 0; i < expectedLogProbs.length; i++) {
			double tolerance = 1e-3 * Math.max(1.0, Math.abs(expectedLogProbs[i]));
			Assert.assertEquals("log-probability " + i, expectedLogProbs[i], logProbs[i], tolerance);
		}

		PackedCollection times = references.collection("mdlm_step_times");
		PackedCollection uniform = references.collection("mdlm_step_uniform", config.getOutputShape());
		double[] stepped = strategy.step(cp(tokens), cp(logits),
				c(times.toDouble(0)), c(times.toDouble(1)), cp(uniform)).evaluate().toArray();
		Assert.assertArrayEquals("ancestral step",
				references.collection("mdlm_step_output").toArray(), stepped, 0.0);

		double[] denoised = strategy.step(cp(tokens), cp(logits),
				c(times.toDouble(1)), c(0.0), null).evaluate().toArray();
		Assert.assertArrayEquals("noise removal", references.collection("mdlm_denoised").toArray(), denoised, 0.0);
	}

	/**
	 * Asserts that every value is within a fraction of the largest expected magnitude.
	 *
	 * @param what     what is compared, for the message
	 * @param expected the reference values
	 * @param actual   the computed values
	 * @param relative the permitted error, relative to the largest expected magnitude
	 */
	private void assertRelative(String what, double[] expected, double[] actual, double relative) {
		Assert.assertEquals(what + " size", expected.length, actual.length);
		double scale = 0.0;
		double error = 0.0;
		for (int i = 0; i < expected.length; i++) {
			scale = Math.max(scale, Math.abs(expected[i]));
			error = Math.max(error, Math.abs(expected[i] - actual[i]));
		}

		log(what + " parity: maxReference=" + scale + " maxError=" + error);
		Assert.assertTrue(what + " differ from the reference by " + error, error <= relative * scale);
	}
}
