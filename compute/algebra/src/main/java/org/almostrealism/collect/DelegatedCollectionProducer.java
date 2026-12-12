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

package org.almostrealism.collect;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.ScopeLifecycle;
import io.almostrealism.collect.CollectionProducerBase;
import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Computable;
import org.almostrealism.hardware.computations.DelegatedProducer;

import java.util.Set;
import java.util.stream.Stream;

/**
 * A wrapper that delegates collection producer operations to an underlying {@link CollectionProducer}.
 *
 * <p>
 * {@link DelegatedCollectionProducer} provides a lightweight delegation pattern for collection producers,
 * forwarding method calls to a wrapped producer while allowing subclasses to override specific behaviors.
 * This is useful for:
 * <ul>
 *   <li>Adding additional metadata or tracking to existing producers</li>
 *   <li>Modifying specific behaviors while preserving most functionality</li>
 *   <li>Creating proxy or adapter patterns for collection operations</li>
 * </ul>
 *
 * <h2>Direct vs Indirect Delegation</h2>
 * <p>
 * The {@code directDelegate} parameter controls how method calls are forwarded:
 * <ul>
 *   <li><b>Direct (true):</b> Methods are delegated directly to the wrapped producer</li>
 *   <li><b>Indirect (false):</b> Additional processing or filtering may occur before delegation</li>
 * </ul>
 *
 * <h2>Fixed Count Behavior</h2>
 * <p>
 * The {@code fixedCount} parameter affects how {@link #isFixedCount()} behaves:
 * <ul>
 *   <li><b>true:</b> Delegates to the wrapped producer's {@link #isFixedCount()}</li>
 *   <li><b>false:</b> Always returns false, indicating variable count</li>
 * </ul>
 * </p>
 *
 * <h2>Ordered Values</h2>
 * <p>
 * A kernel that reads this producer receives the value its {@link #get() evaluable} delivers and
 * reads it through {@link #getOrdering() an ordering}, which must be
 * {@link TraversalOrdering#bind(ArgumentProvider) bound} to that kernel's arguments when it reads
 * a collection in order to map an index. A direct delegate of a
 * {@link Computable#isProvider() provider} has no kernel of its own: it delivers the provided
 * value, which the consuming kernel reads exactly as it reads the provider, so the wrapped producer
 * is prepared with that kernel and its ordering is the one returned. Any other delegate delivers
 * a value computed elsewhere, read through the ordering of this producer's {@link #getShape() shape},
 * which this producer binds itself; the wrapped computation is compiled as a kernel of its own and is
 * not prepared with the consumer.
 * </p>
 *
 * @author  Michael Murray
 * @see CollectionProducer
 * @see org.almostrealism.hardware.computations.DelegatedProducer
 */
public class DelegatedCollectionProducer
						extends DelegatedProducer<PackedCollection>
						implements CollectionProducerBase<PackedCollection, CollectionProducer>, ScopeLifecycle {
	/** When true, the traversal count reported by this producer is fixed and does not change. */
	private final boolean fixedCount;

	/**
	 * The ordering of the {@link #getShape() shape}, bound to the arguments of the kernel being
	 * compiled, or {@code null} if it has not been bound since the arguments were last reset or this
	 * producer {@link #deliversProvidedValue() delivers a provided value}.
	 */
	private TraversalOrdering boundOrder;

	/**
	 * Creates a delegated collection producer with direct delegation and fixed count.
	 *
	 * @param op  the collection producer to wrap
	 */
	public DelegatedCollectionProducer(CollectionProducer op) {
		this(op, true);
	}

	/**
	 * Creates a delegated collection producer with the specified delegation mode and fixed count.
	 *
	 * @param op  the collection producer to wrap
	 * @param directDelegate  true for direct delegation, false for indirect
	 */
	public DelegatedCollectionProducer(CollectionProducer op, boolean directDelegate) {
		this(op, directDelegate, true);
	}

	/**
	 * Creates a delegated collection producer with full configuration.
	 *
	 * @param op  the collection producer to wrap
	 * @param directDelegate  true for direct delegation, false for indirect
	 * @param fixedCount  true to delegate isFixedCount(), false to always return false
	 */
	public DelegatedCollectionProducer(CollectionProducer op, boolean directDelegate, boolean fixedCount) {
		super(op, directDelegate);
		this.fixedCount = fixedCount;
	}

	/**
	 * Returns the shape of the wrapped collection producer.
	 *
	 * @return the traversal policy from the wrapped producer
	 */
	@Override
	public TraversalPolicy getShape() {
		return ((CollectionProducer) op).getShape();
	}

	/**
	 * Returns whether this producer delivers the value of a {@link Computable#isProvider() provider}
	 * unchanged, so that a kernel reading it reads the provided value as it would read the provider.
	 *
	 * @return true for a direct delegate of a provider
	 */
	protected boolean deliversProvidedValue() {
		return direct && Computable.provider(op);
	}

	/**
	 * Returns the ordering through which a kernel reads the value this producer delivers: the
	 * {@link Shape#getOrdering() ordering} of the wrapped producer if this producer
	 * {@link #deliversProvidedValue() delivers a provided value}, otherwise the ordering of the
	 * {@link #getShape() shape}, as bound by
	 * {@link #prepareScope(ArgumentProvider, KernelStructureContext)}.
	 *
	 * @return the ordering applied to reads of the delivered value, or {@code null} if it has none
	 */
	@Override
	public TraversalOrdering getOrdering() {
		if (deliversProvidedValue() && op instanceof Shape) {
			return ((Shape<?>) op).getOrdering();
		}

		return boundOrder == null ? getShape().getOrder() : boundOrder;
	}

	/**
	 * Prepares the wrapped producer with the given manager if this producer
	 * {@link #deliversProvidedValue() delivers a provided value}, and otherwise binds the ordering of
	 * the {@link #getShape() shape} to the arguments the manager supplies.
	 *
	 * @param manager the provider of the kernel's arguments
	 * @param context the kernel structure context for the compilation
	 */
	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		if (deliversProvidedValue()) {
			ScopeLifecycle.prepareScope(Stream.of(op), manager, context);
			return;
		}

		TraversalOrdering order = getShape().getOrder();
		boundOrder = order == null ? null : order.bind(manager);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Binding the ordering of the shape obtains the
	 * {@link TraversalOrdering#getArgumentCount() arguments that ordering reads}. A wrapped producer
	 * prepared along with this one is counted at its own position of the process tree when it is a
	 * {@link Process}, which is a {@link #getChildren() child} of this producer, and is reported here
	 * otherwise.</p>
	 */
	@Override
	public int getScopeArgumentCount(int cap) {
		if (deliversProvidedValue()) {
			return op instanceof Process ? 0 : ScopeLifecycle.getPreparedArgumentBound(Stream.of(op), cap);
		}

		TraversalOrdering order = getShape().getOrder();
		return order == null ? 0 : order.getArgumentCount();
	}

	@Override
	public void resetArguments() {
		ScopeLifecycle.resetArguments(this);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Discards the ordering bound by {@link #prepareScope(ArgumentProvider, KernelStructureContext)}
	 * and resets the wrapped producer if it was prepared along with this one.</p>
	 */
	@Override
	public void resetArguments(Set<ScopeLifecycle> visited) {
		boundOrder = null;
		if (deliversProvidedValue()) ScopeLifecycle.resetArguments(Stream.of(op), visited);
	}

	/**
	 * Traverse operation is not supported on delegated producers.
	 *
	 * @throws UnsupportedOperationException always thrown
	 */
	@Override
	public CollectionProducer traverse(int axis) { throw new UnsupportedOperationException(); }

	/**
	 * Reshape operation is not supported on delegated producers.
	 *
	 * @throws UnsupportedOperationException always thrown
	 */
	@Override
	public CollectionProducer reshape(TraversalPolicy shape) {
		throw new UnsupportedOperationException();
	}

	@Override
	public long getCountLong() {
		// TODO  This may not be necessary
		return CollectionProducerBase.super.getCountLong();
	}

	/**
	 * Returns whether this producer has a fixed element count.
	 *
	 * <p>
	 * Behavior depends on the {@code fixedCount} parameter:
	 * <ul>
	 *   <li>If true: delegates to the wrapped producer's isFixedCount()</li>
	 *   <li>If false: always returns false</li>
	 * </ul>
	 * </p>
	 *
	 * @return true if the count is fixed, false otherwise
	 */
	@Override
	public boolean isFixedCount() {
		return fixedCount && super.isFixedCount();
	}

	/**
	 * Returns the total size of the output collection.
	 *
	 * @return the total size from the wrapped producer's shape
	 */
	@Override
	public long getOutputSize() {
		return ((CollectionProducer) op).getShape().getTotalSize();
	}

	/**
	 * Returns a signature string for this delegated producer including shape information.
	 *
	 * @return signature string with shape details, or null if no signature available
	 */
	@Override
	public String signature() {
		String signature = super.signature();
		if (signature == null) return null;

		return signature + "|" + getShape().toStringDetail();
	}
}