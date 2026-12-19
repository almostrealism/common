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

package org.almostrealism.audio.test;

import org.almostrealism.audio.CellFeatures;
import org.almostrealism.audio.CellList;
import org.almostrealism.audio.WaveOutput;
import org.almostrealism.audio.computations.DefaultEnvelopeComputation;
import org.almostrealism.audio.sources.SineWaveCell;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.computations.Loop;
import org.junit.Assert;
import org.junit.Test;
import org.almostrealism.util.TestSuiteBase;

/**
 * Verifies that an audio cell driven by a compiled {@link Loop} over its
 * {@link CellList} tick (the root push followed by the temporal tick) renders the
 * same signal as the same cell driven one frame at a time from Java.
 */
public class CompiledCellLoopTest extends TestSuiteBase implements CellFeatures {
	/** Number of frames rendered by each variant. */
	private static final int FRAMES = 2048;

	/** Tolerance for frame-by-frame comparison of the two renders. */
	private static final double TOLERANCE = 1e-5;

	/**
	 * Creates a sine cell whose note is audible for the whole render.
	 *
	 * @return the configured cell
	 */
	private SineWaveCell sine() {
		SineWaveCell cell = new SineWaveCell();
		cell.setFreq(440.0);
		cell.setNoteLength(1000);
		cell.setAmplitude(1.0);
		cell.setEnvelope(DefaultEnvelopeComputation::new);
		return cell;
	}

	/**
	 * Renders {@link #FRAMES} frames of a {@link #sine()} cell into a {@link WaveOutput},
	 * either through the compiled loop that {@link #iter(org.almostrealism.time.Temporal, int, boolean)}
	 * builds or through a Java loop of the per-frame tick.
	 *
	 * @param compiled whether to drive the cell with the compiled loop
	 * @return the rendered frames
	 */
	private double[] render(boolean compiled) {
		WaveOutput out = new WaveOutput(FRAMES);
		SineWaveCell cell = sine();
		cell.setReceptor(out.getWriter(0));
		CellList cells = cells(cell);

		try {
			if (compiled) {
				iter(cells, FRAMES, false).get().run();
			} else {
				cells.setup().get().run();
				Runnable tick = cells.tick().get();
				for (int i = 0; i < FRAMES; i++) {
					tick.run();
				}
			}

			Assert.assertEquals("every frame must be written", FRAMES,
					(int) out.getCursor(0).toDouble(0));
			PackedCollection data = (PackedCollection) out.getChannelData(0).evaluate();
			return data.toArray(0, FRAMES);
		} finally {
			out.destroy();
		}
	}

	/**
	 * The compiled loop over a sine cell's tick must produce an audible signal that
	 * matches the frame-by-frame Java render.
	 */
	@Test(timeout = 120000)
	public void compiledLoopMatchesJavaLoop() {
		double[] expected = render(false);
		double[] actual = render(true);

		double expectedPeak = 0.0;
		double actualPeak = 0.0;
		for (int i = 0; i < FRAMES; i++) {
			expectedPeak = Math.max(expectedPeak, Math.abs(expected[i]));
			actualPeak = Math.max(actualPeak, Math.abs(actual[i]));
		}

		Assert.assertTrue("the Java render must be audible (peak " + expectedPeak + ")",
				expectedPeak > 0.1);
		Assert.assertTrue("the compiled render must be audible (peak " + actualPeak + ")",
				actualPeak > 0.1);

		for (int i = 0; i < FRAMES; i++) {
			Assert.assertEquals("frame " + i, expected[i], actual[i], TOLERANCE);
		}
	}
}
