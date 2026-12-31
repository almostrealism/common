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

import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.scope.Argument;
import io.almostrealism.scope.Argument.Expectation;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.Variable;
import io.almostrealism.sequence.DefaultIndex;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Verifies the arguments that {@link Argument#dependencies(java.util.Collection)} derives from
 * the variables some code depends on, as every {@link io.almostrealism.scope.Scope} does for its
 * statements: each of the variables is {@link Expectation#WILL_EVALUATE evaluated} by the code,
 * and every variable it depends on, through any length of delegate chain, is
 * {@link Expectation#EVALUATE_AHEAD evaluated ahead} of it, in the order the chain is followed
 * and without an argument being repeated. Also verifies the order that
 * {@link Argument#sort(List)} gives arguments by name.
 */
public class ArgumentDependenciesTests extends TestSuiteBase {

	/**
	 * Variables with no dependencies each yield one argument, which the code evaluates, in the
	 * order of the variables.
	 */
	@Test(timeout = 30000)
	public void directVariablesAreEvaluated() {
		Variable<Double, ?> a = new Variable<>("a", Double.class);
		Variable<Double, ?> b = new Variable<>("b", Double.class);

		Assert.assertEquals(Arrays.asList(
						new Argument<>(a, Expectation.WILL_EVALUATE),
						new Argument<>(b, Expectation.WILL_EVALUATE)),
				Argument.dependencies(Arrays.asList(a, b)));
	}

	/**
	 * Each variable along a chain of delegates is evaluated ahead of the code, nearest first.
	 */
	@Test(timeout = 30000)
	public void delegateChainIsEvaluatedAhead() {
		Variable<Double, ?> root = new Variable<>("root", Double.class);
		Variable<Double, ?> view = delegating("view", root);
		Variable<Double, ?> nested = delegating("nested", view);

		Assert.assertEquals(Arrays.asList(
						new Argument<>(nested, Expectation.WILL_EVALUATE),
						new Argument<>(view, Expectation.EVALUATE_AHEAD),
						new Argument<>(root, Expectation.EVALUATE_AHEAD)),
				Argument.dependencies(Arrays.asList(nested)));
	}

	/**
	 * A dependency that several variables share, and a variable the code depends on more than
	 * once, are each listed once, where they are first reached.
	 */
	@Test(timeout = 30000)
	public void sharedDependencyIsListedOnce() {
		Variable<Double, ?> root = new Variable<>("root", Double.class);
		Variable<Double, ?> first = delegating("first", root);
		Variable<Double, ?> second = delegating("second", root);

		Assert.assertEquals(Arrays.asList(
						new Argument<>(first, Expectation.WILL_EVALUATE),
						new Argument<>(root, Expectation.EVALUATE_AHEAD),
						new Argument<>(second, Expectation.WILL_EVALUATE)),
				Argument.dependencies(Arrays.asList(first, second, first)));
	}

	/**
	 * A variable that the code depends on directly, and that another of its variables also
	 * depends on, is listed with both expectations; it is the duplicate removal a scope applies
	 * to its arguments that chooses between them.
	 */
	@Test(timeout = 30000)
	public void directDependencyKeepsBothExpectations() {
		Variable<Double, ?> root = new Variable<>("root", Double.class);
		Variable<Double, ?> view = delegating("view", root);

		Assert.assertEquals(Arrays.asList(
						new Argument<>(view, Expectation.WILL_EVALUATE),
						new Argument<>(root, Expectation.EVALUATE_AHEAD),
						new Argument<>(root, Expectation.WILL_EVALUATE)),
				Argument.dependencies(Arrays.asList(view, root)));
	}

	/**
	 * A null variable contributes no argument.
	 */
	@Test(timeout = 30000)
	public void nullVariablesAreSkipped() {
		Variable<Double, ?> a = new Variable<>("a", Double.class);

		Assert.assertEquals(Collections.singletonList(new Argument<>(a, Expectation.WILL_EVALUATE)),
				Argument.dependencies(Arrays.asList(null, a)));
	}

	/**
	 * A variable adds its arguments after those already collected, without repeating any of
	 * them.
	 */
	@Test(timeout = 30000)
	public void collectedArgumentsAreNotRepeated() {
		Variable<Double, ?> root = new Variable<>("root", Double.class);
		Variable<Double, ?> view = delegating("view", root);

		List<Argument<?>> args = new ArrayList<>();
		args.add(new Argument<>(root, Expectation.EVALUATE_AHEAD));
		view.appendArguments(Expectation.WILL_EVALUATE, args);

		Assert.assertEquals(Arrays.asList(
						new Argument<>(root, Expectation.EVALUATE_AHEAD),
						new Argument<>(view, Expectation.WILL_EVALUATE)),
				args);
	}

	/**
	 * The delegate of an argument is an argument, evaluated ahead, for the delegate of its
	 * variable; an argument whose variable has no delegate has none.
	 */
	@Test(timeout = 30000)
	public void delegateArgumentIsEvaluatedAhead() {
		Variable<Double, ?> root = new Variable<>("root", Double.class);
		Variable<Double, ?> view = delegating("view", root);

		Assert.assertEquals(new Argument<>(root, Expectation.EVALUATE_AHEAD),
				new Argument<>(view, Expectation.WILL_EVALUATE).getDelegate());
		Assert.assertNull(new Argument<>(root, Expectation.WILL_EVALUATE).getDelegate());
	}

	/**
	 * A loop evaluates its condition and its interval on every iteration, so an array that only
	 * the condition or only the interval reads is an argument of the loop, even though no
	 * statement in its body reads it; a plain scope with the same body does not have it.
	 */
	@Test(timeout = 30000)
	public void loopArgumentsIncludeWhatItsConditionAndIntervalRead() {
		ArrayVariable<Integer> bound = new ArrayVariable<>(Integer.class, "bound", new IntegerConstant(1));
		ArrayVariable<Integer> step = new ArrayVariable<>(Integer.class, "step", new IntegerConstant(1));
		ArrayVariable<Double> written = new ArrayVariable<>(Double.class, "written", new IntegerConstant(4));

		DefaultIndex index = new DefaultIndex("i", 4);
		Repeated<Void> loop = new Repeated<>(Variable.integer("i"),
				index.lessThan(bound.reference(new IntegerConstant(0))),
				step.reference(new IntegerConstant(0)));
		Scope<Void> body = new Scope<>("body");
		body.assign(written.reference(index), new IntegerConstant(0));
		loop.getChildren().add(body);

		List<String> loopArguments = loop.getArguments().stream().map(Argument::getName).collect(Collectors.toList());
		Assert.assertTrue("The condition reads bound: " + loopArguments, loopArguments.contains("bound"));
		Assert.assertTrue("The interval reads step: " + loopArguments, loopArguments.contains("step"));
		Assert.assertTrue("The body writes written: " + loopArguments, loopArguments.contains("written"));
		Assert.assertEquals("Each argument is listed once: " + loopArguments,
				loopArguments.size(), new HashSet<>(loopArguments).size());

		Scope<Void> plain = new Scope<>("plain");
		Scope<Void> plainBody = new Scope<>("plainBody");
		plainBody.assign(written.reference(new IntegerConstant(0)), new IntegerConstant(0));
		plain.getChildren().add(plainBody);

		List<String> plainArguments = plain.getArguments().stream().map(Argument::getName).collect(Collectors.toList());
		Assert.assertTrue(plainArguments.contains("written"));
		Assert.assertFalse(plainArguments.contains("bound"));
		Assert.assertFalse(plainArguments.contains("step"));
	}

	/**
	 * Generated names are sorted in the order of their numbers, including where the number
	 * gains a digit, so the order does not depend on how many names were generated before.
	 */
	@Test(timeout = 30000)
	public void generatedNamesSortInCreationOrder() {
		assertSortedNames(Arrays.asList("_v100", "_v10", "_v99", "_v101", "_v9"),
				Arrays.asList("_v9", "_v10", "_v99", "_v100", "_v101"));
	}

	/**
	 * Names with different text before their number are sorted by that text, and an empty name
	 * is before every other.
	 */
	@Test(timeout = 30000)
	public void otherNamesSortByText() {
		assertSortedNames(Arrays.asList("b2", "output", "a10", "", "b", "a"),
				Arrays.asList("", "a", "a10", "b", "b2", "output"));
	}

	/**
	 * Among arguments with the sort hint of a null, the last one, an argument that is null or
	 * has no name is sorted before every argument with a name, and the two are equal to each
	 * other, so the order they are supplied in is kept.
	 */
	@Test(timeout = 30000)
	public void nullAndUnnamedSortFirst() {
		Argument<Double> named = new Argument<>(
				new Variable<>("a", Double.class), Expectation.WILL_EVALUATE);
		Argument<Double> unnamed = new Argument<>(
				new Variable<>(null, Double.class), Expectation.WILL_EVALUATE);
		named.getVariable().setSortHint(Integer.MAX_VALUE);
		unnamed.getVariable().setSortHint(Integer.MAX_VALUE);

		List<Argument<Double>> args = Arrays.asList(named, null, unnamed);
		Assert.assertTrue(Argument.sort(args));
		Assert.assertEquals(Arrays.asList(null, unnamed, named), args);

		args = Arrays.asList(unnamed, named, null);
		Assert.assertTrue(Argument.sort(args));
		Assert.assertEquals(Arrays.asList(unnamed, null, named), args);
	}

	/**
	 * Asserts the order in which arguments with equal sort hints are sorted.
	 *
	 * @param names    the names of the arguments, in the order they are supplied
	 * @param expected the names in the order they should be sorted
	 */
	private static void assertSortedNames(List<String> names, List<String> expected) {
		List<Argument<?>> args = new ArrayList<>();
		names.forEach(name -> args.add(new Argument<>(
				new Variable<>(name, Double.class), Expectation.WILL_EVALUATE)));

		Assert.assertTrue(Argument.sort(args));
		Assert.assertEquals(expected,
				args.stream().map(Argument::getName).collect(Collectors.toList()));
	}

	/**
	 * Creates a variable that delegates to another.
	 *
	 * @param name     the name of the variable
	 * @param delegate the variable to delegate to
	 * @return the delegating variable
	 */
	private static Variable<Double, ?> delegating(String name, Variable<Double, ?> delegate) {
		Variable<Double, Variable<Double, ?>> variable = new Variable<>(name, Double.class);
		variable.setDelegate(delegate);
		return variable;
	}

	/**
	 * Arguments named from one counter are sorted in the order they were numbered, reading the
	 * numbers as numbers, so the order does not change when the counter crosses into another
	 * digit count ({@code _v99} against {@code _v100}) and one computation keeps one argument order.
	 */
	@Test(timeout = 30000)
	public void sortReadsNumbersInNames() {
		for (int n : new int[] { 0, 7, 9, 95, 99, 998, 9999 }) {
			List<Argument<?>> args = new ArrayList<>();
			args.add(new Argument<>(new Variable<>("_v" + (n + 1), Double.class), Expectation.WILL_EVALUATE));
			args.add(new Argument<>(new Variable<>("_v" + n, Double.class), Expectation.WILL_EVALUATE));
			Argument.sort(args);

			Assert.assertEquals(Arrays.asList("_v" + n, "_v" + (n + 1)),
					args.stream().map(Argument::getName).collect(Collectors.toList()));
		}

		Assert.assertTrue(new Variable<>("a2b", Double.class).compareName(new Variable<>("a10b", Double.class)) < 0);
		Assert.assertTrue(new Variable<>("a10", Double.class).compareName(new Variable<>("b1", Double.class)) < 0);
		Assert.assertEquals(0, new Variable<>("x12", Double.class).compareName(new Variable<>("x12", Double.class)));
	}

	/**
	 * Only ASCII digits are read as numbers in names. Digits of another script, such as the
	 * Arabic-Indic three, compare as ordinary characters; reading them as numbers would make
	 * {@code "z" < "\u0663"} and {@code "\u0663" < "15"} while {@code "15" < "z"}, a cycle that
	 * breaks the contract of the sort.
	 */
	@Test(timeout = 30000)
	public void compareNameReadsOnlyAsciiDigits() {
		Variable<Double, ?> arabicThree = new Variable<>("\u0663", Double.class);
		Variable<Double, ?> fifteen = new Variable<>("15", Double.class);
		Variable<Double, ?> z = new Variable<>("z", Double.class);

		Assert.assertTrue(fifteen.compareName(z) < 0);
		Assert.assertTrue(z.compareName(arabicThree) < 0);
		Assert.assertTrue(fifteen.compareName(arabicThree) < 0);
		Assert.assertTrue(arabicThree.compareName(fifteen) > 0);

		Assert.assertEquals(new Variable<>("x", Double.class).nameShapeHash(),
				new Variable<>("x12", Double.class).nameShapeHash());
		Assert.assertNotEquals(new Variable<>("x", Double.class).nameShapeHash(),
				new Variable<>("x\u0663", Double.class).nameShapeHash());

		List<Argument<?>> args = new ArrayList<>();
		for (String name : new String[] { "z", "\u0663", "15", "\u0663\u0661", "2", "a\u0662" }) {
			args.add(new Argument<>(new Variable<>(name, Double.class), Expectation.WILL_EVALUATE));
		}

		Argument.sort(args);
		Assert.assertEquals(Arrays.asList("2", "15", "a\u0662", "z", "\u0663", "\u0663\u0661"),
				args.stream().map(Argument::getName).collect(Collectors.toList()));
	}
}
