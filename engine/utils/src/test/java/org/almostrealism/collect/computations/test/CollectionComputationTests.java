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

package org.almostrealism.collect.computations.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.DynamicProducer;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Operation;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DynamicIndexProjectionProducerComputation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Function;
import java.util.stream.IntStream;

/**
 * Tests for collection computations.
 */
public class CollectionComputationTests extends TestSuiteBase {
	/**
	 * Tests integer sequence evaluation.
	 */
	@Test(timeout = 30000)
	public void evaluateIntegers() {
		verboseLog(() -> {
			PackedCollection result = integers(10, 100).get().evaluate();
			assertEquals(14, result.toDouble(4));
		});
	}

	/**
	 * Tests dividing integer sequences.
	 */
	@Test(timeout = 30000)
	public void divideIntegers() {
		PackedCollection result = divide(c(6, 18, 48), integers().add(c(2))).get().evaluate();

		assertEquals(3.0, result.toDouble(0));
		assertEquals(6.0, result.toDouble(1));
		assertEquals(12.0, result.toDouble(2));
	}

	/**
	 * Tests index-based collection access.
	 */
	@Test(timeout = 30000)
	public void index() {
		PackedCollection x = pack(1, 1, 1, 2, 2, 2);
		PackedCollection y = pack(0, 1, 2, 0, 1, 2);
		PackedCollection result = new PackedCollection(shape(6));

		verboseLog(() -> {
			CollectionProducer value = index(shape(3, 5), p(x), p(y));
			value.into(result).evaluate();
		});

		log(String.valueOf(result.toArrayString()));
		assertEquals(5.0, result.toDouble(0));
		assertEquals(6.0, result.toDouble(1));
		assertEquals(7.0, result.toDouble(2));
		assertEquals(10.0, result.toDouble(3));
		assertEquals(11.0, result.toDouble(4));
		assertEquals(12.0, result.toDouble(5));
	}

	/**
	 * Tests integer index operations.
	 */
	@Test(timeout = 30000)
	public void integersIndex() {
		int len = 10000;
		PackedCollection in = tensor(shape(len, 1)).pack();
		PackedCollection result = new PackedCollection(shape(len, 1).traverse(1));

		verboseLog(() -> {
			CollectionProducer product = c(p(in), integers(0, len)).traverseEach().multiply(c(2.0));
			product.get().into(result).evaluate();
		});

		log(String.valueOf(result.valueAt(5000, 0)));
		assertEquals(2 * 5000, result.valueAt(5000, 0));
	}

	/**
	 * Tests 2D integer index operations.
	 */
	@Test(timeout = 30000)
	public void integersIndex2d() {
		int len = 10;
		PackedCollection in = tensor(shape(2, len, 1)).pack();
		PackedCollection result = new PackedCollection(shape(2));

		verboseLog(() -> {
			CollectionProducer value = c(p(in),
					shape(2, len, 1),
					c(0, 1),
					c(4, 8),
					c(0, 0));
			CollectionProducer product = value.multiply(c(2.0));
			product.get().into(result).evaluate();
		});

		log(String.valueOf(result.toArrayString()));
		assertEquals(8.0, result.toDouble(0));
		assertEquals(18.0, result.toDouble(1));
	}

	/**
	 * Rows gathered from a table with more elements than single precision can count are exact
	 * copies of the table's rows: the flat element index of the last rows exceeds {@code 2^24},
	 * where a floating-point index would already be rounded.
	 */
	@Test(timeout = 120000)
	public void rowsBeyondSinglePrecision() {
		int rowCount = 22000;
		int rowLength = 768;
		PackedCollection table = new PackedCollection(shape(rowCount, rowLength)).randnFill();
		PackedCollection index = pack(21999, 5, 21000);

		PackedCollection result = rows(shape(3, rowLength), p(table), p(index)).get().evaluate();
		assertEquals(3 * rowLength, result.getShape().getTotalSize());

		for (int r = 0; r < 3; r++) {
			int row = (int) index.toDouble(r);
			for (int f = 0; f < rowLength; f++) {
				assertEquals(table.valueAt(row, f), result.valueAt(r, f));
			}
		}

		table.destroy();
		result.destroy();
	}

	/**
	 * {@code withRow} returns the collection, in its own shape, with exactly the indexed row
	 * replaced, for the first, a middle and the last row. The source is left as it was, and the
	 * result may be assigned back over it.
	 */
	@Test(timeout = 60000)
	public void withRowReplacesOnlyTheIndexedRow() {
		int rowCount = 4;
		int rowLength = 3;
		PackedCollection table = integers(0, rowCount * rowLength).add(1.0)
				.reshape(shape(rowCount, rowLength)).evaluate();
		PackedCollection row = pack(-1.0, -2.0, -3.0);
		PackedCollection index = new PackedCollection(1);
		double[] original = table.toArray();

		for (int r : new int[] {0, 2, rowCount - 1}) {
			index.fill(r);
			double[] expected = original.clone();
			System.arraycopy(row.toArray(), 0, expected, r * rowLength, rowLength);

			PackedCollection result = withRow(cp(table), cp(index), cp(row)).evaluate();
			Assert.assertArrayEquals(new int[] {rowCount, rowLength}, result.getShape().extent());
			Assert.assertArrayEquals("row " + r, expected, result.toArray(), 0.0);
			Assert.assertArrayEquals("source after row " + r, original, table.toArray(), 0.0);

			PackedCollection updated = new PackedCollection(shape(rowCount, rowLength));
			a(cp(updated), cp(table)).get().run();
			a(cp(updated), withRow(cp(updated), cp(index), cp(row))).get().run();
			Assert.assertArrayEquals("in place, row " + r, expected, updated.toArray(), 0.0);
		}
	}

	/**
	 * {@code withRow} rejects, when it is created, a row whose length does not divide the
	 * collection, a row longer than the collection, and a collection with more elements than a
	 * 32-bit offset can address.
	 */
	@Test(timeout = 30000)
	public void withRowRejectsPartialRowsAndOversizedCollections() {
		Producer<PackedCollection> index = c(0.0);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> withRow(zeros(shape(4, 3)), index, zeros(shape(5))));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> withRow(zeros(shape(4, 3)), index, zeros(shape(24))));

		int rowLength = 1_000_000_000;
		IllegalArgumentException oversized = Assert.assertThrows(IllegalArgumentException.class,
				() -> withRow(zeros(shape(3, rowLength)), index, zeros(shape(rowLength))));
		assertTrue(oversized.getMessage().startsWith("withRow"));
	}

	/**
	 * Tests integer index assignment.
	 */
	@Test(timeout = 30000)
	public void integersIndexAssignment() {
		integersIndexAssignment(false);
	}

	/**
	 * Tests optimized integer index assignment.
	 */
	@Test(timeout = 30000)
	public void integersIndexAssignmentOptimized() {
		integersIndexAssignment(true);
	}

	/**
	 * Tests integer index assignment with optional optimization.
	 * @param optimize whether to use operation optimization
	 */
	public void integersIndexAssignment(boolean optimize) {
		int count = 6;
		int size = 10;

		PackedCollection buffer = new PackedCollection(shape(count, size));
		PackedCollection bufferIndices = new PackedCollection(shape(count)).fill(1, 2, 3);
		PackedCollection value = rand(shape(count)).add(1.0).evaluate();
		Assignment<?> c = a(
				traverse(0, c(p(buffer), shape(buffer), integers(0, count), traverseEach(p(bufferIndices)))),
				p(value));

		verboseLog(() -> {
			if (optimize) {
				Operation.optimized(c).get().run();
			} else {
				c.get().run();
			}
		});

		for (int i = 0; i < count; i++) {
			for (int j = 0; j < size; j++) {
				if (j == (int) bufferIndices.valueAt(i)) {
					assertEquals(value.toDouble(i), buffer.valueAt(i, j));
				} else {
					assertEquals(0.0, buffer.valueAt(i, j));
				}
			}
		}
	}

	/**
	 * Tests integer index assignment as an operation.
	 */
	@Test(timeout = 30000)
	public void integersIndexAssignmentOperation() {
		integersIndexAssignmentOperation(false);
	}

	/**
	 * Tests integer index assignment as an isolated operation.
	 */
	@Test(timeout = 30000)
	public void integersIndexAssignmentOperationIsolated() {
		integersIndexAssignmentOperation(true);
	}

	/**
	 * Tests integer index assignment operation with isolation option.
	 * @param isolate whether to isolate the operation
	 */
	public void integersIndexAssignmentOperation(boolean isolate) {
		int count = 3;
		int size = 10;

		PackedCollection gain = pack(0.5);
		PackedCollection input = pack(3.0);
		PackedCollection in = pack(2.0, 7.0, 5.0);
		PackedCollection out = pack(0.0, 0.0, 0.0);
		PackedCollection feedback = empty(shape(count, count));
		equals(integers(0, count * count).mod(count),
					floor(integers(0, count * count).divide(count)),
					c(1.0), c(0.0))
				.into(feedback.traverseEach()).evaluate();

		PackedCollection buffer = new PackedCollection(shape(count, size));
		PackedCollection bufferIndices = pack(1, 2, 5);

		OperationList op = new OperationList("Integers Index Assignment");
		op.add(a(
				p(out),
				matmul(p(feedback), p(in)).add(c(p(input), 0).mul(p(gain)).repeat(count))));

		Assignment<PackedCollection> populate =
				a(traverse(0, c(p(buffer), shape(buffer), integers(0, count), traverseEach(p(bufferIndices)))),
						p(out));

		if (isolate) {
			op.add(populate.isolate());
		} else {
			op.add(populate);
		}

		verboseLog(() -> {
			op.get().run();
		});

		buffer.traverse().print();

		for (int i = 0; i < count; i++) {
			for (int j = 0; j < size; j++) {
				if (j == (int) bufferIndices.valueAt(i)) {
					assertEquals(in.toDouble(i) +
									input.toDouble(0) * gain.toDouble(0),
							buffer.valueAt(i, j));
				} else {
					assertEquals(0.0, buffer.valueAt(i, j));
				}
			}
		}
	}

	/**
	 * Tests add-modulo assignment operations.
	 */
	@Test(timeout = 30000)
	public void addModAssignment() {
		int size = 3;
		PackedCollection indices = pack(2, 4, 6);
		PackedCollection lengths = pack(2, 3, 4);

		a(cp(indices), mod(add(p(indices), c(1).repeat(size)), cp(lengths))).get().run();
		indices.print();

		assertEquals(1.0, indices.toDouble(0));
		assertEquals(2.0, indices.toDouble(1));
		assertEquals(3.0, indices.toDouble(2));
	}

	/**
	 * Tests collection multiplication.
	 */
	@Test(timeout = 30000)
	public void multiply() {
		verboseLog(() -> {
			PackedCollection testInput = pack(9.0);
			PackedCollection result = c(3).multiply(p(testInput)).get().evaluate();
			assertEquals(27, result.toDouble(0));
		});
	}

	/**
	 * Tests sum operation across collection dimensions.
	 */
	@Test(timeout = 30000)
	public void sum() {
		PackedCollection input = tensor(shape(3, 5)).pack();

		verboseLog(() -> {
			PackedCollection output = c(p(input)).sum().get().evaluate();

			double expected = 0;
			for (int i = 0; i < 3; i++) {
				for (int j = 0; j < 5; j++) {
					expected += input.toDouble(input.getShape().index(i, j));
				}
			}

			log(String.valueOf(output.getShape()));
			log(String.valueOf(output.toDouble(0)));
			assertEquals(expected, output.toDouble(0));
		});
	}

	/**
	 * Tests concatenation of two collections.
	 */
	@Test(timeout = 30000)
	public void concat() {
		int n = 2;
		int dim = 6;
		int hd = dim / 2;

		PackedCollection va = integers(0, n * hd).mod(hd)
				.add(floor(integers(0, n * hd).divide(hd)).multiply(10.0)).add(1.0)
				.evaluate().reshape(shape(n, hd));
		PackedCollection vb = integers(0, n * hd).mod(hd)
				.add(floor(integers(0, n * hd).divide(hd)).multiply(10.0)).add(1.0)
				.multiply(-1.0).evaluate().reshape(shape(n, hd));

		CollectionProducer a = pad(shape(n, dim), cp(va), 0, 0);
		CollectionProducer b = pad(shape(n, dim), cp(vb), 0, hd);
		CollectionProducer concat = add(a, b);
		PackedCollection output = concat.get().evaluate();
		output.traverse(1).print();

		for (int i = 0; i < n; i++) {
			for (int j = 0; j < dim; j++) {
				double expected = j < hd ?
						va.valueAt(i, j) :
						vb.valueAt(i, j - hd);
				assertEquals(expected, output.valueAt(i, j));
			}
		}
	}

	/** A single input that already has the output shape is its own concatenation. */
	@Test(timeout = 30000)
	public void concatOfOneInputIsTheInput() {
		PackedCollection a = new PackedCollection(shape(2, 3)).randnFill();
		PackedCollection output = concat(shape(2, 3), cp(a)).evaluate();
		Assert.assertArrayEquals(new int[] { 2, 3 }, output.getShape().extent());
		Assert.assertArrayEquals(a.toArray(), output.toArray(), 0.0);
	}

	/** Several inputs that each already have the output shape cannot be concatenated into it. */
	@Test(timeout = 30000)
	public void concatOfSeveralFullInputsIsRejected() {
		PackedCollection a = new PackedCollection(shape(2, 3)).randnFill();
		Assert.assertThrows(IllegalArgumentException.class, () -> concat(shape(2, 3), cp(a), cp(a)));
	}

	/**
	 * Tests concatenation of multiplied collections.
	 */
	@Test(timeout = 30000)
	public void concatProduct() {
		int n = 2;
		int dim = 6;
		int hd = dim / 2;

		PackedCollection va = integers(1, hd + 1).evaluate();
		PackedCollection alt = pack(-1.0, 1.0).reshape(n, 1);

		CollectionProducer product =
				multiply(
						cp(alt).repeat(1, hd).reshape(n, hd),
						cp(va).repeat(n).reshape(n, hd));

		CollectionProducer a = pad(shape(n, dim),
				product.multiply(c(10)), 0, 0);
		CollectionProducer b = pad(shape(n, dim),
				product.multiply(c(100)), 0, hd);

		CollectionProducer concat = add(a, b);
		PackedCollection output = concat.get().evaluate();
		output.traverse(1).print();

		for (int i = 0; i < n; i++) {
			for (int j = 0; j < dim; j++) {
				double expected = j < hd ? 10 * (1 + j) : 100 * (1 + j - hd);
				expected *= alt.toDouble(i);
				assertEquals(expected, output.valueAt(i, j));
			}
		}
	}

	/**
	 * Tests concatenation of sine and cosine products.
	 */
	@Test(timeout = 30000)
	public void concatSinCos() {
		int n = 2;
		int dim = 6;
		int hd = dim / 2;

		PackedCollection va = integers(1, hd + 1).evaluate();
		PackedCollection alt = pack(-1.0, 1.0).reshape(n, 1);

		CollectionProducer product =
				multiply(
						cp(alt).repeat(1, hd).reshape(n, hd),
						cp(va).repeat(n).reshape(n, hd));

		CollectionProducer concat = concat(shape(n, dim), sin(product), cos(product));
		PackedCollection output = concat.get().evaluate();
		output.traverse(1).print();

		for (int i = 0; i < n; i++) {
			double altVal = alt.valueAt(i, 0);
			for (int j = 0; j < dim; j++) {
				double expected;

				if (j < hd) {
					double vaVal = va.valueAt(j);
					double p = altVal * vaVal;
					expected = Math.sin(p);
				} else {
					double vaVal = va.valueAt(j - hd);
					double p = altVal * vaVal;
					expected = Math.cos(p);
				}

				assertEquals(expected, output.valueAt(i, j));
			}
		}
	}

	/**
	 * Tests size evaluation of collections.
	 */
	@Test(timeout = 30000)
	public void size() {
		PackedCollection a = new PackedCollection(shape(10));
		PackedCollection b = new PackedCollection(shape(15));

		Evaluable<PackedCollection> size = sizeOf(cv(shape(-1), 0)).get();
		PackedCollection result = size.evaluate(a);
		result.print();
		assertEquals(10.0, result.toDouble(0));

		result = size.evaluate(b);
		result.print();
		assertEquals(15.0, result.toDouble(0));
	}

	/**
	 * Tests scaling of collection values.
	 */
	@Test(timeout = 30000)
	public void scale() {
		PackedCollection timeline = new PackedCollection(shape(10), 1);
		IntStream.range(0, 10).forEach(i -> timeline.set(i, i + 1));

		Assert.assertEquals(10, multiply(c(2), c(p(timeline))).getCountLong());

		PackedCollection destination = new PackedCollection(shape(10), 1);

		Evaluable<PackedCollection> ev = multiply(c(2), c(p(timeline))).get();
		ev.into(destination.traverseEach()).evaluate();
		log(destination.toArrayString(0, 10));
		assertEquals(6.0, destination.toDouble(2));
		assertEquals(8.0, destination.toDouble(3));

		destination = ev.evaluate();
		log(destination.toArrayString(0, 10));
		assertEquals(6.0, destination.toDouble(2));
		assertEquals(8.0, destination.toDouble(3));
	}

	/**
	 * Tests scaling with evaluable collections.
	 */
	@Test(timeout = 30000)
	public void scaleEvaluable() {
		PackedCollection timeline = new PackedCollection(shape(10), 1);
		IntStream.range(0, 10).forEach(i -> timeline.set(i, i + 1));

		PackedCollection destination = new PackedCollection(shape(10), 1);

		Evaluable<PackedCollection> ev = multiply(c(2), c(timeline.getShape(), args -> timeline)).get();
		ev.into(destination.traverseEach()).evaluate();
		log(destination.toArrayString(0, 10));
		assertEquals(6.0, destination.toDouble(2));
		assertEquals(8.0, destination.toDouble(3));

		destination = ev.evaluate();
		log(destination.toArrayString(0, 10));
		assertEquals(6.0, destination.toDouble(2));
		assertEquals(8.0, destination.toDouble(3));
	}

	/**
	 * Tests 2D max operation.
	 */
	@Test(timeout = 30000)
	public void max2d() {
		PackedCollection value = pack(2.0, 3.0, 7.0, 1.0).reshape(2, 2).traverse(1);

		PackedCollection m = max(cp(value)).get().evaluate();
		m.print();
		assertEquals(3.0, m.toDouble(0));
		assertEquals(7.0, m.toDouble(1));
	}

	/**
	 * Tests the minimum reduction over a vector for positive, negative and mixed inputs, and
	 * with the minimum occurring at the first, a middle and the last position.
	 */
	@Test(timeout = 30000)
	public void min() {
		// Positive values, minimum in the middle
		assertEquals(1.0, cp(pack(3.0, 1.0, 2.0)).min().get().evaluate().toDouble(0));
		// Minimum at the first position
		assertEquals(1.0, cp(pack(1.0, 3.0, 2.0)).min().get().evaluate().toDouble(0));
		// Minimum at the last position
		assertEquals(1.0, cp(pack(3.0, 2.0, 1.0)).min().get().evaluate().toDouble(0));
		// Negative values
		assertEquals(-3.0, cp(pack(-3.0, -1.0, -2.0)).min().get().evaluate().toDouble(0));
		// Mixed values
		assertEquals(-1.0, cp(pack(3.0, -1.0, 2.0)).min().get().evaluate().toDouble(0));
	}

	/**
	 * Tests the per-axis minimum reduction on a 2D input: reducing the last axis gives the
	 * minimum of each row, and reducing axis 0 gives the minimum across the whole collection.
	 */
	@Test(timeout = 30000)
	public void min2d() {
		PackedCollection value = pack(5.0, 3.0, 7.0, 2.0, 9.0, 1.0).reshape(2, 3);

		PackedCollection rows = cp(value).min(1).get().evaluate();
		rows.print();
		assertEquals(3.0, rows.toDouble(0));
		assertEquals(1.0, rows.toDouble(1));

		PackedCollection all = cp(value).min(0).get().evaluate();
		all.print();
		assertEquals(1.0, all.toDouble(0));
	}

	/**
	 * Tests index of max value in 2D collection.
	 */
	@Test(timeout = 30000)
	public void indexOfMax2d() {
		PackedCollection value = pack(5.0, 3.0, 7.0, 10.0).reshape(2, 2).traverse(1);

		PackedCollection m = cp(value).indexOfMax().get().evaluate();
		m.print();

		assertEquals(0.0, m.toDouble(0));
		assertEquals(1.0, m.toDouble(1));
	}

	/**
	 * Tests the index of max value when it is embedded in a kernel of a different size,
	 * a one-hot mask over each row, where each row is short enough to be embedded rather
	 * than isolated.
	 */
	@Test(timeout = 30000)
	public void indexOfMaxEmbedded() throws IOException {
		assertIndexOfExtremumMask(4, false);
	}

	/**
	 * Tests the index of max value when it is used by a kernel of a different size,
	 * a one-hot mask over each row, where each row is long enough to be isolated.
	 */
	@Test(timeout = 30000)
	public void indexOfMaxIsolated() throws IOException {
		assertIndexOfExtremumMask(20, false);
	}

	/**
	 * Tests the index of the minimum of each row of a 2D collection, with the minimum at the
	 * first, a middle and the last position, with negative values, and with a tie, where the
	 * first occurrence of the minimum must be the one selected.
	 */
	@Test(timeout = 30000)
	public void indexOfMin2d() {
		PackedCollection value = pack(
				1.0, 8.0, 3.0, 4.0,
				4.0, 2.0, 6.0, 5.0,
				9.0, 7.0, 8.0, 0.5,
				-1.0, -3.0, 2.0, -2.0,
				6.0, 2.0, 5.0, 2.0).reshape(5, 4).traverse(1);

		PackedCollection m = indexOfMin(cp(value)).get().evaluate();
		m.print();

		assertEquals(0.0, m.toDouble(0));
		assertEquals(1.0, m.toDouble(1));
		assertEquals(3.0, m.toDouble(2));
		assertEquals(1.0, m.toDouble(3));
		assertEquals(1.0, m.toDouble(4));
	}

	/**
	 * Tests that the index of the maximum also selects the first occurrence when a row has
	 * a tie, so that the maximum and minimum searches agree on tie-breaking.
	 */
	@Test(timeout = 30000)
	public void indexOfMaxTie() {
		PackedCollection value = pack(3.0, 7.0, 1.0, 7.0).reshape(1, 4).traverse(1);

		PackedCollection m = cp(value).indexOfMax().get().evaluate();
		assertEquals(1.0, m.toDouble(0));
	}

	/**
	 * Tests the index of the minimum when it is embedded in a kernel of a different size,
	 * a one-hot mask over each row, where each row is short enough to be embedded rather
	 * than isolated.
	 */
	@Test(timeout = 30000)
	public void indexOfMinEmbedded() throws IOException {
		assertIndexOfExtremumMask(4, true);
	}

	/**
	 * Tests the index of the minimum when it is used by a kernel of a different size,
	 * a one-hot mask over each row, where each row is long enough to be isolated.
	 */
	@Test(timeout = 30000)
	public void indexOfMinIsolated() throws IOException {
		assertIndexOfExtremumMask(20, true);
	}

	/**
	 * Builds a one-hot mask of the extremum of each of three rows of the given size,
	 * each row peaking (for the maximum) or bottoming out (for the minimum) at a different
	 * column, optimizes it so that isolation is considered, and verifies that each row
	 * selects its own extremum.
	 *
	 * @param size    the length of each row
	 * @param minimum {@code true} to search for the minimum, {@code false} for the maximum
	 */
	protected void assertIndexOfExtremumMask(int size, boolean minimum) throws IOException {
		int rows = 3;
		int step = (size - 1) / (rows - 1);
		int[] expected = IntStream.range(0, rows).map(r -> r * step).toArray();
		String name = (minimum ? "indexOfMinMask" : "indexOfMaxMask") + size;

		// Row r is a parabola whose extremum is at column r * step
		CollectionProducer offset = integers(0, rows * size).mod(size)
				.subtract(floor(integers(0, rows * size).divide(size)).multiply(step));
		PackedCollection value = offset.multiply(offset).multiply(minimum ? 1.0 : -1.0)
				.evaluate().reshape(rows, size);

		Function<PackedCollection, CollectionProducer> indexOf = v -> minimum
				? indexOfMin(cp(v.traverse(1))) : indexOfMax(cp(v.traverse(1)));

		PackedCollection index = indexOf.apply(value).evaluate();
		for (int r = 0; r < rows; r++) {
			assertEquals(expected[r], index.toDouble(r));
		}

		CollectionProducer mask = equals(
				integers(0, rows * size).mod(size).reshape(shape(rows, size)),
				c(indexOf.apply(value)).reshape(shape(rows, 1))
						.repeat(1, size).reshape(shape(rows, size)),
				c(1.0), c(0.0));

		OperationProfileNode profile = new OperationProfileNode(name);
		Hardware.getLocalHardware().assignProfile(profile);

		PackedCollection m;

		try {
			m = Process.optimized(mask).get().evaluate();
		} finally {
			Hardware.getLocalHardware().assignProfile(null);
			Files.createDirectories(Path.of("target/test-profiles"));
			profile.save("target/test-profiles/" + name + ".xml");
		}

		m.reshape(rows, size).print();

		for (int r = 0; r < rows; r++) {
			for (int i = 0; i < size; i++) {
				assertEquals(i == expected[r] ? 1.0 : 0.0, m.toDouble(r * size + i));
			}
		}
	}

	/**
	 * Tests 3D max operation.
	 */
	@Test(timeout = 30000)
	public void max3d() {
		PackedCollection value = floor(integers(0, 12).divide(6)).add(1.0)
				.multiply(floor(integers(0, 12).divide(2)).mod(3).mod(2.0).add(-0.5))
				.multiply(integers(0, 12).mod(2).add(0.7))
				.evaluate().reshape(shape(2, 3, 2)).traverse(2);
		value.print();
		log("--");

		PackedCollection m = max(cp(value)).get().evaluate();
		log(String.valueOf(m.getShape()));
		m.print();

		Assert.assertEquals(3, m.getShape().getDimensions());
		Assert.assertEquals(2, m.getShape().length(0));
		Assert.assertEquals(3, m.getShape().length(1));
		Assert.assertEquals(1, m.getShape().length(2));

		assertEquals(-0.35, m.toDouble(0));
		assertEquals(0.85, m.toDouble(1));
		assertEquals(-0.35, m.toDouble(2));
		assertEquals(-0.7, m.toDouble(3));
		assertEquals(1.7, m.toDouble(4));
		assertEquals(-0.7, m.toDouble(5));
	}

	/**
	 * Tests dynamic max operation.
	 */
	// @Test(timeout = 30000)
	private void dynamicMax() {
		PackedCollection value = floor(integers(0, 12).divide(6)).add(1.0)
				.multiply(floor(integers(0, 12).divide(2)).mod(3).mod(2.0).add(-0.5))
				.multiply(integers(0, 12).mod(2).add(0.7))
				.evaluate().reshape(shape(2, 3, 2)).traverse(2);
		value.print();
		log("--");

		PackedCollection output = new PackedCollection(shape(2, 3, 1)).traverse(2);

//		PackedCollection m = max(new DynamicCollectionProducer(shape(2, 3, 2), args -> value, false)).get().evaluate();
		PackedCollection m = max(new DynamicProducer<PackedCollection>(args -> value)).get().into(output).evaluate();
		log(String.valueOf(m.getShape()));
		m.print();

		Assert.assertEquals(3, m.getShape().getDimensions());
		Assert.assertEquals(2, m.getShape().length(0));
		Assert.assertEquals(3, m.getShape().length(1));
		Assert.assertEquals(1, m.getShape().length(2));

		assertEquals(-0.35, m.toDouble(0));
		assertEquals(0.85, m.toDouble(1));
		assertEquals(-0.35, m.toDouble(2));
		assertEquals(-0.7, m.toDouble(3));
		assertEquals(1.7, m.toDouble(4));
		assertEquals(-0.7, m.toDouble(5));
	}

	/**
	 * Tests max across two series.
	 */
	@Test(timeout = 30000)
	public void collectionMaxTwoSeries() {
		PackedCollection series = pack(
				7.0, 5.0, 12.0, 13.0, 11.0, 14.0, 9.0, 12.0, 3.0, 12.0,
				12.0, 3.0, 12.0, 10.0, 14.0, 16.0, 13.0, 12.0, 5.0, 7.0).reshape(shape(2, 10));
		log(String.valueOf(series.traverse(1).getCountLong() + " series"));

		Producer<PackedCollection> max = max(v(shape(-1, 10), 0));
		PackedCollection dest = max.get().evaluate(series.traverse(1));

		log(dest.toArrayString(0, 2));
		assertEquals(14, dest.toDouble(0));
		assertEquals(16, dest.toDouble(1));
	}

	/**
	 * Tests collection max operation.
	 */
	@Test(timeout = 30000)
	public void collectionMax() {
		PackedCollection series = pack(7.0, 5.0, 12.0, 13.0, 11.0, 14.0, 9.0, 12.0, 3.0, 12.0);
		log(String.valueOf(series.traverse(0).getCountLong() + " series"));

		Producer<PackedCollection> max = max(v(shape(10), 0));
		PackedCollection dest = new PackedCollection(2, 1);

		try {
			verboseLog(() ->
					max.get().into(dest.traverse(1)).evaluate(series.traverse(0)));
		} catch (IllegalArgumentException e) {
			// Expected due to mixmatch of output and operation count
			return;
		}

		// If this was permitted, it should perhaps repeat the
		// result for every position in the output
		log(dest.toArrayString(0, 2));
		assertEquals(14, dest.toDouble(0));
		assertEquals(14, dest.toDouble(1));
	}

	/**
	 * Tests greater-than comparison using max value.
	 */
	@Test(timeout = 30000)
	public void greaterThanMax() {
		PackedCollection series = pack(7.0, 5.0, 12.0, 13.0, 11.0, 14.0, 9.0, 12.0, 3.0, 12.0);
		log(String.valueOf(series.traverse(0).getCountLong() + " series"));

		PackedCollection dest = new PackedCollection(1);
		CollectionProducer max = cp(series.traverse(0)).max();
		CollectionProducer auto = max.greaterThan(c(0.0), c(0.8).divide(max), c(1.0));

		verboseLog(() -> {
			OperationList op = new OperationList("greaterThanMax");
			op.add(a(1, p(dest), auto));
			op.get().run();
		});

		log("Max = " + dest.toDouble(0));
		assertEquals(0.8 / 14, dest.toDouble(0));
	}

	/**
	 * Tests dynamic index projection.
	 */
	@Test(timeout = 30000)
	public void dynamicProjection() {
		PackedCollection in = pack(2.0, 6.0, 3.0, 1.0).reshape(2, 2).traverse(1);

		TraversalPolicy shape = shape(in).flatten(true);

		DynamicIndexProjectionProducerComputation c = new DynamicIndexProjectionProducerComputation(null, shape(2), (args, idx) -> {
			Expression<?> result = null;

			for (int i = 0; i < shape.getSize(); i++) {
				Expression<?> index = shape.index(idx, e(i));

				if (result == null) {
					result = index;
				} else {
					result = conditional(args[1].getValueAt(index)
									.greaterThan(args[1].getValueAt(result)),
							index, result);
				}
			}

			return result;
		}, p(in)
		);

		PackedCollection out = c.get().evaluate();
		print(2, 1, out);
		assertEquals(6.0, out.toDouble(0));
		assertEquals(3.0, out.toDouble(1));
	}

	/**
	 * Tests binary greater-than operation.
	 */
	@Test(timeout = 30000)
	public void binaryGreaterThan() {
		PackedCollection result = new PackedCollection(1);

		// Test: 5.0 > 3.0 should return 1.0
		a(1, p(result), c(5.0).greaterThan(c(3.0))).get().run();
		assertEquals(1.0, result.toDouble(0));

		// Test: 3.0 > 5.0 should return 0.0
		a(1, p(result), c(3.0).greaterThan(c(5.0))).get().run();
		assertEquals(0.0, result.toDouble(0));

		// Test: 5.0 > 5.0 should return 0.0
		a(1, p(result), c(5.0).greaterThan(c(5.0))).get().run();
		assertEquals(0.0, result.toDouble(0));
	}

	/**
	 * Tests binary greater-than-or-equal operation.
	 */
	@Test(timeout = 30000)
	public void binaryGreaterThanOrEqual() {
		PackedCollection result = new PackedCollection(1);

		// Test: 5.0 >= 3.0 should return 1.0
		a(1, p(result), c(5.0).greaterThanOrEqual(c(3.0))).get().run();
		assertEquals(1.0, result.toDouble(0));

		// Test: 5.0 >= 5.0 should return 1.0
		a(1, p(result), c(5.0).greaterThanOrEqual(c(5.0))).get().run();
		assertEquals(1.0, result.toDouble(0));

		// Test: 3.0 >= 5.0 should return 0.0
		a(1, p(result), c(3.0).greaterThanOrEqual(c(5.0))).get().run();
		assertEquals(0.0, result.toDouble(0));
	}

	/**
	 * Tests binary less-than operation.
	 */
	@Test(timeout = 30000)
	public void binaryLessThan() {
		PackedCollection result = new PackedCollection(1);

		// Test: 3.0 < 5.0 should return 1.0
		a(1, p(result), c(3.0).lessThan(c(5.0))).get().run();
		assertEquals(1.0, result.toDouble(0));

		// Test: 5.0 < 3.0 should return 0.0
		a(1, p(result), c(5.0).lessThan(c(3.0))).get().run();
		assertEquals(0.0, result.toDouble(0));

		// Test: 5.0 < 5.0 should return 0.0
		a(1, p(result), c(5.0).lessThan(c(5.0))).get().run();
		assertEquals(0.0, result.toDouble(0));
	}

	/**
	 * Tests binary less-than-or-equal operation.
	 */
	@Test(timeout = 30000)
	public void binaryLessThanOrEqual() {
		PackedCollection result = new PackedCollection(1);

		// Test: 3.0 <= 5.0 should return 1.0
		a(1, p(result), c(3.0).lessThanOrEqual(c(5.0))).get().run();
		assertEquals(1.0, result.toDouble(0));

		// Test: 5.0 <= 5.0 should return 1.0
		a(1, p(result), c(5.0).lessThanOrEqual(c(5.0))).get().run();
		assertEquals(1.0, result.toDouble(0));

		// Test: 5.0 <= 3.0 should return 0.0
		a(1, p(result), c(5.0).lessThanOrEqual(c(3.0))).get().run();
		assertEquals(0.0, result.toDouble(0));
	}

	/**
	 * Tests binary AND operation.
	 */
	@Test(timeout = 30000)
	public void binaryAnd() {
		PackedCollection result = new PackedCollection(1);

		// Test: 1.0 AND 1.0 = 1.0
		a(1, p(result), and(c(1.0), c(1.0))).get().run();
		assertEquals(1.0, result.toDouble(0));

		// Test: 1.0 AND 0.0 = 0.0
		a(1, p(result), and(c(1.0), c(0.0))).get().run();
		assertEquals(0.0, result.toDouble(0));

		// Test: 0.0 AND 1.0 = 0.0
		a(1, p(result), and(c(0.0), c(1.0))).get().run();
		assertEquals(0.0, result.toDouble(0));

		// Test: 0.0 AND 0.0 = 0.0
		a(1, p(result), and(c(0.0), c(0.0))).get().run();
		assertEquals(0.0, result.toDouble(0));

		// Test: non-zero values treated as true: 5.0 AND 3.0 = 1.0
		a(1, p(result), and(c(5.0), c(3.0))).get().run();
		assertEquals(1.0, result.toDouble(0));

		// Test: 5.0 AND 0.0 = 0.0
		a(1, p(result), and(c(5.0), c(0.0))).get().run();
		assertEquals(0.0, result.toDouble(0));
	}

	/**
	 * Tests AND operation with custom true/false values.
	 */
	@Test(timeout = 30000)
	public void andWithCustomValues() {
		PackedCollection result = new PackedCollection(1);

		// Test: AND with custom true/false values
		// 1.0 AND 1.0 should return 100.0 (trueValue)
		CollectionProducer andOp = and(c(1.0), c(1.0), c(100.0), c(-1.0));
		a(1, p(result), andOp).get().run();
		assertEquals(100.0, result.toDouble(0));

		// 1.0 AND 0.0 should return -1.0 (falseValue)
		andOp = and(c(1.0), c(0.0), c(100.0), c(-1.0));
		a(1, p(result), andOp).get().run();
		assertEquals(-1.0, result.toDouble(0));
	}

	/**
	 * Tests chained AND conditions.
	 */
	@Test(timeout = 30000)
	public void chainedAndConditions() {
		PackedCollection result = new PackedCollection(1);

		// Complex: (5 > 3) AND (7 > 2) AND (10 < 20) should be true
		CollectionProducer cond1 = greaterThan(c(5.0), c(3.0));
		CollectionProducer cond2 = greaterThan(c(7.0), c(2.0));
		CollectionProducer cond3 = lessThan(c(10.0), c(20.0));

		// Chain the conditions: (cond1 AND cond2) AND cond3
		CollectionProducer chained = and(and(cond1, cond2), cond3, c(100.0), c(-1.0));

		a(1, p(result), chained).get().run();
		assertEquals(100.0, result.toDouble(0));

		// Test with one false condition: (5 > 3) AND (7 > 2) AND (10 > 20)
		cond3 = greaterThan(c(10.0), c(20.0));  // This is false
		chained = and(and(cond1, cond2), cond3, c(100.0), c(-1.0));

		a(1, p(result), chained).get().run();
		assertEquals(-1.0, result.toDouble(0));
	}

	/**
	 * A reshape wrapped around a kernel-backed (non-{@code Provider}) producer must evaluate
	 * to the same values as evaluating the underlying computation directly and re-viewing the
	 * result with the target shape. This exercises the
	 * {@link org.almostrealism.hardware.computations.HardwareEvaluable#setResultProcessor
	 * result processor} path that {@link org.almostrealism.collect.computations.ReshapeProducer#get()}
	 * installs for such an input, rather than the {@code Provider} fast path.
	 */
	@Test(timeout = 30000)
	public void reshapeOfComputedProducer() {
		int w = 2;
		int h = 3;

		PackedCollection a = new PackedCollection(shape(w * h)).randFill();
		PackedCollection b = new PackedCollection(shape(w * h)).randFill();

		CollectionProducer product = multiply(cp(a), cp(b));
		PackedCollection direct = product.get().evaluate();

		CollectionProducer reshaped = product.reshape(shape(w, h));
		PackedCollection out = reshaped.get().evaluate();

		Assert.assertEquals(shape(w, h), out.getShape());
		for (int x = 0; x < w; x++) {
			for (int y = 0; y < h; y++) {
				assertEquals(direct.toDouble(x * h + y), out.valueAt(x, y));
			}
		}
	}
}
