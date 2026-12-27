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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionCreationFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests that {@link CollectionCreationFeatures#gridIndex(TraversalPolicy, int)} gives every element
 * its exact position along an axis at the sizes where recovering that position from a flat index
 * in floating point first goes wrong: a length whose rounded reciprocal is not exact ({@code 41}
 * and {@code 47} in single precision, {@code 49} in double precision), and a shape of more than
 * the {@code 2^24} integers single precision represents exactly.
 */
public class IndicesPositionTest extends TestSuiteBase {

	/**
	 * Every element of a matrix whose rows have a length with an inexact reciprocal holds its own
	 * row and column.
	 */
	@Test(timeout = 60000)
	public void rowsOfNonPowerOfTwoLength() {
		for (int length : new int[] { 41, 47, 49 }) {
			assertPositions(shape(length + 3, length));
		}
	}

	/** Every element of a three-dimensional shape holds its own position along each axis. */
	@Test(timeout = 60000)
	public void positionsAlongEveryAxisOfThreeDimensions() {
		assertPositions(shape(5, 41, 49));
		assertPositions(shape(47, 1, 3));
	}

	/**
	 * Every element of a {@code 4097 x 4097} matrix, whose flat indices pass {@code 2^24}, holds its
	 * own row and column.
	 */
	@Test(timeout = 300000)
	public void rowsPastSinglePrecisionIntegers() {
		assertPositions(shape(4097, 4097));
	}

	/**
	 * A position divided by a floating-point constant with an integer value is divided exactly,
	 * not truncated: along the middle axis of a three-dimensional shape the position is an
	 * arithmetic sequence with a granularity above one, which an integer division by {@code 2.0}
	 * would coarsen into the integer quotient.
	 */
	@Test(timeout = 60000)
	public void positionsDividedByFloatingPointConstant() {
		TraversalPolicy shape = shape(2, 3, 2);
		int total = shape.getTotalSize();

		for (int axis = 0; axis < shape.getDimensions(); axis++) {
			for (double divisor : new double[] { 2.0, 3.0, 4.0 }) {
				double[] values = gridIndex(shape, axis).divide(c(divisor)).evaluate().toArray(0, total);
				long inner = shape.sizeLong(axis) / shape.length(axis);

				for (int i = 0; i < total; i++) {
					double expected = ((i / inner) % shape.length(axis)) / divisor;
					Assert.assertEquals(shape + " axis " + axis + " / " + divisor + " element " + i,
							expected, values[i], 1e-6);
				}
			}
		}
	}

	/** An axis outside the shape is rejected. */
	@Test(timeout = 60000)
	public void axisOutsideTheShapeIsRejected() {
		for (int axis : new int[] { -1, 2 }) {
			try {
				gridIndex(shape(3, 4), axis);
				Assert.fail("Axis " + axis + " was accepted");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage().contains("is not an axis of"));
			}
		}
	}

	/**
	 * Asserts that, for every axis of {@code shape}, {@code gridIndex(shape, axis)} holds each
	 * element's position along that axis.
	 *
	 * @param shape the shape whose positions are checked
	 */
	private void assertPositions(TraversalPolicy shape) {
		int total = shape.getTotalSize();

		for (int axis = 0; axis < shape.getDimensions(); axis++) {
			PackedCollection positions = gridIndex(shape, axis).evaluate();
			Assert.assertEquals(total, positions.getShape().getTotalSize());

			double[] values = positions.toArray(0, total);
			long inner = shape.sizeLong(axis) / shape.length(axis);
			for (int i = 0; i < total; i++) {
				long expected = (i / inner) % shape.length(axis);
				if (values[i] != expected) {
					Assert.fail(shape + " axis " + axis + " element " + i + " holds " + values[i]
							+ ", not " + expected);
				}
			}

			positions.destroy();
		}
	}
}
