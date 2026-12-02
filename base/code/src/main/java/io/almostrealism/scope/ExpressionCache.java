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

package io.almostrealism.scope;

import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.expression.Expression;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.util.FrequencyCache;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Thread-local cache for expression deduplication during compilation.
 *
 * <p>{@code ExpressionCache} identifies and reuses equivalent expressions during
 * code generation to reduce expression tree size and improve compilation performance.
 * It uses a frequency-based caching strategy organized by expression tree depth.</p>
 *
 * <h2>Purpose</h2>
 * <p>During compilation, the same sub-expressions often appear multiple times. Without
 * caching, each occurrence creates a separate node in the expression tree, leading to:
 * <ul>
 *   <li>Exponentially growing expression trees</li>
 *   <li>Redundant computations in generated code</li>
 *   <li>Longer compilation times</li>
 *   <li>Larger generated kernels</li>
 * </ul>
 * </p>
 *
 * <p>{@code ExpressionCache} solves this by returning a cached reference when an
 * equivalent expression is encountered, ensuring each unique expression exists only once.</p>
 *
 * <h2>Usage Pattern</h2>
 * <p>The cache is thread-local and must be activated via {@link #use(Runnable)} or
 * {@link #use(Supplier)}:</p>
 * <pre>{@code
 * ExpressionCache cache = new ExpressionCache();
 *
 * // Activate cache for a scope of work
 * cache.use(() -> {
 *     // All expression matching within this scope uses this cache
 *     Expression<?> result = computeSomething();
 *     return result;
 * });
 *
 * // Static lookup (uses current thread's cache)
 * Expression<?> deduped = ExpressionCache.match(expression);
 * }</pre>
 *
 * <h2>Architecture</h2>
 * <ul>
 *   <li>Expressions are grouped by tree depth to optimize lookup performance</li>
 *   <li>{@link FrequencyCache} tracks usage frequency for cache eviction</li>
 *   <li>{@link ScopeSettings#isExpressionCacheTarget(Expression)} controls which expressions are cached</li>
 *   <li>{@link #getFrequentExpressions()} returns commonly occurring expressions (useful for optimization analysis)</li>
 *   <li>{@link #getValueAt(TraversableExpression, Expression, Supplier)} builds the value of a
 *       computation at an index once, however often the graph reads it</li>
 * </ul>
 *
 * <h2>Thread Safety</h2>
 * <p>Each thread has its own cache via {@link ThreadLocal}. The cache is automatically
 * scoped to the current compilation unit via {@link #use(Runnable)}.</p>
 *
 * @see ScopeSettings#isExpressionCacheTarget(Expression)
 * @see ScopeSettings#getExpressionCacheSize()
 * @see FrequencyCache
 * @author Michael Murray
 */
public class ExpressionCache {
	/** The cache instance active on the current thread, or {@code null} if none. */
	private static ThreadLocal<ExpressionCache> current = new ThreadLocal<>();

	/** Operation metadata associated with the current cache scope, used for timing annotations. */
	private static ThreadLocal<OperationMetadata> currentMetadata = new ThreadLocal<>();

	/**
	 * Per-depth frequency caches keyed by {@link Expression#treeDepth()}. Only a
	 * {@link #get(Expression) lookup} changes them, which is what lets
	 * {@link #frequentExpressions} be kept until the next one.
	 */
	private final Map<Integer, FrequencyCache<Expression<?>, Expression<?>>> caches;

	/**
	 * The ranking last returned by {@link #getFrequentExpressions()}, kept until the next
	 * {@link #get(Expression) lookup} changes the cache, or {@code null} when there is no
	 * ranking to return again.
	 */
	private List<Expression<?>> frequentExpressions;

	/**
	 * The values {@link #getValueAt(TraversableExpression, Expression, Supplier) built} while
	 * this cache is active, keyed by the identity of the {@link TraversableExpression} that
	 * provided each and then by the index it was read at.
	 */
	private final Map<TraversableExpression<?>, Map<Expression<?>, BuiltValue>> values;

	/**
	 * The values being built, the innermost first. The {@link #get(Expression) lookups} made
	 * while a value is built are recorded by the innermost value being built.
	 */
	private final Deque<BuiltValue> building;

	/**
	 * The number of {@link BuiltValue#repeat(ExpressionCache) repetitions} in progress. The
	 * lookups a repetition makes are not recorded one by one, since the value being repeated is
	 * recorded instead.
	 */
	private int repeating;

	/**
	 * Creates a new, empty {@link ExpressionCache}.
	 */
	public ExpressionCache() {
		caches = new HashMap<>();
		values = new IdentityHashMap<>();
		building = new ArrayDeque<>();
	}

	/**
	 * Returns the value of {@code source} at {@code index}, obtaining it from {@code value} only
	 * the first time this cache is asked for it.
	 *
	 * <p>A computation that reads one of its inputs several times at the same index, or a graph
	 * in which several computations read a shared input, asks that input for the same value
	 * again and again. Each request rebuilds the whole expression of the value, including
	 * everything the input reads in turn, so without this the cost of building the expression of
	 * a kernel grows with the number of paths through the graph rather than with the size of
	 * the graph, which for deep geometric graphs is many orders of magnitude more. While a
	 * kernel is compiled its arguments do not change, so the value of an input at an index does
	 * not change either, and the expression built the first time can be returned again.</p>
	 *
	 * <p>Building a value also {@link #get(Expression) looks up} every expression it creates,
	 * and those lookups are what count how often each expression occurs, which decides the
	 * candidates for {@link CommonSubexpressions common sub-expression replacement}. The lookups
	 * made while a value is built are therefore recorded with it, and made again, in the same
	 * order, each time the value is returned again. The cache then holds exactly what it would
	 * have held had the value been rebuilt, so the generated code is the same, and repeating a
	 * lookup costs far less than building the expression that made it.</p>
	 *
	 * @param <T>    the type of the value
	 * @param source the traversable expression whose value is obtained
	 * @param index  the index of the value
	 * @param value  builds the value, when it has not been built yet
	 * @return the value of {@code source} at {@code index}
	 */
	public <T> Expression<T> getValueAt(TraversableExpression<T> source, Expression<?> index,
										Supplier<Expression<T>> value) {
		Map<Expression<?>, BuiltValue> known = values.computeIfAbsent(source, s -> new HashMap<>());

		BuiltValue built = known.get(index);
		if (built == null) {
			built = build(value);
			if (built.getValue() != null) known.put(index, built);
		} else {
			repeat(built);
		}

		if (repeating == 0 && !building.isEmpty()) {
			building.peek().add(built);
		}

		return (Expression<T>) built.getValue();
	}

	/**
	 * Builds a value, recording the lookups made while it is built.
	 *
	 * @param value builds the value
	 * @return the value, with the lookups made while building it
	 */
	private BuiltValue build(Supplier<? extends Expression<?>> value) {
		BuiltValue built = new BuiltValue();
		building.push(built);

		try {
			built.setValue(value.get());
		} finally {
			building.pop();
		}

		return built;
	}

	/**
	 * Makes the lookups recorded while the given value was built again, in the same order.
	 *
	 * @param built the value to repeat the lookups of
	 */
	private void repeat(BuiltValue built) {
		repeating++;

		try {
			built.repeat(this);
		} finally {
			repeating--;
		}
	}

	/**
	 * Returns the value of {@code source} at {@code index} through the cache active on the
	 * current thread, as described for {@link #getValueAt(TraversableExpression, Expression, Supplier)},
	 * or builds it with {@code value} when no cache is active. This is to
	 * {@link #getValueAt(TraversableExpression, Expression, Supplier)} what
	 * {@link #match(Expression)} is to {@link #get(Expression)}.
	 *
	 * @param <T>    the type of the value
	 * @param source the traversable expression whose value is obtained
	 * @param index  the index of the value
	 * @param value  builds the value, when it has not been built yet
	 * @return the value of {@code source} at {@code index}
	 */
	public static <T> Expression<T> valueAt(TraversableExpression<T> source, Expression<?> index,
											Supplier<Expression<T>> value) {
		ExpressionCache cache = getCurrent();
		return cache == null ? value.get() : cache.getValueAt(source, index, value);
	}

	/**
	 * Returns a cached equivalent of the supplied expression, or the expression itself
	 * if no equivalent has been seen before or if the expression is not a cache target.
	 *
	 * @param <T>        the type of the expression
	 * @param expression the expression to look up or insert
	 * @return the canonical cached expression, or {@code expression} if not cached
	 */
	public <T> Expression<T> get(Expression<T> expression) {
		if (!ScopeSettings.isExpressionCacheTarget(expression))
			return expression;

		if (repeating == 0 && !building.isEmpty()) {
			building.peek().add(new ExpressionLookup(expression));
		}

		// Every lookup of a target inserts it or counts another occurrence of it
		frequentExpressions = null;

		Supplier<Expression<T>> lookup = () -> {
			FrequencyCache<Expression<?>, Expression<?>> cache = getCache(expression.treeDepth());

			Expression e = cache.get(expression);
			if (e == null) {
				cache.put(expression, expression);
				e = expression;
			}

			return e;
		};

		if (Expression.timing == null || !Expression.timing.isRecording()) {
			return lookup.get();
		} else {
			String title = "expressionCacheMatch_" + expression.treeDepth() +
					"_" + expression.countNodes() +
					"_" + expression.getClass().getSimpleName();
			return Expression.timing.recordDuration(currentMetadata.get(), title, lookup);
		}
	}

	/**
	 * Returns the {@link FrequencyCache} for expressions at the given tree depth,
	 * creating it on first access. It is private to the {@link #get(Expression) lookup},
	 * the only thing that may change it, so that a kept
	 * {@link #getFrequentExpressions() ranking} is never out of date.
	 *
	 * @param depth the expression tree depth
	 * @return the frequency cache for that depth
	 */
	private FrequencyCache<Expression<?>, Expression<?>> getCache(int depth) {
		return caches.computeIfAbsent(depth,
				k -> new FrequencyCache<>(ScopeSettings.getExpressionCacheSize(), 0.7));
	}

	/**
	 * Returns frequently occurring expressions ranked by total compute savings.
	 *
	 * <p>Expressions that appear more than
	 * {@link ScopeSettings#getExpressionCacheFrequencyThreshold()} times are
	 * collected. They are sorted descending by estimated savings
	 * (frequency &times; {@link Expression#totalComputeCost()}).</p>
	 *
	 * <p>The ranking depends only on which expressions the cache holds and how often each
	 * has been seen, and only a {@link #get(Expression) lookup} changes either. The
	 * {@link CommonSubexpressions common sub-expression replacement} of
	 * {@link Scope#simplify} asks for the ranking for every scope of a kernel and again after
	 * every round of replacements, usually with no lookup in between, and a kernel can have
	 * thousands of scopes and thousands of frequent expressions. The ranking is therefore
	 * kept, and returned again until the next lookup changes the cache, so the list returned
	 * is shared and cannot be modified.</p>
	 *
	 * @return expressions ordered by descending compute savings potential
	 */
	public List<Expression<?>> getFrequentExpressions() {
		if (frequentExpressions == null) {
			frequentExpressions = rankFrequentExpressions();
		}

		return frequentExpressions;
	}

	/**
	 * Ranks the expressions this cache holds that appear more than
	 * {@link ScopeSettings#getExpressionCacheFrequencyThreshold()} times, as described by
	 * {@link #getFrequentExpressions()}. Expressions with equal savings keep the order in
	 * which the per-depth caches iterate them.
	 *
	 * @return an unmodifiable list of the expressions ordered by descending compute savings
	 */
	private List<Expression<?>> rankFrequentExpressions() {
		int threshold = ScopeSettings.getExpressionCacheFrequencyThreshold();

		List<Map.Entry<Expression<?>, Long>> candidates = new ArrayList<>();
		for (FrequencyCache<Expression<?>, Expression<?>> cache : caches.values()) {
			cache.entriesByFrequency(f -> f > threshold)
					.forEach(e -> {
						long savings = (long) e.getValue() * e.getKey().totalComputeCost();
						candidates.add(Map.entry(e.getKey(), savings));
					});
		}

		candidates.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
		return candidates.stream().map(Map.Entry::getKey).collect(Collectors.toUnmodifiableList());
	}

	/**
	 * Returns {@code true} if this cache contains no entries.
	 *
	 * @return {@code true} when all depth sub-caches are empty
	 */
	public boolean isEmpty() {
		if (caches.isEmpty()) return true;
		return caches.values().stream().allMatch(FrequencyCache::isEmpty);
	}


	/**
	 * Activates this cache on the current thread for the duration of the given {@link Runnable}.
	 *
	 * @param r the task to run with this cache active
	 * @return this cache instance
	 */
	public ExpressionCache use(Runnable r) {
		return use(null, r);
	}

	/**
	 * Activates this cache on the current thread with the given operation metadata
	 * for the duration of the given {@link Runnable}.
	 *
	 * @param metadata the operation metadata to associate with the cache scope
	 * @param r        the task to run with this cache active
	 * @return this cache instance
	 */
	public ExpressionCache use(OperationMetadata metadata, Runnable r) {
		use(metadata, () -> {
			r.run();
			return null;
		});

		return this;
	}

	/**
	 * Activates this cache on the current thread for the duration of the given {@link Supplier}
	 * and returns its result.
	 *
	 * @param <T> the return type
	 * @param r   the task to run with this cache active
	 * @return the value returned by {@code r}
	 */
	public <T> T use(Supplier<T> r) {
		return use(null, r);
	}

	/**
	 * Activates this cache on the current thread with the given operation metadata
	 * for the duration of the given {@link Supplier} and returns its result.
	 *
	 * @param <T>      the return type
	 * @param metadata the operation metadata to associate with the cache scope
	 * @param r        the task to run with this cache active
	 * @return the value returned by {@code r}
	 */
	public <T> T use(OperationMetadata metadata, Supplier<T> r) {
		OperationMetadata oldMetadata = currentMetadata.get();
		ExpressionCache old = current.get();
		currentMetadata.set(metadata);
		current.set(this);

		try {
			return r.get();
		} finally {
			currentMetadata.set(oldMetadata);
			current.set(old);
		}
	}

	/**
	 * Runs the given {@link Runnable} with no cache active on the current thread, then
	 * restores whichever cache (if any) was active before.
	 *
	 * <p>This is for work that builds large numbers of throwaway expressions that never
	 * become part of generated code, such as the per-entry substitutions of an
	 * {@link io.almostrealism.kernel.ExpressionMatrix}. Deduplicating those expressions
	 * saves nothing, because each node is fully constructed before it is looked up. It
	 * still costs a lookup and an insertion per node, and once a per-depth cache is full
	 * every insertion evicts an entry. The evicted entries are the sub-expressions of the
	 * kernel being compiled, which {@link #getFrequentExpressions()} reports to the common
	 * sub-expression extraction in {@link Scope#simplify}.</p>
	 *
	 * @param r the task to run without an active cache
	 */
	public static void bypass(Runnable r) {
		bypass(() -> {
			r.run();
			return null;
		});
	}

	/**
	 * Runs the given {@link Supplier} with no cache active on the current thread, then
	 * restores whichever cache (if any) was active before, and returns its result.
	 *
	 * <p>This is the value-returning form of {@link #bypass(Runnable)}, for analysis work
	 * that builds its throwaway expressions one at a time on demand.</p>
	 *
	 * @param <T> the return type
	 * @param r   the task to run without an active cache
	 * @return the value returned by {@code r}
	 */
	public static <T> T bypass(Supplier<T> r) {
		ExpressionCache active = current.get();
		current.set(null);

		try {
			return r.get();
		} finally {
			current.set(active);
		}
	}

	/**
	 * Looks up the given expression in the current thread's active cache and returns
	 * a canonical equivalent if one exists, or the expression itself otherwise.
	 *
	 * @param <T>        the type of the expression
	 * @param expression the expression to deduplicate
	 * @return the canonical cached expression, or {@code expression} if no cache is active
	 */
	public static <T> Expression<T> match(Expression<T> expression) {
		ExpressionCache cache = getCurrent();
		if (cache == null) return expression;

		return cache.get(expression);
	}

	/**
	 * Returns the {@link ExpressionCache} active on the current thread, or {@code null}
	 * if no cache has been activated.
	 *
	 * @return the current thread-local cache, or {@code null}
	 */
	public static ExpressionCache getCurrent() {
		return current.get();
	}

	/**
	 * Returns the {@link #getFrequentExpressions() frequent expressions} of the cache active on
	 * the current thread, or an empty list when no cache is active or the active cache holds
	 * nothing. These are the candidates offered to the
	 * {@link CommonSubexpressions common sub-expression replacement} of a {@link Scope} that is
	 * {@link Scope#simplify simplified} while the cache is active, and, as for
	 * {@link #getFrequentExpressions()}, the same list is returned again until a lookup changes
	 * the cache.
	 *
	 * @return the ranking of the active cache, which cannot be modified
	 */
	public static List<Expression<?>> getCurrentFrequentExpressions() {
		ExpressionCache cache = getCurrent();
		if (cache == null || cache.isEmpty()) return Collections.emptyList();
		return cache.getFrequentExpressions();
	}

	/**
	 * A {@link #get(Expression) lookup}, or a sequence of them, that an {@link ExpressionCache}
	 * made and can make again.
	 */
	private interface Lookup {
		/**
		 * Makes the lookup again.
		 *
		 * @param cache the cache to look up in
		 */
		void repeat(ExpressionCache cache);
	}

	/** A single {@link #get(Expression) lookup} of an expression. */
	private static final class ExpressionLookup implements Lookup {
		/** The expression that was looked up. */
		private final Expression<?> expression;

		/**
		 * Records a lookup of the given expression.
		 *
		 * @param expression the expression that was looked up
		 */
		ExpressionLookup(Expression<?> expression) {
			this.expression = expression;
		}

		@Override
		public void repeat(ExpressionCache cache) {
			cache.get(expression);
		}
	}

	/**
	 * A value built while an {@link ExpressionCache} was active, together with the lookups the
	 * cache made while building it, in the order they were made. A value that was built, or
	 * returned again, while this one was built is one of those lookups, standing for all of
	 * its own.
	 */
	private static final class BuiltValue implements Lookup {
		/** The lookups made while the value was built. */
		private final List<Lookup> lookups;

		/** The value, or {@code null} if building it produced none. */
		private Expression<?> value;

		/** Creates a value that is about to be built. */
		BuiltValue() {
			this.lookups = new ArrayList<>();
		}

		/**
		 * Returns the value that was built.
		 *
		 * @return the value, or {@code null} if building it produced none
		 */
		Expression<?> getValue() { return value; }

		/**
		 * Sets the value that was built.
		 *
		 * @param value the value, or {@code null} if building it produced none
		 */
		void setValue(Expression<?> value) { this.value = value; }

		/**
		 * Records a lookup made while the value is built.
		 *
		 * @param lookup the lookup
		 */
		void add(Lookup lookup) {
			lookups.add(lookup);
		}

		@Override
		public void repeat(ExpressionCache cache) {
			for (Lookup lookup : lookups) {
				lookup.repeat(cache);
			}
		}
	}
}
