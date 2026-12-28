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

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Factor;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.DefaultBlock;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.ref.Reference;
import java.util.List;
import java.util.Set;

/**
 * Destroying a {@link Model} and the {@link CompiledModel} compiled from it releases everything
 * the two allocated, measured as the device memory allocated before the model is built, while it
 * is in use and after it is destroyed.
 */
public class ModelReleaseTest extends TestSuiteBase implements AllocationTestFeatures {
	/** The width of every layer, large enough that a leaked buffer is visible in the reading. */
	private static final int SIZE = 256;

	/**
	 * A model with residual branches built by {@link SequentialBlock#accum} and
	 * {@link SequentialBlock#product}: each branch body sits in a
	 * {@link org.almostrealism.model.BranchBlock}, and the layer combining it with the main path
	 * keeps a record of the branch output. Destroying the compiled model and the model releases
	 * the branch bodies with their weights, those records and the compiled model's output.
	 * A first model is built and destroyed before the baseline is taken, so that what the
	 * compiler keeps for every later build is part of it; the reading then covers only the
	 * blocks allocated after the baseline.
	 */
	@Test(timeout = 5 * 60000)
	public void destroyReleasesBranchesAndCompiledOutput() {
		forward(allocatedBlocks());
		Set<NativeRef<?>> baseline = allocatedBlocks();
		log("before=" + allocatedMemory());

		List<Destroyable> released = forward(baseline);

		long destroyed = settledAllocatedSince(baseline, 0, 5000);
		log("destroyed=" + destroyed);
		Assert.assertEquals("destroying the model left memory allocated: " +
				describeAllocatedMemory(5), 0, destroyed);
		Reference.reachabilityFence(released);
	}

	/**
	 * A model compiled to return the gradient with respect to its input also allocates the
	 * collection that gradient is delivered to. The compile leaves the cells of the source model
	 * with the receptors they had before it, and destroying the compiled model releases both that
	 * collection and the output. Destroying it again changes nothing.
	 */
	@Test(timeout = 5 * 60000)
	public void destroyReleasesInputGradientAndRestoresReceptors() {
		Model model = new Model(shape(SIZE));
		model.add(dense(weight()));

		Cell<PackedCollection> forward = model.lastBlock().getForward();
		Cell<PackedCollection> backward = model.firstBlock().getBackward();
		Receptor<PackedCollection> forwardReceptor = forward.getReceptor();
		Receptor<PackedCollection> backwardReceptor = backward.getReceptor();

		CompiledModel compiled = model.compile(true, true);
		try (PackedCollection input = sin(integers(0, SIZE)).evaluate();
			 PackedCollection ones = new PackedCollection(shape(SIZE)).fill(1.0)) {
			PackedCollection output = compiled.forward(input);
			PackedCollection gradient = compiled.backward(ones);
			Assert.assertEquals(SIZE, gradient.getShape().getTotalSize());
			Assert.assertSame(forwardReceptor, forward.getReceptor());
			Assert.assertSame(backwardReceptor, backward.getReceptor());

			for (int i = 0; i < 2; i++) {
				compiled.destroy();
				Assert.assertTrue("the output was not released", output.isDestroyed());
				Assert.assertTrue("the input gradient was not released", gradient.isDestroyed());
				Assert.assertSame(forwardReceptor, forward.getReceptor());
				Assert.assertSame(backwardReceptor, backward.getReceptor());
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * Every compile of a model owns the output it allocates: a forward pass of a later compile
	 * leaves the output of an earlier one unchanged, the source model keeps its own receptor, and
	 * destroying each compiled model releases its own output and not that of the other.
	 */
	@Test(timeout = 5 * 60000)
	public void everyCompileOwnsItsOutput() {
		Model model = new Model(shape(SIZE));
		model.add(dense(weight()));
		Cell<PackedCollection> forward = model.lastBlock().getForward();
		Receptor<PackedCollection> original = forward.getReceptor();

		CompiledModel earlier = model.compile(true);
		CompiledModel later = model.compile(true);
		Assert.assertSame(original, forward.getReceptor());

		try (PackedCollection input = sin(integers(0, SIZE)).evaluate();
			 PackedCollection zeros = new PackedCollection(shape(SIZE))) {
			zeros.clear();
			PackedCollection earlierOutput = earlier.forward(zeros);
			PackedCollection laterOutput = later.forward(input);
			Assert.assertNotEquals(0.0, laterOutput.toDouble(0), 0.0);
			Assert.assertArrayEquals("a later compile wrote the earlier output",
					new double[SIZE], earlierOutput.toArray(), 0.0);

			double[] expected = laterOutput.toArray();
			earlier.destroy();
			Assert.assertTrue("the earlier output was not released", earlierOutput.isDestroyed());
			Assert.assertFalse("the later output was released", laterOutput.isDestroyed());
			Assert.assertArrayEquals(expected, laterOutput.toArray(), 0.0);

			later.destroy();
			Assert.assertTrue("the later output was not released", laterOutput.isDestroyed());
		} finally {
			model.destroy();
		}
	}

	/**
	 * The input gradient is owned in the same way: a backward pass of a later compile leaves the
	 * gradient of an earlier one unchanged, and destroying each releases its own.
	 */
	@Test(timeout = 5 * 60000)
	public void everyCompileOwnsItsInputGradient() {
		Model model = new Model(shape(SIZE));
		model.add(dense(weight()));

		Cell<PackedCollection> backward = model.firstBlock().getBackward();
		Receptor<PackedCollection> original = backward.getReceptor();

		CompiledModel earlier = model.compile(true, true);
		CompiledModel later = model.compile(true, true);
		Assert.assertSame(original, backward.getReceptor());

		try (PackedCollection input = sin(integers(0, SIZE)).evaluate();
			 PackedCollection ones = new PackedCollection(shape(SIZE)).fill(1.0);
			 PackedCollection zeros = new PackedCollection(shape(SIZE))) {
			zeros.clear();
			earlier.forward(input);
			PackedCollection earlierGradient = earlier.backward(zeros);
			Assert.assertEquals(0.0, earlierGradient.toDouble(0), 0.0);

			later.forward(input);
			PackedCollection laterGradient = later.backward(ones);
			Assert.assertNotEquals(0.0, laterGradient.toDouble(0), 0.0);
			Assert.assertArrayEquals("a later compile wrote the earlier gradient",
					new double[SIZE], earlierGradient.toArray(), 0.0);

			double[] expected = laterGradient.toArray();
			earlier.destroy();
			Assert.assertTrue("the earlier gradient was not released", earlierGradient.isDestroyed());
			Assert.assertFalse("the later gradient was released", laterGradient.isDestroyed());
			Assert.assertArrayEquals(expected, laterGradient.toArray(), 0.0);

			later.destroy();
			Assert.assertTrue("the later gradient was not released", laterGradient.isDestroyed());
			Assert.assertSame(original, backward.getReceptor());
		} finally {
			model.destroy();
		}
	}

	/**
	 * A compile that cannot deliver the input gradient, because the first block has no backward
	 * cell, fails without leaving a receptor on the last block, whose cell would otherwise write
	 * into the output of the failed compile whenever the model is compiled again.
	 */
	@Test(timeout = 5 * 60000)
	public void failedGradientCompileRestoresReceptor() {
		Model model = new Model(shape(SIZE));
		model.add(new DefaultBlock(shape(SIZE), shape(SIZE),
				Cell.of((Factor<PackedCollection>) in -> in), null));
		model.add(dense(weight()));
		Cell<PackedCollection> forward = model.lastBlock().getForward();
		Receptor<PackedCollection> original = forward.getReceptor();

		Assert.assertThrows(NullPointerException.class, () -> model.compile(true, true));
		Assert.assertSame(original, forward.getReceptor());

		try (CompiledModel compiled = model.compile(false);
			 PackedCollection input = sin(integers(0, SIZE)).evaluate()) {
			Assert.assertNotEquals(0.0, compiled.forward(input).toDouble(0), 0.0);
			Assert.assertSame(original, forward.getReceptor());
		} finally {
			model.destroy();
		}
	}

	/**
	 * Every use of a destroyed {@link SequentialBlock} fails rather than being taken for the use
	 * of an empty one: reading, setting or pushing through the receptor of its forward and
	 * backward cells, asking for its children or its output shape, setting it up, and configuring
	 * its children.
	 */
	@Test(timeout = 60000)
	public void destroyedBlockRejectsUse() {
		SequentialBlock block = new SequentialBlock(shape(SIZE));
		block.add(dense(weight()));
		Cell<PackedCollection> forward = block.getForward();
		Cell<PackedCollection> backward = block.getBackward();
		block.destroy();

		Assert.assertThrows(IllegalStateException.class, forward::getReceptor);
		Assert.assertThrows(IllegalStateException.class, backward::getReceptor);
		Assert.assertThrows(IllegalStateException.class, block::firstBlock);
		Assert.assertThrows(IllegalStateException.class, block::lastBlock);
		Assert.assertThrows(IllegalStateException.class, block::getBlocks);
		Assert.assertThrows(IllegalStateException.class, block::getOutputShape);
		Assert.assertThrows(IllegalStateException.class, block::setup);
		Assert.assertThrows(IllegalStateException.class, () -> block.setInputTracking(true));
		Assert.assertThrows(IllegalStateException.class, () -> block.setParameterUpdate(null));
		Assert.assertThrows(IllegalStateException.class, () -> block.setComputeRequirements(List.of()));
		Assert.assertThrows(IllegalStateException.class, () -> forward.setReceptor(in -> null));
		Assert.assertThrows(IllegalStateException.class, () -> forward.push(c(1.0)));
		Assert.assertThrows(IllegalStateException.class, () -> backward.push(c(1.0)));
	}

	/**
	 * An owner may destroy the source model before the model compiled from it. When the first and
	 * last blocks of the source are themselves {@link SequentialBlock}s, whose cells delegate to
	 * children that no longer exist, destroying the compiled model still succeeds and still
	 * releases the output and the input gradient, which nothing can write any longer.
	 */
	@Test(timeout = 5 * 60000)
	public void destroyAfterSourceModelReleasesOutputAndGradient() {
		Model model = new Model(shape(SIZE));
		model.sequential().add(dense(weight()));

		CompiledModel compiled = model.compile(true, true);
		try (PackedCollection input = sin(integers(0, SIZE)).evaluate();
			 PackedCollection ones = new PackedCollection(shape(SIZE)).fill(1.0)) {
			PackedCollection output = compiled.forward(input);
			PackedCollection gradient = compiled.backward(ones);

			model.destroy();
			compiled.destroy();
			Assert.assertTrue("the output was not released", output.isDestroyed());
			Assert.assertTrue("the input gradient was not released", gradient.isDestroyed());
		}
	}

	/**
	 * The gradients every layer stores during a backward pass, those of the layers combining a
	 * branch with the main path included, are released with the model: after a training step,
	 * destroying the compiled model and the model leaves no block at least as large as a layer's
	 * output. Smaller blocks are constants of the graph, which no layer allocates. A first model
	 * is trained and destroyed before the baseline is taken, for the reason given in
	 * {@link #destroyReleasesBranchesAndCompiledOutput()}.
	 */
	@Test(timeout = 5 * 60000)
	public void destroyReleasesStoredGradients() {
		run(allocatedBlocks(), true);
		Set<NativeRef<?>> baseline = allocatedBlocks();

		List<Destroyable> released = run(baseline, true);

		long layerBytes = SIZE * (long) Hardware.getLocalHardware().getPrecision().bytes();
		long left = settledBlocksSince(baseline, size -> size >= layerBytes, 0, 5000);
		log("left=" + left + " leftBytes=" + allocatedSince(baseline));
		Assert.assertEquals("destroying the trained model left buffers allocated: " +
				describeAllocatedMemory(5), 0, left);
		Reference.reachabilityFence(released);
	}

	/**
	 * Runs the model of {@link #run(Set, boolean)} for inference only.
	 *
	 * @param baseline the blocks allocated before the model is built
	 * @return the destroyed models
	 */
	private List<Destroyable> forward(Set<NativeRef<?>> baseline) {
		return run(baseline, false);
	}

	/**
	 * Builds a model whose layers allocate, and so own, their weights, with a residual sum and a
	 * gated product, runs it once and destroys it, checking that it held memory while in use. The
	 * layers skip their random initialization, so that the reading covers only what the model and
	 * its compilation hold.
	 *
	 * @param baseline the blocks allocated before the model is built
	 * @param train    whether to follow the forward pass with a backward pass that updates the weights
	 * @return the destroyed models, which the caller keeps reachable while it reads what is left
	 */
	private List<Destroyable> run(Set<NativeRef<?>> baseline, boolean train) {
		Model model = new Model(shape(SIZE));
		SequentialBlock main = model.sequential();
		main.add(dense(SIZE, SIZE, false, false));
		main.accum(dense(SIZE, SIZE, false, false).apply(shape(SIZE)));
		main.product(dense(SIZE, SIZE, false, false), dense(SIZE, SIZE, false, false));
		main.add(dense(SIZE, SIZE, false, false));

		if (train) model.setParameterUpdate(ParameterUpdate.scaled(0.01));

		CompiledModel compiled = model.compile(train);
		try (PackedCollection input = sin(integers(0, SIZE)).evaluate();
			 PackedCollection ones = new PackedCollection(shape(SIZE)).fill(1.0)) {
			double[] output = compiled.forward(input).toArray();
			Assert.assertEquals(SIZE, output.length);
			if (train) compiled.backward(ones);

			long inUse = allocatedSince(baseline);
			log("inUse=" + inUse);
			Assert.assertTrue("the model allocated nothing", inUse > 0);
		} finally {
			compiled.destroy();
			model.destroy();
		}

		return List.of(compiled, model);
	}

	/**
	 * A weight matrix for one layer, which the layer built over it borrows.
	 *
	 * @return a {@code [SIZE, SIZE]} matrix of small values
	 */
	private PackedCollection weight() {
		PackedCollection weight = new PackedCollection(shape(SIZE, SIZE));
		cos(integers(0, SIZE * SIZE)).multiply(0.01).into(weight.traverseEach()).evaluate();
		return weight;
	}
}
