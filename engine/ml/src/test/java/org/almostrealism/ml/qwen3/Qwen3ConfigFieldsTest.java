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

package org.almostrealism.ml.qwen3;

import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Pins the rotary base, normalization epsilon and mixture-of-experts sizes of the Qwen3
 * configurations: how they are read from a checkpoint header, how they are validated, and the
 * {@code settings} each configuration hands its PDSL model. A model of a configuration is computed
 * from those settings alone, so settings that are unchanged entry for entry give an unchanged
 * output; the expected maps were written from the configurations before these fields moved to
 * {@link org.almostrealism.ml.TransformerConfig}.
 */
public class Qwen3ConfigFieldsTest extends TestSuiteBase {

	/**
	 * The settings every Qwen3 configuration of the sizes used here hands its model.
	 *
	 * @param ropeTheta the rotary base
	 * @return the settings
	 */
	private Map<String, Object> denseSettings(double ropeTheta) {
		Map<String, Object> settings = new HashMap<>();
		settings.put("dim", 64);
		settings.put("hidden_dim", 96);
		settings.put("layers", 2);
		settings.put("heads", 4);
		settings.put("kv_heads", 2);
		settings.put("vocab_size", 100);
		settings.put("seq_len", 16);
		settings.put("rope_theta", ropeTheta);
		return settings;
	}

	/** A dense configuration's settings carry the rotary base and nothing of a mixture. */
	@Test(timeout = 30000)
	public void denseSettingsAreUnchanged() {
		Qwen3Config config = new Qwen3Config(64, 96, 2, 4, 2, 100, 16, true, 500000.0);
		assertEquals(denseSettings(500000.0), config.toPdslSettings());
		assertEquals(500000.0, config.ropeTheta, 0.0);
	}

	/** A mixture configuration's settings add the head size, mixture sizes and epsilon. */
	@Test(timeout = 30000)
	public void mixtureSettingsAreUnchanged() {
		Qwen3MoeConfig config = new Qwen3MoeConfig(64, 96, 2, 4, 2, 16, 100, 16, 1000000.0, 5, 3, false, 1e-6);
		Map<String, Object> expected = denseSettings(1000000.0);
		expected.put("head_size", 16);
		expected.put("experts", 5);
		expected.put("experts_per_token", 3);
		expected.put("renormalize", false);
		expected.put("epsilon", 1e-6);
		assertEquals(expected, config.toPdslSettings());
		assertEquals(5, config.experts);
		assertEquals(3, config.expertsPerToken);
		assertEquals(1e-6, config.epsilon, 0.0);
	}

	/** A mixture configuration that chooses more experts than it has is rejected. */
	@Test(timeout = 30000)
	public void choosingTooManyExpertsIsRejected() {
		try {
			new Qwen3MoeConfig(64, 96, 2, 4, 2, 16, 100, 16, 1000000.0, 2, 3, false, 1e-6);
			throw new AssertionError("choosing 3 of 2 experts must be rejected");
		} catch (IllegalArgumentException e) {
			assertEquals("Cannot choose 3 of 2 experts", e.getMessage());
		}
	}

	/**
	 * A mixture configuration without experts is rejected rather than taken for a dense model, and so
	 * is one that chooses no expert for a token.
	 */
	@Test(timeout = 30000)
	public void mixtureWithoutExpertsIsRejected() {
		IllegalArgumentException none = Assert.assertThrows(IllegalArgumentException.class, () ->
				new Qwen3MoeConfig(64, 96, 2, 4, 2, 16, 100, 16, 1000000.0, 0, 0, false, 1e-6));
		assertEquals("experts must be positive, not 0", none.getMessage());

		IllegalArgumentException unchosen = Assert.assertThrows(IllegalArgumentException.class, () ->
				new Qwen3MoeConfig(64, 96, 2, 4, 2, 16, 100, 16, 1000000.0, 2, 0, false, 1e-6));
		assertEquals("Cannot choose 0 of 2 experts", unchosen.getMessage());
	}

	/** A configuration that does not declare its weights neither checks nor creates them. */
	@Test(timeout = 30000)
	public void undeclaredWeightsAreRefused() {
		Qwen3Config config = new Qwen3Config(64, 96, 2, 4, 2, 100, 16, true, 500000.0);
		Assert.assertThrows(IllegalArgumentException.class, () -> config.requireWeights(null));
		UnsupportedOperationException e = Assert.assertThrows(UnsupportedOperationException.class,
				() -> config.requireWeights(new StateDictionary(new HashMap<>())));
		assertTrue(e.getMessage(), e.getMessage().contains("Qwen3Config"));
		Assert.assertThrows(UnsupportedOperationException.class,
				() -> config.createWeights(500000.0, 0.02, new Random(1)));
	}

	/**
	 * The checkpoint header gives the rotary base after the seven sizes when it has room for one,
	 * and the Qwen3 default applies when it does not.
	 */
	@Test(timeout = 30000)
	public void headerRotaryBaseIsOptional() {
		ByteBuffer withBase = header(64).putDouble(250000.0);
		withBase.flip();
		Qwen3Config read = new Qwen3Config(withBase);
		assertEquals(250000.0, read.ropeTheta, 0.0);
		assertEquals(denseSettings(250000.0), read.toPdslSettings());

		ByteBuffer withoutBase = header(28);
		withoutBase.flip();
		assertEquals(1000000.0, new Qwen3Config(withoutBase).ropeTheta, 0.0);
	}

	/**
	 * A checkpoint header holding the seven sizes of {@link #denseSettings}, in a buffer of the given
	 * capacity, positioned after them.
	 *
	 * @param capacity the buffer capacity in bytes
	 * @return the buffer
	 */
	private ByteBuffer header(int capacity) {
		ByteBuffer buffer = ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN);
		buffer.putInt(64).putInt(96).putInt(2).putInt(4).putInt(2).putInt(100).putInt(16);
		return buffer;
	}
}
