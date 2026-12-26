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

import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.GradientTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests of the windows {@code enumerate} takes along one axis, of any size and stride: the
 * positions each window holds, and a backward pass that adds up the gradient of every window a
 * position is in without forming a Jacobian. Windows that reach beyond either end of a collection
 * are those of the collection padded with zeros.
 */
public class SlidingWindowsTest extends TestSuiteBase implements GradientTestFeatures {
	/** Extent of the axis ahead of the windowed one. */
	private static final int ROWS = 2;
	/** Extent of the windowed axis. */
	private static final int LENGTH = 7;
	/** Extent of the axis after the windowed one. */
	private static final int WIDTH = 3;

	/** Windows that overlap, begin ahead of the collection and end past it. */
	@Test(timeout = 60000)
	public void overlappingWindowsWithLead() {
		assertPaddedWindows(4, 5, 2, 2);
	}

	/** Consecutive blocks, the last of which is filled with zeros. */
	@Test(timeout = 60000)
	public void blocks() {
		assertPaddedWindows(3, 3, 3, 0);
	}

	/** Windows whose size is not a multiple of the stride, with a lead that is not either. */
	@Test(timeout = 60000)
	public void unevenWindows() {
		assertPaddedWindows(3, 8, 3, 1);
	}

	/** A window wider than the whole collection on both sides. */
	@Test(timeout = 60000)
	public void windowWiderThanTheCollection() {
		assertPaddedWindows(2, 20, 4, 8);
	}

	/** Windows with positions between them, and after the last, that no window holds. */
	@Test(timeout = 60000)
	public void windowsWithGaps() {
		PackedCollection input = input();
		assertWindows(cp(input), cp(input).traverse(1).enumerate(1, 2, 3), 2, 2, 3, 0, false);
	}

	/** Overlapping windows that stop short of the end of the axis. */
	@Test(timeout = 60000)
	public void windowsThatLeaveATail() {
		PackedCollection input = input();
		assertWindows(cp(input), cp(input).traverse(1).enumerate(1, 4, 2), 2, 4, 2, 0, false);
	}

	/** Windows along an axis other than the first of the item, which are gathered ahead of it. */
	@Test(timeout = 60000)
	public void windowsAheadOfALeadingAxis() {
		PackedCollection input = input();
		assertWindows(cp(input), cp(input).traverse(0).enumerate(1, 3, 2), 3, 3, 2, 0, true);
	}

	/** A random {@code [ROWS, LENGTH, WIDTH]} collection. */
	private PackedCollection input() {
		return new PackedCollection(shape(ROWS, LENGTH, WIDTH)).randnFill();
	}

	/**
	 * Checks the windows of a random collection padded so that every window lies inside it.
	 *
	 * @param count  the number of windows
	 * @param size   the positions in each window
	 * @param stride the positions between the starts of consecutive windows
	 * @param lead   the positions of the first window ahead of the collection
	 */
	private void assertPaddedWindows(int count, int size, int stride, int lead) {
		CollectionProducer target = cp(input());
		CollectionProducer padded = pad(shape(ROWS, (count - 1) * stride + size, WIDTH), target, 0, lead, 0);
		assertWindows(target, padded.traverse(1).enumerate(1, size, stride), count, size, stride, lead, false);
	}

	/**
	 * Compares windows, and the gradient carried back through them, with values gathered on the
	 * host, and bounds the largest computation of the backward pass by the size of the windows with
	 * the zeros that align them.
	 *
	 * @param target       the {@code [ROWS, LENGTH, WIDTH]} collection
	 * @param windows      the windows of it
	 * @param count        the number of windows
	 * @param size         the positions in each window
	 * @param stride       the positions between the starts of consecutive windows
	 * @param lead         the positions of the first window ahead of the collection
	 * @param windowsFirst whether the windows are laid out ahead of the rows rather than in each
	 */
	private void assertWindows(CollectionProducer target, CollectionProducer windows,
							   int count, int size, int stride, int lead, boolean windowsFirst) {
		double[] in = target.evaluate().toArray();
		Assert.assertTrue("shape " + windows.getShape(), windows.getShape().equalsIgnoreAxis(
				windowsFirst ? shape(count, ROWS, size, WIDTH) : shape(ROWS, count, size, WIDTH)));

		PackedCollection weight = new PackedCollection(windows.getShape()).randnFill();
		double[] w = weight.toArray();
		double[] expected = new double[w.length];
		double[] gradient = new double[in.length];
		for (int i = 0; i < w.length; i++) {
			int outer = i / (size * WIDTH);
			int row = windowsFirst ? outer % ROWS : outer / count;
			int window = windowsFirst ? outer / ROWS : outer % count;
			int position = window * stride - lead + i / WIDTH % size;
			if (position < 0 || position >= LENGTH) continue;

			int source = (row * LENGTH + position) * WIDTH + i % WIDTH;
			expected[i] = in[source];
			gradient[source] += w[i];
		}

		Assert.assertArrayEquals(expected, windows.evaluate().toArray(), 1e-6);

		CollectionProducer delta = windows.delta(target, ReduceAxis.OUT, cp(weight));
		Assert.assertArrayEquals(gradient, delta.evaluate().toArray(), 1e-5);

		int pieces = (size + stride - 1) / stride;
		long bound = Math.max(in.length, (long) ROWS * WIDTH * stride * pieces * (count + pieces));
		long largest = largestComputation(delta);
		Assert.assertTrue("largest=" + largest + " bound=" + bound, largest <= bound);
		Assert.assertTrue("bound=" + bound + " admits a Jacobian", bound < (long) w.length * in.length);
	}
}
