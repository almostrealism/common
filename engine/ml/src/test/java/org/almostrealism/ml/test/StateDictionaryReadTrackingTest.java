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

package org.almostrealism.ml.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * Checks the record of reads a {@link StateDictionary} keeps for the models built from it: reads
 * through groups and overlays reach the dictionary they were taken from, an overlay keeps its own
 * record so that one model's reads do not hide another's unread weights, declared-unused weights
 * are not reported, and a weight looked up by shape is rejected when its layout differs, with a message naming the key and both shapes.
 */
public class StateDictionaryReadTrackingTest extends TestSuiteBase {

	/**
	 * A dictionary of three small weights, two of them in the {@code layer} group.
	 *
	 * @return the dictionary
	 */
	private StateDictionary dictionary() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("layer.a", new PackedCollection(shape(2, 3)).fill(1.0));
		weights.put("layer.b", new PackedCollection(shape(4)).fill(2.0));
		weights.put("norm", new PackedCollection(shape(3)).fill(3.0));
		return new StateDictionary(weights);
	}

	/** A read through a group is recorded under the weight's full name; checking existence is not a read. */
	@Test(timeout = 30000)
	public void readsThroughGroupsReachTheDictionary() {
		StateDictionary weights = dictionary();
		Assert.assertTrue(weights.containsKey("norm"));
		Assert.assertEquals(Arrays.asList("layer.a", "layer.b", "norm"), weights.unreadKeys());

		weights.group("layer").require("b");
		weights.get("norm");
		Assert.assertEquals(Collections.singletonList("layer.a"), weights.unreadKeys());

		try {
			weights.requireAllRead("the model");
			Assert.fail("an unread weight must be reported");
		} catch (IllegalStateException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("layer.a"));
		}

		weights.declareUnused("layer.a");
		weights.requireAllRead("the model");
	}

	/** A read through an overlay is recorded in the base, whether or not the weight was replaced. */
	@Test(timeout = 30000)
	public void readsThroughOverlaysReachTheBase() {
		StateDictionary base = dictionary();
		Map<String, PackedCollection> replacement = new HashMap<>();
		replacement.put("norm", new PackedCollection(shape(3)).fill(4.0));
		StateDictionary overlay = base.overlay(new StateDictionary(replacement));
		Assert.assertEquals(Arrays.asList("layer.a", "layer.b", "norm"), base.unreadKeys());

		Assert.assertEquals(4.0, overlay.get("norm").toDouble(0), 0.0);
		overlay.group("layer").get("a");
		Assert.assertEquals(Collections.singletonList("layer.b"), base.unreadKeys());
	}

	/**
	 * Two readers of one dictionary, each reading through its own overlay with no replacements, each
	 * keep their own record: what one reads does not hide what the other left unread, while the
	 * shared dictionary sees the reads of both.
	 */
	@Test(timeout = 30000)
	public void overlaysKeepTheirOwnRecord() {
		StateDictionary shared = dictionary();
		StateDictionary first = shared.overlay(new StateDictionary(new HashMap<>()));
		StateDictionary second = shared.overlay(new StateDictionary(new HashMap<>()));

		first.require("layer.a");
		first.require("layer.b");
		first.require("norm");
		second.group("layer").require("a");

		first.requireAllRead("the first model");
		Assert.assertEquals(Arrays.asList("layer.b", "norm"), second.unreadKeys());
		Assert.assertTrue(shared.unreadKeys().isEmpty());
		Assert.assertSame(shared.get("norm"), second.get("norm"));

		second.destroy();
		Assert.assertEquals(3.0, shared.get("norm").toDouble(0), 0.0);
	}

	/**
	 * Reads made at the same time on several threads, each through an overlay of its own, are all
	 * recorded in the dictionary the overlays share.
	 */
	@Test(timeout = 60000)
	public void concurrentReadsAreAllRecorded() {
		int count = 20000;
		int readers = 8;
		PackedCollection value = new PackedCollection(shape(1)).fill(1.0);
		Map<String, PackedCollection> weights = new HashMap<>();
		IntStream.range(0, count).forEach(i -> weights.put("w" + i, value));
		StateDictionary shared = new StateDictionary(weights);

		IntStream.range(0, readers).parallel().forEach(reader -> {
			StateDictionary view = shared.overlay(new StateDictionary(new HashMap<>()));
			IntStream.range(0, count).filter(i -> i % readers == reader).forEach(i -> view.require("w" + i));
		});
		Assert.assertEquals(Collections.emptyList(), shared.unreadKeys());
	}

	/**
	 * Asking for a weight's shape, or for a weight the dictionary does not hold, records nothing, and
	 * declaring a name the dictionary does not hold unused is accepted.
	 */
	@Test(timeout = 30000)
	public void shapesAndAbsentWeightsAreNotReads() {
		StateDictionary weights = dictionary();
		Assert.assertArrayEquals(shape(2, 3).extent(), weights.shapeOf("layer.a").extent());
		Assert.assertNull(weights.get("absent"));
		Assert.assertThrows(IllegalArgumentException.class, () -> weights.require("absent"));
		weights.declareUnused("absent");
		Assert.assertEquals(Arrays.asList("layer.a", "layer.b", "norm"), weights.unreadKeys());
	}

	/**
	 * A weight looked up by shape is viewed in that shape when the shapes differ only by trailing
	 * dimensions of size one, and records a read; one of another size, or of the same size in
	 * another layout, is rejected with a message naming the key and both shapes.
	 */
	@Test(timeout = 30000)
	public void requireByShapeChecksLayout() {
		StateDictionary weights = dictionary();
		TraversalPolicy expected = shape(2, 3, 1);
		Assert.assertArrayEquals(expected.extent(), weights.require("layer.a", expected).getShape().extent());
		Assert.assertEquals(Arrays.asList("layer.b", "norm"), weights.unreadKeys());

		assertShapeRejected(() -> weights.require("layer.a", shape(3, 2)), "layer.a", shape(3, 2), shape(2, 3));
		assertShapeRejected(() -> weights.require("layer.b", shape(5)), "layer.b", shape(5), shape(4));
	}

	/**
	 * The exact-shape check accepts a weight stored in the expected shape and rejects one whose
	 * stored shape differs even by a trailing dimension of size one, with the same message as
	 * {@link StateDictionary#require(String, TraversalPolicy)}.
	 */
	@Test(timeout = 30000)
	public void requireShapesChecksStoredShape() {
		StateDictionary weights = dictionary();
		weights.requireShapes(Collections.singletonMap("layer.a", shape(2, 3)));
		assertShapeRejected(() -> weights.requireShapes(Collections.singletonMap("layer.a", shape(2, 3, 1))),
				"layer.a", shape(2, 3, 1), shape(2, 3));
	}

	/**
	 * Checking the shapes of a dictionary's weights is not a read of them, so the weights a model
	 * forgets to read are still reported after the checkpoint was checked against its configuration.
	 */
	@Test(timeout = 30000)
	public void requireShapesIsNotARead() {
		StateDictionary weights = dictionary();
		weights.requireShapes(Map.of("layer.a", shape(2, 3), "layer.b", shape(4), "norm", shape(3)));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> weights.requireShapes(Map.of("absent", shape(3))));

		weights.require("layer.a");
		Assert.assertEquals(Arrays.asList("layer.b", "norm"), weights.unreadKeys());
		Assert.assertThrows(IllegalStateException.class, () -> weights.requireAllRead("the model"));
	}

	/**
	 * Runs {@code check} and asserts it fails with an {@link IllegalArgumentException} naming the
	 * key and both shapes.
	 *
	 * @param check    the shape check expected to fail
	 * @param key      the weight's name
	 * @param expected the shape the check asked for
	 * @param actual   the shape the weight is stored with
	 */
	private static void assertShapeRejected(Runnable check, String key,
											TraversalPolicy expected, TraversalPolicy actual) {
		try {
			check.run();
			Assert.fail(key + " must be rejected as " + expected);
		} catch (IllegalArgumentException e) {
			String message = e.getMessage();
			Assert.assertTrue(message, message.contains(key));
			Assert.assertTrue(message, message.contains(expected.toString()));
			Assert.assertTrue(message, message.contains(actual.toString()));
		}
	}
}
