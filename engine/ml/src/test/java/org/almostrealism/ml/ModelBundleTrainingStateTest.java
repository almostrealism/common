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

package org.almostrealism.ml;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Checks who owns a {@link ModelBundle}'s training state: a bundle built with
 * {@link ModelBundle.Builder#trainingState(Map)} shares the caller's tensors (an optimizer's moments
 * stay in use after the bundle is saved), while a bundle loaded from a file owns the state it decoded.
 * Also checks {@link StateDictionary#sharing(Map)} against the owning constructor.
 */
public class ModelBundleTrainingStateTest extends TestSuiteBase {

	/**
	 * A one-entry map holding a fresh tensor of the given length, filled with {@code value}.
	 *
	 * @param name   the entry's name
	 * @param length the tensor's length
	 * @param value  the value every element holds
	 * @return the map
	 */
	private static Map<String, PackedCollection> state(String name, int length, double value) {
		PackedCollection tensor = new PackedCollection(length);
		tensor.fill(value);
		Map<String, PackedCollection> state = new HashMap<>();
		state.put(name, tensor);
		return state;
	}

	/** A sharing dictionary releases nothing when destroyed; an owning one releases its tensors. */
	@Test(timeout = 60000)
	public void sharingDictionaryLeavesTensorsIntact() {
		Map<String, PackedCollection> shared = state("moment", 4, 1.0);
		Map<String, PackedCollection> owned = state("moment", 4, 1.0);
		PackedCollection ownedMoment = owned.get("moment");

		StateDictionary.sharing(shared).destroy();
		new StateDictionary(owned).destroy();

		Assert.assertEquals("the caller's map is left as it was", 1, shared.size());
		Assert.assertFalse(shared.get("moment").isDestroyed());
		Assert.assertEquals(1.0, shared.get("moment").toDouble(3), 0.0);
		Assert.assertTrue(ownedMoment.isDestroyed());
		shared.get("moment").destroy();
	}

	/**
	 * Destroying a built bundle releases its weights but not the training state the builder was
	 * given, which the caller still uses; an empty state is accepted too.
	 */
	@Test(timeout = 60000)
	public void builtBundleDoesNotReleaseTrainingState() {
		Map<String, PackedCollection> moments = state("adam.m", 8, 0.5);
		Map<String, PackedCollection> weights = state("layers.0.q_proj.lora_a", 4, 2.0);
		PackedCollection adapter = weights.get("layers.0.q_proj.lora_a");

		ModelBundle bundle = ModelBundle.forAdapter(weights, new AdapterConfig().rank(4), "checkpoint")
				.trainingState(moments).build();
		Assert.assertSame(moments.get("adam.m"), bundle.getTrainingState().get("adam.m"));
		bundle.destroy();

		Assert.assertTrue(adapter.isDestroyed());
		Assert.assertEquals("the optimizer's map is left as it was", 1, moments.size());
		Assert.assertFalse(moments.get("adam.m").isDestroyed());
		Assert.assertEquals(0.5, moments.get("adam.m").toDouble(7), 0.0);
		moments.get("adam.m").destroy();

		ModelBundle empty = ModelBundle.forAdapter(state("w", 2, 0.0), new AdapterConfig().rank(4), "checkpoint")
				.trainingState(Map.of()).build();
		Assert.assertTrue(empty.getTrainingState().keySet().isEmpty());
		empty.destroy();
	}

	/**
	 * Saving a bundle built over the caller's state leaves the state usable, and the bundle loaded
	 * from the file holds its own decoded copy, which destroying the loaded bundle releases.
	 *
	 * @throws IOException if the bundle cannot be written or read
	 */
	@Test(timeout = 60000)
	public void loadedBundleOwnsItsDecodedState() throws IOException {
		Map<String, PackedCollection> moments = state("adam.v", 3, 0.25);
		Path file = Files.createTempFile("bundle-training-state", ".pb");
		try {
			ModelBundle.forAdapter(state("w", 2, 1.0), new AdapterConfig().rank(4), "checkpoint")
					.trainingState(moments).save(file);
			Assert.assertFalse(moments.get("adam.v").isDestroyed());

			ModelBundle loaded = ModelBundle.load(file);
			PackedCollection decoded = loaded.getTrainingState().get("adam.v");
			Assert.assertNotSame(moments.get("adam.v"), decoded);
			Assert.assertEquals(0.25, decoded.toDouble(2), 0.0);
			loaded.destroy();
			Assert.assertTrue(decoded.isDestroyed());
			Assert.assertFalse(moments.get("adam.v").isDestroyed());
		} finally {
			Files.deleteIfExists(file);
			moments.get("adam.v").destroy();
		}
	}
}
