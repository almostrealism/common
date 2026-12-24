/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.graph.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.TimeCell;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for TimeCell temporal operations.
 */
public class TimeCellTest extends TestSuiteBase {
	/**
	 * Tests time cell frame counting.
	 */
	@Test(timeout = 10000)
	public void timeCell() {
		TimeCell cell = new TimeCell(null, c(44100));
		cell.setup().get().run();

		Runnable tick = cell.tick().get();
		for (int i = 0; i < 100; i++) {
			tick.run();
		}

		assertEquals(100.0, cell.frame().evaluate());
	}

	/**
	 * Tests time cell frame modulo operation.
	 */
	@Test(timeout = 10000)
	public void fmod() {
		Pair time = new Pair();
		Producer<PackedCollection> loopDuration = c(2.0);

		CollectionProducer left = l(cp(time));
		left = greaterThan(loopDuration, c(0.0),
				mod(add(left, c(1.0)), loopDuration),
				add(left, c(1.0)), false);

		CollectionProducer right = r(cp(time));
		right = add(right, c(1.0));

		Runnable r = new Assignment<>(2, cp(time), pair(left, right)).get();

		verboseLog(() -> {
			for (int i = 0; i < 5; i++) {
				r.run();
			}
		});

		assertEquals(1.0, time.toDouble(0));
	}

	/**
	 * Tests that {@link TimeCell#rephaseLeft()} rewrites only the looping
	 * counter to {@code right - floor(right / duration) * duration} against the
	 * cell's own loop duration, read at run time, matching the formula the host
	 * previously evaluated, and leaves it unchanged for a non-positive duration.
	 */
	@Test(timeout = 60000)
	public void rephaseLeft() {
		PackedCollection loopDuration = new PackedCollection(1);
		TimeCell cell = new TimeCell(null, p(loopDuration));
		Runnable rephase = cell.rephaseLeft().get();

		cell.setFrame(1000.0);
		loopDuration.fill(300.0);
		rephase.run();
		Assert.assertEquals(100.0, cell.getFrame(), 0.0);

		loopDuration.fill(400.0);
		rephase.run();
		Assert.assertEquals(200.0, cell.getFrame(), 0.0);

		double duration = 441.5;
		cell.setFrame(5000.0);
		loopDuration.fill(duration);
		rephase.run();
		assertEquals(5000.0 - Math.floor(5000.0 / duration) * duration, cell.getFrame());

		cell.setFrame(777.0);
		loopDuration.clear();
		rephase.run();
		Assert.assertEquals(777.0, cell.getFrame(), 0.0);
	}

	/**
	 * Tests that {@link TimeCell#rephaseLeft()} leaves the frame counter untouched
	 * for a cell that has no loop duration.
	 */
	@Test(timeout = 60000)
	public void rephaseLeftWithoutLoopDuration() {
		TimeCell cell = new TimeCell();
		cell.setFrame(777.0);
		cell.rephaseLeft().get().run();
		Assert.assertEquals(777.0, cell.getFrame(), 0.0);
	}
}
