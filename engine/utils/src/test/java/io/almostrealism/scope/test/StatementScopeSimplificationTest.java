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

import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.code.OperationAdapter;
import io.almostrealism.code.Precision;
import io.almostrealism.code.Statement;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.kernel.KernelStructure;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.kernel.NoOpKernelStructureContext;
import io.almostrealism.lang.CodePrintWriter;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Cases;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.Variable;
import org.almostrealism.c.CPrintWriter;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Tests that a {@link Statement} may {@link Statement#simplify(KernelStructureContext, int)
 * simplify} into a {@link Scope}, and that {@link Scope#simplify(KernelStructureContext, int)}
 * runs such a scope where the statement ran, for any kind of statement and any kind of scope.
 *
 * <p>The statement used here is not one the framework defines: it stands for any statement whose
 * work is better done by a scope. It becomes a scope of two assignments, so that the order in which
 * everything runs can be read off the assignments.</p>
 */
public class StatementScopeSimplificationTest extends TestSuiteBase {
	/** A context with no simplification rules of its own. */
	private final KernelStructureContext context = new NoOpKernelStructureContext();

	/**
	 * Returns an assignment of a constant to a variable of the given name.
	 *
	 * @param name the name of the assigned variable
	 * @return the assignment
	 */
	private static ExpressionAssignment<Double> assignment(String name) {
		return new ExpressionAssignment<>(new StaticReference<>(Double.class, name), new DoubleConstant(1.0));
	}

	/**
	 * Returns a scope with an assignment of each of the given names.
	 *
	 * @param name  the name of the scope
	 * @param names the assigned names
	 * @return the scope
	 */
	private static Scope<Void> scopeOf(String name, String... names) {
		Scope<Void> scope = new Scope<>(name);
		for (String n : names) scope.getStatements().add(assignment(n));
		return scope;
	}

	/**
	 * Returns the names of the variables assigned by the given statements, in order.
	 *
	 * @param statements the statements, which must all be assignments
	 * @return the assigned names
	 */
	private static List<String> assigned(List<? extends Statement<?>> statements) {
		return statements.stream()
				.map(s -> ((StaticReference<?>) ((ExpressionAssignment<?>) s).getDestination()).getName())
				.collect(Collectors.toList());
	}

	/**
	 * Returns the names of the variables a scope and its descendants assign, in the order the code
	 * generated from them assigns them.
	 *
	 * @param scope a scope of assignments and of scopes that run their children once each, in order
	 * @return the assigned names
	 */
	private static List<String> runOrder(Scope<?> scope) {
		return assigned(scope.collectAssignments());
	}

	/** A scope whose statements all remain statements is simplified as it always was. */
	@Test(timeout = 30000)
	public void statementsThatRemainStatementsStayInPlace() {
		Scope<Void> scope = scopeOf("plain", "a", "b", "c");
		scope.add(scopeOf("child", "d"));

		Scope<Void> simplified = scope.simplify(context);
		Assert.assertEquals(List.of("a", "b", "c"), assigned(simplified.getStatements()));
		Assert.assertEquals(1, simplified.getChildren().size());
		Assert.assertEquals("child", simplified.getChildren().get(0).getName());
	}

	/**
	 * In a sequence, the scope a statement became runs after the statements before it and before
	 * the statements after it, which run before the children of the scope.
	 */
	@Test(timeout = 30000)
	public void scopeRunsWhereTheStatementRan() {
		Scope<Void> scope = scopeOf("sequence", "a");
		scope.getStatements().add(new ExpandingStatement("e"));
		scope.getStatements().add(assignment("b"));
		scope.getStatements().add(assignment("c"));
		scope.add(scopeOf("child", "d"));

		Scope<Void> simplified = scope.simplify(context);
		Assert.assertEquals(List.of("a"), assigned(simplified.getStatements()));
		Assert.assertEquals(List.of("a", "e_0", "e_1", "b", "c", "d"), runOrder(simplified));
		Assert.assertEquals(3, simplified.getChildren().size());
		Assert.assertEquals("child", simplified.getChildren().get(2).getName());
	}

	/**
	 * Statements that become scopes one after another, and statements between and after them, run
	 * in the order of the statements, and every scope that holds them has a name of its own.
	 */
	@Test(timeout = 30000)
	public void consecutiveScopesKeepTheOrderOfTheStatements() {
		Scope<Void> scope = new Scope<>("consecutive");
		scope.getStatements().add(new ExpandingStatement("e"));
		scope.getStatements().add(new ExpandingStatement("f"));
		scope.getStatements().add(assignment("a"));
		scope.getStatements().add(new ExpandingStatement("g"));
		scope.getStatements().add(assignment("b"));

		Scope<Void> simplified = scope.simplify(context);
		Assert.assertTrue(simplified.getStatements().isEmpty());
		Assert.assertEquals(List.of("e_0", "e_1", "f_0", "f_1", "a", "g_0", "g_1", "b"),
				runOrder(simplified));

		Set<String> names = new HashSet<>();
		names.add(simplified.getName());
		simplified.getChildren().forEach(child -> Assert.assertTrue(child.getName(), names.add(child.getName())));
		Assert.assertEquals(6, names.size());
	}

	/** Simplifying the same scope again introduces scopes with names not used before. */
	@Test(timeout = 30000)
	public void everySimplificationIntroducesNewNames() {
		Scope<Void> scope = new Scope<>("again");
		scope.getStatements().add(new ExpandingStatement("e"));
		scope.getStatements().add(assignment("a"));

		Set<String> names = new HashSet<>();
		for (int i = 0; i < 3; i++) {
			for (Scope<Void> child : scope.simplify(context).getChildren()) {
				Assert.assertTrue(child.getName(), names.add(child.getName()));
			}
		}

		Assert.assertEquals(6, names.size());
	}

	/**
	 * A loop runs its statements once before its body, so a scope one of them became runs between
	 * them, ahead of the loop, in a plain scope that stands in for the loop under its name.
	 */
	@Test(timeout = 30000)
	public void loopStatementsRunBeforeTheLoop() {
		Variable<Integer, ?> index = Variable.integer("statementScopeLoop_i");
		Repeated<Void> loop = new Repeated<>(index, index.ref().lessThan(10));
		loop.setName("statementScopeLoop");
		loop.getStatements().add(assignment("a"));
		loop.getStatements().add(new ExpandingStatement("e"));
		loop.getStatements().add(assignment("b"));

		Scope<Void> body = new Scope<>("statementScopeBody");
		body.getStatements().add(new ExpressionAssignment<>(
				new StaticReference<>(Integer.class, "d"), (Expression) index.ref()));
		loop.add(body);

		Scope<Void> simplified = loop.simplify(context);
		Assert.assertFalse(simplified instanceof Repeated);
		Assert.assertEquals("statementScopeLoop", simplified.getName());
		Assert.assertEquals(List.of("a"), assigned(simplified.getStatements()));
		Assert.assertEquals(3, simplified.getChildren().size());
		Assert.assertEquals(List.of("e_0", "e_1"), runOrder(simplified.getChildren().get(0)));
		Assert.assertEquals(List.of("b"), runOrder(simplified.getChildren().get(1)));

		Repeated<Void> simplifiedLoop = (Repeated<Void>) simplified.getChildren().get(2);
		Assert.assertTrue(simplifiedLoop.getStatements().isEmpty());
		Assert.assertEquals(List.of("d"), runOrder(simplifiedLoop.getChildren().get(0)));
	}

	/** The statements of a choice among branches run before it, and so does a scope one became. */
	@Test(timeout = 30000)
	public void caseStatementsRunBeforeTheBranches() {
		Variable<Integer, ?> selector = Variable.integer("statementScopeSelector");
		Cases<Void> cases = new Cases<>("statementScopeCases");
		cases.getStatements().add(new ExpandingStatement("e"));
		cases.getStatements().add(assignment("a"));
		cases.addCase(selector.ref().greaterThan(new IntegerConstant(0)), scopeOf("positive", "p"));
		cases.add(scopeOf("otherwise", "q"));

		Scope<Void> simplified = cases.simplify(context);
		Assert.assertFalse(simplified instanceof Cases);
		Assert.assertEquals("statementScopeCases", simplified.getName());
		Assert.assertTrue(simplified.getStatements().isEmpty());
		Assert.assertEquals(3, simplified.getChildren().size());
		Assert.assertEquals(List.of("e_0", "e_1"), runOrder(simplified.getChildren().get(0)));
		Assert.assertEquals(List.of("a"), runOrder(simplified.getChildren().get(1)));

		Cases<Void> branches = (Cases<Void>) simplified.getChildren().get(2);
		Assert.assertTrue(branches.getStatements().isEmpty());
		Assert.assertEquals(1, branches.getConditions().size());
		Assert.assertEquals(2, branches.getChildren().size());
	}

	/**
	 * A scope a statement became, nested in a child, runs where the statement ran in that child,
	 * and the scopes around it are unaffected.
	 */
	@Test(timeout = 30000)
	public void nestedStatementBecomesScopeInItsOwnScope() {
		Scope<Void> child = scopeOf("inner", "b");
		child.getStatements().add(new ExpandingStatement("e"));
		child.getStatements().add(assignment("c"));

		Scope<Void> scope = scopeOf("outer", "a");
		scope.add(child);
		scope.add(scopeOf("last", "d"));

		Scope<Void> simplified = scope.simplify(context);
		Assert.assertEquals(List.of("a"), assigned(simplified.getStatements()));
		Assert.assertEquals(2, simplified.getChildren().size());
		Assert.assertEquals(List.of("a", "b", "e_0", "e_1", "c", "d"), runOrder(simplified));
	}

	/**
	 * An array declared after a statement that becomes a scope is still local storage: neither the
	 * statements that fill it nor a child that reads it make it an argument of the simplified
	 * scope, whose arguments are those the scope had before it was simplified.
	 */
	@Test(timeout = 30000)
	public void arrayDeclaredAfterTheStatementIsNotAnArgument() {
		ArrayVariable<Double> in = new ArrayVariable<>(Double.class, "in", new IntegerConstant(4));
		ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", new IntegerConstant(4));

		Scope<Void> scope = new Scope<>("declaring");
		scope.getStatements().add(new ExpandingStatement("e"));
		ArrayVariable<Double> local = (ArrayVariable<Double>) scope.declareArray("local", new IntegerConstant(2));
		scope.assign(local.reference(new IntegerConstant(0)), in.reference(new IntegerConstant(0)));

		Scope<Void> child = new Scope<>("child");
		child.assign(out.reference(new IntegerConstant(0)), local.reference(new IntegerConstant(0)));
		scope.add(child);

		for (Scope<Void> s : List.of(scope, scope.simplify(context))) {
			Set<String> names = s.getArgumentVariables().stream()
					.map(Variable::getName).collect(Collectors.toSet());
			Assert.assertEquals(Set.of("in", "out"), names);
		}
	}

	/** A statement that simplifies into something that is neither a statement nor a scope is refused. */
	@Test(timeout = 30000)
	public void resultThatIsNeitherIsRefused() {
		Scope<Void> scope = new Scope<>("neither");
		scope.getStatements().add(new ExpandingStatement("e") {
			@Override
			public KernelStructure<?> simplify(KernelStructureContext context, int depth) {
				return new DoubleConstant(1.0);
			}
		});

		Assert.assertThrows(IllegalStateException.class, () -> scope.simplify(context));
	}

	/**
	 * A subclass that overrides {@link Scope#simplify(KernelStructureContext, int)} in the ordinary
	 * way, calling it through {@code super}, receives a scope of its own type on which the parent's
	 * simplification has already been done: the scope a statement became runs where the statement
	 * ran, and the subclass adds its own work to that result. In a sequence the scopes the
	 * statements became are already its first children, so a statement the subclass adds runs
	 * before them, as every statement of a sequence runs before its children.
	 */
	@Test(timeout = 30000)
	public void subclassBuildsOnTheParentSimplification() {
		LabelledScope scope = new LabelledScope("labelled", "label", true);
		scope.getStatements().add(assignment("a"));
		scope.getStatements().add(new ExpandingStatement("e"));
		scope.getStatements().add(assignment("b"));
		scope.add(scopeOf("child", "d"));

		Scope<Void> simplified = scope.simplify(context);
		Assert.assertTrue(simplified instanceof LabelledScope);
		Assert.assertEquals("label_simplified", ((LabelledScope) simplified).getLabel());
		Assert.assertEquals(List.of("a", "s"), assigned(simplified.getStatements()));
		Assert.assertEquals(3, simplified.getChildren().size());
		Assert.assertEquals(List.of("a", "s", "e_0", "e_1", "b", "d"), runOrder(simplified));
	}

	/**
	 * A subclass that is not a sequence also receives a scope of its own type from
	 * {@code super.simplify}. The statements that became scopes cannot run among its children, so
	 * they are placed ahead of it once its override is done, and the code it adds before its
	 * children still runs after all of them.
	 */
	@Test(timeout = 30000)
	public void subclassThatIsNotASequenceBuildsOnTheParentSimplification() {
		LabelledScope scope = new LabelledScope("unordered", "label", false);
		scope.getStatements().add(assignment("a"));
		scope.getStatements().add(new ExpandingStatement("e"));
		scope.getStatements().add(assignment("b"));
		scope.add(scopeOf("child", "d"));

		Scope<Void> own = scope.simplify(context, 0);
		Assert.assertTrue(own instanceof LabelledScope);
		Assert.assertEquals("label_simplified", ((LabelledScope) own).getLabel());
		Assert.assertEquals(List.of("s"), assigned(own.getStatements()));

		Scope<Void> placed = own.placeSimplifiedStatements();
		Assert.assertEquals("unordered", placed.getName());
		Assert.assertSame(own, placed.getChildren().get(placed.getChildren().size() - 1));
		Assert.assertEquals(List.of("a", "e_0", "e_1", "b", "s", "d"), runOrder(placed));
		Assert.assertSame(own, own.placeSimplifiedStatements());

		Assert.assertEquals(List.of("a", "e_0", "e_1", "b", "s", "d"), runOrder(scope.simplify(context)));
	}

	/**
	 * A scope that is not a sequence, whose simplified statements were never placed ahead of it,
	 * is refused when it is written, rather than rendered without them. Once they are placed, the
	 * scope that runs them is written.
	 */
	@Test(timeout = 30000)
	public void unplacedStatementsAreRefusedWhenWritten() {
		LabelledScope scope = new LabelledScope("unplaced", "label", false);
		scope.getStatements().add(new ExpandingStatement("e"));

		Scope<Void> own = scope.simplify(context, 0);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		CodePrintWriter writer = new CPrintWriter(out, "unplacedTest", Precision.FP64);
		Assert.assertThrows(IllegalStateException.class, () -> own.write(writer));

		own.placeSimplifiedStatements().write(writer);
		writer.flush();
		Assert.assertTrue(out.toString().contains("e_1"));
	}

	/**
	 * A scope with a label of its own that its simplification rewrites, and a statement it adds
	 * after the statements the parent simplified, as a subclass adds the code it renders before its
	 * children.
	 */
	private static class LabelledScope extends Scope<Void> {
		/** The label, which simplification rewrites. */
		private String label;

		/** Whether this scope runs its children once each, in order. */
		private final boolean sequence;

		/**
		 * Creates a labelled scope.
		 *
		 * @param name     the name of the scope
		 * @param label    the label
		 * @param sequence whether the scope is a {@link Scope#isSequence() sequence}
		 */
		LabelledScope(String name, String label, boolean sequence) {
			super(name);
			this.label = label;
			this.sequence = sequence;
		}

		/**
		 * Returns the label.
		 *
		 * @return the label
		 */
		String getLabel() { return label; }

		@Override
		public boolean isSequence() { return sequence; }

		@Override
		protected Scope<Void> createGenerated() {
			return new LabelledScope(getName(), label, sequence);
		}

		/**
		 * {@inheritDoc}
		 *
		 * <p>Builds on the parent's result: relabels it and adds an assignment of {@code s} after
		 * its statements.</p>
		 */
		@Override
		public Scope<Void> simplify(KernelStructureContext context, int depth) {
			LabelledScope simplified = (LabelledScope) super.simplify(context, depth);
			simplified.label = label + "_simplified";
			simplified.getStatements().add(assignment("s"));
			return simplified;
		}
	}

	/**
	 * A statement that simplifies into a scope of two assignments, named from the name it is
	 * given.
	 */
	private static class ExpandingStatement implements Statement<KernelStructure<?>> {
		/** The prefix of the names the scope assigns. */
		private final String name;

		/**
		 * Creates a statement whose scope assigns {@code name_0} and then {@code name_1}.
		 *
		 * @param name the prefix of the assigned names
		 */
		ExpandingStatement(String name) {
			this.name = name;
		}

		@Override
		public String getStatement(LanguageOperations lang) { return "expanding();"; }

		@Override
		public List<Variable<?, ?>> getDependencies() { return new ArrayList<>(); }

		/**
		 * {@inheritDoc}
		 *
		 * <p>Becomes a scope named by {@link OperationAdapter#functionName(Class)}, as every scope a
		 * statement becomes must be named uniquely.</p>
		 */
		@Override
		public KernelStructure<?> simplify(KernelStructureContext context, int depth) {
			return scopeOf(OperationAdapter.functionName(getClass()), name + "_0", name + "_1");
		}

		@Override
		public KernelStructure<?> replace(Expression target, Expression replacement) { return this; }

		@Override
		public void appendExpressionRoots(List<Expression<?>> roots) { }
	}
}
