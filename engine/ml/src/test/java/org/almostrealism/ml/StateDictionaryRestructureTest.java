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
import org.almostrealism.hardware.OperationList;
import org.almostrealism.persist.assets.BlockQuantizedTensor;
import org.almostrealism.persist.assets.GgmlType;
import org.almostrealism.persist.assets.test.GgufTestFile;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Tests of {@link StateDictionary#restructured(Set, Map, Map)}, the non-owning view a checkpoint is read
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
			StateDictionary view = base.restructured(Set.of("b"), Map.of("d", added), Map.of());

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

	/**
	 * A dictionary built over another through the protected view constructor presents the same
	 * tensors, but destroying it neither releases them nor empties the source, even when the
	 * source is an owning dictionary rather than a restructured view.
	 */
	@Test(timeout = 60000)
	public void viewConstructorLeavesTheSourceIntact() {
		try (StateDictionary base = base()) {
			PackedCollection a = base.get("a");
			StateDictionary presented = new StateDictionary(base) { };

			Assert.assertEquals(base.keySet(), presented.keySet());
			Assert.assertSame(a, presented.get("a"));

			presented.destroy();
			Assert.assertEquals(Set.of("a", "b", "c"), base.keySet());
			Assert.assertFalse("the view released the source's weight", a.isDestroyed());
			Assert.assertSame(a, base.get("a"));
			Assert.assertArrayEquals(new double[] {7, 8, 9, 10}, base.get("b").toArray(), 0.0);
		}
	}

	/** A removed name may be added back with another tensor, which replaces it in the view only. */
	@Test(timeout = 60000)
	public void removedNameMayBeReplaced() {
		PackedCollection replacement = pack(0.5);
		try (StateDictionary base = base()) {
			PackedCollection original = base.get("b");
			StateDictionary view = base.restructured(Set.of("b"), Map.of("b", replacement), Map.of());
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
			StateDictionary view = base.restructured(Collections.emptySet(), Collections.emptyMap(), Collections.emptyMap());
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
				base.restructured(Set.of("missing"), Collections.emptyMap(), Collections.emptyMap());
				Assert.fail("a missing weight was removed");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("missing"));
			}

			try {
				base.restructured(Set.of("b"), Map.of("a", added), Map.of());
				Assert.fail("a kept weight was replaced");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("Cannot add a"));
			}
		} finally {
			added.destroy();
		}
	}

	/**
	 * An added weight's fill is the setup of the view and of every group holding the weight, run
	 * once however many weights share it; a group holding none of the computed weights has no
	 * setup, and a fill naming a weight that is not added is rejected.
	 */
	@Test(timeout = 60000)
	public void fillsFollowTheirWeightsIntoGroups() {
		PackedCollection decoded = new PackedCollection(4);
		try (StateDictionary base = base()) {
			Supplier<Runnable> fill = a("fill", p(decoded), cp(base.get("b")).add(1.0));
			Map<String, PackedCollection> added = new HashMap<>();
			added.put("experts.0.w", decoded.range(shape(2), 0));
			added.put("experts.1.w", decoded.range(shape(2), 2));
			StateDictionary view = base.restructured(Set.of(), added,
					Map.of("experts.0.w", fill, "experts.1.w", fill));

			view.group("experts").setup().get().run();
			Assert.assertArrayEquals(new double[] {8, 9, 10, 11}, decoded.toArray(), 0.0);
			Assert.assertEquals(1, ((OperationList) view.setup()).size());
			Assert.assertEquals(1, ((OperationList) view.group("experts").group("1").setup()).size());
			Assert.assertTrue(((OperationList) base.setup()).isEmpty());

			try {
				base.restructured(Set.of(), Map.of(), Map.of("experts.0.w", fill));
				Assert.fail("a fill of a weight that is not added was accepted");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("experts.0.w"));
			}
		} finally {
			decoded.destroy();
		}
	}

	/**
	 * Destroying a view drops the operations that fill its computed weights, so its setup has
	 * nothing left to write, while a group taken from it earlier keeps its own.
	 */
	@Test(timeout = 60000)
	public void destroyedViewHasNoSetup() {
		PackedCollection decoded = new PackedCollection(4);
		try (StateDictionary base = base()) {
			Supplier<Runnable> fill = a("fill", p(decoded), cp(base.get("b")).add(1.0));
			StateDictionary view = base.restructured(Set.of(),
					Map.of("experts.w", decoded), Map.of("experts.w", fill));
			OperationList before = (OperationList) view.setup();
			StateDictionary group = view.group("experts");

			view.destroy();
			Assert.assertEquals(1, before.size());
			Assert.assertTrue(((OperationList) view.setup()).isEmpty());
			Assert.assertEquals(1, ((OperationList) group.setup()).size());
		} finally {
			decoded.destroy();
		}
	}

	/**
	 * A restructured view of a GGUF dictionary removes a block-quantised weight like any other,
	 * keeps the quantised weights it does not remove (with the file's metadata), and refuses to add
	 * a name a kept quantised weight already holds. The original keeps its quantised weight.
	 */
	@Test(timeout = 120000)
	public void restructuredHandlesQuantisedWeights() throws IOException {
		ByteBuffer codes = GgufTestFile.le(34).put(GgufTestFile.f16(0.5f));
		for (int i = 0; i < 32; i++) codes.put((byte) (i - 16));
		ByteBuffer floats = GgufTestFile.le(16);
		for (int i = 0; i < 4; i++) floats.putFloat(i + 0.5f);

		PackedCollection decoded = new PackedCollection(32);
		StateDictionary weights = new StateDictionary(new GgufTestFile()
				.string("general.architecture", "llama")
				.tensor("blk.0.w", new long[] { 32 }, GgmlType.Q8_0.getCode(), codes.array())
				.tensor("blk.0.v", new long[] { 32 }, GgmlType.Q8_0.getCode(), codes.array())
				.tensor("blk.0.n", new long[] { 4 }, GgmlType.F32.getCode(), floats.array())
				.writeDirectory("model.gguf").toString());
		try {
			BlockQuantizedTensor original = weights.getQuantized("blk.0.w");
			BlockQuantizedTensor kept = weights.getQuantized("blk.0.v");
			Supplier<Runnable> fill = a("fill", p(decoded), weights.producer("blk.0.w"));
			StateDictionary view = weights.restructured(Set.of("blk.0.w"),
					Map.of("blk.0.d", decoded), Map.of("blk.0.d", fill));

			Assert.assertEquals(Set.of("blk.0.d", "blk.0.n", "blk.0.v"), view.keySet());
			Assert.assertEquals(3, view.size());
			Assert.assertNull(view.getQuantized("blk.0.w"));
			Assert.assertFalse(view.containsKey("blk.0.w"));
			Assert.assertSame(kept, view.getQuantized("blk.0.v"));
			Assert.assertSame(weights.getMetadata(), view.getMetadata());
			Assert.assertSame(original, weights.getQuantized("blk.0.w"));

			StateDictionary group = view.group("blk.0");
			Assert.assertSame(kept, group.getQuantized("v"));
			group.setup().get().run();
			double[] x = decoded.toArray();
			for (int i = 0; i < 32; i++) {
				Assert.assertEquals("element " + i, 0.5 * (i - 16), x[i], 0.0);
			}

			try {
				weights.restructured(Set.of(), Map.of("blk.0.v", decoded), Map.of());
				Assert.fail("a kept quantised weight was replaced");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("Cannot add blk.0.v"));
			}

			view.destroy();
			Assert.assertNotNull("destroying the view released the root's tensor", original.getPlanes());
		} finally {
			weights.destroy();
			decoded.destroy();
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
