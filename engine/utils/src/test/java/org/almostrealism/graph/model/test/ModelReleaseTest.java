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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.model.CompiledModel;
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
	 * collection that gradient is delivered to. Destroying the compiled model releases both that
	 * collection and the output, and restores the receptors the cells of the source model had
	 * before the compile. Destroying it again changes nothing.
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
			Assert.assertNotSame(forwardReceptor, forward.getReceptor());
			Assert.assertNotSame(backwardReceptor, backward.getReceptor());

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
	 * A later compile of the same model chains its output receptor after the one an earlier
	 * compile installed, so the later compiled model still writes the earlier output. Destroying
	 * the earlier compiled model therefore leaves its output alive and the chained receptor in
	 * place, and destroying the later one releases the later output.
	 */
	@Test(timeout = 5 * 60000)
	public void destroyLeavesOutputALaterCompileStillWrites() {
		Model model = new Model(shape(SIZE));
		model.add(dense(weight()));

		CompiledModel earlier = model.compile(false);
		CompiledModel later = model.compile(false);
		Cell<PackedCollection> forward = model.lastBlock().getForward();
		Receptor<PackedCollection> chained = forward.getReceptor();

		earlier.destroy();
		Assert.assertFalse("an output that is still written was released", earlier.getOutput().isDestroyed());
		Assert.assertSame(chained, forward.getReceptor());

		later.destroy();
		Assert.assertTrue("the later output was not released", later.getOutput().isDestroyed());
		Assert.assertNotSame(chained, forward.getReceptor());

		earlier.getOutput().destroy();
		model.destroy();
	}

	/**
	 * The receptor of a later compile's input gradient is chained in the same way, so a backward
	 * pass of the later model writes both gradients, the earlier one is left alive by destroying
	 * the earlier model, and destroying the later one restores the receptor it replaced.
	 */
	@Test(timeout = 5 * 60000)
	public void destroyLeavesGradientALaterCompileStillWrites() {
		Model model = new Model(shape(SIZE));
		model.add(dense(weight()));

		CompiledModel earlier = model.compile(true, true);
		Cell<PackedCollection> backward = model.firstBlock().getBackward();
		Receptor<PackedCollection> replaced = backward.getReceptor();
		CompiledModel later = model.compile(true, true);
		Receptor<PackedCollection> chained = backward.getReceptor();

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
			Assert.assertArrayEquals(laterGradient.toArray(), earlierGradient.toArray(), 0.0);

			earlier.destroy();
			Assert.assertFalse("a gradient that is still written was released", earlierGradient.isDestroyed());
			Assert.assertSame(chained, backward.getReceptor());

			later.destroy();
			Assert.assertTrue("the later gradient was not released", laterGradient.isDestroyed());
			Assert.assertSame(replaced, backward.getReceptor());

			earlierGradient.destroy();
			earlier.getOutput().destroy();
		} finally {
			model.destroy();
		}
	}

	/**
	 * The cells of a destroyed {@link SequentialBlock} report no receptor, and any other use of
	 * the block fails rather than being taken for the use of an empty one.
	 */
	@Test(timeout = 60000)
	public void destroyedBlockRejectsUse() {
		SequentialBlock block = new SequentialBlock(shape(SIZE));
		block.add(dense(weight()));
		Cell<PackedCollection> forward = block.getForward();
		block.destroy();

		Assert.assertNull(forward.getReceptor());
		Assert.assertThrows(NullPointerException.class, block::firstBlock);
		Assert.assertThrows(NullPointerException.class, block::lastBlock);
		Assert.assertThrows(NullPointerException.class, () -> forward.setReceptor(in -> null));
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
	 * Builds a model whose layers allocate, and so own, their weights, with a residual sum and a
	 * gated product, runs it once for inference and destroys it, checking that it held memory while
	 * in use. The layers skip their random initialization, so that the reading covers only what the
	 * model and its compilation hold.
	 *
	 * @param baseline the blocks allocated before the model is built
	 * @return the destroyed models, which the caller keeps reachable while it reads what is left
	 */
	private List<Destroyable> forward(Set<NativeRef<?>> baseline) {
		Model model = new Model(shape(SIZE));
		SequentialBlock main = model.sequential();
		main.add(dense(SIZE, SIZE, false, false));
		main.accum(dense(SIZE, SIZE, false, false).apply(shape(SIZE)));
		main.product(dense(SIZE, SIZE, false, false), dense(SIZE, SIZE, false, false));
		main.add(dense(SIZE, SIZE, false, false));

		CompiledModel compiled = model.compile(false);
		try (PackedCollection input = sin(integers(0, SIZE)).evaluate()) {
			double[] output = compiled.forward(input).toArray();
			Assert.assertEquals(SIZE, output.length);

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
