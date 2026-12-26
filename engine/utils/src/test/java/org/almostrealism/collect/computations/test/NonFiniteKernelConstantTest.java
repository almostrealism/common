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

import io.almostrealism.code.Precision;
import io.almostrealism.code.Termination;
import io.almostrealism.expression.ConstantValue;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import io.almostrealism.scope.Cases;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.math.BigDecimal;

/**
 * Checks that a non-finite constant built from a Java value reaches the device as that
 * value. Each constant is combined with a collection argument, so it is a literal in a
 * compiled kernel, and the kernel must produce the IEEE-754 result of the arithmetic, not
 * the result for a finite stand-in such as zero or the largest finite value.
 */
public class NonFiniteKernelConstantTest extends TestSuiteBase {

	/** Positive infinity times a positive value stays positive infinity. */
	@Test(timeout = 60000)
	public void positiveInfinityReachesTheDevice() {
		PackedCollection x = pack(1.0, 2.0, 3.0);
		PackedCollection result = c(Double.POSITIVE_INFINITY).multiply(p(x)).evaluate();

		for (int i = 0; i < 3; i++) {
			double v = result.toDouble(i);
			assertTrue("expected +Infinity, was " + v, Double.isInfinite(v) && v > 0);
		}
	}

	/** Negative infinity plus a finite value stays negative infinity. */
	@Test(timeout = 60000)
	public void negativeInfinityReachesTheDevice() {
		PackedCollection x = pack(1.0, 2.0, 3.0);
		PackedCollection result = c(Double.NEGATIVE_INFINITY).add(p(x)).evaluate();

		for (int i = 0; i < 3; i++) {
			double v = result.toDouble(i);
			assertTrue("expected -Infinity, was " + v, Double.isInfinite(v) && v < 0);
		}
	}

	/** Not-a-number plus a finite value stays not-a-number rather than becoming finite. */
	@Test(timeout = 60000)
	public void notANumberReachesTheDevice() {
		PackedCollection x = pack(1.0, 2.0, 3.0);
		PackedCollection result = c(Double.NaN).add(p(x)).evaluate();

		for (int i = 0; i < 3; i++) {
			double v = result.toDouble(i);
			assertTrue("expected NaN, was " + v, Double.isNaN(v));
		}
	}

	/**
	 * An infinity that the arithmetic turns into a finite value is still infinite while it
	 * is computed: dividing a value by an infinite constant gives zero, which a finite
	 * stand-in would only approximate, and with a zero stand-in would give infinity or NaN.
	 */
	@Test(timeout = 60000)
	public void divisionByInfinityIsZero() {
		PackedCollection x = pack(1.0, -2.0, 3.0);
		PackedCollection result = cp(x).divide(c(Double.POSITIVE_INFINITY)).evaluate();

		for (int i = 0; i < 3; i++) {
			assertEquals(0.0, result.toDouble(i));
		}
	}

	/**
	 * A non-finite literal is rendered as the IEEE-754 division that yields it at the
	 * language's precision, never as a finite stand-in.
	 */
	@Test(timeout = 30000)
	public void nonFiniteLiteralRendersAsDivision() {
		LanguageOperations fp32 = new LanguageOperationsStub() {
			@Override
			public Precision getPrecision() { return Precision.FP32; }
		};

		assertEquals("(1.0f / 0.0f)", new DoubleConstant(Double.POSITIVE_INFINITY).getExpression(fp32));
		assertEquals("(-1.0f / 0.0f)", new DoubleConstant(Double.NEGATIVE_INFINITY).getExpression(fp32));
		assertEquals("(0.0f / 0.0f)", new DoubleConstant(Double.NaN).getExpression(fp32));
		assertEquals("1.5f", new DoubleConstant(1.5).getExpression(fp32));
	}

	/**
	 * A scope reports a non-finite literal wherever it is in its program, which is what
	 * decides whether a backend that otherwise assumes finite math compiles it safely, and
	 * reports none when every literal is finite, so other programs keep fast math.
	 */
	@Test(timeout = 30000)
	public void scopeReportsNonFiniteLiteral() {
		Expression<Double> x = new StaticReference<>(Double.class, "x");
		Expression<Double> y = new StaticReference<>(Double.class, "y");

		Scope<Void> finite = new Scope<>("finite");
		finite.assign(y, x.multiply(new DoubleConstant(2.0)));
		assertFalse(finite.containsNonFiniteLiteral());

		Scope<Void> nested = new Scope<>("nested");
		Scope<Void> child = new Scope<>("child");
		child.assign(y, x.add(new DoubleConstant(Double.NaN)));
		nested.add(child);
		assertTrue(nested.containsNonFiniteLiteral());

		Scope<Void> infinite = new Scope<>("infinite");
		infinite.assign(y, x.multiply(new DoubleConstant(Double.POSITIVE_INFINITY)));
		assertTrue(infinite.containsNonFiniteLiteral());
	}

	/**
	 * A non-finite literal is found in the parts of a program that are not statements: the
	 * branch conditions of {@link Cases} and the loop condition of {@link Repeated}. A finite
	 * condition, and a statement that evaluates no expression, report none.
	 */
	@Test(timeout = 30000)
	public void conditionsReportNonFiniteLiteral() {
		Expression<Double> x = new StaticReference<>(Double.class, "x");
		Expression<Double> y = new StaticReference<>(Double.class, "y");

		Cases<Void> finiteCases = new Cases<>("finiteCases");
		finiteCases.getConditions().add(x.multiply(new DoubleConstant(2.0)).greaterThan(y));
		assertFalse(finiteCases.containsNonFiniteLiteral());

		Cases<Void> cases = new Cases<>("cases");
		cases.getConditions().add(x.multiply(new DoubleConstant(Double.NEGATIVE_INFINITY)).greaterThan(y));
		assertTrue(cases.containsNonFiniteLiteral());

		Repeated<Void> finiteLoop = new Repeated<>("finiteLoop");
		finiteLoop.setCondition(x.multiply(new DoubleConstant(2.0)).greaterThan(y));
		assertFalse(finiteLoop.containsNonFiniteLiteral());

		Repeated<Void> loop = new Repeated<>("loop");
		loop.setCondition(x.add(new DoubleConstant(Double.NaN)).greaterThan(y));
		assertTrue(loop.containsNonFiniteLiteral());

		Scope<Void> terminated = new Scope<>("terminated");
		terminated.getStatements().add(new Termination());
		assertFalse(terminated.containsNonFiniteLiteral());
	}

	/**
	 * A constant without a dedicated type is a non-finite literal exactly when it holds an
	 * infinite or not-a-number {@link Float} or {@link Double}, or a {@link BigDecimal} beyond
	 * the range of a {@code double}, which renders as an infinity. An expression containing
	 * one reports it from any depth.
	 */
	@Test(timeout = 30000)
	public void constantValueReportsNonFiniteLiteral() {
		assertTrue(new ConstantValue<>(Double.class, Double.NaN).isNonFiniteLiteral());
		assertTrue(new ConstantValue<>(Float.class, Float.NEGATIVE_INFINITY).isNonFiniteLiteral());
		assertFalse(new ConstantValue<>(Double.class, Double.MAX_VALUE).isNonFiniteLiteral());
		assertFalse(new ConstantValue<>(Integer.class, 3).isNonFiniteLiteral());
		assertFalse(new DoubleConstant(-0.0).isNonFiniteLiteral());

		ConstantValue<BigDecimal> large = new ConstantValue<>(BigDecimal.class, new BigDecimal("-1e400"));
		assertEquals("(-1.0 / 0.0)", large.getExpression(new LanguageOperationsStub()));
		assertTrue(large.isNonFiniteLiteral());
		assertFalse(new ConstantValue<>(BigDecimal.class, new BigDecimal("1e300")).isNonFiniteLiteral());

		Expression<Double> x = new StaticReference<>(Double.class, "x");
		assertFalse(x.multiply(new DoubleConstant(2.0)).containsNonFiniteLiteral());
		assertTrue(x.multiply(x.add(new ConstantValue<>(Double.class, Double.POSITIVE_INFINITY)))
				.containsNonFiniteLiteral());
	}
}
