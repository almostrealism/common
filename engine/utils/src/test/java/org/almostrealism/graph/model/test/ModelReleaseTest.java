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
	 * Builds a model whose layers own their weights, with a residual sum and a gated product,
	 * runs it once for inference and destroys it, checking that it held memory while in use.
	 * The weights are computed here rather than by the layers' random initialization, so that the
	 * reading covers only what the model and its compilation hold.
	 *
	 * @param baseline the blocks allocated before the model is built
	 * @return the destroyed models, which the caller keeps reachable while it reads what is left
	 */
	private List<Destroyable> forward(Set<NativeRef<?>> baseline) {
		Model model = new Model(shape(SIZE));
		SequentialBlock main = model.sequential();
		main.add(dense(weight()));
		main.accum(dense(weight()).apply(shape(SIZE)));
		main.product(dense(weight()), dense(weight()));
		main.add(dense(weight()));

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
	 * A weight matrix for one layer, which the layer built over it owns.
	 *
	 * @return a {@code [SIZE, SIZE]} matrix of small values
	 */
	private PackedCollection weight() {
		PackedCollection weight = new PackedCollection(shape(SIZE, SIZE));
		cos(integers(0, SIZE * SIZE)).multiply(0.01).into(weight.traverseEach()).evaluate();
		return weight;
	}
}
