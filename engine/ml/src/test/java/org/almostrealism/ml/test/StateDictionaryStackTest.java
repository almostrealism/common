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

import io.almostrealism.collect.RepeatTraversalOrdering;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Checks {@link StateDictionary#stackMembers(String)}: a group's members are laid out as rows of
 * one collection without changing what any weight holds, and
 * {@link org.almostrealism.model.WeightGroup#stacked(String)} then reads that collection, so a
 * computation choosing among many members takes one argument for them, as a backend with a small
 * limit on kernel arguments requires.
 */
public class StateDictionaryStackTest extends TestSuiteBase {

	/** Number of members, more than a kernel on a backend with a small argument limit can take. */
	private static final int MEMBERS = 40;

	/** Number of values in each member's tensor. */
	private static final int SIZE = 6;

	/**
	 * Builds a dictionary with a group of {@link #MEMBERS} experts, each holding {@code w} of shape
	 * {@code [2, 3]} with values {@code 100 e + j}, and one weight outside the group.
	 *
	 * @return the dictionary, which owns its weights
	 */
	private StateDictionary dictionary() {
		Map<String, PackedCollection> weights = new HashMap<>();
		for (int e = 0; e < MEMBERS; e++) {
			weights.put("layer.experts." + e + ".w",
					integers(0, SIZE).add(c(100.0 * e)).reshape(shape(2, 3)).evaluate());
		}
		weights.put("layer.norm", PackedCollection.of(1.0, 2.0));
		return new StateDictionary(weights);
	}

	/** Every weight holds the same values after the layout, and the group's stack is every member in order. */
	@Test(timeout = 60000)
	public void layoutKeepsEveryWeight() {
		try (StateDictionary dictionary = dictionary()) {
			dictionary.stackMembers("layer.experts");

			for (int e = 0; e < MEMBERS; e++) {
				PackedCollection weight = dictionary.require("layer.experts." + e + ".w");
				Assert.assertEquals(2, weight.getShape().length(0));
				Assert.assertEquals(3, weight.getShape().length(1));
				for (int j = 0; j < SIZE; j++) {
					Assert.assertEquals(100.0 * e + j, weight.toDouble(j), 0.0);
				}
			}
			Assert.assertEquals(2.0, dictionary.require("layer.norm").toDouble(1), 0.0);

			try (PackedCollection stacked = dictionary.group("layer.experts").stacked("w").evaluate()) {
				double[] stack = stacked.toArray();
				Assert.assertEquals(MEMBERS * SIZE, stack.length);
				for (int i = 0; i < stack.length; i++) {
					Assert.assertEquals(100.0 * (i / SIZE) + i % SIZE, stack[i], 0.0);
				}
			}
		}
	}

	/**
	 * A member chosen at run time from a laid-out group of {@link #MEMBERS} is gathered by one
	 * kernel, the way a routed mixture member reads it.
	 */
	@Test(timeout = 60000)
	public void chosenMemberIsGatheredFromTheLayout() {
		try (StateDictionary dictionary = dictionary();
			 PackedCollection position = PackedCollection.of(37.0)) {
			dictionary.stackMembers("layer.experts");

			CollectionProducer stack = dictionary.group("layer.experts").stacked("w");
			try (PackedCollection chosen = rows(shape(1, SIZE), reshape(shape(MEMBERS, SIZE), stack),
					p(position)).evaluate()) {
				Assert.assertArrayEquals(new double[] { 3700, 3701, 3702, 3703, 3704, 3705 },
						chosen.toArray(), 0.0);
			}
		}
	}

	/**
	 * Members that are consecutive rows of one collection, but read their rows through a
	 * {@link RepeatTraversalOrdering}, are not stacked as a plain view of that collection, which
	 * would read each row in memory order: the stack holds what each member reads.
	 */
	@Test(timeout = 60000)
	public void orderedMembersKeepTheirOrdering() {
		int members = 4;
		try (PackedCollection rows = integers(0, members * SIZE).evaluate()) {
			Map<String, PackedCollection> weights = new HashMap<>();
			for (int e = 0; e < members; e++) {
				weights.put("layer.experts." + e + ".w", new PackedCollection(shape(2, 3), 0, rows,
						e * SIZE, new RepeatTraversalOrdering(3)));
			}

			try (StateDictionary dictionary = new StateDictionary(weights);
				 PackedCollection stacked = dictionary.group("layer.experts").stacked("w").evaluate()) {
				double[] stack = stacked.toArray();
				Assert.assertEquals(members * SIZE, stack.length);
				for (int i = 0; i < stack.length; i++) {
					Assert.assertEquals(SIZE * (i / SIZE) + i % 3, stack[i], 0.0);
				}
			}
		}
	}

	/**
	 * A group whose last member holds one weight in another shape is refused before any weight of
	 * it is laid out: every member's weights, including those of names that could be laid out, are
	 * still the tensors the dictionary was built with.
	 */
	@Test(timeout = 60000)
	public void refusedLayoutLeavesTheDictionaryUnchanged() {
		int members = 3;
		Map<String, PackedCollection> weights = new HashMap<>();
		for (int e = 0; e < members; e++) {
			for (String key : new String[] { "a", "b", "c" }) {
				weights.put("layer.experts." + e + "." + key, PackedCollection.of(e, 1.0));
			}
			weights.put("layer.experts." + e + ".w", new PackedCollection(e == members - 1 ? 3 : 2));
		}
		Map<String, PackedCollection> original = new HashMap<>(weights);

		try (StateDictionary dictionary = new StateDictionary(weights)) {
			try {
				dictionary.stackMembers("layer.experts");
				Assert.fail("members of different shapes were laid out");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("member " + (members - 1)));
			}

			Assert.assertEquals(original.keySet(), dictionary.keySet());
			original.forEach((key, weight) -> Assert.assertSame(key, weight, dictionary.require(key)));
		}
	}

	/**
	 * Members holding several weight names, as an expert holds {@code gate_proj}, {@code up_proj}
	 * and {@code down_proj}, keep every name's values: laying out one name releases only that
	 * name's original tensors, so the names laid out after it still read live tensors.
	 */
	@Test(timeout = 60000)
	public void layoutKeepsEveryWeightName() {
		String[] names = { "gate_proj", "up_proj", "down_proj" };
		Map<String, PackedCollection> weights = new HashMap<>();
		for (int e = 0; e < MEMBERS; e++) {
			for (int n = 0; n < names.length; n++) {
				weights.put("layer.experts." + e + "." + names[n],
						integers(0, SIZE).add(c(1000.0 * n + 100.0 * e)).reshape(shape(2, 3)).evaluate());
			}
		}

		try (StateDictionary dictionary = new StateDictionary(weights)) {
			dictionary.stackMembers("layer.experts");

			for (int n = 0; n < names.length; n++) {
				try (PackedCollection stacked = dictionary.group("layer.experts").stacked(names[n]).evaluate()) {
					double[] stack = stacked.toArray();
					Assert.assertEquals(MEMBERS * SIZE, stack.length);
					for (int i = 0; i < stack.length; i++) {
						Assert.assertEquals(1000.0 * n + 100.0 * (i / SIZE) + i % SIZE, stack[i], 0.0);
					}
				}
			}
		}
	}

	/** Only the dictionary that owns its weights can lay them out. */
	@Test(timeout = 60000)
	public void groupViewCannotLayOut() {
		try (StateDictionary dictionary = dictionary()) {
			try {
				dictionary.group("layer").stackMembers("experts");
				Assert.fail("a group view laid out weights it does not own");
			} catch (IllegalStateException expected) {
				Assert.assertTrue(expected.getMessage().contains("owns"));
			}
		}
	}
}
