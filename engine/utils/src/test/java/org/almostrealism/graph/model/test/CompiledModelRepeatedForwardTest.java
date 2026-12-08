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
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Random;

/**
 * Guards that a compiled model keeps producing correct results across many consecutive forward
 * passes, the way the real-time mixdown runner runs one compiled model buffer after buffer: a
 * later forward pass must never dispatch a kernel whose argument has had its memory released,
 * including a constant argument the operation carries over from one pass to the next while each
 * pass reads a distinct input.
 */
public class CompiledModelRepeatedForwardTest extends TestSuiteBase {
	/** Width of the model's layers. */
	private static final int SIZE = 64;

	/** Forward passes to run after the first. */
	private static final int PASSES = 16;

	/**
	 * A model run buffer after buffer, each pass reading a different input buffer that carries the
	 * same values &mdash; as the real-time runner reads a different ring slot each buffer &mdash;
	 * produces the same output on every one of many passes, including after a
	 * {@link CompiledModel#reset()} part way through.
	 */
	@Test(timeout = 5 * 60000)
	public void repeatedForwardWithDistinctInputs() {
		Random random = new Random(7);
		PackedCollection w0 = randn(shape(SIZE, SIZE), 0.0, 1.0 / Math.sqrt(SIZE), random).evaluate();
		PackedCollection w1 = randn(shape(SIZE, SIZE), 0.0, 1.0 / Math.sqrt(SIZE), random).evaluate();

		// The values every pass reads: a distinct input buffer per pass, all holding these values
		PackedCollection values = randn(shape(SIZE), 0.0, 1.0, random).evaluate();

		// A computed constant the scaling layer reads every pass
		PackedCollection factors = randn(shape(SIZE), 0.0, 1.0, random).evaluate();

		Model model = new Model(shape(SIZE));
		// A scalar the optimizer isolates into its own kernel and the factory then caches as a
		// constant argument the downstream multiply reads every pass
		Factor<PackedCollection> scaleByComputedConstant =
				in -> multiply(in, c(1.0).add(cp(factors).sum()));
		CellularLayer scale = layer("scaleByComputedConstant", shape(SIZE), shape(SIZE),
				scaleByComputedConstant, List.of());
		model.add(scale);
		model.add(dense(w0));
		model.add(silu());
		model.add(dense(w1));
		model.add(silu());

		// A ring of distinct slots, each holding the same values, read as a view per pass, as the
		// real-time runner reads one slot of a render-ahead ring per buffer
		PackedCollection ring = new PackedCollection(shape(PASSES + 1, SIZE));
		for (int p = 0; p <= PASSES; p++) {
			cp(values).into(ring.range(shape(SIZE), p * SIZE)).evaluate();
		}

		CompiledModel compiled = model.compile(false);
		try {
			Assert.assertNotNull("the model must be compiled with memory sharing",
					compiled.getMemorySharingRegime());

			double[] expected = compiled.forward(ring.range(shape(SIZE), 0)).toArray();

			for (int p = 1; p <= PASSES; p++) {
				if (p == PASSES / 2) compiled.reset();

				double[] actual = compiled.forward(ring.range(shape(SIZE), p * SIZE)).toArray();
				Assert.assertArrayEquals("pass " + p, expected, actual, 0.0);
			}
		} finally {
			Destroyable.releaseAll(List.of(compiled::destroy, ring::destroy, factors::destroy,
					values::destroy, w1::destroy, w0::destroy));
		}
	}
}
