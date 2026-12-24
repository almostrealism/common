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
 * Checks {@link org.almostrealism.model.WeightGroup#stacked(String)} over the members of a
 * {@link StateDictionary} group: the stack is every member's tensor as a row, in member order,
 * read from the members' own tensors, which keep their values. A group of more members, each too
 * large to be folded into an aggregate kernel argument, than a backend with a small limit on kernel
 * arguments accepts (Metal accepts 29) is stacked by the same {@code concat} as any other group.
 */
public class StateDictionaryStackTest extends TestSuiteBase {

	/** Number of members, more than a kernel on a backend with a small argument limit can take. */
	private static final int MEMBERS = 40;

	/** Number of values in each member's tensor of a small group. */
	private static final int SIZE = 6;

	/** Number of values in each member's tensor of a large group, too many to fold into an aggregate. */
	private static final int LARGE = 1200;

	/**
	 * Builds a dictionary with a group of {@link #MEMBERS} experts, each holding {@code w} of shape
	 * {@code [2, size / 2]} with values {@code 100 e + j}, and one weight outside the group.
	 *
	 * @param size the number of values in each expert's tensor
	 * @return the dictionary, which owns its weights
	 */
	private StateDictionary dictionary(int size) {
		Map<String, PackedCollection> weights = new HashMap<>();
		for (int e = 0; e < MEMBERS; e++) {
			weights.put("layer.experts." + e + ".w",
					integers(0, size).add(c(100.0 * e)).reshape(shape(2, size / 2)).evaluate());
		}
		weights.put("layer.norm", PackedCollection.of(1.0, 2.0));
		return new StateDictionary(weights);
	}

	/**
	 * Asserts that a stack of {@link #MEMBERS} rows of {@code size} values holds
	 * {@code offset + 100 e + j} at position {@code j} of row {@code e}.
	 *
	 * @param stack  the evaluated stack
	 * @param size   the number of values in each row
	 * @param offset the value added to every position
	 */
	private static void assertStack(PackedCollection stack, int size, double offset) {
		double[] values = stack.toArray();
		Assert.assertEquals(MEMBERS * size, values.length);
		for (int i = 0; i < values.length; i++) {
			Assert.assertEquals(offset + 100.0 * (i / size) + i % size, values[i], 0.0);
		}
	}

	/** Every weight holds the same values after stacking, and the group's stack is every member in order. */
	@Test(timeout = 60000)
	public void layoutKeepsEveryWeight() {
		try (StateDictionary dictionary = dictionary(SIZE);
			 PackedCollection stacked = dictionary.group("layer.experts").stacked("w").evaluate()) {
			for (int e = 0; e < MEMBERS; e++) {
				PackedCollection weight = dictionary.require("layer.experts." + e + ".w");
				Assert.assertEquals(2, weight.getShape().length(0));
				Assert.assertEquals(3, weight.getShape().length(1));
				for (int j = 0; j < SIZE; j++) {
					Assert.assertEquals(100.0 * e + j, weight.toDouble(j), 0.0);
				}
			}
			Assert.assertEquals(2.0, dictionary.require("layer.norm").toDouble(1), 0.0);
			assertStack(stacked, SIZE, 0.0);
		}
	}

	/**
	 * The stack of {@link #MEMBERS} members too large to fold into an aggregate argument, more
	 * than one kernel on a backend with a small argument limit can read, is every member in order.
	 */
	@Test(timeout = 120000)
	public void largeMembersAreStacked() {
		try (StateDictionary dictionary = dictionary(LARGE);
			 PackedCollection stacked = dictionary.group("layer.experts").stacked("w").evaluate()) {
			assertStack(stacked, LARGE, 0.0);
		}
	}

	/**
	 * A member chosen at run time from the stack of {@link #MEMBERS} large members is gathered
	 * the way a routed mixture member reads it.
	 */
	@Test(timeout = 120000)
	public void chosenMemberIsGatheredFromTheLayout() {
		try (StateDictionary dictionary = dictionary(LARGE);
			 PackedCollection position = PackedCollection.of(37.0)) {
			CollectionProducer stack = dictionary.group("layer.experts").stacked("w");
			try (PackedCollection chosen = rows(shape(1, LARGE), reshape(shape(MEMBERS, LARGE), stack),
					p(position)).evaluate()) {
				double[] values = chosen.toArray();
				Assert.assertEquals(LARGE, values.length);
				for (int j = 0; j < LARGE; j++) {
					Assert.assertEquals(3700.0 + j, values[j], 0.0);
				}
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
	 * A group whose last member holds its weight in another shape is refused, and every member's
	 * weights are still the tensors the dictionary was built with.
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
				dictionary.group("layer.experts").stacked("w");
				Assert.fail("members of different shapes were stacked");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("member " + (members - 1)));
			}

			Assert.assertEquals(original.keySet(), dictionary.keySet());
			original.forEach((key, weight) -> Assert.assertSame(key, weight, dictionary.require(key)));
		}
	}

	/**
	 * Members holding several weight names, as an expert holds {@code gate_proj}, {@code up_proj}
	 * and {@code down_proj}, are stacked by name, each name's stack holding that name's values. The
	 * members are large, so this is the stacking a Qwen3 MoE decoder does on a backend with a small
	 * argument limit, and its values are the rows that laying the members out contiguously produced.
	 */
	@Test(timeout = 120000)
	public void layoutKeepsEveryWeightName() {
		String[] names = { "gate_proj", "up_proj", "down_proj" };
		Map<String, PackedCollection> weights = new HashMap<>();
		for (int e = 0; e < MEMBERS; e++) {
			for (int n = 0; n < names.length; n++) {
				weights.put("layer.experts." + e + "." + names[n],
						integers(0, LARGE).add(c(1000.0 * n + 100.0 * e)).reshape(shape(2, LARGE / 2)).evaluate());
			}
		}

		try (StateDictionary dictionary = new StateDictionary(weights)) {
			for (int n = 0; n < names.length; n++) {
				try (PackedCollection stacked = dictionary.group("layer.experts").stacked(names[n]).evaluate()) {
					assertStack(stacked, LARGE, 1000.0 * n);
				}
			}
		}
	}

	/**
	 * {@link org.almostrealism.model.WeightGroup#require(String, io.almostrealism.collect.TraversalPolicy)}
	 * reads a flat weight in another shape of the same size as a view of the stored values, and
	 * refuses a shape of another size or a missing name.
	 */
	@Test(timeout = 60000)
	public void requireInShapeIsAViewOfTheWeight() {
		try (StateDictionary dictionary = dictionary(SIZE)) {
			PackedCollection stored = dictionary.require("layer.experts.3.w");
			PackedCollection flat = dictionary.require("layer.experts.3.w", shape(SIZE));
			Assert.assertEquals(1, flat.getShape().getDimensions());
			Assert.assertEquals(SIZE, flat.getShape().length(0));

			PackedCollection transposedLayout = dictionary.require("layer.experts.3.w", shape(3, 2));
			Assert.assertEquals(3, transposedLayout.getShape().length(0));
			Assert.assertEquals(2, transposedLayout.getShape().length(1));
			for (int j = 0; j < SIZE; j++) {
				Assert.assertEquals(300.0 + j, flat.toDouble(j), 0.0);
				Assert.assertEquals(300.0 + j, transposedLayout.toDouble(j), 0.0);
			}

			stored.setMem(4, -7.0);
			Assert.assertEquals(-7.0, flat.toDouble(4), 0.0);
			Assert.assertEquals(-7.0, transposedLayout.toDouble(4), 0.0);

			try {
				dictionary.require("layer.experts.3.w", shape(SIZE + 1));
				Assert.fail("a weight of " + SIZE + " values was read in a shape of " + (SIZE + 1));
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("layer.experts.3.w"));
			}

			try {
				dictionary.require("layer.experts.3.x", shape(SIZE));
				Assert.fail("a missing weight was read");
			} catch (IllegalArgumentException expected) {
				Assert.assertNotNull(expected.getMessage());
			}
		}
	}

	/** A group taken from a group view stacks the same members as one taken from the root. */
	@Test(timeout = 60000)
	public void groupViewStacksTheSameMembers() {
		try (StateDictionary dictionary = dictionary(SIZE);
			 PackedCollection fromView = dictionary.group("layer").group("experts").stacked("w").evaluate();
			 PackedCollection fromRoot = dictionary.group("layer.experts").stacked("w").evaluate()) {
			Assert.assertArrayEquals(fromRoot.toArray(), fromView.toArray(), 0.0);
			assertStack(fromView, SIZE, 0.0);
		}
	}
}
