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

import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.scope.ExpressionCache;
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Tests that {@link ExpressionCache#getValueAt(TraversableExpression, Expression, Supplier)}
 * builds the value of a traversable expression at an index once while the cache is active, and
 * that returning it again leaves the cache counting expressions exactly as rebuilding it would
 * have, so that the candidates for common sub-expression replacement, and with them the
 * generated code, do not change.
 */
public class ExpressionCacheValueTest extends TestSuiteBase {

	/** A traversable expression whose values are only ever built through the cache. */
	private static final TraversableExpression<Double> SOURCE = index -> null;

	/** Another traversable expression, distinct from {@link #SOURCE}. */
	private static final TraversableExpression<Double> OTHER = index -> null;

	/**
	 * While a cache is active, the value of a source at an index is built the first time it is
	 * asked for, and the same expression is returned when it is asked for again with an equal
	 * index.
	 */
	@Test(timeout = 10000)
	public void valueIsBuiltOnceWhileTheCacheIsActive() {
		AtomicInteger builds = new AtomicInteger();
		Supplier<Expression<Double>> value = counting(builds, () -> chain("a", 16));

		new ExpressionCache().use(() -> {
			Expression<Double> first = ExpressionCache.valueAt(SOURCE, new IntegerConstant(3), value);
			Expression<Double> second = ExpressionCache.valueAt(SOURCE, new IntegerConstant(3), value);

			Assert.assertEquals(1, builds.get());
			Assert.assertSame(first, second);
		});
	}

	/**
	 * Without an active cache there is nothing to keep a value in, so it is built every time
	 * it is asked for.
	 */
	@Test(timeout = 10000)
	public void valueIsBuiltEveryTimeWithoutAnActiveCache() {
		AtomicInteger builds = new AtomicInteger();
		Supplier<Expression<Double>> value = counting(builds, () -> chain("b", 16));

		ExpressionCache.valueAt(SOURCE, new IntegerConstant(0), value);
		ExpressionCache.valueAt(SOURCE, new IntegerConstant(0), value);

		Assert.assertEquals(2, builds.get());
	}

	/**
	 * Values are kept separately for each source and for each index, and a cache that becomes
	 * active later, as the next kernel compiles, starts with no values at all.
	 */
	@Test(timeout = 10000)
	public void valuesAreKeptPerSourceIndexAndCache() {
		AtomicInteger builds = new AtomicInteger();
		Supplier<Expression<Double>> value = counting(builds, () -> chain("c", 16));

		new ExpressionCache().use(() -> {
			ExpressionCache.valueAt(SOURCE, new IntegerConstant(0), value);
			ExpressionCache.valueAt(SOURCE, new IntegerConstant(1), value);
			ExpressionCache.valueAt(OTHER, new IntegerConstant(0), value);
			Assert.assertEquals(3, builds.get());
		});

		new ExpressionCache().use(() -> ExpressionCache.valueAt(SOURCE, new IntegerConstant(0), value));
		Assert.assertEquals(4, builds.get());
	}

	/**
	 * A value that is returned again repeats the lookups its building made, so the cache ranks
	 * the frequent expressions, in the same order, as it does when the value is rebuilt every
	 * time it is asked for. That includes the values that the value itself asked for while it
	 * was built, and the values it reused.
	 */
	@Test(timeout = 10000)
	public void reuseCountsAsRebuildingWould() {
		ExpressionCache reused = new ExpressionCache();
		reused.use(() -> {
			for (int i = 0; i < 3; i++) {
				reused.getValueAt(OTHER, new IntegerConstant(0), () -> outer(reused, true));
			}
		});

		ExpressionCache rebuilt = new ExpressionCache();
		rebuilt.use(() -> {
			for (int i = 0; i < 3; i++) {
				outer(rebuilt, false);
			}
		});

		List<Expression<?>> expected = rebuilt.getFrequentExpressions();
		Assert.assertFalse("the comparison should rank some expressions", expected.isEmpty());
		Assert.assertEquals(expected, reused.getFrequentExpressions());
	}

	/**
	 * Builds a value whose building looks up its own expressions and asks twice for an inner
	 * value, either through the cache or by building the inner value again each time.
	 *
	 * @param cache the cache the value is built in
	 * @param reuse whether the inner value is obtained through the cache
	 * @return the value
	 */
	private static Expression<Double> outer(ExpressionCache cache, boolean reuse) {
		Expression<Double> first = reuse ?
				cache.getValueAt(SOURCE, new IntegerConstant(0), () -> inner(cache)) : inner(cache);
		Expression<Double> second = reuse ?
				cache.getValueAt(SOURCE, new IntegerConstant(0), () -> inner(cache)) : inner(cache);
		return lookUp(cache, (Expression<Double>) chain("o", 16).add(first).multiply(second));
	}

	/**
	 * Builds an inner value, looking up its expressions as building an expression does.
	 *
	 * @param cache the cache the value is built in
	 * @return the value
	 */
	private static Expression<Double> inner(ExpressionCache cache) {
		return lookUp(cache, chain("i", 18));
	}

	/**
	 * Looks up the given expression and every sub-expression of it, children first, as building
	 * the expression with the cache active does.
	 *
	 * @param cache      the cache
	 * @param expression the expression
	 * @return the expression
	 */
	private static Expression<Double> lookUp(ExpressionCache cache, Expression<Double> expression) {
		for (Expression<?> child : expression.getChildren()) {
			lookUp(cache, (Expression<Double>) child);
		}

		cache.get(expression);
		return expression;
	}

	/**
	 * Returns a supplier that counts how often it is asked for a value.
	 *
	 * @param builds the count of values built
	 * @param value  builds the value
	 * @return the counting supplier
	 */
	private static Supplier<Expression<Double>> counting(AtomicInteger builds, Supplier<Expression<Double>> value) {
		return () -> {
			builds.incrementAndGet();
			return value.get();
		};
	}

	/**
	 * Returns an expression of alternating products and sums over distinct references, which
	 * keeps every operation as its own node, so its compute cost grows with its length.
	 *
	 * @param name   the prefix of the reference names
	 * @param length the number of operations
	 * @return the expression, which the cache keeps
	 */
	private static Expression<Double> chain(String name, int length) {
		Expression<Double> chain = new StaticReference<>(Double.class, name + "0");

		for (int i = 1; i <= length; i++) {
			Expression<Double> next = new StaticReference<>(Double.class, name + i);
			chain = i % 2 == 1 ? (Expression<Double>) chain.multiply(next) : (Expression<Double>) chain.add(next);
		}

		Assert.assertTrue(ScopeSettings.isExpressionCacheTarget(chain));
		return chain;
	}
}
