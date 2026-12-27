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

import io.almostrealism.collect.ComparisonExpression;
import io.almostrealism.relation.Producer;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.function.Function;

/**
 * Verifies the expression-level derivatives of operations whose {@code delta} used to be
 * missing, so that taking a Jacobian through them compiles and produces the correct result:
 * the absolute value ({@link io.almostrealism.expression.Absolute}), the element-wise minimum
 * ({@link io.almostrealism.expression.Min}), the modulo ({@link io.almostrealism.expression.Mod}),
 * the floor ({@link io.almostrealism.expression.Floor}), the two-argument arctangent
 * ({@link io.almostrealism.expression.Atan2}) and the ternary conditional
 * ({@link io.almostrealism.expression.Conditional}).
 *
 * <p>Each analytic Jacobian is checked against central differences of the forward computation,
 * evaluated at points kept away from the non-differentiable locations (the kink of {@code abs},
 * ties in {@code min}, and the integer boundaries of {@code mod} and {@code floor}).</p>
 *
 * <p>A second group of tests covers derivatives that reach the expression-level delta of a
 * masked expression ({@link io.almostrealism.expression.Mask}, which
 * {@link io.almostrealism.expression.Conditional#create} produces whenever one branch is a
 * literal zero). These are the nested delta of an element-wise op (whose first-order Jacobian is
 * a {@link io.almostrealism.collect.DiagonalCollectionExpression}, a diagonal of masks), the delta
 * of {@code diagonal(...)} itself, and the full and reduced deltas of a conditional with a
 * literal-zero branch. Before the {@code Mask.delta} fix the mask was dropped, so the derivative
 * of the masked branch leaked into the elements the condition switches off; each test fails in
 * that state and passes once the mask is preserved.</p>
 *
 * @author Michael Murray
 */
public class ExpressionDeltaCoverageTests extends TestSuiteBase {
	/** The perturbation step used when forming central differences of the forward computation. */
	private static final double STEP = 1e-3;

	/** The maximum difference allowed between an analytic derivative and its central difference. */
	private static final double TOLERANCE = 5e-3;

	/**
	 * Reads a one-dimensional collection into a {@code double} array.
	 *
	 * @param c the collection to read
	 * @return the element values of {@code c} in order
	 */
	private double[] toArray(PackedCollection c) {
		int n = c.getShape().getTotalSize();
		double[] out = new double[n];
		for (int i = 0; i < n; i++) {
			out[i] = c.toDouble(i);
		}
		return out;
	}

	/**
	 * Builds the strict selection {@code a > b ? t : f} as an expression-level
	 * {@link ComparisonExpression} rather than through {@code greaterThanConditional}, which now
	 * produces a {@link org.almostrealism.collect.computations.GreaterThanCollection}. When either
	 * branch is a literal zero, each element of this computation is a
	 * {@link io.almostrealism.expression.Mask}, so its deltas take the masked-expression path.
	 *
	 * @param a the left operand of the comparison
	 * @param b the right operand of the comparison
	 * @param t the value selected where {@code a > b}
	 * @param f the value selected elsewhere
	 * @return the selection computed through a comparison expression
	 */
	// TODO(review): near-copy of GreaterThanProgramTests.expressionSelection; consider one shared test helper.
	private CollectionProducer maskedSelection(Producer<PackedCollection> a, Producer<PackedCollection> b,
											   Producer<PackedCollection> t, Producer<PackedCollection> f) {
		return compute((shape, args) -> (Producer<PackedCollection>)
						new DefaultTraversableExpressionComputation("maskedSelection", shape,
								e -> new ComparisonExpression("maskedSelection", shape,
										(l, r) -> greater(l, r, false), e[1], e[2], e[3], e[4]),
								args.toArray(Producer[]::new)),
				null, a, b, t, f);
	}

	/**
	 * Builds the forward computation and its analytic Jacobian with respect to the input, then
	 * asserts the Jacobian agrees element-by-element with central differences of the forward pass.
	 *
	 * <p>Each column of the numerical Jacobian perturbs a single input element by {@code ±STEP}
	 * and re-evaluates the framework's own forward computation, so the finite differences reflect
	 * the compiled forward pass rather than a host-side model of it. The perturbation is formed in
	 * the computation graph as a one-hot vector (an {@code equals} against {@code integers}) scaled
	 * by the step and added to the base input, avoiding any host-side array rewrite.</p>
	 *
	 * @param name  a label used in assertion messages
	 * @param build constructs the forward computation over a given input producer
	 * @param input the point at which the derivative is evaluated
	 */
	private void assertDeltaMatchesCentralDifference(String name,
													 Function<CollectionProducer, CollectionProducer> build,
													 PackedCollection input) {
		int n = input.getShape().getTotalSize();
		CollectionProducer xp = cp(input);
		CollectionProducer forward = build.apply(xp);

		int out = forward.get().evaluate().getShape().getTotalSize();
		PackedCollection analytic = forward.delta(xp).get().evaluate().reshape(out, n);

		for (int j = 0; j < n; j++) {
			CollectionProducer oneHot = equals(integers(0, n), c((double) j));
			PackedCollection plus = cp(input).add(oneHot.multiply(STEP)).get().evaluate().reshape(n);
			PackedCollection minus = cp(input).add(oneHot.multiply(-STEP)).get().evaluate().reshape(n);
			double[] fPlus = toArray(build.apply(cp(plus)).get().evaluate());
			double[] fMinus = toArray(build.apply(cp(minus)).get().evaluate());

			for (int i = 0; i < out; i++) {
				double numeric = (fPlus[i] - fMinus[i]) / (2.0 * STEP);
				assertEquals(name + " d[" + i + "]/d[" + j + "]",
						numeric, analytic.valueAt(i, j), TOLERANCE);
			}
		}
	}

	/**
	 * Tests d/dx[|x - 1|], whose derivative is the sign of {@code x - 1}: the operand is a
	 * non-trivial function of the target (chain rule), and the evaluation points straddle the
	 * kink so each sign is exercised.
	 */
	@Test(timeout = 120000)
	public void absoluteDelta() {
		assertDeltaMatchesCentralDifference("abs(x - 1)",
				x -> abs(x.subtract(1.0)),
				pack(0.5, 1.5, 2.0, 3.0));
	}

	/**
	 * Tests d/dx[min(x, w)] where each operand is the smaller for some elements, so both branches
	 * of the derivative selection are taken. Where {@code x} wins the derivative is one; where
	 * {@code w} wins it is zero.
	 */
	@Test(timeout = 120000)
	public void minimumDelta() {
		PackedCollection w = pack(2.0, -1.0, 0.5, 4.0);
		assertDeltaMatchesCentralDifference("min(x, w)",
				x -> min(x, cp(w)),
				pack(0.5, 1.5, 2.0, 3.0));
	}

	/**
	 * Tests d/dx[x mod 1], the reproduction from the defect report: with a constant modulus the
	 * derivative is the derivative of the dividend, a diagonal of ones. Evaluation points are
	 * non-integers so the remainder does not step between the perturbed samples.
	 */
	@Test(timeout = 120000)
	public void moduloConstantModulusDelta() {
		assertDeltaMatchesCentralDifference("x mod 1",
				x -> x.mod(1.0),
				pack(0.3, 0.7, 1.1, 2.2));
	}

	/**
	 * Tests d/dx[7 mod x], exercising the rule for a modulus that depends on the target:
	 * d/dx (u mod m) includes the {@code -floor(u / m)} term when {@code m} varies. Evaluation
	 * points avoid the {@code x = 7 / k} boundaries where {@code 7 / x} crosses an integer.
	 */
	@Test(timeout = 120000)
	public void moduloTargetDependentModulusDelta() {
		PackedCollection dividend = pack(7.0, 7.0, 7.0, 7.0);
		assertDeltaMatchesCentralDifference("7 mod x",
				x -> mod(cp(dividend), x),
				pack(1.3, 2.3, 3.3, 5.3));
	}

	/**
	 * Tests d/dx[u mod x] for negative (and mixed-sign) dividends. The floating-point remainder
	 * truncates its quotient toward zero, so the modulus term of the derivative is
	 * {@code -trunc(u / x)}, which differs by one from {@code -floor(u / x)} whenever
	 * {@code u / x} is negative. Evaluation points avoid the boundaries where {@code u / x}
	 * crosses an integer.
	 */
	@Test(timeout = 120000)
	public void moduloNegativeDividendDelta() {
		PackedCollection dividend = pack(-7.0, -1.5, 4.2, -4.2);
		assertDeltaMatchesCentralDifference("u mod x (negative u)",
				x -> mod(cp(dividend), x),
				pack(1.3, 2.1, 2.3, 2.3));
	}

	/**
	 * Tests d/dx[floor(x)], which is zero everywhere it is differentiable. Evaluation points are
	 * non-integers so the floor does not step between the perturbed samples.
	 */
	@Test(timeout = 120000)
	public void floorDelta() {
		assertDeltaMatchesCentralDifference("floor(x)",
				x -> floor(x),
				pack(0.5, 1.5, 2.7, 3.2));
	}

	/**
	 * Tests d/dx[atan2(x, 2)] = 2 / (x^2 + 4), a smooth derivative kept away from the origin.
	 */
	@Test(timeout = 120000)
	public void atan2Delta() {
		assertDeltaMatchesCentralDifference("atan2(x, 2)",
				x -> atan2(x, c(2.0)),
				pack(-1.0, 0.5, 1.0, 2.0));
	}

	/**
	 * Tests d/dx of a ternary conditional {@code x > 1 ? 2x : 3x}, whose derivative selects the
	 * derivative of the taken branch (two or three). Evaluation points straddle the threshold so
	 * both branches are exercised, and none sits on the boundary.
	 */
	@Test(timeout = 120000)
	public void conditionalDelta() {
		PackedCollection threshold = pack(1.0, 1.0, 1.0, 1.0);
		assertDeltaMatchesCentralDifference("x > 1 ? 2x : 3x",
				x -> greaterThanConditional(x, cp(threshold), x.multiply(2.0), x.multiply(3.0)),
				pack(0.2, 0.7, 1.5, 2.5));
	}

	/**
	 * Tests d/dx[(2x) mod 3] with a composite dividend: the operand of the modulo is itself a
	 * computation, so the chain rule must carry the factor two through the sub-computation. The
	 * analytic derivative is a diagonal of twos with zeros off the diagonal; the evaluation points
	 * keep {@code 2x} inside one multiple-of-three block so the remainder does not step between the
	 * perturbed samples. A multi-element input exercises the off-diagonal entries that a reference
	 * operand would wrongly fill in.
	 */
	@Test(timeout = 120000)
	public void moduloCompositeDividendDelta() {
		assertDeltaMatchesCentralDifference("(2x) mod 3",
				x -> x.multiply(2.0).mod(3.0),
				pack(0.3, 0.7, 1.1, 1.3));
	}

	/**
	 * Tests d/dx[min(2x, w)] with a composite first operand: where {@code 2x} is the smaller the
	 * derivative is two (carried through the sub-computation) and where {@code w} is the smaller it
	 * is zero. The off-diagonal entries must be zero; a reference operand fills them in. Evaluation
	 * points and bounds are chosen so both branches are taken and no element sits on a tie.
	 */
	@Test(timeout = 120000)
	public void minimumCompositeDelta() {
		PackedCollection w = pack(2.0, 5.0, 0.5, 10.0);
		assertDeltaMatchesCentralDifference("min(2x, w)",
				x -> min(x.multiply(2.0), cp(w)),
				pack(0.5, 1.5, 2.0, 3.0));
	}

	/**
	 * Tests d/dx[max(2x, w)] with a composite first operand: where {@code 2x} is the larger the
	 * derivative is two and where {@code w} is the larger it is zero. The off-diagonal entries must
	 * be zero; a reference operand fills them in. Evaluation points and bounds are chosen so both
	 * branches are taken and no element sits on a tie.
	 */
	@Test(timeout = 120000)
	public void maximumCompositeDelta() {
		PackedCollection w = pack(2.0, 1.0, 10.0, 1.0);
		assertDeltaMatchesCentralDifference("max(2x, w)",
				x -> max(x.multiply(2.0), cp(w)),
				pack(0.5, 1.5, 2.0, 3.0));
	}

	/**
	 * Tests the second derivative of {@code tanh(x)}: the first derivative is written as
	 * {@code (1 - tanh(x)^2) dx}, a {@link io.almostrealism.expression.Difference}, so
	 * differentiating it again requires the derivative of a difference,
	 * {@code d/dx (1 - tanh(x)^2) = -2 tanh(x) (1 - tanh(x)^2)}. Each point is a single-element
	 * input, so the first derivative is a scalar and the check is the second derivative itself.
	 */
	@Test(timeout = 120000)
	public void differenceDelta() {
		for (double x0 : new double[] { -0.8, 0.3, 1.1 }) {
			assertDeltaMatchesCentralDifference("d/dx tanh(x) at " + x0,
					x -> tanh(x).delta(x), pack(x0));
		}
	}

	/**
	 * Verifies the Jacobian of a reduced delta ({@link ReduceAxis#OUT} and {@link ReduceAxis#IN})
	 * against central differences of the forward computation.
	 *
	 * <p>The numerical Jacobian {@code J} is formed exactly as in
	 * {@link #assertDeltaMatchesCentralDifference}, by perturbing each input element in the
	 * computation graph and re-evaluating the compiled forward pass. The vector-Jacobian product
	 * {@code gᵀJ} is then compared against {@code delta(target, OUT, g)} and the Jacobian-vector
	 * product {@code J t} against {@code delta(target, IN, t)}. Non-uniform {@code g} and {@code t}
	 * make a leaked derivative in any single column or row visible in the contracted result. This
	 * is the path a training gradient takes.</p>
	 *
	 * @param name      a label used in assertion messages
	 * @param build     constructs the forward computation over a given input producer
	 * @param input     the point at which the derivative is evaluated
	 * @param outWeight the weight {@code g} for the {@link ReduceAxis#OUT} product, shaped like the output
	 * @param inWeight  the weight {@code t} for the {@link ReduceAxis#IN} product, shaped like the input
	 */
	private void assertReducedDeltaMatchesCentralDifference(String name,
															Function<CollectionProducer, CollectionProducer> build,
															PackedCollection input,
															PackedCollection outWeight,
															PackedCollection inWeight) {
		int n = input.getShape().getTotalSize();
		CollectionProducer xp = cp(input);
		CollectionProducer forward = build.apply(xp);
		int out = forward.get().evaluate().getShape().getTotalSize();

		double[][] jacobian = new double[out][n];
		for (int j = 0; j < n; j++) {
			CollectionProducer oneHot = equals(integers(0, n), c((double) j));
			PackedCollection plus = cp(input).add(oneHot.multiply(STEP)).get().evaluate().reshape(n);
			PackedCollection minus = cp(input).add(oneHot.multiply(-STEP)).get().evaluate().reshape(n);
			double[] fPlus = toArray(build.apply(cp(plus)).get().evaluate());
			double[] fMinus = toArray(build.apply(cp(minus)).get().evaluate());

			for (int i = 0; i < out; i++) {
				jacobian[i][j] = (fPlus[i] - fMinus[i]) / (2.0 * STEP);
			}
		}

		double[] g = toArray(outWeight);
		double[] t = toArray(inWeight);

		double[] reducedOut = toArray(forward.delta(xp, ReduceAxis.OUT, cp(outWeight)).evaluate());
		for (int j = 0; j < n; j++) {
			double expected = 0.0;
			for (int i = 0; i < out; i++) {
				expected += g[i] * jacobian[i][j];
			}
			assertEquals(name + " OUT d[" + j + "]", expected, reducedOut[j], TOLERANCE);
		}

		double[] reducedIn = toArray(forward.delta(xp, ReduceAxis.IN, cp(inWeight)).evaluate());
		for (int i = 0; i < out; i++) {
			double expected = 0.0;
			for (int j = 0; j < n; j++) {
				expected += jacobian[i][j] * t[j];
			}
			assertEquals(name + " IN d[" + i + "]", expected, reducedIn[i], TOLERANCE);
		}
	}

	/**
	 * Tests the second derivative of {@code tanh(x)} for a multi-element input, where the first
	 * derivative is a diagonal Jacobian of masks. The second derivative is zero everywhere except
	 * {@code [a][a][a] = f''(x_a)}; a dropped mask leaks {@code f''(x_a)} into every off-diagonal
	 * row, so the first off-diagonal entry (central difference zero) catches the defect.
	 */
	@Test(timeout = 240000)
	public void nestedTanhDelta() {
		assertDeltaMatchesCentralDifference("tanh(x).delta(x)",
				x -> tanh(x).delta(x), pack(-0.8, 0.3, 1.1));
	}

	/** Tests the nested delta of {@code sin(x)} for a multi-element input (diagonal of masks). */
	@Test(timeout = 240000)
	public void nestedSineDelta() {
		assertDeltaMatchesCentralDifference("sin(x).delta(x)",
				x -> sin(x).delta(x), pack(-0.8, 0.3, 1.1));
	}

	/** Tests the nested delta of {@code cos(x)} for a multi-element input (diagonal of masks). */
	@Test(timeout = 240000)
	public void nestedCosineDelta() {
		assertDeltaMatchesCentralDifference("cos(x).delta(x)",
				x -> cos(x).delta(x), pack(-0.8, 0.3, 1.1));
	}

	/** Tests the nested delta of {@code exp(x)} for a multi-element input (diagonal of masks). */
	@Test(timeout = 240000)
	public void nestedExpDelta() {
		assertDeltaMatchesCentralDifference("exp(x).delta(x)",
				x -> x.exp().delta(x), pack(-0.8, 0.3, 1.1));
	}

	/** Tests the nested delta of {@code sigmoid(x)} for a multi-element input (diagonal of masks). */
	@Test(timeout = 240000)
	public void nestedSigmoidDelta() {
		assertDeltaMatchesCentralDifference("sigmoid(x).delta(x)",
				x -> x.sigmoid().delta(x), pack(-0.8, 0.3, 1.1));
	}

	/**
	 * Tests the nested delta of {@code x * x}, whose first-order Jacobian is built by the product
	 * rule as a sum of diagonals (each a diagonal of masks). The second derivative is a constant
	 * two on the {@code [a][a][a]} diagonal and zero elsewhere.
	 */
	@Test(timeout = 240000)
	public void nestedProductDelta() {
		assertDeltaMatchesCentralDifference("(x*x).delta(x)",
				x -> x.multiply(x).delta(x), pack(-0.8, 0.3, 1.1));
	}

	/**
	 * Tests the first-order Jacobian of {@code diagonal(sin(x))}, whose entries are masks
	 * ({@code row == col ? sin(x) : 0}) built through the chain-rule {@code InputStub} path.
	 * A dropped mask fills the off-diagonal entries with {@code cos(x)}.
	 */
	@Test(timeout = 120000)
	public void diagonalChainDelta() {
		assertDeltaMatchesCentralDifference("diagonal(sin(x))",
				x -> diagonal(sin(x)), pack(-0.8, 0.3, 1.1));
	}

	/**
	 * Tests the first-order Jacobian of {@code diagonal(x)} itself, taking the expression-level
	 * delta of a diagonal of masks directly ({@code deltaMatrix} path).
	 */
	@Test(timeout = 120000)
	public void diagonalDelta() {
		assertDeltaMatchesCentralDifference("diagonal(x)",
				x -> diagonal(x), pack(-0.8, 0.3, 1.1));
	}

	/**
	 * Tests the full Jacobian of a zero-branch conditional {@code x > 1 ? 2x : 0}: the false
	 * branch is a literal zero, so each element is a {@link io.almostrealism.expression.Mask}.
	 * Where the condition is false the derivative must be zero; a dropped mask yields {@code 2}
	 * there. Evaluation points straddle the threshold and none sits on the boundary.
	 */
	@Test(timeout = 120000)
	public void zeroBranchConditionalDelta() {
		PackedCollection threshold = pack(1.0, 1.0, 1.0, 1.0);
		assertDeltaMatchesCentralDifference("x > 1 ? 2x : 0",
				x -> greaterThanConditional(x, cp(threshold), x.multiply(2.0), c(0.0)),
				pack(0.2, 0.7, 1.5, 2.5));
	}

	/**
	 * Tests the full Jacobian of the relu-like zero-branch conditional {@code x > 0 ? x : 0},
	 * where the true branch is the differentiated input itself. Its derivative is the step function
	 * (one where {@code x > 0}, zero elsewhere); a dropped mask makes it one everywhere. The
	 * conditional form is now the same {@code GreaterThanCollection} as {@code greaterThan}; the
	 * masked-expression delta path of the expression selection it used to build is exercised by
	 * {@link GreaterThanProgramTests#stepJacobiansAgree()}.
	 */
	@Test(timeout = 120000)
	public void reluConditionalDelta() {
		PackedCollection threshold = pack(0.0, 0.0, 0.0, 0.0);
		assertDeltaMatchesCentralDifference("x > 0 ? x : 0",
				x -> greaterThanConditional(x, cp(threshold), x, c(0.0)),
				pack(-1.5, -0.5, 0.7, 2.5));
	}

	/**
	 * Tests the reduced ({@link ReduceAxis#OUT} and {@link ReduceAxis#IN}) deltas of the zero-branch
	 * conditional {@code x > 1 ? 2x : 0} — the gradient path taken during training. Before the fix
	 * both contractions leak the masked branch's derivative through the switched-off elements.
	 */
	@Test(timeout = 120000)
	public void zeroBranchConditionalReducedDelta() {
		PackedCollection threshold = pack(1.0, 1.0, 1.0, 1.0);
		assertReducedDeltaMatchesCentralDifference("x > 1 ? 2x : 0",
				x -> greaterThanConditional(x, cp(threshold), x.multiply(2.0), c(0.0)),
				pack(0.2, 0.7, 1.5, 2.5),
				pack(0.5, -1.0, 2.0, 1.5),
				pack(1.0, -2.0, 0.5, 3.0));
	}

	/**
	 * Tests the reduced ({@link ReduceAxis#OUT} and {@link ReduceAxis#IN}) deltas of the zero-branch
	 * selection {@code x > 1 ? 2x : 0} built as a masked expression, so that both contractions take
	 * the {@code Mask.delta} path. A dropped mask leaks the derivative {@code 2} of the masked branch
	 * through the two switched-off elements, which central differences report as zero.
	 */
	@Test(timeout = 120000)
	public void maskedExpressionReducedDelta() {
		PackedCollection threshold = pack(1.0, 1.0, 1.0, 1.0);
		assertReducedDeltaMatchesCentralDifference("mask(x > 1, 2x)",
				x -> maskedSelection(x, cp(threshold), x.multiply(2.0), c(0.0)),
				pack(0.2, 0.7, 1.5, 2.5),
				pack(0.5, -1.0, 2.0, 1.5),
				pack(1.0, -2.0, 0.5, 3.0));
	}

	/**
	 * Tests the reduced deltas of the relu-like masked expression {@code x > 0 ? x : 0}, where the
	 * selected branch is the differentiated input itself and the false branch is a literal zero.
	 * Only the elements with {@code x > 0} may pass gradient in either contraction.
	 */
	@Test(timeout = 120000)
	public void maskedExpressionReluReducedDelta() {
		PackedCollection threshold = pack(0.0, 0.0, 0.0, 0.0);
		assertReducedDeltaMatchesCentralDifference("mask(x > 0, x)",
				x -> maskedSelection(x, cp(threshold), x, c(0.0)),
				pack(-1.5, -0.5, 0.7, 2.5),
				pack(0.5, -1.0, 2.0, 1.5),
				pack(1.0, -2.0, 0.5, 3.0));
	}

	/**
	 * Tests the reduced deltas of a masked expression whose literal zero is the true branch,
	 * {@code x > 1 ? 0 : 3x}: gradient must pass only where the condition fails, the opposite set of
	 * elements from {@link #maskedExpressionReducedDelta()}.
	 */
	@Test(timeout = 120000)
	public void maskedExpressionZeroTrueBranchReducedDelta() {
		PackedCollection threshold = pack(1.0, 1.0, 1.0, 1.0);
		assertReducedDeltaMatchesCentralDifference("mask(x <= 1, 3x)",
				x -> maskedSelection(x, cp(threshold), c(0.0), x.multiply(3.0)),
				pack(0.2, 0.7, 1.5, 2.5),
				pack(0.5, -1.0, 2.0, 1.5),
				pack(1.0, -2.0, 0.5, 3.0));
	}

	/**
	 * Tests d/dx[atan2(2x, w)] with a composite first operand: the derivative is
	 * {@code 2 w / ((2x)^2 + w^2)} on the diagonal and zero off it. A reference operand would fill
	 * the off-diagonal entries. The denominator is kept away from the origin so the derivative is
	 * smooth, and a multi-element input exercises the off-diagonal entries.
	 */
	@Test(timeout = 120000)
	public void atan2CompositeDelta() {
		PackedCollection w = pack(2.0, 1.0, 3.0, 2.0);
		assertDeltaMatchesCentralDifference("atan2(2x, w)",
				x -> atan2(x.multiply(2.0), cp(w)),
				pack(-1.0, 0.5, 1.0, 2.0));
	}
}
