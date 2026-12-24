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

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Tests of {@link StateDictionary#restructured(Set, Map)}, the non-owning view a checkpoint is read
 * through when a model reads its tensors in another layout, and of
 * {@link StateDictionary#require(String, io.almostrealism.collect.TraversalPolicy)}, which requires
 * a weight to have its published shape.
 */
public class StateDictionaryRestructureTest extends TestSuiteBase {

	/**
	 * Creates a dictionary of three small weights, {@code a [2, 3]}, {@code b [4]} and {@code c [3]}.
	 *
	 * @return the dictionary, which owns its weights
	 */
	private StateDictionary base() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("a", pack(1, 2, 3, 4, 5, 6).reshape(shape(2, 3)));
		weights.put("b", pack(7, 8, 9, 10));
		weights.put("c", pack(11, 12, 13));
		return new StateDictionary(weights);
	}

	/**
	 * The view leaves out the removed weights and holds the added ones, all as the same instances
	 * with nothing copied. The original keeps every weight, and destroying the view releases
	 * neither the original's weights nor the added ones.
	 */
	@Test(timeout = 60000)
	public void restructuredRemovesAndAddsWithoutCopying() {
		PackedCollection added = pack(-1, -2);
		try (StateDictionary base = base()) {
			PackedCollection a = base.get("a");
			StateDictionary view = base.restructured(Set.of("b"), Map.of("d", added));

			Assert.assertEquals(Set.of("a", "c", "d"), view.keySet());
			Assert.assertSame(a, view.get("a"));
			Assert.assertSame(added, view.get("d"));
			Assert.assertFalse(view.containsKey("b"));
			Assert.assertEquals(Set.of("a", "b", "c"), base.keySet());

			view.destroy();
			Assert.assertFalse("the view released the original's weight", a.isDestroyed());
			Assert.assertFalse("the view released an added weight", added.isDestroyed());
			Assert.assertArrayEquals(new double[] {1, 2, 3, 4, 5, 6}, base.get("a").toArray(), 0.0);
		} finally {
			added.destroy();
		}
	}

	/** A removed name may be added back with another tensor, which replaces it in the view only. */
	@Test(timeout = 60000)
	public void removedNameMayBeReplaced() {
		PackedCollection replacement = pack(0.5);
		try (StateDictionary base = base()) {
			PackedCollection original = base.get("b");
			StateDictionary view = base.restructured(Set.of("b"), Map.of("b", replacement));
			Assert.assertSame(replacement, view.get("b"));
			Assert.assertSame(original, base.get("b"));
		} finally {
			replacement.destroy();
		}
	}

	/** With nothing removed or added the view holds exactly the original's weights. */
	@Test(timeout = 60000)
	public void emptyRestructureIsTheSameWeights() {
		try (StateDictionary base = base()) {
			StateDictionary view = base.restructured(Collections.emptySet(), Collections.emptyMap());
			Assert.assertEquals(base.keySet(), view.keySet());
			for (String key : base.keySet()) {
				Assert.assertSame(key, base.get(key), view.get(key));
			}
		}
	}

	/**
	 * Removing a name the dictionary does not hold, or adding one it keeps, is rejected with a
	 * message naming the weight.
	 */
	@Test(timeout = 60000)
	public void restructuredRejectsUnknownRemovalAndCollidingAddition() {
		PackedCollection added = pack(1.0);
		try (StateDictionary base = base()) {
			try {
				base.restructured(Set.of("missing"), Collections.emptyMap());
				Assert.fail("a missing weight was removed");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("missing"));
			}

			try {
				base.restructured(Set.of("b"), Map.of("a", added));
				Assert.fail("a kept weight was replaced");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("Cannot add a"));
			}
		} finally {
			added.destroy();
		}
	}

	/**
	 * A weight is returned when it has the required shape, and rejected, with a message naming it
	 * and both shapes, when it has another shape of the same size or does not exist.
	 */
	@Test(timeout = 60000)
	public void requireChecksTheShape() {
		try (StateDictionary base = base()) {
			Assert.assertSame(base.get("a"), base.require("a", shape(2, 3)));

			try {
				base.require("a", shape(3, 2));
				Assert.fail("a [2, 3] weight was accepted as [3, 2]");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().startsWith("a must have shape"));
			}

			try {
				base.require("c", shape(4));
				Assert.fail("a [3] weight was accepted as [4]");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().startsWith("c must have shape"));
			}

			try {
				base.require("z", shape(3));
				Assert.fail("a missing weight was returned");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("'z'"));
			}
		}
	}
}
