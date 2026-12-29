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

import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.code.Precision;
import io.almostrealism.expression.ArithmeticGenerator;
import io.almostrealism.expression.ArrayPropertyValue;
import io.almostrealism.expression.BooleanConstant;
import io.almostrealism.expression.Constant;
import io.almostrealism.expression.ConstantValue;
import io.almostrealism.expression.Difference;
import io.almostrealism.expression.Equals;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.Greater;
import io.almostrealism.expression.InstanceReference;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.Less;
import io.almostrealism.expression.LongConstant;
import io.almostrealism.expression.Mask;
import io.almostrealism.expression.Mod;
import io.almostrealism.expression.NAryExpression;
import io.almostrealism.expression.OffsetValue;
import io.almostrealism.expression.Product;
import io.almostrealism.expression.Quotient;
import io.almostrealism.expression.SizeValue;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.expression.Sum;
import io.almostrealism.expression.Tangent;
import io.almostrealism.expression.UnaryExpression;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Method;
import io.almostrealism.scope.ScopeSettings;
import io.almostrealism.scope.Variable;
import io.almostrealism.sequence.ArithmeticIndexSequence;
import io.almostrealism.sequence.DefaultIndex;
import io.almostrealism.sequence.Index;
import io.almostrealism.sequence.IndexChild;
import io.almostrealism.sequence.IndexSequence;
import io.almostrealism.sequence.IndexValues;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Verifies the structural primitives every {@link Expression} node relies on: the tree
 * metrics computed when a node is constructed, structural equality and its hash, structural
 * matching, the identical-children shortcut of {@link Expression#generate(List)}, the child
 * predicates of n-ary expressions, the subtree reference queries, and the queries that
 * indices and constants answer for themselves.
 *
 * <p>Compilation constructs and compares millions of nodes, so these primitives are written
 * as single passes over the children. These tests pin their results against the definitions
 * they implement, independently of how the passes are written.</p>
 */
public class ExpressionStructureTests extends TestSuiteBase implements ExpressionFeatures {

	/**
	 * Returns a fresh integer reference leaf with the given name, distinct from any other
	 * instance with the same name.
	 *
	 * @param name the name of the referenced value
	 * @return a new reference expression
	 */
	private Expression<Integer> ref(String name) {
		return new StaticReference<>(Integer.class, name);
	}

	/**
	 * Returns {@code (x + y) * kernel} built from fresh leaves, so that two calls produce
	 * structurally equal trees with no shared nodes.
	 *
	 * @return a new two-level expression tree
	 */
	private Expression<?> tree() {
		return Product.of(Sum.of(ref("x"), ref("y")), kernel());
	}

	/**
	 * Returns a reference to the element of the given array at a constant position, whose
	 * index is that same position.
	 *
	 * @param array    the referenced array
	 * @param position the position of the element
	 * @return a new reference to the element
	 */
	private Expression<Double> element(ArrayVariable<Double> array, int position) {
		return new InstanceReference<>(array, e(position), e(position));
	}

	/**
	 * Returns the sum of the given operands, which must not simplify to anything other
	 * than a {@link Sum}.
	 *
	 * @param operands the operands
	 * @return the sum
	 */
	private Sum<?> sum(Expression<?>... operands) {
		Expression<?> result = Sum.of(operands);
		Assert.assertTrue(result instanceof Sum);
		return (Sum<?>) result;
	}

	/**
	 * Asserts that the depth, node count, and total compute cost of {@code e} and of every
	 * node beneath it follow from the corresponding values of their children.
	 *
	 * @param e the root of the tree to check
	 */
	private void assertMetricsFollowChildren(Expression<?> e) {
		int depth = -1;
		int nodes = 1;
		long cost = e.getComputeCost();

		for (Expression<?> child : e.getChildren()) {
			assertMetricsFollowChildren(child);
			depth = Math.max(depth, child.treeDepth());
			nodes += child.countNodes();
			cost += child.totalComputeCost();
		}

		Assert.assertEquals(depth + 1, e.treeDepth());
		Assert.assertEquals(nodes, e.countNodes());
		Assert.assertEquals(cost, e.totalComputeCost());
	}

	/**
	 * Depth, node count, and compute cost recorded at construction agree with the children
	 * at every level of a tree several levels deep.
	 */
	@Test(timeout = 30000)
	public void constructionMetricsFollowChildren() {
		Expression<?> deep = Sum.of(tree(), Product.of(ref("z"), ref("w")), kernel());
		assertMetricsFollowChildren(deep);
		Assert.assertEquals(3, deep.treeDepth());
	}

	/**
	 * A tree containing a {@link Long} value anywhere reports it, and a tree of integer
	 * values does not.
	 */
	@Test(timeout = 30000)
	public void longTypePropagatesToAncestors() {
		Expression<?> longLeaf = new StaticReference<>(Long.class, "n");
		Assert.assertTrue(longLeaf.containsLong());
		Assert.assertTrue(Sum.of(ref("x"), longLeaf).containsLong());
		Assert.assertTrue(Product.of(Sum.of(ref("x"), longLeaf), ref("y")).containsLong());
		Assert.assertFalse(tree().containsLong());
	}

	/**
	 * Independently built trees with the same structure are equal and hash alike, while a
	 * difference in a deep leaf or in an operator makes them unequal.
	 */
	@Test(timeout = 30000)
	public void structuralEqualityComparesEveryChild() {
		Expression<?> a = tree();
		Expression<?> b = tree();

		Assert.assertNotSame(a, b);
		Assert.assertEquals(a, b);
		Assert.assertEquals(b, a);
		Assert.assertEquals(a.hashCode(), b.hashCode());

		Assert.assertNotEquals(a, Product.of(Sum.of(ref("x"), ref("z")), kernel()));
		Assert.assertNotEquals(Sum.of(ref("x"), ref("y")), Product.of(ref("x"), ref("y")));
		Assert.assertNotEquals(Sum.of(ref("x"), ref("y")), Sum.of(ref("x"), ref("y"), ref("z")));
	}

	/**
	 * Two expressions match where they are the same term: leaves where they are equal, and
	 * expressions of the same kind where every child matches. Expressions of different kinds
	 * or with different numbers of children never match, and the match of two different
	 * indices is a condition on their values rather than a constant.
	 */
	@Test(timeout = 30000)
	public void expressionsMatchChildByChild() {
		Assert.assertEquals(Optional.of(true), e(3).matches(e(3)).booleanValue());
		Assert.assertEquals(Optional.of(false), e(3).matches(e(4)).booleanValue());
		Assert.assertEquals(Optional.of(false), e(3).matches(e(3.0)).booleanValue());

		Assert.assertEquals(Optional.of(true), tree().matches(tree()).booleanValue());
		Assert.assertEquals(Optional.of(false), Sum.of(ref("x"), e(1)).matches(Sum.of(ref("x"), e(2))).booleanValue());
		Assert.assertEquals(Optional.of(false), Sum.of(ref("x"), ref("y")).matches(Product.of(ref("x"), ref("y"))).booleanValue());
		Assert.assertEquals(Optional.of(false), Sum.of(ref("x"), ref("y")).matches(Sum.of(ref("x"), ref("y"), ref("z"))).booleanValue());

		DefaultIndex i = new DefaultIndex("i", 8);
		DefaultIndex j = new DefaultIndex("j", 8);
		Assert.assertTrue(i.matches(j).booleanValue().isEmpty());
		Assert.assertEquals(i.eq(j), i.matches(j));
	}

	/**
	 * A reference matches a reference to a variable of the same name wherever their indices
	 * are equal, and never matches a reference to a variable of another name, or an
	 * expression that is not a reference at all.
	 */
	@Test(timeout = 30000)
	public void referencesMatchTheSameVariableAtEqualIndices() {
		ArrayVariable<Double> a = new ArrayVariable<>(Double.class, "a", e(8));
		ArrayVariable<Double> sameName = new ArrayVariable<>(Double.class, "a", e(8));
		ArrayVariable<Double> b = new ArrayVariable<>(Double.class, "b", e(8));

		Assert.assertEquals(Optional.of(true), element(a, 2).matches(element(a, 2)).booleanValue());
		Assert.assertEquals(Optional.of(true), element(a, 2).matches(element(sameName, 2)).booleanValue());
		Assert.assertEquals(Optional.of(false), element(a, 2).matches(element(a, 3)).booleanValue());
		Assert.assertEquals(Optional.of(false), element(a, 2).matches(element(b, 2)).booleanValue());
		Assert.assertEquals(Optional.of(false), element(a, 2).matches(e(2)).booleanValue());
		Assert.assertEquals(Optional.of(false), e(2).matches(element(a, 2)).booleanValue());

		DefaultIndex i = new DefaultIndex("i", 8);
		Expression<Boolean> match = element(a, 2).matches(new InstanceReference<>(a, i, i));
		Assert.assertTrue(match.booleanValue().isEmpty());
		Assert.assertEquals(e(2).eq(i), match);
	}

	/**
	 * A reference without an index, such as the whole-variable reference a variable gives out
	 * for itself, matches another such reference to the same variable and never matches a
	 * reference to one of its elements.
	 */
	@Test(timeout = 30000)
	public void referencesWithoutIndexMatchByReferent() {
		ArrayVariable<Double> a = new ArrayVariable<>(Double.class, "a", e(8));
		Variable<Integer, ?> s = Variable.integer("s");

		Assert.assertEquals(Optional.of(true), a.ref().matches(a.ref()).booleanValue());
		Assert.assertEquals(Optional.of(true), s.ref().matches(s.ref()).booleanValue());
		Assert.assertEquals(Optional.of(false), a.ref().matches(element(a, 2)).booleanValue());
		Assert.assertEquals(Optional.of(false), element(a, 2).matches(a.ref()).booleanValue());
	}

	/**
	 * Three expressions are a progression when they differ only in integer constants that advance
	 * evenly, and the member of a progression at a position advances each such constant by the
	 * position times its step while keeping everything else.
	 */
	@Test(timeout = 30000)
	public void expressionsThatAdvanceEvenlyAreAProgression() {
		ArrayVariable<Double> a = new ArrayVariable<>(Double.class, "a", e(32));
		ArrayVariable<Double> b = new ArrayVariable<>(Double.class, "b", e(32));
		Expression<Double> scale = new StaticReference<>(Double.class, "scale");

		Assert.assertTrue(element(a, 2).multiply(scale)
				.isProgression(element(a, 5).multiply(scale), element(a, 8).multiply(scale)));
		Assert.assertTrue(element(a, 4).isProgression(element(a, 4), element(a, 4)));
		Assert.assertFalse(element(a, 2).isProgression(element(a, 5), element(a, 9)));
		Assert.assertFalse(element(a, 2).isProgression(element(b, 5), element(a, 8)));
		Assert.assertFalse(element(a, 2).multiply(scale)
				.isProgression(element(a, 5).multiply(scale), element(a, 8)));
		Assert.assertFalse(new StaticReference<>(Double.class, "x")
				.isProgression(new StaticReference<>(Double.class, "y"), new StaticReference<>(Double.class, "z")));

		DefaultIndex position = new DefaultIndex("k", 10);
		Expression<?> member = element(a, 2).multiply(scale)
				.progressionMember(element(a, 5).multiply(scale), position);
		Assert.assertTrue(member.getChildren().contains(scale));

		InstanceReference<?, ?> reference = (InstanceReference<?, ?>) member.getChildren().stream()
				.filter(InstanceReference.class::isInstance).findFirst().orElseThrow();
		Assert.assertTrue(reference.containsReference(a));
		Assert.assertTrue(reference.getIndex().containsIndex(position));
		Assert.assertEquals(new ArithmeticIndexSequence(2, 3, 1, 10, 10).getExpression(position, true),
				e(2).progressionMember(e(5), position));

		Assert.assertSame(scale, scale.progressionMember(scale, position));
	}

	/**
	 * Expressions that cannot begin a progression have no member at a position: asking for one is
	 * refused rather than answered with an expression that drops or misplaces part of either.
	 */
	@Test(timeout = 30000)
	public void expressionsThatCannotBeginAProgressionHaveNoMember() {
		ArrayVariable<Double> a = new ArrayVariable<>(Double.class, "a", e(32));
		ArrayVariable<Double> b = new ArrayVariable<>(Double.class, "b", e(32));
		Expression<Double> scale = new StaticReference<>(Double.class, "scale");
		DefaultIndex position = new DefaultIndex("k", 10);

		assertNoMember(element(a, 2), element(b, 5), position);
		assertNoMember(new StaticReference<>(Double.class, "x"),
				new StaticReference<>(Double.class, "y"), position);
		assertNoMember(element(a, 2).multiply(scale), element(a, 5), position);
		assertNoMember(e(2), e(5), new DefaultIndex("u"));
	}

	/**
	 * Asserts that {@code next} cannot follow {@code first} in a progression over {@code position}.
	 *
	 * @param first    the member at position zero
	 * @param next     the member at position one
	 * @param position the position of a member
	 */
	private void assertNoMember(Expression<?> first, Expression<?> next, DefaultIndex position) {
		Assert.assertThrows(IllegalArgumentException.class, () -> first.progressionMember(next, position));
	}

	/**
	 * The offset of an array is a typed {@link OffsetValue} naming that array, not a bare
	 * reference to a name: it renders as the {@code <name>Offset} parameter of generated code,
	 * depends on its array, is never negative, and cannot be assigned.
	 */
	@Test(timeout = 30000)
	public void offsetValueNamesItsArray() {
		ArrayVariable<Double> a = new ArrayVariable<>(Double.class, "a", e(8));
		ArrayVariable<Double> b = new ArrayVariable<>(Double.class, "b", e(8));

		Expression<Integer> offset = a.getOffsetValue();
		Assert.assertTrue(offset instanceof OffsetValue);
		Assert.assertSame(a, ((OffsetValue) offset).getArray());
		Assert.assertEquals("aOffset", offset.getExpression(new LanguageOperationsStub()));
		Assert.assertTrue(offset.getDependencies().contains(a));
		Assert.assertFalse(offset.getDependencies().contains(b));
		Assert.assertEquals(OptionalLong.of(0), offset.lowerBound(null));

		Assert.assertTrue(offset.compare(a.getOffsetValue()));
		Assert.assertFalse(offset.compare(b.getOffsetValue()));
		Assert.assertThrows(UnsupportedOperationException.class, () -> offset.assign(e(1)));
	}

	/**
	 * The size of an array shares the array-property contract of its offset: it names its
	 * array, depends on it alone, has no known upper bound, is never negative, cannot be
	 * assigned, and is distinct from the offset of the same array.
	 */
	@Test(timeout = 30000)
	public void sizeValueNamesItsArray() {
		ArrayVariable<Double> a = new ArrayVariable<>(Double.class, "a", e(8));
		ArrayVariable<Double> b = new ArrayVariable<>(Double.class, "b", e(8));

		Expression<Integer> size = a.length();
		Assert.assertTrue(size instanceof SizeValue);
		Assert.assertTrue(size instanceof ArrayPropertyValue);
		Assert.assertSame(a, ((ArrayPropertyValue) size).getArray());
		Assert.assertEquals("aSize", size.getExpression(new LanguageOperationsStub()));
		Assert.assertTrue(size.getDependencies().contains(a));
		Assert.assertFalse(size.getDependencies().contains(b));
		Assert.assertEquals(OptionalLong.of(0), size.lowerBound(null));
		Assert.assertFalse(size.upperBound(null).isPresent());

		Assert.assertTrue(a.getOffsetValue() instanceof ArrayPropertyValue);
		Assert.assertFalse(size.compare(a.getOffsetValue()));
		Assert.assertFalse(size.compare(b.length()));
		Assert.assertThrows(UnsupportedOperationException.class, () -> size.assign(e(1)));
	}

	/**
	 * Element references that carry no supplementary index match where their positions are
	 * equal, rather than at every position, and never match an element reference that does
	 * carry a supplementary index.
	 */
	@Test(timeout = 30000)
	public void referencesWithoutIndexMatchByPosition() {
		ArrayVariable<Double> a = new ArrayVariable<>(Double.class, "a", e(8));

		Assert.assertEquals(Optional.of(true), new InstanceReference<>(a, e(2), null)
				.matches(new InstanceReference<>(a, e(2), null)).booleanValue());
		Assert.assertEquals(Optional.of(false), new InstanceReference<>(a, e(2), null)
				.matches(new InstanceReference<>(a, e(3), null)).booleanValue());
		Assert.assertEquals(Optional.of(false), a.ref()
				.matches(new InstanceReference<>(a, e(2), null)).booleanValue());
		Assert.assertEquals(Optional.of(false), element(a, 2)
				.matches(new InstanceReference<>(a, e(2), null)).booleanValue());

		DefaultIndex i = new DefaultIndex("i", 8);
		Assert.assertEquals(e(2).eq(i), new InstanceReference<>(a, e(2), null)
				.matches(new InstanceReference<>(a, i, null)));
	}

	/**
	 * An element reference whose position is substituted is the reference to the element at the
	 * new position: it equals and matches that reference, and no longer matches the reference to
	 * the element it was made from.
	 */
	@Test(timeout = 30000)
	public void substitutedPositionReferencesTheNewElement() {
		ArrayVariable<Double> a = new ArrayVariable<>(Double.class, "a", e(8));
		DefaultIndex i = new DefaultIndex("i", 8);

		Expression<?> substituted = a.reference(i).withIndex(i, 3);
		Assert.assertEquals(a.reference(e(3)), substituted);
		Assert.assertEquals(Optional.of(true), substituted.matches(a.reference(e(3))).booleanValue());

		Expression<?> moved = a.reference(e(2)).generate(List.of(e(3)));
		Assert.assertEquals(a.reference(e(3)), moved);
		Assert.assertNotEquals(a.reference(e(2)).matches(a.reference(e(2))), moved.matches(a.reference(e(2))));
	}

	/**
	 * Two nodes of the same class over the same children are different terms when the state
	 * the node carries itself differs: the operator of an n-ary or unary expression, whether
	 * a comparison is inclusive, whether a tangent is hyperbolic, or the function a call
	 * invokes. Such pairs neither match nor compare equal, while the same pairs with equal
	 * state match unconditionally.
	 */
	@Test(timeout = 30000)
	public void nodesWithDifferentAttributesNeverMatch() {
		Expression<Double> d = new StaticReference<>(Double.class, "d");

		assertAttributesDistinguish(
				new NAryExpression<>(Integer.class, "&", ref("x"), ref("y")),
				new NAryExpression<>(Integer.class, "|", ref("x"), ref("y")),
				new NAryExpression<>(Integer.class, "&", ref("x"), ref("y")));
		assertAttributesDistinguish(
				new UnaryExpression<>(Integer.class, "-", ref("x")),
				new UnaryExpression<>(Integer.class, "~", ref("x")),
				new UnaryExpression<>(Integer.class, "-", ref("x")));
		assertAttributesDistinguish(
				new Less(ref("x"), ref("y"), false),
				new Less(ref("x"), ref("y"), true),
				new Less(ref("x"), ref("y"), false));
		assertAttributesDistinguish(
				new Greater(ref("x"), ref("y"), true),
				new Greater(ref("x"), ref("y"), false),
				new Greater(ref("x"), ref("y"), true));
		assertAttributesDistinguish(Tangent.of(d, false), Tangent.of(d, true), Tangent.of(d, false));
		assertAttributesDistinguish(
				new Method<>(Double.class, "sin", d),
				new Method<>(Double.class, "cos", d),
				new Method<>(Double.class, "sin", d));
		assertAttributesDistinguish(
				new Method<>(Double.class, "a", "f", d),
				new Method<>(Double.class, "b", "f", d),
				new Method<>(Double.class, "a", "f", d));
	}

	/**
	 * Two calls to the same function on the same member with the same arguments are still
	 * different terms when they declare different result types, since they are rendered
	 * and evaluated as values of different types. {@link Method#compare(Expression)} and
	 * {@link Method#matches(Expression)} must agree on this.
	 */
	@Test(timeout = 30000)
	public void methodsWithDifferentResultTypesAreDifferentTerms() {
		Expression<Double> d = new StaticReference<>(Double.class, "d");

		assertAttributesDistinguish(
				new Method<>(Double.class, "f", d),
				new Method<>(Integer.class, "f", d),
				new Method<>(Double.class, "f", d));
		assertAttributesDistinguish(
				new Method<>(Long.class, "a", "f", d),
				new Method<>(Double.class, "a", "f", d),
				new Method<>(Long.class, "a", "f", d));
	}

	/**
	 * Two static references rendering the same code are still different terms when they
	 * declare different result types, so {@link StaticReference#compare(Expression)} agrees
	 * with {@link StaticReference#matches(Expression)} and incompatible references are never
	 * deduplicated.
	 */
	@Test(timeout = 30000)
	public void staticReferencesWithDifferentResultTypesAreDifferentTerms() {
		assertAttributesDistinguish(
				new StaticReference<>(Integer.class, "x"),
				new StaticReference<>(Double.class, "x"),
				new StaticReference<>(Integer.class, "x"));
		Assert.assertNotEquals(new StaticReference<>(Integer.class, "x"),
				new StaticReference<>(Integer.class, "y"));
	}

	/**
	 * A mask compared against a constant reduces to the mask only when the constant equals
	 * the masked value. Integral values are compared exactly, so two {@code long} values
	 * that round to the same {@code double} are not confused, while fractional values are
	 * still compared as floating-point numbers.
	 */
	@Test(timeout = 30000)
	public void maskEqualityComparesIntegralValuesExactly() {
		Expression<Boolean> guard = kernel().lessThan(e(3));

		Mask<?> large = (Mask<?>) Mask.of(guard, new LongConstant(9007199254740993L));
		Assert.assertEquals(Optional.empty(), large.equalityWith(new LongConstant(9007199254740992L)));
		Assert.assertEquals(Optional.of(large), large.equalityWith(new LongConstant(9007199254740993L)));

		Mask<?> integral = (Mask<?>) Mask.of(guard, e(2));
		Assert.assertEquals(Optional.of(integral), integral.equalityWith(e(2.0)));
		Assert.assertEquals(Optional.empty(), integral.equalityWith(e(3)));

		Mask<?> fractional = (Mask<?>) Mask.of(guard, e(1.5));
		Assert.assertEquals(Optional.of(fractional), fractional.equalityWith(e(1.5)));
		Assert.assertEquals(Optional.empty(), fractional.equalityWith(e(2.5)));
		Assert.assertEquals(Optional.empty(), fractional.equalityWith(ref("x")));
	}

	/**
	 * {@link Greater#of(Expression, Expression, boolean)} and
	 * {@link Less#of(Expression, Expression, boolean)} fold two constant operands into the
	 * {@link BooleanConstant} the comparison evaluates to, honouring the strict/inclusive
	 * distinction at equality, and keep a comparison node when either operand is not
	 * constant.
	 */
	@Test(timeout = 30000)
	public void comparisonsFoldConstantOperands() {
		assertFolded(true, Greater.of(e(3), e(2), false));
		assertFolded(false, Greater.of(e(2), e(3), false));
		assertFolded(false, Greater.of(e(2), e(2), false));
		assertFolded(true, Greater.of(e(2), e(2), true));
		assertFolded(false, Greater.of(e(-1.5), e(2.0), true));

		assertFolded(true, Less.of(e(2), e(3), false));
		assertFolded(false, Less.of(e(3), e(2), false));
		assertFolded(false, Less.of(e(2), e(2), false));
		assertFolded(true, Less.of(e(2), e(2), true));
		assertFolded(true, Less.of(e(-1.5), e(2.0), true));

		Assert.assertTrue(Greater.of(ref("x"), e(2), true) instanceof Greater);
		Assert.assertTrue(Greater.of(e(2), ref("x"), false) instanceof Greater);
		Assert.assertTrue(Less.of(ref("x"), e(2), true) instanceof Less);
		Assert.assertTrue(Less.of(e(2), ref("x"), false) instanceof Less);
	}

	/**
	 * Asserts that {@code folded} is a {@link BooleanConstant} holding {@code expected}.
	 *
	 * @param expected the value the folded comparison must hold
	 * @param folded   the result of a comparison factory applied to constant operands
	 */
	private static void assertFolded(boolean expected, Expression<Boolean> folded) {
		Assert.assertTrue(folded instanceof BooleanConstant);
		Assert.assertEquals(Optional.of(expected), folded.booleanValue());
	}

	/**
	 * Two nodes of the same class, operator and children that produce different result
	 * types are different terms, so they neither match nor compare equal.
	 */
	@Test(timeout = 30000)
	public void nodesWithDifferentTypesNeverMatch() {
		Expression<Integer> a = new NAryExpression<>(Integer.class, "&", ref("x"), ref("y"));
		Expression<Long> b = new NAryExpression<>(Long.class, "&", ref("x"), ref("y"));

		Assert.assertEquals(Optional.of(false), a.matches(b).booleanValue());
		Assert.assertEquals(Optional.of(false), b.matches(a).booleanValue());
		Assert.assertNotEquals(a, b);
	}

	/**
	 * Asserts that {@code a} and {@code different}, which differ only in node-local state,
	 * never match and are not equal, and that {@code a} and {@code same} match
	 * unconditionally and are equal.
	 *
	 * @param a         the expression under test
	 * @param different an expression of the same class and children with different state
	 * @param same      an expression structurally identical to {@code a}
	 */
	private void assertAttributesDistinguish(Expression<?> a, Expression<?> different, Expression<?> same) {
		Assert.assertSame(a.getClass(), different.getClass());
		Assert.assertEquals(Optional.of(false), a.matches(different).booleanValue());
		Assert.assertEquals(Optional.of(false), different.matches(a).booleanValue());
		Assert.assertNotEquals(a, different);

		Assert.assertEquals(Optional.of(true), a.matches(same).booleanValue());
		Assert.assertEquals(a, same);
	}

	/**
	 * A reference is rendered by the variable it refers to: an array element is dereferenced
	 * at its position, a whole array and a variable that is not an array are rendered by name.
	 */
	@Test(timeout = 30000)
	public void referencesAreRenderedByTheirReferent() {
		LanguageOperations lang = new LanguageOperationsStub();
		ArrayVariable<Double> a = new ArrayVariable<>(Double.class, "a", e(8));

		Assert.assertEquals("a[2]", element(a, 2).getExpression(lang));
		Assert.assertEquals("a", a.ref().getExpression(lang));
		Assert.assertEquals("s", Variable.integer("s").ref().getExpression(lang));
	}

	/**
	 * Regenerating a node from its own children returns the node itself, while a changed
	 * child produces a new node that includes the replacement.
	 */
	@Test(timeout = 30000)
	public void generateReusesNodeWhenChildrenAreIdentical() {
		Expression<?> sum = Sum.of(ref("x"), ref("y"));
		Assert.assertSame(sum, sum.generate(sum.getChildren()));
		Assert.assertSame(sum, sum.generate(new ArrayList<>(sum.getChildren())));

		List<Expression<?>> changed = new ArrayList<>(sum.getChildren());
		changed.set(0, ref("w"));

		Expression<?> regenerated = sum.generate(changed);
		Assert.assertNotSame(sum, regenerated);
		Assert.assertTrue(regenerated.contains(ref("w")));
		Assert.assertNotEquals(sum, regenerated);
	}

	/**
	 * An n-ary expression is possibly negative exactly when one of its operands is, and has
	 * a value for given index values exactly when all of its operands do.
	 */
	@Test(timeout = 30000)
	public void naryPredicatesConsultEveryOperand() {
		Assert.assertFalse(Sum.of(kernel(), e(3)).isPossiblyNegative());
		Assert.assertTrue(Sum.of(kernel(), e(-3)).isPossiblyNegative());

		Expression<?> offset = Sum.of(kernel(), e(3));
		Assert.assertTrue(offset.isValue(new IndexValues(0)));
		Assert.assertFalse(offset.isValue(new IndexValues()));
		Assert.assertFalse(Sum.of(kernel(), ref("x")).isValue(new IndexValues(0)));
	}

	/**
	 * The reference queries find subexpressions, indices, and names anywhere in the
	 * subtree, and report a tree as loop-variant exactly when it refers to something the
	 * loop changes.
	 */
	@Test(timeout = 30000)
	public void referenceQueriesSearchTheWholeSubtree() {
		Expression<?> tree = tree();

		Assert.assertTrue(tree.contains(Sum.of(ref("x"), ref("y"))));
		Assert.assertFalse(tree.contains(ref("z")));
		Assert.assertTrue(tree.containsIndex(kernel()));
		Assert.assertFalse(Sum.of(ref("x"), ref("y")).containsIndex(kernel()));
		Assert.assertTrue(tree.containsReference(Set.of("y")));
		Assert.assertFalse(tree.containsReference(Set.of("z")));

		Set<String> names = new HashSet<>();
		tree.appendReferencedNames(names);
		Assert.assertTrue(names.containsAll(Set.of("x", "y")));

		Assert.assertFalse(tree.isLoopInvariant(Set.of("x"), Collections.emptyList(), Collections.emptyList()));
		Assert.assertTrue(tree.isLoopInvariant(Set.of("z"), Collections.emptyList(), Collections.emptyList()));
		Assert.assertFalse(tree.isLoopInvariant(Set.of("z"), Collections.emptyList(), List.of(kernel())));
	}

	/**
	 * An index answers the reference queries for itself: a named index and a child index
	 * each contain an index with their own name and contribute that name to the referenced
	 * names, and a child index also reaches the indices it is composed of.
	 */
	@Test(timeout = 30000)
	public void indicesAnswerReferenceQueriesForThemselves() {
		DefaultIndex row = new DefaultIndex("row", 4);
		DefaultIndex col = new DefaultIndex("col", 3);
		IndexChild cell = Index.child(row, col);
		Expression<?> scaled = Product.of(cell, ref("x"));

		Assert.assertTrue(row.containsIndex(new DefaultIndex("row")));
		Assert.assertFalse(row.containsIndex(col));
		Assert.assertTrue(cell.containsIndex(cell));
		Assert.assertTrue(cell.containsIndex(row));
		Assert.assertTrue(cell.containsIndex(col));
		Assert.assertFalse(cell.containsIndex(new DefaultIndex("other")));
		Assert.assertTrue(scaled.containsIndex(cell));

		Set<String> names = new HashSet<>();
		scaled.appendReferencedNames(names);
		Assert.assertEquals(Set.of(cell.getName(), "row", "col", "x"), names);
	}

	/**
	 * An index substitutes itself: a named index, a kernel index, and a child index are each
	 * replaced by the given expression when the index being replaced has their name, are left
	 * unchanged by an index they do not contain, and a child index passes a substitution for
	 * one of the indices it is composed of on to that index.
	 */
	@Test(timeout = 30000)
	public void indicesSubstituteThemselves() {
		DefaultIndex row = new DefaultIndex("row", 4);
		DefaultIndex col = new DefaultIndex("col", 3);
		IndexChild cell = Index.child(row, col);
		Expression<?> replacement = ref("y");

		Assert.assertSame(replacement, row.withIndex(new DefaultIndex("row"), replacement));
		Assert.assertSame(row, row.withIndex(col, replacement));
		Assert.assertSame(replacement, kernel().withIndex(kernel(), replacement));
		Assert.assertSame(replacement, cell.withIndex(cell, replacement));
		Assert.assertSame(cell, cell.withIndex(new DefaultIndex("other"), replacement));
		Assert.assertEquals(OptionalInt.of(11), cell.withIndex(row, e(3)).withIndex(col, e(2)).intValue());
	}

	/**
	 * An index reports itself as the only index it references, and needs every one of its
	 * values, and no value of any other index, to produce all of its values.
	 */
	@Test(timeout = 30000)
	public void indicesAnswerIndexQueriesForThemselves() {
		DefaultIndex row = new DefaultIndex("row", 4);
		DefaultIndex col = new DefaultIndex("col", 3);
		IndexChild cell = Index.child(row, col);

		Assert.assertEquals(Set.of(row), row.getIndices());
		Assert.assertEquals(Set.of(kernel()), kernel().getIndices());
		Assert.assertEquals(Set.of(cell), cell.getIndices());
		Assert.assertEquals(Set.of(cell), Product.of(cell, ref("x")).getIndices());
		Assert.assertTrue(ref("x").getIndices().isEmpty());

		Assert.assertEquals(Set.of(0, 1, 2, 3), row.getIndexOptions(new DefaultIndex("row", 4)).orElseThrow()
				.intValues().boxed().collect(Collectors.toSet()));
		Assert.assertTrue(row.getIndexOptions(col).orElseThrow().isEmpty());
		Assert.assertTrue(new DefaultIndex("free").getIndexOptions(new DefaultIndex("free")).isEmpty());
	}

	/**
	 * A child index is opaque to index-domain analysis, like any other index: producing all
	 * of its values requires every one of its own positions, up to the product of the limits
	 * it is composed of, and no value of the parent or child index. Expressions over a child
	 * index combine that domain, and an unbounded child index has no enumerable domain.
	 */
	@Test(timeout = 30000)
	public void childIndexAnswersIndexOptionsForItself() {
		DefaultIndex row = new DefaultIndex("row", 4);
		DefaultIndex col = new DefaultIndex("col", 3);
		IndexChild cell = Index.child(row, col);

		Set<Integer> positions = new HashSet<>();
		for (int i = 0; i < 12; i++) positions.add(i);

		Assert.assertEquals(positions, cell.getIndexOptions(cell).orElseThrow()
				.intValues().boxed().collect(Collectors.toSet()));
		Assert.assertEquals(positions, Product.of(cell, ref("x")).getIndexOptions(cell).orElseThrow()
				.intValues().boxed().collect(Collectors.toSet()));
		Assert.assertTrue(cell.getIndexOptions(row).orElseThrow().isEmpty());
		Assert.assertTrue(cell.getIndexOptions(col).orElseThrow().isEmpty());
		Assert.assertTrue(cell.getIndexOptions(new DefaultIndex("other", 5)).orElseThrow().isEmpty());

		IndexChild unbounded = Index.child(new DefaultIndex("free"), col);
		Assert.assertTrue(unbounded.getIndexOptions(unbounded).isEmpty());
	}

	/**
	 * An expression without a domain analysis of its own needs every value of an index that
	 * any of its operands needs: the same values whether one operand already needs all of
	 * them (a constant needs none) or only the operands together do. An operand without an
	 * enumerable domain, or a union of {@link ScopeSettings#indexOptionLimit} values, leaves
	 * the expression without one.
	 */
	@Test(timeout = 30000)
	public void operandsCombineIndexOptionsIntoTheirUnion() {
		DefaultIndex row = new DefaultIndex("row", 4);
		Expression<?> residues = row.imod(2);
		Expression<?> halves = row.divide(2);
		Assert.assertEquals(Set.of(0, 1), distinctValues(residues.getIndexOptions(row).orElseThrow()));
		Assert.assertEquals(Set.of(0, 2), distinctValues(halves.getIndexOptions(row).orElseThrow()));

		Assert.assertEquals(Set.of(0, 1, 2, 3), distinctValues(Product.of(row, e(3)).getIndexOptions(row).orElseThrow()));
		Assert.assertEquals(Set.of(0, 1, 2, 3), distinctValues(Product.of(row, residues).getIndexOptions(row).orElseThrow()));
		Assert.assertEquals(Set.of(0, 1, 2), distinctValues(Product.of(residues, halves).getIndexOptions(row).orElseThrow()));
		Assert.assertEquals(Set.of(0, 1, 2), distinctValues(Product.of(halves, e(5), residues).getIndexOptions(row).orElseThrow()));
		Assert.assertTrue(Product.of(e(3), ref("x")).getIndexOptions(row).orElseThrow().isEmpty());

		DefaultIndex free = new DefaultIndex("free");
		Assert.assertTrue(Product.of(free, e(3)).getIndexOptions(free).isEmpty());

		DefaultIndex wide = new DefaultIndex("wide", ScopeSettings.indexOptionLimit);
		Assert.assertEquals((long) ScopeSettings.indexOptionLimit, wide.getIndexOptions(wide).orElseThrow().distinctCount());
		Assert.assertTrue(Product.of(wide, e(3)).getIndexOptions(wide).isEmpty());
	}

	/**
	 * Returns the distinct values of an index domain, whose positions carry no meaning.
	 *
	 * @param options the domain returned by {@link Expression#getIndexOptions}
	 * @return the set of values the domain takes
	 */
	private static Set<Integer> distinctValues(IndexSequence options) {
		return options.values().map(Number::intValue).collect(Collectors.toSet());
	}

	/**
	 * Indices and constants are never targets of series simplification, which could only
	 * reproduce them, while any other expression defers to the configured policy.
	 */
	@Test(timeout = 30000)
	public void indicesAndConstantsAreNotSeriesTargets() {
		DefaultIndex col = new DefaultIndex("col", 3);

		Assert.assertFalse(col.isSeriesSimplificationTarget(0));
		Assert.assertFalse(kernel().isSeriesSimplificationTarget(0));
		Assert.assertFalse(Index.child(new DefaultIndex("row", 4), col).isSeriesSimplificationTarget(0));
		Assert.assertFalse(Index.child(kernel(), col).isSeriesSimplificationTarget(0));
		Assert.assertFalse(e(3).isSeriesSimplificationTarget(0));

		Expression<?> tree = tree();
		Assert.assertEquals(ScopeSettings.isSeriesSimplificationTarget(tree, 0), tree.isSeriesSimplificationTarget(0));
	}

	/**
	 * An integer quotient evaluates to an {@link Integer}, the Java type of its result type,
	 * even though the division is carried out in {@code long} arithmetic.
	 */
	@Test(timeout = 30000)
	public void integerQuotientEvaluatesToItsResultType() {
		Assert.assertEquals(Integer.valueOf(3), kernel().divide(e(2)).value(new IndexValues(7)));
	}

	/**
	 * A constant decides equality by its own value: the same kind of constant holding the
	 * same value is equal and hashes alike, while a different value, a different kind of
	 * constant, or a constant holding a value of arbitrary type is simply unequal.
	 */
	@Test(timeout = 30000)
	public void constantsCompareByTheirOwnValue() {
		Assert.assertTrue(new BooleanConstant(true).equals(new BooleanConstant(true)));
		Assert.assertEquals(new BooleanConstant(true).hashCode(), new BooleanConstant(true).hashCode());
		Assert.assertFalse(new BooleanConstant(true).equals(new BooleanConstant(false)));
		Assert.assertFalse(new BooleanConstant(true).equals(e(1)));
		Assert.assertFalse(new BooleanConstant(true).equals(new ConstantValue<>(Boolean.class, true)));
		Assert.assertTrue(Constant.of(1.5f).equals(Constant.of(1.5f)));
		Assert.assertFalse(Constant.of(1.5f).equals(Constant.of(2.5f)));
	}

	/**
	 * Every constant renders its own value, including one holding a value of a type that
	 * has no dedicated constant expression, and needs no parentheses as an operand.
	 */
	@Test(timeout = 30000)
	public void constantsRenderTheirOwnValue() {
		LanguageOperations lang = new LanguageOperationsStub();

		Assert.assertEquals("true", new BooleanConstant(true).getExpression(lang));
		Assert.assertEquals("1.5", Constant.of(1.5f).getExpression(lang));
		Assert.assertEquals("7", Constant.of((short) 7).getWrappedExpression(lang));
	}

	/**
	 * A constant holding a value of arbitrary type reports that value as its constant value,
	 * so equal values hash alike and distinct values are distinguished by their hash.
	 */
	@Test(timeout = 30000)
	public void constantValueReportsItsOwnValue() {
		Assert.assertEquals(Short.valueOf((short) 7), Constant.of((short) 7).getValue());
		Assert.assertEquals(Constant.of(1.5f).hashCode(), Constant.of(1.5f).hashCode());
		Assert.assertNotEquals(Constant.of(1.5f).hashCode(), Constant.of(2.5f).hashCode());
	}

	/**
	 * Constants holding equal values of arbitrary type are equal only when they also declare
	 * the same type, since a constant advertises its declared type as its result type.
	 */
	@Test(timeout = 30000)
	public void constantValueComparesDeclaredType() {
		Assert.assertEquals(new ConstantValue<>(Integer.class, 1), new ConstantValue<>(Integer.class, 1));
		Assert.assertNotEquals(new ConstantValue<Number>(Number.class, 1), new ConstantValue<>(Integer.class, 1));
		Assert.assertNotEquals(new ConstantValue<>(Integer.class, 1), new ConstantValue<Number>(Number.class, 1));
		Assert.assertNotEquals(new ConstantValue<>(Integer.class, 1), new ConstantValue<>(Integer.class, 2));
	}

	/**
	 * A constant holding a value that is not a number has no literal in generated code, so
	 * rendering it is refused rather than emitting its text as invalid source, while a
	 * numeric value of the same constant class still renders.
	 */
	@Test(timeout = 30000)
	public void constantValueRefusesNonNumericLiterals() {
		LanguageOperations lang = new LanguageOperationsStub();

		Assert.assertEquals("-3", Constant.of((short) -3).getExpression(lang));
		assertRenderingRefused(Constant.of("x"), lang);
		assertRenderingRefused(new ConstantValue<>(Object.class, new Object()), lang);
	}

	/**
	 * A numeric constant without a dedicated constant type is rendered through the language's
	 * literal formatting: floating-point values follow the precision, which renders a
	 * non-finite value as the IEEE-754 division that yields it, and integral values that do not
	 * fit a {@code long} are refused rather than truncated.
	 */
	@Test(timeout = 30000)
	public void constantValueRendersThroughLanguageFormatting() {
		LanguageOperations fp64 = new LanguageOperationsStub();
		LanguageOperations fp32 = new LanguageOperationsStub() {
			@Override
			public Precision getPrecision() { return Precision.FP32; }
		};

		Assert.assertEquals("1.5", Constant.of(1.5f).getExpression(fp64));
		Assert.assertEquals("1.5f", Constant.of(1.5f).getExpression(fp32));
		Assert.assertEquals("(0.0 / 0.0)", Constant.of(Float.NaN).getExpression(fp64));
		Assert.assertEquals("(0.0f / 0.0f)", Constant.of(Float.NaN).getExpression(fp32));
		Assert.assertEquals("(1.0 / 0.0)",
				Constant.of(Float.POSITIVE_INFINITY).getExpression(fp64));
		Assert.assertEquals("(-1.0f / 0.0f)",
				Constant.of(Float.NEGATIVE_INFINITY).getExpression(fp32));
		Assert.assertEquals("0.25", Constant.of(new BigDecimal("0.25")).getExpression(fp64));
		Assert.assertEquals("1.5", new ConstantValue<>(Double.class, 1.5).getExpression(fp64));

		Assert.assertEquals("12", Constant.of((byte) 12).getExpression(fp32));
		Assert.assertEquals(String.valueOf(Long.MAX_VALUE),
				Constant.of(BigInteger.valueOf(Long.MAX_VALUE)).getExpression(fp64));
		Assert.assertEquals(String.valueOf(Long.MIN_VALUE),
				Constant.of(BigInteger.valueOf(Long.MIN_VALUE)).getExpression(fp64));
		assertRenderingRefused(Constant.of(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)), fp64);
	}

	/**
	 * Asserts that rendering {@code constant} throws {@link UnsupportedOperationException}.
	 *
	 * @param constant the constant whose rendering must be refused
	 * @param lang     the language to render for
	 */
	private void assertRenderingRefused(Constant<?> constant, LanguageOperations lang) {
		try {
			String rendered = constant.getWrappedExpression(lang);
			Assert.fail("Expected rendering to be refused, but produced " + rendered);
		} catch (UnsupportedOperationException expected) {
			Assert.assertTrue(expected.getMessage().contains(constant.getType().getName()));
		}
	}

	/**
	 * An n-ary expression reports the operator joining its operands, and its result type is
	 * promoted from the operand types: any floating-point operand yields a double, any wider
	 * integral operand a long, and integer operands alone an integer.
	 */
	@Test(timeout = 30000)
	public void naryExpressionsReportOperatorAndPromotedType() {
		Expression<Long> wide = new StaticReference<>(Long.class, "w");
		Expression<Double> fp = new StaticReference<>(Double.class, "f");

		Assert.assertEquals("+", ((Sum<?>) Sum.of(ref("x"), ref("y"))).getOperator());
		Assert.assertEquals("*", ((Product<?>) Product.of(ref("x"), ref("y"))).getOperator());
		Assert.assertEquals(Integer.class, Sum.of(ref("x"), ref("y")).getType());
		Assert.assertEquals(Long.class, Sum.of(ref("x"), wide).getType());
		Assert.assertEquals(Double.class, Product.of(ref("x"), wide, fp).getType());
	}

	/**
	 * The bounds of a difference pair the minuend's bound with the opposite bound of each
	 * subtrahend: subtracting a value in {@code [0, 5]} from one in {@code [0, 3]} can reach
	 * as high as {@code 3} and as low as {@code -5}.
	 */
	@Test(timeout = 30000)
	public void differenceBoundsUseOppositeSubtrahendBounds() {
		Expression<Integer> small = kernel().imod(4);
		Expression<Integer> large = kernel().imod(6);
		Difference<Integer> diff = new Difference<>(small, large);

		Assert.assertEquals(3, diff.upperBound(null).orElseThrow());
		Assert.assertEquals(-5, diff.lowerBound(null).orElseThrow());

		Difference<Integer> offset = new Difference<>(e(10), large);
		Assert.assertEquals(10, offset.upperBound(null).orElseThrow());
		Assert.assertEquals(5, offset.lowerBound(null).orElseThrow());
		Assert.assertTrue(new Difference<>(small, ref("x")).upperBound(null).isEmpty());
	}

	/**
	 * A product with a masked factor is the mask's guard applied to the product of the
	 * masked value, and a product of an arithmetic generator with a constant is absorbed
	 * into the generator's scale.
	 */
	@Test(timeout = 30000)
	public void productDelegatesToMaskAndGenerator() {
		Expression<Boolean> guard = kernel().lessThan(e(3));
		Expression<?> masked = Product.of(Mask.of(guard, ref("x")), ref("y"));

		Assert.assertTrue(masked instanceof Mask);
		Assert.assertEquals(guard, ((Mask<?>) masked).getMask());
		Assert.assertEquals(Product.of(ref("x"), ref("y")), ((Mask<?>) masked).getMaskedValue());

		Expression<?> scaled = Product.of(ArithmeticGenerator.create(kernel(), 2, 3, 12), e(5));
		Assert.assertTrue(scaled instanceof ArithmeticGenerator);
		Assert.assertEquals(10, ((ArithmeticGenerator<?>) scaled).getScale());
		Assert.assertEquals(3, ((ArithmeticGenerator<?>) scaled).getGranularity());
		Assert.assertEquals(12, ((ArithmeticGenerator<?>) scaled).getMod());
	}

	/**
	 * Multiplying an arithmetic generator by a non-constant operand falls back to the
	 * {@link Product#of(Expression...) product factory}, so the result keeps the generator
	 * and the operand as factors while picking up the factory's simplifications: a masked
	 * operand promotes the mask over the product, and a nested product is merged into a
	 * single product rather than nested inside one. The generator itself is not merged away,
	 * and the call terminates rather than re-entering {@code multiply}.
	 */
	@Test(timeout = 30000)
	public void generatorMultipliedByNonConstantUsesProductFactory() {
		Expression<? extends Number> created = ArithmeticGenerator.create(kernel(), 2, 3, 12);
		Assert.assertTrue(created instanceof ArithmeticGenerator);
		ArithmeticGenerator<?> generator = (ArithmeticGenerator<?>) created;

		Expression<?> plain = generator.multiply(ref("x"));
		Assert.assertEquals(Product.class, plain.getClass());
		Assert.assertEquals(2, plain.getChildren().size());
		Assert.assertTrue(plain.getChildren().contains(generator));
		Assert.assertTrue(plain.getChildren().contains(ref("x")));
		Assert.assertEquals(Product.of(generator, ref("x")), plain);

		Expression<Boolean> guard = kernel().lessThan(e(3));
		Expression<?> masked = generator.multiply(Mask.of(guard, ref("x")));
		Assert.assertTrue(masked instanceof Mask);
		Assert.assertEquals(guard, ((Mask<?>) masked).getMask());
		Assert.assertEquals(Product.of(generator, ref("x")), ((Mask<?>) masked).getMaskedValue());

		Expression<?> nested = generator.multiply(Product.of(ref("x"), ref("y")));
		Assert.assertEquals(Product.class, nested.getClass());
		Assert.assertEquals(3, nested.getChildren().size());
		Assert.assertTrue(nested.getChildren().contains(generator));
		Assert.assertTrue(nested.getChildren().contains(ref("x")));
		Assert.assertTrue(nested.getChildren().contains(ref("y")));
		Assert.assertFalse(nested.getChildren().stream().anyMatch(c -> c.getClass() == Product.class));
	}

	/**
	 * Assigning to a mask assigns to its masked value, whatever kind of assignment target
	 * that value is, and a mask over a value that cannot be assigned to refuses the
	 * assignment rather than producing one.
	 */
	@Test(timeout = 30000)
	public void maskAssignsToItsMaskedValue() {
		Expression<Boolean> guard = kernel().lessThan(e(3));
		Expression<Integer> target = ref("x");
		Expression<?> masked = Mask.of(guard, target);
		Assert.assertTrue(masked instanceof Mask);

		ExpressionAssignment<?> assignment = masked.assign(e(7));
		Assert.assertSame(target, assignment.getDestination());
		Assert.assertEquals(e(7), assignment.getExpression());

		Expression<?> product = Mask.of(guard, Product.of(ref("x"), ref("y")));
		Assert.assertTrue(product instanceof Mask);

		try {
			ExpressionAssignment<?> refused = product.assign(e(7));
			Assert.fail("Expected assignment to be refused, but produced " + refused.getDestination());
		} catch (UnsupportedOperationException expected) {
			// A product is not an assignment target
		}
	}

	/**
	 * A modulus of a modulus collapses when the two divisors are multiples of one another:
	 * an outer divisor equal to, or a multiple of, the inner one leaves the inner modulus
	 * unchanged, and an inner divisor that is a multiple of the outer one is dropped.
	 * Unrelated divisors keep both levels.
	 */
	@Test(timeout = 30000)
	public void nestedModulusReducesRelatedDivisors() {
		Expression<?> x = ref("x");
		Expression<?> inner = Mod.of(x, e(3), false);

		Assert.assertEquals(inner, Mod.of(inner, e(3), false));
		Assert.assertEquals(inner, Mod.of(inner, e(6), false));
		Assert.assertEquals(Mod.of(x, e(3), false), Mod.of(Mod.of(x, e(12), false), e(3), false));

		Expression<?> unrelated = Mod.of(Mod.of(x, e(5), false), e(3), false);
		Assert.assertTrue(unrelated instanceof Mod);
		Assert.assertEquals(Mod.of(x, e(5), false), unrelated.getChildren().get(0));
	}

	/**
	 * A zero divisor on either level of a nested modulus is left unreduced rather than
	 * throwing an {@link ArithmeticException} while the expression is being simplified.
	 */
	@Test(timeout = 30000)
	public void nestedModulusWithZeroDivisorIsNotReduced() {
		Expression<?> x = ref("x");

		Expression<?> innerZero = Mod.of(x, e(0), false);
		Expression<?> outer = Mod.of(innerZero, e(3), false);
		Assert.assertTrue(outer instanceof Mod);
		Assert.assertEquals(innerZero, outer.getChildren().get(0));
		Assert.assertEquals(3, outer.getChildren().get(1).longValue().orElseThrow());

		Expression<?> inner = Mod.of(x, e(3), false);
		Expression<?> outerZero = Mod.of(inner, e(0), false);
		Assert.assertTrue(outerZero instanceof Mod);
		Assert.assertEquals(inner, outerZero.getChildren().get(0));
		Assert.assertEquals(0, outerZero.getChildren().get(1).longValue().orElseThrow());
	}

	/**
	 * {@code k * x + (x % k)} is recognised in either operand order, and its modulo and
	 * quotient rewrites follow the identities the shape admits; a remainder whose divisor
	 * differs from the scale, or whose dividend differs from the scaled operand, is not
	 * recognised.
	 */
	@Test(timeout = 30000)
	public void sumRecognisesScaledRemainder() {
		Expression<?> x = ref("x");
		Sum<?> scaled = sum(Product.of(e(3), x), Mod.of(x, e(3), false));
		Sum<?> reversed = sum(Mod.of(x, e(3), false), Product.of(x, e(3)));

		Assert.assertTrue(scaled.scaledRemainder().isPresent());
		Assert.assertTrue(reversed.scaledRemainder().isPresent());

		Sum.ScaledRemainder remainder = scaled.scaledRemainder().orElseThrow();
		Assert.assertEquals(Mod.of(x, e(3), false), remainder.modulo(3));
		Assert.assertEquals(Product.of(Mod.of(x, e(3), false), e(4)), remainder.modulo(9));
		Assert.assertNull(remainder.modulo(6));
		Assert.assertNull(remainder.modulo(4));
		Assert.assertNull(remainder.modulo(2));

		Assert.assertEquals(Quotient.of(x, e(2)), remainder.quotient(6));
		Assert.assertNull(remainder.quotient(4));
		Assert.assertNull(remainder.quotient(2));

		Assert.assertTrue(sum(Product.of(e(3), x), Mod.of(x, e(5), false))
				.scaledRemainder().isEmpty());
		Assert.assertTrue(sum(Product.of(e(3), x), Mod.of(ref("y"), e(3), false))
				.scaledRemainder().isEmpty());
		Assert.assertTrue(sum(Product.of(e(3), x), ref("y"))
				.scaledRemainder().isEmpty());
	}

	/**
	 * Expressions that differ only in their operation, in the order of their operands, or in
	 * a constant compared against zero hash differently, so that the hash tables of
	 * compilation, such as the {@link io.almostrealism.scope.ExpressionCache}, do not gather
	 * them in one bucket and compare them one by one. A hash built as a product of the hashes
	 * of the children, with every reference hashing alike, gives each group a single hash.
	 */
	@Test(timeout = 30000)
	public void structurallyDifferentExpressionsHashApart() {
		Expression<?> x = ref("x");
		List<Expression<?>> operations = List.of(Sum.of(x, kernel()), Product.of(x, kernel()),
				Quotient.of(x, kernel()), Mod.of(x, kernel(), false));
		Set<Integer> hashes = new HashSet<>();
		operations.forEach(op -> hashes.add(op.hashCode()));
		Assert.assertEquals(operations.size(), hashes.size());

		Expression<?> forward = Quotient.of(x, e(3));
		Expression<?> reversed = Quotient.of(e(3), x);
		Assert.assertNotEquals(forward, reversed);
		Assert.assertNotEquals(forward.hashCode(), reversed.hashCode());

		Expression<?> four = Equals.of(Mod.of(x, e(4), false), e(0));
		Expression<?> eight = Equals.of(Mod.of(x, e(8), false), e(0));
		Assert.assertNotEquals(four, eight);
		Assert.assertNotEquals(four.hashCode(), eight.hashCode());
	}

	/**
	 * An index equals any index of the same name, whatever its class, so a
	 * {@link KernelIndex} and a {@link DefaultIndex} with the kernel index's name hash alike,
	 * and so do expressions built from them.
	 */
	@Test(timeout = 30000)
	public void indicesOfEveryClassHashAlike() {
		DefaultIndex named = new DefaultIndex(kernel().getName());
		KernelIndex index = kernel();
		Assert.assertEquals(named, index);
		Assert.assertEquals(index, named);
		Assert.assertEquals(named.hashCode(), index.hashCode());

		Expression<?> a = Sum.of(ref("x"), named);
		Expression<?> b = Sum.of(ref("x"), index);
		Assert.assertEquals(a, b);
		Assert.assertEquals(a.hashCode(), b.hashCode());
	}

	/**
	 * A child index is equal to another only when both its parent and its child are, since
	 * together they determine its value, and the equality of child indices is the same alone
	 * as it is inside an enclosing expression, whose structural hash includes the hash of
	 * each parent. Child indices that share a child but whose parents are themselves child
	 * indices of different children and limits are therefore unequal both alone and nested.
	 */
	@Test(timeout = 30000)
	public void indexChildEqualityIncludesParent() {
		DefaultIndex col = new DefaultIndex("col", 4);
		IndexChild cell = Index.child(new DefaultIndex("row", 3), col);
		IndexChild same = Index.child(new DefaultIndex("row", 3), col);
		IndexChild otherRow = Index.child(new DefaultIndex("other", 3), col);

		Assert.assertEquals(cell, same);
		Assert.assertEquals(cell.hashCode(), same.hashCode());
		Assert.assertEquals(Sum.of(ref("y"), cell), Sum.of(ref("y"), same));
		Assert.assertEquals(Sum.of(ref("y"), cell).hashCode(), Sum.of(ref("y"), same).hashCode());
		Assert.assertNotEquals(cell, otherRow);

		DefaultIndex outer = new DefaultIndex("outer", 2);
		IndexChild narrow = Index.child(Index.child(outer, new DefaultIndex("p", 2)), col);
		IndexChild wide = Index.child(Index.child(outer, new DefaultIndex("q", 5)), col);
		Assert.assertNotEquals(narrow, wide);
		Assert.assertNotEquals(Sum.of(ref("y"), narrow), Sum.of(ref("y"), wide));
	}

	/**
	 * The limit of a child index is the stride of its parent, so child indices whose children
	 * share a name but not a limit take different values and are unequal, alone and nested,
	 * even though the children themselves compare equal. The hash of a child index includes
	 * its parent, so indices sharing a child but not a parent do not share a hash.
	 */
	@Test(timeout = 30000)
	public void indexChildEqualityIncludesChildLimit() {
		DefaultIndex row = new DefaultIndex("row", 3);
		IndexChild four = Index.child(row, new DefaultIndex("col", 4));
		IndexChild eight = Index.child(row, new DefaultIndex("col", 8));

		Assert.assertEquals(new DefaultIndex("col", 4), new DefaultIndex("col", 8));
		Assert.assertNotEquals(four, eight);
		Assert.assertNotEquals(eight, four);
		Assert.assertNotEquals(Sum.of(ref("y"), four), Sum.of(ref("y"), eight));

		IndexChild alsoFour = Index.child(new DefaultIndex("row", 3), new DefaultIndex("col", 4));
		Assert.assertEquals(four, alsoFour);
		Assert.assertEquals(four.hashCode(), alsoFour.hashCode());
		Assert.assertEquals(Sum.of(ref("y"), four), Sum.of(ref("y"), alsoFour));

		IndexChild otherRow = Index.child(new DefaultIndex("other", 3), new DefaultIndex("col", 4));
		Assert.assertNotEquals(four.hashCode(), otherRow.hashCode());
	}

	/**
	 * Child indices whose children differ only in their limit are not equal, and their
	 * {@link Object#hashCode()} tells them apart too, so they do not collide as map keys.
	 */
	@Test(timeout = 30000)
	public void indexChildHashIncludesChildLimit() {
		DefaultIndex row = new DefaultIndex("row", 3);
		IndexChild four = Index.child(row, new DefaultIndex("col", 4));
		IndexChild eight = Index.child(row, new DefaultIndex("col", 8));

		Assert.assertEquals(new DefaultIndex("col", 4).hashCode(), new DefaultIndex("col", 8).hashCode());
		Assert.assertNotEquals(four.hashCode(), eight.hashCode());

		Map<Expression<?>, String> keys = new HashMap<>();
		keys.put(four, "four");
		keys.put(eight, "eight");
		Assert.assertEquals(2, keys.size());
		Assert.assertEquals("four", keys.get(Index.child(new DefaultIndex("row", 3), new DefaultIndex("col", 4))));
		Assert.assertEquals("eight", keys.get(Index.child(new DefaultIndex("row", 3), new DefaultIndex("col", 8))));
	}

	/**
	 * Iterated simplification ends when an expression returns to a form it already took, so
	 * a simplification that alternates between two forms cannot loop forever.
	 */
	@Test(timeout = 30000)
	public void simplificationStopsWhenAFormRepeats() {
		Expression<?> simplified = new Alternating(0).getSimplified();
		Assert.assertTrue(simplified instanceof Alternating);
	}

	/** An expression whose simplification alternates between two forms forever. */
	private static final class Alternating extends Expression<Integer> {
		/** Which of the two forms this is, {@code 0} or {@code 1}. */
		private final int phase;

		/**
		 * @param phase which of the two forms to create, {@code 0} or {@code 1}
		 */
		Alternating(int phase) {
			super(Integer.class, new IntegerConstant(phase));
			this.phase = phase;
		}

		/** Returns the other form, however often it is called. */
		@Override
		public Expression<Integer> simplify(KernelStructureContext context, int depth) {
			return new Alternating(1 - phase);
		}

		@Override
		public String getExpression(LanguageOperations lang) {
			return "alternating" + phase;
		}
	}

	/**
	 * Iterated simplification ends only when an expression returns to a form that is
	 * {@link Expression#equals(Object) equal} to one it already took. Distinct expressions
	 * may share a hash code, so a form that merely hashes like an earlier one does not end
	 * it, and it carries on to the last form.
	 */
	@Test(timeout = 30000)
	public void simplificationContinuesThroughHashCollisions() {
		Expression<?> simplified = new Countdown(3).getSimplified();
		Assert.assertEquals("countdown0", simplified.getExpression(new LanguageOperationsStub()));
	}

	/** An expression whose every form has the same hash code, simplifying one step towards zero. */
	private static final class Countdown extends Expression<Integer> {
		/** The number of simplification steps left before the last form. */
		private final int remaining;

		/**
		 * @param remaining the number of simplification steps left before the last form
		 */
		Countdown(int remaining) {
			super(Integer.class, new IntegerConstant(remaining));
			this.remaining = remaining;
		}

		/** Returns the next form, or this one once no steps are left. */
		@Override
		public Expression<Integer> simplify(KernelStructureContext context, int depth) {
			return remaining == 0 ? this : new Countdown(remaining - 1);
		}

		/** Returns the same hash code for every form, as distinct expressions may. */
		@Override
		public int hashCode() {
			return 0;
		}

		@Override
		public String getExpression(LanguageOperations lang) {
			return "countdown" + remaining;
		}
	}

	/**
	 * A containment query finds a subtree equal to the one it looks for wherever it occurs,
	 * from the root down to a leaf, whether or not it is the same instance, and finds neither
	 * an absent subtree of the same size nor one that is deeper or larger than the tree.
	 */
	@Test(timeout = 30000)
	public void containmentFindsEqualSubtreesAtEveryDepth() {
		Expression<?> deep = Sum.of(tree(), Product.of(ref("z"), ref("w")), kernel());

		Assert.assertTrue(deep.contains(Sum.of(tree(), Product.of(ref("z"), ref("w")), kernel())));
		Assert.assertTrue(deep.contains(tree()));
		Assert.assertTrue(deep.contains(Product.of(ref("z"), ref("w"))));
		Assert.assertTrue(deep.contains(Sum.of(ref("x"), ref("y"))));
		Assert.assertTrue(deep.contains(ref("w")));
		Assert.assertTrue(deep.contains(kernel()));

		Assert.assertFalse(deep.contains(Product.of(ref("z"), ref("y"))));
		Assert.assertFalse(deep.contains(ref("v")));
		Assert.assertFalse(deep.contains(Sum.of(deep, ref("v"))));
		Assert.assertFalse(Product.of(ref("z"), ref("w")).contains(tree()));
		Assert.assertFalse(deep.contains(null));
	}

	/**
	 * A containment query compares only the nodes that could equal the expression it looks
	 * for. Equal expressions have the same depth and size, so the leaves of a tree are never
	 * compared with a target that has children, while a target that is itself a leaf is
	 * compared with the leaves and found among them.
	 */
	@Test(timeout = 30000)
	public void containmentSkipsSubtreesTooSmallToHoldTheTarget() {
		AtomicInteger comparisons = new AtomicInteger();
		Expression<?> tree = Sum.of(
				Product.of(new CountingReference("a", comparisons), new CountingReference("b", comparisons)),
				Product.of(new CountingReference("c", comparisons), new CountingReference("d", comparisons)));

		comparisons.set(0);
		Assert.assertFalse(tree.contains(Sum.of(ref("p"), ref("q"))));
		Assert.assertEquals(0, comparisons.get());

		Assert.assertTrue(tree.contains(new CountingReference("c", comparisons)));
		Assert.assertTrue(comparisons.get() > 0);
	}

	/**
	 * A containment query passes over a subtree that is as deep as the expression it looks
	 * for but has fewer nodes, without comparing it: a sum of two operands is never compared
	 * with a sum of three, while a sum of two equal to the target is compared and found.
	 */
	@Test(timeout = 30000)
	public void containmentSkipsSubtreesWithFewerNodesThanTheTarget() {
		AtomicInteger comparisons = new AtomicInteger();
		Expression<?> tree = Product.of(
				new CountingSum(comparisons, ref("a"), ref("b")),
				new CountingSum(comparisons, ref("c"), ref("d")));
		Expression<?> wide = new CountingSum(new AtomicInteger(), ref("p"), ref("q"), ref("r"));

		Assert.assertEquals(1, wide.treeDepth());
		Assert.assertEquals(4, wide.countNodes());
		Assert.assertFalse(tree.contains(wide));
		Assert.assertEquals(0, comparisons.get());

		Assert.assertTrue(tree.contains(new CountingSum(new AtomicInteger(), ref("c"), ref("d"))));
		Assert.assertTrue(comparisons.get() > 0);
	}

	/**
	 * The arguments of a method call are fixed when it is constructed. Adding to the list
	 * given to the constructor afterwards changes neither the arguments nor the cached size
	 * of the call, so a containment query, which passes over subtrees smaller than the
	 * expression it looks for, still finds every call equal to the target.
	 */
	@Test(timeout = 30000)
	public void methodArgumentsAreFixedAtConstruction() {
		List<Expression<?>> arguments = new ArrayList<>();
		arguments.add(ref("a"));
		Method<Double> call = new Method<>(Double.class, "f", arguments);
		arguments.add(ref("b"));

		Assert.assertEquals(List.of(ref("a")), call.getArguments());
		Assert.assertEquals(call.getChildren(), call.getArguments());
		Assert.assertEquals(2, call.countNodes());
		try {
			call.getArguments().add(ref("c"));
			Assert.fail("The arguments of a method call must not be modifiable");
		} catch (UnsupportedOperationException expected) {
			Assert.assertEquals(1, call.getArguments().size());
		}

		Method<Double> larger = new Method<>(Double.class, "f", ref("a"), ref("b"));
		Assert.assertNotEquals(call, larger);
		Assert.assertFalse(Sum.of(call, ref("z")).contains(larger));
		Assert.assertTrue(Sum.of(call, ref("z")).contains(new Method<>(Double.class, "f", ref("a"))));
	}

	/** A sum that counts how often it is compared with another expression. */
	private static final class CountingSum extends Sum<Integer> {
		/** The number of comparisons made by every sum sharing this counter. */
		private final AtomicInteger comparisons;

		/**
		 * @param comparisons the counter of comparisons, shared by the sums of one tree
		 * @param operands    the operands of the sum
		 */
		CountingSum(AtomicInteger comparisons, Expression<Integer>... operands) {
			super(operands);
			this.comparisons = comparisons;
		}

		/** Counts the comparison, then compares as a {@link Sum} does. */
		@Override
		public boolean compare(Expression expression) {
			comparisons.incrementAndGet();
			return super.compare(expression);
		}
	}

	/** A reference leaf that counts how often it is compared with another expression. */
	private static final class CountingReference extends StaticReference<Integer> {
		/** The number of comparisons made by every reference sharing this counter. */
		private final AtomicInteger comparisons;

		/**
		 * @param name        the name of the referenced value
		 * @param comparisons the counter of comparisons, shared by the leaves of one tree
		 */
		CountingReference(String name, AtomicInteger comparisons) {
			super(Integer.class, name);
			this.comparisons = comparisons;
		}

		/** Counts the comparison, then compares as a {@link StaticReference} does. */
		@Override
		public boolean compare(Expression expression) {
			comparisons.incrementAndGet();
			return super.compare(expression);
		}
	}
}
