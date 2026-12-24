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

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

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
	 * Batching stacks samples with {@link ValueTarget#stack(List)}, which accepts only
	 * {@link PackedCollection} samples, so {@link Dataset} may only be parameterized by
	 * {@link PackedCollection} types. A wider bound would let a dataset of another memory
	 * type compile and then fail inside the stacking at run time.
	 */
	@Test(timeout = 30000)
	public void datasetElementsAreBatchable() {
		TypeVariable<?> element = Dataset.class.getTypeParameters()[0];
		Assert.assertArrayEquals(new Type[] { PackedCollection.class }, element.getBounds());
	}

	/** A batch size that is not positive is rejected rather than producing empty batches. */
	@Test(timeout = 30000)
	public void nonPositiveBatchSizeIsRejected() {
		assertRejected(() -> batches(samples(3), 0, false));
		assertRejected(() -> batches(samples(3), -1, true));
	}

	/**
	 * The auxiliary arguments of the samples are stacked into each batch alongside the input,
	 * in sample order, rather than being dropped.
	 */
	@Test(timeout = 30000)
	public void argumentsAreStackedWithInputs() {
		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (ValueTarget<PackedCollection> sample : samples(5)) {
			int i = samples.size();
			samples.add(sample.withArguments(PackedCollection.of(100.0 * i), PackedCollection.of(-i, -2.0 * i, -3.0 * i)));
		}

		List<ValueTarget<PackedCollection>> batches = batches(samples, 3, false);
		Assert.assertEquals(2, batches.size());

		int first = 0;
		for (ValueTarget<PackedCollection> batch : batches) {
			int size = batch.getInput().getShape().length(0);
			assertBatch(batch, first, size);

			PackedCollection[] arguments = batch.getArguments();
			Assert.assertEquals(2, arguments.length);
			Assert.assertEquals(size, arguments[0].getShape().length(0));
			Assert.assertEquals(size, arguments[0].getShape().getTotalSize());
			Assert.assertEquals(size, arguments[1].getShape().length(0));
			Assert.assertEquals(size * 3, arguments[1].getShape().getTotalSize());

			for (int i = 0; i < size; i++) {
				int sample = first + i;
				Assert.assertEquals(100.0 * sample, arguments[0].toDouble(i), 0.0);
				Assert.assertEquals(-sample, arguments[1].toDouble(3 * i), 0.0);
				Assert.assertEquals(-2.0 * sample, arguments[1].toDouble(3 * i + 1), 0.0);
				Assert.assertEquals(-3.0 * sample, arguments[1].toDouble(3 * i + 2), 0.0);
			}

			first += size;
		}

		Assert.assertEquals(5, first);
	}

	/** Samples without arguments produce batches without arguments. */
	@Test(timeout = 30000)
	public void noArgumentsYieldsNoBatchArguments() {
		for (ValueTarget<PackedCollection> batch : batches(samples(4), 2, false)) {
			Assert.assertEquals(0, batch.getArguments().length);
		}
	}

	/** Samples that disagree in their number of arguments cannot be stacked into one batch. */
	@Test(timeout = 30000)
	public void mismatchedArgumentCountIsRejected() {
		List<ValueTarget<PackedCollection>> samples = samples(2);
		List<ValueTarget<PackedCollection>> stacked = List.of(
				samples.get(0).withArguments(PackedCollection.of(1.0)), samples.get(1));

		assertRejected(() -> ValueTarget.stack(stacked));
	}

	/** Samples whose tensors differ in size cannot be stacked into one batch. */
	@Test(timeout = 30000)
	public void mismatchedSizesAreRejected() {
		List<ValueTarget<PackedCollection>> inputs = List.of(
				ValueTarget.of(PackedCollection.of(1.0, 2.0), PackedCollection.of(1.0)),
				ValueTarget.of(PackedCollection.of(1.0, 2.0, 3.0), PackedCollection.of(1.0)));
		assertRejected(() -> ValueTarget.stack(inputs));

		List<ValueTarget<PackedCollection>> arguments = List.of(
				ValueTarget.<PackedCollection>of(PackedCollection.of(1.0), PackedCollection.of(1.0))
						.withArguments(PackedCollection.of(1.0)),
				ValueTarget.<PackedCollection>of(PackedCollection.of(2.0), PackedCollection.of(2.0))
						.withArguments(PackedCollection.of(1.0, 2.0)));
		assertRejected(() -> ValueTarget.stack(arguments));

		assertRejected(() -> ValueTarget.stack(new ArrayList<ValueTarget<PackedCollection>>()));
	}

	/**
	 * Samples whose tensors hold the same number of values in different dimensions cannot be
	 * stacked, because the batch would present the later ones under the first one's dimensions.
	 */
	@Test(timeout = 30000)
	public void mismatchedShapesOfEqualSizeAreRejected() {
		PackedCollection matrix = new PackedCollection(2, 3);
		PackedCollection vector = new PackedCollection(6);
		PackedCollection scalar = PackedCollection.of(1.0);

		assertRejected(() -> ValueTarget.stack(List.of(
				ValueTarget.<PackedCollection>of(matrix, scalar),
				ValueTarget.<PackedCollection>of(vector, scalar))));
		assertRejected(() -> ValueTarget.stack(List.of(
				ValueTarget.<PackedCollection>of(scalar, vector),
				ValueTarget.<PackedCollection>of(scalar, matrix))));
		assertRejected(() -> ValueTarget.stack(List.of(
				ValueTarget.<PackedCollection>of(scalar, scalar).withArguments(matrix),
				ValueTarget.<PackedCollection>of(scalar, scalar).withArguments(vector))));

		ValueTarget<PackedCollection> batch = ValueTarget.stack(List.of(
				ValueTarget.<PackedCollection>of(matrix, scalar),
				ValueTarget.<PackedCollection>of(new PackedCollection(2, 3), scalar)));
		Assert.assertEquals(3, batch.getInput().getShape().getDimensions());
		Assert.assertEquals(2, batch.getInput().getShape().length(0));
		Assert.assertEquals(2, batch.getInput().getShape().length(1));
		Assert.assertEquals(3, batch.getInput().getShape().length(2));
	}

	/**
	 * A batch that is rejected allocates no batched tensor. The targets are checked before any
	 * stacked tensor is created, so a mismatch found in the arguments does not leave the already
	 * stacked input and expected output holding native memory until they are collected.
	 */
	@Test(timeout = 30000)
	public void rejectedBatchAllocatesNothing() {
		PackedCollection input = new PackedCollection(1024);
		PackedCollection expected = new PackedCollection(1024);
		PackedCollection vector = new PackedCollection(6);
		PackedCollection matrix = new PackedCollection(2, 3);

		List<ValueTarget<PackedCollection>> countMismatch = List.of(
				ValueTarget.<PackedCollection>of(input, expected).withArguments(vector),
				ValueTarget.<PackedCollection>of(input, expected));
		List<ValueTarget<PackedCollection>> shapeMismatch = List.of(
				ValueTarget.<PackedCollection>of(input, expected).withArguments(vector),
				ValueTarget.<PackedCollection>of(input, expected).withArguments(matrix));

		Set<NativeRef<?>> before = liveBlocks();
		assertRejected(() -> ValueTarget.stack(countMismatch));
		assertRejected(() -> ValueTarget.stack(shapeMismatch));
		Assert.assertEquals("A rejected batch left stacked tensors allocated", 0, newBlocks(before));

		ValueTarget<PackedCollection> batch = ValueTarget.stack(List.of(
				ValueTarget.<PackedCollection>of(input, expected).withArguments(vector),
				ValueTarget.<PackedCollection>of(input, expected).withArguments(vector)));
		Assert.assertEquals(3, newBlocks(before));
		Assert.assertEquals(2048, batch.getInput().getShape().getTotalSize());
	}

	/**
	 * Returns the live native blocks across the hardware memory providers of the local
	 * hardware, compared by identity, without requesting a collection.
	 */
	private static Set<NativeRef<?>> liveBlocks() {
		Set<NativeRef<?>> blocks = Collections.newSetFromMap(new IdentityHashMap<>());
		for (MemoryProvider<? extends Memory> provider :
				Hardware.getLocalHardware().getDataContext().getMemoryProviders()) {
			if (provider instanceof HardwareMemoryProvider) {
				blocks.addAll(((HardwareMemoryProvider<?>) provider).getAllocated());
			}
		}

		return blocks;
	}

	/**
	 * Returns the number of live native blocks that are absent from {@code before}. Blocks
	 * released since {@code before} was taken do not affect the result, so unrelated garbage
	 * reclaimed by the reference queue in the meantime cannot hide or fake an allocation.
	 */
	private static int newBlocks(Set<NativeRef<?>> before) {
		int count = 0;
		for (NativeRef<?> block : liveBlocks()) {
			if (!before.contains(block)) count++;
		}

		return count;
	}

	/**
	 * Asserts that the action fails with an {@link IllegalArgumentException}.
	 */
	private static void assertRejected(Runnable action) {
		try {
			action.run();
		} catch (IllegalArgumentException expected) {
			return;
		}

		Assert.fail("Expected an IllegalArgumentException");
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
