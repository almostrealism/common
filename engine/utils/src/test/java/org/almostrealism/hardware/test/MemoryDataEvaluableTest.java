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

package org.almostrealism.hardware.test;

import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.DynamicProducerForMemoryData;
import org.almostrealism.hardware.MemoryDataEvaluable;
import org.almostrealism.util.ReleaseCountingEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.OptionalLong;

/**
 * Tests {@link MemoryDataEvaluable}, the host evaluable of memory data that supports
 * destinations and a required result size.
 */
public class MemoryDataEvaluableTest extends TestSuiteBase {

	/** A result holding at least the required number of elements is returned as it is. */
	@Test(timeout = 10000)
	public void sufficientResultIsReturned() {
		PackedCollection value = new PackedCollection(4);
		MemoryDataEvaluable<PackedCollection> evaluable = new MemoryDataEvaluable<>(
				args -> value, size -> new PackedCollection(size), OptionalLong.of(4));

		Assert.assertSame(value, evaluable.evaluate());
		Assert.assertSame(value, new MemoryDataEvaluable<PackedCollection>(
				args -> value, null, OptionalLong.empty()).evaluate());
	}

	/** A result holding fewer elements than required fails at once, naming both sizes. */
	@Test(timeout = 10000)
	public void insufficientResultFails() {
		MemoryDataEvaluable<PackedCollection> evaluable = new MemoryDataEvaluable<>(
				args -> new PackedCollection(2), size -> new PackedCollection(size), OptionalLong.of(3));

		IllegalArgumentException thrown =
				Assert.assertThrows(IllegalArgumentException.class, evaluable::evaluate);
		Assert.assertEquals("Supplied memory has 2 elements, but 3 are required", thrown.getMessage());
	}

	/**
	 * A result holding fewer elements than required also fails when it is evaluated into a
	 * destination, while a sufficient one is written to every element of it.
	 */
	@Test(timeout = 10000)
	public void requiredSizeAppliesToDestinations() {
		PackedCollection destination = new PackedCollection(shape(2, 3).traverse(1));
		PackedCollection sufficient = new PackedCollection(3).fill(2.0);
		Evaluable<PackedCollection> writes = new MemoryDataEvaluable<PackedCollection>(
				args -> sufficient, null, OptionalLong.of(3)).into(destination);
		Evaluable<PackedCollection> fails = new MemoryDataEvaluable<PackedCollection>(
				args -> new PackedCollection(2), null, OptionalLong.of(3)).into(destination);

		writes.evaluate();
		for (int i = 0; i < 6; i++) assertEquals(2.0, destination.toDouble(i));

		Assert.assertThrows(IllegalArgumentException.class, fails::evaluate);
	}

	/** Destinations are created by the bank factory rather than by the evaluation. */
	@Test(timeout = 10000)
	public void destinationsUseTheBankFactory() {
		MemoryDataEvaluable<PackedCollection> evaluable = new MemoryDataEvaluable<>(
				args -> new PackedCollection(1), size -> new PackedCollection(size * 2), OptionalLong.empty());

		Multiple<PackedCollection> destination = evaluable.createDestination(3);
		Assert.assertEquals(6, ((PackedCollection) destination).getMemLength());
	}

	/**
	 * A dynamic producer given no destination factory still refuses to create destinations, as it
	 * did before its evaluable delegated destination creation to the evaluation it wraps.
	 */
	@Test(timeout = 10000)
	public void dynamicProducerWithoutFactoryCreatesNoDestination() {
		DynamicProducerForMemoryData<PackedCollection> producer =
				new DynamicProducerForMemoryData<>(args -> new PackedCollection(1));

		Assert.assertThrows(UnsupportedOperationException.class,
				() -> producer.get().createDestination(3));
	}

	/** Releasing the evaluable releases what its evaluation has memoized, once per release. */
	@Test(timeout = 10000)
	public void releaseReachesTheEvaluation() {
		ReleaseCountingEvaluable<PackedCollection> evaluation =
				ReleaseCountingEvaluable.returning(new PackedCollection(1));
		MemoryDataEvaluable<PackedCollection> evaluable =
				new MemoryDataEvaluable<>(evaluation, size -> new PackedCollection(size), OptionalLong.empty());

		Memoizing.releaseMemoized(evaluable);
		Assert.assertEquals(1, evaluation.releases().get());
	}
}
