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
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Random;

/**
 * Guards that a compiled model keeps producing correct results across many consecutive forward
 * passes, the way the real-time mixdown runner runs one compiled model buffer after buffer and the
 * way an interactive client rebuilds and swaps runners. A later forward pass must never dispatch a
 * kernel whose argument has had its memory released: neither by running buffer after buffer over
 * distinct inputs, nor by another live compiled model of the same {@link Model} releasing or being
 * destroyed.
 *
 * <p>The second case is the regression {@link #siblingCompileSurvivesReleaseAndDestroyOfAnother()}
 * reproduces: a model's activation records belong to its {@link Model}, so when a second live
 * compilation of that model releases its working memory (or is destroyed) it evicts the very
 * buffers this model's operations read, and this model's next pass dispatched with
 * {@code getMem() == null} until {@link CompiledModel#restoreActivations()} was made to restore any
 * evicted record rather than only the ones this compilation released.</p>
 */
public class CompiledModelRepeatedForwardTest extends TestSuiteBase implements AllocationTestFeatures {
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

	/**
	 * Two compiled models of the same {@link Model} are live at once, as when an interactive
	 * client rebuilds and swaps a runner while the previous one is still in use. Releasing the
	 * working memory of one &mdash; whether through {@link CompiledModel#releaseActivations()} or
	 * by destroying it &mdash; must not release the buffers the other's operations still read: the
	 * second model's next forward pass must still produce the correct result rather than dispatch a
	 * kernel with released memory.
	 */
	@Test(timeout = 5 * 60000)
	public void siblingCompileSurvivesReleaseAndDestroyOfAnother() {
		Random random = new Random(11);
		PackedCollection w0 = randn(shape(SIZE, SIZE), 0.0, 1.0 / Math.sqrt(SIZE), random).evaluate();
		PackedCollection w1 = randn(shape(SIZE, SIZE), 0.0, 1.0 / Math.sqrt(SIZE), random).evaluate();
		PackedCollection x = randn(shape(SIZE), 0.0, 1.0, random).evaluate();

		boolean sharing = CompiledModel.enableMemorySharing;
		CompiledModel.enableMemorySharing = false;
		try {
			Model model = new Model(shape(SIZE));
			model.add(dense(w0));
			model.add(silu());
			model.add(dense(w1));
			model.add(silu());

			CompiledModel first = model.compile(false);
			CompiledModel second = model.compile(false);
			try {
				double[] expected = first.forward(x).toArray();
				Assert.assertArrayEquals(expected, second.forward(x).toArray(), 0.0);

				// Releasing the first model's working memory must not strand the second's
				first.releaseActivations();
				Assert.assertArrayEquals("a sibling pass after releaseActivations()",
						expected, second.forward(x).toArray(), 0.0);

				// Destroying the first model must not strand the second's either
				first.destroy();
				first = null;
				Assert.assertArrayEquals("a sibling pass after destroy()",
						expected, second.forward(x).toArray(), 0.0);
			} finally {
				if (first != null) first.destroy();
				second.destroy();
			}
		} finally {
			CompiledModel.enableMemorySharing = sharing;
			Destroyable.releaseAll(List.of(x::destroy, w1::destroy, w0::destroy));
		}
	}

	/**
	 * A {@link Model} compiled with memory sharing, whose compiled model then releases its working
	 * memory through {@link CompiledModel#releaseActivations()}, is never compiled over the records
	 * that compilation moved onto its evicted shared blocks. While the first compilation is alive a
	 * second compilation is refused outright, so no new compilation can be established over records
	 * whose backing block is evicted. The first compilation still runs correctly after the release,
	 * and once it is destroyed the model compiles again over records with their own memory and
	 * produces the same result.
	 */
	@Test(timeout = 5 * 60000)
	public void recompileAfterSharedReleaseRestoresSharedRecords() {
		Random random = new Random(13);
		PackedCollection w0 = randn(shape(SIZE, SIZE), 0.0, 1.0 / Math.sqrt(SIZE), random).evaluate();
		PackedCollection w1 = randn(shape(SIZE, SIZE), 0.0, 1.0 / Math.sqrt(SIZE), random).evaluate();
		PackedCollection x = randn(shape(SIZE), 0.0, 1.0, random).evaluate();

		Model model = new Model(shape(SIZE));
		model.add(dense(w0));
		model.add(silu());
		model.add(dense(w1));
		model.add(silu());

		Assert.assertTrue("a live compiled operation that hides memory blocks memory sharing",
				awaitAbandonedHiddenMemoryRetainers(30000));

		CompiledModel first = model.compile(false);
		CompiledModel second = null;
		try {
			Assert.assertNotNull("the model must be compiled with memory sharing",
					first.getMemorySharingRegime());
			Assert.assertTrue("the first compilation must share at least one record",
					first.getMemorySharingRegime().getSharedCount() > 0);

			double[] expected = first.forward(x).toArray();
			first.releaseActivations();

			try {
				second = model.compile(false);
				Assert.fail("a model must not be compiled again while its shared compilation is alive");
			} catch (IllegalStateException e) {
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("cannot be compiled again"));
			}

			Assert.assertArrayEquals("a pass of the first compilation after its release",
					expected, first.forward(x).toArray(), 0.0);

			first.destroy();
			first = null;

			second = model.compile(false);
			Assert.assertArrayEquals("a pass of the model compiled after the first was destroyed",
					expected, second.forward(x).toArray(), 0.0);
		} finally {
			if (first != null) first.destroy();
			if (second != null) second.destroy();
			Destroyable.releaseAll(List.of(x::destroy, w1::destroy, w0::destroy));
		}
	}
}
