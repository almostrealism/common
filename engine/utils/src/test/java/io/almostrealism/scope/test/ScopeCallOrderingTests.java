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

package io.almostrealism.scope.test;

import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.code.Statement;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.kernel.NoOpKernelStructureContext;
import io.almostrealism.scope.Method;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.Variable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Tests for the calls that lead the statements of a {@link Scope}: {@link Scope#addCall(Method)},
 * {@link Scope#getCalls()} and {@link Scope#getStatementsAfterCalls()}, and the passes that must
 * keep those calls ahead of everything they place at the front of the statements
 * ({@link Scope#tryAbsorb(Scope)}, {@link Scope#replace}, {@link Scope#simplify} and the
 * loop-invariant code motion of {@link Repeated}).
 *
 * <p>It also covers declarations that a computation contributes when its scope is created (the
 * intermediate variables of {@code ComputationBase.createScope} and the declarations of the
 * time-series and reset computations). These are ordinary statements, so loop-invariant code
 * motion considers them like any other declaration: one the loop reassigns stays in the loop,
 * and one it never reassigns is hoisted after the leading calls.</p>
 */
public class ScopeCallOrderingTests extends TestSuiteBase {

	/** Returns a declaration of the double {@code name} initialized to {@code value}. */
	private static ExpressionAssignment<Double> declare(String name, double value) {
		return new ExpressionAssignment<>(true, new StaticReference<>(Double.class, name), new DoubleConstant(value));
	}

	/** Returns a non-declaration assignment of {@code value} to the integer {@code name}. */
	private static ExpressionAssignment<Integer> assign(String name, int value) {
		return new ExpressionAssignment<>(new StaticReference<>(Integer.class, name), new IntegerConstant(value));
	}

	/** Returns the index of the declaration of {@code name} among {@code statements}, or -1. */
	private static int indexOfDeclaration(List<? extends Statement<?>> statements, String name) {
		for (int i = 0; i < statements.size(); i++) {
			if (statements.get(i) instanceof ExpressionAssignment<?> a
					&& a.isDeclaration() && name.equals(a.getDeclaredName())) {
				return i;
			}
		}

		return -1;
	}

	/** An empty scope has no calls and no statements after them. */
	@Test(timeout = 10000)
	public void emptyScopeHasNoCalls() {
		Scope<Void> scope = new Scope<>("empty");
		Assert.assertTrue(scope.getCalls().isEmpty());
		Assert.assertTrue(scope.getStatementsAfterCalls().isEmpty());
	}

	/**
	 * A call added after statements already exist is placed ahead of them, and a later call
	 * follows the earlier one, so the calls run in the order they were added.
	 */
	@Test(timeout = 10000)
	public void addCallPlacesCallsAheadOfStatementsInOrder() {
		Scope<Void> scope = new Scope<>("calls");
		ExpressionAssignment<Double> a = declare("a", 1.0);
		ExpressionAssignment<Double> b = declare("b", 2.0);
		scope.getStatements().add(a);
		scope.getStatements().add(b);

		Method<Double> first = new Method<>(Double.class, "first");
		Method<Double> second = new Method<>(Double.class, "second");
		scope.addCall(first);
		scope.addCall(second);

		List<Statement<?>> statements = scope.getStatements();
		Assert.assertEquals(4, statements.size());
		Assert.assertSame(first, statements.get(0));
		Assert.assertSame(second, statements.get(1));
		Assert.assertSame(a, statements.get(2));
		Assert.assertSame(b, statements.get(3));

		Assert.assertEquals(List.of(first, second), scope.getCalls());
		Assert.assertEquals(List.of(a, b), scope.getStatementsAfterCalls());
	}

	/**
	 * A call that does not lead the statements is not one of the scope's calls: it is an
	 * ordinary statement that answers for itself.
	 */
	@Test(timeout = 10000)
	public void callAfterAStatementIsNotALeadingCall() {
		Scope<Void> scope = new Scope<>("trailing");
		ExpressionAssignment<Double> a = declare("a", 1.0);
		Method<Double> trailing = new Method<>(Double.class, "trailing");
		scope.getStatements().add(a);
		scope.getStatements().add(trailing);

		Assert.assertTrue(scope.getCalls().isEmpty());
		Assert.assertEquals(List.of(a, trailing), scope.getStatementsAfterCalls());

		Method<Double> leading = new Method<>(Double.class, "leading");
		scope.addCall(leading);
		Assert.assertEquals(List.of(leading), scope.getCalls());
		Assert.assertEquals(List.of(a, trailing), scope.getStatementsAfterCalls());
	}

	/** The statements after the calls are a read-only view. */
	@Test(timeout = 10000)
	public void statementsAfterCallsAreUnmodifiable() {
		Scope<Void> scope = new Scope<>("readonly");
		scope.getStatements().add(declare("a", 1.0));

		try {
			scope.getStatementsAfterCalls().add(declare("b", 2.0));
			Assert.fail("The statements after the calls must not be modifiable");
		} catch (UnsupportedOperationException expected) {
			Assert.assertEquals(1, scope.getStatements().size());
		}
	}

	/** An absorbed scope's statements are placed after the leading calls of the absorbing scope. */
	@Test(timeout = 10000)
	public void absorbedStatementsFollowLeadingCalls() {
		Scope<Void> scope = new Scope<>("absorbing");
		ExpressionAssignment<Integer> own = assign("own", 1);
		scope.getStatements().add(own);
		Method<Double> call = new Method<>(Double.class, "required");
		scope.addCall(call);

		Scope<Void> absorbed = new Scope<>("absorbed");
		ExpressionAssignment<Integer> inlined = assign("inlined", 2);
		absorbed.getStatements().add(inlined);

		Assert.assertTrue(scope.tryAbsorb(absorbed));
		Assert.assertEquals(List.of(call, inlined, own), scope.getStatements());
	}

	/** A scope that makes a call of its own cannot be absorbed. */
	@Test(timeout = 10000)
	public void scopeWithCallIsNotAbsorbed() {
		Scope<Void> scope = new Scope<>("absorbing");
		Scope<Void> calling = new Scope<>("calling");
		calling.getStatements().add(assign("x", 1));
		calling.addCall(new Method<>(Double.class, "external"));

		Assert.assertFalse(scope.tryAbsorb(calling));
		Assert.assertTrue(scope.getStatements().isEmpty());
	}

	/** Replacement rewrites the statements after the calls and carries the calls over unchanged. */
	@Test(timeout = 10000)
	public void replaceKeepsCallsAndRewritesStatements() {
		StaticReference<Double> target = new StaticReference<>(Double.class, "target");
		StaticReference<Double> replacement = new StaticReference<>(Double.class, "replacement");

		Scope<Void> scope = new Scope<>("replacing");
		scope.getStatements().add(new ExpressionAssignment<>(true,
				new StaticReference<>(Double.class, "result"), target));
		Method<Double> call = new Method<>(Double.class, "required", target);
		scope.addCall(call);

		Scope<Void> replaced = scope.replace(target, replacement);
		Assert.assertEquals(2, replaced.getStatements().size());
		Assert.assertSame(call, replaced.getStatements().get(0));
		Assert.assertEquals(List.of(call), replaced.getCalls());

		ExpressionAssignment<?> rewritten = (ExpressionAssignment<?>) replaced.getStatements().get(1);
		Assert.assertEquals("result", rewritten.getDeclaredName());
		Assert.assertEquals(replacement, rewritten.getExpression());
	}

	/** Simplification keeps the calls leading the statements, followed by the rest in order. */
	@Test(timeout = 10000)
	public void simplifyKeepsCallsLeading() {
		Scope<Void> scope = new Scope<>("simplifying");
		scope.getStatements().add(declare("a", 1.0));
		scope.getStatements().add(declare("b", 2.0));
		scope.addCall(new Method<>(Double.class, "required"));

		Scope<Void> simplified = scope.simplify(new NoOpKernelStructureContext(), 0);
		List<Statement<?>> statements = simplified.getStatements();

		Assert.assertEquals(1, simplified.getCalls().size());
		Assert.assertEquals("required", simplified.getCalls().get(0).getName());
		Assert.assertSame(simplified.getCalls().get(0), statements.get(0));
		Assert.assertEquals(1, indexOfDeclaration(statements, "a"));
		Assert.assertEquals(2, indexOfDeclaration(statements, "b"));
	}

	/**
	 * A declaration hoisted out of a loop by loop-invariant code motion is placed after the
	 * calls that lead the loop's statements, so a call still runs before everything else.
	 */
	@Test(timeout = 30000)
	public void hoistedDeclarationFollowsLeadingCalls() {
		Variable<Integer, ?> idx = Variable.integer("_order_i");
		Repeated<Void> loop = new Repeated<>(idx, idx.ref().lessThan(10));
		loop.setName("hoistAfterCalls");
		loop.addCall(new Method<>(Double.class, "required"));

		Scope<Void> body = new Scope<>("body");
		body.getStatements().add(declare("invariant", 42.0));
		loop.getChildren().add(body);

		Repeated<Void> simplified = (Repeated<Void>) loop.simplify(new NoOpKernelStructureContext(), 0);
		List<Statement<?>> statements = simplified.getStatements();

		Assert.assertEquals("The call must still lead the statements", 1, simplified.getCalls().size());
		Assert.assertSame(simplified.getCalls().get(0), statements.get(0));
		Assert.assertEquals("The hoisted declaration must follow the call",
				1, indexOfDeclaration(statements, "invariant"));
		Assert.assertEquals(-1, indexOfDeclaration(simplified.getChildren().get(0).getStatements(), "invariant"));
	}

	/**
	 * A declaration contributed when a computation's scope is created, and then reassigned by a
	 * loop nested in that scope (the shape {@code TimeCellReset} produces: {@code int done = 0},
	 * set by its inner loop), is loop-variant when the computation's scope is itself the body of
	 * an outer loop. It must stay in the body, so it is reset on every iteration of the outer loop.
	 */
	@Test(timeout = 30000)
	public void reassignedCreationDeclarationIsNotHoisted() {
		Variable<Integer, ?> outerIdx = Variable.integer("_order_outer");
		Repeated<Void> outer = new Repeated<>(outerIdx, outerIdx.ref().lessThan(10));
		outer.setName("outer");

		Scope<Void> computation = new Scope<>("computation");
		computation.getStatements().add(new ExpressionAssignment<>(true,
				new StaticReference<>(Integer.class, "done"), new IntegerConstant(0)));

		Variable<Integer, ?> innerIdx = Variable.integer("_order_inner");
		Repeated<Void> inner = new Repeated<>(innerIdx, innerIdx.ref().lessThan(4));
		inner.setName("inner");
		Scope<Void> innerBody = new Scope<>("innerBody");
		innerBody.getStatements().add(assign("done", 1));
		inner.getChildren().add(innerBody);
		computation.getChildren().add(inner);
		outer.getChildren().add(computation);

		Repeated<Void> simplified = (Repeated<Void>) outer.simplify(new NoOpKernelStructureContext(), 0);

		Assert.assertEquals("A reassigned declaration must not be hoisted out of the outer loop",
				-1, indexOfDeclaration(simplified.getStatements(), "done"));
		Assert.assertEquals("The reassigned declaration must remain in the computation's scope",
				0, indexOfDeclaration(simplified.getChildren().get(0).getStatements(), "done"));
	}

	/**
	 * A declaration contributed when a computation's scope is created and never reassigned is
	 * invariant in an enclosing loop, exactly like a declaration the computation adds later, and
	 * loop-invariant code motion hoists it.
	 */
	@Test(timeout = 30000)
	public void unassignedCreationDeclarationIsHoisted() {
		Variable<Integer, ?> idx = Variable.integer("_order_j");
		Repeated<Void> loop = new Repeated<>(idx, idx.ref().lessThan(10));
		loop.setName("hoistCreation");

		Scope<Void> computation = new Scope<>("computation");
		computation.getStatements().add(declare("constant", 0.0));
		computation.getStatements().add(new ExpressionAssignment<>(
				new StaticReference<>(Double.class, "sink"), new StaticReference<>(Double.class, "constant")));
		loop.getChildren().add(computation);

		Repeated<Void> simplified = (Repeated<Void>) loop.simplify(new NoOpKernelStructureContext(), 0);

		Assert.assertEquals(0, indexOfDeclaration(simplified.getStatements(), "constant"));
		Assert.assertEquals(-1, indexOfDeclaration(simplified.getChildren().get(0).getStatements(), "constant"));
	}
}
