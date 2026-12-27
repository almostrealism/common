/*
 * Copyright 2022 Michael Murray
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

package org.almostrealism.time.computations.test;

import io.almostrealism.expression.Sum;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.computations.Interpolate;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Arrays;

/**
 * Tests for interpolation operations.
 */
public class InterpolateTest extends TestSuiteBase {
	/**
	 * Tests interpolating between two series.
	 */
	@Test(timeout = 10000)
	public void interpolateTwoSeries() {
		PackedCollection series = pack(
				7.0, 5.0, 12.0, 13.0, 16.0, 14.0, 9.0, 12.0, 3.0, 12.0,
				12.0, 3.0, 12.0, 10.0, 14.0, 16.0, 13.0, 12.0, 5.0, 7.0)
				.reshape(shape(2, 10));
		log(String.valueOf(series.traverse(1).getCountLong() + " series"));

		PackedCollection cursors = pack(5.5, 3.5).reshape(shape(2, 1));
		log(String.valueOf(cursors.traverse(1).getCountLong() + " cursors"));

		PackedCollection rate = new PackedCollection(2, 1).fill(1.0);

		Interpolate interpolate = new Interpolate(
				v(shape(-1, 10), 0),
				v(shape(-1), 1),
				v(shape(1), 2),
				v -> Sum.of(v, e(1.0)),
				v -> Sum.of(v, e(-1.0)));
		PackedCollection dest = interpolate.get().evaluate(series.traverse(1), cursors.traverse(1), rate.traverse(1));

		log(Arrays.toString(dest.toArray(0, 2)));
		assertEquals(15, dest.toArray(0, 1)[0]);
		assertEquals(11, dest.toArray(1, 1)[0]);
	}

	/**
	 * Tests interpolate kernel pass-through.
	 */
	@Test(timeout = 10000)
	public void interpolateKernelPassThrough() {
		PackedCollection series = pack(7.0, 5.0, 12.0, 13.0, 16.0, 14.0, 9.0, 12.0, 3.0, 12.0);
		log(String.valueOf(series.traverse(0).getCountLong() + " series"));

		PackedCollection cursors = pack(5.5, 6.5).reshape(shape(2, 1));
		log(String.valueOf(cursors.traverse(1).getCountLong() + " cursors"));

		PackedCollection rate = new PackedCollection(2, 1).fill(1.0);

		Interpolate interpolate = new Interpolate(
				v(shape(10), 0),
				v(shape(-1), 1),
				v(shape(1), 2));
		PackedCollection dest = new PackedCollection(2, 1);
		interpolate.get().into(dest.traverse(1))
				.evaluate(series.traverse(0), cursors.traverse(1), rate.traverse(1));

		log(Arrays.toString(dest.toArray(0, 2)));
		assertEquals(11.5, dest.toArray(0, 1)[0]);
		assertEquals(10.5, dest.toArray(1, 1)[0]);
	}

	/**
	 * Tests interpolate kernel computation.
	 */
	@Test(timeout = 10000)
	public void interpolateKernel() {
		PackedCollection series = pack(7.0, 5.0, 12.0, 13.0, 16.0, 14.0, 9.0, 12.0, 3.0, 12.0);
		log(series.traverse(0).getCountLong() + " series");

		PackedCollection cursors = pack(5.5, 6.5).reshape(shape(2, 1));
		log(cursors.traverse(1).getCountLong() + " cursors");

		PackedCollection rate = new PackedCollection(2, 1).fill(1.0);

		Interpolate interpolate = new Interpolate(cp(series), traverse(1, cp(cursors)), cp(rate));
		PackedCollection dest = interpolate.get().evaluate();
		dest.print();

		assertEquals(11.5, dest.toDouble(0));
		assertEquals(10.5, dest.toDouble(1));
	}

	/**
	 * Tests that interpolation produces the same result when evaluated through the
	 * optimizing {@link io.almostrealism.relation.Producer#evaluate(Object...)} entry
	 * point as through the unoptimized {@code get().evaluate()} path. Because
	 * {@code evaluate()} now routes through {@code Process.optimized(this).get()}, this
	 * exercises the regeneration path of a multi-input {@link Interpolate} computation.
	 */
	@Test(timeout = 10000)
	public void interpolateKernelOptimized() {
		PackedCollection series = pack(7.0, 5.0, 12.0, 13.0, 16.0, 14.0, 9.0, 12.0, 3.0, 12.0);
		PackedCollection cursors = pack(5.5, 6.5).reshape(shape(2, 1));
		PackedCollection rate = new PackedCollection(2, 1).fill(1.0);

		Interpolate interpolate = new Interpolate(cp(series), traverse(1, cp(cursors)), cp(rate));
		PackedCollection dest = interpolate.evaluate();
		dest.print();

		assertEquals(11.5, dest.toDouble(0));
		assertEquals(10.5, dest.toDouble(1));
	}

	/**
	 * Tests interpolate pass-through with explicit shape.
	 */
	@Test(timeout = 10000)
	public void interpolatePassThroughWithShape() {
		PackedCollection series = pack(7.0, 5.0, 12.0, 13.0, 16.0, 14.0, 9.0, 12.0, 3.0, 12.0);

		PackedCollection cursor = pack(5.5);

		PackedCollection rate = pack(1.0);

		Interpolate interpolate = new Interpolate(
				v(shape(10), 0),
				v(shape(1), 1),
				v(shape(1), 2),
				v -> Sum.of(v, e(1.0)),
				v -> Sum.of(v, e(-1.0)));
		PackedCollection dest = interpolate.get().evaluate(series, cursor, rate);

		log(Arrays.toString(dest.toArray(0, 1)));
		assertEquals(15, dest.toArray(0, 1)[0]);
	}

	/**
	 * Tests interpolate pass-through without explicit shape.
	 */
	@Test(timeout = 10000)
	public void interpolatePassThroughWithoutShape() {
		PackedCollection series = pack(7.0, 5.0, 12.0, 13.0, 16.0, 14.0, 9.0, 12.0, 3.0, 12.0);

		PackedCollection cursor = pack(3.5, 2.5, 4.5, 5.5).reshape(shape(4, 1));

		PackedCollection rate = new PackedCollection(2);
		rate.setMem(0, 1.0);

		Interpolate interpolate = new Interpolate(
				v(shape(1), 0),
				v(shape(-1), 1),
				v(shape(1), 2),
				v -> Sum.of(v, e(1.0)),
				v -> Sum.of(v, e(-1.0)));
		PackedCollection dest = new PackedCollection(shape(4, 1));

		Evaluable<?> eval = interpolate.get();
		eval.into(dest.traverse(1)).evaluate(series.traverse(0), cursor.traverse(1), rate.traverse(0));

		dest.print();
		assertEquals(12.5, dest.toDouble(0));
		assertEquals(15, dest.toDouble(3));

		rate.setMem(0, 2.0);
		eval.into(dest.traverse(1)).evaluate(series.traverse(0), cursor.traverse(1), rate.traverse(0));

		dest.print();
		assertEquals(9.0, dest.toDouble(0));
		assertEquals(16.0, dest.toDouble(1));

		// When the rate is 2.0, the final sample is beyond the end of the series,
		// so it should be 0.0
		if (!skipKnownIssues) {
			assertEquals(0.0, dest.toDouble(3));
		}
	}

	/**
	 * A position inside the final interval of the series has a left sample but no
	 * right one. The series reads as zero-padded there, so the result is a blend
	 * toward zero rather than whatever memory follows the buffer, and a position
	 * at or past the end yields zero. Every evaluation must agree on this, which
	 * is what a resample of the last frame of a note relies on.
	 */
	@Test(timeout = 10000)
	public void interpolateFinalIntervalIsZeroPadded() {
		PackedCollection series = pack(2.0, 4.0, 6.0, 8.0);
		PackedCollection cursors = pack(2.5, 3.5, 4.0, 5.5).reshape(shape(4, 1));
		PackedCollection rate = new PackedCollection(4, 1).fill(1.0);

		Interpolate interpolate = new Interpolate(cp(series), traverse(1, cp(cursors)), cp(rate));
		Evaluable<PackedCollection> eval = interpolate.get();

		PackedCollection first = eval.evaluate();
		PackedCollection second = eval.evaluate();

		assertEquals(7.0, first.toDouble(0));
		assertEquals(4.0, first.toDouble(1));
		assertEquals(0.0, first.toDouble(2));
		assertEquals(0.0, first.toDouble(3));

		for (int i = 0; i < 4; i++) {
			assertEquals(first.toDouble(i), second.toDouble(i));
		}
	}

	/**
	 * A position inside the first interval of the series is bracketed by its first two samples,
	 * as any other interval is by its own, and a position before the series yields zero. A
	 * resample at a rate below one reads its opening frames from this interval.
	 */
	@Test(timeout = 10000)
	public void interpolateFirstInterval() {
		PackedCollection series = pack(2.0, 4.0, 8.0, 16.0);
		PackedCollection cursors = pack(0.0, 0.25, 0.75, 1.0, 1.5, -0.5, -3.0).reshape(shape(7, 1));

		PackedCollection result = new Interpolate(
				cp(series), traverse(1, cp(cursors)), c(1.0)).get().evaluate();
		double[] expected = { 2.0, 2.5, 3.5, 4.0, 6.0, 0.0, 0.0 };
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], result.toDouble(i));
		}

		// At rate 0.5 the output frames 0..4 read positions 0, 0.5, 1, 1.5 and 2
		PackedCollection frames = pack(0.0, 1.0, 2.0, 3.0, 4.0).reshape(shape(5, 1));
		PackedCollection slowed = new Interpolate(
				cp(series), traverse(1, cp(frames)), c(0.5)).get().evaluate();
		double[] expectedSlowed = { 2.0, 3.0, 4.0, 6.0, 8.0 };
		for (int i = 0; i < expectedSlowed.length; i++) {
			assertEquals(expectedSlowed[i], slowed.toDouble(i));
		}
	}

	/**
	 * A position and a rate that are computed within the kernel, rather than read from a buffer,
	 * give every output element its own value on every evaluation. The one element of the rate is
	 * shared by all kernel instances, so enough of them run here to occupy every thread.
	 */
	@Test(timeout = 30000)
	public void interpolateComputedPositionAndRate() {
		int frames = 512;
		PackedCollection series = integers(0, frames).multiply(c(3.0)).evaluate();
		PackedCollection scale = pack(0.5);

		Evaluable<PackedCollection> eval = new Interpolate(
				cp(series),
				traverse(1, integers(0, frames).multiply(cp(scale)).reshape(shape(frames, 1))),
				cp(scale).multiply(c(1.0))).get();

		for (int pass = 0; pass < 10; pass++) {
			PackedCollection result = eval.evaluate();
			for (int i = 0; i < frames; i++) {
				assertEquals(3.0 * 0.25 * i, result.toDouble(i));
			}
		}
	}
}
