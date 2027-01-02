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

package org.almostrealism.ml.t5gemma;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.OutputSummary;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Map;

/**
 * Pins how a {@link T5GemmaEncoder} loads its weights: the output it computes from fixed synthetic
 * weights and prompt, the report of a weight it does not read, the message rejecting a weight of
 * the wrong shape, and that two encoders built over one dictionary each account for their own
 * reads. The expected output was recorded before the encoder's unused-weight tracking moved to
 * {@link StateDictionary}.
 */
public class T5GemmaEncoderWeightLoadingTest extends TestSuiteBase {

	/** Summary of the encoder output on {@link #PROMPT}; see {@link OutputSummary}. */
	private static final double[] EXPECTED_OUTPUT = {
			-14.616761840647087, 127.99997782621475, 1.3835934400558472, 1.8972811698913574, -1.720993995666504,
			-9.88553778179237
	};

	/** The fixed prompt. */
	private static final long[] PROMPT = { 5, 7, 9 };

	/** Builder of the synthetic weights. */
	private final T5GemmaWeightFixture fixture = new T5GemmaWeightFixture();

	/** The encoder's output on fixed weights and prompt is what it was before the change. */
	@Test(timeout = 240000)
	public void outputIsUnchanged() {
		T5GemmaConfig config = fixture.smallConfig(8);
		T5GemmaEncoder encoder = new T5GemmaEncoder(config, new StateDictionary(fixture.weights(config, 3)));
		try {
			new OutputSummary(encoder.forward(PROMPT)).assertMatches(EXPECTED_OUTPUT);
		} finally {
			encoder.destroy();
		}
	}

	/**
	 * Two encoders built over one dictionary each read every weight, so neither reports the other's
	 * weights unread and both compute the same output.
	 */
	@Test(timeout = 240000)
	public void encodersSharingWeightsAccountForTheirOwnReads() {
		T5GemmaConfig config = fixture.smallConfig(8);
		StateDictionary weights = new StateDictionary(fixture.weights(config, 3));
		T5GemmaEncoder first = new T5GemmaEncoder(config, weights);
		T5GemmaEncoder second = new T5GemmaEncoder(config, weights);
		first.block();
		second.block();
		new OutputSummary(second.forward(PROMPT)).assertMatches(EXPECTED_OUTPUT);
		second.destroy();
	}

	/** A weight the encoder does not read is reported by name. */
	@Test(timeout = 120000)
	public void unreadWeightIsReported() {
		T5GemmaConfig config = fixture.smallConfig(8);
		Map<String, PackedCollection> weights = fixture.weights(config, 3);
		weights.put("encoder.extra.weight", new PackedCollection(shape(4)));
		try {
			new T5GemmaEncoder(config, new StateDictionary(weights)).block();
			throw new AssertionError("an unread weight must be rejected");
		} catch (IllegalStateException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("encoder.extra.weight"));
		}
	}

	/** A weight of the wrong shape is rejected with a message naming its key and both shapes. */
	@Test(timeout = 120000)
	public void wrongShapeIsRejectedNamingBothShapes() {
		T5GemmaConfig config = fixture.smallConfig(8);
		Map<String, PackedCollection> weights = fixture.weights(config, 3);
		String key = "encoder.norm.weight";
		weights.put(key, new PackedCollection(shape(config.getHiddenSize() + 1)));
		try {
			new T5GemmaEncoder(config, new StateDictionary(weights)).block();
			throw new AssertionError("a weight of the wrong shape must be rejected");
		} catch (IllegalArgumentException e) {
			String message = e.getMessage();
			assertTrue(message, message.contains(key));
			assertTrue(message, message.contains(shape(config.getHiddenSize() + 1).toString()));
			assertTrue(message, message.contains(shape(config.getHiddenSize()).toString()));
		}
	}
}
