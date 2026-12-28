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

package org.almostrealism.graph.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.CollectionCachedStateCell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.graph.ReceptorCell;
import org.almostrealism.graph.SummationCell;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for the {@link org.almostrealism.graph.CachedStateCell} SummationCell
 * optimization that bypasses the intermediate outValue copy when the downstream
 * receptor is a {@link SummationCell}.
 *
 * <p>The optimization path in {@code CachedStateCell.tick()} detects when the
 * receptor is a SummationCell and directly pushes cachedValue to the receptor,
 * eliminating the copy to outValue. These tests verify both the standard
 * and optimized paths produce correct results.</p>
 *
 * @see org.almostrealism.graph.CachedStateCell
 * @see SummationCell
 */
public class CachedStateCellOptimizationTest extends TestSuiteBase {

	/**
	 * Verifies the standard CachedStateCell tick path:
	 * push a value, tick, verify the value propagates to a non-SummationCell receptor.
	 */
	@Test(timeout = 30000)
	public void standardPathWithNonSummationReceptor() {
		CollectionCachedStateCell source = new CollectionCachedStateCell();
		CollectionCachedStateCell downstream = new CollectionCachedStateCell();

		// Wire source -> downstream (non-SummationCell receptor)
		source.setReceptor(downstream);

		OperationList ops = new OperationList("standardPath");
		ops.add(source.setup());
		ops.add(downstream.setup());

		// Push value 5.0 into source's cache
		ops.add(source.push(c(5.0)));
		// Tick source: should copy cached->out, reset cached, push out->downstream
		ops.add(source.tick());
		ops.get().run();

		// Downstream should have received 5.0 in its cache
		Assert.assertEquals("Downstream should receive value via standard path",
				5.0, downstream.getCachedValue().toDouble(0), 1e-10);

		// Source's cache should be reset to 0
		Assert.assertEquals("Source cache should be reset after tick",
				0.0, source.getCachedValue().toDouble(0), 1e-10);
	}

	/**
	 * Verifies the optimized CachedStateCell tick path with a SummationCell receptor.
	 * The optimization bypasses the intermediate outValue copy and pushes cachedValue
	 * directly to the SummationCell for accumulation.
	 */
	@Test(timeout = 30000)
	public void optimizedPathWithSummationReceptor() {
		CollectionCachedStateCell source = new CollectionCachedStateCell();
		SummationCell accumulator = new SummationCell();

		// Wire source -> accumulator (SummationCell = optimized path)
		source.setReceptor(accumulator);

		OperationList ops = new OperationList("optimizedPath");
		ops.add(source.setup());
		ops.add(accumulator.setup());

		// Push value 7.0 into source's cache
		ops.add(source.push(c(7.0)));
		// Tick source: optimized path pushes cached directly to SummationCell
		ops.add(source.tick());
		ops.get().run();

		// Accumulator should have received 7.0
		Assert.assertEquals("Accumulator should receive value via optimized path",
				7.0, accumulator.getCachedValue().toDouble(0), 1e-10);

		// Source's cache should be reset to 0
		Assert.assertEquals("Source cache should be reset after tick",
				0.0, source.getCachedValue().toDouble(0), 1e-10);
	}

	/**
	 * Verifies that multiple CachedStateCell instances pushing to the same
	 * SummationCell correctly accumulate their values.
	 */
	@Test(timeout = 30000)
	public void multipleSourcesToSameSummationCell() {
		CollectionCachedStateCell sourceA = new CollectionCachedStateCell();
		CollectionCachedStateCell sourceB = new CollectionCachedStateCell();
		SummationCell accumulator = new SummationCell();

		// Both sources wire to the same SummationCell
		sourceA.setReceptor(accumulator);
		sourceB.setReceptor(accumulator);

		OperationList setup = new OperationList("setup");
		setup.add(sourceA.setup());
		setup.add(sourceB.setup());
		setup.add(accumulator.setup());
		setup.get().run();

		// Push different values into each source
		OperationList pushAndTick = new OperationList("pushAndTick");
		pushAndTick.add(sourceA.push(c(3.0)));
		pushAndTick.add(sourceB.push(c(4.0)));
		pushAndTick.add(sourceA.tick());
		pushAndTick.add(sourceB.tick());
		pushAndTick.get().run();

		// Accumulator should have 3.0 + 4.0 = 7.0
		Assert.assertEquals("Accumulator should sum both sources",
				7.0, accumulator.getCachedValue().toDouble(0), 1e-10);
	}

	/**
	 * Verifies that the optimized and standard paths produce equivalent results
	 * across multiple tick cycles.
	 */
	@Test(timeout = 30000)
	public void optimizedAndStandardPathsEquivalent() {
		// Standard path
		CollectionCachedStateCell standardSource = new CollectionCachedStateCell();
		CollectionCachedStateCell standardDownstream = new CollectionCachedStateCell();
		standardSource.setReceptor(standardDownstream);

		// Optimized path
		CollectionCachedStateCell optimizedSource = new CollectionCachedStateCell();
		SummationCell optimizedDownstream = new SummationCell();
		optimizedSource.setReceptor(optimizedDownstream);

		// Setup both
		OperationList setup = new OperationList("setup");
		setup.add(standardSource.setup());
		setup.add(standardDownstream.setup());
		setup.add(optimizedSource.setup());
		setup.add(optimizedDownstream.setup());
		setup.get().run();

		// Run multiple cycles with the same value
		double testValue = 2.5;
		for (int cycle = 0; cycle < 3; cycle++) {
			OperationList ops = new OperationList("cycle-" + cycle);
			ops.add(standardSource.push(c(testValue)));
			ops.add(optimizedSource.push(c(testValue)));
			ops.add(standardSource.tick());
			ops.add(optimizedSource.tick());
			ops.get().run();

			Assert.assertEquals(
					"Standard and optimized paths should produce same result in cycle " + cycle,
					standardDownstream.getCachedValue().toDouble(0),
					optimizedDownstream.getCachedValue().toDouble(0),
					1e-10);

			// Reset downstream for next cycle
			OperationList reset = new OperationList("reset");
			reset.add(standardDownstream.setup());
			reset.add(optimizedDownstream.setup());
			reset.get().run();
		}
	}

	/**
	 * Verifies that a CachedStateCell whose receptor is a {@link ReceptorCell} wrapping
	 * a SummationCell uses the standard (non-optimized) path, because the
	 * {@code instanceof SummationCell} check does not see through the wrapper.
	 *
	 * <p>This test documents the behavior where cell graph wiring through
	 * intermediate wrapper cells prevents the optimization from activating.
	 * The result should still be correct — just using the standard 3-operation
	 * path instead of the optimized 2-operation path.</p>
	 */
	@Test(timeout = 30000)
	public void wrappedSummationCellUsesStandardPath() {
		CollectionCachedStateCell source = new CollectionCachedStateCell();
		SummationCell accumulator = new SummationCell();
		ReceptorCell<PackedCollection> wrapper = new ReceptorCell<>(accumulator);

		// Wire source -> ReceptorCell -> SummationCell
		// The ReceptorCell hides the SummationCell from instanceof check
		source.setReceptor(wrapper);

		OperationList ops = new OperationList("wrappedPath");
		ops.add(source.setup());
		ops.add(accumulator.setup());
		ops.add(wrapper.setup());

		// Push value 9.0 into source's cache
		ops.add(source.push(c(9.0)));
		// Tick source: standard path because receptor is ReceptorCell, not SummationCell
		ops.add(source.tick());
		ops.get().run();

		// Accumulator should still receive the value (via ReceptorCell forwarding)
		Assert.assertEquals("Accumulator should receive value via wrapped path",
				9.0, accumulator.getCachedValue().toDouble(0), 1e-10);

		// Source's cache should be reset
		Assert.assertEquals("Source cache should be reset after tick",
				0.0, source.getCachedValue().toDouble(0), 1e-10);
	}

	/**
	 * Verifies that a CachedStateCell using the standard path (non-SummationCell receptor)
	 * correctly populates outValue, which can be read by the {@code next()} method.
	 *
	 * <p>This tests a scenario where outValue is read by code other than the receptor.
	 * In the standard path, outValue is populated during tick() and available via
	 * {@code next()} / {@code getResultant()}. This is important for any cell graph where
	 * downstream code reads the output value independently of the push mechanism.</p>
	 */
	@Test(timeout = 30000)
	public void outValueAvailableViaNextAfterTick() {
		CollectionCachedStateCell source = new CollectionCachedStateCell();
		CollectionCachedStateCell downstream = new CollectionCachedStateCell();

		// Use standard path (non-SummationCell receptor)
		source.setReceptor(downstream);

		OperationList ops = new OperationList("outValueTest");
		ops.add(source.setup());
		ops.add(downstream.setup());

		// Push value and tick
		ops.add(source.push(c(6.0)));
		ops.add(source.tick());
		ops.get().run();

		// next() returns a producer for outValue — evaluate it to verify it was set
		PackedCollection outValue = source.next().get().evaluate();
		Assert.assertEquals("outValue should be populated after standard-path tick",
				6.0, outValue.toDouble(0), 1e-10);

		// Verify downstream also received the value
		Assert.assertEquals("Downstream should have received value",
				6.0, downstream.getCachedValue().toDouble(0), 1e-10);
	}

	/**
	 * Verifies that a cell created with a shape moves every element of its value on a tick, whether
	 * the receptor is a {@link SummationCell} (which adds to its sum) or not (which copies through
	 * the output value), and that every element of its cache is then reset.
	 */
	@Test(timeout = 60000)
	public void shapedValueMovesEveryElement() {
		double[] values = { 1.0, 2.0, 3.0, 4.0, 5.0, 6.0 };
		double[] doubled = { 2.0, 4.0, 6.0, 8.0, 10.0, 12.0 };

		CollectionCachedStateCell standard = new CollectionCachedStateCell(shape(2, 3));
		CollectionCachedStateCell downstream = new CollectionCachedStateCell(shape(2, 3));
		standard.setReceptor(downstream);

		CollectionCachedStateCell direct = new CollectionCachedStateCell(shape(2, 3));
		SummationCell sum = new SummationCell(shape(2, 3));
		direct.setReceptor(sum);

		OperationList setup = new OperationList("shaped setup");
		setup.add(standard.setup());
		setup.add(downstream.setup());
		setup.add(direct.setup());
		setup.add(sum.setup());
		setup.get().run();

		OperationList step = new OperationList("shaped step");
		step.add(standard.push(c(shape(2, 3), 1.0, 2.0, 3.0, 4.0, 5.0, 6.0)));
		step.add(direct.push(c(shape(2, 3), 1.0, 2.0, 3.0, 4.0, 5.0, 6.0)));
		step.add(standard.tick());
		step.add(direct.tick());
		Runnable operation = step.get();
		operation.run();
		operation.run();

		Assert.assertEquals(shape(2, 3), downstream.getCachedValue().getShape());
		Assert.assertArrayEquals(values, downstream.getCachedValue().toArray(), 1e-6);
		Assert.assertArrayEquals(values, standard.next().get().evaluate().toArray(), 1e-6);
		Assert.assertArrayEquals(doubled, sum.getCachedValue().toArray(), 1e-6);
		Assert.assertArrayEquals(new double[6], standard.getCachedValue().toArray(), 0.0);
		Assert.assertArrayEquals(new double[6], direct.getCachedValue().toArray(), 0.0);
	}

	/**
	 * Verifies that the receptor of a cell composed with {@link Cell#andThen(Cell)} is that of its
	 * last cell: it is read from there as well as set there, before and after it is assigned.
	 */
	@Test(timeout = 30000)
	public void composedCellReadsReceptorOfLastCell() {
		SummationCell last = new SummationCell();
		CollectionCachedStateCell downstream = new CollectionCachedStateCell();
		Cell<PackedCollection> first = Cell.of((input, next) -> next.push(input));
		Cell<PackedCollection> composed = first.andThen(last);
		Assert.assertNull(composed.getReceptor());

		composed.setReceptor(downstream);
		Assert.assertSame(downstream, last.getReceptor());
		Assert.assertSame(downstream, composed.getReceptor());
	}
}
