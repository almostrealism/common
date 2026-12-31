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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins {@link org.almostrealism.collect.ComparisonFeatures#scaleToPeak}, the peak
 * scaling shared by the audio normalization steps: normalizing a signal to a target
 * peak, limiting only a signal that is too loud, leaving silence untouched, and
 * compiling at a realistic length both when evaluated to a fresh collection and when
 * written back in place.
 */
public class ScaleToPeakTests extends TestSuiteBase {
	/** Length of the buffers used to exercise realistic-length compilation. */
	private static final int LONG_LENGTH = 2 * 44100;

	/**
	 * Builds a buffer that rises linearly from {@code peak * (2 / length - 1)} to
	 * {@code peak}, so it holds negative and positive values and its largest
	 * magnitude, {@code peak}, is at the final element.
	 *
	 * @param length the number of elements
	 * @param peak   the largest absolute value
	 * @return the buffer
	 */
	private PackedCollection ramp(int length, double peak) {
		return integers(0, length).add(c(1.0)).multiply(c(2.0 * peak / length)).subtract(c(peak))
				.evaluate().reshape(shape(length));
	}

	/**
	 * Asserts that every element of {@code actual} equals the matching element of
	 * {@code input} multiplied by {@code factor}.
	 *
	 * @param input  the unscaled buffer
	 * @param factor the expected scale
	 * @param actual the scaled buffer
	 */
	private static void assertScaled(PackedCollection input, double factor, PackedCollection actual) {
		Assert.assertEquals(input.getMemLength(), actual.getMemLength());
		for (int i = 0; i < input.getMemLength(); i++) {
			Assert.assertEquals("Element " + i, input.toDouble(i) * factor, actual.toDouble(i), 1e-6);
		}
	}

	/**
	 * With a threshold near zero, a quiet signal is scaled up and a loud one down so
	 * that each reaches the target peak.
	 */
	@Test(timeout = 60000)
	public void nonSilentSignalIsNormalizedToTarget() {
		PackedCollection quiet = ramp(8, 0.3);
		PackedCollection loud = ramp(8, 3.0);

		assertScaled(quiet, 0.9 / 0.3, scaleToPeak(cp(quiet), 1e-6, 0.9).evaluate());
		assertScaled(loud, 0.9 / 3.0, scaleToPeak(cp(loud), 1e-6, 0.9).evaluate());
	}

	/**
	 * With a threshold above the target, only a signal whose peak exceeds the
	 * threshold is scaled; a signal at or below it is returned unchanged.
	 */
	@Test(timeout = 60000)
	public void limitingAppliesOnlyAboveThreshold() {
		PackedCollection loud = ramp(8, 2.0);
		PackedCollection atThreshold = ramp(8, 1.0);
		PackedCollection quiet = ramp(8, 0.5);

		assertScaled(loud, 0.95 / 2.0, scaleToPeak(cp(loud), 1.0, 0.95).evaluate());
		assertScaled(atThreshold, 1.0, scaleToPeak(cp(atThreshold), 1.0, 0.95).evaluate());
		assertScaled(quiet, 1.0, scaleToPeak(cp(quiet), 1.0, 0.95).evaluate());
	}

	/**
	 * Silence has no peak to divide by: with a zero threshold it must stay silent
	 * rather than becoming non-finite.
	 */
	@Test(timeout = 60000)
	public void silenceIsUnchanged() {
		PackedCollection silence = new PackedCollection(8);

		PackedCollection result = scaleToPeak(cp(silence), 0.0, 1.0).evaluate();

		assertAllFinite("Silence produced a non-finite value", result);
		assertScaled(silence, 1.0, result);
	}

	/**
	 * The peak is the single largest magnitude over the whole collection even when the
	 * input carries a traversal axis that would otherwise split it into groups. The
	 * input is a ramp reshaped to {@code (2, 4)} and traversed at axis 1, so its two
	 * rows have different per-row peaks (1.5 and 2.0); every element must be scaled by
	 * the one whole-collection factor {@code target / 2.0}, not rescaled per row.
	 */
	@Test(timeout = 60000)
	public void traversedInputUsesWholeCollectionPeak() {
		PackedCollection input = ramp(8, 2.0);

		PackedCollection result = scaleToPeak(
				traverse(1, reshape(shape(2, 4), cp(input))), 1e-6, 0.9).evaluate();

		assertScaled(input, 0.9 / 2.0, result);
	}

	/**
	 * The result does not depend on the peak having a kernel of its own: a graph that is
	 * compiled without being optimized scales by the same factor.
	 */
	@Test(timeout = 60000)
	public void unoptimizedGraphHasTheSameValue() {
		PackedCollection input = ramp(8, 0.3);

		assertScaled(input, 0.9 / 0.3, scaleToPeak(cp(input), 1e-6, 0.9).get().evaluate());
	}

	/**
	 * A realistic-length buffer compiles and scales correctly when evaluated to a
	 * fresh collection through the optimizing path.
	 */
	@Test(timeout = 120000)
	public void realisticLengthEvaluatesToNewCollection() {
		PackedCollection input = ramp(LONG_LENGTH, 0.5);

		PackedCollection result = scaleToPeak(cp(input), 0.0, 1.0).evaluate();

		Assert.assertEquals(1.0, Math.abs(result.toDouble(LONG_LENGTH - 1)), 1e-6);
		Assert.assertEquals(2.0 * input.toDouble(LONG_LENGTH / 2), result.toDouble(LONG_LENGTH / 2), 1e-6);
	}

	/**
	 * A realistic-length buffer compiles and scales correctly when it is evaluated
	 * into a destination of its own, which leaves the input as it was.
	 */
	@Test(timeout = 120000)
	public void realisticLengthScalesToSeparateDestination() {
		PackedCollection data = ramp(LONG_LENGTH, 4.0);
		double middle = data.toDouble(LONG_LENGTH / 2);

		try (PackedCollection scaled = new PackedCollection(LONG_LENGTH)) {
			scaleToPeak(cp(data), 1.0, 0.95).into(scaled).evaluate();
			Assert.assertEquals(middle, data.toDouble(LONG_LENGTH / 2), 0.0);
			Assert.assertEquals(middle * 0.95 / 4.0, scaled.toDouble(LONG_LENGTH / 2), 1e-6);
		}
	}

	/**
	 * A realistic-length buffer compiles and scales correctly when the result is
	 * written back into the buffer it reads.
	 */
	@Test(timeout = 120000)
	public void realisticLengthScalesInPlace() {
		PackedCollection data = ramp(LONG_LENGTH, 4.0);
		double middle = data.toDouble(LONG_LENGTH / 2);

		scaleToPeak(cp(data), 1.0, 0.95).into(data).evaluate();

		Assert.assertEquals(0.95, Math.abs(data.toDouble(LONG_LENGTH - 1)), 1e-6);
		Assert.assertEquals(middle * 0.95 / 4.0, data.toDouble(LONG_LENGTH / 2), 1e-6);
	}

	/**
	 * Every element is scaled by the peak of the original buffer when the graph is written
	 * back into it without being optimized, so that each element computes the peak itself.
	 */
	@Test(timeout = 60000)
	public void unoptimizedGraphScalesInPlace() {
		PackedCollection data = ramp(8, 4.0);
		PackedCollection original = ramp(8, 4.0);

		scaleToPeak(cp(data), 1.0, 0.95).get().into(data).evaluate();
		assertScaled(original, 0.95 / 4.0, data);
	}
}
