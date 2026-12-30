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

package org.almostrealism.hardware;

import io.almostrealism.relation.CompositeEvaluable;
import io.almostrealism.relation.Evaluable;

import java.util.List;
import java.util.OptionalLong;
import java.util.function.IntFunction;

/**
 * A {@link CompositeEvaluable} of {@link MemoryData} computed on the host by another evaluable,
 * which gives it the destination support a kernel evaluable has: destinations are created by a
 * {@link MemoryBank} factory, {@link #into(Object)} writes results into a given bank through a
 * {@link DestinationEvaluable}, and a result can be required to hold at least a given number of
 * elements, so that a result too small for the kernels that read it fails at once instead of
 * being read past its end.
 *
 * <p>Releasing it releases what the evaluation has memoized, as for any
 * {@link CompositeEvaluable}.</p>
 *
 * @param <T> the type of the result
 * @see DynamicProducerForMemoryData
 */
public class MemoryDataEvaluable<T extends MemoryData> extends CompositeEvaluable<T> {
	/** The number of elements every result must hold, if any. */
	private final OptionalLong count;

	/**
	 * Creates an evaluable that evaluates with {@code evaluation}.
	 *
	 * @param evaluation   computes the result of each evaluation
	 * @param destinations creates a destination of a given size, or {@code null} to let the
	 *                     evaluation create it
	 * @param count        the number of elements every result must hold, if any
	 */
	public MemoryDataEvaluable(Evaluable<T> evaluation, IntFunction<MemoryBank<T>> destinations,
							   OptionalLong count) {
		super(evaluation, destinations, List.of());
		this.count = count;
	}

	/**
	 * {@inheritDoc}
	 *
	 * @throws IllegalArgumentException if the result holds fewer elements than required
	 */
	@Override
	public T evaluate(Object... args) {
		T result = super.evaluate(args);

		if (count.isPresent() && result != null && result.getMemLength() < count.getAsLong()) {
			throw new IllegalArgumentException("Supplied memory has " +
					result.getMemLength() + " elements, but " + count.getAsLong() + " are required");
		}

		return result;
	}

	/**
	 * Returns an evaluable that writes the results of this one into {@code destination}. Each
	 * result must hold the required number of elements, as when it is returned directly.
	 *
	 * @param destination the {@link MemoryBank} to write into
	 * @return a {@link DestinationEvaluable} of this evaluable
	 */
	@Override
	public Evaluable<T> into(Object destination) {
		return new DestinationEvaluable(this, (MemoryBank) destination);
	}
}
