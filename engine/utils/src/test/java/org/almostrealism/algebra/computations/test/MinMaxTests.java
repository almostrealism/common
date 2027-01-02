package org.almostrealism.algebra.computations.test;

import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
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

	/** The floors of equally shaped collections share a signature, and so a kernel, and each reads its own collection. */
	@Test(timeout = 30000)
	public void floorsOfEqualShapesShareASignature() {
		CollectionProducer first = floor(cp(pack(1.5, -1.5, 2.0)));
		CollectionProducer second = floor(cp(pack(3.9, 0.1, -0.1)));

		Assert.assertNotNull(Signature.of(first));
		Assert.assertEquals(Signature.of(first), Signature.of(second));
		Assert.assertNotEquals(Signature.of(first), Signature.of(floor(cp(pack(1.5, -1.5)))));
		Assert.assertNotEquals(Signature.of(first), Signature.of(abs(cp(pack(1.5, -1.5, 2.0)))));

		Assert.assertArrayEquals(new double[] { 1, -2, 2 }, first.evaluate().toArray(), 0.0);
		Assert.assertArrayEquals(new double[] { 3, 0, -1 }, second.evaluate().toArray(), 0.0);
	}
}
