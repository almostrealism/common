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

package org.almostrealism.optimize.test;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Measures the device memory a {@link ModelOptimizer} holds once it is done with: the gradient of
 * the loss and the loss terms it writes for each sample, and the operations it compiles to write
 * them, are allocated by the optimizer, so destroying it must return the allocated memory to what
 * it was before the optimizer was created. The model it trains belongs to the caller and remains
 * usable.
 */
public class ModelOptimizerReleaseTest extends TestSuiteBase implements LayerFeatures, AllocationTestFeatures {

	/** Number of optimizers created and destroyed in turn over the same model. */
	private static final int OPTIMIZERS = 4;

	/**
	 * Training a compiled model with several optimizers in turn, destroying each one after its
	 * run, leaves the allocated memory where it was before the first optimizer was created, and
	 * the model can still run a forward pass afterwards.
	 */
	@Test(timeout = 120000)
	public void destroyReleasesOptimizerState() {
		Model model = new Model(shape(4), 1e-2);
		model.add(dense(pack(0.12, -0.31, 0.25, 0.08, -0.17, 0.22, -0.05, 0.41, 0.33, -0.26, 0.14, -0.09)
				.reshape(shape(3, 4)), pack(0.05, -0.1, 0.02)));
		CompiledModel compiled = model.compile();

		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			samples.add(ValueTarget.of(pack(i, 1.0, -1.0, 0.5 * i), pack(0.1 * i, -0.2, 0.3)));
		}

		Assert.assertEquals(3, compiled.forward(samples.get(0).getInput()).getMemLength());
		train(compiled, samples);
		long before = allocatedMemory();
		long during = before;

		for (int i = 0; i < OPTIMIZERS; i++) {
			during = Math.max(during, train(compiled, samples));
			log("optimizer=" + i + " allocated=" + allocatedMemory());
		}

		long after = settledAllocatedMemory(before, 2000);
		log("allocated before=" + before + " during=" + during + " after=" + after);
		Assert.assertTrue("Training allocated no optimizer state to measure", during > before);
		Assert.assertEquals("Destroyed optimizers retained memory", before, after);
		Assert.assertEquals(3, compiled.forward(samples.get(0).getInput()).getMemLength());
	}

	/**
	 * Destroying an optimizer that never trained, and destroying a trained optimizer a second
	 * time, both succeed and leave the model usable.
	 */
	@Test(timeout = 120000)
	public void destroyIsSafeBeforeTrainingAndWhenRepeated() {
		Model model = new Model(shape(4), 1e-2);
		model.add(dense(pack(0.12, -0.31, 0.25, 0.08, -0.17, 0.22, -0.05, 0.41, 0.33, -0.26, 0.14, -0.09)
				.reshape(shape(3, 4)), pack(0.05, -0.1, 0.02)));
		CompiledModel compiled = model.compile();
		List<ValueTarget<PackedCollection>> samples =
				List.of(ValueTarget.of(pack(1.0, 1.0, -1.0, 0.5), pack(0.1, -0.2, 0.3)));

		ModelOptimizer unused = new ModelOptimizer(compiled, () -> Dataset.of(samples));
		unused.destroy();
		unused.destroy();

		ModelOptimizer trained = new ModelOptimizer(compiled, () -> Dataset.of(samples));
		trained.setLogFrequency(0);
		Assert.assertEquals(1, trained.optimize(1).getEpochsCompleted());
		trained.destroy();
		trained.destroy();

		Assert.assertEquals(3, compiled.forward(samples.get(0).getInput()).getMemLength());
	}

	/**
	 * Trains the model for one epoch with a new optimizer and destroys the optimizer. The first
	 * call also allocates what the model itself keeps for training, which it holds for as long as
	 * it lives, so the measured calls follow one that is not measured.
	 *
	 * @param compiled the model to train
	 * @param samples  the training samples
	 * @return the allocated memory after training, before the optimizer was destroyed
	 */
	private long train(CompiledModel compiled, List<ValueTarget<PackedCollection>> samples) {
		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(samples));
		optimizer.setLogFrequency(0);
		optimizer.optimize(1);
		long allocated = allocatedMemory();
		Destroyable.destroy(optimizer);
		return allocated;
	}
}
