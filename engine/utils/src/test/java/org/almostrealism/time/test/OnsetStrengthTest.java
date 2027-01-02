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

package org.almostrealism.time.test;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.SignalTooShortException;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import static org.junit.Assert.fail;

/**
 * Tests for {@link TemporalFeatures#onsetStrength}: the log-mel spectral flux envelope peaks at a
 * synthetic note onset and is negligible during steady state.
 */
public class OnsetStrengthTest extends TestSuiteBase implements TemporalFeatures, TestFeatures {

	/** The STFT and window size. */
	private static final int FFT_SIZE = 512;
	/** The hop between frame centers, in samples. */
	private static final int HOP = 128;
	/** The sample rate of the synthetic signals, in Hz. */
	private static final int SAMPLE_RATE = 16000;
	/** The number of mel bands the flux is summed over. */
	private static final int MEL_BANDS = 20;

	/**
	 * A tone that switches on halfway through produces a sharp flux peak at the onset frame and
	 * almost no flux where the signal is steady.
	 */
	@Test(timeout = 120000)
	public void fluxPeaksAtTheOnset() {
		int length = 4096;
		int onsetSample = 2048;
		int onsetFrame = onsetSample / HOP;

		double frequency = 440.0;
		// a tone that switches on at onsetSample: sin(...) gated by a step mask, built in the graph
		CollectionProducer tone = sin(integers(0, length).multiply(c(2 * Math.PI * frequency / SAMPLE_RATE)));
		CollectionProducer mask = greaterThan(integers(0, length), c((double) (onsetSample - 1)),
				c(1.0), c(0.0));
		CollectionProducer signal = tone.multiply(mask);

		PackedCollection envelope = onsetStrength(FFT_SIZE, HOP, SAMPLE_RATE, MEL_BANDS,
				50, 8000, signal).evaluate();
		int frames = envelope.getShape().getTotalSize();

		int peak = 0;
		for (int t = 1; t < frames; t++) {
			if (envelope.toDouble(t) > envelope.toDouble(peak)) peak = t;
		}

		// envelope[t] is the flux into spectrogram frame t + 1, so the onset frame appears at peak + 1
		assertTrue("onset flux should peak near the onset frame, peaked at " + peak,
				Math.abs((peak + 1) - onsetFrame) <= 2);

		// a frame well inside the steady tone carries far less flux than the onset
		int steadyFrame = onsetFrame + 8;
		assertTrue("steady-state flux should be far below the onset peak",
				envelope.toDouble(steadyFrame) < 0.2 * envelope.toDouble(peak));
	}

	/** A signal shorter than one hop yields fewer than two frames, which is rejected rather than empty. */
	@Test(timeout = 60000)
	public void rejectsASignalShorterThanOneHop() {
		try {
			onsetStrength(FFT_SIZE, HOP, SAMPLE_RATE, MEL_BANDS, 50, 8000,
					cp(new PackedCollection(shape(HOP - 1))));
			fail("onsetStrength should reject a signal that produces fewer than two frames");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * The refusal of a signal shorter than one hop is a {@link SignalTooShortException}, the same
	 * type every other too-short-signal refusal in {@link TemporalFeatures} uses.
	 */
	@Test(timeout = 60000)
	public void rejectsASignalShorterThanOneHopAsSignalTooShort() {
		Assert.assertThrows("onsetStrength should reject a signal that produces fewer than two frames",
				SignalTooShortException.class, () -> onsetStrength(FFT_SIZE, HOP, SAMPLE_RATE, MEL_BANDS,
						50, 8000, cp(new PackedCollection(shape(HOP - 1)))));
	}

	/**
	 * {@link TemporalFeatures#spectralFlux} of a small spectrogram is, for each frame after the
	 * first, the sum over the bands of the rise from the previous frame, with falls counted as zero.
	 */
	@Test(timeout = 60000)
	public void spectralFluxSumsRectifiedRises() {
		PackedCollection spectrogram = pack(
				1.0, 2.0, 3.0,
				2.0, 1.0, 5.0,
				2.0, 1.0, 5.0,
				0.0, 4.0, 4.5).reshape(shape(4, 3));

		PackedCollection flux = spectralFlux(cp(spectrogram)).evaluate();
		assertEquals(3, flux.getShape().getTotalSize());
		assertEquals(3.0, flux.toDouble(0), 1e-6);
		assertEquals(0.0, flux.toDouble(1), 1e-6);
		assertEquals(3.0, flux.toDouble(2), 1e-6);
	}

	/** Pure silence has no onsets: the flux envelope is identically zero. */
	@Test(timeout = 120000)
	public void silenceHasNoOnsets() {
		PackedCollection envelope = onsetStrength(FFT_SIZE, HOP, SAMPLE_RATE, MEL_BANDS,
				50, 8000, cp(new PackedCollection(shape(4096)))).evaluate();
		for (int t = 0; t < envelope.getShape().getTotalSize(); t++) {
			assertEquals("frame " + t, 0.0, envelope.toDouble(t), 1e-6);
		}
	}
}
