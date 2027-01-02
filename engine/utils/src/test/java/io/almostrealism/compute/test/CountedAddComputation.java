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

package io.almostrealism.compute.test;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.ComputationBase;
import io.almostrealism.code.ScopeLifecycle;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.compute.test.TraversalCounts.Visit;
import io.almostrealism.expression.Expression;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.Scope;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionAddComputation;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * An addition that reports every call the framework makes into it to a {@link TraversalCounts}.
 *
 * <p>It computes exactly what {@link CollectionAddComputation} does. The one difference is that
 * it may be created as a kernel boundary, which makes it an isolation target of the optimizer,
 * the way an expensive reduction is.</p>
 */
public class CountedAddComputation extends CollectionAddComputation {
	/** Receives every call; {@code null} while the superclass is under construction. */
	private final TraversalCounts counts;

	/** True if the optimizer should compile this addition as a kernel of its own. */
	private final boolean boundary;

	/**
	 * Creates a counted addition.
	 *
	 * @param counts    receives the calls made into this node
	 * @param boundary  true if the node should be isolated by the optimizer
	 * @param shape     the shape of the result
	 * @param arguments the operands
	 */
	@SafeVarargs
	public CountedAddComputation(TraversalCounts counts, boolean boundary, TraversalPolicy shape,
								 Producer<PackedCollection>... arguments) {
		super(shape, arguments);
		this.counts = counts;
		this.boundary = boundary;
	}

	@Override
	public String signature() {
		return counts.record(Visit.SIGNATURE, super::signature);
	}

	@Override
	public boolean isConstant() {
		return counts.record(Visit.CONSTANT, super::isConstant);
	}

	@Override
	public boolean isZero() {
		return counts.record(Visit.ZERO, super::isZero);
	}

	@Override
	public Stream<? extends Producer<?>> matchableInputs() {
		return counts.record(Visit.MATCH, super::matchableInputs);
	}

	@Override
	public Collection<Process<?, ?>> getChildren() {
		return counts == null ? super.getChildren() : counts.record(Visit.CHILDREN, super::getChildren);
	}

	@Override
	public boolean isIsolationTarget(ProcessContext context) {
		return boundary || super.isIsolationTarget(context);
	}

	@Override
	public ComputationBase<PackedCollection, PackedCollection, Evaluable<? extends PackedCollection>> optimize(
			ProcessContext ctx) {
		return counts.record(Visit.OPTIMIZE, () -> super.optimize(ctx));
	}

	@Override
	public Process<Process<?, ?>, Evaluable<? extends PackedCollection>> isolate() {
		return counts.record(Visit.ISOLATE, super::isolate);
	}

	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		counts.record(Visit.PREPARE, () -> {
			super.prepareScope(manager, context);
			return null;
		});
	}

	@Override
	public Scope<PackedCollection> getScope(KernelStructureContext context) {
		return counts.record(Visit.SCOPE, () -> super.getScope(context));
	}

	@Override
	public Expression getValueAt(Expression index) {
		return counts.record(Visit.VALUE, () -> super.getValueAt(index));
	}

	@Override
	public void resetArguments(Set<ScopeLifecycle> visited) {
		counts.record(Visit.RESET, () -> {
			super.resetArguments(visited);
			return null;
		});
	}

	@Override
	public void destroy() {
		counts.record(Visit.DESTROY, () -> {
			super.destroy();
			return null;
		});
	}

	@Override
	public CollectionProducerParallelProcess generate(List<Process<?, ?>> children) {
		return copyConfigurationTo(new CountedAddComputation(counts, boundary, getShape(),
				children.stream().skip(1).toArray(Producer[]::new)));
	}
}
