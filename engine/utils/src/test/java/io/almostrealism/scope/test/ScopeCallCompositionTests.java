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

import io.almostrealism.code.AtomicAccumulation;
import io.almostrealism.code.Computation;
import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.code.Statement;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.kernel.NoOpKernelStructureContext;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.uml.Multiple;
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

import java.util.List;
import java.util.function.Supplier;

/**
 * Tests for how a {@link Scope} runs calls of its required scopes ahead of its content by
 * composition: {@link Scope#callAhead(List)} gives the scope a child holding the calls followed by
 * a child holding its statements, {@link Scope#isSequence()} says which scopes can be composed
 * that way, and {@link Scope#isRequiredCall(Statement)} says which calls a scope accounts for
 * through its required scopes. It also covers the passes that place statements at the front of a
 * scope ({@link Scope#tryAbsorb(Scope)}, {@link Scope#replace}, {@link Scope#simplify} and the
 * loop-invariant code motion of {@link Repeated}), which can no longer place anything ahead of
 * the calls because the calls are in a scope of their own.
 *
 * <p>It also covers declarations that a computation contributes when its scope is created (the
 * intermediate variables of {@code ComputationBase.createScope} and the declarations of the
 * time-series and reset computations). These are ordinary statements, so loop-invariant code
 * motion considers them like any other declaration: one the loop reassigns stays in the loop,
 * and one it never reassigns is hoisted.</p>
 */
public class ScopeCallCompositionTests extends TestSuiteBase {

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

	/** Returns a scope named {@code name} composed by {@link Scope#callAhead(List)} to call {@code called}. */
	private static Scope<Void> composed(String name, List<Scope<?>> called, Statement<?>... statements) {
		Scope<Void> scope = new Scope<>(name);
		scope.getStatements().addAll(List.of(statements));
		scope.callAhead(called);
		return scope;
	}

	/**
	 * A computation whose scope declares a variable, so that the scope cannot be inlined into a
	 * scope that reads the computation's result and must be called as a required scope instead.
	 */
	private static class DeclaringComputation implements Computation<Void>, Supplier<Evaluable<? extends Multiple<Double>>> {
		/** The scope this computation generates. */
		private final Scope<Void> scope;

		/** Creates a computation whose scope, named {@code name}, declares one variable. */
		DeclaringComputation(String name) {
			scope = new Scope<>(name);
			scope.getStatements().add(declare(name + "_value", 1.0));
		}

		@Override
		public Scope<Void> getScope(KernelStructureContext context) { return scope; }

		@Override
		public Evaluable<? extends Multiple<Double>> get() {
			throw new UnsupportedOperationException();
		}

		/**
		 * Returns an assignment to {@code sink} of the first element of a variable this
		 * computation produces, so a scope holding it depends on this computation.
		 */
		ExpressionAssignment<Double> readResult() {
			ArrayVariable<Double> result = new ArrayVariable<>("result", this);
			return new ExpressionAssignment<>(new StaticReference<>(Double.class, "sink"),
					result.reference(new IntegerConstant(0)));
		}
	}

	/**
	 * Converting the dependencies of a plain scope on a computation it cannot inline composes the
	 * scope: a child calling the computation's scope, as its only required scope, comes ahead of a
	 * child holding the statement that reads the result.
	 */
	@Test(timeout = 10000)
	public void conversionCallsRequiredScopeAheadOfStatements() {
		DeclaringComputation computation = new DeclaringComputation("required");
		ExpressionAssignment<Double> read = computation.readResult();

		Scope<Void> scope = new Scope<>("reading");
		scope.getStatements().add(read);
		scope.convertArgumentsToRequiredScopes(new NoOpKernelStructureContext());

		Scope<Void> required = computation.getScope(null);
		Assert.assertTrue(required.isEmbedded());
		Assert.assertTrue(scope.getStatements().isEmpty());
		Assert.assertTrue(scope.getRequiredScopes().isEmpty());
		Assert.assertEquals(2, scope.getChildren().size());

		Scope<Void> calls = scope.getChildren().get(0);
		Assert.assertEquals(1, calls.getRequiredScopes().size());
		Assert.assertSame(required, calls.getRequiredScopes().get(0));
		Assert.assertEquals(1, calls.getStatements().size());
		Assert.assertTrue(calls.isRequiredCall(calls.getStatements().get(0)));

		Assert.assertEquals(List.of(read), scope.getChildren().get(1).getStatements());
		Assert.assertEquals(1, scope.getAllRequiredScopes().size());
	}

	/**
	 * A loop cannot run a call ahead of its content, so converting its dependencies leaves the
	 * computation as an argument of the loop. A plain scope enclosing the loop then calls it ahead
	 * of the loop, which still reads the result after the call.
	 */
	@Test(timeout = 10000)
	public void loopLeavesDependencyForEnclosingScopeToCall() {
		DeclaringComputation computation = new DeclaringComputation("required");
		ExpressionAssignment<Double> read = computation.readResult();

		Variable<Integer, ?> idx = Variable.integer("_conv_i");
		Repeated<Void> loop = new Repeated<>(idx, idx.ref().lessThan(4));
		loop.setName("loop");
		loop.getStatements().add(read);

		Scope<Void> enclosing = new Scope<>("enclosing");
		enclosing.getChildren().add(loop);
		enclosing.convertArgumentsToRequiredScopes(new NoOpKernelStructureContext());

		Assert.assertEquals("The loop keeps its statement", List.of(read), loop.getStatements());
		Assert.assertTrue("The loop calls nothing", loop.getRequiredScopes().isEmpty());
		Assert.assertTrue("The loop is not composed", loop.getChildren().isEmpty());
		Assert.assertTrue("The loop leaves the computation as an argument", loop.getDependencies().stream()
				.anyMatch(arg -> (Object) arg.getVariable().getProducer() == computation));

		Assert.assertEquals("No empty body is added", 2, enclosing.getChildren().size());
		Scope<Void> calls = enclosing.getChildren().get(0);
		Assert.assertSame(computation.getScope(null), calls.getRequiredScopes().get(0));
		Assert.assertSame(loop, enclosing.getChildren().get(1));
		Assert.assertTrue(enclosing.getStatements().isEmpty());
	}

	/**
	 * A plain scope runs its statements and then each child once, in order, so it is a sequence;
	 * a loop repeats its children and a choice runs at most one of them, so neither is.
	 */
	@Test(timeout = 10000)
	public void onlyPlainScopesAreSequences() {
		Variable<Integer, ?> idx = Variable.integer("_seq_i");
		Assert.assertTrue(new Scope<Void>("plain").isSequence());
		Assert.assertFalse(new Repeated<Void>(idx, idx.ref().lessThan(4)).isSequence());
		Assert.assertFalse(new Cases<Void>("branches").isSequence());
	}

	/**
	 * Composing a scope moves its statements into a body child and places a child calling each
	 * required scope, in order, ahead of the body and of the children the scope already had.
	 */
	@Test(timeout = 10000)
	public void callAheadPlacesCallsChildFirstThenBodyThenExistingChildren() {
		ExpressionAssignment<Double> a = declare("a", 1.0);
		ExpressionAssignment<Double> b = declare("b", 2.0);
		Scope<Void> existing = new Scope<>("existing");
		Scope<Void> first = new Scope<>("first");
		Scope<Void> second = new Scope<>("second");

		Scope<Void> scope = new Scope<>("composing");
		scope.getStatements().addAll(List.of(a, b));
		scope.getChildren().add(existing);
		scope.callAhead(List.of(first, second));

		Assert.assertTrue("The statements move into the body", scope.getStatements().isEmpty());
		Assert.assertTrue("The composing scope requires nothing itself", scope.getRequiredScopes().isEmpty());
		Assert.assertEquals(3, scope.getChildren().size());

		Scope<Void> calls = scope.getChildren().get(0);
		Assert.assertEquals("composing_calls", calls.getName());
		Assert.assertEquals(2, calls.getRequiredScopes().size());
		Assert.assertSame(first, calls.getRequiredScopes().get(0));
		Assert.assertSame(second, calls.getRequiredScopes().get(1));
		Assert.assertTrue(calls.getChildren().isEmpty());
		Assert.assertEquals(2, calls.getStatements().size());
		Assert.assertEquals("first", ((Method<?>) calls.getStatements().get(0)).getName());
		Assert.assertEquals("second", ((Method<?>) calls.getStatements().get(1)).getName());
		Assert.assertTrue(calls.getStatements().stream().allMatch(calls::isRequiredCall));
		Assert.assertTrue(calls.isCallingOnlyRequiredScopes());

		Scope<Void> body = scope.getChildren().get(1);
		Assert.assertEquals("composing_body", body.getName());
		Assert.assertEquals(List.of(a, b), body.getStatements());
		Assert.assertTrue(body.getRequiredScopes().isEmpty());

		Assert.assertSame(existing, scope.getChildren().get(2));
	}

	/** Composing with nothing to call leaves the scope exactly as it was. */
	@Test(timeout = 10000)
	public void callAheadWithNothingToCallChangesNothing() {
		ExpressionAssignment<Double> a = declare("a", 1.0);
		Scope<Void> scope = composed("unchanged", List.of(), a);

		Assert.assertEquals(List.of(a), scope.getStatements());
		Assert.assertTrue(scope.getChildren().isEmpty());
		Assert.assertTrue(scope.getRequiredScopes().isEmpty());
	}

	/**
	 * A loop or a choice cannot run a child ahead of the rest of its content, so composing one is
	 * refused and leaves it unchanged rather than placing the calls in its body or in a branch.
	 */
	@Test(timeout = 10000)
	public void callAheadIsRefusedForScopesThatAreNotSequences() {
		Variable<Integer, ?> idx = Variable.integer("_refuse_i");
		Repeated<Void> loop = new Repeated<>(idx, idx.ref().lessThan(4));
		ExpressionAssignment<Double> pre = declare("pre", 1.0);
		loop.getStatements().add(pre);
		Cases<Void> cases = new Cases<>("branches");

		for (Scope<Void> scope : List.<Scope<Void>>of(loop, cases)) {
			try {
				scope.callAhead(List.of(new Scope<>("required")));
				Assert.fail(scope.getClass().getSimpleName() + " must refuse to run calls ahead of its content");
			} catch (UnsupportedOperationException expected) {
				Assert.assertTrue(scope.getChildren().isEmpty());
				Assert.assertTrue(scope.getRequiredScopes().isEmpty());
			}
		}

		Assert.assertEquals(List.of(pre), loop.getStatements());
	}

	/**
	 * Only a plain call of one of the scope's own required scopes is a required call: not a call
	 * of a scope the scope does not require, not a call with a further parameter, and not any
	 * other statement.
	 */
	@Test(timeout = 10000)
	public void isRequiredCallAcceptsOnlyPlainCallsOfOwnRequiredScopes() {
		Scope<Void> required = new Scope<>("required");
		Scope<Void> other = new Scope<>("other");
		Scope<Void> scope = new Scope<>("caller");
		scope.getRequiredScopes().add(required);

		Assert.assertTrue(scope.isRequiredCall(required.call()));
		Assert.assertFalse("A call of a scope that is not required", scope.isRequiredCall(other.call()));
		Assert.assertFalse("A call with a further parameter",
				scope.isRequiredCall(required.call(new IntegerConstant(1))));
		Assert.assertFalse("A call of a member", scope.isRequiredCall(new Method<>(Double.class, "obj", "required")));
		Assert.assertFalse("An assignment", scope.isRequiredCall(declare("required", 1.0)));
		Assert.assertFalse("Not a call of anything once nothing is required",
				new Scope<Void>("empty").isRequiredCall(required.call()));
	}

	/**
	 * A scope that runs a call other than a plain call of a required scope may run anything; a
	 * scope whose only call is of a required scope does not.
	 */
	@Test(timeout = 10000)
	public void callingOnlyRequiredScopesFollowsEveryCallAmongTheStatements() {
		Scope<Void> required = new Scope<>("required");
		Scope<Void> scope = new Scope<>("caller");
		scope.getRequiredScopes().add(required);
		scope.getStatements().add(declare("a", 1.0));
		scope.getStatements().add(required.call());
		Assert.assertTrue(scope.isCallingOnlyRequiredScopes());

		scope.getStatements().add(new Method<>(Double.class, "external"));
		Assert.assertFalse(scope.isCallingOnlyRequiredScopes());
	}

	/** An absorbed scope's statements are placed ahead of the statements of the absorbing scope, in order. */
	@Test(timeout = 10000)
	public void absorbedStatementsPrecedeOwnStatements() {
		Scope<Void> scope = new Scope<>("absorbing");
		ExpressionAssignment<Integer> own = assign("own", 1);
		scope.getStatements().add(own);

		Scope<Void> absorbed = new Scope<>("absorbed");
		ExpressionAssignment<Integer> first = assign("first", 2);
		ExpressionAssignment<Integer> second = assign("second", 3);
		absorbed.getStatements().addAll(List.of(first, second));

		Assert.assertTrue(scope.tryAbsorb(absorbed));
		Assert.assertEquals(List.of(first, second, own), scope.getStatements());
	}

	/**
	 * A scope that requires another, whether it calls it among its own statements or through the
	 * child that composition gives it, cannot be inlined, because inlining would drop the call.
	 */
	@Test(timeout = 10000)
	public void scopeThatCallsARequiredScopeIsNotAbsorbed() {
		Scope<Void> scope = new Scope<>("absorbing");

		Scope<Void> required = new Scope<>("required");
		Scope<Void> calling = new Scope<>("calling");
		calling.getRequiredScopes().add(required);
		calling.getStatements().add(required.call());
		Assert.assertFalse(scope.tryAbsorb(calling));

		Scope<Void> composedScope = composed("composed", List.of(new Scope<>("required")), assign("x", 1));
		Assert.assertFalse(scope.tryAbsorb(composedScope));
		Assert.assertTrue(scope.getStatements().isEmpty());
	}

	/**
	 * Replacement carries a call of a required scope over unchanged, since its arguments must stay
	 * those of the function it calls, and rewrites the other statements.
	 */
	@Test(timeout = 10000)
	public void replaceKeepsRequiredCallsAndRewritesStatements() {
		StaticReference<Double> target = new StaticReference<>(Double.class, "target");
		StaticReference<Double> replacement = new StaticReference<>(Double.class, "replacement");

		Scope<Void> required = new Scope<>("required");
		Scope<Void> scope = new Scope<>("replacing");
		scope.getRequiredScopes().add(required);
		Method<?> call = required.call();
		scope.getStatements().add(call);
		scope.getStatements().add(new ExpressionAssignment<>(true,
				new StaticReference<>(Double.class, "result"), target));

		Scope<Void> replaced = scope.replace(target, replacement);
		Assert.assertEquals(2, replaced.getStatements().size());
		Assert.assertSame(call, replaced.getStatements().get(0));
		Assert.assertEquals(1, replaced.getRequiredScopes().size());
		Assert.assertSame(required, replaced.getRequiredScopes().get(0));

		ExpressionAssignment<?> rewritten = (ExpressionAssignment<?>) replaced.getStatements().get(1);
		Assert.assertEquals("result", rewritten.getDeclaredName());
		Assert.assertEquals(replacement, rewritten.getExpression());
	}

	/**
	 * Simplifying a composed scope keeps the calls child first, still calling its required scope,
	 * and the body second, with its declarations in order.
	 */
	@Test(timeout = 10000)
	public void simplifyKeepsCallsChildAheadOfBody() {
		Scope<Void> scope = composed("simplifying", List.of(new Scope<>("required")),
				declare("a", 1.0), declare("b", 2.0));

		Scope<Void> simplified = scope.simplify(new NoOpKernelStructureContext(), 0);
		Assert.assertTrue(simplified.getStatements().isEmpty());
		Assert.assertEquals(2, simplified.getChildren().size());

		Scope<Void> calls = simplified.getChildren().get(0);
		Assert.assertEquals(1, calls.getStatements().size());
		Assert.assertEquals("required", ((Method<?>) calls.getStatements().get(0)).getName());
		Assert.assertTrue(calls.isRequiredCall(calls.getStatements().get(0)));

		List<Statement<?>> body = simplified.getChildren().get(1).getStatements();
		Assert.assertEquals(0, indexOfDeclaration(body, "a"));
		Assert.assertEquals(1, indexOfDeclaration(body, "b"));
	}

	/**
	 * Simplification can remove the only reference a required scope makes to one of its arguments
	 * (here, a branch that no kernel index selects), which leaves the function generated for it
	 * with fewer parameters. The call must still pass exactly the arguments of that function, so
	 * that the generated code is valid and the scope still accounts for the call through it.
	 */
	@Test(timeout = 10000)
	public void simplifyKeepsCallMatchingTheFunctionItCalls() {
		ArrayVariable<Double> unread = new ArrayVariable<>(Double.class, "unread", new IntegerConstant(4));
		ArrayVariable<Double> written = new ArrayVariable<>(Double.class, "written", new IntegerConstant(4));
		Scope<Void> required = new Scope<>("required");
		required.assign(written.reference(new IntegerConstant(0)),
				Conditional.of(new KernelIndex().lessThan(new IntegerConstant(1)),
						new DoubleConstant(1.0), unread.reference(new IntegerConstant(0))));
		Assert.assertEquals(2, required.getArgumentVariables().size());

		Scope<Void> scope = composed("simplifying", List.of(required));
		Scope<Void> calls = scope.simplify(new NoOpKernelStructureContext(1), 0).getChildren().get(0);
		Scope<Void> function = calls.getRequiredScopes().get(0);
		Assert.assertEquals("Simplification removes the unread argument",
				List.of(written), function.getArgumentVariables());
		Assert.assertEquals("The call passes one argument for each parameter of the function",
				1, ((Method<?>) calls.getStatements().get(0)).getArguments().size());
		Assert.assertTrue(calls.isRequiredCall(calls.getStatements().get(0)));
		Assert.assertFalse("The function does not write the argument it no longer has",
				calls.containsAssignment(unread, 0, 4));
	}

	/**
	 * The expressions of a composed scope are collected from the calls child and the body: the call
	 * first, then the destination and value of each assignment.
	 */
	@Test(timeout = 10000)
	public void expressionCollectorReadsCallsAndAssignmentsOfComposedScope() {
		ExpressionAssignment<Double> a = declare("a", 1.0);
		Scope<Void> scope = composed("collected", List.of(new Scope<>("required")), a);

		List<Expression<?>> roots = ScopeExpressionCollector.collect(scope);
		Assert.assertEquals(3, roots.size());
		Assert.assertTrue(roots.stream().anyMatch(e -> e instanceof Method<?> m && "required".equals(m.getName())));
		Assert.assertTrue(roots.contains(a.getDestination()));
		Assert.assertTrue(roots.contains(a.getExpression()));
	}

	/**
	 * Every kind of statement states its expressions to the collector: the size of an array
	 * declaration, and the destination and value of an atomic accumulation into that array, are
	 * collected along with the assignments.
	 */
	@Test(timeout = 10000)
	public void expressionCollectorReadsDeclarationsAndAccumulations() {
		Scope<Void> scope = new Scope<>("statements");
		IntegerConstant size = new IntegerConstant(4);
		ArrayVariable<?> array = scope.declareArray("local", size);
		DoubleConstant added = new DoubleConstant(2.0);
		AtomicAccumulation<?> accumulation = new AtomicAccumulation(array.reference(new IntegerConstant(1)), added);
		scope.getStatements().add(accumulation);

		List<Expression<?>> roots = ScopeExpressionCollector.collect(scope);
		Assert.assertEquals(3, roots.size());
		Assert.assertTrue(roots.contains(size));
		Assert.assertTrue(roots.contains(accumulation.getDestination()));
		Assert.assertTrue(roots.contains(added));
	}

	/**
	 * A declaration hoisted out of a loop by loop-invariant code motion is placed ahead of the
	 * statements that already precede the loop.
	 */
	@Test(timeout = 30000)
	public void hoistedDeclarationPrecedesLoopStatements() {
		Variable<Integer, ?> idx = Variable.integer("_order_i");
		Repeated<Void> loop = new Repeated<>(idx, idx.ref().lessThan(10));
		loop.setName("hoist");
		loop.getStatements().add(declare("pre", 7.0));

		Scope<Void> body = new Scope<>("body");
		body.getStatements().add(declare("invariant", 42.0));
		loop.getChildren().add(body);

		Repeated<Void> simplified = (Repeated<Void>) loop.simplify(new NoOpKernelStructureContext(), 0);
		List<Statement<?>> statements = simplified.getStatements();

		Assert.assertEquals(0, indexOfDeclaration(statements, "invariant"));
		Assert.assertEquals(1, indexOfDeclaration(statements, "pre"));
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
