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
import io.almostrealism.code.Statement;
import io.almostrealism.expression.Ceiling;
import io.almostrealism.expression.Cosine;
import io.almostrealism.expression.Exp;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.Floor;
import io.almostrealism.expression.Sine;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import io.almostrealism.scope.ExpressionCache;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests that a transcendental function evaluated by many statements of a kernel is declared
 * once, as the common-subexpression replacement of {@link Scope} does for any frequent
 * expression.
 *
 * <p>An unrolled assignment writes one element per statement, and every statement may apply
 * the same {@code cos} or {@code sin} to the same operand while the expressions around it differ
 * from one statement to the next. Only an expression the active {@link ExpressionCache} has seen
 * often enough is offered for replacement, so the functions themselves must be counted by it,
 * not only the statements that contain them.</p>
 */
public class TranscendentalReplacementTest extends TestSuiteBase {
	/** Language operations used to render the statements. */
	private static final LanguageOperations lang = new LanguageOperationsStub();

	/** Number of statements, as many as an unrolled assignment of a 256-element item writes. */
	private static final int STATEMENTS = 256;

	/**
	 * Statements of the form {@code out_k = (cos(x) * a_k) + (sin(x) * b_k)} declare {@code cos(x)}
	 * and {@code sin(x)} once each, and no statement evaluates either function again.
	 */
	@Test(timeout = 60000)
	public void repeatedFunctionsAreDeclaredOnce() {
		ExpressionCache cache = new ExpressionCache();
		List<Statement<?>> result = new ArrayList<>();

		cache.use(() -> {
			Expression<Double> angle = new StaticReference<>(Double.class, "x");
			List<Statement<?>> statements = new ArrayList<>();

			for (int k = 0; k < STATEMENTS; k++) {
				Expression<?> value = Cosine.of(angle).multiply(new StaticReference<>(Double.class, "a" + k))
						.add(Sine.of(angle).multiply(new StaticReference<>(Double.class, "b" + k)));
				statements.add(new ExpressionAssignment(false, new StaticReference<>(Double.class, "out" + k), value));
			}

			Assert.assertTrue("cos(x) should be a frequent expression",
					cache.getFrequentExpressions().contains(Cosine.of(angle)));
			Assert.assertTrue("sin(x) should be a frequent expression",
					cache.getFrequentExpressions().contains(Sine.of(angle)));

			result.addAll(new ReplacementScope().replace(statements));
		});

		List<String> rendered = new ArrayList<>();
		for (Statement<?> statement : result) {
			rendered.add(((ExpressionAssignment<?>) statement).getExpression().getExpression(lang));
		}

		Assert.assertEquals("one declaration for each function, then the statements",
				STATEMENTS + 2, rendered.size());
		Assert.assertEquals(1, rendered.stream().filter(s -> s.contains("cos(")).count());
		Assert.assertEquals(1, rendered.stream().filter(s -> s.contains("sin(")).count());
	}

	/**
	 * A function rebuilt from new children by {@link Expression#generate(List)}, which
	 * recreates the node as happens when a kernel is simplified, is counted by the active cache
	 * just as one built by {@code of} is. The original node is built with no cache active, so
	 * every occurrence the cache sees comes from the recreated nodes.
	 */
	@Test(timeout = 60000)
	public void recreatedFunctionsAreCounted() {
		Expression<Double> angle = new StaticReference<>(Double.class, "x");
		Expression<Double> cos = Cosine.of(angle);
		Expression<Double> sin = Sine.of(angle);
		ExpressionCache cache = new ExpressionCache();

		cache.use(() -> {
			Assert.assertFalse(cache.getFrequentExpressions().contains(cos));

			for (int k = 0; k < STATEMENTS; k++) {
				cos.generate(List.of(new StaticReference<>(Double.class, "x")));
				sin.generate(List.of(new StaticReference<>(Double.class, "x")));
			}

			Assert.assertTrue("recreated cos(x) should be a frequent expression",
					cache.getFrequentExpressions().contains(cos));
			Assert.assertTrue("recreated sin(x) should be a frequent expression",
					cache.getFrequentExpressions().contains(sin));
		});
	}

	/**
	 * A function whose recreation folds through its factory, as {@link Exp} does, is counted once
	 * for each recreation and not twice. Recreated alongside {@code cos(x)}, whose node is built
	 * directly, {@code exp(x)} must become frequent after exactly as many recreations; counting
	 * each of its recreations twice would make it frequent sooner.
	 */
	@Test(timeout = 60000)
	public void recreatedFunctionsAreCountedOnce() {
		Expression<Double> exp = Exp.of(new StaticReference<>(Double.class, "x"));
		Expression<Double> cos = Cosine.of(new StaticReference<>(Double.class, "x"));
		int rounds = 2 * ScopeSettings.getExpressionCacheFrequencyThreshold() + 2;
		ExpressionCache cache = new ExpressionCache();

		cache.use(() -> {
			for (int k = 0; k < rounds; k++) {
				exp.generate(List.of(new StaticReference<>(Double.class, "x")));
				cos.generate(List.of(new StaticReference<>(Double.class, "x")));

				List<Expression<?>> frequent = cache.getFrequentExpressions();
				Assert.assertEquals("exp(x) and cos(x) after " + (k + 1) + " recreations",
						frequent.contains(cos), frequent.contains(exp));
			}

			Assert.assertTrue("recreated exp(x) should be a frequent expression",
					cache.getFrequentExpressions().contains(exp));
		});
	}

	/**
	 * Verifies that recreating {@code floor(cos(x))} or {@code ceil(cos(x))} counts the rounding
	 * node once in the active {@link ExpressionCache}, as {@link #recreatedFunctionsAreCountedOnce()}
	 * does for {@code exp(x)}. The {@code cos(x)} operand makes each rounding node costly enough
	 * to be a cache target, and a new operand is built for each round so that every round really
	 * recreates the nodes. Each must become frequent after exactly as many recreations as
	 * {@code exp(cos(x))}, whose recreation is counted once.
	 */
	@Test(timeout = 60000)
	public void recreatedRoundingIsCountedOnce() {
		Expression<Double> operand = Cosine.of(new StaticReference<>(Double.class, "x"));
		Expression<Double> floor = Floor.of(operand);
		Expression<Double> ceil = Ceiling.of(operand);
		Expression<Double> exp = Exp.of(operand);
		int rounds = 2 * ScopeSettings.getExpressionCacheFrequencyThreshold() + 2;
		ExpressionCache cache = new ExpressionCache();

		cache.use(() -> {
			for (int k = 0; k < rounds; k++) {
				floor.generate(List.of(Cosine.of(new StaticReference<>(Double.class, "x"))));
				ceil.generate(List.of(Cosine.of(new StaticReference<>(Double.class, "x"))));
				exp.generate(List.of(Cosine.of(new StaticReference<>(Double.class, "x"))));

				List<Expression<?>> frequent = cache.getFrequentExpressions();
				Assert.assertEquals("floor(cos(x)) and exp(cos(x)) after " + (k + 1) + " recreations",
						frequent.contains(exp), frequent.contains(floor));
				Assert.assertEquals("ceil(cos(x)) and exp(cos(x)) after " + (k + 1) + " recreations",
						frequent.contains(exp), frequent.contains(ceil));
			}

			Assert.assertTrue("recreated floor(cos(x)) should be a frequent expression",
					cache.getFrequentExpressions().contains(floor));
		});
	}

	/** A {@link Scope} that exposes its replacement step to this test. */
	private static class ReplacementScope extends Scope<Void> {
		/** Creates a scope with a fixed name, so declared references are named alike. */
		ReplacementScope() {
			super("transcendentalReplacement");
		}

		/**
		 * Replaces the frequent expressions of the active cache in the given statements.
		 *
		 * @param statements the statements to process
		 * @return the declarations followed by the rewritten statements
		 */
		List<Statement<?>> replace(List<Statement<?>> statements) {
			return processReplacements(statements, ExpressionCache::getCurrentFrequentExpressions);
		}
	}
}
