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

package org.almostrealism.ml;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for how {@link AutoregressiveModel#next()} begins a sequence that has no prompt: the
 * token given to {@link AutoregressiveModel#setCurrentToken(Object)} is fed first, so the first
 * generated token is sampled from a real model output rather than from nothing.
 */
public class AutoregressiveModelTest extends TestSuiteBase {

	/**
	 * A generator whose steps are recorded: every loaded token is kept in {@link #loaded}, each
	 * forward pass returns a fresh output remembered against the token loaded last, and the
	 * sampler requires a non-null output and returns that output's token plus ten.
	 */
	private static class RecordingGenerator {
		/** The tokens fed to the model, in order. */
		private final List<Integer> loaded = new ArrayList<>();

		/** The token that was loaded when each output was produced, keyed by output identity. */
		private final Map<PackedCollection, Integer> producedFrom = new IdentityHashMap<>();

		/** The generator under test. */
		private final AutoregressiveModel<Integer> model;

		/** Creates the generator with a host-side position and temperature. */
		RecordingGenerator() {
			model = new AutoregressiveModel<>(new PackedCollection(1), loaded::add,
					() -> {
						PackedCollection output = new PackedCollection(1);
						producedFrom.put(output, loaded.get(loaded.size() - 1));
						return output;
					},
					output -> {
						Assert.assertNotNull("Sampled from a missing model output", output);
						return producedFrom.get(output) + 10;
					},
					new PackedCollection(1));
		}
	}

	/**
	 * With no prompt, the first call to {@link AutoregressiveModel#next()} feeds the current
	 * token (here a BOS of 1) at position zero, samples the first generated token from that
	 * output, and feeds the generated token at the following position.
	 */
	@Test(timeout = 60000)
	public void currentTokenSeedsGenerationWithoutPrompt() {
		RecordingGenerator generator = new RecordingGenerator();
		AutoregressiveModel<Integer> model = generator.model;

		try {
			model.reset();
			model.setCurrentToken(1);
			model.setPrompt(null, 0);

			Assert.assertEquals(Integer.valueOf(11), model.next());
			Assert.assertEquals(List.of(1, 11), generator.loaded);
			Assert.assertEquals(2, model.getCurrentStep());
			Assert.assertEquals(2.0, model.getPosition().toDouble(0), 0.0);

			Assert.assertEquals(Integer.valueOf(21), model.next());
			Assert.assertEquals(List.of(1, 11, 21), generator.loaded);
			Assert.assertEquals(3, model.getCurrentStep());
		} finally {
			model.destroy();
		}
	}

	/**
	 * A prompted sequence is unaffected: prompt tokens are fed in order and generation then
	 * samples from the last prompt token's output, without feeding the current token again.
	 */
	@Test(timeout = 60000)
	public void promptIsNotPrecededByCurrentToken() {
		RecordingGenerator generator = new RecordingGenerator();
		AutoregressiveModel<Integer> model = generator.model;

		try {
			model.reset();
			model.setCurrentToken(1);
			model.setPrompt(new Integer[] { 1, 5 }, 2);

			Assert.assertEquals(Integer.valueOf(1), model.next());
			Assert.assertEquals(Integer.valueOf(5), model.next());
			Assert.assertEquals(Integer.valueOf(15), model.next());
			Assert.assertEquals(List.of(1, 5, 15), generator.loaded);
			Assert.assertEquals(3, model.getCurrentStep());
		} finally {
			model.destroy();
		}
	}

	/** Generation with neither a prompt nor a current token fails with a clear message. */
	@Test(timeout = 60000)
	public void generationWithoutPromptOrCurrentTokenIsRejected() {
		RecordingGenerator generator = new RecordingGenerator();
		AutoregressiveModel<Integer> model = generator.model;

		try {
			model.reset();
			model.setPrompt(null, 0);
			try {
				model.next();
				Assert.fail("Generation started with neither a prompt nor a current token");
			} catch (IllegalStateException expected) {
				Assert.assertTrue(generator.loaded.isEmpty());
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * {@link AutoregressiveModel#reset()} discards the current token, so the last token of one
	 * sequence never seeds the next: an unprompted sequence started after a reset without a new
	 * current token is rejected, and one given a new current token is seeded from it alone.
	 */
	@Test(timeout = 60000)
	public void resetDiscardsPreviousSequenceToken() {
		RecordingGenerator generator = new RecordingGenerator();
		AutoregressiveModel<Integer> model = generator.model;

		try {
			model.reset();
			model.setCurrentToken(1);
			model.setPrompt(null, 0);
			Assert.assertEquals(Integer.valueOf(11), model.next());
			Assert.assertEquals(Integer.valueOf(21), model.next());

			model.reset();
			Assert.assertNull(model.getCurrentToken());
			Assert.assertEquals(0, model.getCurrentStep());
			Assert.assertEquals(0.0, model.getPosition().toDouble(0), 0.0);
			try {
				model.next();
				Assert.fail("Generation after reset was seeded from the previous sequence's token");
			} catch (IllegalStateException expected) {
				Assert.assertEquals(List.of(1, 11, 21), generator.loaded);
			}

			model.setCurrentToken(2);
			Assert.assertEquals(Integer.valueOf(12), model.next());
			Assert.assertEquals(List.of(1, 11, 21, 2, 12), generator.loaded);
			Assert.assertEquals(2, model.getCurrentStep());
		} finally {
			model.destroy();
		}
	}
}
