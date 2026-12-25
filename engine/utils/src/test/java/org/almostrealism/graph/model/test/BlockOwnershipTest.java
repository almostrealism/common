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

package org.almostrealism.graph.model.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.model.ForwardOnlyBlock;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Which collections {@link SequentialBlock#destroy()} and {@link Model#destroy()} release:
 * the weights of children the block owns and the state it allocated, but never the weights of a
 * child it {@link SequentialBlock#borrow(org.almostrealism.model.Block) borrows}.
 */
public class BlockOwnershipTest extends TestSuiteBase {
	/** The width of every layer. */
	private static final int SIZE = 4;

	/**
	 * A borrowed child survives the destruction of the block it was appended to, while a child
	 * added with {@link SequentialBlock#add} is destroyed with the block. Destroying the borrowed
	 * child afterwards releases its weights, so the survival comes from the borrow and not from a
	 * layer that never releases anything.
	 */
	@Test(timeout = 60000)
	public void destroyLeavesBorrowedChildAlive() {
		PackedCollection ownedWeight = weight();
		PackedCollection borrowedWeight = weight();
		CellularLayer borrowedLayer = dense(borrowedWeight).apply(shape(SIZE));

		SequentialBlock block = new SequentialBlock(shape(SIZE));
		block.add(dense(ownedWeight));
		Assert.assertSame(borrowedLayer, block.borrow(borrowedLayer));
		Assert.assertEquals(2, block.getBlocks().size());

		block.destroy();
		Assert.assertTrue("an owned child's weight was not released", ownedWeight.isDestroyed());
		Assert.assertFalse("a borrowed child's weight was released", borrowedWeight.isDestroyed());

		borrowedLayer.destroy();
		Assert.assertTrue("the borrowed layer did not own its weight", borrowedWeight.isDestroyed());
	}

	/**
	 * A block that borrows the same child twice still leaves it alive, and a borrowed child
	 * placed first does not protect an owned child appended after it.
	 */
	@Test(timeout = 60000)
	public void borrowIsByReference() {
		PackedCollection borrowedWeight = weight();
		PackedCollection ownedWeight = weight();
		CellularLayer borrowedLayer = dense(borrowedWeight).apply(shape(SIZE));

		SequentialBlock block = new SequentialBlock(shape(SIZE));
		block.borrow(borrowedLayer);
		block.borrow(borrowedLayer);
		block.add(dense(ownedWeight));

		block.destroy();
		Assert.assertFalse(borrowedWeight.isDestroyed());
		Assert.assertTrue(ownedWeight.isDestroyed());

		borrowedLayer.destroy();
	}

	/**
	 * {@link SequentialBlock#state} allocates a distinct zero-filled collection of the requested
	 * shape for every call, and {@link SequentialBlock#destroy()} releases each of them, including
	 * when the block has no children.
	 */
	@Test(timeout = 60000)
	public void stateIsZeroFilledAndReleasedWithTheBlock() {
		SequentialBlock block = new SequentialBlock(shape(SIZE));
		PackedCollection first = block.state(shape(3, SIZE));
		PackedCollection second = block.state(shape(2));

		Assert.assertNotSame(first, second);
		Assert.assertEquals(shape(3, SIZE), first.getShape());
		Assert.assertEquals(2, second.getShape().getTotalSize());
		for (double value : first.toArray()) Assert.assertEquals(0.0, value, 0.0);
		for (double value : second.toArray()) Assert.assertEquals(0.0, value, 0.0);

		block.destroy();
		Assert.assertTrue(first.isDestroyed());
		Assert.assertTrue(second.isDestroyed());

		block.destroy();
	}

	/**
	 * {@link Model#state} allocates state the model owns: it is released by
	 * {@link Model#destroy()} together with the model's layers.
	 */
	@Test(timeout = 60000)
	public void modelStateIsReleasedWithTheModel() {
		PackedCollection weight = weight();
		Model model = new Model(shape(SIZE));
		model.add(dense(weight));
		PackedCollection cache = model.state(shape(8, SIZE));

		Assert.assertEquals(8 * SIZE, cache.getShape().getTotalSize());
		Assert.assertFalse(cache.isDestroyed());

		model.destroy();
		Assert.assertTrue("model state was not released", cache.isDestroyed());
		Assert.assertTrue("model layer weight was not released", weight.isDestroyed());
	}

	/**
	 * A {@link ForwardOnlyBlock} owns the block it wraps: destroying the block it was appended to
	 * releases the wrapped layer's weight, and a repeated destroy is harmless.
	 */
	@Test(timeout = 60000)
	public void forwardOnlyBlockReleasesWrappedBlock() {
		PackedCollection weight = weight();
		SequentialBlock block = new SequentialBlock(shape(SIZE));
		ForwardOnlyBlock wrapper = block.add(new ForwardOnlyBlock(dense(weight).apply(shape(SIZE))));
		Assert.assertFalse(weight.isDestroyed());

		block.destroy();
		Assert.assertTrue("the wrapped layer's weight was not released", weight.isDestroyed());

		wrapper.destroy();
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
