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

package org.almostrealism.audio;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests that {@link BatchedEnvelopeCurveFactory} gives every note of a batch the curve it gives
 * that note on its own, with {@code 41} samples per note: a single-precision device that applies
 * a division by {@code 41} as a multiplication by its rounded reciprocal would give the first
 * sample of a note the parameters and the time of the note before it. A batch of one note has no
 * row boundary to get wrong, so it is the reference.
 */
public class BatchedEnvelopeCurveFactoryTest extends TestSuiteBase {
	/** Notes per batch. */
	private static final int NOTES = 3;

	/** Samples per note, a length whose single-precision reciprocal is not exact. */
	private static final int LENGTH = 41;

	/** A sample rate low enough that each note's 41 samples span its whole envelope. */
	private static final int SAMPLE_RATE = 100;

	/** Every note's ADSR curve in a batch equals the curve of that note alone. */
	@Test(timeout = 120000)
	public void volumeOfNonPowerOfTwoNoteLength() {
		PackedCollection[] parameters = {
				pack(0.05, 0.10, 0.15),
				pack(0.08, 0.06, 0.04),
				pack(0.7, 0.5, 0.3),
				pack(0.1, 0.2, 0.05),
				pack(0.3, 0.25, 0.35),
				pack(3, 11, 29)
		};

		PackedCollection batched = new BatchedEnvelopeCurveFactory(NOTES, LENGTH, SAMPLE_RATE)
				.volume(parameters[0], parameters[1], parameters[2],
						parameters[3], parameters[4], parameters[5])
				.evaluate();

		for (int k = 0; k < NOTES; k++) {
			PackedCollection single = new BatchedEnvelopeCurveFactory(1, LENGTH, SAMPLE_RATE)
					.volume(note(parameters[0], k), note(parameters[1], k), note(parameters[2], k),
							note(parameters[3], k), note(parameters[4], k), note(parameters[5], k))
					.evaluate();

			for (int i = 0; i < LENGTH; i++) {
				Assert.assertEquals("note " + k + " sample " + i,
						single.toDouble(i), batched.toDouble(k * LENGTH + i), 1e-6);
			}
		}
	}

	/**
	 * Returns the value of one note from per-note parameter values.
	 *
	 * @param values the value of each note, shape {@code [NOTES]}
	 * @param k      the note to select
	 * @return the value of note {@code k}, shape {@code [1]}
	 */
	private PackedCollection note(PackedCollection values, int k) {
		return subset(shape(1), cp(values), k).evaluate();
	}
}
