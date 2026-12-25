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

package io.almostrealism.expression.test;

import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.expression.ArcCosine;
import io.almostrealism.expression.Cosine;
import io.almostrealism.expression.Erf;
import io.almostrealism.expression.Exp;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.Logarithm;
import io.almostrealism.expression.Sine;
import io.almostrealism.expression.Sum;
import io.almostrealism.expression.Tangent;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Pins the behavior of the single-operand math-function expressions
 * ({@link Sine}, {@link Cosine}, {@link ArcCosine}, {@link Tangent}, {@link Exp},
 * {@link Logarithm}) so that consolidating their shared skeleton onto a common base
 * class is provably behavior-preserving.
 *
 * <p>Each function shares an identical structure — a {@code fname(operand)} rendering,
 * a single-operand {@link Expression#evaluate(Number...)} delegating to a {@link Math}
 * call, and a {@code recreate}/{@code of} factory shape — while differing in the
 * function name, the backing {@link Math} function, the compute cost, the upper bound,
 * and the derivative. These tests assert both the shared and the divergent behaviors.</p>
 */
public class MathFunctionExpressionTests extends TestSuiteBase implements ExpressionFeatures {
	/** Language operations used to render expressions to source. */
	private static final LanguageOperations lang = new LanguageOperationsStub();

	/** A non-constant double operand, so the {@code of} factories build nodes rather than fold. */
	private Expression<Double> operand() {
		return kernel().toDouble();
	}

	/**
	 * Each function renders as {@code fname(operand)} with its own library name, and
	 * {@link Tangent} switches between {@code tan} and {@code tanh} on its hyperbolic flag.
	 */
	@Test(timeout = 30000)
	public void rendersAsFunctionCall() {
		Assert.assertTrue(Sine.of(operand()).getExpression(lang).startsWith("sin("));
		Assert.assertTrue(Cosine.of(operand()).getExpression(lang).startsWith("cos("));
		Assert.assertTrue(ArcCosine.of(operand()).getExpression(lang).startsWith("acos("));
		Assert.assertTrue(Tangent.of(operand()).getExpression(lang).startsWith("tan("));
		Assert.assertTrue(Tangent.of(operand(), true).getExpression(lang).startsWith("tanh("));
		Assert.assertTrue(((Expression) Exp.of(operand())).getExpression(lang).startsWith("exp("));
		Assert.assertTrue(((Expression) Logarithm.of(operand())).getExpression(lang).startsWith("log("));
	}

	/**
	 * A node evaluated on a single operand value delegates to the corresponding
	 * {@link Math} function.
	 */
	@Test(timeout = 30000)
	public void evaluatesViaMath() {
		double x = 0.7;
		Assert.assertEquals(Math.sin(x), Sine.of(operand()).evaluate(x).doubleValue(), 1e-12);
		Assert.assertEquals(Math.cos(x), Cosine.of(operand()).evaluate(x).doubleValue(), 1e-12);
		Assert.assertEquals(Math.acos(x), ArcCosine.of(operand()).evaluate(x).doubleValue(), 1e-12);
		Assert.assertEquals(Math.tan(x), Tangent.of(operand()).evaluate(x).doubleValue(), 1e-12);
		Assert.assertEquals(Math.tanh(x), Tangent.of(operand(), true).evaluate(x).doubleValue(), 1e-12);
		Assert.assertEquals(Math.exp(x), ((Expression) Exp.of(operand())).evaluate(x).doubleValue(), 1e-12);
		Assert.assertEquals(Math.log(x), ((Expression) Logarithm.of(operand())).evaluate(x).doubleValue(), 1e-12);
	}

	/**
	 * Each function reports its own fixed compute cost: 25 for the trigonometric
	 * functions, 30 for the tangent, and 15 for {@code exp}/{@code log}.
	 */
	@Test(timeout = 30000)
	public void reportsComputeCost() {
		Assert.assertEquals(25, Sine.of(operand()).getComputeCost());
		Assert.assertEquals(25, Cosine.of(operand()).getComputeCost());
		Assert.assertEquals(25, ArcCosine.of(operand()).getComputeCost());
		Assert.assertEquals(30, Tangent.of(operand()).getComputeCost());
		Assert.assertEquals(30, Tangent.of(operand(), true).getComputeCost());
		Assert.assertEquals(15, ((Expression) Exp.of(operand())).getComputeCost());
		Assert.assertEquals(15, ((Expression) Logarithm.of(operand())).getComputeCost());
	}

	/**
	 * The unary math-function factories fold a constant operand to a constant whose value is the
	 * {@link Math} function applied to the operand.
	 */
	@Test(timeout = 30000)
	public void trigFactoriesFoldConstants() {
		Assert.assertEquals(Math.sin(0.5), Sine.of(e(0.5)).doubleValue().getAsDouble(), 1e-12);
		Assert.assertEquals(Math.cos(0.5), Cosine.of(e(0.5)).doubleValue().getAsDouble(), 1e-12);
		Assert.assertEquals(Math.acos(0.5), ArcCosine.of(e(0.5)).doubleValue().getAsDouble(), 1e-12);
		Assert.assertEquals(Math.tan(0.5), Tangent.of(e(0.5)).doubleValue().getAsDouble(), 1e-12);
		Assert.assertEquals(Math.tanh(0.5), Tangent.of(e(0.5), true).doubleValue().getAsDouble(), 1e-12);
		Assert.assertEquals(Math.exp(0.5), ((Expression) Exp.of(e(0.5))).doubleValue().getAsDouble(), 1e-12);
		Assert.assertEquals(Math.log(0.5), ((Expression) Logarithm.of(e(0.5))).doubleValue().getAsDouble(), 1e-12);
	}

	/**
	 * {@link Logarithm#of} folds a constant operand with a finite {@code Math.log} to a
	 * constant holding that value, and still cancels {@code log(exp(x))} back to {@code x}.
	 */
	@Test(timeout = 30000)
	public void logarithmFactoryFoldsConstantsAndCancelsExp() {
		Expression<?> log = Logarithm.of(e(0.5));
		Assert.assertFalse(log instanceof Logarithm);
		Assert.assertTrue(log.doubleValue().isPresent());
		Assert.assertEquals(Math.log(0.5), log.doubleValue().getAsDouble(), 1e-12);

		Expression<Double> x = operand();
		Expression<?> cancelled = Logarithm.of(Exp.of(x));
		Assert.assertFalse(cancelled instanceof Logarithm);
		Assert.assertEquals(x, cancelled);
	}

	/**
	 * {@link Logarithm#of} folds every constant operand, as the other folding factories do,
	 * including those whose logarithm is not finite: {@code log(0)} folds to
	 * {@code -Infinity} and {@code log(negative)} to {@code NaN}. A non-finite
	 * {@link io.almostrealism.expression.DoubleConstant} renders as the IEEE-754 value itself,
	 * so the fold no longer changes what the device computes.
	 */
	@Test(timeout = 30000)
	public void logarithmFactoryFoldsEveryConstant() {
		Expression<?> one = Logarithm.of(e(1.0));
		Assert.assertFalse(one instanceof Logarithm);
		Assert.assertEquals(0.0, one.doubleValue().getAsDouble(), 0.0);

		Expression<?> zero = Logarithm.of(e(0.0));
		Assert.assertFalse(zero instanceof Logarithm);
		Assert.assertEquals(Double.NEGATIVE_INFINITY, zero.doubleValue().getAsDouble(), 0.0);

		Expression<?> negative = Logarithm.of(e(-1.0));
		Assert.assertFalse(negative instanceof Logarithm);
		Assert.assertTrue(Double.isNaN(negative.doubleValue().getAsDouble()));

		Expression<?> positiveInfinity = Logarithm.of(e(Double.POSITIVE_INFINITY));
		Assert.assertFalse(positiveInfinity instanceof Logarithm);
		Assert.assertEquals(Double.POSITIVE_INFINITY, positiveInfinity.doubleValue().getAsDouble(), 0.0);

		Expression<?> integerZero = Logarithm.of(new IntegerConstant(0));
		Assert.assertFalse(integerZero instanceof Logarithm);
		Assert.assertEquals(Double.NEGATIVE_INFINITY, integerZero.doubleValue().getAsDouble(), 0.0);
	}

	/**
	 * Every folding factory renders a non-finite folded value as that value rather than a
	 * finite stand-in, so {@code exp(1000)}, {@code acos(2)} and {@code log(0)} all read on the
	 * device as the device's own function call would have produced them.
	 */
	@Test(timeout = 30000)
	public void nonFiniteFoldsRenderAsTheirValue() {
		Assert.assertEquals("(1.0 / 0.0)", ((Expression) Exp.of(e(1000.0))).getExpression(lang));
		Assert.assertEquals("(0.0 / 0.0)", ((Expression) ArcCosine.of(e(2.0))).getExpression(lang));
		Assert.assertEquals("(-1.0 / 0.0)", ((Expression) Logarithm.of(e(0.0))).getExpression(lang));
	}

	/**
	 * {@code recreate} rebuilds a node around a new operand. Most functions rebuild the node
	 * even when the new operand is constant, while {@link Exp} folds it through its factory.
	 */
	@Test(timeout = 30000)
	public void recreatePreservesFoldingContract() {
		Expression<?> sine = ((Sine) Sine.of(operand())).recreate(List.of(e(0.0)));
		Assert.assertTrue(sine instanceof Sine);

		Expression<?> cosine = ((Cosine) Cosine.of(operand())).recreate(List.of(e(0.0)));
		Assert.assertTrue(cosine instanceof Cosine);

		Expression<?> tangent = ((Tangent) Tangent.of(operand(), true)).recreate(List.of(e(0.0)));
		Assert.assertTrue(tangent instanceof Tangent);

		Exp expNode = (Exp) (Expression) Exp.of(operand());
		Expression<?> exp = expNode.recreate(List.of(e(0.0)));
		Assert.assertFalse(exp instanceof Exp);
		Assert.assertEquals(Math.exp(0.0), exp.doubleValue().getAsDouble(), 1e-12);
	}

	/**
	 * {@code recreate} on a non-folding function returns a node of the same function type that
	 * renders the new operand inside the same call, and {@link Tangent} keeps its hyperbolic flag.
	 */
	@Test(timeout = 30000)
	public void recreateKeepsFunctionIdentity() {
		Expression<?> replacement = operand().add(e(1.0));
		String inner = replacement.getExpression(lang);

		Expression<?> acos = ((ArcCosine) ArcCosine.of(operand())).recreate(List.of(replacement));
		Assert.assertTrue(acos instanceof ArcCosine);
		Assert.assertEquals("acos(" + inner + ")", acos.getExpression(lang));

		Expression<?> log = ((Logarithm) (Expression) Logarithm.of(operand())).recreate(List.of(replacement));
		Assert.assertTrue(log instanceof Logarithm);
		Assert.assertEquals("log(" + inner + ")", log.getExpression(lang));

		Expression<?> tanh = ((Tangent) Tangent.of(operand(), true)).recreate(List.of(replacement));
		Assert.assertEquals("tanh(" + inner + ")", tanh.getExpression(lang));

		Expression<?> tan = ((Tangent) Tangent.of(operand(), false)).recreate(List.of(replacement));
		Assert.assertEquals("tan(" + inner + ")", tan.getExpression(lang));
	}

	/**
	 * The folding factories widen a non-double operand to a floating-point child before building
	 * the node, so the emitted call never receives an integer argument.
	 */
	@Test(timeout = 30000)
	public void factoriesWidenIntegerOperand() {
		Expression index = kernel();
		Assert.assertNotEquals(Double.class, index.getType());

		Expression<?> sine = Sine.of(index);
		Assert.assertTrue(sine instanceof Sine);
		Assert.assertEquals(Double.class, sine.getChildren().get(0).getType());

		Expression<?> tanh = Tangent.of(index, true);
		Assert.assertTrue(tanh instanceof Tangent);
		Assert.assertEquals(Double.class, tanh.getChildren().get(0).getType());

		Expression<?> exp = Exp.of(index);
		Assert.assertTrue(exp instanceof Exp);
		Assert.assertEquals(Double.class, exp.getChildren().get(0).getType());

		Expression<?> log = Logarithm.of(index);
		Assert.assertTrue(log instanceof Logarithm);
		Assert.assertEquals(Double.class, log.getChildren().get(0).getType());

		Expression<?> logConstant = Logarithm.of(new IntegerConstant(1));
		Assert.assertFalse(logConstant instanceof Logarithm);
		Assert.assertEquals(0.0, logConstant.doubleValue().getAsDouble(), 0.0);
	}

	/**
	 * {@link Logarithm#of} keeps a {@link Logarithm} node for a non-constant operand, so the
	 * factory renders a {@code log(...)} call rather than folding.
	 */
	@Test(timeout = 30000)
	public void logarithmFactoryKeepsNodeForNonConstant() {
		Expression<?> log = Logarithm.of(operand());
		Assert.assertTrue(log instanceof Logarithm);
		Assert.assertTrue(log.getExpression(lang).startsWith("log("));
	}

	/**
	 * {@link Erf} is the sum of the operand's sign and the tail of the approximation, so for an
	 * operand that cannot be negative it is {@code 1 + tail}, and subtracting one from it leaves
	 * the tail alone rather than a sum that still holds both constants.
	 */
	@Test(timeout = 30000)
	public void erfSimplifiesAsItsSum() {
		Expression<?> erf = Erf.of(operand());
		Assert.assertTrue(erf instanceof Erf);
		Assert.assertEquals(2, erf.getChildren().size());
		Assert.assertEquals(1.0, erf.getChildren().get(0).doubleValue().getAsDouble(), 0.0);

		Expression<?> tail = erf.getChildren().get(1);
		Expression<?> difference = erf.add(e(-1.0));
		Assert.assertFalse(difference instanceof Sum);
		Assert.assertEquals(tail.getExpression(lang), difference.getExpression(lang));
	}

	/**
	 * {@link Erf#of} folds a constant operand to the approximation's value, which is odd and
	 * agrees with the error function to within the approximation's error.
	 */
	@Test(timeout = 30000)
	public void erfFoldsConstantOperand() {
		Expression<?> positive = Erf.of(e(0.5));
		Assert.assertFalse(positive instanceof Erf);
		Assert.assertEquals(0.5204998778, positive.doubleValue().getAsDouble(), 2e-7);
		Assert.assertEquals(-0.5204998778, Erf.of(e(-0.5)).doubleValue().getAsDouble(), 2e-7);
	}

	/**
	 * Folding a constant operand computes the same polynomial as the expression {@link Erf#of}
	 * builds for a variable one: the tail of the error function of the kernel index, with the
	 * index substituted, plus the constant sign agrees with the folded value to double precision,
	 * not merely to the approximation's error.
	 */
	@Test(timeout = 30000)
	public void erfFoldingMatchesRenderedExpression() {
		Erf erf = (Erf) Erf.of(operand());
		Expression<?> tail = erf.getChildren().get(1);
		for (int i = 1; i <= 4; i++) {
			double rendered = 1.0 + tail.withIndex(kernel(), new IntegerConstant(i)).doubleValue().getAsDouble();
			double folded = Erf.of(e((double) i)).doubleValue().getAsDouble();
			Assert.assertEquals("erf(" + i + ")", folded, rendered, 1e-12);
		}
	}

	/**
	 * The derivative of {@link Erf} is {@code 2 / sqrt(pi) exp(-x^2)}, an exponential of the
	 * operand, not the derivative of the approximation's polynomial.
	 */
	@Test(timeout = 30000)
	public void erfDerivativeIsGaussian() {
		Erf erf = (Erf) Erf.of(operand());
		String derivative = erf.derivative().getExpression(lang);
		Assert.assertTrue(derivative, derivative.contains("exp("));
		Assert.assertFalse(derivative, derivative.contains("0.3275911"));
	}

	/**
	 * Regenerating an {@link Erf} over its own terms keeps it an {@link Erf} of the same operand,
	 * and substituting into it rebuilds the error function of the substituted operand.
	 */
	@Test(timeout = 30000)
	public void erfKeepsOperandWhenRegenerated() {
		Erf erf = (Erf) Erf.of(operand());
		Expression<?> recreated = erf.recreate(erf.getChildren());
		Assert.assertTrue(recreated instanceof Erf);
		Assert.assertSame(erf.getInput(), ((Erf) recreated).getInput());

		Expression<?> substituted = erf.withIndex(kernel(), new IntegerConstant(1));
		Assert.assertEquals(0.8427007929, substituted.doubleValue().getAsDouble(), 2e-7);
	}

	/**
	 * An operand that may be negative keeps its sign as a term of the {@link Erf}, so the
	 * function stays odd: substituting a value that makes the operand negative gives the
	 * negated error function, and one that makes it zero gives zero.
	 */
	@Test(timeout = 30000)
	public void erfOfPossiblyNegativeOperandIsOdd() {
		Erf erf = (Erf) Erf.of(operand().add(e(-2.0)));
		Assert.assertFalse(erf.getChildren().get(0).doubleValue().isPresent());

		Expression<?> negative = erf.withIndex(kernel(), new IntegerConstant(1));
		Assert.assertEquals(-0.8427007929, negative.doubleValue().getAsDouble(), 2e-7);

		Expression<?> zero = erf.withIndex(kernel(), new IntegerConstant(2));
		Assert.assertEquals(0.0, zero.doubleValue().getAsDouble(), 2e-7);

		Expression<?> positive = erf.withIndex(kernel(), new IntegerConstant(3));
		Assert.assertEquals(0.8427007929, positive.doubleValue().getAsDouble(), 2e-7);
	}

	/**
	 * Replacing an {@link Erf} itself yields the replacement, replacing within its operand
	 * rebuilds the error function of the new operand, and regenerating it over a number of
	 * terms other than two is no longer an error function but the plain {@link Sum}.
	 */
	@Test(timeout = 30000)
	public void erfReplaceAndRecreateArity() {
		Erf erf = (Erf) Erf.of(operand());
		Expression<?> replacement = e(4.0);
		Assert.assertSame(replacement, erf.replace(erf, replacement));

		Expression<?> replaced = erf.replace(erf.getInput(), e(-0.5));
		Assert.assertEquals(-0.5204998778, replaced.doubleValue().getAsDouble(), 2e-7);

		Expression<?> untouched = erf.replace(e(7.0), e(8.0));
		Assert.assertTrue(untouched instanceof Erf);
		Assert.assertEquals(erf.getInput(), ((Erf) untouched).getInput());

		Expression<?> sum = erf.recreate(List.of(operand(), operand(), operand()));
		Assert.assertFalse(sum instanceof Erf);
	}

	/**
	 * {@code recreate} rejects an operand list whose arity is not one.
	 */
	@Test(timeout = 30000)
	public void recreateRejectsWrongArity() {
		try {
			((Sine) Sine.of(operand())).recreate(List.of(e(0.0), e(1.0)));
			Assert.fail("expected UnsupportedOperationException");
		} catch (UnsupportedOperationException expected) {
			// expected
		}
	}
}
