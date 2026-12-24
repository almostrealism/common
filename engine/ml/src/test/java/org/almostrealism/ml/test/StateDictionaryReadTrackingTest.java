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

package org.almostrealism.ml.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks the read tracking of {@link StateDictionary}: {@link StateDictionary#unreadKeys()} and
 * {@link StateDictionary#requireAllRead(String)} count a weight as read when it is read from the
 * dictionary itself or from a group or overlay of it, and not when it is only probed for.
 */
public class StateDictionaryReadTrackingTest extends TestSuiteBase {

	/**
	 * Builds a dictionary of three single-value weights, two of them under {@code block}.
	 *
	 * @return the dictionary, which owns its weights
	 */
	private StateDictionary dictionary() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("block.a.weight", new PackedCollection(shape(1)));
		weights.put("block.b.weight", new PackedCollection(shape(1)));
		weights.put("head.weight", new PackedCollection(shape(2)));
		return new StateDictionary(weights);
	}

	/** A weight read directly, or through a group, is no longer unread; a probe does not count. */
	@Test(timeout = 60000)
	public void readsThroughGroupsAreRecorded() {
		try (StateDictionary dictionary = dictionary()) {
			Assert.assertEquals(List.of("block.a.weight", "block.b.weight", "head.weight"),
					dictionary.unreadKeys());

			Assert.assertTrue(dictionary.containsKey("head.weight"));
			Assert.assertNull(dictionary.get("missing.weight"));
			Assert.assertEquals(3, dictionary.unreadKeys().size());

			dictionary.require("head.weight", shape(2));
			StateDictionary block = dictionary.group("block");
			block.get("a.weight");

			Assert.assertEquals(List.of("b.weight"), block.unreadKeys());
			Assert.assertEquals(List.of("block.b.weight"), dictionary.unreadKeys());

			IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
					() -> dictionary.requireAllRead("the test model"));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("block.b.weight"));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("the test model"));

			block.require("b.weight");
			dictionary.requireAllRead("the test model");
			block.requireAllRead("the test block");
		}
	}

	/** Checking an overlay's replacements reads nothing; reading through the overlay reads the base. */
	@Test(timeout = 60000)
	public void overlayReadsAreRecordedInTheBase() {
		Map<String, PackedCollection> replacement = new HashMap<>();
		replacement.put("head.weight", new PackedCollection(shape(2)));
		try (StateDictionary dictionary = dictionary();
			 StateDictionary replacements = new StateDictionary(replacement)) {
			StateDictionary overlaid = dictionary.overlay(replacements);
			Assert.assertEquals(3, dictionary.unreadKeys().size());

			overlaid.require("head.weight");
			Assert.assertEquals(List.of("block.a.weight", "block.b.weight"), dictionary.unreadKeys());
		}
	}

	/**
	 * A read through a view of a view reaches every dictionary in the chain, by the name the weight
	 * has in each, and a failed lookup through the chain records nothing.
	 */
	@Test(timeout = 60000)
	public void readsThroughChainedViewsReachTheBase() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("model.block.a.weight", new PackedCollection(shape(1)));
		weights.put("model.block.b.weight", new PackedCollection(shape(1)));
		weights.put("model.head.weight", new PackedCollection(shape(2)));
		Map<String, PackedCollection> replacement = new HashMap<>();
		replacement.put("model.head.weight", new PackedCollection(shape(2)));

		try (StateDictionary dictionary = new StateDictionary(weights);
			 StateDictionary replacements = new StateDictionary(replacement)) {
			StateDictionary model = dictionary.overlay(replacements).group("model");
			StateDictionary block = model.group("block");

			Assert.assertThrows(IllegalArgumentException.class, () -> block.require("c.weight"));
			Assert.assertNull(block.get("c.weight"));
			Assert.assertEquals(3, dictionary.unreadKeys().size());

			block.require("a.weight");
			model.get("head.weight");
			Assert.assertEquals(List.of("b.weight"), block.unreadKeys());
			Assert.assertEquals(List.of("block.b.weight"), model.unreadKeys());
			Assert.assertEquals(List.of("model.block.b.weight"), dictionary.unreadKeys());

			block.get("b.weight");
			dictionary.requireAllRead("the chained views");
		}
	}

	/**
	 * A weight a reader declares unused, directly or through a group, is accounted for in every
	 * dictionary of the chain, while a weight neither read nor declared is still reported.
	 */
	@Test(timeout = 60000)
	public void declaredUnusedWeightsAreAccountedFor() {
		try (StateDictionary dictionary = dictionary()) {
			StateDictionary block = dictionary.group("block");
			block.declareUnused("a.weight", "b.weight");
			Assert.assertEquals(List.of(), block.unreadKeys());
			Assert.assertEquals(List.of("head.weight"), dictionary.unreadKeys());

			IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
					() -> dictionary.requireAllRead("the test model"));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("head.weight"));

			dictionary.declareUnused("head.weight");
			dictionary.requireAllRead("the test model");
		}
	}

	/** Validating an overlay's replacements does not count them as read in the replacements. */
	@Test(timeout = 60000)
	public void overlayValidationReadsNoReplacement() {
		Map<String, PackedCollection> replacement = new HashMap<>();
		replacement.put("head.weight", new PackedCollection(shape(2)));
		try (StateDictionary dictionary = dictionary();
			 StateDictionary replacements = new StateDictionary(replacement)) {
			dictionary.overlay(replacements);
			Assert.assertEquals(List.of("head.weight"), replacements.unreadKeys());
		}
	}
}
