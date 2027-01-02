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
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.DefaultBlock;
import org.almostrealism.model.ForwardOnlyBlock;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.GradientRecorder;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Compares the gradients of the weights of an embedding with finite differences, where the embedding
 * is an auxiliary input of the model whose output the main chain does not receive from a cell but
 * reads from the memory it was captured in, as a diffusion model reads its timestep embedding.
 *
 * <p>The embedding is {@code W2 silu(W1 t)}. The only route from the loss to {@code W1} and {@code W2}
 * is through the captured memory, so a layer that reads it without reporting a gradient for it leaves
 * its share out of both. Every weight has a different number of values, which identifies its gradient,
 * and every check runs the backward pass twice, so that nothing may be left over from the first.</p>
 */
public class CapturedInputGradientTest extends TestSuiteBase implements ModelTestFeatures {
	/** Width of the main chain and of the embedding. */
	private static final int SIZE = 3;

	/** Width of the embedding's input. */
	private static final int TIME = 2;

	/** Width of the embedding's hidden layer. */
	private static final int HIDDEN = 5;

	/** Step of the finite differences. */
	private static final double EPSILON = 1e-2;

	/** Largest difference from the finite differences, relative to the largest gradient value. */
	private static final double TOLERANCE = 2e-3;

	/** The magnitude the largest gradient value must exceed. */
	private static final double MINIMUM = 1e-2;

	/** The source of every value. */
	private final Random random = new Random(17);

	/** Records the gradient of every weight of the model. */
	private final GradientRecorder recorder = new GradientRecorder();

	/** The model, which begins with a dense layer so that a weight precedes every reader. */
	private final Model model = new Model(shape(SIZE), recorder);

	/** The weights to check, by name. */
	private final Map<String, PackedCollection> weights = new LinkedHashMap<>();

	/** One layer multiplies by the embedding. */
	@Test(timeout = 5 * 60000)
	public void singleReader() {
		CollectionProducer time = timeEmbedding();
		SequentialBlock main = main();
		main.add(scale(time));
		assertGradients();
	}

	/** Several layers read the embedding, one of them through a nonlinearity and one in another shape. */
	@Test(timeout = 5 * 60000)
	public void severalReaders() {
		CollectionProducer time = timeEmbedding();
		SequentialBlock main = main();
		main.add(scale(time));
		main.add(layer("shift", shape(SIZE), shape(SIZE),
				in -> c(in).add(time.reshape(1, SIZE).reshape(SIZE))));
		main.add(layer("gate", shape(SIZE), shape(SIZE), in -> c(in).multiply(sigmoid(time))));
		assertGradients();
	}

	/** The embedding is placed in front of the sequence, and a layer after it mixes the positions. */
	@Test(timeout = 5 * 60000)
	public void prependedToken() {
		CollectionProducer time = timeEmbedding();
		SequentialBlock main = main();
		main.reshape(1, SIZE);
		main.add(layer("prepend", shape(1, SIZE), shape(2, SIZE),
				in -> concat(0, time.reshape(1, SIZE), c(in))));
		main.reshape(2 * SIZE);
		main.add(dense(weight("mix", SIZE + 1, 2 * SIZE)));
		assertGradients();
	}

	/** The layer that reads the embedding also has a weight, whose gradient depends on the embedding. */
	@Test(timeout = 5 * 60000)
	public void readerWithWeight() {
		CollectionProducer time = timeEmbedding();
		PackedCollection factor = weight("factor", SIZE);
		SequentialBlock main = main();
		main.add(layer("weighted", shape(SIZE), shape(SIZE),
				in -> c(in).multiply(cp(factor)).multiply(time), List.of(factor)));
		assertGradients();
	}

	/** Two layers of a residual path read the embedding. */
	@Test(timeout = 5 * 60000)
	public void readersOnBranches() {
		CollectionProducer time = timeEmbedding();
		SequentialBlock main = main();
		SequentialBlock path = new SequentialBlock(shape(SIZE));
		path.add(scale(time));
		path.add(scale(time));
		main.add(residual(path));
		main.add(scale(time));
		assertGradients();
	}

	/**
	 * A composed layer reads the embedding besides its two operands. Its backward pass forms a gradient
	 * for each operand, and the embedding's share must still be counted once.
	 */
	@Test(timeout = 5 * 60000)
	public void composedReader() {
		CollectionProducer time = timeEmbedding();
		SequentialBlock main = main();
		Block other = main.branch();
		main.add(scale(time));
		main.add(compose("composed", other,
				(a, b) -> multiply(multiply(a, b), time)));
		assertGradients();
	}

	/** A layer reads the sum of two embeddings, each captured from an input of its own. */
	@Test(timeout = 5 * 60000)
	public void combinedEmbeddings() {
		CollectionProducer time = timeEmbedding();
		SequentialBlock global = new SequentialBlock(shape(TIME));
		global.add(dense(weight("global", SIZE, TIME)));
		CollectionProducer condition = model.captureInput(global);
		SequentialBlock main = main();
		main.add(layer("condition", shape(SIZE), shape(SIZE),
				in -> c(in).multiply(add(condition, time))));
		main.add(scale(time));
		assertGradients();
	}

	/** A layer selects a part of the embedding within its own computation. */
	@Test(timeout = 5 * 60000)
	public void partOfEmbedding() {
		CollectionProducer time = timeEmbedding();
		SequentialBlock main = main();
		main.add(layer("part", shape(SIZE), shape(SIZE),
				in -> c(in).multiply(time.reshape(SIZE).subset(shape(1), 1).repeat(SIZE).reshape(SIZE))));
		assertGradients();
	}

	/**
	 * Layers select parts of the embedding: one element, two ranges that overlap in a single
	 * computation, and the whole. Each contributes to the part it reads.
	 */
	@Test(timeout = 5 * 60000)
	public void overlappingPartsOfEmbedding() {
		CollectionProducer time = timeEmbedding();
		SequentialBlock main = main();
		main.add(layer("element", shape(SIZE), shape(SIZE),
				in -> c(in).multiply(time.subset(shape(1), 1).repeat(SIZE).reshape(SIZE))));
		main.add(layer("ranges", shape(SIZE), shape(SIZE),
				in -> c(in).add(multiply(time.subset(shape(2), 0), time.subset(shape(2), 1))
						.sum().repeat(SIZE).reshape(SIZE))));
		main.add(scale(time));
		assertGradients();
	}

	/**
	 * Layers read the whole embedding through a view of its memory in another shape, one of them
	 * together with the embedding itself. Such a view is the same variable to a delta.
	 */
	@Test(timeout = 5 * 60000)
	public void reshapedViewOfEmbedding() {
		CollectionProducer time = timeEmbedding();
		PackedCollection view = memoryOf(time).reshape(shape(SIZE, 1));
		SequentialBlock main = main();
		main.add(layer("view", shape(SIZE), shape(SIZE), in -> c(in).multiply(cp(view).reshape(SIZE))));
		main.add(layer("both", shape(SIZE), shape(SIZE),
				in -> c(in).multiply(cp(view).reshape(SIZE)).add(time.reshape(SIZE))));
		assertGradients();
	}

	/**
	 * A layer that reads part of the captured memory through a view of its own is refused for training,
	 * because a delta with respect to the embedding does not include that view.
	 */
	@Test(timeout = 60000)
	public void partialViewIsRefused() {
		PackedCollection element = memoryOf(timeEmbedding()).range(shape(1), 1);
		main().add(layer("element", shape(SIZE), shape(SIZE),
				in -> c(in).multiply(cp(element).repeat(SIZE).reshape(SIZE))));
		Assert.assertThrows(UnsupportedOperationException.class, () -> model.compile(true));
	}

	/**
	 * A layer whose computation does not expose the memory it reads might read the embedding, so the
	 * model is refused for training instead of leaving the layer's share of the gradient out.
	 */
	@Test(timeout = 60000)
	public void hiddenReadIsRefused() {
		PackedCollection time = memoryOf(timeEmbedding());
		main().add(layer("hidden", shape(SIZE), shape(SIZE),
				in -> c(in).multiply(func(shape(SIZE), args -> time.range(shape(SIZE))))));
		Assert.assertThrows(UnsupportedOperationException.class, () -> model.compile(true));
	}

	/** A layer that reads the embedding through a view repeating part of it is refused for training. */
	@Test(timeout = 60000)
	public void repeatedViewIsRefused() {
		PackedCollection time = memoryOf(timeEmbedding());
		PackedCollection repeated = new PackedCollection(shape(SIZE), 0,
				time.range(shape(1), 0), 0, new RepeatTraversalOrdering(1));
		main().add(layer("repeated", shape(SIZE), shape(SIZE), in -> c(in).multiply(cp(repeated))));
		Assert.assertThrows(UnsupportedOperationException.class, () -> model.compile(true));
	}

	/**
	 * A captured block with no backward cell cannot receive the gradients of the layers that read its
	 * output, so the model is refused for training instead of discarding them. It still runs forward.
	 */
	@Test(timeout = 5 * 60000)
	public void capturedBlockWithoutBackwardCellIsRefused() {
		CollectionProducer value = model.captureInput(new DefaultBlock(shape(SIZE), shape(SIZE),
				Cell.of((in, next) -> next.push(in)), null));
		model.add(scale(value));

		UnsupportedOperationException refused =
				Assert.assertThrows(UnsupportedOperationException.class, () -> model.compile(true));
		Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("no backward cell"));

		try (CompiledModel inference = model.compile(false)) {
			Assert.assertArrayEquals(new double[] { 2.0, -3.0, 8.0 },
					inference.forward(pack(1.0, 3.0, 2.0), pack(2.0, -1.0, 4.0)).toArray(), 1e-6);
		}
	}

	/**
	 * A chain has a backward cell even when its last block has none, and then discards every gradient
	 * pushed into it, so capturing one is refused for training just as capturing that block itself is.
	 */
	@Test(timeout = 5 * 60000)
	public void capturedChainThatDiscardsGradientsIsRefused() {
		SequentialBlock chain = new SequentialBlock(shape(SIZE));
		chain.add(dense(weight("discarded", SIZE, SIZE)));
		chain.add(forwardOnlyChain());
		Assert.assertNotNull(chain.getBackward());

		model.add(scale(model.captureInput(chain)));
		UnsupportedOperationException refused =
				Assert.assertThrows(UnsupportedOperationException.class, () -> model.compile(true));
		Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("no backward cell"));
	}

	/**
	 * A {@link ForwardOnlyBlock} has a backward cell that discards every gradient pushed into it, so
	 * capturing one is refused for training, whether it is captured itself or ends a chain. Its
	 * forward pass still runs for inference.
	 */
	@Test(timeout = 5 * 60000)
	public void capturedForwardOnlyBlockIsRefused() {
		ForwardOnlyBlock frozen = new ForwardOnlyBlock(dense(weight("frozen", SIZE, SIZE)).apply(shape(SIZE)));
		Assert.assertNotNull(frozen.getBackward());
		Assert.assertFalse(frozen.isGradientPropagated());

		SequentialBlock chain = new SequentialBlock(shape(SIZE));
		chain.add(new ForwardOnlyBlock(dense(weight("also frozen", SIZE, SIZE)).apply(shape(SIZE))));
		Assert.assertFalse(chain.isGradientPropagated());

		model.add(scale(model.captureInput(frozen)));
		UnsupportedOperationException refused =
				Assert.assertThrows(UnsupportedOperationException.class, () -> model.compile(true));
		Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("no backward cell"));

		try (CompiledModel inference = model.compile(false)) {
			Assert.assertEquals(SIZE, inference.forward(pack(1.0, 3.0, 2.0), pack(2.0, -1.0, 4.0))
					.getMemLength());
		}
	}

	/**
	 * A composed layer whose auxiliary branch ends in a block with no backward cell would lose the
	 * gradient of the branch's output while the layer still trained, so the model is refused for
	 * training instead. It still runs forward.
	 */
	@Test(timeout = 5 * 60000)
	public void composedLayerWithForwardOnlyBranchIsRefused() {
		SequentialBlock main = main();
		SequentialBlock other = main.branch();
		other.add(new DefaultBlock(shape(SIZE), shape(SIZE), Cell.of((in, next) -> next.push(in)), null));
		Assert.assertFalse(other.isGradientPropagated());
		main.add(compose("composed", other, (a, b) -> multiply(a, b)));

		UnsupportedOperationException refused =
				Assert.assertThrows(UnsupportedOperationException.class, () -> model.compile(true));
		Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("no backward cell"));

		try (CompiledModel inference = model.compile(false)) {
			Assert.assertEquals(SIZE, inference.forward(pack(1.0, 3.0, 2.0)).getMemLength());
		}
	}

	/**
	 * A composite propagates a gradient when the child the gradient enters does: the last of a chain, or
	 * any of a parallel block. An empty chain passes the gradient on.
	 */
	@Test(timeout = 60000)
	public void compositeReportsWhetherItPropagates() {
		SequentialBlock trainable = forwardOnlyChain();
		trainable.add(dense(weight("trained", SIZE, SIZE)));

		Assert.assertFalse(forwardOnlyChain().isGradientPropagated());
		Assert.assertTrue(trainable.isGradientPropagated());
		Assert.assertTrue(new SequentialBlock(shape(SIZE)).isGradientPropagated());
		Assert.assertFalse(accumBlocks(shape(SIZE),
				List.of(forwardOnlyChain(), forwardOnlyChain())).isGradientPropagated());
		Assert.assertTrue(accumBlocks(shape(SIZE),
				List.of(forwardOnlyChain(), trainable)).isGradientPropagated());
	}

	/** {@return a chain of one block that has no backward cell} */
	private SequentialBlock forwardOnlyChain() {
		SequentialBlock chain = new SequentialBlock(shape(SIZE));
		chain.add(new DefaultBlock(shape(SIZE), shape(SIZE), Cell.of((in, next) -> next.push(in)), null));
		return chain;
	}

	/**
	 * A gradient pushed into {@link Model#backward()}, without compiling the model, reaches the weights
	 * of the embedding as well as those of the main chain.
	 */
	@Test(timeout = 5 * 60000)
	public void backwardCellReachesCapturedInput() {
		CollectionProducer time = timeEmbedding();
		main().add(scale(time));
		model.backward().push(cp(pack(1.0, -0.5, 2.0)));
		weights.forEach((name, weight) -> Assert.assertNotNull(name + " must receive a gradient",
				recorder.gradientOfSize(weight.getMemLength())));
	}

	/** The captured memory belongs to the model and is released with it, however often it is destroyed. */
	@Test(timeout = 60000)
	public void destroyedModelReleasesCapturedMemory() {
		CollectionProducer time = timeEmbedding();
		PackedCollection memory = memoryOf(time);
		main().add(scale(time));
		Assert.assertFalse("the captured memory must be allocated", memory.isDestroyed());

		model.destroy();
		Assert.assertTrue("the captured memory must be released", memory.isDestroyed());
		model.destroy();
	}

	/**
	 * Adds the embedding to the model and captures its output.
	 *
	 * @return a producer of the embedding
	 */
	private CollectionProducer timeEmbedding() {
		SequentialBlock embedding = new SequentialBlock(shape(TIME));
		embedding.add(dense(weight("time in", HIDDEN, TIME)));
		embedding.add(silu());
		embedding.add(dense(weight("time out", SIZE, HIDDEN)));
		return model.captureInput(embedding);
	}

	/** {@return the memory a captured value is held in, as the producer of the value provides it} */
	private PackedCollection memoryOf(CollectionProducer captured) {
		return captured.get().evaluate();
	}

	/** {@return the main chain of the model, after a dense layer} */
	private SequentialBlock main() {
		SequentialBlock main = model.sequential();
		main.add(dense(weight("main", SIZE, SIZE)));
		return main;
	}

	/**
	 * Creates a weight whose gradient is checked.
	 *
	 * @param name names the weight in messages
	 * @param dims the dimensions of the weight, whose product no other weight of the model has
	 * @return the weight
	 */
	private PackedCollection weight(String name, int... dims) {
		PackedCollection weight = randn(shape(dims), 0.0, 1.0, random).evaluate();
		weights.put(name, weight);
		return weight;
	}

	/**
	 * Creates a layer that multiplies its input by a captured value.
	 *
	 * @param captured the value, with {@link #SIZE} elements
	 * @return the layer
	 */
	private Block scale(CollectionProducer captured) {
		return layer("scale", shape(SIZE), shape(SIZE), in -> c(in).multiply(captured.reshape(SIZE)));
	}

	/** Asserts that the gradients of the main input and of every weight match finite differences. */
	private void assertGradients() {
		assertModelGradients("captured", model, recorder, weights, random, EPSILON, TOLERANCE, MINIMUM);
	}
}
