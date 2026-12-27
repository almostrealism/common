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

package org.almostrealism.layers.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.BackwardPass;
import org.almostrealism.layers.GradientAccumulationCell;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.Supplier;

/**
 * Checks that a {@link GradientAccumulationCell} sends the sum of the gradients pushed into it
 * during one {@link BackwardPass} upstream exactly once, after the last of them, whatever order the
 * cells of the pass receive their gradients in.
 */
public class GradientAccumulationCellTest extends TestSuiteBase {
	/** The number of values in every gradient. */
	private static final int SIZE = 3;

	/** The sum of the two gradients {@link #accumulationPass} pushes. */
	private static final double[] SUM = { 11.0, 22.0, 33.0 };

	/** One pass delivers one sum, and running it again does not add to the first. */
	@Test(timeout = 60000)
	public void passDeliversOneSum() {
		PackedCollection received = new PackedCollection(shape(SIZE));
		int[] deliveries = new int[1];
		GradientAccumulationCell cell = new GradientAccumulationCell("sum", shape(SIZE));
		cell.setReceptor(gradient -> {
			deliveries[0]++;
			return a("received", p(received.each()), gradient);
		});

		Runnable operation = accumulationPass(cell).get();
		Assert.assertEquals(1, deliveries[0]);

		for (int run = 0; run < 2; run++) {
			operation.run();
			Assert.assertArrayEquals(SUM, received.toArray(), 1e-6);
		}
	}

	/**
	 * A cell whose sum feeds another waits for nothing, but the other waits for it, whichever of the
	 * two receives a gradient first.
	 */
	@Test(timeout = 2 * 60000)
	public void upstreamSumWaitsForDownstreamSum() {
		for (boolean upstreamFirst : new boolean[] { true, false }) {
			PackedCollection received = new PackedCollection(shape(SIZE));
			GradientAccumulationCell upstream = new GradientAccumulationCell("upstream", shape(SIZE));
			GradientAccumulationCell downstream = new GradientAccumulationCell("downstream", shape(SIZE));
			upstream.setReceptor(gradient -> a("received", p(received.each()), gradient));
			downstream.setReceptor(upstream);

			Runnable operation = BackwardPass.join("pass", pass -> {
				OperationList op = new OperationList("gradients");
				if (upstreamFirst) op.add(upstream.push(c(shape(SIZE), 100.0, 200.0, 300.0)));
				op.add(downstream.push(c(shape(SIZE), 1.0, 2.0, 3.0)));
				if (!upstreamFirst) op.add(upstream.push(c(shape(SIZE), 100.0, 200.0, 300.0)));
				op.add(downstream.push(c(shape(SIZE), 10.0, 20.0, 30.0)));
				return op;
			}).get();

			for (int run = 0; run < 2; run++) {
				operation.run();
				Assert.assertArrayEquals(new double[] { 111.0, 222.0, 333.0 }, received.toArray(), 1e-5);
			}
		}
	}

	/** A sum that would be part of itself has no order in which it could be computed. */
	@Test(timeout = 60000)
	public void selfContributionIsRejected() {
		GradientAccumulationCell cell = new GradientAccumulationCell("cycle", shape(SIZE));
		cell.setReceptor(cell);
		Assert.assertThrows(IllegalStateException.class, () -> cell.push(c(shape(SIZE), 1.0, 2.0, 3.0)));
	}

	/** A pass whose construction fails is discarded, so the next push starts a pass of its own. */
	@Test(timeout = 60000)
	public void failedPassIsDiscarded() {
		PackedCollection received = new PackedCollection(shape(SIZE));
		GradientAccumulationCell cell = new GradientAccumulationCell("after failure", shape(SIZE));
		cell.setReceptor(gradient -> a("received", p(received.each()), gradient));

		Assert.assertThrows(IllegalArgumentException.class, () -> BackwardPass.join("failing", pass -> {
			throw new IllegalArgumentException();
		}));

		cell.push(c(shape(SIZE), 1.0, 2.0, 3.0)).get().run();
		Assert.assertArrayEquals(new double[] { 1.0, 2.0, 3.0 }, received.toArray(), 1e-6);
	}

	/**
	 * A gradient left in the buffer by a pass that was interrupted before it sent the sum upstream is
	 * not part of the next sum.
	 */
	@Test(timeout = 60000)
	public void interruptedPassLeavesNothingBehind() {
		PackedCollection received = new PackedCollection(shape(SIZE));
		GradientAccumulationCell cell = new GradientAccumulationCell("interrupted", shape(SIZE));
		cell.setReceptor(gradient -> a("received", p(received.each()), gradient));
		Runnable operation = accumulationPass(cell).get();

		for (int run = 0; run < 2; run++) {
			a("stale", p(cell.getCachedValue().each()), p(pack(100.0, 200.0, 300.0))).get().run();
			operation.run();
			Assert.assertArrayEquals(SUM, received.toArray(), 1e-6);
		}
	}

	/**
	 * The release reads the sum before it clears the buffer: the receptor gets the whole sum, and the
	 * buffer is left empty after the pass, whether or not the cell has a receptor.
	 */
	@Test(timeout = 60000)
	public void releaseClearsSumAfterReceptorReadsIt() {
		PackedCollection received = new PackedCollection(shape(SIZE));
		GradientAccumulationCell cell = new GradientAccumulationCell("cleared", shape(SIZE));
		cell.setReceptor(gradient -> a("received", p(received.each()), gradient));

		accumulationPass(cell).get().run();
		Assert.assertArrayEquals(SUM, received.toArray(), 1e-6);
		Assert.assertArrayEquals(new double[SIZE], cell.getCachedValue().toArray(), 0.0);

		GradientAccumulationCell unconnected = new GradientAccumulationCell("unconnected", shape(SIZE));
		accumulationPass(unconnected).get().run();
		Assert.assertArrayEquals(new double[SIZE], unconnected.getCachedValue().toArray(), 0.0);
	}

	/** After the cell is destroyed, a new pass allocates a new, cleared buffer and sums into it. */
	@Test(timeout = 60000)
	public void destroyedCellSumsIntoNewBuffer() {
		PackedCollection received = new PackedCollection(shape(SIZE));
		GradientAccumulationCell cell = new GradientAccumulationCell("destroyed", shape(SIZE));
		cell.setReceptor(gradient -> a("received", p(received.each()), gradient));

		accumulationPass(cell).get().run();
		Assert.assertArrayEquals(SUM, received.toArray(), 1e-6);
		PackedCollection released = cell.getCachedValue();

		cell.destroy();
		received.clear();

		accumulationPass(cell).get().run();
		Assert.assertNotSame(released, cell.getCachedValue());
		Assert.assertArrayEquals(SUM, received.toArray(), 1e-6);
	}

	/**
	 * Builds a backward pass that pushes two fixed gradients into a cell.
	 *
	 * @param cell the cell that sums the gradients
	 * @return the operations of the pass
	 */
	private Supplier<Runnable> accumulationPass(GradientAccumulationCell cell) {
		return BackwardPass.join("pass", pass -> {
			OperationList op = new OperationList("gradients");
			op.add(cell.push(c(shape(SIZE), 1.0, 2.0, 3.0)));
			op.add(cell.push(c(shape(SIZE), 10.0, 20.0, 30.0)));
			return op;
		});
	}
}
