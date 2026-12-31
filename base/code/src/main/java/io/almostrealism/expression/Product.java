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

import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.ConstantCollectionExpression;
import io.almostrealism.sequence.ArithmeticIndexSequence;
import io.almostrealism.sequence.Index;
import io.almostrealism.sequence.IndexRange;
import io.almostrealism.sequence.IndexValues;
import io.almostrealism.sequence.KernelSeries;
import io.almostrealism.kernel.KernelStructureContext;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A multiplication expression that computes the product of two or more sub-expressions.
 *
 * <p>Generates code of the form {@code a * b * c}. Various simplification passes are
 * applied during construction and via the static factory methods, including zero
 * detection, constant extraction, minus detection, and Mask promotion.</p>
 *
 * @param <T> the numeric result type
 */
public class Product<T extends Number> extends NAryExpression<T> {
	/**
	 * When {@code true}, detects a leading {@code -1} constant factor and converts it
	 * to a {@link Negation} expression during simplification.
	 */
	public static final boolean enableMinusDetection = true;

	/**
	 * When {@code true}, constant factors are extracted and combined into a single
	 * leading constant during simplification.
	 */
	public static boolean enableConstantExtraction = true;

	/**
	 * When {@code true}, throws an {@link IllegalArgumentException} if all operands
	 * are constant (a product of only constants should be folded rather than kept).
	 */
	public static final boolean enableConstantExtractionValidation = false;

	/**
	 * When {@code true}, operands are put in the order {@link NAryExpression#combinationOrder(List,
	 * boolean)} gives: integer operands in the canonical operand order, so that an integer product
	 * of the same operands always generates the same code, and floating-point operands in the
	 * order they were written in.
	 */
	public static final boolean enableSort = true;

	/**
	 * Constructs a product from a list of numeric expressions, inferring the result type.
	 *
	 * @param values the operand expressions to multiply together
	 */
	protected Product(List<Expression<? extends Number>> values) {
		this((Class<T>) promotedType(values), (List) values);
	}

	/**
	 * Constructs a product with an explicit result type and operand list.
	 *
	 * @param type   the numeric result type
	 * @param values the operand expressions to multiply together
	 */
	private Product(Class<T> type, List<Expression<T>> values) {
		super(type, "*", (List) values);

		if (enableConstantExtractionValidation &&
				values.stream().filter(v -> !v.doubleValue().isPresent()).count() == 0) {
			throw new IllegalArgumentException("Attempting to create a Product with all constant values");
		}
	}

	@Override
	public Expression withIndex(Index index, Expression<?> e) {
		Expression<T> result = super.withIndex(index, e);
		if (!(result instanceof Product)) return result;

		if (result.getType() == Long.class && result.getChildren().stream().allMatch(v -> v.longValue().isPresent())) {
			return new LongConstant(result.getChildren().stream()
					.mapToLong(v -> v.longValue().getAsLong()).reduce(1L, (a, b) -> a * b));
		}

		if (result.getChildren().stream().allMatch(v -> v.doubleValue().isPresent())) {
			double r = result.getChildren().stream()
					.mapToDouble(v -> v.doubleValue().getAsDouble()).reduce(1.0, (a, b) -> a * b);
			return result.getType() == Integer.class ? new IntegerConstant((int) r) : new DoubleConstant(r);
		}

		return result;
	}

	@Override
	public KernelSeries kernelSeries() {
		List<KernelSeries> children =
				getChildren().stream().map(e -> e.kernelSeries()).collect(Collectors.toList());

		if (children.stream().anyMatch(k -> !k.getPeriod().isPresent())) {
			// If any of the children are not periodic, then the product cannot be periodic
			return KernelSeries.product(children);
		} else {
			// If all of the children are periodic, just return the one with the largest period
			return children.stream()
					.max(Comparator.comparing(k -> k.getPeriod().getAsInt()))
					.get();
		}
	}

	@Override
	protected OptionalLong computeUpperBound(KernelStructureContext context) {
		List<OptionalLong> values = getChildren().stream()
				.map(e -> e.upperBound(context)).filter(o -> o.isPresent())
				.collect(Collectors.toList());
		if (values.size() != getChildren().size()) return OptionalLong.empty();

		long v;

		try {
			v = 1L;
			for (OptionalLong o : values) {
				v = Math.multiplyExact(v, o.getAsLong());
			}
		} catch (ArithmeticException e) {
			// If the product of the upper bounds overflows, the bound is unknown
			// rather than a silently wrapped, incorrect value
			return OptionalLong.empty();
		}

		// Some of the children may have negative upper bounds, but that does not
		// guarantee that the resulting product will have a negative upper bound
		return OptionalLong.of(Math.abs(v));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>When no factor can be negative the lower bound is the product of the factors'
	 * lower bounds. Otherwise the product is bounded by interval arithmetic over every
	 * factor's lower and upper bound, so a factor with a non-negative lower bound
	 * multiplied by a negative constant is correctly reported as possibly negative
	 * rather than as bounded below by zero.</p>
	 */
	@Override
	protected OptionalLong computeLowerBound(KernelStructureContext context) {
		List<OptionalLong> lower = getChildren().stream()
				.map(e -> e.lowerBound(context)).filter(o -> o.isPresent())
				.collect(Collectors.toList());
		if (lower.size() != getChildren().size()) return OptionalLong.empty();

		if (getChildren().stream().noneMatch(Expression::isPossiblyNegative)) {
			try {
				long v = 1L;
				for (OptionalLong o : lower) {
					v = Math.multiplyExact(v, o.getAsLong());
				}
				return OptionalLong.of(v);
			} catch (ArithmeticException e) {
				return OptionalLong.empty();
			}
		}

		List<OptionalLong> upper = getChildren().stream()
				.map(e -> e.upperBound(context)).filter(o -> o.isPresent())
				.collect(Collectors.toList());
		if (upper.size() != getChildren().size()) return OptionalLong.empty();

		long lo = 1;
		long hi = 1;

		try {
			for (int i = 0; i < lower.size(); i++) {
				long l = lower.get(i).getAsLong();
				long h = upper.get(i).getAsLong();
				long a = Math.multiplyExact(lo, l);
				long b = Math.multiplyExact(lo, h);
				long c = Math.multiplyExact(hi, l);
				long d = Math.multiplyExact(hi, h);
				lo = Math.min(Math.min(a, b), Math.min(c, d));
				hi = Math.max(Math.max(a, b), Math.max(c, d));
			}
		} catch (ArithmeticException e) {
			// If the interval arithmetic overflows, the bound is unknown rather
			// than a silently wrapped, incorrect value
			return OptionalLong.empty();
		}

		return OptionalLong.of(lo);
	}

	@Override
	public Optional<Boolean> isMultiple(Expression<?> e) {
		if (isFP() || e.isFP()) return Optional.empty();

		if (getChildren().stream()
				.anyMatch(c -> c.isMultiple(e).orElse(false))) {
			return Optional.of(true);
		}

		return Optional.empty();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A product is a multiple of the product of its constant factors. They are multiplied
	 * together with overflow checking; an overflowing accumulation, or one whose magnitude
	 * does not fit in a {@code long}, reports 1 (no known factor) rather than a silently
	 * wrapped, incorrect value that a caller would otherwise trust.</p>
	 */
	@Override
	public long constantIntegerFactor() {
		long factor = 1;

		try {
			for (Expression<?> child : getChildren()) {
				factor = Math.multiplyExact(factor, child.longValue().orElse(1));
			}

			return Math.absExact(factor);
		} catch (ArithmeticException e) {
			return 1;
		}
	}

	@Override
	public Number computeValue(IndexValues indexValues) {
		List<Number> values = getChildren().stream()
				.map(e -> e.value(indexValues))
				.collect(Collectors.toList());

		if (isFP()) {
			return values.stream().mapToDouble(Number::doubleValue).reduce(1.0, (a, b) -> a * b);
		} else {
			long l = values.stream().mapToLong(Number::longValue).reduce(1, (a, b) -> a * b);
			if (getType() == Integer.class && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE)
				return (int) l;

			return l;
		}
	}

	@Override
	public Number evaluate(Number... children) {
		double value = children[0].doubleValue();
		for (int i = 1; i < children.length; i++) {
			value = value * children[i].doubleValue();
		}

		return isFP() ? value : (long) value;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The integer branch accumulates in {@code long} exactly as {@link #computeValue(IndexValues)}
	 * does, including its unguarded overflow behavior, so the two paths agree even when a
	 * product of factors exceeds the {@code long} range.</p>
	 */
	@Override
	protected double[] computeValues(IndexRange range) {
		double[][] c = range.values(getChildren());
		double[] out = new double[range.getLength()];

		if (isFP()) {
			for (int i = 0; i < out.length; i++) {
				double v = 1.0;
				for (int j = 0; j < c.length; j++) v *= c[j][i];
				out[i] = v;
			}
		} else {
			for (int i = 0; i < out.length; i++) {
				long l = 1;
				for (int j = 0; j < c.length; j++) l *= (long) c[j][i];
				out[i] = IndexRange.exact(l);
			}
		}

		return out;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An integer product follows a progression when at most one factor is not a
	 * constant and that factor follows one; the constants scale it. The constant
	 * factors are multiplied together with overflow checking, since an overflowing
	 * accumulation would otherwise scale the progression by a silently wrapped,
	 * incorrect value.</p>
	 */
	@Override
	public ArithmeticIndexSequence arithmeticSequence(Index index, long len) {
		if (isFP()) return null;

		long constant = 1;
		ArithmeticIndexSequence variable = null;

		for (Expression<?> child : getChildren()) {
			OptionalLong c = child.longValue();

			if (c.isPresent()) {
				try {
					constant = Math.multiplyExact(constant, c.getAsLong());
				} catch (ArithmeticException e) {
					return null;
				}
			} else if (variable != null) {
				return null;
			} else {
				variable = child.arithmeticSequence(index, len);
				if (variable == null) return null;
			}
		}

		if (variable == null) return new ArithmeticIndexSequence(constant, 0, 1, len, len);
		return variable.scaled(constant);
	}

	@Override
	public Expression<T> recreate(List<Expression<?>> children) {
		return (Expression) Product.of(children.toArray(new Expression[0]));
	}

	/**
	 * Multiplication is associative and commutative, so factors may be grouped whenever
	 * they are all multiplied in the arithmetic of the product itself.
	 *
	 * @return {@code true} if every factor has the type of this product
	 */
	@Override
	public boolean isOperandGroupable() {
		return hasUniformOperandType();
	}

	@Override
	public CollectionExpression<?> delta(CollectionExpression<?> target) {
		List<Expression<?>> operands = getChildren();
		List<CollectionExpression<?>> sum = new ArrayList<>();

		for (int i = 0; i < operands.size(); i++) {
			List<CollectionExpression<?>> product = new ArrayList<>();

			for (int j = 0; j < operands.size(); j++) {
				CollectionExpression<?> op = i == j ? operands.get(j).delta(target) :
						new ConstantCollectionExpression(target.getShape(), operands.get(j));
				product.add(op);
			}

			sum.add(product(target.getShape(), product));
		}

		CollectionExpression<?> result;

		if (sum.isEmpty()) {
			result = constantZero(target.getShape());
		} else if (sum.size() == 1) {
			result = sum.get(0);
		} else {
			result = sum(target.getShape(), sum);
		}

		return deltaUnlessTarget(target, result);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A floating-point product is flattened in place: each nested product is replaced by its
	 * own factors at the position it occupied, so the factors keep the order they were written
	 * in (see {@link NAryExpression#combinationOrder(List, boolean)}). An integer product lists
	 * the factors of its nested products first, since integer multiplication gives the same
	 * value in any order.</p>
	 */
	@Override
	public List<Expression<?>> flatten() {
		List<Expression<?>> flat = super.flatten();
		if (isFP()) return mergeOperands(Product.class, flat);

		List<Expression<?>> terms = flat.stream()
				.filter(e -> e instanceof Product)
				.flatMap(e -> e.getChildren().stream())
				.collect(Collectors.toList());

		if (terms.size() == 0) return flat;

		List<Expression<?>> children = new ArrayList<>();
		children.addAll(terms);
		children.addAll(flat.stream()
				.filter(e -> !(e instanceof Product))
				.collect(Collectors.toList()));


		return children;
	}

	/**
	 * Creates and post-processes a product expression.
	 *
	 * @param values the operand expressions to multiply together
	 * @return a simplified or constant-folded expression
	 */
	public static Expression<?> of(Expression<?>... values) {
		return create(values).process();
	}

	/**
	 * Creates a product expression, applying zero-detection, constant-folding, and
	 * Mask-promotion before returning the result.
	 *
	 * <p>A factor that is itself a product is merged into the product being created (see
	 * {@link NAryExpression#createMerged(Class, List, java.util.function.Function)}), so a
	 * product never has a product of the same arithmetic and width as a factor and the
	 * constants of both are folded together. The merge follows the rewrites that recognize
	 * a two-factor form, such as a negation, so those still see the factors as they were
	 * given.</p>
	 *
	 * <p>An integer constant times an {@link ArithmeticGenerator}, or times the quotient that one
	 * scales (see {@link Quotient#generator(long)}), is a generator.</p>
	 *
	 * @param values the operand expressions to multiply together
	 * @return the simplified expression or a new {@link Product}
	 * @throws IllegalArgumentException if no operands are provided
	 */
	protected static Expression<?> create(Expression<?>... values) {
		if (values.length == 0) throw new IllegalArgumentException();
		if (values.length == 1) return values[0];

		if (Stream.of(values).anyMatch(e -> e.intValue().orElse(-1) == 0)) {
			return new IntegerConstant(0);
		}

		Optional<Mask> mask = Stream.of(values)
				.filter(e -> e instanceof Mask)
				.map(e -> (Mask) e)
				.findFirst();

		if (mask.isPresent()) {
			List<Expression> operands = Stream.of(values)
					.map(e -> e == mask.get() ? mask.get().getMaskedValue() : e)
					.collect(Collectors.toList());
			return mask.get().withMaskedValue(Product.of(operands.toArray(new Expression[0])));
		}

		double constant = 1.0;
		List<Expression> operands;

		boolean fp = false;

		if (enableConstantExtraction) {
			operands = new ArrayList<>();

			// Integer constants are also accumulated in long, since a double
			// holds a product exactly only up to 2^53; overflow wraps, as it
			// does in computeValue and withIndex
			long exact = 1;
			boolean exactValid = true;

			e: for (Expression e : values) {
				if (e.isFP()) fp = true;
				if (e.longValue().orElse(-1) == 1) continue e;

				OptionalDouble d = e.doubleValue();

				if (d.isPresent()) {
					constant *= d.getAsDouble();

					OptionalLong l = e.longValue();
					if (exactValid && l.isPresent() && !e.isFP()) {
						exact *= l.getAsLong();
					} else {
						exactValid = false;
					}
				} else {
					operands.add(e);
				}
			}

			if (!fp && exactValid) {
				if (exact != 1) operands.add(ExpressionFeatures.getInstance().e(exact));
			} else if (constant != 1.0) {
				Expression c = fp ? new DoubleConstant(constant) : ExpressionFeatures.getInstance().e((long) constant);
				operands.add(c);
			}
		} else {
			fp = Stream.of(values).anyMatch(Expression::isFP);
			operands = combinationOrder(Stream.of(values)
					.filter(e -> e.intValue().orElse(-1) != 1)
					.collect(Collectors.toList()), fp);
		}

		if (operands.isEmpty()) return new IntegerConstant(1);
		if (operands.size() == 1) return operands.get(0);
		if (enableMinusDetection && operands.size() == 2) {
			if (operands.get(0).doubleValue().orElse(0.0) == -1.0) {
				return Minus.of(operands.get(1));
			} else if (operands.get(1).doubleValue().orElse(0.0) == -1.0) {
				return Minus.of(operands.get(0));
			}
		}

		Expression<?> merged = createMerged(Product.class, (List) operands, Product::create);
		if (merged != null) return merged;

		if (enableSort)
			operands = combinationOrder(operands, fp);

		if (!fp && operands.size() == 2 && operands.get(1).longValue().isPresent()) {
			if (operands.get(0) instanceof ArithmeticGenerator) {
				return ((ArithmeticGenerator<?>) operands.get(0)).multiply(operands.get(1));
			} else if (operands.get(0) instanceof Quotient) {
				Expression<?> generator = ((Quotient<?>) operands.get(0)).generator(operands.get(1).longValue().getAsLong());
				if (generator != null) return generator;
			}
		}

		return fp ? new Product(Double.class, operands) : new Product(operands);
	}
}
