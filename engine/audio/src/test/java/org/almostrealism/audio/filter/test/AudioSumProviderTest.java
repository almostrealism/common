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

package org.almostrealism.audio.filter.test;

import io.almostrealism.streams.Semaphore;
import org.almostrealism.audio.filter.AudioSumProvider;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.stream.IntStream;

/**
 * Verifies that {@link AudioSumProvider} performs its in-place sum and volume
 * operations correctly in both sequential (repeated) and parallel (kernel) modes.
 *
 * <p>The sequential mode exercises {@code toRepeated()}, whose adapter previously
 * zeroed output element 0 before the loop started. Because {@link AudioSumProvider}
 * evaluates in place (the destination buffer is also the first operand), that
 * zeroing clobbered frame 0 of the input before the loop read it, so frame 0 came
 * out {@code 0.0}. These tests pin a non-zero value into frame 0 so the defect
 * surfaces as a mismatch there.
 */
public class AudioSumProviderTest extends TestSuiteBase {

	/** Number of frames in the synthetic buffers. */
	private static final int LEN = 8;

	/**
	 * Sequential mode: both the sum and the volume scaling must preserve frame 0.
	 */
	@Test(timeout = 120000)
	public void sequentialSumAndVolume() {
		verifySumAndVolume(new AudioSumProvider(false));
	}

	/**
	 * Parallel (kernel) mode: the same results, through the non-repeated path.
	 */
	@Test(timeout = 120000)
	public void parallelSumAndVolume() {
		verifySumAndVolume(new AudioSumProvider(true));
	}

	/**
	 * Sequential mode: additions submitted in a chain, each ordered after the one before it,
	 * and waited for once, give exactly the result of waiting for each.
	 */
	@Test(timeout = 120000)
	public void sequentialChainedSums() {
		verifyChainedSums(new AudioSumProvider(false));
	}

	/**
	 * Parallel (kernel) mode: the same chained additions, through the non-repeated path.
	 */
	@Test(timeout = 120000)
	public void parallelChainedSums() {
		verifyChainedSums(new AudioSumProvider(true));
	}

	/**
	 * Submits several rounds of additions into overlapping ranges of one destination, each
	 * chained on the completion of the addition before it, waits once for the last, and asserts
	 * every frame. Overlapping in-place additions lose an update unless each one runs after the
	 * one it is chained on, so the final values show whether the chain was honored.
	 *
	 * @param provider the provider under test
	 */
	private void verifyChainedSums(AudioSumProvider provider) {
		int rounds = 3;
		PackedCollection dest = new PackedCollection(2 * LEN);
		dest.clear();
		PackedCollection ones = new PackedCollection(LEN).fill(1.0);
		PackedCollection twos = new PackedCollection(LEN).fill(2.0);
		PackedCollection fours = new PackedCollection(LEN).fill(4.0);
		int half = LEN / 2;

		Semaphore pending = null;
		for (int r = 0; r < rounds; r++) {
			pending = provider.sum(dest.range(shape(LEN), 0), ones, pending);
			pending = provider.sum(dest.range(shape(LEN), half), twos, pending);
			pending = provider.sum(dest.range(shape(LEN), LEN), fours, pending);
		}

		if (pending != null) pending.waitFor();

		IntStream.range(0, 2 * LEN).forEach(i -> {
			double expected = (i < LEN ? 1.0 : 0.0)
					+ (i >= half && i < half + LEN ? 2.0 : 0.0)
					+ (i >= LEN ? 4.0 : 0.0);
			assertEquals("chained sum frame " + i, rounds * expected, dest.toDouble(i));
		});
	}

	/**
	 * Runs an in-place sum and an in-place volume scaling on fresh buffers whose
	 * frame 0 is non-zero, and asserts every frame (frame 0 in particular) holds
	 * the expected result.
	 *
	 * @param provider the provider under test
	 */
	private void verifySumAndVolume(AudioSumProvider provider) {
		PackedCollection dest = new PackedCollection(LEN).fill(1.0);
		PackedCollection in = new PackedCollection(LEN).fill(2.0);

		provider.sum(dest, in);

		IntStream.range(0, LEN).forEach(i ->
				assertEquals("sum frame " + i, 3.0, dest.toDouble(i)));

		PackedCollection scaled = new PackedCollection(LEN).fill(1.0);
		PackedCollection volume = new PackedCollection(1).fill(0.5);

		provider.adjustVolume(scaled, volume);

		IntStream.range(0, LEN).forEach(i ->
				assertEquals("volume frame " + i, 0.5, scaled.toDouble(i)));
	}
}
