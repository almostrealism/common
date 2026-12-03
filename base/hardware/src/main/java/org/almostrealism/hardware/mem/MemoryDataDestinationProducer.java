/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.hardware.mem;

import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessCollection;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Delegated;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.util.DescribableParent;
import org.almostrealism.hardware.DynamicProducerForMemoryData;
import org.almostrealism.hardware.MemoryBank;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.io.Describable;

import java.util.function.BiFunction;
import java.util.function.IntFunction;

/**
 * Producer wrapper that provides destination memory with count information from a delegate process.
 *
 * <p>Combines {@link MemoryDataDestination} factory behavior with {@link Countable} delegation,
 * enabling operations to query output size while maintaining destination memory allocation control.</p>
 *
 * @param <T> MemoryData type for destinations
 * @see MemoryDataDestination
 * @see Countable
 */
public class MemoryDataDestinationProducer<T extends MemoryData> extends DynamicProducerForMemoryData<T>
												implements Delegated<Countable>, DescribableParent<Process<?, ?>> {

	/** The countable process that determines the output size for destination allocation. */
	private final Countable process;

	/**
	 * Creates a destination producer that allocates output based on the given process size.
	 *
	 * @param process Countable process whose size determines destination allocation
	 */
	public MemoryDataDestinationProducer(Countable process) {
		this(process, (IntFunction<MemoryBank<T>>) null);
	}

	/**
	 * Creates a destination producer with an explicit destination bank factory.
	 *
	 * @param process     Countable process whose size determines allocation
	 * @param destination Factory that creates destination banks for a given size
	 */
	public MemoryDataDestinationProducer(Countable process, IntFunction<MemoryBank<T>> destination) {
		super(destination);
		this.process = process;
	}

	/**
	 * Creates a destination producer with a bi-function bank factory receiving the previous bank.
	 *
	 * @param process     Countable process whose size determines allocation
	 * @param destination Bi-function factory receiving the previous bank and requested size
	 */
	public MemoryDataDestinationProducer(Countable process, BiFunction<MemoryBank<T>, Integer, MemoryBank<T>> destination) {
		super((IntFunction<MemoryBank<T>>)  i -> destination.apply(null, i));
		this.process = process;
	}

	@Override
	public Countable getDelegate() { return process; }

	/**
	 * Returns the match root of the process this destination is allocated for, when that
	 * process is a {@link Producer}, since the destination holds that producer's value.
	 *
	 * @return the match root of the delegate producer, or this producer if there is none
	 */
	@Override
	public Producer<?> getMatchRoot() {
		return process instanceof Producer ? ((Producer<?>) process).getMatchRoot() : this;
	}

	@Override
	public long getCountLong() {
		if (process != null) {
			return process.getCountLong();
		}

		return super.getCountLong();
	}

	@Override
	public Evaluable<T> get() {
		return new MemoryDataDestination<>(size -> getDestinationFactory().apply(size));
	}

	/**
	 * Returns no destinations, complete: a destination producer touches only the memory it
	 * allocates for the result of the process it serves.
	 *
	 * @return an empty, complete collection
	 */
	@Override
	public ProcessCollection getDestinations() { return ProcessCollection.empty(true); }

	@Override
	public void destroy() {
		super.destroy();
	}

	@Override
	public String describe() {
		return getDelegate() instanceof Describable ?
				((Describable) getDelegate()).describe() :
				getDelegate().getClass().getSimpleName();
	}

	@Override
	public String description() {
		return "";
	}
}
