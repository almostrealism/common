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

package org.almostrealism.collect.computations.test;

import io.almostrealism.uml.Signature;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionExponentComputation;
import org.almostrealism.collect.computations.CollectionProductComputation;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the one computation of the square: {@code sq(x)}, {@code x.sq()}, {@code pow(x, c(2.0))}
 * and {@code x.pow(2.0)} all build the product {@code x * x}, and its derivative is that of the
 * power it replaced, {@code 2x}.
 */
public class SquareProgramTests extends TestSuiteBase {

	/** Every request for the square builds the product computation with one signature. */
	@Test(timeout = 60000)
	public void everyEntryPointBuildsOneProgram() {
		PackedCollection values = pack(-3.0, -0.5, 0.0, 1.5, 4.0);
		CollectionProducer product = sq(cp(values));

		Assert.assertTrue(product instanceof CollectionProductComputation);
		Assert.assertNotNull(Signature.of(product));
		for (CollectionProducer square : new CollectionProducer[] {
				cp(values).sq(), pow(cp(values), c(2.0)), cp(values).pow(2.0) }) {
			Assert.assertEquals(product.getClass(), square.getClass());
			Assert.assertEquals(Signature.of(product), Signature.of(square));
		}

		Assert.assertArrayEquals(new double[] { 9.0, 0.25, 0.0, 2.25, 16.0 },
				pow(cp(values), c(2.0)).evaluate().toArray(), 1e-6);
	}

	/** Other constant exponents remain powers. */
	@Test(timeout = 60000)
	public void otherExponentsRemainPowers() {
		PackedCollection values = pack(1.0, 2.0, 4.0);
		Class<?> product = sq(cp(values)).getClass();
		Assert.assertNotEquals(product, pow(cp(values), c(3.0)).getClass());
		Assert.assertNotEquals(product, pow(cp(values), c(0.5)).getClass());
		Assert.assertArrayEquals(new double[] { 1.0, 8.0, 64.0 },
				pow(cp(values), c(3.0)).evaluate().toArray(), 1e-5);
		Assert.assertArrayEquals(new double[] { 1.0, Math.sqrt(2.0), 2.0 },
				pow(cp(values), c(0.5)).evaluate().toArray(), 1e-5);
	}

	/**
	 * The output-reduced delta of the square is {@code 2 * x * g}, the same values as the
	 * power-rule delta of the power computation it replaced, including for negative values.
	 */
	@Test(timeout = 60000)
	public void gradientMatchesThePowerRule() {
		PackedCollection values = pack(-3.0, -0.5, 0.0, 1.5, 4.0);
		PackedCollection gradient = pack(0.5, -1.0, 2.0, 0.25, -0.75);
		CollectionProducer x = cp(values);

		double[] product = sq(x).delta(x, ReduceAxis.OUT, cp(gradient)).evaluate().toArray();
		double[] power = new CollectionExponentComputation(shape(5), x, c(2.0))
				.delta(x, ReduceAxis.OUT, cp(gradient)).evaluate().toArray();

		double[] v = values.toArray();
		double[] g = gradient.toArray();
		for (int i = 0; i < v.length; i++) {
			Assert.assertEquals("gradient " + i, 2.0 * v[i] * g[i], product[i], 1e-5);
			Assert.assertEquals("power-rule gradient " + i, product[i], power[i], 1e-5);
		}
	}
}
