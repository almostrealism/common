/*
 * Copyright 2024 Michael Murray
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

package org.almostrealism.color.computations;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.Computation;
import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessCollection;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.profile.OperationInfo;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Generated;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.Scope;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerComputation;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * A {@link CollectionProducerComputation} that pairs a generator object with a lazily-evaluated
 * color {@link Producer}, implementing the {@link Generated} pattern.
 *
 * <p>Shading classes such as {@link org.almostrealism.color.PointLight} and
 * {@link org.almostrealism.color.HighlightShader} wrap their computed color producers in a
 * {@code GeneratedColorProducer} so that the originating object (the generator) can be retrieved
 * later for reflective inspection or caching.</p>
 *
 * <p>Use the static factory {@link #fromProducer(Object, Producer)} to construct instances.</p>
 *
 * @param <T> the type of the generator object (e.g., a shader or light source)
 * @see Generated
 * @author Michael Murray
 */
public class GeneratedColorProducer<T> implements Generated<T, Producer<PackedCollection>>, CollectionProducerComputation {
	/** The underlying producer that evaluates the color output. */
	private Producer<PackedCollection> p;

	/** The object that created or owns this color producer (e.g., a shader or light). */
	private T generator;

	/**
	 * Constructs a {@link GeneratedColorProducer} with a generator but no producer yet.
	 *
	 * @param generator the object that will generate the color producer
	 */
	protected GeneratedColorProducer(T generator) {
		this.generator = generator;
	}

	/**
	 * Constructs a {@link GeneratedColorProducer} with both a generator and a producer.
	 *
	 * @param generator the object that created this producer
	 * @param p         the color producer to wrap
	 */
	protected GeneratedColorProducer(T generator, Producer<PackedCollection> p) {
		this.generator = generator;
		this.p = p;
	}

	@Override
	public OperationMetadata getMetadata() {
		if (p instanceof OperationInfo) {
			return ((OperationInfo) p).getMetadata();
		}

		return null;
	}

	/** Returns the generator object that created this color producer. */
	@Override
	public T getGenerator() { return generator; }

	/**
	 * Returns the underlying color {@link Producer} wrapped by this instance.
	 *
	 * @return the wrapped producer
	 */
	public Producer<PackedCollection> getProducer() {
		return p;
	}

	/**
	 * Returns the generated color {@link Producer}, which is the same as {@link #getProducer()}.
	 *
	 * @return the wrapped producer
	 */
	@Override
	public Producer<PackedCollection> getGenerated() { return p; }

	@Override
	public TraversalPolicy getShape() {
		return ((Shape) getGenerated()).getShape();
	}

	@Override
	public Collection<Process<?, ?>> getChildren() {
		return p instanceof Process ? ((Process) p).getChildren() : Collections.emptyList();
	}

	/**
	 * Reports the destinations of the wrapped producer, since {@link #getChildren()} presents
	 * its children in place of the producer itself. A wrapped producer that is not a
	 * {@link Process} exposes nothing, so its destinations are incomplete.
	 *
	 * @return the destinations of the wrapped producer
	 */
	@Override
	public ProcessCollection getDestinations() {
		return p instanceof Process ? ((Process<?, ?>) p).getDestinations() : ProcessCollection.empty(false);
	}

	/**
	 * Returns the inputs of the wrapped producer when it is a collection computation,
	 * matching {@link #getChildren()}, which presents the wrapped producer's children.
	 *
	 * @return the inputs of the wrapped computation, or an empty list
	 */
	@Override
	public List<Producer<PackedCollection>> getInputs() {
		return p instanceof CollectionProducerComputation ?
				((CollectionProducerComputation) p).getInputs() : Collections.emptyList();
	}

	/**
	 * Presents the wrapped producer as the one value this instance reads, since its value is the
	 * wrapped producer's value. The {@link #getInputs() inputs} are those of the wrapped producer
	 * only when it is a collection computation, so they would hide what any other wrapped
	 * producer reads from {@link Producer#mayRead(Producer)}.
	 *
	 * @return the wrapped producer, or nothing when no producer has been set
	 */
	@Override
	public Stream<? extends Supplier<?>> valueInputs() {
		return p == null ? Stream.empty() : Stream.of(p);
	}

	/**
	 * Regenerates the wrapped producer with the given children and wraps the result with the
	 * same generator. The children replace those of the wrapped producer, which are the
	 * children {@link #getChildren()} presents. When the wrapped producer is not a
	 * {@link Process} there are no children, and this instance is returned unchanged.
	 *
	 * @param children the replacement children of the wrapped producer
	 * @return a color producer with the same generator around the regenerated producer
	 * @throws IllegalStateException if regenerating the wrapped producer does not produce a
	 *                               {@link Producer}
	 */
	@Override
	public CollectionProducerParallelProcess generate(List<Process<?, ?>> children) {
		if (!(p instanceof Process)) return this;

		return around(((Process) p).generate(children));
	}

	/**
	 * Returns this instance: it is already separate from any parent. A generated color
	 * producer is not a traversable expression, so a parent never embeds it inline; it is
	 * always read as an argument whose value is evaluated on its own, and the kernel
	 * boundaries inside the wrapped producer are decided when the optimizer reaches its
	 * children through {@link #getChildren()} and {@link #generate(List)}. Returning this
	 * instance (rather than the default wrapper of {@link Process#isolate()}, which is not a
	 * {@link Producer}) keeps the result readable as a producer by its parent and preserves
	 * the generator.
	 *
	 * @return this instance
	 */
	@Override
	public Process<Process<?, ?>, Evaluable<? extends PackedCollection>> isolate() {
		return this;
	}

	/**
	 * Optimizes the wrapped producer and wraps the result with the same generator. The inherited
	 * optimizer reaches the wrapped producer's kernel boundaries through {@link #getChildren()}
	 * and {@link #generate(List)}, but it returns immediately when there are no children; a wrapped
	 * producer that is a leaf {@link Process} with its own {@link Process#optimize(ProcessContext)}
	 * (such as a {@link io.almostrealism.relation.ProducerWithRank ranked} producer) would then
	 * never be optimized. Optimizing the wrapped producer directly covers both cases: a computation
	 * with children optimizes them as before, and a leaf process runs its own optimization.
	 *
	 * @param context the process context
	 * @return a color producer around the optimized producer, or this instance if nothing changed
	 * @throws IllegalStateException if optimizing the wrapped producer does not produce a
	 *                               {@link Producer}
	 */
	@Override
	public ParallelProcess<Process<?, ?>, Evaluable<? extends PackedCollection>> optimize(ProcessContext context) {
		if (!(p instanceof Process<?, ?> process)) return this;

		Process<?, ?> optimized = process.optimize(context);
		return optimized == p ? this : around(optimized);
	}

	/**
	 * Wraps a replacement for the wrapped producer, produced by regenerating or optimizing it,
	 * with the same generator. A replacement that is not a {@link Producer} cannot be read as a
	 * color, so it is reported rather than silently discarded.
	 *
	 * @param replacement the regenerated or optimized form of the wrapped producer
	 * @return a color producer with the same generator around the replacement
	 * @throws IllegalStateException if the replacement is not a {@link Producer}
	 */
	private GeneratedColorProducer<T> around(Process<?, ?> replacement) {
		if (!(replacement instanceof Producer<?> producer)) {
			throw new IllegalStateException("Replacing " + p + " did not produce a producer");
		}

		return fromProducer(generator, (Producer<PackedCollection>) producer);
	}

	@Override
	public long getCountLong() { return getShape().getCountLong(); }

	@Override
	public CollectionProducer reshape(TraversalPolicy shape) {
		return (CollectionProducer) ((Shape) getGenerated()).reshape(shape);
	}


	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		if (p instanceof Computation) {
			((Computation) p).prepareScope(manager, context);
		}
	}

	@Override
	public Scope<PackedCollection> getScope(KernelStructureContext context) { return ((Computation) p).getScope(context); }

	@Override
	public Evaluable<PackedCollection> get() { return p.get(); }

	/**
	 * Creates a {@link GeneratedColorProducer} that pairs the given generator with the given producer.
	 *
	 * @param <T>       the generator type
	 * @param generator the object that created or owns the producer
	 * @param p         the color producer to wrap
	 * @return a new {@link GeneratedColorProducer}
	 */
	public static <T> GeneratedColorProducer<T> fromProducer(T generator, Producer<? extends PackedCollection> p) {
		return new GeneratedColorProducer(generator, p);
	}
}
