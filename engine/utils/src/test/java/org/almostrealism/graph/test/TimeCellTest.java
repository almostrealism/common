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
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.CellAdapter;
import org.almostrealism.graph.PassThroughCell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.graph.TimeCell;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.layers.BackPropagationCell;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests for TimeCell temporal operations.
 */
public class TimeCellTest extends TestSuiteBase {
	/**
	 * Every cell that keeps a receptor, or passes one on, reports the one it was given: a time
	 * cell, a pass-through cell, and the chain {@link Cell#andThen} makes of them, which reports
	 * the receptor of its last cell.
	 */
	@Test(timeout = 10000)
	public void reportsReceptor() {
		TimeCell time = new TimeCell();
		PassThroughCell<PackedCollection> relay = new PassThroughCell<>();
		Assert.assertNull(time.getReceptor());
		Assert.assertNull(relay.getReceptor());

		Cell<PackedCollection> chain = time.andThen(relay);
		Assert.assertSame(relay, time.getReceptor());
		Assert.assertNull(chain.getReceptor());

		Receptor<PackedCollection> last = in -> new OperationList("last");
		chain.setReceptor(last);
		Assert.assertSame(last, relay.getReceptor());
		Assert.assertSame(last, chain.getReceptor());
		time.destroy();
	}

	/**
	 * A time cell and a pass-through cell without a receptor push nothing, and a meter set on
	 * either observes what the receptor is given: the frame of a time cell, whatever is pushed to
	 * it, and the input of a pass-through cell.
	 */
	@Test(timeout = 30000)
	public void pushesToMeterAndReceptor() {
		TimeCell time = new TimeCell();
		time.setFrame(7.0);

		for (CellAdapter<PackedCollection> cell : List.of(time, new PassThroughCell<PackedCollection>())) {
			cell.push(c(3.0)).get().run();

			PackedCollection metered = new PackedCollection(1);
			PackedCollection received = new PackedCollection(1);
			cell.setMeter(in -> a(cp(metered), in));
			cell.setReceptor(in -> a(cp(received), in));
			cell.push(c(3.0)).get().run();

			double expected = cell == time ? 7.0 : 3.0;
			Assert.assertEquals(cell + " meter", expected, metered.toDouble(0), 0.0);
			Assert.assertEquals(cell + " receptor", expected, received.toDouble(0), 0.0);
		}

		time.destroy();
	}

	/**
	 * A meter set on a {@link BackPropagationCell} observes the gradient the cell sends upstream,
	 * whether or not a receptor is set. With neither, the propagation is given no receptor, which
	 * is how it knows that the gradient is not needed; with only a receptor, it is given that one.
	 */
	@Test(timeout = 30000)
	public void backPropagationPushesToMeterAndReceptor() {
		List<Receptor<PackedCollection>> given = new ArrayList<>();
		BackPropagationCell cell = new BackPropagationCell("metered", (gradient, input, next) -> {
			given.add(next);
			return next == null ? new OperationList() : next.push(c(2.0).multiply(gradient));
		});

		try (PackedCollection metered = new PackedCollection(1);
			 PackedCollection received = new PackedCollection(1)) {
			cell.push(c(3.0)).get().run();
			Assert.assertNull(given.get(0));

			cell.setMeter(in -> a(cp(metered), in));
			cell.push(c(3.0)).get().run();
			Assert.assertEquals(6.0, metered.toDouble(0), 0.0);

			Receptor<PackedCollection> upstream = in -> a(cp(received), in);
			cell.setReceptor(upstream);
			cell.push(c(4.0)).get().run();
			Assert.assertEquals(8.0, metered.toDouble(0), 0.0);
			Assert.assertEquals(8.0, received.toDouble(0), 0.0);

			cell.setMeter(null);
			cell.push(c(5.0)).get().run();
			Assert.assertSame(upstream, given.get(3));
			Assert.assertEquals(8.0, metered.toDouble(0), 0.0);
			Assert.assertEquals(10.0, received.toDouble(0), 0.0);
		} finally {
			cell.destroy();
		}
	}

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
	 * Tests that {@link TimeCell#tick()} rephases the looping counter to
	 * {@code (right + 1) mod duration} when the value behind the loop duration
	 * producer changes from one positive value to another between ticks, wraps
	 * the looping counter normally while the duration is unchanged, and stops
	 * wrapping for a non-positive duration.
	 */
	@Test(timeout = 60000)
	public void tickRephasesOnLoopDurationChange() {
		PackedCollection loopDuration = new PackedCollection(1);
		TimeCell cell = new TimeCell(null, p(loopDuration));
		Runnable tick = cell.tick().get();

		loopDuration.fill(300.0);
		cell.setFrame(999.0);
		tick.run();
		Assert.assertEquals(100.0, cell.getFrame(), 0.0);

		loopDuration.fill(400.0);
		tick.run();
		Assert.assertEquals(201.0, cell.getFrame(), 0.0);

		tick.run();
		Assert.assertEquals(202.0, cell.getFrame(), 0.0);

		double duration = 441.5;
		cell.setFrame(4999.0);
		loopDuration.fill(duration);
		tick.run();
		assertEquals(5000.0 - Math.floor(5000.0 / duration) * duration, cell.getFrame());

		cell.setFrame(776.0);
		loopDuration.clear();
		tick.run();
		Assert.assertEquals(777.0, cell.getFrame(), 0.0);
	}

	/**
	 * Tests that {@link TimeCell#tick()} keeps the wrap state of the looping
	 * counter, rather than rephasing it from the total counter, when the loop
	 * duration was not positive on the previous tick.
	 */
	@Test(timeout = 60000)
	public void tickDoesNotRephaseAfterNonPositiveDuration() {
		PackedCollection loopDuration = new PackedCollection(1);
		TimeCell cell = new TimeCell(null, p(loopDuration));
		Runnable tick = cell.tick().get();

		loopDuration.fill(100.0);
		cell.setFrame(149.0);
		tick.run();
		Assert.assertEquals(50.0, cell.getFrame(), 0.0);

		loopDuration.clear();
		tick.run();
		Assert.assertEquals(51.0, cell.getFrame(), 0.0);

		loopDuration.fill(30.0);
		tick.run();
		Assert.assertEquals(22.0, cell.getFrame(), 0.0);
	}
}
