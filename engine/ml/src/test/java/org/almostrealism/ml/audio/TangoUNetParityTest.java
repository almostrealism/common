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
import org.almostrealism.util.TestProperties;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

/**
 * Numerical parity of {@link LatentDiffusionUNet} with the published Tango U-Net against one reference
 * forward pass captured by {@code engine/ml/scripts/dump_tango_unet_reference.py}: a seeded latent
 * at the middle of the schedule, conditioned on a seeded context whose last tokens are masked out as
 * padding.
 *
 * <p>Needs the exported U-Net weights ({@code AR_TANGO_UNET_WEIGHTS}) and the reference
 * directory ({@code AR_TANGO_UNET_REFERENCES}); system property first, then environment variable,
 * then the script's default output directories under {@code target/test-classes}. Wherever the test
 * runs it fails, naming what it looked for, when either is absent; it never skips for want of them.
 * It is declared high-memory, so the {@code pipeline} test profile skips it, and no CI lane
 * provisions the fixtures today: the parity it checks is established only on a host that runs it
 * outside that profile. The fixtures come from the published weights and are produced on a host
 * that has them; see {@code engine/ml/scripts/README.md}.</p>
 */
public class TangoUNetParityTest extends SAMEResamplingTestBase {

	/** Candidate locations of the exported weight directory (first existing wins). */
	private static final String[] WEIGHT_DIRS = {
			System.getProperty("AR_TANGO_UNET_WEIGHTS", System.getenv("AR_TANGO_UNET_WEIGHTS")),
			"target/test-classes/tango-unet-weights",
			"engine/ml/target/test-classes/tango-unet-weights"
	};

	/** Candidate locations of the reference directory (first existing wins). */
	private static final String[] REFERENCE_DIRS = {
			System.getProperty("AR_TANGO_UNET_REFERENCES", System.getenv("AR_TANGO_UNET_REFERENCES")),
			"target/test-classes/tango-unet-references",
			"engine/ml/target/test-classes/tango-unet-references"
	};

	/** The number of context tokens of the reference dump. */
	private static final int CONTEXT_LENGTH = 16;

	/** Permitted largest absolute error relative to the largest reference magnitude. */
	private static final double RELATIVE_TOLERANCE = 1e-2;

	/**
	 * The network reproduces the reference prediction within a small fraction of the reference
	 * magnitude.
	 *
	 * <p>The full-size U-Net holds about 4.9 GiB of device memory, more than the default memory
	 * scale provides, so the test is declared high-memory and needs
	 * {@code AR_HARDWARE_MEMORY_SCALE=7}; see {@code engine/ml/docs/tango-replication.md}.</p>
	 *
	 * @throws IOException if a reference file cannot be read
	 */
	@Test(timeout = 2400000)
	@TestProperties(highMemory = true)
	public void forwardMatchesReference() throws IOException {
		File weightDir = firstExisting(WEIGHT_DIRS, "conv_in.weight");
		File refDir = firstExisting(REFERENCE_DIRS, "tango_unet_output");
		requireResource("Tango U-Net weights (tried " + Arrays.toString(WEIGHT_DIRS) + ")",
				"AR_TANGO_UNET_WEIGHTS", weightDir != null, ComputeRequirement.GPU, ComputeRequirement.CPU);
		requireResource("Tango U-Net reference activations (tried " + Arrays.toString(REFERENCE_DIRS) + ")",
				"AR_TANGO_UNET_REFERENCES", refDir != null, ComputeRequirement.GPU, ComputeRequirement.CPU);

		LatentDiffusionUNetConfig config = LatentDiffusionUNetConfig.tango(CONTEXT_LENGTH);
		int channels = config.getInChannels();
		int height = config.getLatentHeight();
		int width = config.getLatentWidth();

		PackedCollection mask = loadShaped(refDir, "tango_unet_mask", 1, CONTEXT_LENGTH);
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config, new StateDictionary(weightDir.getPath()), mask);
		try {
			PackedCollection x = loadShaped(refDir, "tango_unet_x", 1, channels, height, width);
			PackedCollection t = loadShaped(refDir, "tango_unet_t", 1, 1);
			PackedCollection context = loadShaped(refDir, "tango_unet_context", 1, CONTEXT_LENGTH,
					config.getCrossAttentionDim());

			PackedCollection output = unet.forward(x, t, context, null);
			assertWithinRelative("output", output, loadFlat(refDir, "tango_unet_output"), RELATIVE_TOLERANCE);
		} finally {
			unet.destroy();
		}
	}
}
