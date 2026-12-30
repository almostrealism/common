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
import io.almostrealism.sequence.ArithmeticIndexSequence;
import io.almostrealism.sequence.DefaultIndex;
import io.almostrealism.sequence.Index;
import io.almostrealism.sequence.IndexRange;
import io.almostrealism.sequence.IndexSequence;
import io.almostrealism.sequence.IndexValues;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.sequence.KernelSeries;
import io.almostrealism.kernel.KernelStructureContext;
import org.almostrealism.io.Console;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Queue;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * An addition expression that computes the sum of two or more sub-expressions.
 *
 * <p>Generates code of the form {@code a + b + c}. Multiple simplification passes are
 * applied during factory construction including zero-pruning, constant folding, opposite-term
 * cancellation, coefficient extraction, and mod-pattern detection. The static flags on this
 * class control which passes are active.</p>
 *
 * @param <T> the numeric result type
 */
public class Sum<T extends Number> extends NAryExpression<T> {
	/**
	 * When {@code true}, a {@link Sum} all of whose children are
	 * {@link Expression#isSingleIndexMasked() single-index masked} is rewritten by the
	 * active {@link io.almostrealism.kernel.KernelTraversalProvider} during
	 * {@link #simplify(KernelStructureContext, int)}. This collapses a wide sparse-Jacobian
	 * sum (the shape produced by subset/concat/product gradient deltas) into a single
	 * precomputed lookup, preventing the inlined expression from exploding in size.
	 *
	 * <p>When {@code false}, that same case throws {@link UnsupportedOperationException}
	 * rather than falling through, so reordering is treated as required wherever it applies.</p>
	 */
	public static boolean enableGenerateReordering = true;

	/**
	 * When {@code true}, a repeated sum (i.e. {@code a + a}) is always flattened to
	 * {@code 2 * a} regardless of whether the addend is a constant.
	 */
	public static boolean enableFlattenRepeatedSumAlways = false;

	/**
	 * When {@code true}, a repeated sum is flattened only when one of the operands
	 * is a known constant.
	 */
	public static boolean enableFlattenRepeatedSumConstants = true;

	/**
	 * Maximum tree depth allowed for the opposite-term cancellation check
	 * ({@code a + (-a) = 0}).
	 */
	public static int maxOppositeDetectionDepth = 10;

	/**
	 * Maximum number of children considered during the distinct-expression coefficient
	 * extraction pass.
	 */
	public static int maxDistinctDetectionWidth = 8;

	/**
	 * Maximum number of children considered during the coefficient-extraction
	 * simplification pass.
	 */
	public static int maxCoefficientExtractionWidth = 8;

	/**
	 * Constructs a sum expression from a list of numeric operands.
	 *
	 * @param values the operands; must not contain zero-valued expressions
	 * @throws IllegalArgumentException if any operand has a statically known value of zero
	 */
	protected Sum(List<Expression<? extends Number>> values) {
		super((Class<T>) promotedType(values), "+", (List) values);

		if (values.stream().anyMatch(i -> i.doubleValue().orElse(1.0) == 0.0)) {
			throw new IllegalArgumentException("Sum cannot contain zero");
		}
	}

	/**
	 * Constructs a sum expression from a varargs array of numeric operands.
	 *
	 * @param values the operands
	 */
	protected Sum(Expression<? extends Number>... values) {
		super((Class<T>) promotedType(List.of(values)), "+", values);
	}

	@Override
	public Expression withIndex(Index index, Expression<?> e) {
		Expression<T> result = super.withIndex(index, e);
		if (!(result instanceof Sum)) return result;

		if (result.getType() == Long.class && result.getChildren().stream().allMatch(v -> v.longValue().isPresent())) {
			return new LongConstant(result.getChildren().stream()
					.mapToLong(v -> v.longValue().getAsLong()).reduce(0L, Long::sum));
		}

		if (result.getChildren().stream().allMatch(v -> v.doubleValue().isPresent())) {
			double r = result.getChildren().stream()
					.mapToDouble(v -> v.doubleValue().getAsDouble()).reduce(0.0, (a, b) -> a + b);
			return result.getType() == Integer.class ? new IntegerConstant((int) r) : new DoubleConstant(r);
		}

		return result;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A sum is answered by the largest domain among its terms, provided that domain
	 * contains the domains of all the other terms; otherwise the domain is not determined.</p>
	 */
	@Override
	public Optional<IndexSequence> getIndexOptions(Index index) {
		List<IndexSequence> optionValues = new ArrayList<>();

		for (Expression<?> child : getChildren()) {
			Optional<IndexSequence> o = child.getIndexOptions(index);
			if (o.isEmpty()) return Optional.empty();
			if (!o.get().isEmpty()) optionValues.add(o.get());
		}

		if (optionValues.isEmpty())
			return Optional.of(ArithmeticIndexSequence.range(0));

		IndexSequence largest = Collections.max(optionValues, Comparator.comparingLong(IndexSequence::distinctCount));
		boolean allContained = optionValues.stream().allMatch(largest::containsAll);
		return allContained ? Optional.of(largest) : Optional.empty();
	}

	/** {@inheritDoc} Returns the operands of this sum. */
	@Override
	public List<Expression<?>> getTerms() {
		return getChildren();
	}

	@Override
	protected OptionalLong computeUpperBound(KernelStructureContext context) {
		List<OptionalLong> values = getChildren().stream()
				.map(e -> e.upperBound(context)).filter(o -> o.isPresent())
				.collect(Collectors.toList());
		if (values.size() != getChildren().size())
			return OptionalLong.empty();
		return OptionalLong.of(values.stream().map(o -> o.getAsLong()).reduce(0L, (a, b) -> a + b));
	}

	@Override
	protected OptionalLong computeLowerBound(KernelStructureContext context) {
		List<OptionalLong> values = getChildren().stream()
				.map(e -> e.lowerBound(context)).filter(o -> o.isPresent())
				.collect(Collectors.toList());
		if (values.size() != getChildren().size())
			return OptionalLong.empty();
		return OptionalLong.of(values.stream().map(o -> o.getAsLong()).reduce(0L, (a, b) -> a + b));
	}

	@Override
	public KernelSeries kernelSeries() {
		List<KernelSeries> children =
				getChildren().stream().map(e -> e.kernelSeries()).collect(Collectors.toList());

		if (children.stream().anyMatch(k -> !k.getPeriod().isPresent())) {
			// If any of the children are not periodic, then the sum cannot be periodic
			List<OptionalInt> scales = children.stream()
					.map(k -> k.getScale())
					.filter(o -> o.isPresent())
					.collect(Collectors.toList());
			if (scales.isEmpty()) return KernelSeries.infinite();
			if (scales.size() == 1) return KernelSeries.infinite(scales.get(0).getAsInt());
			return KernelSeries.infinite(scales.stream()
					.max(Comparator.comparing(a -> Integer.valueOf(a.getAsInt())))
					.get().getAsInt());
		} else {
			// If all of the children are periodic, just return a periodic series that is
			// compatible with all of the periods
			return KernelSeries.periodic(children.stream()
					.map(k -> k.getPeriod().getAsInt()).collect(Collectors.toList()));
		}
	}

	@Override
	public Number evaluate(Number... children) {
		double value = children[0].doubleValue();
		for (int i = 1; i < children.length; i++) {
			value = value + children[i].doubleValue();
		}

		return value;
	}

	@Override
	public Expression<T> recreate(List<Expression<?>> children) {
		return Sum.of(children.toArray(new Expression[0]));
	}

	/**
	 * Addition is associative and commutative, so terms may be grouped whenever they are
	 * all added in the arithmetic of the sum itself.
	 *
	 * @return {@code true} if every term has the type of this sum
	 */
	@Override
	public boolean isOperandGroupable() {
		return hasUniformOperandType();
	}

	@Override
	public CollectionExpression<?> delta(CollectionExpression<?> target) {
		CollectionExpression delta = sum(target.getShape(),
				getChildren().stream().map(e -> e.delta(target)).collect(Collectors.toList()));
		return deltaUnlessTarget(target, delta);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A floating-point sum is flattened in place: each nested sum is replaced by its own
	 * terms at the position it occupied, so the terms are added in the order they were written.
	 * An integer sum lists the terms of its nested sums first, since integer addition gives the
	 * same value in any order.</p>
	 */
	@Override
	public List<Expression<?>> flatten() {
		List<Expression<?>> flat = super.flatten();
		if (flat.stream().noneMatch(e -> e instanceof Sum)) return flat;

		List<Expression<?>> children = new ArrayList<>();

		if (isFP()) {
			for (Expression<?> e : flat) {
				if (e instanceof Sum) {
					children.addAll(e.flatten());
				} else {
					children.add(e);
				}
			}

			return children;
		}

		flat.stream()
				.filter(e -> e instanceof Sum)
				.flatMap(e -> e.flatten().stream())
				.forEach(children::add);
		children.addAll(flat.stream()
				.filter(e -> !(e instanceof Sum))
				.collect(Collectors.toList()));
		return children;
	}

	/**
	 * Returns the terms of a sum in the order it adds them.
	 *
	 * <p>Integer addition is associative, so the terms of an integer sum are put in
	 * {@link Expression#depthOrder() depth order}, which gives sums of the same terms one form.
	 * Floating-point addition is not: each partial sum is rounded, so a different order is a
	 * different value. Two sums of the same values whose terms are indexed through differently
	 * shaped expressions (the same element of a fused product read once directly and once
	 * through a repeat, for example) would otherwise be sorted differently and could compare
	 * unequal. Floating-point terms therefore keep the order they were written in.</p>
	 *
	 * <p>A consequence is that floating-point sums have no canonical form: {@code a + b} and
	 * {@code b + a} are different trees, so they are neither shared by the expression cache
	 * nor rendered as the same kernel source.</p>
	 *
	 * @param terms the terms of the sum
	 * @param fp    whether the sum is computed in floating-point arithmetic
	 * @return the terms in the order the sum adds them
	 */
	private static List<Expression<?>> additionOrder(List<Expression<?>> terms, boolean fp) {
		if (fp) return terms;
		return terms.stream().sorted(depthOrder()).collect(Collectors.toList());
	}

	@Override
	public Expression simplify(KernelStructureContext context, int depth) {
		Expression<?> simple = super.simplify(context, depth);
		if (!(simple instanceof Sum)) return simple;

		List<Expression<?>> children = additionOrder(simple.flatten(), simple.isFP());

		if (context.getTraversalProvider() != null &&
				children.stream().allMatch(Expression::isSingleIndexMasked)) {
			long nodes = 1L + children.stream().mapToLong(Expression::countNodes).sum();

			if (context.isReorderingWithinBudget(nodes)) {
				if (enableGenerateReordering) {
					return context.getTraversalProvider()
							.generateReordering(generate(children))
							.populate(this);
				} else {
					throw new UnsupportedOperationException();
				}
			}
			// Over budget: fall through to the inlined sum below, since reordering would
			// cost more compile time than the smaller kernel body saves
		}

		return generate(children).populate(this);
	}

	@Override
	public Number computeValue(IndexValues indexValues) {
		List<Number> values = getChildren().stream()
				.map(e -> e.value(indexValues))
				.collect(Collectors.toList());

		if (isFP()) {
			return values.stream().mapToDouble(Number::doubleValue).reduce(0.0, Double::sum);
		} else {
			long l = values.stream().mapToLong(Number::longValue).reduce(0, Long::sum);
			if (getType() == Integer.class && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE)
				return (int) l;

			return l;
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Accumulates in exact {@code long} arithmetic without narrowing to {@code int},
	 * matching the widening (rather than wraparound) behavior {@link #computeValue(IndexValues)}
	 * falls back to when an {@link Integer} result overflows 32 bits.</p>
	 */
	@Override
	protected double[] computeValues(IndexRange range) {
		double[][] c = range.values(getChildren());
		double[] out = new double[range.getLength()];

		if (isFP()) {
			for (int i = 0; i < out.length; i++) {
				double v = 0.0;
				for (int j = 0; j < c.length; j++) v += c[j][i];
				out[i] = v;
			}
		} else {
			for (int i = 0; i < out.length; i++) {
				long l = 0;
				for (int j = 0; j < c.length; j++) l += (long) c[j][i];
				out[i] = IndexRange.exact(l);
			}
		}

		return out;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An integer sum follows a progression when every term does and the terms
	 * add up under {@link ArithmeticIndexSequence#sumOf(List)}.</p>
	 */
	@Override
	public ArithmeticIndexSequence arithmeticSequence(Index index, long len) {
		List<ArithmeticIndexSequence> terms = arithmeticTerms(index, len);
		return terms == null ? null : ArithmeticIndexSequence.sumOf(terms);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An integer sum reports the progression of each addend.</p>
	 */
	@Override
	public List<ArithmeticIndexSequence> arithmeticTerms(Index index, long len) {
		if (isFP()) return null;

		List<ArithmeticIndexSequence> terms = new ArrayList<>();

		for (Expression<?> child : getChildren()) {
			ArithmeticIndexSequence term = child.arithmeticSequence(index, len);
			if (term == null) return null;
			terms.add(term);
		}

		return terms;
	}

	/**
	 * Decomposes this sum when it has the form {@code k * x + (x % k)} for a positive
	 * integer constant {@code k}, in either operand order.
	 *
	 * @return the decomposition, or empty if this sum does not have that form
	 */
	public Optional<ScaledRemainder> scaledRemainder() {
		if (getChildren().size() != 2) return Optional.empty();

		Expression<?> product = getChildren().stream()
				.filter(e -> e instanceof Product)
				.findFirst().orElse(null);
		if (product == null || product.getChildren().size() != 2) return Optional.empty();

		Expression<?> arg = product.getChildren()
				.stream().filter(e -> e.longValue().isEmpty())
				.findFirst().orElse(null);
		if (arg == null) return Optional.empty();

		long constant = product.getChildren().stream()
				.map(Expression::longValue)
				.filter(OptionalLong::isPresent).findFirst()
				.map(OptionalLong::getAsLong).orElse(-1L);
		if (constant <= 0) return Optional.empty();

		return getChildren().stream()
				.filter(e -> e instanceof Mod)
				.findFirst()
				.filter(mod -> !mod.isFP())
				.filter(mod -> mod.getChildren().get(0).equals(arg))
				.filter(mod -> mod.getChildren().get(1).longValue().orElse(-1) == constant)
				.map(mod -> new ScaledRemainder(arg, constant));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An integer sum of the form {@code k * x + (x % k)} reduces through
	 * {@link ScaledRemainder#modulo(long)} when {@link Mod#enableInnerSumSimplify}
	 * is set.</p>
	 */
	@Override
	protected Optional<Expression<?>> reducedModulo(long m) {
		if (!Mod.enableInnerSumSimplify || isFP()) return Optional.empty();
		return scaledRemainder().map(remainder -> remainder.modulo(m));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A sum is wide when it adds floating-point values and has more than {@code maxTerms}
	 * terms.</p>
	 */
	@Override
	public boolean isWideSum(int maxTerms) {
		return isFP() && getChildren().size() > maxTerms;
	}

	/**
	 * Creates and post-processes a sum expression.
	 *
	 * @param values the operand expressions to add together
	 * @param <T>    the numeric result type
	 * @return a simplified or constant-folded expression
	 */
	public static <T> Expression<T> of(Expression... values) {
		return Sum.<T>create(values).process();
	}

	/**
	 * Checks for a repeated-operand pattern (e.g. {@code a + a}) and, when enabled,
	 * returns an equivalent {@code 2 * a} expression.
	 *
	 * @param values the candidate operands (checked only for pairs)
	 * @param <T>    the numeric result type
	 * @return the simplified expression, or {@code null} if no simplification applies
	 */
	protected static <T> Expression<T> checkRepeated(Expression<?>... values) {
		if (values.length != 2) return null;

		boolean allowed = enableFlattenRepeatedSumAlways;
		if (!allowed && enableFlattenRepeatedSumConstants) {
			allowed = values[1].longValue().isPresent() ||
					(values[0].getChildren().size() == 2 &&
							values[0].getChildren().get(1).longValue().isPresent());
		}

		if (allowed) {
			List<Expression<?>> args = new ArrayList<>();
			boolean containsSum = false;

			if (values[0] instanceof Sum) {
				args.addAll(values[0].getChildren());
				containsSum = true;
			} else {
				args.add(values[0]);
			}

			if (values[1] instanceof Sum) {
				args.addAll(values[1].getChildren());
				containsSum = true;
			} else {
				args.add(values[1]);
			}

			if (containsSum) return create(args.toArray(new Expression[0]));
		}

		return null;
	}

	/**
	 * Creates a sum expression, applying all active simplification passes including
	 * zero-pruning, opposite-term cancellation, constant collection, like-term
	 * combination, and the joining of the places of an integer.
	 *
	 * <p>A term that is itself a sum is merged into the sum being created (see
	 * {@link NAryExpression#createMerged(Class, List, java.util.function.Function)}), so a
	 * sum never has a sum of the same arithmetic and width as a term, and like terms and
	 * constants are combined across what would otherwise be separate levels. The merge
	 * follows the rewrites that recognize a two-term form, so those still see the terms as
	 * they were given.</p>
	 *
	 * <p>Places of one integer are joined, or taken away from it (see {@link #joinPlaces(List)}),
	 * once nested sums are merged and like terms are combined, so they are joined however the
	 * terms are grouped or ordered, and when a place is divided over several terms. A term that
	 * could be joined with either of two others, as {@code x} in {@code x - (x / 3) * 3 - (x / 5) * 5},
	 * is joined with the places that start lowest, here {@code (x / 3) * 3}, whatever the order of
	 * the terms. A nested sum is created before the sum it is merged into, so when it already joins
	 * {@code x} with the other places the form still depends on the grouping; the value does not.
	 * Like terms are combined for the first
	 * {@link #maxCoefficientExtractionWidth} distinct terms only, so in a wider sum a divided place
	 * may stay divided.</p>
	 *
	 * <p>Like terms whose combination would leave the sum narrower than it was, as
	 * {@code 64 * k - 64 * k} for the kernel index {@code k}, are kept as they are when no other
	 * wide term remains (see {@link #isWidthKept(List, List)}); the other like terms of the sum are
	 * still combined.</p>
	 *
	 * @param values the operand expressions to add together
	 * @param <T>    the numeric result type
	 * @return the simplified expression or a new {@link Sum}
	 */
	protected static <T> Expression<T> create(Expression<?>... values) {
		Expression<T> repeated = checkRepeated(values);
		if (repeated != null)
			return repeated;

		double constant = 0.0;
		boolean fp = false;
		List<Expression<?>> operands = new ArrayList<>();

		// Integer constants are also accumulated in long, since a double
		// holds a sum exactly only up to 2^53; overflow wraps, as it
		// does in computeValue and withIndex
		long exact = 0;
		boolean exactValid = true;

		e: for (Expression e : values) {
			if (e.isFP()) fp = true;
			if (e.longValue().orElse(-1) == 0) continue e;

			OptionalDouble d = e.doubleValue();

			if (d.isPresent()) {
				constant += d.getAsDouble();

				OptionalLong l = e.longValue();
				if (exactValid && l.isPresent() && !e.isFP()) {
					exact += l.getAsLong();
				} else {
					exactValid = false;
				}
			} else {
				operands.add(e);
			}
		}

		if (!fp && exactValid) {
			if (exact != 0) operands.add(ExpressionFeatures.getInstance().e(exact));
		} else if (constant != 0.0) {
			Expression c = fp ? new DoubleConstant(constant) : ExpressionFeatures.getInstance().e((long) constant);
			operands.add(c);
		}

		if (operands.size() > 1 && operands.size() < maxDistinctDetectionWidth && operands.stream().distinct().count() == 1) {
			return (Expression) Product.of(operands.get(0), new IntegerConstant(operands.size()));
		}

		i: if (operands.size() == 2) {
			// A sum which contains a value and its opposite can be replaced with zero, unless that narrows it
			if (checkOpposite(operands.get(0), operands.get(1)) && !isWidthDropped(operands, List.of())) {
				return (Expression) new IntegerConstant(0);
			}

			// Detect the presence of an index child
			int index[] = IntStream.range(0, 2).filter(i -> operands.get(i) instanceof DefaultIndex &&
					!(operands.get(i) instanceof KernelIndex)).toArray();
			if (index.length != 1) break i;

			DefaultIndex idx = (DefaultIndex) operands.get(index[0]);
			Expression p = operands.get(index[0] == 0 ? 1 : 0);
			if (!(p instanceof Product)) break i;

			List<Expression> args = p.getChildren();
			if (args.size() != 2) break i;

			index = IntStream.range(0, 2).filter(i -> args.get(i) instanceof Index).toArray();
			if (index.length != 1) break i;

			Expression k = args.get(index[0] == 0 ? 1 : 0);
			OptionalInt v = k.intValue();
			if (!v.isPresent()) break i;

			OptionalLong r = idx.getLimit();
			if (!r.isPresent()) break i;

			if (v.getAsInt() == r.getAsLong()) {
				return (Expression) Index.child((Index) args.get(index[0]), idx);
			}
		}

		Expression<?> merged = createMerged(Sum.class, operands, Sum::create);
		if (merged != null) return (Expression) merged;

		if (operands.size() > 1) {
			// Combine any like terms
			List<Expression<?>> terms = new ArrayList<>(operands);
			List<List<Expression<?>>> groups = new ArrayList<>();
			List<Expression<?>> combinedOperands = new ArrayList<>();

			for (int i = 0; i < maxCoefficientExtractionWidth && !operands.isEmpty(); i++) {
				List<Expression<?>> group = removeLikeTerms(operands);
				combinedOperands.add(combineLikeTerms(group));
				groups.add(group);
			}

			// The combined terms come first, where they were taken from, so a sum wider
			// than the extraction width keeps its order instead of being rotated
			List<Expression<?>> remaining = new ArrayList<>(operands);
			boolean narrowed = isWidthDropped(terms, combinedTerms(groups, combinedOperands, remaining, false));
			operands.clear();
			operands.addAll(combinedTerms(groups, combinedOperands, remaining, narrowed));

			List<Expression<?>> joined = joinPlaces(operands);
			if (joined != null) return create(joined.toArray(new Expression[0]));
		}

		if (operands.isEmpty()) return (Expression) new IntegerConstant(0);
		if (operands.size() == 1) return (Expression) operands.get(0);

		return (Expression) new Sum(additionOrder(operands, fp));
	}

	/**
	 * Removes the first of the given terms, and every other term that differs from it only by a
	 * constant coefficient (see {@link Term#of(Expression)}).
	 *
	 * @param terms the terms of a sum, not empty, from which the like terms are removed
	 * @return the terms that were removed, in their order
	 */
	private static List<Expression<?>> removeLikeTerms(List<Expression<?>> terms) {
		Term first = Term.of(terms.get(0));
		List<Expression<?>> like = new ArrayList<>();
		terms.removeIf(e -> first.isLike(Term.of(e)) && like.add(e));
		return like;
	}

	/**
	 * Returns the sum of like terms as one term.
	 *
	 * @param like terms that differ only by a constant coefficient, not empty
	 * @return the first term with the coefficients of all of them added together
	 */
	private static Expression<?> combineLikeTerms(List<Expression<?>> like) {
		return Term.of(like.get(0)).combine(like.stream().map(Term::of).collect(Collectors.toList()));
	}

	/**
	 * Returns the terms of a sum after its like terms are combined: each group of like terms is
	 * replaced by its combination, which is left out when it is zero, followed by the terms that
	 * were not grouped. When {@code keepWidth} is set, a group whose combination is no longer
	 * {@link Expression#isWide() wide} although its terms were is kept as it is, so the sum stays
	 * as wide as it was (see {@link #isWidthKept(List, List)}) while every other group is still
	 * combined.
	 *
	 * @param groups    the groups of like terms, in the order they were taken from the sum
	 * @param combined  the combination of each group, at the position of that group
	 * @param remaining the terms that are in no group
	 * @param keepWidth whether groups that would narrow the sum are kept uncombined
	 * @return the terms of the sum
	 */
	private static List<Expression<?>> combinedTerms(List<List<Expression<?>>> groups,
													 List<Expression<?>> combined,
													 List<Expression<?>> remaining,
													 boolean keepWidth) {
		List<Expression<?>> result = new ArrayList<>();

		for (int g = 0; g < groups.size(); g++) {
			Expression<?> c = combined.get(g);

			if (keepWidth && isWidthDropped(groups.get(g), List.of(c))) {
				result.addAll(groups.get(g));
			} else if (c.doubleValue().orElse(1.0) != 0.0) {
				result.add(c);
			}
		}

		result.addAll(remaining);
		return result;
	}

	/**
	 * Joins the terms of a sum that hold {@link Places places} of one integer, wherever they are
	 * among the terms and in either order: {@code (x / n) * n + x % n} is {@code x} when
	 * {@code x} is not negative, and so {@code x + (x / n) * -n} is {@code x % n}. With
	 * {@code y % m} for {@code x}, it follows that {@code ((y % m) / n) * n + y % n} is
	 * {@code y % m} when {@code n} divides {@code m}. An index that is separated into a position
	 * and assembled again takes this form, as one term per axis, so two terms are joined at a time
	 * until none are left to join. The lowest places are joined first, since with the units they
	 * give the integer itself, while higher places alone have to be divided again.
	 *
	 * <p>Joined places that are a constant, a sum or a like term of another have to be merged with
	 * the other terms before places that may depend on them are joined. The
	 * {@link #joinSeparatePairs(List, List, Queue) separate pairs} are still joined, and the terms
	 * are then returned for {@link #create(Expression[])} to merge and join the rest.</p>
	 *
	 * <p>Terms are joined only if the sum is still {@link #isWidthKept(List, List) as wide} with
	 * the result in their place, which {@code x % n} for {@code x} does not guarantee.</p>
	 *
	 * <p>The integer that completes higher places may itself be a sum, whose terms are then terms
	 * of this one, since nested sums are merged. It is recognised when all of them are present, as
	 * are the places above a remainder in whatever form dividing the integer gives them.</p>
	 *
	 * @param terms the terms of the sum
	 * @return the terms with those that {@link Places#join(Places) join} replaced by their sums,
	 *         or {@code null} if none do
	 */
	private static List<Expression<?>> joinPlaces(List<Expression<?>> terms) {
		if (terms.size() < 2) return null;

		List<Expression<?>> result = terms;
		List<Places> places = new ArrayList<>();
		terms.forEach(e -> places.add(Places.of(e)));
		Queue<Places[]> pairs = completedPairs(places);

		// These still hold what is replaced, so what they contain is confirmed among the terms
		Set<Expression<?>> unscaled = new HashSet<>();
		Set<Expression<?>> dividends = new HashSet<>();
		Set<Expression<?>> complements = new HashSet<>();
		terms.forEach(e -> unscaled.add(Term.of(e).expression));
		places.stream().filter(Objects::nonNull).forEach(p -> {
			dividends.add(p.dividend);
			complements.add(p.complement());
		});

		while (true) {
			int[] pair = firstJoined(result, places, pairs);

			if (pair == null || !places.get(pair[1]).isUnits()) {
				List<Expression<?>> completed = completeWithTerms(result, places);
				if (completed != null) return completed;
				if (pair == null) return result == terms ? null : result;
			}

			result = replacePair(result, places, pair);

			// Only distinct terms that are not sums can be searched again as they are
			int position = Math.min(pair[0], pair[1]);
			Expression<?> joined = result.get(position);
			if (result.size() < 3 || joined instanceof Sum || joined.doubleValue().isPresent()) {
				return joinSeparatePairs(result, places, pairs);
			}

			Term term = Term.of(joined);
			if (!unscaled.add(term.expression) &&
					result.stream().anyMatch(e -> e != joined && term.isLike(Term.of(e)))) {
				return joinSeparatePairs(result, places, pairs);
			}

			// The other pairs are still those of the terms unless the joined places form another
			Places added = places.get(position);
			Expression<?> complement = added.complement();
			if ((complements.contains(added.dividend) || dividends.contains(complement)) &&
					places.stream().anyMatch(p -> p != null && (p.isCompletedBy(added) || added.isCompletedBy(p)))) {
				pairs = completedPairs(places);
			}

			dividends.add(added.dividend);
			complements.add(complement);
		}
	}

	/**
	 * Joins every pair of higher places and units of which neither is in another of the pairs.
	 * The order they are joined in makes no difference, so a sum of the places of many integers
	 * does not have to be created again for each of them.
	 *
	 * @param terms  the terms of the sum, which are not changed
	 * @param places the places each term holds, which become those of the returned terms
	 * @param pairs  the pairs of places
	 * @return the terms of the sum with one in place of each pair that was joined
	 */
	private static List<Expression<?>> joinSeparatePairs(List<Expression<?>> terms, List<Places> places,
														 Queue<Places[]> pairs) {
		Map<Places, Long> uses = pairs.stream().flatMap(Stream::of)
				.collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));

		List<Expression<?>> result = terms;
		for (Places[] candidate : pairs) {
			if (!candidate[1].isUnits() || uses.get(candidate[0]) > 1 || uses.get(candidate[1]) > 1) continue;

			int[] pair = joinedPositions(result, places, candidate);
			if (pair != null) result = replacePair(result, places, pair);
		}

		return result;
	}

	/**
	 * Returns the positions of the first of the given pairs that {@link #joinedPositions joins}.
	 * A pair that does not join never will, since joining others only takes terms away, so those
	 * passed over are removed and not considered again.
	 *
	 * @param terms  the terms of the sum
	 * @param places the places each term holds, or {@code null} for a term that holds none
	 * @param pairs  the pairs of places, in the order they are preferred in, from which those
	 *               passed over are removed
	 * @return the position of the higher places, followed by the position of those that join them,
	 *         or {@code null} if no pair joins
	 */
	private static int[] firstJoined(List<Expression<?>> terms, List<Places> places, Queue<Places[]> pairs) {
		while (!pairs.isEmpty()) {
			int[] pair = joinedPositions(terms, places, pairs.peek());
			if (pair != null) return pair;
			pairs.remove();
		}

		return null;
	}

	/**
	 * Returns the positions of a pair of places if they {@link Places#join(Places) join} and the
	 * sum keeps its width.
	 *
	 * @param terms     the terms of the sum
	 * @param places    the places each term holds, or {@code null} for a term that holds none
	 * @param candidate the higher places, followed by those that may join them
	 * @return the positions of the pair, or {@code null} if it does not join or either of the
	 *         places has already been joined
	 */
	private static int[] joinedPositions(List<Expression<?>> terms, List<Places> places, Places[] candidate) {
		int[] pair = { places.indexOf(candidate[0]), places.indexOf(candidate[1]) };
		if (pair[0] < 0 || pair[1] < 0 || candidate[0].join(candidate[1]) == null) return null;
		return isWidthKept(terms, replacePair(terms, new ArrayList<>(places), pair)) ? pair : null;
	}

	/**
	 * Returns the pairs of places of which the second hold the integer that
	 * {@link Places#complement() completes} the first, which are the only ones that can
	 * {@link Places#join(Places) join}: those whose joined places start lowest first, then those
	 * whose higher places start lowest, so that which of two places an integer joins does not
	 * depend on the order of the terms, and of those the pair that comes first among the terms.
	 *
	 * @param places the places each term of a sum holds, or {@code null} for a term that holds none
	 * @return the pairs, each of the higher places followed by those that may join them
	 */
	private static Queue<Places[]> completedPairs(List<Places> places) {
		Map<Expression<?>, List<Integer>> positions = new HashMap<>();
		for (int i = 0; i < places.size(); i++) {
			if (places.get(i) == null) continue;
			positions.computeIfAbsent(places.get(i).dividend, e -> new ArrayList<>()).add(i);
		}

		List<int[]> pairs = new ArrayList<>();
		for (int i = 0; i < places.size(); i++) {
			Expression<?> complement = places.get(i) == null ? null : places.get(i).complement();
			if (complement == null) continue;

			for (int j : positions.getOrDefault(complement, List.of())) {
				if (i != j) pairs.add(new int[] { i, j });
			}
		}

		pairs.sort(Comparator.<int[]>comparingLong(pair -> places.get(pair[1]).low)
				.thenComparingLong(pair -> places.get(pair[0]).low)
				.thenComparingInt(pair -> Math.min(pair[0], pair[1]))
				.thenComparingInt(pair -> Math.max(pair[0], pair[1]))
				.thenComparingInt(pair -> pair[0]));

		return pairs.stream().map(pair -> new Places[] { places.get(pair[0]), places.get(pair[1]) })
				.collect(Collectors.toCollection(ArrayDeque::new));
	}

	/**
	 * Replaces two terms that join with the expression of the {@link Places#join(Places) joined}
	 * places, at the position of the earlier one.
	 *
	 * @param terms  the terms of the sum, which are not changed
	 * @param places the places each term holds, which become those of the returned terms
	 * @param pair   the position of the higher places, followed by that of those that join them
	 * @return the terms of the sum with one in place of the two
	 */
	private static List<Expression<?>> replacePair(List<Expression<?>> terms, List<Places> places, int[] pair) {
		Expression<?> joined = places.get(pair[0]).join(places.get(pair[1])).result();
		int position = Math.min(pair[0], pair[1]);
		int removed = Math.max(pair[0], pair[1]);

		List<Expression<?>> replaced = new ArrayList<>(terms);
		replaced.set(position, joined);
		replaced.remove(removed);
		places.set(position, Places.of(joined));
		places.remove(removed);
		return replaced;
	}

	/**
	 * Completes the first integer whose other places are among the terms of the sum in a form that
	 * is not recognised as its places. The places below may be a sum, whose terms are then
	 * separate terms of this one, and the places {@link Places#above(Expression) above} a remainder
	 * have the form {@link Quotient} gives them, which may not mention the integer: those of
	 * {@code k / 5} above its remainder by 6 are {@code (k / 30) * 6}.
	 *
	 * @param terms  the terms of the sum, which are not changed
	 * @param places the places each term holds, or {@code null} for a term that holds none
	 * @return the terms with the completed integer in place of its parts, or {@code null} if no
	 *         places are completed
	 */
	private static List<Expression<?>> completeWithTerms(List<Expression<?>> terms, List<Places> places) {
		Set<Expression<?>> present = new HashSet<>(terms);

		for (int i = 0; i < places.size(); i++) {
			if (places.get(i) == null) continue;

			Places above = Places.above(terms.get(i));
			Expression<?> complement = above == null ? places.get(i).complement() : above.result();
			if (complement == null) continue;

			List<Expression<?>> parts = complement instanceof Sum ? complement.getChildren() : List.of(complement);
			if (!present.containsAll(parts)) continue;

			// The place is held open while the others are removed, so the result takes its position
			List<Expression<?>> others = new ArrayList<>(terms);
			others.set(i, null);
			if (!parts.stream().allMatch(others::remove)) continue;

			Expression<?> completed = above == null ? places.get(i).completed().result() : above.dividend;
			others.set(others.indexOf(null), completed);
			if (isWidthKept(terms, others)) return others;
		}

		return null;
	}

	/**
	 * Returns whether generated code evaluates a sum in the same width after a rewrite of its
	 * terms, which the terms having the same value does not guarantee.
	 *
	 * <p>The kernel index is typed {@link Integer} but is a 64-bit integer in generated code, and so
	 * is everything {@link Expression#isWide() computed from it}. A rewrite may remove it: with
	 * {@code x = (64 * k + 1) % 1048576}, the sum {@code x + (x / 64) * -64 + 64 * i} has the
	 * value of {@code 1 + 64 * i}. When the sum is scaled, that product is computed in 64 bits
	 * for the first form, but in 32 bits for the second, where it can overflow. What a sum is used
	 * for is not known when it is created, so one of its terms has to remain 64-bit if any was.</p>
	 *
	 * @param terms     the terms of the sum
	 * @param rewritten the terms that would replace them, with the same total
	 * @return {@code true} if the rewritten terms are added in the same width
	 */
	private static boolean isWidthKept(List<Expression<?>> terms, List<Expression<?>> rewritten) {
		return promotedType(terms) == promotedType(rewritten) && !isWidthDropped(terms, rewritten);
	}

	/**
	 * Returns whether a rewrite of the terms of a sum removes every term that generated code
	 * evaluates in 64 bits (see {@link #isWidthKept(List, List)}). Like terms that cancel, as
	 * {@code 64 * k - 64 * k} beside {@code 64 * j}, are such a rewrite. A sum rewritten to a
	 * constant is no exception, since it may itself be a term of a sum that is merged with others.
	 *
	 * @param terms     the terms of the sum
	 * @param rewritten the terms that would replace them, with the same total
	 * @return {@code true} if the rewritten terms would be added in a narrower width
	 */
	private static boolean isWidthDropped(List<Expression<?>> terms, List<Expression<?>> rewritten) {
		return terms.stream().anyMatch(Expression::isWide) &&
				rewritten.stream().noneMatch(Expression::isWide);
	}

	/**
	 * Returns {@code true} if the two expressions are arithmetic opposites
	 * (i.e. one is the negation of the other via a {@link Minus} wrapper).
	 *
	 * @param a the first expression
	 * @param b the second expression
	 * @return {@code true} if {@code a + b == 0}
	 */
	private static boolean checkOpposite(Expression a, Expression b) {
		if (a.treeDepth() > maxOppositeDetectionDepth || b.treeDepth() > maxOppositeDetectionDepth) {
			return false;
		}

		if (a instanceof Minus) {
			if (a.getChildren().get(0).equals(b)) return true;
		} else if (b instanceof Minus) {
			if (b.getChildren().get(0).equals(a)) return true;
		}

		return false;
	}

	/**
	 * Internal value object that pairs a scalar coefficient with an expression term
	 * for the coefficient-extraction simplification pass.
	 */
	private static class Term {
		/** The scalar multiplier for this term, a constant. */
		private final Expression<?> coefficient;

		/** The expression that this term represents (stripped of its coefficient). */
		private final Expression<?> expression;

		/**
		 * Constructs a term with the given coefficient and expression.
		 *
		 * @param coefficient the constant multiplier
		 * @param expression  the expression for this term
		 */
		public Term(Expression<?> coefficient, Expression<?> expression) {
			this.coefficient = coefficient;
			this.expression = expression;
		}

		/**
		 * Separates an expression into a constant coefficient and the rest. The coefficient of a
		 * product of two factors is the constant one, which for an {@link ArithmeticGenerator} is
		 * its scale; any other expression has the coefficient 1.
		 *
		 * @param e the expression
		 * @return the expression as a term
		 */
		private static Term of(Expression<?> e) {
			if (e instanceof Product && e.getChildren().size() == 2) {
				Expression<?> left = e.getChildren().get(0);
				Expression<?> right = e.getChildren().get(1);
				if (left.doubleValue().isPresent()) return new Term(left, right);
				if (right.doubleValue().isPresent()) return new Term(right, left);
			}

			return new Term(new IntegerConstant(1), e);
		}

		/**
		 * Returns whether another term differs from this one only by its coefficient.
		 *
		 * @param other the term to compare with
		 * @return {@code true} if the two can be combined into one term
		 */
		private boolean isLike(Term other) {
			return Objects.equals(expression, other.expression);
		}

		/**
		 * Returns the sum of terms that are all {@link #isLike(Term) like} this one: the
		 * expression they share, multiplied by the sum of their coefficients.
		 *
		 * @param like the terms to add together, which include this one only if it is listed
		 * @return the sum, in the arithmetic of the expression and the coefficients
		 */
		private Expression<?> combine(List<Term> like) {
			return expression.multiply(Sum.of(like.stream()
					.map(term -> term.coefficient).toArray(Expression[]::new)));
		}
	}

	/**
	 * The part of an integer that a mixed-radix numeral writes in the places from {@code low}
	 * upward: {@code (dividend / low) * low}, or the integer itself when {@code low} is 1. The
	 * places below others are those of a remainder, so in {@code ((x % m) / n) * n} the integer
	 * is {@code x % m}.
	 *
	 * <p>This is unlike {@link ScaledRemainder}, which scales the integer itself rather than a
	 * quotient of it, so that the sum does not have the value of the integer.</p>
	 */
	private static class Places {
		/** The integer whose places these are. */
		private final Expression<?> dividend;

		/** The value of the lowest place, 1 for the units. */
		private final long low;

		/** Whether the expression is the negation of these places rather than the places. */
		private final boolean negated;

		/** The integer that the places below these belong to, or {@code null} until it is needed. */
		private Expression<?> remainder;

		/**
		 * Constructs the places of an integer from {@code low} upward.
		 *
		 * @param dividend the integer
		 * @param low      the value of the lowest place
		 * @param negated  whether the expression is the negation of the places
		 */
		private Places(Expression<?> dividend, long low, boolean negated) {
			this.dividend = dividend;
			this.low = low;
			this.negated = negated;
		}

		/**
		 * Recognises an expression as places of an integer, or as their negation. A scaled
		 * quotient {@code (x / n) * c} with {@code |c| = |n| > 1} holds the places of {@code x}
		 * from {@code |n|} upward when {@code c = n}, and their negation when {@code c = -n}, since
		 * the quotient truncates. An integer that does not have that form is all of its own
		 * places, as is a scaled quotient wider than its dividend, which the dividend could not
		 * replace without narrowing the sum.
		 *
		 * @param e the expression
		 * @return the places, or {@code null} if the expression is not an integer
		 */
		private static Places of(Expression<?> e) {
			if (e.isFP()) return null;

			if (e instanceof Product && e.getChildren().size() == 2) {
				int constant = e.getChildren().get(0).longValue().isPresent() ? 0 : 1;
				long scale = e.getChildren().get(constant).longValue().orElse(0);
				Expression<?> quotient = e.getChildren().get(1 - constant);

				if (Math.abs(scale) > 1 && quotient instanceof Quotient && quotient.getChildren().size() == 2 &&
						Objects.equals(e.getType(), quotient.getChildren().get(0).getType())) {
					long divisor = quotient.getChildren().get(1).longValue().orElse(0);

					if (divisor == scale || divisor == -scale) {
						return new Places(quotient.getChildren().get(0), Math.abs(scale), divisor != scale);
					}
				}
			}

			return new Places(e, 1, false);
		}

		/**
		 * Returns the places that complete a remainder {@code x % n} to the integer {@code x}:
		 * those of {@code x} from {@code n} upward.
		 *
		 * @param e the expression
		 * @return the places above the remainder, or {@code null} if the expression is not the
		 *         remainder of an integer by a constant, or that integer may be negative
		 */
		private static Places above(Expression<?> e) {
			if (!(e instanceof Mod) || e.isFP()) return null;

			Expression<?> dividend = e.getChildren().get(0);
			long divisor = e.getChildren().get(1).longValue().orElse(0);
			return divisor > 1 && !dividend.isPossiblyNegative() ? new Places(dividend, divisor, false) : null;
		}

		/**
		 * Returns the integer that the places below these belong to, {@code dividend % low}, in
		 * the form {@link Mod} gives it, which may no longer mention the dividend: the units of
		 * {@code 4 * k + i} by 4 are {@code i} when {@code i} is below 4. It is the dividend with
		 * these places taken away only when the dividend is not negative, since the quotient
		 * truncates while the remainder does not.
		 *
		 * @return the remainder, or {@code null} if the dividend may be negative
		 */
		private Expression<?> below() {
			if (dividend.isPossiblyNegative()) return null;
			if (remainder == null) remainder = dividend.imod(low);
			return remainder;
		}

		/**
		 * Returns the integer that completes these places when it is added to them: the
		 * {@link #below() remainder} below them, or when they are negated, the dividend that they
		 * are taken away from.
		 *
		 * @return the integer, or {@code null} if these places start at the units or the dividend
		 *         may be negative
		 */
		private Expression<?> complement() {
			if (isUnits() || dividend.isPossiblyNegative()) return null;
			return negated ? dividend : below();
		}

		/**
		 * Returns whether other places are of the integer that is the {@link #complement()
		 * complement} of these.
		 *
		 * @param other the other places
		 * @return {@code true} if the integers are equal
		 */
		private boolean isCompletedBy(Places other) { return other.dividend.equals(complement()); }

		/**
		 * Returns what these places become when their {@link #complement() complement} is added to
		 * them: the dividend, or when they are negated, the {@link #below() remainder} that is left
		 * of it. Only places that have a complement can be completed.
		 *
		 * @return the integer that these places and their complement sum to
		 */
		private Places completed() {
			return new Places(negated ? below() : dividend, 1, false);
		}

		/**
		 * Returns whether these places start at the units, so that there are none below them.
		 *
		 * @return {@code true} if these are all the places of the integer
		 */
		private boolean isUnits() { return low == 1; }

		/**
		 * Joins these places with the ones directly below them, which are places of the
		 * {@link #below() remainder} {@code dividend % low}. When these are the negation of the
		 * places, they join with the integer itself instead, which leaves that remainder.
		 *
		 * <p>Places above the units are joined only if the units would still complete them to the
		 * integer when added to the sum later (see {@link #isCompletedByUnits()}).</p>
		 *
		 * @param other the places to join these with
		 * @return the sum of both, or {@code null} if it does not hold places of one integer or the
		 *         dividend may be negative
		 */
		private Places join(Places other) {
			if (other.negated || low % other.low != 0) return null;
			if (!isCompletedBy(other)) return null;
			if (other.isUnits()) return completed();
			if (negated) return null;

			Places joined = new Places(dividend, other.low, false);
			return joined.isCompletedByUnits() ? joined : null;
		}

		/**
		 * Returns whether adding the units {@code dividend % low} to the {@link #result() expression}
		 * of these places gives the dividend. {@link Quotient} may give the quotient a form that is
		 * no longer recognised as places of the dividend, and that the units do not join.
		 *
		 * @return {@code true} if these places and the units below them sum to the dividend
		 */
		private boolean isCompletedByUnits() {
			if (isUnits()) return true;

			Expression<?> result = result();
			Places recognised = of(result);
			if (!recognised.negated && recognised.low == low) return true;
			return dividend.equals(Sum.of(result, below()));
		}

		/**
		 * Returns the expression of these places. When {@link Quotient} distributes the division
		 * over the terms of the dividend, the multiplication is distributed as well, so that each
		 * term is itself an integer or the places of one.
		 *
		 * @return the expression
		 */
		private Expression<?> result() {
			if (isUnits()) return dividend;

			Expression<?> quotient = dividend.divide(low);
			if (!(quotient instanceof Sum)) return quotient.multiply(low);
			return Sum.of(quotient.getChildren().stream()
					.map(e -> e.multiply(low)).toArray(Expression[]::new));
		}
	}

	/**
	 * The integer sum {@code k * x + (x % k)} for a positive constant {@code k},
	 * recognised by {@link #scaledRemainder()}, together with the modulo and
	 * quotient rewrites that this shape admits.
	 */
	public static class ScaledRemainder {
		/** The scaled operand {@code x}, as it appears in the product term. */
		private final Expression<?> operand;

		/** The positive scale {@code k}, which is also the remainder modulus. */
		private final long scale;

		/**
		 * Constructs the decomposition {@code scale * operand + (operand % scale)}.
		 *
		 * @param operand the scaled operand {@code x}
		 * @param scale   the positive scale {@code k}
		 */
		protected ScaledRemainder(Expression<?> operand, long scale) {
			this.operand = operand;
			this.scale = scale;
		}

		/**
		 * Simplifies {@code (k * x + (x % k)) % m}.
		 *
		 * <p>When {@code k == m} the scaled term vanishes and the result is
		 * {@code x % k}; when {@code k * k == m} the sum never reaches {@code m}
		 * and equals {@code (x % k) * (k + 1)}.</p>
		 *
		 * @param m the modulus
		 * @return the simplified expression, or {@code null} if no simplification applies
		 */
		public Expression<?> modulo(long m) {
			if (m % scale != 0 || scale > m) return null;

			Expression m0 = ExpressionFeatures.getInstance().e(scale);

			if (scale == m) {
				return new Mod(operand, m0, false);
			} else if (scale * scale == m) {
				Expression m1 = ExpressionFeatures.getInstance().e(scale + 1);
				return Product.of(Mod.of(operand, m0, false), m1);
			}

			Console.root().warn("Inner sum simplify failed because " + scale + " * " + scale + " != " + m);
			return null;
		}

		/**
		 * Simplifies {@code (k * x + (x % k)) / divisor} to {@code x / (divisor / k)}
		 * when {@code k} divides {@code divisor}.
		 *
		 * @param divisor the divisor
		 * @return the simplified expression, or {@code null} if no simplification applies
		 */
		public Expression<?> quotient(long divisor) {
			if (divisor % scale != 0 || scale > divisor) return null;
			return Quotient.of(operand, ExpressionFeatures.getInstance().e(divisor / scale));
		}
	}
}
