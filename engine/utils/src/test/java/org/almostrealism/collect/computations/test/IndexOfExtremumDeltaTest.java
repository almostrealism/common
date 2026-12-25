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

package org.almostrealism.collect.computations.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.function.Function;

/**
 * Tests the direct derivative of the positions of extrema. A position is an integer that is
 * constant wherever the order of the input is strict, so its derivative with respect to the
 * input is zero almost everywhere: the full Jacobian and both reduced deltas of
 * {@code indexOfMax}, {@code indexOfMin} and {@code indicesOfMax} are zeros of the shape the
 * delta has, for one position and for several.
 */
public class IndexOfExtremumDeltaTest extends TestSuiteBase {

	/** The number of values searched. */
	private static final int SIZE = 6;

	/** Returns the values searched, with a strict order and the maximum away from both ends. */
	private PackedCollection values() {
		return pack(0.3, -1.2, 2.5, 0.7, 1.9, -0.4);
	}

	/** Evaluates every delta of the given position function and checks each is zero. */
	private void assertZeroDeltas(Function<CollectionProducer, CollectionProducer> positions) {
		PackedCollection input = values();
		CollectionProducer x = cp(input);
		CollectionProducer out = positions.apply(x);
		TraversalPolicy outShape = out.getShape();
		int n = SIZE;

		PackedCollection jacobian = out.delta(x).evaluate();
		assertEquals(outShape.getTotalSize() * n, jacobian.getShape().getTotalSize());
		assertAllZero(jacobian);

		CollectionProducer gradient = integers(1, outShape.getTotalSize() + 1).reshape(outShape);
		PackedCollection vjp = out.delta(x, ReduceAxis.OUT, gradient).evaluate();
		assertEquals(n, vjp.getShape().getTotalSize());
		assertAllZero(vjp);

		CollectionProducer tangent = integers(1, n + 1).reshape(shape(n));
		PackedCollection jvp = out.delta(x, ReduceAxis.IN, tangent).evaluate();
		assertEquals(outShape.getTotalSize(), jvp.getShape().getTotalSize());
		assertAllZero(jvp);
	}

	/** Asserts that every element of the collection is exactly zero. */
	private void assertAllZero(PackedCollection values) {
		for (int i = 0; i < values.getShape().getTotalSize(); i++) {
			assertEquals(0.0, values.toDouble(i));
		}
	}

	/** The position of the maximum has a zero derivative. */
	@Test(timeout = 120000)
	public void indexOfMaxHasZeroDelta() {
		assertZeroDeltas(this::indexOfMax);
	}

	/** The position of the minimum has a zero derivative. */
	@Test(timeout = 120000)
	public void indexOfMinHasZeroDelta() {
		assertZeroDeltas(this::indexOfMin);
	}

	/** One largest position, which is the position of the maximum, has a zero derivative. */
	@Test(timeout = 120000)
	public void singleIndexOfMaxHasZeroDelta() {
		assertZeroDeltas(x -> indicesOfMax(x, 1));
	}

	/** Several largest positions have a zero derivative. */
	@Test(timeout = 120000)
	public void severalIndicesOfMaxHaveZeroDelta() {
		assertZeroDeltas(x -> indicesOfMax(x, 3));
	}

	/** The positions of the maximum of each row of a matrix have a zero derivative. */
	@Test(timeout = 120000)
	public void rowIndexOfMaxHasZeroDelta() {
		PackedCollection input = values().reshape(shape(2, 3));
		CollectionProducer x = cp(input);
		CollectionProducer out = indexOfMax(x.traverse(1));

		PackedCollection jacobian = out.delta(x).evaluate();
		assertEquals(2 * 6, jacobian.getShape().getTotalSize());
		assertAllZero(jacobian);

		CollectionProducer gradient = integers(1, 3).reshape(out.getShape());
		PackedCollection vjp = out.delta(x, ReduceAxis.OUT, gradient).evaluate();
		assertEquals(6, vjp.getShape().getTotalSize());
		assertAllZero(vjp);
	}
}
