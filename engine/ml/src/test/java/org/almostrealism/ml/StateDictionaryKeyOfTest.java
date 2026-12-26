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
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Checks {@link StateDictionary#keyOf(PackedCollection)}: a tensor is traced back to the name its
 * dictionary holds it under, by identity rather than by value, and relative to a {@link
 * StateDictionary#group group} when asked of the group.
 */
public class StateDictionaryKeyOfTest extends TestSuiteBase {

	/** Name of the query projection in the synthetic dictionary. */
	private static final String QUERY = "model.layers.0.self_attn.q_proj.weight";

	/** Name of the key projection in the synthetic dictionary. */
	private static final String KEY = "model.layers.0.self_attn.k_proj.weight";

	/**
	 * A dictionary of two tensors of the same shape and the same (zero) contents, so that only
	 * identity can tell them apart.
	 *
	 * @return the dictionary, owned by the caller
	 */
	private static StateDictionary dictionary() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put(QUERY, new PackedCollection(4, 3));
		weights.put(KEY, new PackedCollection(4, 3));
		return new StateDictionary(weights);
	}

	/** Each of two equal tensors is found under its own name, not its twin's. */
	@Test(timeout = 60000)
	public void equalTensorsAreTracedByIdentity() {
		StateDictionary dictionary = dictionary();
		try {
			Assert.assertEquals(QUERY, dictionary.keyOf(dictionary.get(QUERY)));
			Assert.assertEquals(KEY, dictionary.keyOf(dictionary.get(KEY)));
		} finally {
			dictionary.destroy();
		}
	}

	/** A group names a tensor without the group's own prefix. */
	@Test(timeout = 60000)
	public void groupNamesAreRelative() {
		StateDictionary dictionary = dictionary();
		try {
			StateDictionary layer = dictionary.group("model.layers.0");
			Assert.assertEquals("self_attn.q_proj.weight", layer.keyOf(dictionary.get(QUERY)));
		} finally {
			dictionary.destroy();
		}
	}

	/**
	 * A tensor the dictionary does not hold is refused, even one equal in shape and contents to a
	 * tensor it does hold, and so is a tensor held only outside a group.
	 */
	@Test(timeout = 60000)
	public void foreignTensorsAreRefused() {
		StateDictionary dictionary = dictionary();
		PackedCollection twin = new PackedCollection(4, 3);
		try {
			try {
				dictionary.keyOf(twin);
				Assert.fail("A tensor the dictionary does not hold was given a name");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("does not hold"));
			}

			try {
				dictionary.group("model.layers.1").keyOf(dictionary.get(QUERY));
				Assert.fail("A group named a tensor outside it");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("does not hold"));
			}
		} finally {
			twin.destroy();
			dictionary.destroy();
		}
	}
}
