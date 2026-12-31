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
import org.almostrealism.hardware.Hardware;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.optimize.AdamOptimizer;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Random;

/**
 * Holds the device memory of a training {@link CausalLanguageModel} to the size of its weights
 * and activations.
 *
 * <p>Each attention layer slices its queries, keys and values out of one projection. While the
 * reverse-mode derivative of a slice was the contraction of its full Jacobian, the backward pass
 * evaluated, and kept as constant kernel arguments, matrices of {@code (seqLen * dim)^2} values.
 * At the documented configuration in single precision the model then held 1,078,644,080 bytes;
 * with the derivative of a slice expressed as the gradient padded with zeros it holds
 * about 5 MB.</p>
 */
public class CausalLanguageModelMemoryTest extends TestSuiteBase implements AllocationTestFeatures {

	/** Training steps taken; the memory held must not depend on how many. */
	private static final int STEPS = 3;

	/**
	 * A model compiled for training at the documented configuration never holds as much as a
	 * quarter of one {@code (seqLen * dim)^2} matrix, either after a step or at any moment
	 * during one.
	 */
	@Test(timeout = 10 * 60000)
	public void backwardPassHoldsNoJacobian() {
		int vocab = CausalLanguageModelTest.VOCAB;
		int seqLen = CausalLanguageModelTest.SEQ_LEN;
		int dim = CausalLanguageModelTest.DIM;

		long activation = (long) seqLen * dim;
		long limit = activation * activation / 4 * Hardware.getLocalHardware().getPrecision().bytes();

		CausalLanguageModel lm = new CausalLanguageModel(vocab, seqLen, dim,
				CausalLanguageModelTest.HEADS, CausalLanguageModelTest.DEPTH, CausalLanguageModelTest.FF_DIM,
				CausalLanguageModelTest.ROPE_BASE, new Random(3));
		lm.setParameterUpdate(new AdamOptimizer(1e-3, 0.9, 0.999));

		long before = allocatedMemory();

		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			CompiledModel compiled = lm.compile(true);
			PackedCollection ids = integers(0, seqLen).evaluate();
			PackedCollection gradient = randn(shape(seqLen, vocab), 0.0, 1.0, new Random(4)).evaluate();

			try {
				for (int i = 0; i < STEPS; i++) {
					compiled.forward(ids);
					compiled.backward(gradient);

					long held = settledAllocatedMemory(before + limit, 5000) - before;
					log("step=" + i + " heldBytes=" + held + " limitBytes=" + limit);
					Assert.assertTrue("The model holds " + held + " bytes after step " + i + ", over the limit of "
							+ limit + "\n" + describeAllocatedMemory(10), held <= limit);
				}

				long peak = sampler.getPeakTracked() - before;
				log("peakBytes=" + peak);
				Assert.assertTrue("Training peaked at " + peak + " bytes, over the limit of " + limit, peak <= limit);
			} finally {
				compiled.destroy();
				ids.destroy();
				gradient.destroy();
			}
		} finally {
			lm.getWeights().destroy();
		}
	}
}
