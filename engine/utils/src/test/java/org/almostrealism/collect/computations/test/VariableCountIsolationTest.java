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

package org.almostrealism.collect.computations.test;

import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.compute.ProcessOptimizationStrategy;
import io.almostrealism.compute.ReplicationMismatchOptimization;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.hardware.PassThroughProducer;
import org.almostrealism.util.IsolateEveryChildStrategy;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Collection;
import java.util.List;
import java.util.stream.IntStream;

/**
 * Verifies that a variable-count computation can be given a kernel of its own, whether by bulk
 * isolation through {@link ProcessOptimizationStrategy#generate(Process, Collection, boolean)},
 * by the selective isolation of {@link ReplicationMismatchOptimization}, or as an isolation
 * target, and that a {@link PassThroughProducer} (a kernel argument) is its own isolated form.
 *
 * <p>The count such a computation reports when the graph is built describes one item. Its kernel
 * must cover every item its reader covers, and the reader must read each item from its own
 * position, or every item of the reader would be computed from the first one.</p>
 */
public class VariableCountIsolationTest extends TestSuiteBase {

	/** The numbers of items that the variable-count graphs are evaluated over. */
	private static final int[] BATCHES = { 1, 2, 3, 20 };

	/** A kernel argument is already memory of its own, so isolating it returns it unchanged. */
	@Test(timeout = 5000)
	public void passThroughIsItsOwnIsolation() {
		PassThroughProducer<PackedCollection> argument = new PassThroughProducer<>(shape(-1, 6), 0);
		Assert.assertSame(argument, argument.isolate());
	}

	/**
	 * Bulk isolation of a product of two subsets of a variable-count argument isolates both, and
	 * the product, optimized or with both subsets isolated, reads every item of a batch however
	 * the batch is traversed.
	 */
	@Test(timeout = 60000)
	public void bulkIsolationOfVariableCountChildrenReadsEveryItem() {
		Producer<PackedCollection> rows = v(shape(-1, 6), 0);
		CollectionProducer product = multiply(subset(shape(3), rows, 0), subset(shape(3), rows, 3));
		Process<Process<?, ?>, Evaluable<? extends PackedCollection>> parent =
				(Process<Process<?, ?>, Evaluable<? extends PackedCollection>>) product;

		List<Process<?, ?>> variable = parent.getChildren().stream()
				.filter(c -> !Countable.isFixedCount(c)).toList();
		Assert.assertEquals(2, variable.size());

		Assert.assertEquals("Both variable-count children must be isolated", 2, replacedChildren(parent));

		Evaluable<? extends PackedCollection> optimized = Process.optimized(product).get();
		Evaluable<? extends PackedCollection> isolated =
				new IsolateEveryChildStrategy().isolateChildren(parent).get();
		double[] expected = { 2, 6, 12, 5, 6, 7 };

		for (Evaluable<? extends PackedCollection> evaluable : List.of(optimized, isolated)) {
			for (int axis = 0; axis <= 2; axis++) {
				PackedCollection data = pack(1, 2, 3, 2, 3, 4, 1, 1, 1, 5, 6, 7)
						.reshape(shape(2, 6).traverse(axis));
				PackedCollection result = new PackedCollection(shape(2, 3).traverse(1));
				evaluable.into(result.each()).evaluate(data);
				Assert.assertArrayEquals("axis " + axis, expected, result.toArray(), 0.0);
			}
		}
	}

	/** The same product of an argument whose count is fixed still has its subsets isolated. */
	@Test(timeout = 60000)
	public void bulkIsolationStillIsolatesFixedCountChildren() {
		Producer<PackedCollection> rows = v(shape(2, 6), 0);
		CollectionProducer product = multiply(subset(shape(3), rows, 0), subset(shape(3), rows, 3));
		Assert.assertTrue(((Process<?, ?>) product).getChildren().stream()
				.skip(1).allMatch(Countable::isFixedCount));

		Assert.assertTrue("A fixed-count computed child must still be isolated",
				replacedChildren((Process<Process<?, ?>, Evaluable<? extends PackedCollection>>) product) > 0);
	}

	/**
	 * A variable-count child whose count, as reported when the graph is built, is many times
	 * smaller than that of its reader is isolated by {@link ReplicationMismatchOptimization}, as
	 * is the same child of an argument whose count is fixed.
	 */
	@Test(timeout = 60000)
	public void replicationMismatchIsolatesChildrenOfEitherCount() {
		int copies = 2 * ReplicationMismatchOptimization.replicationThreshold;
		Assert.assertNotNull("A variable-count child must be isolated",
				optimizeReplication(scaledCopies(-1, copies)));
		Assert.assertNotNull("A fixed-count child must be isolated",
				optimizeReplication(scaledCopies(1, copies)));
	}

	/**
	 * A reader of many times the count of its variable-count child, optimized and evaluated over
	 * batches of several sizes, reads every item however the batch is traversed.
	 */
	@Test(timeout = 120000)
	public void repeatedVariableCountChildReadsEveryItem() {
		int copies = 2 * ReplicationMismatchOptimization.replicationThreshold;

		for (int batch : BATCHES) {
			for (int axis = 0; axis <= 2; axis++) {
				PackedCollection data = integers(0, 2 * batch).reshape(batch, 2).evaluate().traverse(axis);
				PackedCollection result = new PackedCollection(shape(batch, 2, copies));
				scaledCopies(-1, copies).into(result.each()).evaluate(data);

				for (int i = 0; i < 2 * batch * copies; i++) {
					Assert.assertEquals("batch " + batch + " axis " + axis + " at " + i,
							2.0 * (i / copies), result.toDouble(i), 0.0);
				}
			}
		}
	}

	/**
	 * A reduction of every item of a variable-count argument, which is long enough to be an
	 * isolation target of its own and is read by several consumers, gives each item its own value
	 * however the batch is traversed: the kernel of the reduction covers the items its reader
	 * covers, which the count of the batch does not describe unless it is traversed to its items.
	 */
	@Test(timeout = 120000)
	public void sharedReductionOfVariableCountArgumentReadsEveryItem() {
		int length = 128;

		for (int batch : BATCHES) {
			for (int axis = 0; axis <= 2; axis++) {
				CollectionProducer sum = c(v(shape(-1, length), 0)).sum();
				PackedCollection result = new PackedCollection(shape(batch, 1));
				sum.multiply(sum).add(sum).into(result.each()).evaluate(batch(batch, length, axis));

				for (int i = 0; i < batch; i++) {
					double total = total(i, length);
					Assert.assertEquals("batch " + batch + " axis " + axis + " at " + i,
							total * total + total, result.toDouble(i), 1e-5 * total * total);
				}
			}
		}
	}

	/**
	 * A reduction of values computed from another reduction, each read by several consumers, is
	 * evaluated for every item at both levels: the inner reduction is sized by the outer one,
	 * which is itself sized by its reader.
	 */
	@Test(timeout = 120000)
	public void nestedReductionsOfVariableCountArgumentReadEveryItem() {
		int length = 64;

		for (int batch : BATCHES) {
			for (int axis = 0; axis <= 2; axis++) {
				CollectionProducer rows = c(v(shape(-1, length), 0));
				CollectionProducer largest = rows.divide(rows.sum()).max();
				PackedCollection result = new PackedCollection(shape(batch, 1));
				largest.multiply(largest).add(largest)
						.into(result.each()).evaluate(batch(batch, length, axis));

				for (int i = 0; i < batch; i++) {
					double share = ((i + 1) * length - 1) / total(i, length);
					Assert.assertEquals("batch " + batch + " axis " + axis + " at " + i,
							share * share + share, result.toDouble(i), 1e-5);
				}
			}
		}
	}

	/**
	 * A reader with many values for each item, whose shared reduction has only one, reads the
	 * reduction of the item each of its values belongs to.
	 */
	@Test(timeout = 120000)
	public void elementsReadTheReductionOfTheirOwnItem() {
		int length = 64;

		for (int batch : BATCHES) {
			for (int axis = 0; axis <= 2; axis++) {
				CollectionProducer rows = c(v(shape(-1, length), 0));
				CollectionProducer sum = rows.sum();
				PackedCollection result = new PackedCollection(shape(batch, length));
				rows.divide(sum).add(sum).into(result.traverse(1)).evaluate(batch(batch, length, axis));

				for (int i = 0; i < batch * length; i++) {
					double total = total(i / length, length);
					Assert.assertEquals("batch " + batch + " axis " + axis + " at " + i,
							i / total + total, result.toDouble(i), 1e-5 * total);
				}
			}
		}
	}

	/**
	 * A destination that does not hold a whole number of items is refused, whether the reader is
	 * traversed to its items or to its elements, so a reduction is always sized from whole items.
	 */
	@Test(timeout = 60000)
	public void destinationOfPartOfAnItemIsRefused() {
		int length = 64;

		for (int size : new int[] { length / 2, length + 1, 2 * length + length / 2 }) {
			CollectionProducer rows = c(v(shape(-1, length), 0));
			CollectionProducer sum = rows.sum();
			CollectionProducer shares = rows.divide(sum).add(sum);

			for (CollectionProducer reader : List.of(shares, shares.traverseEach())) {
				Assert.assertThrows("size " + size, IllegalArgumentException.class,
						() -> reader.into(new PackedCollection(shape(size)).each()));
			}
		}
	}

	/**
	 * Returns items of consecutive integers, starting from zero.
	 *
	 * @param items  the number of items
	 * @param length the number of integers in each item
	 * @param axis   the axis the items are traversed along
	 * @return the items
	 */
	private PackedCollection batch(int items, int length, int axis) {
		return integers(0, items * length).reshape(items, length).evaluate().traverse(axis);
	}

	/**
	 * Returns the sum of one item of {@link #batch(int, int, int)}.
	 *
	 * @param item   the index of the item
	 * @param length the number of integers in each item
	 * @return the sum of its integers
	 */
	private double total(int item, int length) {
		return length * (item * length + (length - 1) / 2.0);
	}

	/**
	 * Returns every element of the first argument, doubled and then repeated.
	 *
	 * @param items  the number of items of two elements in the argument, or -1 if it is variable
	 * @param copies the number of times each doubled element is repeated
	 * @return the repeated elements, each at a kernel position of its own
	 */
	private CollectionProducer scaledCopies(int items, int copies) {
		return c(v(shape(items, 2), 0)).traverseEach().multiply(2.0).repeat(copies).traverseEach();
	}

	/**
	 * Applies {@link ReplicationMismatchOptimization} alone to the computation that a producer
	 * traverses, whose own children are not optimized first.
	 *
	 * @param producer the producer
	 * @return the computation with isolated children, or {@code null} if none was isolated
	 */
	private Process<?, ?> optimizeReplication(CollectionProducer producer) {
		Process<Process<?, ?>, ?> parent = (Process<Process<?, ?>, ?>)
				(producer instanceof ReshapeProducer reshaped ? reshaped.getComputation() : producer);
		return new ReplicationMismatchOptimization().optimize(ProcessContext.base(), parent,
				(Collection<Process<?, ?>>) parent.getChildren(), Collection::stream);
	}

	/**
	 * Asks {@link IsolateEveryChildStrategy} to isolate every child of {@code parent} and returns
	 * how many of its operands (every child after the first, which is the destination) are not
	 * the child they were generated from, which is how many were isolated.
	 *
	 * @param parent the process whose children are isolated
	 * @return the number of children that isolation replaced
	 */
	private long replacedChildren(Process<Process<?, ?>, Evaluable<? extends PackedCollection>> parent) {
		List<Process<?, ?>> original = List.copyOf(parent.getChildren());
		List<Process<?, ?>> generated = List.copyOf(new IsolateEveryChildStrategy().isolateChildren(parent).getChildren());
		Assert.assertEquals(original.size(), generated.size());
		return IntStream.range(1, original.size()).filter(i -> original.get(i) != generated.get(i)).count();
	}
}
