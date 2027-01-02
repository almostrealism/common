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

package org.almostrealism.ml;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Random;
import java.util.Set;

/**
 * Measures the device memory held by the greedy sampling step of the generator built by
 * {@link AutoregressiveModel#of(CompiledModel, PackedCollection, java.util.function.IntFunction, Random)}.
 * A generator selects one token per step for as long as it runs, so anything that step allocates
 * and does not release grows with the length of the generated sequence.
 */
public class GreedySamplingMemoryTest extends TestSuiteBase implements AllocationTestFeatures {

	/** Rotary embedding base for the tiny model the generator wraps. */
	private static final double ROPE_BASE = 10000.0;

	/** Number of greedy selections measured. */
	private static final int STEPS = 200;

	/**
	 * Selecting a token greedily (temperature zero) many times leaves the allocated device memory
	 * where one selection left it, and selects the most probable token every time. Only the blocks
	 * allocated after the first selection are counted, so memory that other tests release meanwhile
	 * does not change the reading.
	 */
	@Test(timeout = 5 * 60000)
	public void greedySelectionDoesNotAccumulateMemory() {
		CausalLanguageModel model = new CausalLanguageModel(7, 1, 4, 1, 0, 4, ROPE_BASE, new Random(3));
		PackedCollection position = new PackedCollection(1);
		PackedCollection embedBuffer = new PackedCollection(model.getInputShape());
		PackedCollection logits = pack(0.5, 1.5, -1.0, 3.0, 0.0, -2.0, 1.0);

		CompiledModel inference = null;
		AutoregressiveModel<Integer> generator = null;

		try {
			inference = model.compile(false);
			generator = AutoregressiveModel.of(inference, position, t -> embedBuffer, new Random(1));
			generator.setTemperature(0.0);

			Assert.assertEquals(3, (int) generator.sample(logits));
			Set<NativeRef<?>> baseline = allocatedBlocks();

			for (int i = 0; i < STEPS; i++) {
				Assert.assertEquals(3, (int) generator.sample(logits));
			}

			long left = settledAllocatedSince(baseline, 0, 2000);
			log("left=" + left + " steps=" + STEPS);
			Assert.assertEquals("Greedy selection retained memory across " + STEPS + " steps", 0, left);
		} finally {
			if (generator != null) generator.destroy();
			if (inference != null) inference.destroy();
			position.destroy();
			embedBuffer.destroy();
			logits.destroy();
			model.getWeights().destroy();
		}
	}

	/**
	 * A generator writes every greedily selected token into the same collection of its own, and
	 * instruction set reuse gives each selection the kernel already compiled, so after the first
	 * selection no further one allocates anything, not even briefly: the peak of the allocated
	 * memory stays where the selections found it.
	 */
	@Test(timeout = 5 * 60000)
	public void greedySelectionAllocatesNothingPerToken() {
		CausalLanguageModel model = new CausalLanguageModel(7, 1, 4, 1, 0, 4, ROPE_BASE, new Random(3));
		PackedCollection position = new PackedCollection(1);
		PackedCollection embedBuffer = new PackedCollection(model.getInputShape());
		PackedCollection logits = pack(0.5, 1.5, -1.0, 3.0, 0.0, -2.0, 1.0);

		CompiledModel inference = null;
		AutoregressiveModel<Integer> generator = null;

		try {
			inference = model.compile(false);
			generator = AutoregressiveModel.of(inference, position, t -> embedBuffer, new Random(1));
			generator.setTemperature(0.0);

			Assert.assertEquals(3, (int) generator.sample(logits));
			resetPeakAllocatedMemory();
			long before = allocatedMemory();

			for (int i = 0; i < STEPS; i++) {
				Assert.assertEquals(3, (int) generator.sample(logits));
			}

			long allocated = peakAllocatedMemory() - before;
			log("allocated=" + allocated + " steps=" + STEPS);
			Assert.assertEquals("Greedy selection allocated memory across " + STEPS + " steps", 0, allocated);
		} finally {
			if (generator != null) generator.destroy();
			if (inference != null) inference.destroy();
			position.destroy();
			embedBuffer.destroy();
			logits.destroy();
			model.getWeights().destroy();
		}
	}

	/**
	 * A generator keeps no selection of its own, so every selection considers exactly the number of
	 * entries it is given, whatever an earlier one considered. A selection over no entries runs no
	 * operation and gives -1.
	 */
	@Test(timeout = 5 * 60000)
	public void greedySelectionConsidersTheEntriesItIsGiven() {
		CausalLanguageModel model = new CausalLanguageModel(7, 1, 4, 1, 0, 4, ROPE_BASE, new Random(3));
		PackedCollection position = new PackedCollection(1);
		PackedCollection embedBuffer = new PackedCollection(model.getInputShape());
		PackedCollection logits = pack(0.5, 1.5, -1.0, 3.0, 0.0, -2.0, 1.0);

		CompiledModel inference = null;
		AutoregressiveModel<Integer> generator = null;

		try {
			inference = model.compile(false);
			generator = AutoregressiveModel.of(inference, position, t -> embedBuffer, new Random(1));
			generator.setTemperature(0.0);
			AutoregressiveModel<Integer> greedy = generator;

			Assert.assertEquals("nothing to consider", -1, greedy.sampleToken(logits, 0, null));
			Assert.assertEquals(3, greedy.sampleToken(logits, 7, null));
			Assert.assertEquals("nothing to consider", -1, greedy.sampleToken(logits, 0, null));
			Assert.assertEquals("the largest of the first three", 1, greedy.sampleToken(logits, 3, null));
			Assert.assertEquals("the largest of all seven", 3, greedy.sampleToken(logits, 7, null));
		} finally {
			if (generator != null) generator.destroy();
			if (inference != null) inference.destroy();
			position.destroy();
			embedBuffer.destroy();
			logits.destroy();
			model.getWeights().destroy();
		}
	}
}
