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

import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A producer that is a {@link Process} and counts how often it is optimized, for verifying that
 * whoever compiles a producer optimizes it first.
 */
public class OptimizationCountingProducer implements Producer<PackedCollection>,
		Process<Process<?, ?>, Evaluable<? extends PackedCollection>> {
	/** The producer that supplies the value. */
	private final Producer<PackedCollection> value;

	/** Counts the optimizations. */
	private final AtomicInteger optimized;

	/**
	 * Creates a producer of the given value.
	 *
	 * @param value     the producer that supplies the value
	 * @param optimized counts the optimizations
	 */
	public OptimizationCountingProducer(Producer<PackedCollection> value, AtomicInteger optimized) {
		this.value = value;
		this.optimized = optimized;
	}

	@Override
	public Collection<Process<?, ?>> getChildren() { return List.of(); }

	@Override
	public Process<Process<?, ?>, Evaluable<? extends PackedCollection>> optimize(ProcessContext ctx) {
		optimized.incrementAndGet();
		return this;
	}

	@Override
	public Evaluable<PackedCollection> get() { return (Evaluable<PackedCollection>) value.get(); }
}
