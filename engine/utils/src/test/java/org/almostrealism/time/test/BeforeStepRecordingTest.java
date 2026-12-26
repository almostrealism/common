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

package org.almostrealism.time.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.SimulationRunner;
import org.almostrealism.time.Temporal;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.Supplier;

/**
 * Checks {@link SimulationRunner#recordBeforeStep}: row {@code t} holds the state entering step
 * {@code t}, a boundary input that writes the state is captured, the interval and
 * {@link SimulationRunner#reset()} behave as for after-step recordings, and the capacity check
 * counts before-step boundaries on resumed runs.
 */
public class BeforeStepRecordingTest extends TestSuiteBase {
	/** The time step, unused by the system. */
	private static final double DT = 1e-3;

	/** An element-local system {@code x' = x + d}, updated in place. */
	private static class Accumulator implements Temporal {
		/** The state. */
		private final PackedCollection x;
		/** The increment. */
		private final PackedCollection d;

		/**
		 * @param x the state, holding the initial condition
		 * @param d the increment
		 */
		Accumulator(PackedCollection x, PackedCollection d) {
			this.x = x;
			this.d = d;
		}

		@Override
		public Supplier<Runnable> tick() {
			return a("accumulate", cp(x), cp(x).add(cp(d)));
		}
	}

	/**
	 * Row {@code t} of a before-step recording at interval 1 is {@code x0 + t d}, the state step
	 * {@code t} reads (row 0 is the initial condition), while the after-step recording of the same
	 * run keeps its meaning, {@code x0 + (t + 1) d}.
	 */
	@Test(timeout = 120000)
	public void rowsHoldStateEnteringEachStep() {
		int steps = 6;
		PackedCollection x = new PackedCollection(2).fill(10.0, 20.0);
		PackedCollection d = new PackedCollection(2).fill(1.0, 2.0);
		SimulationRunner runner = new SimulationRunner(new Accumulator(x, d), DT);
		SimulationRunner.Recording before = runner.recordBeforeStep(cp(x), 1, steps);
		SimulationRunner.Recording after = runner.record(cp(x), 1, steps);
		Assert.assertTrue(before.isDueBeforeStep(0));
		Assert.assertFalse(before.isDueAfterStep(1));
		Assert.assertFalse(after.isDueBeforeStep(0));
		Assert.assertTrue(after.isDueAfterStep(1));

		runner.run(steps);

		double[] b = before.getBuffer().toArray();
		double[] a = after.getBuffer().toArray();
		for (int t = 0; t < steps; t++) {
			assertEquals(10.0 + t, b[2 * t], 1e-6);
			assertEquals(20.0 + 2.0 * t, b[2 * t + 1], 1e-6);
			assertEquals(10.0 + t + 1, a[2 * t], 1e-6);
			assertEquals(20.0 + 2.0 * (t + 1), a[2 * t + 1], 1e-6);
		}

		assertEquals(steps, before.getSampleCount());
		runner.destroy();
		x.destroy();
		d.destroy();
	}

	/**
	 * A boundary input due before step 0 that writes the state is captured in row 0, because the
	 * before-step recording is written after the inputs and immediately before the step.
	 */
	@Test(timeout = 120000)
	public void boundaryInputIsCaptured() {
		int steps = 4;
		PackedCollection x = new PackedCollection(2).fill(10.0, 20.0);
		PackedCollection d = new PackedCollection(2).fill(1.0, 1.0);
		PackedCollection initial = new PackedCollection(2).fill(-3.0, 7.0);
		SimulationRunner runner = new SimulationRunner(new Accumulator(x, d), DT);
		runner.addInput(steps, a(cp(x), cp(initial)));
		SimulationRunner.Recording before = runner.recordBeforeStep(cp(x), 1, steps);

		runner.run(steps);

		double[] b = before.getBuffer().toArray();
		for (int t = 0; t < steps; t++) {
			assertEquals(-3.0 + t, b[2 * t], 1e-6);
			assertEquals(7.0 + t, b[2 * t + 1], 1e-6);
		}

		runner.destroy();
		x.destroy();
		d.destroy();
		initial.destroy();
	}

	/**
	 * At interval 3 the recording samples before steps 0, 3 and 6, and after
	 * {@link SimulationRunner#reset()} a second run records from row 0 again.
	 */
	@Test(timeout = 120000)
	public void intervalAndReset() {
		int steps = 9;
		PackedCollection x = new PackedCollection(1);
		PackedCollection d = new PackedCollection(1).fill(1.0);
		PackedCollection initial = new PackedCollection(1).fill(100.0);
		SimulationRunner runner = new SimulationRunner(new Accumulator(x, d), DT);
		runner.addInput(steps, a(cp(x), cp(initial)));
		SimulationRunner.Recording before = runner.recordBeforeStep(cp(x), 3, 3);

		runner.run(steps);
		assertEquals(3, before.getSampleCount());
		double[] first = before.getBuffer().toArray();
		assertEquals(100.0, first[0], 1e-6);
		assertEquals(103.0, first[1], 1e-6);
		assertEquals(106.0, first[2], 1e-6);

		initial.fill(50.0);
		runner.reset();
		assertEquals(0, before.getSampleCount());
		runner.run(steps);
		double[] second = before.getBuffer().toArray();
		assertEquals(3, before.getSampleCount());
		assertEquals(50.0, second[0], 1e-6);
		assertEquals(53.0, second[1], 1e-6);
		assertEquals(56.0, second[2], 1e-6);

		runner.destroy();
		x.destroy();
		d.destroy();
		initial.destroy();
	}

	/**
	 * At interval 2, a before-step recording samples before steps 0, 2, 4, ... even on resumed runs
	 * that do not start on an interval boundary. With capacity 2: {@code run(1)} from step 0 takes
	 * a sample, {@code run(1)} from step 1 takes none, {@code run(1)} from step 2 takes the second
	 * and fills the capacity exactly, and a further {@code run(2)} from step 3 (which would sample
	 * before step 4) is rejected before any step or write.
	 */
	@Test(timeout = 120000)
	public void capacityOnResumedRuns() {
		PackedCollection x = new PackedCollection(1);
		PackedCollection d = new PackedCollection(1).fill(1.0);
		SimulationRunner runner = new SimulationRunner(new Accumulator(x, d), DT);
		SimulationRunner.Recording before = runner.recordBeforeStep(cp(x), 2, 2);

		runner.run(1);
		assertEquals(1, before.getSampleCount());
		runner.run(1);
		assertEquals(1, before.getSampleCount());
		runner.run(1);
		assertEquals(2, before.getSampleCount());

		double[] rows = before.getBuffer().toArray();
		assertEquals(0.0, rows[0], 1e-6);
		assertEquals(2.0, rows[1], 1e-6);

		try {
			runner.run(2);
			Assert.fail("A run past the capacity must be rejected");
		} catch (IllegalStateException e) {
			assertEquals(3, runner.getStepCount());
			assertEquals(2, before.getSampleCount());
			assertEquals(3.0, x.toDouble(0), 1e-6);
		}

		runner.destroy();
		x.destroy();
		d.destroy();
	}

	/**
	 * A run of one step from step 2 at interval 2 samples before step 2, so with capacity 1 already
	 * used it is rejected, while the after-step rule (which counts multiples in
	 * {@code (2, 3]}) would have accepted it. A run of one step from step 1 takes no sample and is
	 * accepted.
	 */
	@Test(timeout = 120000)
	public void capacityCountsBeforeStepBoundaries() {
		PackedCollection x = new PackedCollection(1);
		PackedCollection d = new PackedCollection(1).fill(1.0);
		SimulationRunner runner = new SimulationRunner(new Accumulator(x, d), DT);
		SimulationRunner.Recording before = runner.recordBeforeStep(cp(x), 2, 1);
		SimulationRunner.Recording after = runner.record(cp(x), 2, 1);

		runner.run(1);
		assertEquals(1, before.getSampleCount());
		assertEquals(0, after.getSampleCount());
		runner.run(1);
		assertEquals(1, before.getSampleCount());
		assertEquals(1, after.getSampleCount());

		try {
			runner.run(1);
			Assert.fail("A before-step sample past the capacity must be rejected");
		} catch (IllegalStateException e) {
			assertEquals(2, runner.getStepCount());
			assertEquals(1, before.getSampleCount());
		}

		runner.destroy();
		x.destroy();
		d.destroy();
	}
}
