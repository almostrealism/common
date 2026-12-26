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

package org.almostrealism.ml.gptoss;

import com.fasterxml.jackson.databind.JsonNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.qwen3.CheckpointJson;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Runs a gpt-oss decoder built from a checkpoint in the published layout through {@code /pdsl/gpt_oss.pdsl} and
 * compares its logits with those of {@code engine/ml/scripts/gpt_oss_reference.py}, a numpy
 * transcription of the published architecture that shares no code with the framework.
 *
 * <p>The fixture is a directory the script writes: {@code config.json}, the checkpoint's
 * configuration; {@code weights/}, its tensors under their published names; and
 * {@code reference.json}, the prompt and the reference's highest logits at every position. The one
 * at {@value #FIXTURE_RESOURCE} holds a small random checkpoint, so the test runs on every host; it
 * shows that the decoder computes the architecture as the script reads it. The
 * {@value #FIXTURE_PROPERTY} system property or environment variable names another, such as one
 * written from the released weights (see
 * {@code engine/ml/src/main/java/org/almostrealism/ml/gptoss/README.md}). The test fails, saying
 * why, when the directory does not hold a fixture.</p>
 */
public class GptOssParityTest extends TestSuiteBase {
	/** The system property, or environment variable, naming the fixture directory. */
	public static final String FIXTURE_PROPERTY = "AR_GPT_OSS_FIXTURE";

	/** The classpath directory of the fixture that is read when no other is named. */
	private static final String FIXTURE_RESOURCE = "/gptoss/parity";

	/** The number of highest logits compared at every position. */
	private static final int TOP = 5;

	/**
	 * Agreement required of each logit. Both computations read the same weights as 32-bit
	 * floats and decode the experts exactly; they differ only in summation order.
	 */
	private static final double TOLERANCE = 5e-3;

	/** Every position's highest logits agree with the reference decoder. */
	@Test(timeout = 2400000)
	public void logitsMatchReference() throws Exception {
		String location = System.getProperty(FIXTURE_PROPERTY, System.getenv(FIXTURE_PROPERTY));
		Path fixture = location == null
				? Paths.get(GptOssParityTest.class.getResource(FIXTURE_RESOURCE).toURI()) : Paths.get(location);
		log("fixture=" + fixture);
		for (String part : new String[] {"config.json", "weights", "reference.json"}) {
			Assert.assertTrue("The gpt-oss parity fixture at " + fixture + " has no " + part,
					Files.exists(fixture.resolve(part)));
		}

		JsonNode reference = CheckpointJson.read(fixture.resolve("reference.json"));
		JsonNode prompt = reference.get("ids");
		int[] ids = new int[prompt.size()];
		for (int i = 0; i < ids.length; i++) {
			ids[i] = prompt.get(i).asInt();
		}
		GptOssConfig config = GptOssConfig.fromCheckpoint(CheckpointJson.read(fixture.resolve("config.json")),
				Math.max(ids.length, 16));
		log("config=" + config);

		try (StateDictionary published = new StateDictionary(fixture.resolve("weights").toString())) {
			GptOssCheckpoint checkpoint = new GptOssCheckpoint(published, config);
			GptOss decoder = null;
			try {
				long start = System.currentTimeMillis();
				decoder = new GptOss(checkpoint, null);
				log("buildMillis=" + (System.currentTimeMillis() - start));

				for (int step = 0; step < ids.length; step++) {
					decoder.getPosition().fill(step);
					PackedCollection logits = decoder.getCompiledModel()
							.forward(GptOssModelTest.embedding(checkpoint, ids[step]));
					Assert.assertEquals("vocabulary size", config.vocabSize, logits.getShape().getTotalSize());
					assertTopLogits(step, logits, reference.get("positions").get(step));
				}
			} finally {
				if (decoder != null) decoder.destroy();
				checkpoint.destroy();
			}
		}
	}

	/**
	 * Checks that the highest logits of one position name the reference's tokens in its order,
	 * with its values. The highest logits are chosen on the device ({@link #indicesOfMax}).
	 *
	 * @param step     the position
	 * @param logits   the decoder's logits at that position
	 * @param expected the reference's report of that position
	 */
	private void assertTopLogits(int step, PackedCollection logits, JsonNode expected) {
		int vocab = logits.getShape().getTotalSize();
		PackedCollection ranked = indicesOfMax(cp(logits).reshape(shape(vocab)).traverse(0), TOP).evaluate();
		for (int rank = 0; rank < TOP; rank++) {
			int expectedId = expected.get("top_ids").get(rank).asInt();
			double expectedLogit = expected.get("top_logits").get(rank).asDouble();
			int best = (int) ranked.toDouble(rank);
			log("step=" + step + " rank=" + rank + " id=" + best + " logit=" + logits.toDouble(best)
					+ " expectedId=" + expectedId + " expectedLogit=" + expectedLogit);
			Assert.assertEquals("logit of token " + expectedId + " at step " + step,
					expectedLogit, logits.toDouble(expectedId), TOLERANCE);
			Assert.assertEquals("token ranked " + rank + " at step " + step, expectedId, best);
		}
		ranked.destroy();
	}
}
