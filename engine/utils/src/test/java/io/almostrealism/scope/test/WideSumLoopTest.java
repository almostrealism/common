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

package io.almostrealism.scope.test;

import io.almostrealism.code.AtomicAccumulation;
import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Exp;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.LongConstant;
import io.almostrealism.expression.RepeatingTerms;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.expression.Sum;
import io.almostrealism.kernel.NoOpKernelStructureContext;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.ScopeSettings;
import io.almostrealism.sequence.DefaultIndex;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.computations.Loop;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Tests that a sum of very many terms is accumulated by a loop when its terms repeat, so that the
 * size of its kernel does not grow with the number of terms, and by several statements when they do
 * not, and that both compute the same value as the terms do. This is what a write of such a
 * sum {@link io.almostrealism.code.WriteStatement#simplify(io.almostrealism.kernel.KernelStructureContext, int)
 * simplifies} into: a scope, which the scope holding the assignment runs in its place.
 *
 * @see RepeatingTerms
 * @see StatementScopeSimplificationTest
 */
public class WideSumLoopTest extends TestSuiteBase implements CompilationMeasurementFeatures {
	/** Elements of each evaluated sum. */
	private static final int SIZE = 16;

	/** The most terms the unit tests allow outside the repetition. */
	private static final int MAX_OTHER = 64;

	/** The array the terms of the unit tests read. */
	private final ArrayVariable<Double> array =
			new ArrayVariable<>(Double.class, "input", new IntegerConstant(100000));

	/** The kernel position the terms of the unit tests are offset from. */
	private final DefaultIndex position = new DefaultIndex("k", 1000);

	/**
	 * Returns the element of the input a number of places after the kernel position.
	 *
	 * @param offset the number of places
	 * @return the element
	 */
	private Expression<?> element(int offset) {
		return array.reference(position.add(offset));
	}

	/**
	 * Returns a list of terms.
	 *
	 * @param count the number of terms
	 * @param term  the term at each position
	 * @return the terms
	 */
	private List<Expression<?>> terms(int count, IntFunction<Expression<?>> term) {
		List<Expression<?>> terms = new ArrayList<>();
		for (int i = 0; i < count; i++) terms.add(term.apply(i));
		return terms;
	}

	/**
	 * Asserts that the leading terms, every occurrence of the group and the trailing terms are,
	 * in that order, exactly the original terms.
	 *
	 * @param terms     the original terms
	 * @param repeating the repetition found in them
	 */
	private void assertReproduces(List<Expression<?>> terms, RepeatingTerms repeating) {
		DefaultIndex occurrence = new DefaultIndex("i", repeating.getCount());
		List<Expression<?>> group = repeating.getTerms(occurrence);

		List<Expression<?>> actual = new ArrayList<>(repeating.getLeading());
		for (int i = 0; i < repeating.getCount(); i++) {
			for (Expression<?> term : group) {
				actual.add(term.withIndex(occurrence, new IntegerConstant(i)));
			}
		}
		actual.addAll(repeating.getTrailing());

		assertEquals(terms.size(), actual.size());
		for (int i = 0; i < terms.size(); i++) {
			assertTrue("term " + i + " should be " + terms.get(i).signature() +
							" but is " + actual.get(i).signature(),
					terms.get(i).signature().equals(actual.get(i).signature()));
			assertEquals(terms.get(i), actual.get(i));
		}
	}

	/** Consecutive elements repeat, and every occurrence of the group is the terms it stands for. */
	@Test(timeout = 60000)
	public void consecutiveElementsRepeat() {
		List<Expression<?>> terms = terms(500, this::element);
		RepeatingTerms repeating = RepeatingTerms.of(terms, MAX_OTHER).orElseThrow();
		assertTrue(repeating.getCount() > 10);
		assertReproduces(terms, repeating);
	}

	/**
	 * The terms are reproduced when they read a view of another array, whose offset is part of the
	 * position already, and when a reference is masked because its position may be negative.
	 */
	@Test(timeout = 60000)
	public void delegatedAndMaskedElementsRepeat() {
		ArrayVariable<Double> view = new ArrayVariable<>(array, new IntegerConstant(10));
		List<Expression<?>> delegated = terms(500, i -> view.reference(position.add(i)));
		assertReproduces(delegated, RepeatingTerms.of(delegated, MAX_OTHER).orElseThrow());

		boolean masking = ScopeSettings.enableInstanceReferenceMasking;
		ScopeSettings.enableInstanceReferenceMasking = true;

		try {
			List<Expression<?>> masked = terms(500, i -> array.reference(position.multiply(-1).add(i)));
			assertTrue(masked.get(0).isMasked());
			assertReproduces(masked, RepeatingTerms.of(masked, MAX_OTHER).orElseThrow());
		} finally {
			ScopeSettings.enableInstanceReferenceMasking = masking;
		}
	}

	/**
	 * Coefficients that recur every so many terms repeat with a group that holds them all, whether
	 * that group is shorter or longer than the one a loop would extend a short group to.
	 */
	@Test(timeout = 60000)
	public void recurringCoefficientsRepeat() {
		for (int period : new int[] { 3, 8, RepeatingTerms.EXTENDED_GROUP_TERMS + 1, 150 }) {
			List<Expression<?>> terms = terms(500, i ->
					element(i).multiply(new DoubleConstant(0.125 * (i % period + 2))));
			RepeatingTerms repeating = RepeatingTerms.of(terms, MAX_OTHER).orElseThrow();
			assertEquals(0, repeating.getTerms(new DefaultIndex("i", 4)).size() % period);
			assertReproduces(terms, repeating);
		}
	}

	/** Terms of other forms before and after the repetition are kept as they are. */
	@Test(timeout = 60000)
	public void otherTermsAreKept() {
		List<Expression<?>> terms = terms(5, i -> element(i * i + 7).multiply(new DoubleConstant(i + 0.3)));
		terms.addAll(terms(400, this::element));
		terms.addAll(terms(3, i -> element(i * i * i + 9).multiply(new DoubleConstant(i + 0.7))));

		RepeatingTerms repeating = RepeatingTerms.of(terms, MAX_OTHER).orElseThrow();
		assertFalse(repeating.getLeading().isEmpty());
		assertFalse(repeating.getTrailing().isEmpty());
		assertReproduces(terms, repeating);
	}

	/** Terms with distinct coefficients, or at positions that do not advance evenly, do not repeat. */
	@Test(timeout = 60000)
	public void irregularTermsDoNotRepeat() {
		assertTrue(RepeatingTerms.of(terms(500, i ->
				element(i).multiply(new DoubleConstant(i + 0.5))), MAX_OTHER).isEmpty());
		assertTrue(RepeatingTerms.of(terms(250, i -> element(i * i)), MAX_OTHER).isEmpty());
	}

	/** A repetition is not used when too many terms would be left out of it. */
	@Test(timeout = 60000)
	public void tooManyOtherTerms() {
		List<Expression<?>> terms = terms(MAX_OTHER + 1, i -> element(i * i + 7));
		terms.addAll(terms(200, this::element));
		assertTrue(RepeatingTerms.of(terms, MAX_OTHER).isEmpty());
	}

	/**
	 * A long run of repeating terms followed by one more irregular term than may be left out is not
	 * a repetition, and is rejected without examining the run again for every period. Examining it
	 * again took several seconds for these 16384 terms, and the search now takes a small fraction of
	 * one, which the timeout tells apart. With exactly as many irregular terms as may be left out,
	 * the run is found from its first term and every term is reproduced. The positions are offset by
	 * one, so that the first is a sum like the others rather than the bare position.
	 */
	@Test(timeout = 5000)
	public void runFollowedByTooManyOtherTerms() {
		int run = 16384 - MAX_OTHER - 1;
		List<Expression<?>> rejected = terms(run, i -> element(i + 1));
		rejected.addAll(terms(MAX_OTHER + 1, i -> element(i * i + 7).multiply(new DoubleConstant(i + 0.3))));
		assertTrue(RepeatingTerms.of(rejected, MAX_OTHER).isEmpty());

		List<Expression<?>> accepted = terms(run, i -> element(i + 1));
		accepted.addAll(terms(MAX_OTHER - run % RepeatingTerms.EXTENDED_GROUP_TERMS, i ->
				element(i * i + 7).multiply(new DoubleConstant(i + 0.3))));
		RepeatingTerms repeating = RepeatingTerms.of(accepted, MAX_OTHER).orElseThrow();
		assertTrue(repeating.getLeading().isEmpty());
		assertEquals(accepted.size() - run + run % RepeatingTerms.EXTENDED_GROUP_TERMS,
				repeating.getTrailing().size());
		assertReproduces(accepted, repeating);
	}

	/**
	 * Two long runs that repeat on their own but not together, because they read different arrays
	 * or because the positions jump or advance at a different rate from one to the other, are not a
	 * repetition. They are rejected without examining the terms up to where the runs meet again for
	 * every period, which the timeout tells apart.
	 */
	@Test(timeout = 5000)
	public void runsMeetingInTheMiddleDoNotRepeat() {
		int run = 16384;
		ArrayVariable<Double> other = new ArrayVariable<>(Double.class, "other", new IntegerConstant(100000));
		List<Expression<?>> first = terms(run, i -> element(i + 1));

		List<List<Expression<?>>> seconds = List.of(
				terms(run, i -> other.reference(position.add(i + 1))),
				terms(run, i -> element(i + 50000)),
				terms(run, i -> element(run + 3 * i + 1)));

		for (List<Expression<?>> second : seconds) {
			List<Expression<?>> terms = new ArrayList<>(first);
			terms.addAll(second);
			assertTrue(RepeatingTerms.of(terms, MAX_OTHER).isEmpty());
		}
	}

	/**
	 * One irregular term with more regular terms on either side of it than may be left out prevents
	 * a repetition, wherever it is, and is not searched for again for every period.
	 */
	@Test(timeout = 5000)
	public void irregularTermWithinRunDoesNotRepeat() {
		int count = 16384;
		List<Expression<?>> regular = terms(count, i -> element(i + 1));

		for (int irregular : new int[] { MAX_OTHER + 1, 7000, count / 2, 9000, count - MAX_OTHER - 2 }) {
			List<Expression<?>> terms = new ArrayList<>(regular);
			terms.set(irregular, element(irregular + 1).multiply(new DoubleConstant(0.3)));
			assertTrue(RepeatingTerms.of(terms, MAX_OTHER).isEmpty());
		}
	}

	/**
	 * Terms whose coefficients recur, so that every multiple of their period repeats but for one
	 * irregular term, are rejected without searching for that term again at each multiple, although
	 * the periods between the multiples are rejected by other terms.
	 */
	@Test(timeout = 5000)
	public void irregularTermWithinRecurringTermsDoesNotRepeat() {
		int count = 32768;

		for (int period : new int[] { 2, 3 }) {
			List<Expression<?>> terms = terms(count, i ->
					element(i + 1).multiply(new DoubleConstant(0.125 * (i % period + 2))));
			terms.set(count / 2, element(count / 2 + 1).multiply(new DoubleConstant(0.3)));
			assertTrue(RepeatingTerms.of(terms, MAX_OTHER).isEmpty());
		}
	}

	/**
	 * A run of recurring terms with as many other terms as may be left out, whose length is not a
	 * multiple of any group a loop would use, is not a repetition, and is rejected without examining
	 * the run again for every multiple of its period.
	 */
	@Test(timeout = 5000)
	public void recurringRunWithoutWholeGroupsDoesNotRepeat() {
		int run = 32749;
		List<Expression<?>> terms = terms(run, i ->
				element(i + 1).multiply(new DoubleConstant(0.125 * (i % 2 + 2))));
		terms.addAll(terms(MAX_OTHER, i -> element(i * i + 7).multiply(new DoubleConstant(i + 0.3))));
		assertTrue(RepeatingTerms.of(terms, MAX_OTHER).isEmpty());
	}

	/**
	 * Positions that advance by a long constant repeat as positions that advance by an integer
	 * constant do, and every occurrence of the group is the terms it stands for.
	 */
	@Test(timeout = 60000)
	public void longPositionsRepeat() {
		List<Expression<?>> terms = terms(500, i ->
				array.reference((Expression) position.toLong().add(new LongConstant((long) (3 * i)))));
		RepeatingTerms repeating = RepeatingTerms.of(terms, MAX_OTHER).orElseThrow();
		assertTrue(repeating.getCount() > 10);
		assertReproduces(terms, repeating);
	}

	/**
	 * Positions that add or multiply two index operands of the same depth and size, one of which
	 * advances from term to term, repeat: the canonical order of the operands does not depend on
	 * the constant that advances, so every term lists them the same way.
	 */
	@Test(timeout = 60000)
	public void twoOperandPositionsRepeat() {
		DefaultIndex row = new DefaultIndex("j", 100);
		List<IntFunction<Expression<?>>> positions = List.of(
				i -> position.add(i).multiply(3).add(row.imod(7).multiply(5)),
				i -> position.add(i).imod(700).add(row.add(3).imod(300)),
				i -> position.add(i).multiply(row.add(3)));

		for (IntFunction<Expression<?>> at : positions) {
			List<Expression<?>> terms = terms(500, i -> array.reference(at.apply(i)));
			RepeatingTerms repeating = RepeatingTerms.of(terms, MAX_OTHER).orElseThrow();
			assertTrue(repeating.getCount() > 10);
			assertReproduces(terms, repeating);
		}
	}

	/**
	 * Fewer than three occurrences of a group are not a repetition, however many terms may be left
	 * out of it. Fifty terms hold at most two occurrences of any group a period of at most 16 is
	 * extended to (the smallest such group has 22 terms), and no longer period fits three times.
	 * Fifty-one terms hold three occurrences of a period of 17. The first term is offset by one, so
	 * that its position is a sum like those of the others rather than the bare kernel position.
	 */
	@Test(timeout = 60000)
	public void twoOccurrencesDoNotRepeat() {
		assertTrue(RepeatingTerms.of(terms(50, i -> element(i + 1)), 50).isEmpty());
		assertTrue(RepeatingTerms.of(new ArrayList<>(), MAX_OTHER).isEmpty());

		List<Expression<?>> terms = terms(51, i -> element(i + 1));
		RepeatingTerms repeating = RepeatingTerms.of(terms, 51).orElseThrow();
		assertEquals(3, repeating.getCount());
		assertReproduces(terms, repeating);
	}

	/**
	 * Only a floating-point sum is wide: an integer sum of more terms than the limit is neither
	 * found nor divided, while a floating-point sum of as many terms nested in another expression
	 * is found.
	 */
	@Test(timeout = 60000)
	public void onlyFloatingPointSumsAreWide() {
		Expression<?> integers = sumOf(terms(2 * ScopeSettings.maxSumTerms, i ->
				position.multiply(position.add(i + 1))));
		assertTrue(integers.getChildren().size() > ScopeSettings.maxSumTerms);
		assertFalse(integers.isFP());
		assertTrue(integers.findWideSum(ScopeSettings.maxSumTerms).isEmpty());

		StaticReference<Integer> destination = new StaticReference<>(Integer.class, "integerTotal");
		Object simplified = new ExpressionAssignment(destination, integers)
				.simplify(new NoOpKernelStructureContext(), 0);
		assertTrue(simplified instanceof ExpressionAssignment);

		Expression<?> wide = sumOf(terms(2 * ScopeSettings.maxSumTerms, this::element));
		assertEquals(wide, Exp.of(wide).findWideSum(ScopeSettings.maxSumTerms).orElseThrow());
	}

	/**
	 * An atomic accumulation of a wide sum is divided as an assignment is: the sum is accumulated in
	 * a local variable, and a single atomic accumulation, the last statement that runs, adds that
	 * variable to the destination.
	 */
	@Test(timeout = 60000)
	public void atomicAccumulationIsDivided() {
		ArrayVariable<Double> output = new ArrayVariable<>(Double.class, "output", new IntegerConstant(1000));
		AtomicAccumulation<Double> accumulation = new AtomicAccumulation<>(
				(Expression) output.reference(position),
				(Expression) sumOf(terms(2 * ScopeSettings.maxSumTerms, this::element)));

		Scope<Void> scope = new Scope<>("accumulating");
		scope.getStatements().add(accumulation);

		Scope<Void> simplified = scope.simplify(new NoOpKernelStructureContext());
		assertEquals(1, verifyDivided(simplified));

		List<Scope<Void>> parts = simplified.getChildren().get(0).getChildren();
		Scope<Void> store = parts.get(parts.size() - 1);
		assertEquals(1, store.getStatements().size());

		AtomicAccumulation<?> stored = (AtomicAccumulation<?>) store.getStatements().get(0);
		assertEquals(accumulation.getDestination(), stored.getDestination());
		assertTrue(stored.getValue() instanceof StaticReference);
	}

	/**
	 * Returns a simplified scope that assigns an element the given values, one after the other.
	 *
	 * @param values the values
	 * @return the scope, simplified, so that each assignment of a wide sum has become a scope
	 */
	private Scope<Void> scopeOf(Expression<?>... values) {
		ArrayVariable<Double> output = new ArrayVariable<>(Double.class, "output", new IntegerConstant(1000));
		Scope<Void> scope = new Scope<>("sum");
		for (Expression<?> value : values) {
			scope.getStatements().add(output.reference(position).assign((Expression) value));
		}

		return scope.simplify(new NoOpKernelStructureContext());
	}

	/**
	 * Returns a sum.
	 *
	 * @param terms the terms of the sum
	 * @return the sum
	 */
	private Expression<?> sumOf(List<Expression<?>> terms) {
		return Sum.of(terms.toArray(new Expression[0]));
	}

	/**
	 * Returns how many loops a scope contains, after checking that no statement in it contains a
	 * sum of more than the most terms one statement may add.
	 *
	 * @param scope the scope
	 * @return the number of loops in the scope and its descendants
	 */
	private int verifyDivided(Scope<Void> scope) {
		List<Expression<?>> roots = new ArrayList<>();
		scope.getStatements().forEach(s -> s.appendExpressionRoots(roots));
		roots.forEach(e -> assertTrue(e.findWideSum(ScopeSettings.maxSumTerms).isEmpty()));

		int loops = scope instanceof Repeated ? 1 : 0;
		for (Scope<Void> child : scope.getChildren()) loops += verifyDivided(child);
		return loops;
	}

	/** Only a sum that is wider than the limit is divided, into a loop if its terms repeat. */
	@Test(timeout = 60000)
	public void onlyWideSumsAreDivided() {
		Scope<Void> atLimit = scopeOf(sumOf(terms(ScopeSettings.maxSumTerms, this::element)));
		assertTrue(atLimit.getChildren().isEmpty());
		assertEquals(1, atLimit.getStatements().size());

		Scope<Void> irregular = scopeOf(sumOf(terms(3 * ScopeSettings.maxSumTerms, i ->
				element(i).multiply(new DoubleConstant(i + 0.5)))));
		assertFalse(irregular.getChildren().isEmpty());
		assertEquals(0, verifyDivided(irregular));

		Scope<Void> wide = scopeOf(sumOf(terms(ScopeSettings.maxSumTerms + 1, this::element)));
		assertEquals(1, verifyDivided(wide));
	}

	/** A wide sum is divided wherever a statement computes it, and whatever statements surround it. */
	@Test(timeout = 60000)
	public void nestedAndRepeatedWideSumsAreDivided() {
		Expression<?> wide = sumOf(terms(2 * ScopeSettings.maxSumTerms, this::element));
		Expression<?> other = sumOf(terms(2 * ScopeSettings.maxSumTerms, i -> element(3 * i)));

		assertEquals(1, verifyDivided(scopeOf(Exp.of(wide))));
		assertEquals(2, verifyDivided(scopeOf(Exp.of(wide).multiply(other))));
		assertEquals(2, verifyDivided(scopeOf(element(1), wide, element(2), other, element(3))));
	}

	/**
	 * A wide sum in a branch of a conditional expression is not computed ahead of it, since its terms
	 * may be readable only when the condition holds. One that the condition itself reads, or that is
	 * also computed outside of the branch, is evaluated either way and is divided.
	 */
	@Test(timeout = 60000)
	public void conditionalWideSumStaysInItsBranch() {
		Expression<?> wide = sumOf(terms(2 * ScopeSettings.maxSumTerms, this::element));
		Expression<Boolean> condition = position.greaterThanOrEqual(new IntegerConstant(4));
		Expression<?> one = new DoubleConstant(1.0);
		Expression<?> two = new DoubleConstant(2.0);

		for (Expression<?> guarded : List.<Expression<?>>of(
				Conditional.of(condition, wide, new DoubleConstant(0.0)),
				Conditional.of(condition, wide, one),
				Conditional.of(condition, one, wide),
				Exp.of(Conditional.of(condition, wide, one)))) {
			Scope<Void> scope = scopeOf(guarded);
			assertTrue(scope.getChildren().isEmpty());
			assertEquals(1, scope.getStatements().size());
			assertTrue(((ExpressionAssignment<?>) scope.getStatements().get(0)).getExpression().contains(wide));
		}

		Expression<?> compared = Conditional.of(wide.greaterThan(new DoubleConstant(3.0)), one, two);
		assertEquals(1, verifyDivided(scopeOf(compared)));

		Expression<?> both = Exp.of(wide).add(Conditional.of(condition, wide, one));
		assertEquals(1, verifyDivided(scopeOf(both)));
	}

	/** A wide sum surrounded by padding is zero in the padding and the sum of its terms elsewhere. */
	@Test(timeout = 5 * 60000)
	public void paddedWideSum() {
		int terms = ScopeSettings.maxSumTerms + 100;
		int padding = 4;
		PackedCollection input = new PackedCollection(shape(SIZE + terms)).randFill();
		List<Producer<?>> operands = new ArrayList<>();
		for (int k = 0; k < terms; k++) operands.add(cp(input).subset(shape(SIZE), k));

		double[] out = pad(shape(SIZE + 2 * padding), add(operands), padding).evaluateExplicit().toArray();
		double[] in = input.toArray();
		assertEquals(SIZE + 2 * padding, out.length);
		for (int i = 0; i < out.length; i++) {
			int source = i - padding;
			double expected = 0.0;
			for (int k = 0; k < terms && source >= 0 && source < SIZE; k++) expected += in[source + k];
			assertEquals("element " + i, expected, out[i], 1e-3 * expected);
		}
	}

	/**
	 * A declaration of a wide sum is divided as any other assignment is, and the variable it declares
	 * is still declared, once, ahead of the statement that reads it.
	 */
	@Test(timeout = 60000)
	public void declarationOfWideSumIsDivided() {
		StaticReference<Double> declared = new StaticReference<>(Double.class, "declaredSum");
		ArrayVariable<Double> output = new ArrayVariable<>(Double.class, "output", new IntegerConstant(1000));

		Scope<Void> scope = new Scope<>("declaring");
		scope.getStatements().add(new ExpressionAssignment(true, declared,
				sumOf(terms(2 * ScopeSettings.maxSumTerms, this::element))));
		scope.getStatements().add(output.reference(position)
				.assign((Expression) declared.multiply(new DoubleConstant(2.0))));

		Scope<Void> simplified = scope.simplify(new NoOpKernelStructureContext());
		assertEquals(1, verifyDivided(simplified));

		List<ExpressionAssignment<?>> declarations = simplified.collectDeclarations().stream()
				.filter(d -> declared.equals(d.getDestination()))
				.collect(Collectors.toList());
		assertEquals(1, declarations.size());

		List<Scope<Void>> children = simplified.getChildren();
		assertEquals(2, children.size());
		assertTrue(children.get(0).collectDeclarations().contains(declarations.get(0)));
		assertTrue(children.get(1).collectDeclarations().stream().noneMatch(d -> declared.equals(d.getDestination())));
	}

	/**
	 * Evaluates a sum of scaled, shifted reads of one input and compares it with the host's sum.
	 *
	 * @param terms    the number of repeating terms
	 * @param trailing the number of irregular terms after them
	 * @return the measurement of the compilation
	 */
	private CompilationMeasurement verifySum(int terms, int trailing) {
		PackedCollection input = new PackedCollection(shape(SIZE + terms + trailing * trailing)).randFill();
		PackedCollection[] result = new PackedCollection[1];

		CompilationMeasurement measurement = measureCompilation("wideSum" + terms, () -> {
			List<Producer<?>> operands = new ArrayList<>();
			for (int k = 0; k < terms; k++) {
				operands.add(cp(input).subset(shape(SIZE), k).multiply(c(0.125 * (k % 8 + 1))));
			}
			for (int k = 0; k < trailing; k++) {
				operands.add(cp(input).subset(shape(SIZE), k * k).multiply(c(k + 0.3)));
			}

			result[0] = add(operands).evaluate();
			return result[0];
		});

		double[] in = input.toArray();
		double[] out = result[0].toArray();
		for (int i = 0; i < SIZE; i++) {
			double expected = 0.0;
			for (int k = 0; k < terms; k++) expected += in[i + k] * 0.125 * (k % 8 + 1);
			for (int k = 0; k < trailing; k++) expected += in[i + k * k] * (k + 0.3);
			assertEquals("element " + i, expected, out[i], 1e-3 * Math.abs(expected));
		}

		return measurement;
	}

	/**
	 * The source of the kernel for a sum of 8192 terms is longer than that for 2048 terms by only
	 * the digits of its constants, and both compute the sum of the terms.
	 */
	@Test(timeout = 5 * 60000)
	public void sourceDoesNotGrowWithTerms() {
		CompilationMeasurement narrow = verifySum(2048, 0);
		CompilationMeasurement wide = verifySum(8192, 0);
		assertEquals(1, wide.getKernels());
		assertTrue("The kernel should not grow with the number of terms, but " +
						narrow.getSourceChars() + " characters became " + wide.getSourceChars(),
				wide.getSourceChars() < 1.1 * narrow.getSourceChars());
	}

	/** Irregular terms after the repetition are part of the value. */
	@Test(timeout = 5 * 60000)
	public void trailingTermsAreAdded() {
		verifySum(2048, 5);
	}

	/**
	 * An assignment of a wide sum that reads the element it writes, in its first term and in its
	 * last, reads the value the element had before the assignment.
	 */
	@Test(timeout = 5 * 60000)
	public void assignmentReadsItsOwnDestination() {
		int terms = 2048;
		PackedCollection input = new PackedCollection(shape(SIZE + terms)).randFill();
		PackedCollection destination = new PackedCollection(shape(SIZE)).randFill();
		double[] in = input.toArray();
		double[] before = destination.toArray();

		List<Producer<?>> operands = new ArrayList<>();
		operands.add(cp(destination));
		for (int k = 0; k < terms; k++) operands.add(cp(input).subset(shape(SIZE), k));
		operands.add(cp(destination).multiply(c(500.0)));

		a(1, traverseEach(p(destination)), traverseEach(add(operands))).get().run();

		double[] after = destination.toArray();
		for (int i = 0; i < SIZE; i++) {
			double expected = 501.0 * before[i];
			for (int k = 0; k < terms; k++) expected += in[i + k];
			assertEquals("element " + i, expected, after[i], 1e-3 * expected);
		}
	}

	/** A wide sum in the body of an enclosing loop starts again from zero in every iteration. */
	@Test(timeout = 5 * 60000)
	public void enclosingLoopRestartsSum() {
		int terms = 2048;
		int iterations = 3;
		PackedCollection input = new PackedCollection(shape(SIZE + terms)).randFill();
		PackedCollection destination = new PackedCollection(shape(SIZE)).randFill();
		double[] in = input.toArray();
		double[] before = destination.toArray();

		List<Producer<?>> operands = new ArrayList<>();
		for (int k = 0; k < terms; k++) operands.add(cp(input).subset(shape(SIZE), k));
		operands.add(cp(destination));

		new Loop(a(1, traverseEach(p(destination)), traverseEach(add(operands))), iterations).get().run();

		double[] after = destination.toArray();
		for (int i = 0; i < SIZE; i++) {
			double expected = before[i];
			for (int k = 0; k < terms; k++) expected += iterations * in[i + k];
			assertEquals("element " + i, expected, after[i], 1e-3 * expected);
		}
	}

	/**
	 * Runs an assignment that is listed twice in one compiled list, which reads what it writes, and
	 * checks that it took effect twice in every iteration.
	 *
	 * @param terms      the number of terms the assignment adds to its destination
	 * @param iterations the number of times the list is run by an enclosing loop
	 */
	private void verifyListedTwice(int terms, int iterations) {
		PackedCollection input = new PackedCollection(shape(SIZE + terms)).randFill();
		PackedCollection destination = new PackedCollection(shape(SIZE)).randFill();
		double[] in = input.toArray();
		double[] before = destination.toArray();

		List<Producer<?>> operands = new ArrayList<>();
		operands.add(cp(destination));
		for (int k = 0; k < terms; k++) {
			CollectionProducer shared = cp(input).subset(shape(SIZE), 0).multiply(cp(input).subset(shape(SIZE), 1));
			operands.add(exp(shared).multiply(cp(input).subset(shape(SIZE), k)));
		}

		Supplier<Runnable> assignment = a(1, traverseEach(p(destination)), traverseEach(add(operands)));
		OperationList list = new OperationList("Listed Twice");
		list.add(assignment);
		list.add(assignment);
		(iterations > 1 ? new Loop(list, iterations) : list).get().run();

		double[] after = destination.toArray();
		for (int i = 0; i < SIZE; i++) {
			double expected = before[i];
			for (int k = 0; k < terms; k++) expected += 2 * iterations * Math.exp(in[i] * in[i + 1]) * in[i + k];
			assertEquals("element " + i, expected, after[i], 1e-3 * expected);
		}
	}

	/**
	 * One assignment of a wide sum listed twice in a compiled list becomes two scopes, each of which
	 * declares the total of its sum and the common sub-expressions of its statements under names of
	 * its own, and both take effect.
	 */
	@Test(timeout = 5 * 60000)
	public void assignmentListedTwice() {
		verifyListedTwice(2048, 1);
	}

	/**
	 * One assignment of a wide sum listed twice in the body of a loop declares its variables under
	 * names of its own in each place, so the loop-invariant ones can be declared ahead of the loop.
	 */
	@Test(timeout = 5 * 60000)
	public void assignmentListedTwiceInLoop() {
		verifyListedTwice(2048, 3);
	}

	/** A wide sum whose terms do not repeat, inside another computation, has the value of its terms. */
	@Test(timeout = 5 * 60000)
	public void irregularNestedSum() {
		int terms = 2500;
		PackedCollection input = new PackedCollection(shape(SIZE + terms)).randFill();
		List<Producer<?>> operands = new ArrayList<>();
		for (int k = 0; k < terms; k++) {
			operands.add(cp(input).subset(shape(SIZE), k).multiply(c((k + 0.5) / terms)));
		}

		double[] out = sqrt(add(operands)).evaluate().toArray();
		double[] in = input.toArray();
		for (int i = 0; i < SIZE; i++) {
			double expected = 0.0;
			for (int k = 0; k < terms; k++) expected += in[i + k] * (k + 0.5) / terms;
			assertEquals("element " + i, Math.sqrt(expected), out[i], 1e-3 * Math.sqrt(expected));
		}
	}

	/**
	 * An expression of a wide sum that a value uses several times is computed from the whole sum,
	 * including the irregular terms added after the loop, though it is declared only once.
	 */
	@Test(timeout = 5 * 60000)
	public void commonSubexpressionReadsWholeSum() {
		int terms = 2048;
		int trailing = 5;
		int uses = 6;
		PackedCollection input = new PackedCollection(shape(SIZE + terms)).randFill();

		List<Producer<?>> operands = new ArrayList<>();
		for (int k = 0; k < terms; k++) {
			operands.add(cp(input).subset(shape(SIZE), k).multiply(c(1.0 / terms)));
		}
		for (int k = 0; k < trailing; k++) {
			operands.add(cp(input).subset(shape(SIZE), k * k).multiply(c(k + 0.3)));
		}

		CollectionProducer shared = exp(add(operands));
		List<Producer<?>> values = new ArrayList<>();
		for (int k = 0; k < uses; k++) {
			values.add(shared.multiply(cp(input).subset(shape(SIZE), k * k + 1)));
		}

		double[] out = add(values).evaluateExplicit().toArray();
		double[] in = input.toArray();
		for (int i = 0; i < SIZE; i++) {
			double sum = 0.0;
			for (int k = 0; k < terms; k++) sum += in[i + k] / terms;
			for (int k = 0; k < trailing; k++) sum += in[i + k * k] * (k + 0.3);

			double expected = 0.0;
			for (int k = 0; k < uses; k++) expected += Math.exp(sum) * in[i + k * k + 1];
			assertEquals("element " + i, expected, out[i], 1e-3 * expected);
		}
	}

	/**
	 * An ordinary reduction that another computation embeds adds the elements of each row in one
	 * expression, whose terms repeat, so that the kernel is far smaller than one character for
	 * each of them would make it. The graph is evaluated without optimization, which would give
	 * the reduction a kernel of its own.
	 */
	@Test(timeout = 5 * 60000)
	public void embeddedReductionRepeats() {
		int length = 8 * ScopeSettings.maxSumTerms;
		PackedCollection input = new PackedCollection(shape(SIZE, length)).randFill();

		CompilationMeasurement measurement = measureCompilation("embeddedReduction", () ->
				cp(input).traverse(1).sum().multiply(c(2.0)).add(c(1.0)).evaluateExplicit());
		log(measurement.summary());
		assertTrue(measurement.getSourceChars() < length);

		double[] out = measurement.getOutput().toArray();
		double[] in = input.toArray();
		for (int i = 0; i < SIZE; i++) {
			double expected = 1.0;
			for (int k = 0; k < length; k++) expected += 2.0 * in[i * length + k];
			assertEquals("row " + i, expected, out[i], 1e-3 * expected);
		}
	}

	/**
	 * Irregular terms that occur several times over, so that the statements that divide them add
	 * the same terms to the total, are added as many times as they occur.
	 */
	@Test(timeout = 5 * 60000)
	public void recurringIrregularTermsAreAdded() {
		int batch = ScopeSettings.maxSumTerms - 1;
		int batches = 4;
		PackedCollection input = new PackedCollection(shape(SIZE + batch)).randFill();

		List<Producer<?>> operands = new ArrayList<>();
		for (int k = 0; k < batch * batches; k++) {
			int position = k % batch;
			operands.add(cp(input).subset(shape(SIZE), position).multiply(c((position + 0.5) / batch)));
		}

		double[] out = add(operands).evaluate().toArray();
		double[] in = input.toArray();
		for (int i = 0; i < SIZE; i++) {
			double expected = 0.0;
			for (int k = 0; k < batch; k++) expected += batches * in[i + k] * (k + 0.5) / batch;
			assertEquals("element " + i, expected, out[i], 1e-3 * expected);
		}
	}
}
