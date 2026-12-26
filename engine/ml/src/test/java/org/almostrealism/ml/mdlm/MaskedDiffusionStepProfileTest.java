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

import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.ml.audio.DiffusionSampler;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestSuiteBase;
import org.almostrealism.util.TestUtils;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

/**
 * Measures one denoising step of the released MDLM configuration (12 blocks of width 768, 12 heads,
 * a vocabulary of 50258, a context of 1024) on synthetic weights: the time to build and compile the
 * denoiser, the time of its first and of a later forward pass, the number of distinct kernels the
 * step compiles, and the peak tracked device memory, including the sampler's step over the
 * {@code (1, 1024, 50258)} logits. The operation profile is written to
 * {@code results/mdlm_denoising_step.xml} for the profile analyzer. The context can be lowered with
 * the {@code AR_MDLM_PROFILE_SEQ_LEN} system property. It is a measurement of a model with 170
 * million weights, run on request with long tests enabled, and is kept out of the CI pipeline.
 */
public class MaskedDiffusionStepProfileTest extends TestSuiteBase {
	/** Bytes in a megabyte. */
	private static final double MB = 1024.0 * 1024.0;

	/**
	 * Builds, compiles and runs the target configuration for one ancestral step and one
	 * noise-removal step through the {@link DiffusionSampler}, and reports the measurements.
	 *
	 * @throws IOException if the profile cannot be written
	 */
	@Test(timeout = 38 * 60000)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void denoisingStepAtTargetConfiguration() throws IOException {
		int seqLen = Integer.parseInt(System.getProperty("AR_MDLM_PROFILE_SEQ_LEN", "1024"));
		MaskedDiffusionConfig config = MaskedDiffusionConfig.mdlmOwt(seqLen, 1);
		OperationProfileNode profile = new OperationProfileNode("mdlmDenoisingStep");
		MemoryPeakSampler memory = new MemoryPeakSampler().start();
		MaskedDiffusionLanguageModel model = null;

		try {
			long start = System.nanoTime();
			model = new MaskedDiffusionLanguageModel(config, config.createWeights(MaskedDiffusionConfig.ROPE_BASE, 0.02, new Random(5)));
			long built = System.nanoTime();
			log("weightsAndLayersMs=" + (built - start) / 1_000_000 + " parameters=" + config.getParameterCount()
					+ " trackedMb=" + memory.settle().tracked() / MB);

			Hardware.getLocalHardware().assignProfile(profile);
			double[] tokens = sample(model, 2);
			long first = System.nanoTime();
			log("firstSampleOfTwoEvaluationsMs=" + (first - built) / 1_000_000);

			sample(model, 2);
			long second = System.nanoTime() - first;
			log("secondSampleOfTwoEvaluationsMs=" + second / 1_000_000
					+ " compileAndFirstRunOverheadMs=" + ((first - built) - second) / 1_000_000);

			MemoryPeakSampler.Reading reading = memory.settle();
			log("kernels=" + kernels(profile, new HashSet<>()).size()
					+ " peakTrackedMb=" + reading.peakTracked() / MB
					+ " peakPhysicalMb=" + reading.peakPhysical() / MB);

			Assert.assertEquals(seqLen, tokens.length);
			for (double token : tokens) {
				Assert.assertTrue("token " + token, token >= 0 && token < config.maskIndex);
			}
		} finally {
			Hardware.getLocalHardware().clearProfile();
			memory.close();
			if (model != null) model.destroy();
			profile.save("results/mdlm_denoising_step.xml");
		}
	}

	/**
	 * Collects the keys of every kernel source recorded under a profile node.
	 *
	 * @param node the node
	 * @param keys the set the keys are added to
	 * @return {@code keys}
	 */
	private static Set<String> kernels(OperationProfileNode node, Set<String> keys) {
		if (node.getOperationSources() != null) keys.addAll(node.getOperationSources().keySet());
		for (OperationProfileNode child : node.getChildren()) kernels(child, keys);
		return keys;
	}

	/**
	 * Samples one sequence with the given number of denoiser evaluations. The model compiles itself
	 * on its first run and reuses that compilation afterwards.
	 *
	 * @param model       the denoiser
	 * @param evaluations the number of denoiser evaluations, the noise removal included
	 * @return the sampled tokens
	 */
	private static double[] sample(MaskedDiffusionLanguageModel model, int evaluations) {
		MaskedDiffusionConfig config = model.getConfig();
		DiffusionSampler sampler = new DiffusionSampler(model, new MaskedDiffusionSamplingStrategy(config),
				0, config.getInputShape()).setNumInferenceSteps(evaluations).setVerbose(true);
		PackedCollection result = sampler.sample(1L, null, null);
		try {
			return result.toArray();
		} finally {
			result.destroy();
		}
	}
}
