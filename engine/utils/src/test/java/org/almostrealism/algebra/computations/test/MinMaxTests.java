package org.almostrealism.algebra.computations.test;

import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests for min/max computation kernels.
 */
public class MinMaxTests extends TestSuiteBase {

	/**
	 * Tests min operation.
	 */
	@Test(timeout = 10000)
	public void min() {
		assertEquals(1.0, min(c(1.0), c(6.0)).get().evaluate());
		assertEquals(1.0, min(c(6.0), c(1.0)).get().evaluate());
		assertEquals(0.5, min(c(0.5), c(0.7)).get().evaluate());
	}

	/**
	 * Tests max operation.
	 */
	@Test(timeout = 10000)
	public void max() {
		assertEquals(6.0, max(c(1.0), c(6.0)).get().evaluate().toDouble(0));
		assertEquals(6.0, max(c(6.0), c(1.0)).get().evaluate().toDouble(0));
		assertEquals(0.7, max(c(0.5), c(0.7)).get().evaluate().toDouble(0));
	}

	/**
	 * Tests floor kernel operation.
	 */
	@Test(timeout = 10000)
	public void floorKernel() {
		PackedCollection timeline = tensor(shape(60000, 1)).pack().traverse(1);
		PackedCollection speedUp = new PackedCollection(shape(1, 1), 1);
		speedUp.set(0, 40);

		Producer<PackedCollection> in = value(timeline.getShape(), 0);
		Producer<PackedCollection> speedUpDuration = value(shape(1, 1).traverse(1), 1);

		verboseLog(() -> {
			Evaluable<PackedCollection> ev = divide(in, speedUpDuration).get();
			PackedCollection out = ev.evaluate(timeline, speedUp);
			log(String.valueOf(out.toDouble(10 * 4410)));
			log(String.valueOf(timeline.toDouble(10 * 4410) / speedUp.toDouble(0)));
			assertEquals(timeline.toDouble(10 * 4410) / speedUp.toDouble(0), out.toDouble(10 * 4410));
		});

		verboseLog(() -> {
			Evaluable<PackedCollection> ev = floor(divide(in, speedUpDuration)).get();
			PackedCollection out = ev.evaluate(timeline, speedUp);
			log(String.valueOf(out.toDouble(10 * 4410)));
			log(String.valueOf(Math.floor(timeline.toDouble(10 * 4410) / speedUp.toDouble(0))));
			assertEquals(Math.floor(timeline.toDouble(10 * 4410) / speedUp.toDouble(0)), out.toDouble(10 * 4410));
		});
	}

	/**
	 * Tests that {@code round} rounds each element to the nearest integer with halves
	 * rounded up (toward positive infinity), so {@code 2.5} becomes {@code 3} and
	 * {@code -2.5} becomes {@code -2}, matching {@link Math#floor}{@code (x + 0.5)} rather
	 * than half-to-even or half-away-from-zero rounding, and that the shape is preserved.
	 */
	@Test(timeout = 10000)
	public void roundHalvesAndNegatives() {
		double[] values = {2.5, -2.5, -2.6, 2.4, -2.4, 0.5, -0.5, 0.0, 1.0, -3.0, 3.49999, 1e6 + 0.5};
		double[] expected = {3.0, -2.0, -3.0, 2.0, -2.0, 1.0, 0.0, 0.0, 1.0, -3.0, 3.0, 1e6 + 1.0};

		try (PackedCollection input = pack(values);
			 PackedCollection out = round(cp(input)).evaluate()) {
			assertEquals(values.length, out.getShape().getTotalSize());

			for (int i = 0; i < values.length; i++) {
				assertEquals(expected[i], out.toDouble(i));
			}
		}
	}
}
