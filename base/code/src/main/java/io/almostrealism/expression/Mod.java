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

package io.almostrealism.expression;

import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.sequence.ArithmeticIndexSequence;
import io.almostrealism.sequence.Index;
import io.almostrealism.sequence.IndexRange;
import io.almostrealism.sequence.IndexSequence;
import io.almostrealism.sequence.IndexValues;
import io.almostrealism.sequence.KernelSeries;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.scope.ScopeSettings;

import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * A modulo expression ({@code a % b}) for both integer and floating-point operands.
 *
 * <p>Provides multiple simplification passes including constant folding, redundant-mod
 * elimination, inner-sum rewriting, and power-of-two optimisation. Integer and
 * floating-point modes are distinguished by the {@code fp} flag.</p>
 *
 * @param <T> the numeric result type
 */
public class Mod<T extends Number> extends BinaryExpression<T> {
	/**
	 * When {@code true}, {@code input % 2^n} is replaced with a bitwise-AND
	 * {@code input & (2^n - 1)} for integer expressions.
	 */
	public static final boolean enableMod2Optimization = false;

	/**
	 * When {@code true}, mod applied to a sum of the form {@code (k * x + (x % k)) % k^2}
	 * is rewritten to a simpler product expression.
	 */
	public static final boolean enableInnerSumSimplify = true;

	/**
	 * When {@code true}, a redundant outer mod is replaced by its inner mod operand
	 * when the outer modulus is a multiple of the inner modulus.
	 */
	public static final boolean enableRedundantModReplacement = true;

	/**
	 * When {@code true}, multiples of the modulus are removed from integer sum operands.
	 */
	public static final boolean enableRemoveMultiples = true;

	/**
	 * When {@code true}, an integer mod by a known positive constant whose dividend
	 * is non-negative with known bounds reports the tighter range-based upper bound
	 * ({@code upper % modulus} when the whole range falls inside one multiple of the
	 * modulus). Otherwise, and whenever this is {@code false}, the upper bound for a
	 * known constant modulus is {@code |modulus| - 1}.
	 */
	public static final boolean enableSpanUpperBound = true;

	/** Whether this is a floating-point modulo ({@code true}) or integer modulo ({@code false}). */
	private boolean fp;

	/**
	 * Constructs a modulo expression.
	 *
	 * <p>A floating-point modulo is always {@link Double} typed, regardless of the
	 * dividend type, because {@code fmod} produces a floating-point result. Typing
	 * it after the dividend would let an integer-typed expression render as a
	 * floating-point value, so consumers (integer modulo, casts, array subscripts)
	 * would generate invalid code around it.</p>
	 *
	 * @param a  the dividend
	 * @param b  the divisor
	 * @param fp {@code true} for floating-point modulo, {@code false} for integer modulo
	 */
	protected Mod(Expression<T> a, Expression<T> b, boolean fp) {
		super((Class<T>) (fp ? Double.class : a.getType()), a, b);
		this.fp = fp;

		if (fp && !a.isFP() && !b.isFP()) {
			throw new UnsupportedOperationException();
		}

		if (!fp && (a.isFP() || b.isFP()))
			throw new UnsupportedOperationException();

		if (b.intValue().isPresent() && b.intValue().getAsInt() == 0) {
			warn("Module zero encountered while creating expression");
		}
	}

	/** {@inheritDoc} Returns 8, reflecting the cost of the {@code fmod()}/{@code %} operation. */
	@Override
	public int getComputeCost() { return 8; }

	@Override
	public String getExpression(LanguageOperations lang) {
		if (fp) {
			return "fmod(" + getChildren().get(0).getExpression(lang) + ", " +
					getChildren().get(1).getExpression(lang) + ")";
		}

		String a = getChildren().get(0).getWrappedExpression(lang);
		String b = getChildren().get(1).getWrappedExpression(lang);

		if (getChildren().get(0).isPossiblyNegative()) {
			return lang.floorMod(a, b);
		}

		return a + " % " + b;
	}

	/**
	 * Computes integer modulo consistent with the generated code.
	 *
	 * <p>{@link #getExpression} emits {@link LanguageOperations#floorMod} when the dividend
	 * may be negative, and a plain {@code %} otherwise. Constant folding must make the same
	 * choice so that a folded result matches what the compiled kernel would compute;
	 * otherwise {@code imod}, which the framework relies on to keep indices in
	 * {@code [0, divisor)}, can fold a negative dividend to a negative result.</p>
	 *
	 * <p>A backend that executes the expression tree directly, rather than rendering it, uses
	 * this method for the same reason: to compute the value the generated code computes.</p>
	 *
	 * @param dividend the left operand value
	 * @param divisor  the right operand value (must be non-zero)
	 * @return the modulo result matching the generated code
	 */
	public long intMod(long dividend, long divisor) {
		return foldIntMod(dividend, divisor, dividendPossiblyNegative());
	}

	/**
	 * Returns whether the dividend may be negative.
	 *
	 * <p>This is consulted by the per-index constant-folding loop ({@link #intValue()},
	 * {@link #computeValue}, {@link #evaluate}); it stays cheap there because
	 * {@link Expression#isPossiblyNegative()} memoizes its answer for a composite dividend.</p>
	 *
	 * @return {@code true} if the dividend may be negative
	 */
	private boolean dividendPossiblyNegative() {
		return getChildren().get(0).isPossiblyNegative();
	}

	/**
	 * Folds an integer modulo to the value the generated code would compute.
	 *
	 * @param dividend                 the left operand value
	 * @param divisor                  the right operand value (must be non-zero)
	 * @param dividendPossiblyNegative whether the dividend may be negative, mirroring the
	 *                                 condition under which {@link #getExpression} emits
	 *                                 {@link LanguageOperations#floorMod}
	 * @return {@code Math.floorMod(dividend, divisor)} when the dividend may be negative,
	 *         otherwise {@code dividend % divisor}
	 */
	private static long foldIntMod(long dividend, long divisor, boolean dividendPossiblyNegative) {
		return dividendPossiblyNegative ? Math.floorMod(dividend, divisor) : dividend % divisor;
	}

	@Override
	public OptionalInt intValue() {
		Expression input = getChildren().get(0);
		Expression mod = getChildren().get(1);

		if (input.intValue().isPresent() && mod.intValue().isPresent() && mod.intValue().getAsInt() != 0) {
			return OptionalInt.of((int) intMod(input.intValue().getAsInt(), mod.intValue().getAsInt()));
		}

		return super.intValue();
	}

	@Override
	public boolean isValue(IndexValues values) {
		return getChildren().get(0).isValue(values) && getChildren().get(1).isValue(values);
	}

	@Override
	public Number computeValue(IndexValues indexValues) {
		if (fp) {
			return getChildren().get(0).value(indexValues).doubleValue() % getChildren().get(1).value(indexValues).doubleValue();
		} else {
			return adjustType(intMod(getChildren().get(0).value(indexValues).longValue(),
					getChildren().get(1).value(indexValues).longValue()));
		}
	}

	@Override
	public Number evaluate(Number... children) {
		if (fp) {
			return children[0].doubleValue() % children[1].doubleValue();
		} else {
			return (int) intMod(children[0].intValue(), children[1].intValue());
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An integer modulus by a positive constant follows a progression when the terms
	 * of the dividend do and their sum reduces exactly under
	 * {@link ArithmeticIndexSequence#remainderOf(List, long)}.</p>
	 */
	@Override
	public ArithmeticIndexSequence arithmeticSequence(Index index, long len) {
		if (fp) return null;

		OptionalLong m = getChildren().get(1).longValue();
		if (m.isEmpty() || m.getAsLong() <= 0) return null;

		List<ArithmeticIndexSequence> terms = getChildren().get(0).arithmeticTerms(index, len);
		return terms == null ? null : ArithmeticIndexSequence.remainderOf(terms, m.getAsLong());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The integer branch folds through {@link #foldIntMod(long, long, boolean)} using
	 * the same {@link #dividendPossiblyNegative()} decision as {@link #computeValue(IndexValues)},
	 * so the block and point paths agree on the choice between {@code %} and
	 * {@link Math#floorMod(long, long)}.</p>
	 */
	@Override
	protected double[] computeValues(IndexRange range) {
		double[] dividend = getChildren().get(0).values(range);
		double[] divisor = getChildren().get(1).values(range);
		double[] out = new double[range.getLength()];

		if (fp) {
			for (int i = 0; i < out.length; i++) {
				out[i] = dividend[i] % divisor[i];
			}
		} else {
			boolean negative = dividendPossiblyNegative();

			for (int i = 0; i < out.length; i++) {
				out[i] = IndexRange.exact(foldIntMod((long) dividend[i], (long) divisor[i], negative));
			}
		}

		return out;
	}

	@Override
	public KernelSeries kernelSeries() {
		KernelSeries input = getChildren().get(0).kernelSeries();
		OptionalDouble mod = getChildren().get(1).doubleValue();

		if (mod.isPresent() && mod.getAsDouble() == Math.floor(mod.getAsDouble())) {
			return input.loop((int) mod.getAsDouble());
		}

		return KernelSeries.infinite();
	}

	@Override
	public Optional<IndexSequence> getIndexOptions(Index index) {
		int m = (int) getRight().longValue().orElse(Integer.MAX_VALUE);

		if (m > ScopeSettings.indexOptionLimit || !getLeft().equals(index)) {
			return super.getIndexOptions(index);
		}

		return Optional.of(ArithmeticIndexSequence.range(Math.max(m, 0)));
	}

	/**
	 * Computes a sound upper bound for {@code (dividend % modulus)}.
	 *
	 * <p>For a non-negative dividend whose value range is known, the result is
	 * bounded tightly: when the whole range falls within a single multiple-of-
	 * {@code modulus} block the maximum residue is the residue of the range's
	 * upper bound, and when the range crosses a multiple of {@code modulus} the
	 * residue reaches {@code modulus - 1} just before the wrap. Deriving the
	 * bound from the residues of the range endpoints alone is unsound, because a
	 * range that straddles a multiple of {@code modulus} — even one narrower than
	 * {@code modulus} itself — reaches {@code modulus - 1} at an interior point
	 * that is neither endpoint.</p>
	 *
	 * <p>Outside that tight case the bound falls back to {@code |modulus| - 1},
	 * which is sound for any dividend range and either sign of modulus, since a
	 * residue's magnitude is always strictly less than the modulus magnitude.
	 * The sentinel {@code modulus == Long.MIN_VALUE} is also covered: its
	 * magnitude is not representable, so {@code Math.abs} returns
	 * {@code Long.MIN_VALUE} and the decrement wraps to {@code Long.MAX_VALUE},
	 * which is exactly the largest residue a non-negative dividend can take
	 * modulo {@code Long.MIN_VALUE} — still a sound bound.</p>
	 */
	@Override
	protected OptionalLong computeUpperBound(KernelStructureContext context) {
		OptionalLong lower = getLeft().lowerBound(context);
		OptionalLong upper = getLeft().upperBound(context);
		OptionalLong m = getRight().longValue();

		if (!isFP() && m.isPresent()) {
			if (enableSpanUpperBound && lower.isPresent() && upper.isPresent()
					&& !getLeft().isPossiblyNegative()) {
				long top = upper.getAsLong();
				long bottom = lower.getAsLong();
				long ml = m.getAsLong();

				if (ml > 0 && bottom >= 0) {
					// Within one ml-block the residue is monotonic; crossing a
					// multiple of ml the value just before the wrap reaches ml - 1.
					if (bottom / ml == top / ml) {
						return OptionalLong.of(top % ml);
					}

					return OptionalLong.of(ml - 1);
				}
			}

			// |modulus| - 1 stays sound for a negative modulus, where the raw
			// value would report a negative (unsound) bound.
			return OptionalLong.of(Math.abs(m.getAsLong()) - 1);
		}

		return getChildren().get(1).upperBound(context);
	}

	/**
	 * Computes a sound lower bound for {@code (dividend % modulus)}.
	 *
	 * <p>For a non-negative dividend whose value range falls within a single
	 * multiple-of-{@code modulus} block, the minimum residue is the residue of
	 * the range's lower bound. When the range crosses a multiple of
	 * {@code modulus} the residue wraps through {@code 0}, so {@code 0} is the
	 * tightest sound bound. Deriving the bound from the residues of the range
	 * endpoints alone is unsound, because such a straddling range attains
	 * {@code 0} at an interior point that is neither endpoint.</p>
	 *
	 * <p>A dividend that may be negative is floored rather than truncated, so under a
	 * positive constant modulus its residue is bounded below by {@code 0} too.</p>
	 */
	@Override
	protected OptionalLong computeLowerBound(KernelStructureContext context) {
		if (!isPossiblyNegative() && getLeft().isPossiblyNegative()) return OptionalLong.of(0);
		if (isFP() || getLeft().isPossiblyNegative() || getRight().isPossiblyNegative())
			return super.computeLowerBound(context);

		OptionalLong lower = getLeft().lowerBound(context);
		OptionalLong upper = getLeft().upperBound(context);
		OptionalLong m = getRight().longValue();

		if (lower.isPresent() && upper.isPresent() && m.isPresent()) {
			long bottom = lower.getAsLong();
			long top = upper.getAsLong();
			long ml = m.getAsLong();

			// Within one ml-block the residue is monotonic, so the minimum is the
			// residue of the lower bound; crossing a multiple of ml it wraps
			// through 0, which is the default below.
			if (ml > 0 && bottom >= 0 && bottom / ml == top / ml) {
				return OptionalLong.of(bottom % ml);
			}
		}

		return OptionalLong.of(0);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An integer modulo by a positive constant is never negative, whatever the sign of the
	 * dividend, since a dividend that may be negative is floored (see
	 * {@link #intMod(long, long)}).</p>
	 */
	@Override
	protected boolean computePossiblyNegative() {
		if (!isFP() && getRight().longValue().orElse(0) > 0) return false;
		return super.computePossiblyNegative();
	}

	@Override
	public Expression<T> recreate(List<Expression<?>> children) {
		if (children.size() != 2) {
			throw new UnsupportedOperationException();
		}

		return Mod.of(children.get(0), children.get(1), fp);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Writing the modulo as {@code u - m * q}, where {@code q} is the integer quotient the
	 * forward operation uses, away from the points where {@code q} steps its partial
	 * derivatives are {@code 1} with respect to the dividend and {@code -q} with respect to the
	 * modulus, so the chain rule gives {@code du/dx - q * dm/dx}. The quotient is recovered as
	 * {@code (u - (u mod m)) / m} from this expression itself, so it always matches the forward
	 * semantics: truncation toward zero for the floating-point {@code fmod}, and flooring for
	 * {@link LanguageOperations#floorMod}. When the modulus does not depend on the target its
	 * derivative is zero and this reduces to {@code du/dx}.</p>
	 */
	@Override
	public CollectionExpression<?> delta(CollectionExpression<?> target) {
		Expression<?> dividend = getLeft();
		Expression<?> divisor = getRight();

		CollectionExpression<?> dividendDelta = dividend.delta(target);
		if (divisor.doubleValue().isPresent()) {
			return dividendDelta;
		}

		CollectionExpression<?> divisorDelta = divisor.delta(target);
		Expression<?> quotient = dividend.subtract(this).divide(divisor);
		return CollectionExpression.create(target.getShape(), idx ->
				dividendDelta.getValueAt(idx).subtract(
						quotient.multiply(divisorDelta.getValueAt(idx))));
	}

	/**
	 * Creates a modulo expression for the given pair of operands, inferring the
	 * floating-point flag from the operand types.
	 *
	 * @param inputs exactly two expressions: the dividend and the divisor
	 * @return the simplified modulo expression
	 * @throws UnsupportedOperationException if the number of inputs is not 2
	 */
	public static Expression of(Expression... inputs) {
		if (inputs.length != 2) {
			throw new UnsupportedOperationException();
		}

		return of(inputs[0], inputs[1], inputs[0].isFP() || inputs[1].isFP());
	}

	/**
	 * Creates a floating-point modulo expression.
	 *
	 * @param input the dividend
	 * @param mod   the divisor
	 * @return the simplified modulo expression
	 */
	public static Expression of(Expression input, Expression mod) {
		return of(input, mod, true);
	}

	/**
	 * Creates a modulo expression with the given floating-point flag.
	 *
	 * @param input the dividend
	 * @param mod   the divisor
	 * @param fp    {@code true} for floating-point modulo, {@code false} for integer modulo
	 * @return the simplified modulo expression
	 */
	public static Expression of(Expression input, Expression mod, boolean fp) {
		return create(input, mod, fp).process();
	}

	/**
	 * Creates a modulo expression, applying the full suite of simplification passes.
	 *
	 * <p>When one operand is a floating-point expression whose value a {@code long}
	 * reports without loss and the other operand is integer typed, the operand is
	 * replaced with the equivalent integer constant and an integer modulo is
	 * produced instead, so the generated code uses integer arithmetic rather than
	 * the floating-point modulo function. The integer dividend keeps the
	 * framework's integer modulo semantics.</p>
	 *
	 * <p>The integer reductions rewrite the dividend using Euclidean periodicity
	 * ({@code (a + k*m) % m == a % m}), or return the dividend when its range fits
	 * one modulus block. Those identities only stay consistent with the evaluator
	 * for a <em>positive</em> modulus: {@code foldIntMod} chooses {@link Math#floorMod}
	 * versus truncated {@code %} from the dividend's static
	 * {@link Expression#isPossiblyNegative()} status, and both the residue sign and
	 * that status depend on the modulus sign. Dropping a negative multiple, for
	 * instance, can leave a non-negative dividend whose truncated residue has the
	 * opposite sign from the floored residue the original computes. A negative
	 * constant modulus therefore keeps its {@link Mod} unreduced; a constant
	 * dividend is still folded, with its true sign.</p>
	 *
	 * @param input the dividend expression
	 * @param mod   the divisor expression
	 * @param fp    {@code true} for floating-point modulo, {@code false} for integer modulo
	 * @return the simplified expression or a new {@link Mod}
	 */
	protected static Expression create(Expression<?> input, Expression mod, boolean fp) {
		if (fp) {
			boolean demoteMod = !input.isFP() && mod.isFP() && mod.longValue().isPresent();
			boolean demoteInput = !mod.isFP() && input.isFP() && input.longValue().isPresent();

			if (demoteMod || demoteInput) {
				long l = (demoteMod ? mod : (Expression) input).longValue().getAsLong();
				Expression<? extends Number> converted = ExpressionFeatures.getInstance().e(l);
				return demoteMod ? create(input, converted, false)
						: create(converted, mod, false);
			}
		}

		if (fp || (input.longValue().isEmpty() && mod.longValue().isEmpty())) {
			// There are no possible optimizations
			return new Mod(input, mod, fp);
		}

		OptionalLong id = input.longValue();

		if (mod.longValue().isEmpty()) {
			if (id.orElse(1) == 0) {
				return new IntegerConstant(0);
			}

			return new Mod(input, mod, fp);
		}

		long m = mod.longValue().getAsLong();
		if (m == 1) return new IntegerConstant(0);

		if (id.isPresent()) {
			// A constant dividend is possibly-negative exactly when it is negative
			return ExpressionFeatures.getInstance().e(foldIntMod(id.getAsLong(), m, id.getAsLong() < 0));
		}

		// Reductions below hold only for a positive modulus (see javadoc)
		if (m > 0) {
			if (enableRemoveMultiples) {
				int count = input.countNodes();

				w: while (input instanceof Sum && !input.isFP()) {
					input = Sum.of(input.getChildren().stream()
							.filter(e -> !e.isMultiple(mod).orElse(false))
							.toArray(Expression[]::new));
					if (input.countNodes() == count) break w;
					count = input.countNodes();
				}
			}

			// Applied after removing multiples, which can leave a bare inner modulus
			if (!input.isFP()) {
				Optional<Expression<?>> reduced = input.reducedModulo(m);
				if (reduced.isPresent()) return reduced.get();
			}

			OptionalLong u = input.upperBound();
			if (!input.isPossiblyNegative() && u.isPresent() && u.getAsLong() < m) {
				return input;
			}

			if (!input.isFP()) {
				if (enableMod2Optimization && Long.bitCount(m) == 1 && m < Integer.MAX_VALUE) {
					return And.of(input, new IntegerConstant((int) m - 1));
				}
			}
		}

		return new Mod(input, mod, fp);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An integer modulus reduces when this modulus and {@code m} are multiples
	 * of one another. When this modulus equals {@code m}, or (with
	 * {@link #enableRedundantModReplacement}) {@code m} is a multiple of it, the
	 * outer modulus cannot change the result and this expression is returned
	 * unchanged. When this modulus is a multiple of {@code m}, the inner modulus
	 * is redundant and the dividend is reduced by {@code m} directly. That
	 * reduction is built by {@link #create(Expression, Expression, boolean)}, so it
	 * is simplified exactly as a modulus of the dividend by {@code m} would be: in
	 * {@code ((g * 288 + i) % 5308416) % 288}, with {@code i} below {@code 288}, the
	 * multiple of {@code 288} is dropped and the result is {@code i}.</p>
	 *
	 * <p>These identities hold only for positive moduli. {@link Mod} evaluates a
	 * possibly-negative dividend with {@link Math#floorMod}, so a negative inner
	 * modulus {@code n} produces floored residues outside {@code [0, |n|)} that the
	 * outer modulus would not preserve: for example {@code (i % -4) % 8} with
	 * {@code i = -5} is {@code floorMod(floorMod(-5, -4), 8) = 7}, whereas returning
	 * the inner {@code i % -4} alone gives {@code -1}. A non-positive modulus on
	 * either side therefore admits no reduction, which also keeps the divisibility
	 * checks from dividing by zero.</p>
	 */
	@Override
	protected Optional<Expression<?>> reducedModulo(long m) {
		OptionalLong inner = getRight().longValue();
		if (fp || inner.isEmpty()) return Optional.empty();

		long n = inner.getAsLong();
		// Only positive moduli keep these reductions value-preserving (see javadoc)
		if (n <= 0 || m <= 0) return Optional.empty();

		if (n == m || (enableRedundantModReplacement && m % n == 0)) {
			return Optional.of(this);
		} else if (n % m == 0) {
			return Optional.of(create(getLeft(), ExpressionFeatures.getInstance().e(m), false));
		}

		return Optional.empty();
	}
}
