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

package org.almostrealism.ml.magi;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.io.IOException;

/**
 * Compares the first transformer layer of {@link Magi1Denoiser}, and the conditioning, caption
 * and rotary inputs it is given, against reference activations of the published 4.5B base model.
 *
 * <p>The fixture is a single safetensors file, {@code magi1_block_reference.safetensors},
 * written by {@code engine/ml/scripts/dump_magi1_block_reference.py} on a host that has the
 * published weights and can run the reference implementation (see
 * {@code engine/ml/scripts/README.md}). It holds the weights of every part of the model outside
 * the transformer layers and of layer 0, under their published names and in single precision,
 * and under {@code reference.*} the inputs and output the reference's layer 0 saw in one forward
 * pass of one chunk. It is never committed; the test looks for it in the directory named by
 * {@code AR_MAGI1_REFERENCES} and then in {@code target/test-classes/magi1-references}, and is
 * skipped with a message naming the script when it is absent.</p>
 *
 * <p>The reference runs its matrix products in bfloat16, so outputs are compared by their
 * largest error relative to the largest reference magnitude.</p>
 */
public class Magi1BlockParityTest extends TestSuiteBase {

	/** The property or environment variable naming the fixture directory. */
	private static final String LOCATION = "AR_MAGI1_REFERENCES";

	/** The fixture file name. */
	private static final String FIXTURE = "magi1_block_reference.safetensors";

	/** Largest error allowed relative to the largest reference magnitude. */
	private static final double RELATIVE_TOLERANCE = 3e-2;

	/**
	 * Returns the fixture directory, or {@code null} when no candidate holds the fixture.
	 *
	 * @return the directory
	 */
	File fixtureDirectory() {
		String declared = System.getProperty(LOCATION, System.getenv(LOCATION));
		for (String candidate : new String[] { declared, "target/test-classes/magi1-references" }) {
			if (candidate != null && new File(candidate, FIXTURE).isFile()) {
				return new File(candidate);
			}
		}

		return null;
	}

	/**
	 * Asserts that values match reference values to within {@link #RELATIVE_TOLERANCE} of the
	 * largest reference magnitude, logging the error.
	 *
	 * @param stage     the stage compared
	 * @param actual    the computed values
	 * @param reference the reference values
	 */
	void assertRelative(String stage, double[] actual, double[] reference) {
		assertEquals(stage + " size", reference.length, actual.length);
		double scale = 0;
		double error = 0;
		for (int i = 0; i < reference.length; i++) {
			scale = Math.max(scale, Math.abs(reference[i]));
			error = Math.max(error, Math.abs(actual[i] - reference[i]));
		}

		log(stage + " maxError=" + error + " maxReference=" + scale);
		assertTrue(stage + " differs from the reference by " + error + " of " + scale,
				error <= RELATIVE_TOLERANCE * Math.max(scale, 1e-6));
	}

	/**
	 * Layer 0 of the published 4.5B base model, given the reference's layer input, condition,
	 * caption tokens and rotary table, reproduces the reference's layer output; and the
	 * denoiser's own timestep condition, caption projection and rotary table reproduce the
	 * reference's.
	 */
	@Test(timeout = 3600000)
	public void firstLayerMatchesReference() throws IOException {
		File directory = fixtureDirectory();
		requireLocalResource("MAGI-1 block reference fixture " + FIXTURE
				+ " (produce it with engine/ml/scripts/dump_magi1_block_reference.py; looked in $"
				+ LOCATION + " and target/test-classes/magi1-references)", LOCATION, directory != null);

		StateDictionary fixture = new StateDictionary(directory.getPath());
		Magi1Config config = Magi1Config.base4_5B().withLayers(1);
		Magi1Denoiser denoiser = new Magi1Denoiser(config, fixture);

		PackedCollection grid = fixture.require("reference.grid");
		int frames = (int) grid.toDouble(0);
		int height = (int) grid.toDouble(1);
		int width = (int) grid.toDouble(2);
		int chunks = (int) grid.toDouble(3);
		int preceding = (int) grid.toDouble(4);
		int tokens = frames * height * width;
		int hidden = config.getHiddenSize();

		CollectionProducer angles = denoiser.ropeAngles(frames, height, width, preceding);
		PackedCollection rope = fixture.require("reference.rope");
		int half = rope.getShape().getTotalSize() / tokens / 2;
		TraversalPolicy halfShape = shape(tokens, half);
		assertRelative("rope sin", sin(angles).evaluate().toArray(),
				cp(rope.reshape(shape(tokens, 2 * half))).subset(halfShape, 0, 0).evaluate().toArray());
		assertRelative("rope cos", cos(angles).evaluate().toArray(),
				cp(rope.reshape(shape(tokens, 2 * half))).subset(halfShape, 0, half).evaluate().toArray());

		PackedCollection times = fixture.require("reference.timesteps");
		PackedCollection condition = fixture.require("reference.condition").reshape(shape(chunks, config.getConditionSize()));
		assertRelative("condition", denoiser.condition(cp(times), false).evaluate().toArray(), condition.toArray());

		PackedCollection caption = fixture.require("reference.caption");
		int captionTokens = caption.getShape().getTotalSize() / config.getCaptionChannels();
		PackedCollection captionProjected = fixture.require("reference.caption_tokens");
		assertRelative("caption tokens", denoiser.captionTokens(cp(caption.reshape(
				shape(captionTokens, config.getCaptionChannels())))).evaluate().toArray(), captionProjected.toArray());

		PackedCollection input = fixture.require("reference.layer_input").reshape(shape(tokens, hidden));
		PackedCollection expected = fixture.require("reference.layer_output");
		CollectionProducer mask = denoiser.chunkCausalLogitMask(shape(1, config.getHeads(), tokens, tokens),
				tokens / chunks, 0, null);
		Model model = new Model(shape(tokens, hidden));
		model.add(denoiser.layer(0, tokens, cp(condition),
				cp(captionProjected.reshape(shape(captionTokens, hidden))),
				denoiser.everyPositionValid(1, captionTokens).reshape(shape(captionTokens)), angles, mask));
		PackedCollection output = model.compile(false).forward(input);
		assertRelative("layer 0", output.toArray(), expected.toArray());
	}
}
