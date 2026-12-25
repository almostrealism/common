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

package org.almostrealism.collect.computations.test;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;

/**
 * Checks the Jacobian of element-wise binary operations whose operands are themselves
 * computations of the target, against derivatives worked out by hand.
 *
 * <p>Every operation here is element-wise, so its Jacobian is diagonal: entry {@code (i, i)} is
 * the derivative of output {@code i} with respect to input {@code i} and every off-diagonal entry
 * is zero. Each test states the analytic derivative of the scalar function in its javadoc and
 * passes it as {@code expected}; the evaluation points keep every piecewise operation away from
 * its boundaries, so the derivative is the one of a single smooth piece.</p>
 *
 * <p>These cover the positions a composite operand can take that the single-composite-dividend
 * cases do not: the second operand, both operands, and an operation whose derivative is zero.</p>
 */
public class CompositeOperandJacobianTests extends TestSuiteBase {
	/** The tolerance for an entry of the Jacobian, which is exact up to rounding. */
	private static final double TOLERANCE = 1e-4;

	/**
	 * Asserts that the Jacobian of {@code build(x)} with respect to {@code x} at {@code input} is
	 * the diagonal matrix holding {@code expected} of each input value.
	 *
	 * @param name     a label for assertion messages
	 * @param build    builds the element-wise computation from the input producer
	 * @param expected the hand-derived derivative of the scalar function
	 * @param input    the evaluation point
	 */
	private void assertDiagonalJacobian(String name, Function<CollectionProducer, CollectionProducer> build,
										DoubleUnaryOperator expected, PackedCollection input) {
		int n = input.getShape().getTotalSize();
		CollectionProducer x = cp(input);
		PackedCollection jacobian = build.apply(x).delta(x).evaluate().reshape(n, n);

		for (int i = 0; i < n; i++) {
			for (int j = 0; j < n; j++) {
				double want = i == j ? expected.applyAsDouble(input.toDouble(i)) : 0.0;
				assertEquals(name + " d[" + i + "]/d[" + j + "]", want, jacobian.valueAt(i, j), TOLERANCE);
			}
		}
	}

	/**
	 * {@code min(w, 2x)} with the composite operand second. With {@code w = 10} and
	 * {@code x <= 3}, {@code 2x} is always the smaller, so the derivative is {@code 2}.
	 */
	@Test(timeout = 120000)
	public void minimumCompositeSecondOperand() {
		assertDiagonalJacobian("min(10, 2x)",
				x -> min(cp(pack(10.0, 10.0, 10.0, 10.0)), x.multiply(2.0)),
				v -> 2.0, pack(0.5, 1.5, 2.0, 3.0));
	}

	/**
	 * {@code max(2x, 3x)} with both operands composite. For positive {@code x}, {@code 3x} is the
	 * larger, so the derivative is {@code 3}.
	 */
	@Test(timeout = 120000)
	public void maximumBothComposite() {
		assertDiagonalJacobian("max(2x, 3x)",
				x -> max(x.multiply(2.0), x.multiply(3.0)),
				v -> 3.0, pack(0.5, 1.5, 2.0, 3.0));
	}

	/**
	 * {@code 7 mod 2x} with a composite modulus. The remainder is {@code 7 - 2x * trunc(7 / 2x)},
	 * and away from the points where {@code 7 / 2x} is an integer the truncated quotient is
	 * constant, so the derivative is {@code -2 * trunc(7 / 2x)}. At {@code x = 0.8, 1.3, 2.1, 3.0}
	 * the quotients are {@code 4.375, 2.69, 1.67, 1.17}.
	 */
	@Test(timeout = 120000)
	public void moduloCompositeModulus() {
		assertDiagonalJacobian("7 mod 2x",
				x -> mod(cp(pack(7.0, 7.0, 7.0, 7.0)), x.multiply(2.0)),
				v -> -2.0 * Math.floor(7.0 / (2.0 * v)), pack(0.8, 1.3, 2.1, 3.0));
	}

	/**
	 * {@code atan2(2, 2x)} with the composite operand second. {@code d atan2(y, u) / du} is
	 * {@code -y / (u^2 + y^2)}; with {@code y = 2} and {@code u = 2x} that is
	 * {@code -2 / (4x^2 + 4)}, times {@code du/dx = 2}, which is {@code -1 / (x^2 + 1)}.
	 */
	@Test(timeout = 120000)
	public void atan2CompositeSecondOperand() {
		assertDiagonalJacobian("atan2(2, 2x)",
				x -> atan2(cp(pack(2.0, 2.0, 2.0, 2.0)), x.multiply(2.0)),
				v -> -1.0 / (v * v + 1.0), pack(-1.0, 0.5, 1.0, 2.0));
	}

	/**
	 * {@code floor(2x)} of a composite operand, which is piecewise constant, so its derivative is
	 * zero everywhere it is defined; no entry, on or off the diagonal, may carry the factor two.
	 */
	@Test(timeout = 120000)
	public void floorComposite() {
		assertDiagonalJacobian("floor(2x)",
				x -> floor(x.multiply(2.0)),
				v -> 0.0, pack(0.3, 0.7, 1.1, 1.3));
	}
}
