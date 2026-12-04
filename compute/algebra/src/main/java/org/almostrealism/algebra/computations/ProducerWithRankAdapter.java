/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.algebra.computations;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.ScopeLifecycle;
import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.relation.ProducerWithRank;
import org.almostrealism.collect.PackedCollection;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * An adapter that associates a {@link Producer} with a rank value for sorting and selection operations.
 *
 * <p>
 * {@link ProducerWithRankAdapter} wraps a producer and pairs it with a scalar rank value, enabling:
 * <ul>
 *   <li>Ranking multiple producers by confidence/priority</li>
 *   <li>Selecting the highest-ranked option</li>
 *   <li>Sorting operations based on rank</li>
 * </ul>
 *
 * <p>
 * The rank is typically a scalar value representing:
 * <ul>
 *   <li>Confidence score (0.0 to 1.0)</li>
 *   <li>Distance metric (lower = better)</li>
 *   <li>Priority value</li>
 * </ul>
 *
 * <h2>Example</h2>
 * <pre>{@code
 * // Create producer with confidence rank
 * Producer<PackedCollection> prediction = ...;
 * Producer<PackedCollection> confidence = c(0.95);
 *
 * ProducerWithRankAdapter<Vector> rankedPrediction =
 *     new ProducerWithRankAdapter<>(prediction, confidence);
 *
 * // Access the producer and its rank
 * Producer<PackedCollection> p = rankedPrediction.getProducer();
 * Producer<PackedCollection> rank = rankedPrediction.getRank();
 * }</pre>
 *
 * <h2>Process Tree Participation</h2>
 * <p>The adapter is a well-behaved {@link Process} that a parent can read back as a
 * {@link Producer} at every stage of optimization. A parent never embeds it inline (it is not
 * a traversable expression), so it is a leaf of the parent's tree: the argument whose value it
 * supplies. It therefore has no children, {@link #generate(List)} and {@link #isolate()}
 * return the adapter itself, and {@link #optimize(ProcessContext)} optimizes the wrapped
 * producer, which is evaluated in a kernel of its own, and rebuilds the adapter around it with
 * the same rank. The rank is not part of the adapter's value.</p>
 *
 * <p>A subclass built with the self-referencing constructor that overrides
 * {@link #getProducer()} (such as a lighting engine) has no wrapped producer of its own, so
 * {@link #optimize(ProcessContext)} returns it unchanged and it keeps its type.</p>
 *
 * @param <T>  the type produced by the wrapped producer
 * @author  Michael Murray
 * @see HighestRank
 * @see ProducerWithRank
 */
public class ProducerWithRankAdapter<T> implements ProducerWithRank<T, PackedCollection>,
		Process<Process<?, ?>, Evaluable<? extends T>>, ScopeLifecycle, Shape<T> {
	/** The wrapped producer that generates the main value, or {@code this} for self-referencing subclasses. */
	private final Producer<T> p;

	/** The producer for the rank value used to compare and select among multiple candidates. */
	private final Producer<PackedCollection> rank;

	/**
	 * Protected constructor for subclasses that implement their own producer logic.
	 * When using this constructor, the subclass must override {@link #getProducer()} or
	 * {@link #get()}.
	 *
	 * @param rank  the rank producer
	 */
	protected ProducerWithRankAdapter(Producer rank) {
		this.p = this;
		this.rank = rank;
	}

	/**
	 * Creates a new producer-with-rank adapter.
	 *
	 * @param p  the producer to wrap
	 * @param rank  the rank producer
	 */
	public ProducerWithRankAdapter(Producer<T> p, Producer rank) {
		this.p = p;
		this.rank = rank;
	}

	/**
	 * Returns the wrapped producer.
	 *
	 * @return the producer
	 */
	@Override
	public Producer<T> getProducer() { return p; }

	/**
	 * Returns the rank producer.
	 *
	 * @return the rank value producer
	 */
	@Override
	public Producer<PackedCollection> getRank() { return rank; }

	/**
	 * Returns no children. The adapter is never embedded inline in a parent (it is not a
	 * traversable expression), so in a parent's process tree it is a leaf: the kernel argument
	 * whose value it supplies. The wrapped producer is evaluated in a kernel of its own and is
	 * not a position of the parent's tree. Presenting it as a child would expose its whole
	 * graph, position by position, to every walk of the parent's tree (argument positions,
	 * signatures), which for a heavily shared graph is exponential in its depth.
	 *
	 * @return an empty collection
	 */
	@Override
	public Collection<Process<?, ?>> getChildren() {
		return Collections.emptyList();
	}

	/**
	 * Returns this adapter, which has no children to replace.
	 *
	 * @param children the replacement children, which must be empty
	 * @return this adapter
	 * @throws IllegalArgumentException if any children are given
	 */
	@Override
	public ProducerWithRankAdapter<T> generate(List<Process<?, ?>> children) {
		if (!children.isEmpty()) {
			throw new IllegalArgumentException("A ranked producer has no children to replace");
		}

		return this;
	}

	/**
	 * Optimizes the wrapped producer, when it is a {@link Process}, and rebuilds this adapter
	 * around the result with the same rank, so the adapter never hides its producer from the
	 * optimization cascade even though the producer is not one of its children.
	 *
	 * <p>Only the producer this adapter was constructed around is rebuilt. A subclass built
	 * with the self-referencing constructor supplies its producer itself (for example by
	 * overriding {@link #getProducer()}), so it has no wrapped producer to replace, and
	 * rebuilding it as a plain adapter would discard the subclass; such an instance is
	 * returned unchanged.</p>
	 *
	 * @param context the process context
	 * @return an adapter around the optimized producer, or this adapter if nothing changed
	 */
	@Override
	public Process<Process<?, ?>, Evaluable<? extends T>> optimize(ProcessContext context) {
		if (p == this || !(p instanceof Process<?, ?> process)) return this;

		Process<?, ?> optimized = process.optimize(context);
		if (optimized == p || !(optimized instanceof Producer)) return this;

		return new ProducerWithRankAdapter<>((Producer<T>) optimized, getRank());
	}

	/**
	 * Returns this adapter: it is already separate from any parent. An adapter is not a
	 * traversable expression, so a parent never embeds it inline; it is always read as an
	 * argument whose value is evaluated on its own. The kernel boundaries inside the wrapped
	 * producer are decided when {@link #optimize(ProcessContext)} optimizes that producer.
	 * Returning this adapter (rather than the default wrapper of {@link Process#isolate()},
	 * which is not a {@link Producer}) keeps the result readable as a producer by its parent.
	 *
	 * @return this adapter
	 */
	@Override
	public Process<Process<?, ?>, Evaluable<? extends T>> isolate() {
		return this;
	}


	/**
	 * Prepares scope for both the producer and rank.
	 *
	 * @param manager  the scope input manager
	 * @param context  the kernel structure context
	 */
	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		ScopeLifecycle.prepareScope(Stream.of(getProducer()), manager, context);
		ScopeLifecycle.prepareScope(Stream.of(getRank()), manager, context);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Preparing this adapter prepares the producer and the rank, neither of which is a
	 * position of the process tree this adapter is a leaf of, so every argument preparing them
	 * obtains, as {@link ScopeLifecycle#getPreparedArgumentBound(Stream, int)} counts it, is
	 * reported here.</p>
	 */
	@Override
	public int getScopeArgumentCount(int cap) {
		return ScopeLifecycle.getPreparedArgumentBound(Stream.of(getProducer(), getRank()), cap);
	}

	/**
	 * Resets arguments for both the producer and rank.
	 */
	@Override
	public void resetArguments() {
		ScopeLifecycle.resetArguments(this);
	}

	@Override
	public void resetArguments(Set<ScopeLifecycle> visited) {
		ScopeLifecycle.resetArguments(Stream.of(getProducer()), visited);
		ScopeLifecycle.resetArguments(Stream.of(getRank()), visited);
	}

	/**
	 * Returns the evaluable of the producer reported by {@link #getProducer()}. Delegating
	 * through {@link #getProducer()} rather than the wrapped field lets a subclass built with
	 * the self-referencing constructor supply its producer by overriding that method alone;
	 * reading the field, which refers to this adapter, would recurse without end.
	 *
	 * @return the evaluable, or {@code null} if there is no producer
	 * @throws UnsupportedOperationException if using the protected constructor and neither
	 *         get() nor getProducer() is overridden
	 */
	@Override
	public Evaluable<T> get() {
		Producer<T> producer = getProducer();
		if (producer == this) {
			throw new UnsupportedOperationException();
		}

		return producer == null ? null : producer.get();
	}

	/**
	 * Returns the shape of the wrapped producer.
	 *
	 * @return the traversal policy
	 * @throws UnsupportedOperationException if the wrapped producer doesn't implement Shape
	 */
	@Override
	public TraversalPolicy getShape() {
		if (getProducer() instanceof Shape) {
			return ((Shape<?>) getProducer()).getShape();
		}
		throw new UnsupportedOperationException("Wrapped producer does not implement Shape");
	}

	/**
	 * Reshapes the wrapped producer.
	 *
	 * @param shape  the new shape
	 * @return the reshaped producer
	 * @throws UnsupportedOperationException if the wrapped producer doesn't implement Shape
	 */
	@Override
	public T reshape(TraversalPolicy shape) {
		if (getProducer() instanceof Shape) {
			return (T) ((Shape<?>) getProducer()).reshape(shape);
		}
		throw new UnsupportedOperationException("Wrapped producer does not implement Shape");
	}

	/**
	 * Traverses the wrapped producer along the specified axis.
	 *
	 * @param axis  the axis to traverse
	 * @return the traversed producer
	 * @throws UnsupportedOperationException if the wrapped producer doesn't implement Shape
	 */
	@Override
	public T traverse(int axis) {
		if (getProducer() instanceof Shape) {
			return (T) ((Shape<?>) getProducer()).traverse(axis);
		}
		throw new UnsupportedOperationException("Wrapped producer does not implement Shape");
	}
}
