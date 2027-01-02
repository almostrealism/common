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

package org.almostrealism.graph.model.test;

import io.almostrealism.collect.RepeatTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.mem.MemoryRegionList;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.GradientRecorder;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Verifies that {@link Model#freeze} protects memory rather than one view of it. Two dense weights
 * share one allocation; the first is frozen and the second is trained. The frozen weight is given to
 * the model through one view of the allocation and read by its layer through another, and after a
 * training step the memory it occupies must be bit-for-bit what it was, whichever view it is read
 * through, while the rest of the allocation has changed.
 */
public class FrozenViewTest extends TestSuiteBase implements ModelTestFeatures {
	/** Width of the input, of the output and of both weights. */
	private static final int SIZE = 4;

	/** Number of values in one weight. */
	private static final int LENGTH = SIZE * SIZE;

	/** Learning rate, large enough that a step visibly changes a trained weight. */
	private static final double LEARNING_RATE = 0.1;

	/** The allocation: the frozen weight followed by the trained one. */
	private final PackedCollection root = randn(shape(2 * LENGTH), 0.0, 1.0, new Random(5)).evaluate();

	/** The trained weight. */
	private final PackedCollection trained = root.range(shape(SIZE, SIZE), LENGTH);

	/** Freezing one view of a weight freezes it for a layer that reads it in another shape. */
	@Test(timeout = 5 * 60000)
	public void frozenViewReadThroughRange() {
		PackedCollection frozen = root.range(shape(SIZE, SIZE, 1, 1), 0);
		PackedCollection read = frozen.range(shape(SIZE, SIZE));
		Assert.assertNotSame("the layer must read another view", frozen, read);
		assertFrozen(List.of(frozen), read);
	}

	/** The traversal axis of the view that is frozen makes no difference. */
	@Test(timeout = 5 * 60000)
	public void frozenViewWithAnotherTraversalAxis() {
		assertFrozen(List.of(root.range(shape(LENGTH), 0).traverseEach()), root.range(shape(SIZE, SIZE), 0));
	}

	/** A layer that reads part of what is frozen, through no view of it, reads frozen memory. */
	@Test(timeout = 5 * 60000)
	public void weightInsideFrozenRegion() {
		PackedCollection allocation = randn(shape(3 * LENGTH), 0.0, 1.0, new Random(6)).evaluate();
		PackedCollection frozen = allocation.range(shape(2 * LENGTH), 0);
		PackedCollection read = allocation.range(shape(SIZE, SIZE), LENGTH);
		assertUnchangedByStep(List.of(frozen), read, frozen);
		Assert.assertEquals("a weight inside a frozen region must have no gradient",
				0, recordedGradients(List.of(frozen), read));
	}

	/**
	 * Freezing the first rows of a weight keeps those rows as they are while the others train, though
	 * the layer updates the weight as a whole.
	 */
	@Test(timeout = 5 * 60000)
	public void frozenRowsOfTrainedWeight() {
		PackedCollection weights = randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(7)).evaluate();
		PackedCollection rows = weights.range(shape(2, SIZE), 0);
		PackedCollection others = weights.range(shape(2, SIZE), 2 * SIZE);
		double[] before = others.toArray();
		assertUnchangedByStep(List.of(rows), weights, rows);
		Assert.assertFalse("the other rows must train", Arrays.equals(before, others.toArray()));
	}

	/**
	 * A frozen region that spans the last row of one weight and the first row of the next is saved and
	 * given back around the update of each, and since every value it gives back is one that must not
	 * change, the update of the first weight survives the update of the second: the rows outside the
	 * region train in both weights, and the region is unchanged.
	 */
	@Test(timeout = 5 * 60000)
	public void frozenRegionSpanningTwoTrainedWeights() {
		PackedCollection first = root.range(shape(SIZE, SIZE), 0);
		PackedCollection span = root.range(shape(2 * SIZE), LENGTH - SIZE);
		PackedCollection firstRows = root.range(shape(LENGTH - SIZE), 0);
		PackedCollection lastRows = root.range(shape(LENGTH - SIZE), LENGTH + SIZE);
		double[] firstBefore = firstRows.toArray();
		double[] lastBefore = lastRows.toArray();

		assertUnchangedByStep(List.of(span), first, span);
		Assert.assertFalse("the first weight outside the region must train",
				Arrays.equals(firstBefore, firstRows.toArray()));
		Assert.assertFalse("the second weight outside the region must train",
				Arrays.equals(lastBefore, lastRows.toArray()));
	}

	/**
	 * The memory that holds the frozen rows during an update belongs to the update that keeps them, and
	 * is released with it, while the weight is not.
	 */
	@Test(timeout = 60000)
	public void destroyedUpdateReleasesSavedValues() {
		PackedCollection weights = randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(8)).evaluate();
		ParameterUpdate<PackedCollection> update = ParameterUpdate.scaled(LEARNING_RATE)
				.excluding(List.of(weights.range(shape(2, SIZE), 0)));

		List<MemoryData> saved = MemoryRegionList.writes(
						update.apply("dense", p(weights), c(shape(SIZE, SIZE), new double[LENGTH])))
				.getRegions().stream().filter(region -> !region.overlaps(weights)).toList();
		Assert.assertFalse("the frozen rows must be saved", saved.isEmpty());

		update.destroy();
		saved.forEach(region -> Assert.assertTrue("saved values must be released", region.isDestroyed()));
		Assert.assertFalse("the weight belongs to the caller", weights.isDestroyed());
	}

	/**
	 * Part of a weight cannot be put back through a view that repeats it, so an update of the weight
	 * is refused rather than built without protecting what is frozen, while a weight elsewhere in the
	 * allocation is still updated.
	 */
	@Test(timeout = 60000)
	public void partFrozenThroughRepeatedViewIsRefused() {
		PackedCollection read = root.range(shape(SIZE, SIZE), 0);
		PackedCollection repeated = new PackedCollection(shape(2 * SIZE), 0,
				read.range(shape(SIZE), 0), 0, new RepeatTraversalOrdering(SIZE));
		ParameterUpdate<PackedCollection> update =
				ParameterUpdate.scaled(LEARNING_RATE).excluding(List.of(repeated));

		Assert.assertTrue(update.isAppliedTo(read));
		Assert.assertTrue(update.isAppliedTo(trained));
		Assert.assertThrows(UnsupportedOperationException.class,
				() -> update.apply("dense", p(read), c(shape(SIZE, SIZE), new double[LENGTH])));
		Assert.assertNotNull(update.apply("dense", p(trained), c(shape(SIZE, SIZE), new double[LENGTH])));
	}

	/** Data added to the frozen collection after the update was created is frozen as well. */
	@Test(timeout = 60000)
	public void frozenDataMayBeAddedLater() {
		List<MemoryData> frozen = new ArrayList<>();
		ParameterUpdate<PackedCollection> update = ParameterUpdate.scaled(LEARNING_RATE).excluding(frozen);
		Assert.assertTrue(update.isAppliedTo(trained));

		frozen.add(root.range(shape(LENGTH), LENGTH));
		Assert.assertFalse(update.isAppliedTo(trained));
		Assert.assertTrue(update.isAppliedTo(root.range(shape(SIZE, SIZE), 0)));
	}

	/**
	 * Trains one step with the first weight of the allocation frozen, and asserts that it is unchanged
	 * through every view, that no gradient is formed for it, and that the second weight trained.
	 *
	 * @param frozen what the model freezes
	 * @param read   the view of the frozen weight that the layer reads
	 */
	private void assertFrozen(List<PackedCollection> frozen, PackedCollection read) {
		double[] before = trained.toArray();
		assertUnchangedByStep(frozen, read, root.range(shape(LENGTH), 0));
		Assert.assertFalse("the weight elsewhere in the allocation must train",
				Arrays.equals(before, trained.toArray()));
		Assert.assertEquals("only the trained weight may have a gradient",
				1, recordedGradients(frozen, read, trained));
	}

	/**
	 * Trains one step and asserts that the frozen memory is bit-for-bit unchanged through the frozen
	 * collection, through the view the layer reads where the two coincide, and through its allocation.
	 *
	 * @param frozen what the model freezes
	 * @param read   the weight of the first layer
	 * @param memory a view of exactly the memory that must not change
	 */
	private void assertUnchangedByStep(List<? extends MemoryData> frozen, PackedCollection read,
									   PackedCollection memory) {
		MemoryData allocation = memory.getRootDelegate();
		Map<String, MemoryData> views = new LinkedHashMap<>();
		frozen.forEach(f -> views.put("frozen view " + views.size(), f));
		views.put("memory", memory);
		views.put("flat view", memory.range(shape(memory.getMemLength())));
		views.put("each view", memory.traverseEach());
		if (read.getMemLength() <= memory.getMemLength()) views.put("layer view", read);

		Map<String, double[]> before = new LinkedHashMap<>();
		views.forEach((name, view) -> before.put(name, view.toArray()));
		double[] allocationBefore = allocation.toArray(memory.getOffset(), memory.getMemLength());

		Model model = new Model(shape(SIZE), LEARNING_RATE);
		addLayers(model, read, trained);
		model.freeze(frozen);

		try (CompiledModel compiled = model.compile(true)) {
			compiled.forward(pack(0.5, -1.0, 2.0, 1.5));
			compiled.backward(pack(1.0, 0.5, -2.0, 0.75));
		}

		views.forEach((name, view) ->
				Assert.assertArrayEquals(name + " must be bit-identical", before.get(name), view.toArray(), 0.0));
		Assert.assertArrayEquals("the allocation must hold the same bits", allocationBefore,
				allocation.toArray(memory.getOffset(), memory.getMemLength()), 0.0);
	}

	/**
	 * Returns how many weights of a model have a gradient formed for them.
	 *
	 * @param frozen  what the model freezes
	 * @param weights the weights of its layers
	 * @return the number of gradients a backward pass records
	 */
	private int recordedGradients(List<? extends MemoryData> frozen, PackedCollection... weights) {
		List<PackedCollection> recorded = new ArrayList<>();
		GradientRecorder recorder = gradientRecorder(recorded);
		Model model = new Model(shape(SIZE), recorder);
		addLayers(model, weights);
		model.freeze(frozen);
		try (CompiledModel compiled = model.compile(true)) {
			compiled.forward(pack(0.5, -1.0, 2.0, 1.5));
			compiled.backward(pack(1.0, 0.5, -2.0, 0.75));
		}
		return recorded.size();
	}

	/**
	 * Adds one dense layer for each weight. The layers do not initialize their weights.
	 *
	 * @param model   the model to add the layers to
	 * @param weights the weights
	 */
	private void addLayers(Model model, PackedCollection... weights) {
		for (PackedCollection w : weights) {
			model.add(dense(w));
		}
	}
}
