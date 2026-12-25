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

import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.SAMEResamplingTestBase;
import org.almostrealism.ml.StateDictionary;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * Numerical parity of the VoiceLDM network ({@link LatentDiffusionUNet} with
 * {@link LatentDiffusionUNetConfig#voiceLdm(int, int)}) with the published VoiceLDM-M U-Net, against
 * one reference denoising step captured by {@code engine/ml/scripts/dump_voiceldm_unet_reference.py}:
 * a seeded latent at the middle of the schedule, the content and description conditions the
 * reference pipeline computes for neutral prompts, their null values, the four network
 * predictions of dual classifier-free guidance and the guided prediction.
 *
 * <p>Needs the exported U-Net weights ({@code AR_VOICELDM_UNET_WEIGHTS}) and the reference
 * directory ({@code AR_VOICELDM_UNET_REFERENCES}); system property first, then environment
 * variable, then the script's default output directories under {@code target/test-classes}.
 * Wherever the test runs, CI included, it fails, naming what it looked for, when either is absent;
 * it never skips for want of them. The network width is fixed at VoiceLDM-M's, and a dump recorded
 * for any other width fails rather than becoming the specification. The fixtures come from the
 * published weights and are produced on a host that has them; see
 * {@code engine/ml/scripts/README.md} and {@code engine/ml/docs/voiceldm-replication.md}.</p>
 */
public class VoiceLDMUNetParityTest extends SAMEResamplingTestBase {

	/** Candidate locations of the exported weight directory (first existing wins). */
	private static final String[] WEIGHT_DIRS = {
			System.getProperty("AR_VOICELDM_UNET_WEIGHTS", System.getenv("AR_VOICELDM_UNET_WEIGHTS")),
			"target/test-classes/voiceldm-unet-weights",
			"engine/ml/target/test-classes/voiceldm-unet-weights"
	};

	/** Candidate locations of the reference directory (first existing wins). */
	private static final String[] REFERENCE_DIRS = {
			System.getProperty("AR_VOICELDM_UNET_REFERENCES", System.getenv("AR_VOICELDM_UNET_REFERENCES")),
			"target/test-classes/voiceldm-unet-references",
			"engine/ml/target/test-classes/voiceldm-unet-references"
	};

	/** Permitted largest absolute error relative to the largest reference magnitude. */
	private static final double RELATIVE_TOLERANCE = 1e-2;

	/**
	 * The network reproduces each of the four reference predictions, and dual guidance with the
	 * reference weights reproduces the reference guided prediction, within a small fraction of the
	 * reference magnitude.
	 *
	 * <p>The full-size network held about 2 GiB of device memory in the measured guided step (see
	 * {@code engine/ml/docs/voiceldm-replication.md}), which the memory scale of the CI lanes that
	 * run this module accommodates.</p>
	 *
	 * @throws IOException if a reference file cannot be read
	 */
	@Test(timeout = 2400000)
	public void guidedStepMatchesReference() throws IOException {
		File weightDir = firstExisting(WEIGHT_DIRS, "conv_in.weight");
		File refDir = firstExisting(REFERENCE_DIRS, "voiceldm_unet_guided");
		requireResource("VoiceLDM U-Net weights (tried " + Arrays.toString(WEIGHT_DIRS) + ")",
				"AR_VOICELDM_UNET_WEIGHTS", weightDir != null, ComputeRequirement.GPU, ComputeRequirement.CPU);
		requireResource("VoiceLDM U-Net reference activations (tried " + Arrays.toString(REFERENCE_DIRS) + ")",
				"AR_VOICELDM_UNET_REFERENCES", refDir != null, ComputeRequirement.GPU, ComputeRequirement.CPU);

		float[] settings = loadFlat(refDir, "voiceldm_unet_settings");
		Assert.assertEquals("base channels the reference was dumped with (VoiceLDM-M expected)",
				LatentDiffusionUNetConfig.VOICELDM_M_CHANNELS, Math.round(settings[0]));
		int contentLength = Math.round(settings[1]);
		double descriptionWeight = settings[2];
		double contentWeight = settings[3];

		LatentDiffusionUNetConfig config = LatentDiffusionUNetConfig.voiceLdm(
				LatentDiffusionUNetConfig.VOICELDM_M_CHANNELS, contentLength);
		int[] latent = { 1, config.getInChannels(), config.getLatentHeight(), config.getLatentWidth() };
		int[] content = { 1, contentLength, config.getCrossAttentionDim() };
		int[] description = { 1, config.getClassEmbedInputDim() };

		LatentDiffusionUNet unet = new LatentDiffusionUNet(config, new StateDictionary(weightDir.getPath()));
		try {
			PackedCollection x = loadShaped(refDir, "voiceldm_unet_x", latent);
			PackedCollection t = loadShaped(refDir, "voiceldm_unet_t", 1, 1);
			PackedCollection c = loadShaped(refDir, "voiceldm_unet_content", content);
			PackedCollection nullC = loadShaped(refDir, "voiceldm_unet_null_content", content);
			PackedCollection d = loadShaped(refDir, "voiceldm_unet_description", description);
			PackedCollection nullD = loadShaped(refDir, "voiceldm_unet_null_description", description);

			PackedCollection both = unet.forward(x, t, c, d).clone();
			assertWithinRelative("both conditions", both, loadFlat(refDir, "voiceldm_unet_both"), RELATIVE_TOLERANCE);
			PackedCollection contentOnly = unet.forward(x, t, c, nullD).clone();
			assertWithinRelative("content only", contentOnly,
					loadFlat(refDir, "voiceldm_unet_content_only"), RELATIVE_TOLERANCE);
			PackedCollection descriptionOnly = unet.forward(x, t, nullC, d).clone();
			assertWithinRelative("description only", descriptionOnly,
					loadFlat(refDir, "voiceldm_unet_description_only"), RELATIVE_TOLERANCE);
			PackedCollection neither = unet.forward(x, t, nullC, nullD);
			assertWithinRelative("neither condition", neither,
					loadFlat(refDir, "voiceldm_unet_neither"), RELATIVE_TOLERANCE);

			PackedCollection guided = new DualClassifierFreeGuidance(contentWeight, descriptionWeight)
					.combine(x, 0.0, List.of(both, contentOnly, descriptionOnly, neither)).evaluate();
			assertWithinRelative("guided", guided, loadFlat(refDir, "voiceldm_unet_guided"), RELATIVE_TOLERANCE);
		} finally {
			unet.destroy();
		}
	}
}
