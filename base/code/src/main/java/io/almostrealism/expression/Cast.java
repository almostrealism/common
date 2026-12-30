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

package io.almostrealism.expression;

import io.almostrealism.code.Precision;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.sequence.IndexValues;
import io.almostrealism.sequence.ArithmeticIndexSequence;
import io.almostrealism.sequence.Index;
import io.almostrealism.sequence.IndexRange;
import io.almostrealism.sequence.KernelSeries;
import io.almostrealism.lang.LanguageOperations;

import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Represents a type cast expression that converts a value from one type to another.
 * <p>
 * This class extends {@link UnaryExpression} to provide type casting functionality
 * in generated code. It supports casting between numeric types including int, long,
 * and double (floating point). The cast expression generates language-appropriate
 * syntax such as {@code (int)} or {@code (double)} in the output code.
 * </p>
 * <p>
 * The class includes optimizations for constant folding - when the operand has a
 * known constant value, the cast is evaluated at compile time and the result is
 * returned as an appropriate constant expression.
 * </p>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * Expression<?> doubleExpr = new DoubleConstant(3.14);
 * Expression<Integer> intExpr = Cast.of(Integer.class, Cast.INT_NAME, doubleExpr);
 * // Results in: (int) 3.14 -> IntegerConstant(3)
 * }</pre>
 *
 * @param <T> the target type of the cast expression
 * @see UnaryExpression
 * @see DoubleConstant
 * @see IntegerConstant
 * @see LongConstant
 */
public class Cast<T> extends UnaryExpression<T> {
	/** Type name constant for floating point (double) casts. */
	public static final String FP_NAME = "double";
	/** Type name constant for integer casts. */
	public static final String INT_NAME = "int";
	/** Type name constant for long integer casts. */
	public static final String LONG_NAME = "long";

	/** The target type name for this cast operation. */
	private String typeName;

	/**
	 * Constructs a new Cast expression.
	 *
	 * @param type     the Java class representing the target type
	 * @param typeName the string name of the target type (e.g., "int", "double", "long")
	 * @param operand  the expression to be cast
	 * @throws IllegalArgumentException if typeName is null
	 */
	protected Cast(Class<T> type, String typeName, Expression<?> operand) {
		super(type, "(" + typeName + ")", operand);
		this.typeName = typeName;

		if (typeName == null) {
			throw new IllegalArgumentException();
		}
	}

	/**
	 * Returns the target type name for this cast.
	 *
	 * @return the type name string (e.g., "int", "double", "long")
	 */
	public String getTypeName() { return typeName; }

	/** {@inheritDoc} The result is as wide as the type cast to, whatever the operand is. */
	@Override
	protected boolean computeWide() { return isLong(); }

	/**
	 * Returns the cast operator string for the target language.
	 * <p>
	 * If the cast is to "double" but the language precision is not FP64,
	 * this returns "(float)" instead of "(double)" to match the target precision.
	 * </p>
	 *
	 * @param lang the language operations context
	 * @return the cast operator string including parentheses
	 */
	@Override
	protected String getOperator(LanguageOperations lang) {
		if (FP_NAME.equals(getTypeName()) && lang.getPrecision() != Precision.FP64) {
			return "(float)";
		}

		return "(" + getTypeName() + ")";
	}

	/**
	 * Attempts to compute the integer value of this cast expression.
	 * <p>
	 * If the child expression has a known integer value, returns it directly.
	 * If this is an integer cast and the child has a known double value,
	 * performs the conversion and returns the result.
	 * </p>
	 *
	 * @return an OptionalInt containing the integer value if computable, otherwise empty
	 */
	@Override
	public OptionalInt intValue() {
		OptionalInt i = getChildren().get(0).intValue();
		if (i.isPresent()) return i;
		if (getType() == Integer.class) {
			OptionalDouble d = getChildren().get(0).doubleValue();
			if (d.isPresent()) return OptionalInt.of((int) d.getAsDouble());
		}
		return super.intValue();
	}

	/**
	 * Attempts to compute the long value of this cast expression.
	 * <p>
	 * If this is a long cast and the child has a known double value,
	 * performs the conversion and returns the result.
	 * </p>
	 *
	 * @return an OptionalLong containing the long value if computable, otherwise empty
	 */
	@Override
	public OptionalLong longValue() {
		OptionalLong l = super.longValue();
		if (l.isPresent()) return l;

		if (getType() == Long.class) {
			OptionalDouble d = getChildren().get(0).doubleValue();
			if (d.isPresent()) return OptionalLong.of((long) d.getAsDouble());
		}

		return l;
	}

	/**
	 * Attempts to compute the double value of this cast expression.
	 * <p>
	 * First attempts to get the long value (which may involve conversion),
	 * then falls back to the child's double value if this is a double cast.
	 * </p>
	 *
	 * @return an OptionalDouble containing the double value if computable, otherwise empty
	 */
	@Override
	public OptionalDouble doubleValue() {
		OptionalLong l = longValue();
		if (l.isPresent()) return OptionalDouble.of(l.getAsLong());

		if (getType() == Double.class) {
			OptionalDouble d = getChildren().get(0).doubleValue();
			if (d.isPresent()) return d;
		}

		return super.doubleValue();
	}

	/**
	 * Determines if this cast expression represents a constant value given the provided index values.
	 * <p>
	 * Delegates to the child expression since a cast of a constant is still a constant.
	 * </p>
	 *
	 * @param values the index values context
	 * @return true if the child expression is a constant value
	 */
	@Override
	public boolean isValue(IndexValues values) {
		return getChildren().get(0).isValue(values);
	}

	/**
	 * Returns the kernel series representation of this cast expression.
	 * <p>
	 * Delegates to the child expression since the cast does not change
	 * the kernel iteration structure.
	 * </p>
	 *
	 * @return the kernel series of the child expression
	 */
	@Override
	public KernelSeries kernelSeries() {
		return getChildren().get(0).kernelSeries();
	}

	/**
	 * Computes the numeric value of this cast expression given specific index values.
	 * <p>
	 * Evaluates the child expression and applies the appropriate type conversion
	 * based on the target type name.
	 * </p>
	 *
	 * @param indexValues the index values to use for evaluation
	 * @return the computed value as an Integer for "int" casts, a Long for "long"
	 *         casts (truncated toward zero), Double otherwise
	 */
	@Override
	public Number computeValue(IndexValues indexValues) {
		double v = getChildren().get(0).value(indexValues).doubleValue();

		if (typeName.equals(INT_NAME)) {
			return Integer.valueOf((int) v);
		} else if (typeName.equals(LONG_NAME)) {
			return Long.valueOf((long) v);
		} else {
			return Double.valueOf(v);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A cast between integer types leaves a progression unchanged; a cast involving
	 * floating point establishes nothing.</p>
	 */
	@Override
	public ArithmeticIndexSequence arithmeticSequence(Index index, long len) {
		if (isFP() || getChildren().get(0).isFP()) return null;

		return getChildren().get(0).arithmeticSequence(index, len);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Bounds are integers, so an integer upper bound of the operand is at least the ceiling
	 * of every operand value, which is at least that value truncated toward zero. The operand
	 * bound therefore holds for a cast to {@code long}, and for a narrowing to {@code int} that
	 * cannot overflow; a cast to floating point rounds it outward to a representable value.</p>
	 */
	@Override
	protected OptionalLong computeUpperBound(KernelStructureContext context) {
		return castBound(getChildren().get(0).upperBound(context), true, context);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The mirror of {@link #computeUpperBound(KernelStructureContext)}: an integer lower bound
	 * of the operand is at most the floor of every operand value, and so at most that value
	 * truncated toward zero.</p>
	 */
	@Override
	protected OptionalLong computeLowerBound(KernelStructureContext context) {
		return castBound(getChildren().get(0).lowerBound(context), false, context);
	}

	/**
	 * Returns the given operand bound as a bound of this cast.
	 *
	 * <p>A narrowing to {@code int} of an operand that may leave the {@code int} range wraps
	 * (or is undefined) in generated code, so an out-of-range operand value can land anywhere
	 * in the {@code int} range. Such a cast therefore reports a bound only when both operand
	 * bounds are known and inside the {@code int} range; otherwise neither bound is sound and
	 * the result is empty. A cast to floating point rounds the operand bound outward to a
	 * representable value (see {@link #floatingPointBound(OptionalLong, boolean)}). Every other
	 * cast reports the operand bound unchanged.</p>
	 *
	 * @param bound   a bound of the operand
	 * @param isUpper true if the bound is an upper bound, false if it is a lower bound
	 * @param context the kernel structure context used to read the other operand bound
	 * @return the corresponding bound of this cast
	 */
	private OptionalLong castBound(OptionalLong bound, boolean isUpper, KernelStructureContext context) {
		if (FP_NAME.equals(typeName)) return floatingPointBound(bound, isUpper);
		if (!INT_NAME.equals(typeName)) return bound;

		Expression<?> operand = getChildren().get(0);
		OptionalLong upper = operand.upperBound(context);
		OptionalLong lower = operand.lowerBound(context);
		if (upper.isEmpty() || lower.isEmpty()
				|| upper.getAsLong() > Integer.MAX_VALUE || lower.getAsLong() < Integer.MIN_VALUE) {
			return OptionalLong.empty();
		}

		return bound;
	}

	/**
	 * Returns the given operand bound as a bound of a cast to floating point.
	 *
	 * <p>A cast to floating point rounds an operand value to the nearest representable value,
	 * which can lie beyond an operand bound that is not itself representable: under FP32 the
	 * cast renders as {@code float}, so an operand bounded by {@code 2^24 + 1} can become
	 * {@code 2^24 + 2}, and {@link Long#MAX_VALUE} becomes {@code 2^63} even in double precision.
	 * Rounding is monotonic, so the smallest {@code float} not below an upper bound (the largest
	 * not above a lower bound) bounds every cast value in both precisions, since every
	 * {@code float} is also a {@code double}. When that value does not fit in a {@code long}
	 * no bound is reported.</p>
	 *
	 * @param bound a bound of the operand
	 * @param upper true if the bound is an upper bound, false if it is a lower bound
	 * @return the bound rounded outward to a {@code float}, or empty if it does not fit in a {@code long}
	 */
	private static OptionalLong floatingPointBound(OptionalLong bound, boolean upper) {
		if (bound.isEmpty()) return bound;

		long b = bound.getAsLong();
		float f = (float) b;
		if (upper) {
			if (f < 0x1p63f && (long) f < b) f = Math.nextUp(f);
			if (f >= 0x1p63f) return OptionalLong.empty();
		} else if ((long) f > b) {
			// f is above b, so it is above Long.MIN_VALUE and the next float down still fits
			f = Math.nextDown(f);
		}

		return OptionalLong.of((long) f);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A cast to floating point preserves the value, so its derivative is the derivative of the
	 * operand. A cast to {@code int} or {@code long} truncates, which is piecewise constant, so its
	 * derivative is zero everywhere it is differentiable.</p>
	 */
	@Override
	public CollectionExpression<?> delta(CollectionExpression<?> target) {
		if (FP_NAME.equals(typeName)) {
			return getChildren().get(0).delta(target);
		}

		return constantZero(target.getShape());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A cast to {@code int} or {@code long} truncates each value toward zero,
	 * matching the narrowing {@link #computeValue(IndexValues)} performs via
	 * {@code (int) v} / {@code (long) v}; any other target type leaves the values
	 * unchanged, since {@link IndexRange} values are already {@code double}.
	 * A truncated {@code long} is routed through {@link IndexRange#exact(long)},
	 * so a magnitude beyond {@link IndexRange#MAX_EXACT} raises
	 * {@link IndexRange.InexactValueException} and the caller falls back to
	 * point evaluation rather than producing a rounded result; an {@code int}
	 * always fits and needs no such check.</p>
	 */
	@Override
	protected double[] computeValues(IndexRange range) {
		double[] c = getChildren().get(0).values(range);
		double[] out = new double[range.getLength()];

		if (typeName.equals(INT_NAME)) {
			for (int i = 0; i < out.length; i++) {
				out[i] = (int) c[i];
			}
		} else if (typeName.equals(LONG_NAME)) {
			for (int i = 0; i < out.length; i++) {
				out[i] = IndexRange.exact((long) c[i]);
			}
		} else {
			System.arraycopy(c, 0, out, 0, out.length);
		}

		return out;
	}

	/**
	 * Evaluates this cast operation on the provided child values.
	 * <p>
	 * Applies the type conversion based on the target type name.
	 * </p>
	 *
	 * @param children the child expression values (expects exactly one)
	 * @return the converted value as an Integer for "int" casts, a Long for "long"
	 *         casts (truncated toward zero), Double otherwise
	 */
	@Override
	public Number evaluate(Number... children) {
		if (typeName.equals(INT_NAME)) {
			return Integer.valueOf(children[0].intValue());
		} else if (typeName.equals(LONG_NAME)) {
			return Long.valueOf(children[0].longValue());
		} else {
			return Double.valueOf(children[0].doubleValue());
		}
	}

	/**
	 * Creates a new Cast expression with the specified children.
	 *
	 * @param children the new child expressions (must contain exactly one element)
	 * @return a new Cast expression with the same type and type name
	 * @throws UnsupportedOperationException if children does not contain exactly one element
	 */
	@Override
	public Expression<T> recreate(List children) {
		if (children.size() != 1) throw new UnsupportedOperationException();
		return Cast.of(getType(), typeName, (Expression) children.get(0));
	}

	/**
	 * Factory method to create a Cast expression with constant folding optimization.
	 * <p>
	 * If the input value has a known double value, the cast is performed at compile time
	 * and an appropriate constant expression is returned:
	 * <ul>
	 *   <li>{@code FP_NAME} ("double") - returns a {@link DoubleConstant}</li>
	 *   <li>{@code LONG_NAME} ("long") - returns a {@link LongConstant}</li>
	 *   <li>{@code INT_NAME} ("int") - returns an {@link IntegerConstant}</li>
	 * </ul>
	 * </p>
	 * <p>
	 * If the input is already a Cast expression whose removal does not change the result
	 * (see {@link #isFlattenedBy(String)}), the nested cast is flattened by casting its
	 * operand directly.
	 * </p>
	 *
	 * @param <T>      the target type of the cast
	 * @param type     the Java class representing the target type
	 * @param typeName the string name of the target type
	 * @param value    the expression to cast
	 * @return an optimized expression representing the cast result
	 * @throws ArithmeticException if the value overflows the target type range
	 */
	public static <T> Expression<T> of(Class<T> type, String typeName, Expression<?> value) {
		OptionalDouble d = value.doubleValue();

		if (d.isPresent()) {
			switch (typeName) {
				case Cast.FP_NAME:
					return (Expression) new DoubleConstant(d.getAsDouble());
				case Cast.LONG_NAME:
					if (d.getAsDouble() > Long.MAX_VALUE || d.getAsDouble() < Long.MIN_VALUE) {
						throw new ArithmeticException(String.valueOf(d.getAsDouble()));
					}

					return (Expression) new LongConstant((long) d.getAsDouble());
				case Cast.INT_NAME:
					if (d.getAsDouble() > Integer.MAX_VALUE || d.getAsDouble() < Integer.MIN_VALUE) {
						throw new ArithmeticException(String.valueOf(d.getAsDouble()));
					}

					return (Expression) new IntegerConstant((int) d.getAsDouble());
			}
		}

		if (value instanceof Cast && ((Cast<?>) value).isFlattenedBy(typeName)) {
			return Cast.of(type, typeName, value.getChildren().get(0));
		}

		return new Cast<>(type, typeName, value);
	}

	/**
	 * Returns whether casting this cast to the given type is the same as casting its operand
	 * to that type directly, so the nested cast may be removed.
	 *
	 * <p>That holds when this cast is to floating point (which preserves the operand value),
	 * when both casts have the same target, and when this cast is to {@code long} and the outer
	 * cast narrows further to {@code int}. It does not hold when this cast truncates and the outer
	 * cast widens: {@code (double) (int) x} discards the fraction of {@code x} that
	 * {@code (double) x} keeps, and {@code (long) (int) x} wraps where {@code (long) x} does not.</p>
	 *
	 * @param outerTypeName the target type name of the enclosing cast
	 * @return true if the enclosing cast may be applied to this cast's operand instead
	 */
	protected boolean isFlattenedBy(String outerTypeName) {
		return FP_NAME.equals(typeName) || typeName.equals(outerTypeName)
				|| (LONG_NAME.equals(typeName) && INT_NAME.equals(outerTypeName));
	}
}
