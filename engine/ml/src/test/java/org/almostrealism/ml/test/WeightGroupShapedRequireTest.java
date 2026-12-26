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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Checks {@link org.almostrealism.model.WeightGroup#require(String, io.almostrealism.collect.TraversalPolicy)}
 * over a {@link StateDictionary}: a weight stored with the expected shape up to trailing unit
 * dimensions is returned as a view in the shape the reader expects, holding the stored values, and
 * a weight of a different size, a weight of the same size in another layout, or a missing weight
 * is refused.
 */
public class WeightGroupShapedRequireTest extends TestSuiteBase {

	/**
	 * Builds a dictionary holding a 1x1 convolution kernel stored as a {@code [4, 3]} matrix with
	 * values {@code 0..11}, under {@code conv.weight}.
	 *
	 * @return the dictionary, which owns its weights
	 */
	private StateDictionary dictionary() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("conv.weight", integers(0, 12).reshape(shape(4, 3)).evaluate());
		return new StateDictionary(weights);
	}

	/** A weight stored as a matrix is read as a 1x1 kernel of the same size, with the same values. */
	@Test(timeout = 60000)
	public void sameSizeIsViewedInTheExpectedShape() {
		try (StateDictionary dictionary = dictionary()) {
			PackedCollection kernel = dictionary.require("conv.weight", shape(4, 3, 1, 1));
			Assert.assertEquals(4, kernel.getShape().getDimensions());
			Assert.assertEquals(4, kernel.getShape().length(0));
			Assert.assertEquals(3, kernel.getShape().length(1));
			Assert.assertEquals(1, kernel.getShape().length(2));
			Assert.assertEquals(1, kernel.getShape().length(3));

			double[] values = kernel.toArray();
			Assert.assertEquals(12, values.length);
			for (int i = 0; i < values.length; i++) {
				Assert.assertEquals(i, values[i], 0.0);
			}
		}
	}

	/** A weight with one value fewer or one value more than the expected shape is refused, naming the key. */
	@Test(timeout = 60000)
	public void differentSizeIsRefused() {
		try (StateDictionary dictionary = dictionary()) {
			for (int size : new int[] { 11, 13 }) {
				try {
					dictionary.require("conv.weight", shape(size));
					Assert.fail("a weight of 12 values was read as " + size);
				} catch (IllegalArgumentException expected) {
					Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("conv.weight"));
				}
			}
		}
	}

	/**
	 * A weight of the expected size stored in another layout, such as the transpose of the expected
	 * matrix, is refused naming the key, because reading it as the expected shape would take its
	 * values in the wrong order.
	 */
	@Test(timeout = 60000)
	public void sameSizeInAnotherLayoutIsRefused() {
		try (StateDictionary dictionary = dictionary()) {
			for (TraversalPolicy layout : new TraversalPolicy[] { shape(3, 4), shape(12), shape(2, 6), shape(1, 4, 3) }) {
				try {
					dictionary.require("conv.weight", layout);
					Assert.fail("a [4, 3] weight was read as " + layout);
				} catch (IllegalArgumentException expected) {
					Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("conv.weight"));
				}
			}
		}
	}

	/**
	 * {@link StateDictionary#unreadKeys()} reports every weight until it is read through
	 * {@link StateDictionary#require(String, TraversalPolicy)} or accounted for with
	 * {@link StateDictionary#markRead(String)}, and a failed read does not count as a read.
	 */
	@Test(timeout = 60000)
	public void unreadKeysReportsWeightsNotYetRead() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("conv.weight", integers(0, 12).reshape(shape(4, 3)).evaluate());
		weights.put("conv.bias", integers(0, 4).evaluate());
		weights.put("extra.weight", integers(0, 2).evaluate());

		try (StateDictionary dictionary = new StateDictionary(weights)) {
			Assert.assertEquals(3, dictionary.unreadKeys().size());

			try {
				dictionary.require("conv.weight", shape(3, 4));
				Assert.fail("a [4, 3] weight was read as [3, 4]");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(dictionary.unreadKeys().contains("conv.weight"));
			}

			dictionary.require("conv.weight", shape(4, 3, 1, 1));
			Assert.assertFalse(dictionary.unreadKeys().contains("conv.weight"));
			Assert.assertEquals(2, dictionary.unreadKeys().size());

			dictionary.markRead("conv.bias");
			Assert.assertEquals(Set.of("extra.weight"), dictionary.unreadKeys());
		}
	}

	/**
	 * A weight read as a producer counts as read, and {@link StateDictionary#requireAllRead(String)}
	 * fails, naming the reader and every unread weight, until each weight is read or accounted for.
	 */
	@Test(timeout = 60000)
	public void requireAllReadNamesEveryUnreadWeight() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("conv.weight", integers(0, 12).reshape(shape(4, 3)).evaluate());
		weights.put("conv.bias", integers(0, 4).evaluate());
		weights.put("extra.weight", integers(0, 2).evaluate());

		try (StateDictionary dictionary = new StateDictionary(weights)) {
			dictionary.producer("conv.weight");
			Assert.assertEquals(Set.of("conv.bias", "extra.weight"), dictionary.unreadKeys());

			IllegalStateException error = Assert.assertThrows(IllegalStateException.class,
					() -> dictionary.requireAllRead("the test model"));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("the test model"));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("conv.bias"));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("extra.weight"));

			dictionary.require("conv.bias", shape(4));
			dictionary.markRead("extra.weight");
			dictionary.requireAllRead("the test model");
		}
	}

	/**
	 * A weight read through a {@link StateDictionary#group(String) group}, or a group of a group, is
	 * a read of the dictionary the group was drawn from, and a weight read through the dictionary is
	 * a read in each of its groups.
	 */
	@Test(timeout = 60000)
	public void groupReadsAreReadsOfTheDictionary() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("model.conv.weight", integers(0, 12).reshape(shape(4, 3)).evaluate());
		weights.put("model.conv.bias", integers(0, 4).evaluate());
		weights.put("model.extra.weight", integers(0, 2).evaluate());

		try (StateDictionary dictionary = new StateDictionary(weights)) {
			StateDictionary model = dictionary.group("model");
			StateDictionary conv = model.group("conv");

			conv.require("weight", shape(4, 3));
			Assert.assertEquals(Set.of("bias"), conv.unreadKeys());
			Assert.assertEquals(Set.of("conv.bias", "extra.weight"), model.unreadKeys());
			Assert.assertEquals(Set.of("model.conv.bias", "model.extra.weight"), dictionary.unreadKeys());

			dictionary.require("model.conv.bias", shape(4));
			Assert.assertTrue(conv.unreadKeys().isEmpty());

			model.markRead("extra.weight");
			dictionary.requireAllRead("the test model");
		}
	}

	/**
	 * A weight required without an expected shape, as a PDSL layer reads its weight group, counts as
	 * read, directly and through a group. Looking a weight up with {@link StateDictionary#get(String)},
	 * asking for its shape, or requiring one that is missing, does not.
	 */
	@Test(timeout = 60000)
	public void unshapedRequireCountsAsRead() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("conv.weight", integers(0, 12).reshape(shape(4, 3)).evaluate());
		weights.put("conv.bias", integers(0, 4).evaluate());

		try (StateDictionary dictionary = new StateDictionary(weights)) {
			Assert.assertNotNull(dictionary.get("conv.weight"));
			Assert.assertEquals(12, dictionary.shapeOf("conv.weight").getTotalSize());
			Assert.assertThrows(IllegalArgumentException.class, () -> dictionary.require("conv.scale"));
			Assert.assertEquals(Set.of("conv.weight", "conv.bias"), dictionary.unreadKeys());

			dictionary.require("conv.weight");
			Assert.assertEquals(Set.of("conv.bias"), dictionary.unreadKeys());

			dictionary.group("conv").require("bias");
			dictionary.requireAllRead("the test model");
		}
	}

	/**
	 * An {@link StateDictionary#overlay(StateDictionary) overlay} keeps its own record of the weights
	 * read through it: reading a replaced weight and an inherited one through the overlay, or through
	 * a group of it, is a read of the overlay alone, so the overlay is the dictionary whose
	 * {@link StateDictionary#requireAllRead(String)} a model built from it answers, and the base and the
	 * replacements still report every weight as unread.
	 */
	@Test(timeout = 60000)
	public void overlayRecordsItsOwnReads() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("conv.weight", integers(0, 12).reshape(shape(4, 3)).evaluate());
		weights.put("conv.bias", integers(0, 4).evaluate());
		Map<String, PackedCollection> replaced = new HashMap<>();
		replaced.put("conv.weight", integers(12, 24).reshape(shape(4, 3)).evaluate());

		try (StateDictionary base = new StateDictionary(weights);
			 StateDictionary replacements = new StateDictionary(replaced)) {
			StateDictionary overlay = base.overlay(replacements);
			Assert.assertEquals(Set.of("conv.weight", "conv.bias"), overlay.unreadKeys());

			PackedCollection weight = overlay.require("conv.weight", shape(4, 3));
			Assert.assertEquals(12.0, weight.toDouble(0), 0.0);
			Assert.assertEquals(Set.of("conv.bias"), overlay.unreadKeys());

			overlay.group("conv").require("bias", shape(4));
			overlay.requireAllRead("the overlaid model");

			Assert.assertEquals(Set.of("conv.weight", "conv.bias"), base.unreadKeys());
			Assert.assertEquals(Set.of("conv.weight"), replacements.unreadKeys());
			Assert.assertThrows(IllegalStateException.class, () -> base.requireAllRead("the base model"));
		}
	}

	/** A weight the dictionary does not hold is refused even when a shape is expected. */
	@Test(timeout = 60000)
	public void missingWeightIsRefused() {
		try (StateDictionary dictionary = dictionary()) {
			try {
				dictionary.require("conv.bias", shape(4));
				Assert.fail("a missing weight was read");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("conv.bias"));
			}
		}
	}
}
