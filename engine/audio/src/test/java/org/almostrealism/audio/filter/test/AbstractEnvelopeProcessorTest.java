/*
 * Copyright 2025 Michael Murray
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

import org.almostrealism.audio.filter.FilterEnvelopeProcessor;
import org.almostrealism.audio.filter.MultiOrderFilterEnvelopeProcessor;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the behavior shared through {@link org.almostrealism.audio.filter.AbstractEnvelopeProcessor}
 * by both {@link FilterEnvelopeProcessor} and {@link MultiOrderFilterEnvelopeProcessor}: that the
 * ADSR setters write into the parameter collections the compiled envelope reads, so a processor's
 * output is deterministic for a given configuration and responds when the configuration changes.
 *
 * <p>Each case drives a high-frequency (alternating) input through a fresh processor so the
 * envelope-controlled cutoff has an audible effect, then checks (a) that an identically configured
 * processor produces an identical result and (b) that changing the sustain level changes the
 * result. If the extraction of the shared parameter block had broken the setter-to-envelope wiring,
 * one of these properties would fail.</p>
 */
public class AbstractEnvelopeProcessorTest extends TestSuiteBase {
	/** Sample rate used for the compact buffers in these tests. */
	private static final int SAMPLE_RATE = 8000;

	/** Maximum duration (seconds) sizing the processors' internal buffers. */
	private static final double MAX_SECONDS = 0.05;

	/** Number of input frames processed per case. */
	private static final int FRAMES = 64;

	/**
	 * Builds a deterministic high-frequency input that alternates between {@code +1} and {@code -1}.
	 *
	 * @return an {@link #FRAMES}-element collection of alternating samples
	 */
	private PackedCollection alternatingInput() {
		double[] samples = new double[FRAMES];
		for (int i = 0; i < FRAMES; i++) {
			samples[i] = (i % 2 == 0) ? 1.0 : -1.0;
		}
		return PackedCollection.of(samples);
	}

	/**
	 * Returns the largest absolute per-sample difference between two outputs.
	 *
	 * @param a first output
	 * @param b second output
	 * @return the maximum absolute difference over all {@link #FRAMES} samples
	 */
	private double maxAbsDifference(PackedCollection a, PackedCollection b) {
		double max = 0.0;
		for (int i = 0; i < FRAMES; i++) {
			max = Math.max(max, Math.abs(a.toDouble(i) - b.toDouble(i)));
		}
		return max;
	}

	/**
	 * Processes the input through a freshly configured {@link MultiOrderFilterEnvelopeProcessor}.
	 *
	 * @param input   input samples
	 * @param sustain sustain level to configure
	 * @return the filtered output
	 */
	private PackedCollection runMultiOrder(PackedCollection input, double sustain) {
		MultiOrderFilterEnvelopeProcessor processor =
				new MultiOrderFilterEnvelopeProcessor(SAMPLE_RATE, MAX_SECONDS);
		processor.setDuration(MAX_SECONDS);
		processor.setAttack(0.001);
		processor.setDecay(0.001);
		processor.setSustain(sustain);
		processor.setRelease(0.01);

		PackedCollection output = new PackedCollection(FRAMES);
		processor.process(input, output);
		processor.destroy();
		return output;
	}

	/**
	 * Processes the input through a freshly configured {@link FilterEnvelopeProcessor}.
	 *
	 * @param input   input samples
	 * @param sustain sustain level to configure
	 * @return the filtered output
	 */
	private PackedCollection runFilterEnvelope(PackedCollection input, double sustain) {
		FilterEnvelopeProcessor processor = new FilterEnvelopeProcessor(SAMPLE_RATE, MAX_SECONDS);
		processor.setDuration(MAX_SECONDS);
		processor.setAttack(0.001);
		processor.setDecay(0.001);
		processor.setSustain(sustain);
		processor.setRelease(0.01);

		PackedCollection output = new PackedCollection(FRAMES);
		processor.process(input, output);
		return output;
	}

	/**
	 * Verifies that {@link MultiOrderFilterEnvelopeProcessor} is deterministic for a fixed
	 * configuration and that changing the sustain level changes its output.
	 */
	@Test(timeout = 180000)
	public void multiOrderSettersDriveEnvelope() {
		PackedCollection input = alternatingInput();

		PackedCollection sustainHigh = runMultiOrder(input, 0.7);
		PackedCollection sustainHighAgain = runMultiOrder(input, 0.7);
		PackedCollection sustainLow = runMultiOrder(input, 0.1);

		Assert.assertEquals("Identical ADSR configuration must be deterministic",
				0.0, maxAbsDifference(sustainHigh, sustainHighAgain), 1e-9);
		Assert.assertTrue("Changing sustain must change the output",
				maxAbsDifference(sustainHigh, sustainLow) > 1e-6);
	}

	/**
	 * Verifies that {@link FilterEnvelopeProcessor} is deterministic for a fixed configuration
	 * and that changing the sustain level changes its output.
	 */
	@Test(timeout = 180000)
	public void filterEnvelopeSettersDriveEnvelope() {
		PackedCollection input = alternatingInput();

		PackedCollection sustainHigh = runFilterEnvelope(input, 0.7);
		PackedCollection sustainHighAgain = runFilterEnvelope(input, 0.7);
		PackedCollection sustainLow = runFilterEnvelope(input, 0.1);

		Assert.assertEquals("Identical ADSR configuration must be deterministic",
				0.0, maxAbsDifference(sustainHigh, sustainHighAgain), 1e-9);
		Assert.assertTrue("Changing sustain must change the output",
				maxAbsDifference(sustainHigh, sustainLow) > 1e-6);
	}
}
