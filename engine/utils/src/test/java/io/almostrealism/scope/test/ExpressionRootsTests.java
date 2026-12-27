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
import io.almostrealism.code.Termination;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Cases;
import io.almostrealism.scope.Method;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.ScopeExpressionCollector;
import io.almostrealism.scope.Variable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Verifies the expression roots each part of a scope tree reports through
 * {@link io.almostrealism.code.Statement#appendExpressionRoots(List)} and
 * {@link Scope#appendExpressionRoots(List)}, and that {@link ScopeExpressionCollector#collect(Scope)}
 * gathers them from every scope it reaches.
 */
public class ExpressionRootsTests extends TestSuiteBase {

	/**
	 * An assignment reports its destination and then its expression, after the roots already
	 * collected.
	 */
	@Test(timeout = 30000)
	public void assignmentAddsDestinationThenExpression() {
		Expression<Double> x = new StaticReference<>(Double.class, "x");
		Expression<Double> y = new StaticReference<>(Double.class, "y");
		Expression<Double> existing = new DoubleConstant(0.0);

		List<Expression<?>> roots = new ArrayList<>(Collections.singletonList(existing));
		new ExpressionAssignment<>(x, y).appendExpressionRoots(roots);
		assertSameRoots(Arrays.asList(existing, x, y), roots);
	}

	/**
	 * An atomic accumulation is a write like an assignment, and reports its destination (the
	 * element it accumulates into) and then its value, after the roots already collected.
	 */
	@Test(timeout = 30000)
	public void atomicAccumulationAddsDestinationThenValue() {
		ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", new IntegerConstant(4));
		Expression<Double> value = new DoubleConstant(1.0);
		Expression<Double> existing = new DoubleConstant(0.0);
		AtomicAccumulation<Double> accumulation =
				new AtomicAccumulation<>(out.reference(new IntegerConstant(1)), value);

		List<Expression<?>> roots = new ArrayList<>(Collections.singletonList(existing));
		accumulation.appendExpressionRoots(roots);
		assertSameRoots(Arrays.asList(existing, accumulation.getDestination(), value), roots);
	}

	/**
	 * A statement that does not report its expressions, such as an early exit, adds nothing.
	 */
	@Test(timeout = 30000)
	public void otherStatementsAddNothing() {
		List<Expression<?>> roots = new ArrayList<>();
		new Termination().appendExpressionRoots(roots);
		Assert.assertTrue(roots.toString(), roots.isEmpty());
	}

	/**
	 * A scope holding an atomic accumulation reports the accumulation's destination and value,
	 * so an analysis over the scope's expressions sees the nodes of a scatter.
	 */
	@Test(timeout = 30000)
	public void scopeIncludesAtomicAccumulationRoots() {
		ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", new IntegerConstant(4));
		Expression<Double> value = new StaticReference<>(Double.class, "contribution");
		AtomicAccumulation<Double> accumulation =
				new AtomicAccumulation<>(out.reference(new IntegerConstant(2)), value);

		Scope<Void> scope = new Scope<>("scatter");
		scope.getStatements().add(accumulation);
		scope.getStatements().add(new Termination());

		List<Expression<?>> roots = new ArrayList<>();
		scope.appendExpressionRoots(roots);
		assertSameRoots(Arrays.asList(accumulation.getDestination(), value), roots);
	}

	/**
	 * A scope reports its declarations, assignments and method calls in statement order, and
	 * nothing for its children.
	 */
	@Test(timeout = 30000)
	public void scopeAddsDeclarationsStatementsAndMethodsButNotChildren() {
		Expression<Double> declared = new StaticReference<>(Double.class, "declared");
		Expression<Double> one = new DoubleConstant(1.0);
		Expression<Double> target = new StaticReference<>(Double.class, "target");
		Expression<Double> source = new StaticReference<>(Double.class, "source");
		Method<Double> call = new Method<>(Double.class, "external", new DoubleConstant(2.0));

		Scope<Void> scope = new Scope<>("parent");
		scope.getStatements().add(new ExpressionAssignment<>(true, declared, one));
		scope.getStatements().add(new ExpressionAssignment<>(target, source));
		scope.getStatements().add(new Termination());
		scope.getStatements().add(call);

		Scope<Void> child = new Scope<>("child");
		child.getStatements().add(new ExpressionAssignment<>(
				new StaticReference<>(Double.class, "childTarget"), new DoubleConstant(3.0)));
		scope.getChildren().add(child);

		List<Expression<?>> roots = new ArrayList<>();
		scope.appendExpressionRoots(roots);
		assertSameRoots(Arrays.asList(declared, one, target, source, call), roots);
	}

	/**
	 * An empty scope adds nothing.
	 */
	@Test(timeout = 30000)
	public void emptyScopeAddsNothing() {
		List<Expression<?>> roots = new ArrayList<>();
		new Scope<Void>("empty").appendExpressionRoots(roots);
		Assert.assertTrue(roots.toString(), roots.isEmpty());
	}

	/**
	 * A conditional scope reports its branch conditions after what every scope reports, and
	 * skips a missing condition (the final else branch).
	 */
	@Test(timeout = 30000)
	public void casesAddsItsConditions() {
		Expression<Integer> i = new StaticReference<>(Integer.class, "i");
		Expression<Boolean> first = i.lessThan(new IntegerConstant(2));
		Expression<Boolean> second = i.lessThan(new IntegerConstant(5));
		Expression<Double> target = new StaticReference<>(Double.class, "target");
		Expression<Double> source = new StaticReference<>(Double.class, "source");

		Cases<Void> cases = new Cases<>("cases");
		cases.getStatements().add(new ExpressionAssignment<>(target, source));
		cases.getConditions().add(first);
		cases.getConditions().add(second);
		cases.getConditions().add(null);

		List<Expression<?>> roots = new ArrayList<>();
		cases.appendExpressionRoots(roots);
		assertSameRoots(Arrays.asList(target, source, first, second), roots);
	}

	/**
	 * A loop reports its condition and its interval after what every scope reports, and only
	 * the ones it has.
	 */
	@Test(timeout = 30000)
	public void loopAddsConditionAndInterval() {
		Expression<Boolean> condition =
				new StaticReference<>(Integer.class, "j").lessThan(new IntegerConstant(4));
		Expression<Integer> interval = new IntegerConstant(2);
		Expression<Double> target = new StaticReference<>(Double.class, "target");
		Expression<Double> source = new StaticReference<>(Double.class, "source");

		Repeated<Void> loop = new Repeated<>(Variable.integer("j"), condition, interval);
		loop.getStatements().add(new ExpressionAssignment<>(target, source));

		List<Expression<?>> roots = new ArrayList<>();
		loop.appendExpressionRoots(roots);
		assertSameRoots(Arrays.asList(target, source, condition, interval), roots);

		Repeated<Void> bare = new Repeated<>("bare");
		List<Expression<?>> bareRoots = new ArrayList<>();
		bare.appendExpressionRoots(bareRoots);
		Assert.assertTrue(bareRoots.toString(), bareRoots.isEmpty());
	}

	/**
	 * The collector gathers the roots of every scope in the tree, including a nested loop's
	 * condition and interval, and visits a scope shared by two parents only once.
	 */
	@Test(timeout = 30000)
	public void collectorGathersEveryScopeOnce() {
		Expression<Double> parentTarget = new StaticReference<>(Double.class, "parentTarget");
		Expression<Double> parentSource = new StaticReference<>(Double.class, "parentSource");
		Expression<Double> sharedTarget = new StaticReference<>(Double.class, "sharedTarget");
		Expression<Double> sharedSource = new StaticReference<>(Double.class, "sharedSource");
		Expression<Boolean> condition =
				new StaticReference<>(Integer.class, "k").lessThan(new IntegerConstant(3));
		Expression<Integer> interval = new IntegerConstant(1);

		Scope<Void> shared = new Scope<>("shared");
		shared.getStatements().add(new ExpressionAssignment<>(sharedTarget, sharedSource));

		Repeated<Void> loop = new Repeated<>(Variable.integer("k"), condition, interval);
		loop.getChildren().add(shared);

		Scope<Void> root = new Scope<>("root");
		root.getStatements().add(new ExpressionAssignment<>(parentTarget, parentSource));
		root.getChildren().add(loop);
		root.getChildren().add(shared);

		List<Expression<?>> roots = ScopeExpressionCollector.collect(root);
		Assert.assertEquals(roots.toString(), 6, roots.size());

		for (Expression<?> expected : Arrays.asList(parentTarget, parentSource,
				sharedTarget, sharedSource, condition, interval)) {
			Assert.assertEquals(expected.toString(), 1, roots.stream().filter(r -> r == expected).count());
		}
	}

	/**
	 * Asserts that {@code actual} holds exactly the expressions of {@code expected}, in order and
	 * by identity.
	 *
	 * @param expected the expected roots
	 * @param actual   the reported roots
	 */
	private static void assertSameRoots(List<Expression<?>> expected, List<Expression<?>> actual) {
		Assert.assertEquals(actual.toString(), expected.size(), actual.size());

		for (int i = 0; i < expected.size(); i++) {
			Assert.assertSame("root " + i, expected.get(i), actual.get(i));
		}
	}
}
