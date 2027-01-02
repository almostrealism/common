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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.hardware.mem.ReleaseOrigin;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.model.Block;
import org.almostrealism.model.ForwardOnlyBlock;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.model.WeightedBlock;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Which collections {@link SequentialBlock#destroy()} and {@link Model#destroy()} release:
 * the weights that the layers it owns allocated and the weights a {@link WeightedBlock} created,
 * but never the weights of a child it was
 * {@link SequentialBlock#add(org.almostrealism.model.Block, boolean) given} without inheriting it,
 * nor weights a layer was given.
 */
public class BlockOwnershipTest extends TestSuiteBase implements AllocationTestFeatures {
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
		CellularLayer ownedLayer = layer();
		CellularLayer borrowedLayer = layer();
		PackedCollection ownedWeight = ownedLayer.getWeights().get(0);
		PackedCollection borrowedWeight = borrowedLayer.getWeights().get(0);

		SequentialBlock block = new SequentialBlock(shape(SIZE));
		block.add(ownedLayer);
		Assert.assertSame(borrowedLayer, block.add(borrowedLayer, false));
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
		CellularLayer ownedLayer = layer();
		CellularLayer borrowedLayer = layer();
		PackedCollection ownedWeight = ownedLayer.getWeights().get(0);
		PackedCollection borrowedWeight = borrowedLayer.getWeights().get(0);

		SequentialBlock block = new SequentialBlock(shape(SIZE));
		block.add(borrowedLayer, false);
		block.add(borrowedLayer, false);
		block.add(ownedLayer);

		block.destroy();
		Assert.assertFalse(borrowedWeight.isDestroyed());
		Assert.assertTrue(ownedWeight.isDestroyed());

		borrowedLayer.destroy();
	}

	/**
	 * A block that a factory creates but that does not fit where it is added is released, by a
	 * block and by a model, while one the caller created and adds directly stays the caller's.
	 */
	@Test(timeout = 60000)
	public void addReleasesRejectedFactoryBlock() {
		SequentialBlock block = new SequentialBlock(shape(SIZE + 1));
		Model model = new Model(shape(SIZE + 1));
		List<CellularLayer> created = new ArrayList<>();
		Function<TraversalPolicy, CellularLayer> factory = inputShape -> {
			created.add(layer());
			return created.get(created.size() - 1);
		};

		CellularLayer supplied = layer();
		PackedCollection suppliedWeight = supplied.getWeights().get(0);
		Assert.assertThrows(IllegalArgumentException.class, () -> block.add(supplied));
		Assert.assertFalse("the caller's block was released", suppliedWeight.isDestroyed());

		Set<NativeRef<?>> baseline = allocatedBlocks();
		Assert.assertThrows(IllegalArgumentException.class, () -> block.add(factory));
		Assert.assertThrows(IllegalArgumentException.class, () -> model.add(factory));
		Assert.assertEquals(2, created.size());
		Assert.assertEquals("a rejected block was kept", Set.of(), blocksSince(baseline));

		supplied.destroy();
		block.destroy();
		model.destroy();
	}

	/**
	 * {@link WeightedBlock#weight} allocates a distinct zero-filled collection of the requested
	 * shape for every call, and {@link WeightedBlock#destroy()} releases each of them, including
	 * when the block has no children.
	 */
	@Test(timeout = 60000)
	public void weightIsZeroFilledAndReleasedWithTheBlock() {
		WeightedBlock block = new WeightedBlock(shape(SIZE));
		PackedCollection first = block.weight(shape(3, SIZE), w -> new OperationList());
		PackedCollection second = block.weight(shape(2), w -> new OperationList());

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
	 * A destroyed {@link WeightedBlock} refuses to create further weights, since nothing would
	 * release them, while weights created before the destruction stay released.
	 */
	@Test(timeout = 60000)
	public void weightIsRejectedAfterDestroy() {
		WeightedBlock block = new WeightedBlock(shape(SIZE));
		PackedCollection before = block.weight(shape(SIZE), w -> new OperationList());

		block.destroy();
		Assert.assertTrue(before.isDestroyed());

		IllegalStateException error = Assert.assertThrows(IllegalStateException.class,
				() -> block.weight(shape(2), w -> a(cp(w), cp(w).add(2.5))));
		Assert.assertEquals("Cannot create a weight for a destroyed block", error.getMessage());
	}

	/**
	 * A weight is zero-filled when it is created and set by the block's
	 * {@link WeightedBlock#setup() setup}, not before it, and the initializations run in creation
	 * order ahead of the setup of the children.
	 */
	@Test(timeout = 60000)
	public void weightIsInitializedBySetup() {
		WeightedBlock block = new WeightedBlock(shape(SIZE));
		PackedCollection weight = block.weight(shape(3, SIZE), w -> a(cp(w), cp(w).add(2.5)));
		PackedCollection derived = block.weight(shape(3, SIZE), w -> a(cp(w), cp(weight).multiply(2.0)));
		block.add(layer());

		for (double value : weight.toArray()) Assert.assertEquals(0.0, value, 0.0);

		block.setup().get().run();
		for (double value : weight.toArray()) Assert.assertEquals(2.5, value, 0.0);
		for (double value : derived.toArray()) Assert.assertEquals(5.0, value, 0.0);

		block.destroy();
		Assert.assertTrue(weight.isDestroyed());
		Assert.assertTrue(derived.isDestroyed());
	}

	/**
	 * The random values that a {@link WeightedBlock} initializes a weight from are released with the
	 * block, as those a dense layer initializes its own weight from are released with the layer.
	 */
	@Test(timeout = 60000)
	public void randomInitialValuesAreReleasedWithTheirOwner() {
		int rows = 7;
		int columns = 5;

		assertInitialValuesReleased(rows * columns, () -> {
			WeightedBlock block = new WeightedBlock(shape(SIZE));
			block.weight(shape(rows, columns), w -> randnInit(w, 0.5));
			return block;
		});
		assertInitialValuesReleased(rows * columns, () -> dense(columns, rows).apply(shape(columns)));
	}

	/**
	 * Asserts that setting up a block allocates memory of the size of its weight, and that
	 * destroying it leaves none, neither the weight nor the values it was initialized from. The
	 * weight must be the only collection of its size that the block creates.
	 *
	 * @param values the number of values of the weight
	 * @param create creates the block
	 */
	private void assertInitialValuesReleased(int values, Supplier<Block> create) {
		long bytes = (long) values * Hardware.getLocalHardware().getPrecision().bytes();
		Set<NativeRef<?>> baseline = allocatedBlocks();

		Block block = create.get();
		Runnable setup = Process.optimized(block.setup()).get();
		setup.run();
		int held = blocksSince(baseline, size -> size == bytes).size();
		log("held=" + held);
		Assert.assertTrue("no weight was allocated", held > 0);

		block.destroy();
		Assert.assertEquals("initial values were not released", 0,
				settledBlocksSince(baseline, size -> size == bytes, 0, 2000));
		Reference.reachabilityFence(block);
		Reference.reachabilityFence(setup);
	}

	/**
	 * The filters of a weight-normalized convolution are a weight of its block: computed by the
	 * block's setup, here {@code g * v / ||v||} with a norm of 5 and a magnitude of 2, and released
	 * with the block, while the magnitude and direction it borrows are not. A destroyed block
	 * refuses to create them.
	 */
	@Test(timeout = 60000)
	public void weightNormalizedFiltersAreSetUpAndReleasedWithTheBlock() {
		PackedCollection g = pack(2.0).reshape(1, 1, 1);
		PackedCollection v = pack(3.0, 4.0).reshape(1, 1, 2);
		WeightedBlock block = new WeightedBlock(shape(SIZE));
		PackedCollection filters = block.weight(v.getShape(), w -> weightNorm(g, v, w));
		Assert.assertArrayEquals(new double[2], filters.toArray(), 0.0);

		Destroyable.runOnce(Process.optimized(block.setup()).get());
		Assert.assertArrayEquals(new double[] { 1.2, 1.6 }, filters.toArray(), 1e-6);

		block.destroy();
		Assert.assertTrue("the filters were not released", filters.isDestroyed());
		Assert.assertThrows(IllegalStateException.class,
				() -> block.weight(v.getShape(), w -> weightNorm(g, v, w)));

		for (PackedCollection supplied : List.of(g, v)) {
			Assert.assertFalse(supplied.isDestroyed());
			supplied.destroy();
		}
	}

	/**
	 * A {@link Model} built over a {@link WeightedBlock} chain computes the weights that chain created
	 * during the model's setup and releases them with the model, as it does the layers added to
	 * it. A chain that already holds blocks is refused, since the model's shape starts from it.
	 */
	@Test(timeout = 60000)
	public void modelOverWeightedChainSetsUpAndReleasesItsWeights() {
		PackedCollection g = pack(2.0).reshape(1, 1, 1);
		PackedCollection v = pack(3.0, 4.0).reshape(1, 1, 2);
		WeightedBlock chain = new WeightedBlock(shape(SIZE));
		Model model = new Model(chain, null);
		PackedCollection filters = chain.weight(v.getShape(), w -> weightNorm(g, v, w));
		CellularLayer layer = layer();
		PackedCollection layerWeight = layer.getWeights().get(0);
		model.add(layer);
		Assert.assertEquals(List.of(layer), chain.getBlocks());

		Destroyable.runOnce(Process.optimized(model.setup()).get());
		Assert.assertArrayEquals(new double[] { 1.2, 1.6 }, filters.toArray(), 1e-6);

		model.destroy();
		Assert.assertTrue("the chain's weight was not released", filters.isDestroyed());
		Assert.assertTrue("the layer was not released", layerWeight.isDestroyed());

		SequentialBlock occupied = new SequentialBlock(shape(SIZE));
		occupied.add(layer());
		Assert.assertThrows(IllegalArgumentException.class, () -> new Model(occupied, null));
		occupied.destroy();

		for (PackedCollection supplied : List.of(g, v)) {
			Assert.assertFalse(supplied.isDestroyed());
			supplied.destroy();
		}
	}

	/**
	 * {@link Model#destroy()} releases the {@link Owned} fields a subclass declares, together with
	 * the model's layers, and a repeated destroy is harmless.
	 */
	@Test(timeout = 60000)
	public void modelReleasesOwnedFieldsOfSubclass() {
		CellularLayer layer = layer();
		PackedCollection weight = layer.getWeights().get(0);
		CachingModel model = new CachingModel();
		model.add(layer);
		PackedCollection cache = model.cache;

		Assert.assertFalse(cache.isDestroyed());

		model.destroy();
		Assert.assertTrue("an owned field of the model was not released", cache.isDestroyed());
		Assert.assertNull(model.cache);
		Assert.assertTrue("model layer weight was not released", weight.isDestroyed());

		model.destroy();
	}

	/**
	 * A {@link ForwardOnlyBlock} owns the block it wraps: destroying the block it was appended to
	 * releases the wrapped layer's weight, and a repeated destroy is harmless.
	 */
	@Test(timeout = 60000)
	public void forwardOnlyBlockReleasesWrappedBlock() {
		CellularLayer layer = layer();
		PackedCollection weight = layer.getWeights().get(0);
		SequentialBlock block = new SequentialBlock(shape(SIZE));
		ForwardOnlyBlock wrapper = block.add(new ForwardOnlyBlock(layer));
		Assert.assertFalse(weight.isDestroyed());

		block.destroy();
		Assert.assertTrue("the wrapped layer's weight was not released", weight.isDestroyed());

		wrapper.destroy();
	}

	/**
	 * A {@link ForwardOnlyBlock} runs the setup of the block it wraps, which nothing else would
	 * run, so state that is initialized by setup is initialized behind the adapter too.
	 */
	@Test(timeout = 60000)
	public void forwardOnlyBlockRunsWrappedSetup() {
		WeightedBlock wrapped = new WeightedBlock(shape(SIZE));
		PackedCollection weight = wrapped.weight(shape(SIZE), w -> a(cp(w), cp(w).add(2.5)));
		SequentialBlock block = new SequentialBlock(shape(SIZE));
		block.add(new ForwardOnlyBlock(wrapped));

		block.setup().get().run();
		for (double value : weight.toArray()) Assert.assertEquals(2.5, value, 0.0);

		block.destroy();
	}

	/**
	 * A branch runs the setup of the block it branches to exactly once, whether its output is left
	 * for something else to read or accumulated into the main path by a composed layer.
	 */
	@Test(timeout = 60000)
	public void branchRunsSetupOnce() {
		SequentialBlock block = new SequentialBlock(shape(SIZE));
		WeightedBlock branch = block.branch((Function<TraversalPolicy, WeightedBlock>) WeightedBlock::new);
		PackedCollection branched = branch.weight(shape(SIZE), w -> a(cp(w), cp(w).add(2.5)));

		WeightedBlock accumulated = new WeightedBlock(shape(SIZE));
		PackedCollection residual = accumulated.weight(shape(SIZE), w -> a(cp(w), cp(w).add(2.5)));
		accumulated.add(layer());
		block.accum(accumulated);

		block.setup().get().run();
		for (double value : branched.toArray()) Assert.assertEquals(2.5, value, 0.0);
		for (double value : residual.toArray()) Assert.assertEquals(2.5, value, 0.0);

		block.destroy();
	}

	/**
	 * A layer built over weights it was given borrows them, whichever factory builds it: they stay
	 * alive when it is destroyed, directly or as the body of a residual branch.
	 */
	@Test(timeout = 60000)
	public void suppliedWeightsOutliveTheLayer() {
		PackedCollection matrix = filled(SIZE, SIZE);
		PackedCollection scale = filled(SIZE);
		PackedCollection bias = filled(SIZE);
		PackedCollection filters = filled(2, 1, 3, 3);
		List<PackedCollection> supplied = List.of(matrix, scale, bias, filters);

		List<Block> layers = new ArrayList<>();
		layers.add(dense(matrix).apply(shape(SIZE)));
		layers.add(dense(matrix, bias).apply(shape(SIZE)));
		layers.add(norm(scale, bias).apply(shape(SIZE)));
		layers.add(rmsnorm(shape(SIZE), scale));
		layers.add(convolution2d(shape(1, 1, SIZE, SIZE), filters, null, 1, 0));
		layers.add(residual(norm(scale, bias).apply(shape(SIZE))));

		for (int i = 0; i < layers.size(); i++) {
			layers.get(i).destroy();
			for (PackedCollection weight : supplied) {
				Assert.assertFalse("layer " + i + " released a supplied weight", weight.isDestroyed());
			}
		}

		supplied.forEach(PackedCollection::destroy);
	}

	/** A layer whose factory allocated its weights releases each of them, bias included. */
	@Test(timeout = 60000)
	public void allocatedWeightsAreReleasedWithTheLayer() {
		List<CellularLayer> layers = List.of(
				dense(SIZE, SIZE, true, false).apply(shape(SIZE)),
				norm(1).apply(shape(SIZE)));

		for (CellularLayer layer : layers) {
			List<PackedCollection> weights = List.copyOf(layer.getWeights());
			Assert.assertEquals(2, weights.size());

			layer.destroy();
			for (PackedCollection weight : weights) {
				Assert.assertTrue("an allocated weight was not released", weight.isDestroyed());
			}
		}
	}

	/**
	 * A layer composed with an auxiliary branch owns the record of the branch's output it
	 * allocates, so destroying the layer and then the branch, which belongs to whoever placed it,
	 * leaves no allocation behind.
	 */
	@Test(timeout = 60000)
	public void composedLayerReleasesAuxiliaryRecord() {
		Set<NativeRef<?>> baseline = allocatedBlocks();

		CellularLayer branch = layer();
		CellularLayer composed = compose("aux product", shape(SIZE), branch,
				(in, other) -> multiply(in, other));

		Assert.assertFalse(blocksSince(baseline).isEmpty());

		composed.destroy();
		branch.destroy();
		Assert.assertEquals(Set.of(), blocksSince(baseline));
		Reference.reachabilityFence(List.of(composed, branch));
	}

	/**
	 * A weight-normalized convolution computes its filters during setup and owns them, so
	 * destroying it leaves no allocation behind and does not touch the parameters it was given.
	 */
	@Test(timeout = 60000)
	public void weightNormalizedConvolutionReleasesItsFilters() {
		PackedCollection g = filled(SIZE, 1, 1);
		PackedCollection v = filled(SIZE, SIZE, 3);
		PackedCollection bias = filled(SIZE);
		Set<NativeRef<?>> baseline = allocatedBlocks();

		List<Block> convolutions = List.of(
				wnConv1d(1, SIZE, SIZE, 8, 3, 1, 1, g, v, bias),
				wnConvTranspose1d(1, SIZE, SIZE, 8, 3, 1, 1, g, v, bias));
		Assert.assertFalse(blocksSince(baseline).isEmpty());

		convolutions.forEach(Block::destroy);
		Assert.assertEquals(Set.of(), blocksSince(baseline));
		Reference.reachabilityFence(convolutions);

		for (PackedCollection supplied : List.of(g, v, bias)) {
			Assert.assertFalse(supplied.isDestroyed());
			supplied.destroy();
		}
	}

	/**
	 * A learnable Snake activation borrows its per-channel parameters: destroying it, whether or not
	 * its setup has run, leaves no allocation behind and does not touch the parameters it was given.
	 */
	@Test(timeout = 60000)
	public void snakeReleasesItsAllocationsAndBorrowsItsParameters() {
		PackedCollection alpha = filled(SIZE);
		PackedCollection beta = filled(SIZE);
		TraversalPolicy inputShape = shape(1, SIZE, 8);
		snake(inputShape, alpha, beta).destroy();

		for (boolean initialize : new boolean[] { false, true }) {
			Set<NativeRef<?>> baseline = allocatedBlocks();
			CellularLayer layer = snake(inputShape, alpha, beta);
			Assert.assertFalse(blocksSince(baseline).isEmpty());

			if (initialize) Destroyable.runOnce(Process.optimized(layer.setup()).get());

			layer.destroy();
			Assert.assertEquals("initialize=" + initialize, 0, settledAllocatedSince(baseline, 0, 2000));
			Reference.reachabilityFence(layer);
		}

		for (PackedCollection supplied : List.of(alpha, beta)) {
			Assert.assertFalse(supplied.isDestroyed());
			supplied.destroy();
		}
	}

	/**
	 * A block that nobody destroys and the garbage collector reclaims while a settled reading waits
	 * is still part of that reading, so waiting cannot turn a leak into a release.
	 */
	@Test(timeout = 60000)
	public void settledReadingCountsCollectedBlocks() throws InterruptedException {
		Set<NativeRef<?>> baseline = allocatedBlocks();
		List<PackedCollection> leaked = new ArrayList<>();
		leaked.add(new PackedCollection(shape(1024)).fill(1.0));
		NativeRef<?> block = blocksSince(baseline).iterator().next();
		long size = allocatedSince(baseline);

		// Starts leaking only once the reading below has begun to wait
		Thread collector = new Thread(() -> {
			try {
				Thread.sleep(500);
				leaked.clear();

				while (block.getFreedBy() == null) {
					System.gc();
					Thread.sleep(50);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		collector.start();

		long settled = settledAllocatedSince(baseline, 0, 5000);
		collector.interrupt();
		collector.join();

		Assert.assertEquals("the block was not collected", ReleaseOrigin.COLLECTED, block.getFreedBy());
		Assert.assertEquals(size, settled);
	}

	/**
	 * A dense layer that allocated, and so owns, its one weight matrix.
	 *
	 * @return a layer from {@code [SIZE]} to {@code [SIZE]} without a bias
	 */
	private CellularLayer layer() {
		return dense(SIZE, SIZE, false, false).apply(shape(SIZE));
	}

	/**
	 * A collection for a caller to supply to a layer.
	 *
	 * @param dims the dimensions of the collection
	 * @return a collection of the given shape, with every value the same
	 */
	private PackedCollection filled(int... dims) {
		return new PackedCollection(shape(dims)).fill(0.5);
	}

	/** A model that owns a cache of its own, declared as an {@link Owned} field. */
	private static final class CachingModel extends Model {
		/** The cache this model created, released when it is destroyed. */
		@Owned
		PackedCollection cache = new PackedCollection(shape(8, SIZE));

		/** Creates the model for inputs of {@link #SIZE}. */
		CachingModel() {
			super(new TraversalPolicy(SIZE));
		}
	}
}
