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

package org.almostrealism.dsl;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.model.Block;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Destroying a block built by a PDSL program leaves alive everything the caller supplied to the
 * program: weight arguments, which the built-in layers borrow, and block arguments, which the
 * built block borrows as stages.
 */
public class PdslOwnershipTest extends TestSuiteBase {
	/** The width of every layer. */
	private static final int SIZE = 4;

	/** A program whose layer places a caller's block as a stage and then a dense projection. */
	private static final String SOURCE = String.join("\n",
			"layer project(w: weight) {",
			"    dense(w)",
			"}",
			"layer staged(features: block, w: weight) {",
			"    features",
			"    dense(w)",
			"}",
			"");

	/**
	 * A weight passed to a PDSL program belongs to the caller: destroying the built block leaves
	 * it alive.
	 */
	@Test(timeout = 60000)
	public void destroyLeavesWeightArgumentAlive() {
		PackedCollection weight = weight();
		Map<String, Object> args = new HashMap<>();
		args.put("w", weight);

		Block block = build("project", args);
		block.destroy();
		Assert.assertFalse("the caller's weight was released", weight.isDestroyed());
		weight.destroy();
	}

	/**
	 * A block passed to a PDSL program belongs to the caller: destroying the built block leaves it
	 * and its weights alive, and the caller's own release of it still releases its weights.
	 */
	@Test(timeout = 60000)
	public void destroyLeavesBlockArgumentAlive() {
		PackedCollection featureWeight = weight();
		PackedCollection projection = weight();
		CellularLayer features = dense(featureWeight).apply(shape(SIZE));

		Map<String, Object> args = new HashMap<>();
		args.put("features", features);
		args.put("w", projection);

		Block block = build("staged", args);
		block.destroy();
		Assert.assertFalse("the caller's block was released", featureWeight.isDestroyed());
		Assert.assertFalse("the caller's weight was released", projection.isDestroyed());

		features.destroy();
		Assert.assertTrue("the caller's block did not own its weight", featureWeight.isDestroyed());
		projection.destroy();
	}

	/**
	 * Builds a layer of {@link #SOURCE}.
	 *
	 * @param layer the layer name
	 * @param args  the arguments of the layer
	 * @return the built block
	 */
	private Block build(String layer, Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parse(SOURCE), layer, shape(SIZE), args);
	}

	/**
	 * A square weight matrix for one dense layer.
	 *
	 * @return a {@code [SIZE, SIZE]} matrix of small values
	 */
	private PackedCollection weight() {
		PackedCollection weight = new PackedCollection(shape(SIZE, SIZE));
		cos(integers(0, SIZE * SIZE)).multiply(0.1).into(weight.traverseEach()).evaluate();
		return weight;
	}
}
