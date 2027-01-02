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

package org.almostrealism.layers.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.layers.BackPropagation;
import org.almostrealism.layers.BackPropagationCell;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.DefaultGradientPropagation;
import org.almostrealism.layers.LayerRoutingFeatures;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * The buffers {@link DefaultGradientPropagation} allocates for a backward pass (the gradient with
 * respect to the input, and each weight gradient it must store before the weights are updated)
 * are owned by the propagation and released when it is destroyed, which destroying the layer
 * that holds it does; everything else the pass reads stays usable. Measured without garbage
 * collection, since an unowned buffer is otherwise released only by the collector.
 */
public class GradientBufferReleaseTest extends TestSuiteBase implements LayerRoutingFeatures, AllocationTestFeatures {
	/** The learning rate of the plain gradient-descent update. */
	private static final double LEARNING_RATE = 0.1;

	/** How long a reading may take to settle after a release, in milliseconds. */
	private static final long SETTLE_MILLIS = 2000;

	/** How many models are built, trained for one step and destroyed in turn. */
	private static final int CYCLES = 4;

	/**
	 * A product of two weights stores the second weight's gradient before either is updated, and
	 * a propagation with an upstream receptor writes the input gradient into a buffer: destroying
	 * the propagation after a backward pass releases exactly those two buffers, and leaves the
	 * weights, the input and the upstream gradient intact.
	 */
	@Test(timeout = 60000)
	public void destroyReleasesBackwardBuffers() {
		PackedCollection first = pack(1.0, 2.0, 3.0, 4.0);
		PackedCollection second = pack(-1.0, 0.5, 2.0, 1.5);
		PackedCollection input = pack(0.5, -1.0, 1.5, 2.0);
		PackedCollection upstream = pack(1.0, 1.0, -1.0, 0.5);
		Producer<PackedCollection> w1 = p(first);
		Producer<PackedCollection> w2 = p(second);

		DefaultGradientPropagation propagation = DefaultGradientPropagation.create("product",
				in -> c(in).multiply(w1).multiply(w2), w1, w2);
		propagation.setParameterUpdate(ParameterUpdate.scaled(LEARNING_RATE));
		Assert.assertTrue(propagation.readsEarlierWeight(p(upstream), p(input), 1));

		Receptor<PackedCollection> next = gradient -> new OperationList();
		Set<NativeRef<?>> baseline = allocatedBlocks();
		propagation.propagate(p(upstream), p(input), next).get().run();

		long buffers = 2L * input.getMemLength() * input.getMem().getProvider().getNumberSize();
		long held = allocatedSince(baseline);
		Assert.assertTrue("the backward pass must hold its two buffers", held >= buffers);

		propagation.destroy();
		long released = held - settledAllocatedSince(baseline, held - buffers, SETTLE_MILLIS);
		Assert.assertEquals("destroying the propagation must release its buffers: " +
				describeAllocatedMemory(5), buffers, released);

		for (PackedCollection shared : List.of(first, second, input, upstream)) {
			Assert.assertNotNull("memory the propagation does not own must not be released", shared.getMem());
		}

		Assert.assertEquals(1.0, upstream.toDouble(0), 0.0);
		Assert.assertEquals(0.5, input.toDouble(0), 0.0);
		propagation.destroy();
	}

	/**
	 * Destroying a {@link BackPropagationCell} destroys the propagation it was constructed with,
	 * which is what releases the buffers of a layer's backward pass, and leaves the propagation
	 * usable until then: a push before the cell is destroyed reaches the propagation and does not
	 * destroy it. Destroying the cell again does not destroy the propagation a second time.
	 */
	@Test(timeout = 30000)
	public void cellDestroysItsPropagation() {
		AtomicInteger propagations = new AtomicInteger();
		AtomicInteger destroys = new AtomicInteger();
		BackPropagation propagation = new BackPropagation() {
			@Override
			public Supplier<Runnable> propagate(Producer<PackedCollection> gradient,
												Producer<PackedCollection> input,
												Receptor<PackedCollection> next) {
				propagations.incrementAndGet();
				return new OperationList();
			}

			@Override
			public void destroy() {
				destroys.incrementAndGet();
			}
		};

		BackPropagationCell cell = new BackPropagationCell("cell", propagation);
		cell.setForwardInput(pack(1.0, 2.0));
		cell.push(p(pack(0.5, -0.5)));
		Assert.assertEquals(1, propagations.get());
		Assert.assertEquals("a push must not destroy the propagation", 0, destroys.get());

		cell.destroy();
		Assert.assertEquals("destroying the cell must destroy its propagation", 1, destroys.get());

		cell.destroy();
		Assert.assertEquals("a second destroy must not reach the propagation", 1, destroys.get());
	}

	/**
	 * Destroying a {@link BackPropagationCell} built around a {@link DefaultGradientPropagation}
	 * releases the buffer the propagation allocated for the gradient with respect to the input, exactly
	 * as destroying the propagation itself does, and a second destroy releases nothing further.
	 */
	@Test(timeout = 60000)
	public void cellDestroyReleasesBackwardBuffers() {
		PackedCollection weight = pack(1.0, 2.0, 3.0, 4.0);
		PackedCollection input = pack(0.5, -1.0, 1.5, 2.0);
		PackedCollection upstream = pack(1.0, 1.0, -1.0, 0.5);
		Producer<PackedCollection> w = p(weight);

		DefaultGradientPropagation propagation = DefaultGradientPropagation.create("scale",
				in -> c(in).multiply(w), w);
		propagation.setParameterUpdate(ParameterUpdate.scaled(LEARNING_RATE));
		BackPropagationCell cell = new BackPropagationCell("scale", propagation);
		cell.setForwardInput(input);
		cell.setReceptor(gradient -> new OperationList());

		Set<NativeRef<?>> baseline = allocatedBlocks();
		cell.push(p(upstream)).get().run();

		long buffers = input.getMemLength() * input.getMem().getProvider().getNumberSize();
		long held = allocatedSince(baseline);
		Assert.assertTrue("the backward pass must hold its input gradient buffer", held >= buffers);

		cell.destroy();
		long remaining = settledAllocatedSince(baseline, held - buffers, SETTLE_MILLIS);
		Assert.assertEquals("destroying the cell must release its propagation's buffer: " +
				describeAllocatedMemory(5), buffers, held - remaining);

		cell.destroy();
		Assert.assertEquals("a second destroy must release nothing further", remaining,
				settledAllocatedSince(baseline, remaining, SETTLE_MILLIS));
		Assert.assertNotNull("the weight is not owned by the cell", weight.getMem());
		Assert.assertEquals(0.5, input.toDouble(0), 0.0);
	}

	/**
	 * Building a model, compiling it for training, running a forward and a backward pass, and
	 * destroying the compiled model and then the model, several times over, leaves no memory
	 * allocated: the gradient buffers of every compile are released with the model, and the output
	 * and the gradient with respect to the input with the compiled model that allocated them. The
	 * test releases only the collections it created, including the weights, which the layers
	 * borrow. Every model and compiled model stays reachable, so the collector cannot be what
	 * releases their memory.
	 */
	@Test(timeout = 120000)
	public void repeatedTrainingCompilesDoNotAccumulate() {
		List<Object> destroyed = new ArrayList<>();
		Set<NativeRef<?>> baseline = allocatedBlocks();

		for (int i = 0; i < CYCLES; i++) {
			Model model = new Model(shape(4), LEARNING_RATE);
			PackedCollection firstWeights =
					pack(0.12, -0.31, 0.25, 0.08, -0.17, 0.22, -0.05, 0.41, 0.33, -0.26, 0.14, -0.09);
			PackedCollection firstBiases = pack(0.05, -0.1, 0.02);
			PackedCollection secondWeights = pack(0.2, -0.1, 0.3, 0.4, 0.1, -0.2);
			PackedCollection secondBiases = pack(0.01, -0.02);
			model.add(dense(firstWeights.reshape(shape(3, 4)), firstBiases));
			model.add(dense(secondWeights.reshape(shape(2, 3)), secondBiases));

			PackedCollection input = pack(1.0, -1.0, 0.5, 0.25);
			PackedCollection gradient = pack(0.3, -0.7);
			CompiledModel compiled = model.compile(true, true);
			destroyed.addAll(List.of(model, compiled));
			PackedCollection output = compiled.forward(input);
			PackedCollection inputGradient = compiled.backward(gradient);
			Assert.assertEquals(2, output.getMemLength());
			Assert.assertEquals(4, inputGradient.getMemLength());

			compiled.destroy();
			model.destroy();
			List.of(firstWeights, firstBiases, secondWeights, secondBiases, input, gradient)
					.forEach(PackedCollection::destroy);

			long held = settledAllocatedSince(baseline, 0, SETTLE_MILLIS);
			log("cycle=" + i + " held=" + held);
			Assert.assertEquals("training compile " + i + " left memory allocated: " +
					describeAllocatedMemory(5), 0, held);
		}

		Reference.reachabilityFence(destroyed);
	}

	/**
	 * The backward cell of a layer built by {@link #compose} pushes the gradient through two
	 * {@link BackPropagationCell}s, one for the main operand and one for the auxiliary operand, and
	 * each allocates a buffer for the gradient it passes on to its receptor. Destroying the composed
	 * backward cell destroys both cells and so releases exactly those two buffers, and destroying it
	 * again releases nothing further. The auxiliary layer the gradient is passed to is not owned by
	 * the composed layer and keeps its weight.
	 */
	@Test(timeout = 60000)
	public void composedBackwardReleasesBothPropagationBuffers() {
		TraversalPolicy shape = shape(4);
		PackedCollection scale = pack(2.0, -1.0, 0.5, 3.0);
		CellularLayer aux = layer("aux", shape, shape, in -> c(in).multiply(p(scale)));
		CellularLayer composed = compose("mix", shape, shape, shape, aux,
				(in, other) -> multiply(in, other));
		composed.getBackward().setReceptor(gradient -> new OperationList());

		PackedCollection upstream = pack(0.3, -0.7, 0.2, 1.0);
		Set<NativeRef<?>> baseline = allocatedBlocks();
		composed.getBackward().push(p(upstream)).get().run();

		long buffers = 2L * upstream.getMemLength() * upstream.getMem().getProvider().getNumberSize();
		long held = allocatedSince(baseline);
		Assert.assertTrue("the composed backward pass must hold one buffer per operand", held >= buffers);

		Assert.assertTrue(composed.getBackward() instanceof Destroyable);
		((Destroyable) composed.getBackward()).destroy();
		long remaining = settledAllocatedSince(baseline, held - buffers, SETTLE_MILLIS);
		Assert.assertEquals("destroying the composed backward cell must release both buffers: " +
				describeAllocatedMemory(5), buffers, held - remaining);

		((Destroyable) composed.getBackward()).destroy();
		Assert.assertEquals("a second destroy must release nothing further", remaining,
				settledAllocatedSince(baseline, remaining, SETTLE_MILLIS));
		Assert.assertNotNull("the auxiliary layer's weight is not owned by the composed layer", scale.getMem());
		Assert.assertEquals(2.0, scale.toDouble(0), 0.0);

		composed.destroy();
		aux.destroy();
		List.of(scale, upstream).forEach(PackedCollection::destroy);
	}
}
