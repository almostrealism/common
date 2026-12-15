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

package org.almostrealism.optimize.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests for {@link Dataset#batch(int)} and {@link Dataset#batch(int, boolean)}: every sample
 * lands in a batch, in order, and a trailing partial batch is kept unless it is explicitly
 * dropped.
 */
public class DatasetBatchTest extends TestSuiteBase {

	/** A dataset smaller than the batch size yields one batch holding every sample. */
	@Test(timeout = 30000)
	public void fewerSamplesThanBatchSize() {
		List<ValueTarget<PackedCollection>> batches = batches(samples(3), 5, false);

		Assert.assertEquals(1, batches.size());
		assertBatch(batches.get(0), 0, 3);
	}

	/** A dataset whose size is a multiple of the batch size yields only full batches. */
	@Test(timeout = 30000)
	public void exactMultipleOfBatchSize() {
		List<ValueTarget<PackedCollection>> batches = batches(samples(6), 3, false);

		Assert.assertEquals(2, batches.size());
		assertBatch(batches.get(0), 0, 3);
		assertBatch(batches.get(1), 3, 3);
	}

	/** The samples left over after the full batches form a smaller final batch. */
	@Test(timeout = 30000)
	public void remainderFormsFinalBatch() {
		List<ValueTarget<PackedCollection>> batches = batches(samples(7), 3, false);

		Assert.assertEquals(3, batches.size());
		assertBatch(batches.get(0), 0, 3);
		assertBatch(batches.get(1), 3, 3);
		assertBatch(batches.get(2), 6, 1);
	}

	/** With {@code dropLast} the leftover samples are omitted and only full batches remain. */
	@Test(timeout = 30000)
	public void dropLastOmitsRemainder() {
		List<ValueTarget<PackedCollection>> batches = batches(samples(7), 3, true);

		Assert.assertEquals(2, batches.size());
		assertBatch(batches.get(0), 0, 3);
		assertBatch(batches.get(1), 3, 3);

		Assert.assertTrue(batches(samples(2), 3, true).isEmpty());
	}

	/**
	 * Batches the given samples and collects the batches into a list.
	 */
	private static List<ValueTarget<PackedCollection>> batches(List<ValueTarget<PackedCollection>> samples,
															   int batchSize, boolean dropLast) {
		List<ValueTarget<PackedCollection>> result = new ArrayList<>();
		Dataset.of(samples).batch(batchSize, dropLast).forEach(result::add);
		return result;
	}

	/**
	 * Creates samples whose input {@code i} is {@code [i, i + 0.5]} and whose expected
	 * output is {@code [10 * i]}, so that every sample's position can be recognised.
	 */
	private static List<ValueTarget<PackedCollection>> samples(int count) {
		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			samples.add(ValueTarget.of(PackedCollection.of(i, i + 0.5), PackedCollection.of(10.0 * i)));
		}

		return samples;
	}

	/**
	 * Asserts that the batch has {@code size} samples, beginning with sample {@code first},
	 * in their original order.
	 */
	private static void assertBatch(ValueTarget<PackedCollection> batch, int first, int size) {
		PackedCollection input = batch.getInput();
		PackedCollection expected = batch.getExpectedOutput();

		Assert.assertEquals(size, input.getShape().length(0));
		Assert.assertEquals(size * 2, input.getShape().getTotalSize());
		Assert.assertEquals(size, expected.getShape().length(0));
		Assert.assertEquals(size, expected.getShape().getTotalSize());

		for (int i = 0; i < size; i++) {
			int sample = first + i;
			Assert.assertEquals(sample, input.toDouble(2 * i), 0.0);
			Assert.assertEquals(sample + 0.5, input.toDouble(2 * i + 1), 0.0);
			Assert.assertEquals(10.0 * sample, expected.toDouble(i), 0.0);
		}
	}
}
