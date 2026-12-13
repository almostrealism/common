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
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Computable;
import io.almostrealism.relation.Evaluable;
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
	 * Returns whether the value this producer delivers is the value of a provider. Whether the
	 * delegation is direct or not decides only whether the {@link Evaluable} of the wrapped
	 * producer is returned itself or behind a forwarding evaluable; either way, when that producer
	 * is a {@link Computable#provider(Object) provider} the value is the provided collection, read
	 * as the provided collection is read, rather than a result computed into memory of its own.
	 *
	 * @return true if this producer delivers the value of a provider
	 */
	protected boolean deliversProvidedValue() {
		return Computable.provider(op);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A kernel reads the value of a provider through the provider's ordering whether the
	 * delegation is direct or not, so the provider's signature, which encodes that ordering, is
	 * part of the signature of either kind of delegate.</p>
	 */
	@Override
	protected boolean dependsOnProvidedLayout() {
		return deliversProvidedValue();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A producer that {@link #deliversProvidedValue() delivers the value of a provider} is read
	 * through the ordering of that provider, which for a collection is the ordering through which
	 * it reads its memory and need not be carried by its shape (a view of an ordered collection has
	 * a regular shape). Any other value is a result stored through its shape.</p>
	 */
	@Override
	public TraversalOrdering getOrdering() {
		return deliversProvidedValue() ? ((CollectionProducer) op).getOrdering() : getShape().getOrder();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A producer that {@link #deliversProvidedValue() delivers the value of a provider} stores
	 * its elements where that provider stores them, so the order is read as the provider reads it.
	 * Any other value is a result stored in order.</p>
	 */
	@Override
	public TraversalOrdering getOrdering(TraversalOrdering order) {
		return deliversProvidedValue() ? ((CollectionProducer) op).getOrdering(order) : order;
	}

	/**
	 * Prepares the wrapped producer when this producer {@link #deliversProvidedValue() delivers
	 * its value}, so that the ordering through which the value is read is bound to the arguments
	 * of the kernel that reads it.
	 *
	 * @param manager the provider of the kernel's arguments
	 * @param context the kernel structure context for the compilation
	 */
	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		if (deliversProvidedValue()) {
			ScopeLifecycle.prepareScope(Stream.of(op), manager, context);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Preparing the wrapped producer obtains the arguments its ordering reads. A wrapped
	 * {@link Process} is a {@link #getChildren() child} of this producer, so those arguments are
	 * counted at its own position of the process tree.</p>
	 */
	@Override
	public int getScopeArgumentCount(int cap) {
		if (!deliversProvidedValue() || op instanceof Process) return 0;
		return ScopeLifecycle.getPreparedArgumentBound(Stream.of(op), cap);
	}

	@Override
	public void resetArguments() {
		ScopeLifecycle.resetArguments(this);
	}

	@Override
	public void resetArguments(Set<ScopeLifecycle> visited) {
		if (deliversProvidedValue()) {
			ScopeLifecycle.resetArguments(Stream.of(op), visited);
		}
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