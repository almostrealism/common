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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * The key mapping from the published RAVE checkpoint names to this implementation. The names and
 * shapes asserted here are written out from the reference implementation's module structure for
 * the published {@code v1} configuration (an encoder sequence {@code encoder.encoder.net}, a
 * decoder sequence {@code decoder.net} of upsampling layers and residual stacks, and the
 * synthesis branches {@code decoder.synth.branches}), independently of
 * {@link RaveConfig#checkpointShapes}, which they check. The encoder and decoder are then built
 * from synthetic state dictionaries carrying exactly the published names, in both the training
 * (weight-normalized) and the exported (folded) form.
 */
public class RaveCheckpointMappingTest extends RaveTestBase {

	/** The tap count of the published bank buffer used in these shape checks. */
	private static final int BANK_TAPS = 1024;

	/**
	 * Representative published parameters of the {@code v1} configuration and their shapes,
	 * covering every kind of layer: the bank, the encoder's projection, batch normalizations,
	 * strided and grouped convolutions, the decoder's projection, transposed convolutions and
	 * residual convolutions, and the three synthesis branches.
	 */
	@Test(timeout = 60000)
	public void publishedNamesAndShapesOfTheFirstConfiguration() {
		Map<String, int[]> expected = new LinkedHashMap<>();
		expected.put("pqmf.hk", new int[] { 16, BANK_TAPS });
		expected.put("encoder.encoder.net.0.weight", new int[] { 64, 16, 7 });
		expected.put("encoder.encoder.net.1.weight", new int[] { 64 });
		expected.put("encoder.encoder.net.1.running_var", new int[] { 64 });
		expected.put("encoder.encoder.net.3.weight", new int[] { 128, 64, 9 });
		expected.put("encoder.encoder.net.10.running_mean", new int[] { 512 });
		expected.put("encoder.encoder.net.12.weight", new int[] { 1024, 512, 5 });
		expected.put("encoder.encoder.net.14.weight", new int[] { 256, 512, 5 });
		expected.put("decoder.net.0.weight_g", new int[] { 1024, 1, 1 });
		expected.put("decoder.net.0.weight_v", new int[] { 1024, 128, 7 });
		expected.put("decoder.net.1.net.1.weight_g", new int[] { 1024, 1, 1 });
		expected.put("decoder.net.1.net.1.weight_v", new int[] { 1024, 512, 4 });
		expected.put("decoder.net.7.net.1.weight_v", new int[] { 128, 64, 8 });
		expected.put("decoder.net.2.net.branches.0.net.0.net.aligned.branches.0.1.weight_v", new int[] { 512, 512, 3 });
		expected.put("decoder.net.2.net.branches.0.net.2.net.aligned.branches.0.3.weight_v", new int[] { 512, 512, 3 });
		expected.put("decoder.net.8.net.branches.0.net.1.net.aligned.branches.0.1.weight_g", new int[] { 64, 1, 1 });
		expected.put("decoder.synth.branches.0.weight_v", new int[] { 16, 64, 7 });
		expected.put("decoder.synth.branches.1.weight_g", new int[] { 1, 1, 1 });
		expected.put("decoder.synth.branches.1.weight_v", new int[] { 1, 64, 3 });
		expected.put("decoder.synth.branches.2.net.0.weight", new int[] { 64, 64, 3 });
		expected.put("decoder.synth.branches.2.net.2.weight", new int[] { 64, 64, 3 });
		expected.put("decoder.synth.branches.2.net.4.weight", new int[] { 80, 64, 3 });

		Map<String, int[]> mapping = RaveConfig.v1().checkpointShapes(BANK_TAPS);
		expected.forEach((key, shape) -> {
			assertTrue("the mapping does not name " + key, mapping.containsKey(key));
			Assert.assertEquals(key, Arrays.toString(shape), Arrays.toString(mapping.get(key)));
		});

		// 1 bank, 22 encoder (projection, 4 x (4 norm + conv), output), 58 decoder
		// (2 projection + 4 x (2 upsampling + 3 x 2 x 2 residual)) and 7 synthesis parameters
		assertEquals("published parameters of v1", 88, mapping.size());
	}

	/**
	 * The encoder and decoder build from a state dictionary that holds exactly the published names,
	 * in the training form whose decoder convolutions are weight-normalized.
	 */
	@Test(timeout = 300000)
	public void buildsFromTheTrainingForm() {
		RaveConfig config = smallConfig();
		Rave rave = new Rave(config, syntheticWeights(config, bank(config), 21));
		assertEquals("[1, 8, 8]", Arrays.toString(rave.encoder(1, 128).getOutputShape().extent()));
		assertEquals("[1, 1, 128]", Arrays.toString(rave.decoder(1, 8,
				rave.uniformNoise(1, 8, new Random(1))).getOutputShape().extent()));
	}

	/**
	 * A state dictionary in the exported form, where every weight-normalized convolution is stored
	 * as its folded {@code weight}, decodes exactly as the training form it was folded from.
	 */
	@Test(timeout = 600000)
	public void exportedFormDecodesLikeTheTrainingForm() {
		RaveConfig config = smallConfig();
		StateDictionary training = syntheticWeights(config, bank(config), 22);

		Map<String, PackedCollection> folded = new HashMap<>();
		for (String key : training.keySet()) {
			if (key.endsWith(".weight_g")) {
				String prefix = key.substring(0, key.length() - ".weight_g".length());
				PackedCollection v = training.get(prefix + ".weight_v");
				folded.put(prefix + ".weight", weightNormWeights(training.get(key), v, v.getShape()));
			} else if (!key.endsWith(".weight_v")) {
				folded.put(key, training.get(key));
			}
		}
		StateDictionary exported = new StateDictionary(folded);

		PackedCollection latent = uniform(new Random(23), -1, 1, 1, 4, 8);
		PackedCollection noise = uniform(new Random(24), -1, 1, 1, 8, 4, 4);
		PackedCollection fromTraining = forward(new Rave(config, training).decoder(1, 8, cp(noise)), latent);
		PackedCollection fromExport = forward(new Rave(config, exported).decoder(1, 8, cp(noise)), latent);
		assertEquals(0.0, largestDeviation(fromTraining, fromExport), 1e-5);
	}

	/**
	 * A missing parameter is reported by its published name, and a parameter of the wrong shape
	 * by its name and both shapes.
	 */
	@Test(timeout = 300000)
	public void missingOrMisshapenParametersAreNamed() {
		RaveConfig config = smallConfig();
		StateDictionary weights = syntheticWeights(config, bank(config), 25);

		Map<String, PackedCollection> missing = new HashMap<>(weights.getAllWeights());
		missing.remove("encoder.encoder.net.3.weight");
		assertFailsNaming("encoder.encoder.net.3.weight",
				() -> new Rave(config, new StateDictionary(missing)).encoder(1, 128));

		Map<String, PackedCollection> misshapen = new HashMap<>(weights.getAllWeights());
		misshapen.put("encoder.encoder.net.0.weight", uniform(new Random(26), -1, 1, 4, 4, 5));
		assertFailsNaming("encoder.encoder.net.0",
				() -> new Rave(config, new StateDictionary(misshapen)).encoder(1, 128));
	}

	/**
	 * Asserts that an action fails with a message naming a key.
	 *
	 * @param key    the key the message must name
	 * @param action the action
	 */
	private void assertFailsNaming(String key, Runnable action) {
		try {
			action.run();
		} catch (RuntimeException e) {
			assertTrue("the failure '" + e.getMessage() + "' does not name " + key,
					String.valueOf(e.getMessage()).contains(key));
			return;
		}
		throw new AssertionError("building with a bad " + key + " did not fail");
	}
}
