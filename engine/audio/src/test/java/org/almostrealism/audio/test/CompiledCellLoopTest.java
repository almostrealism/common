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
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.Supplier;

/**
 * Verifies that an audio cell driven by a compiled {@link Loop} over its
 * {@link CellList} tick (the root push followed by the temporal tick) renders the
 * same signal as the same cell driven one frame at a time from Java.
 *
 * <p>The envelope of a {@link SineWaveCell} is read through a reshape, which is an argument
 * computed before the kernel that reads it is dispatched; the loop must compute it again for
 * every frame rather than reading the first frame's envelope for the whole render.</p>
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

	/** How {@link #render(Mode)} drives the cell. */
	private enum Mode {
		/** A Java loop that runs the compiled per-frame tick once per frame. */
		JAVA,
		/** The setup, then a {@link Loop} of the per-frame tick run on its own. */
		LOOP,
		/** The setup and the {@link Loop} together, as {@link #iter(org.almostrealism.time.Temporal, int, boolean)} builds them. */
		ITER
	}

	/**
	 * Renders {@link #FRAMES} frames of a {@link #sine()} cell into a {@link WaveOutput}.
	 *
	 * @param mode how to drive the cell
	 * @return the rendered frames
	 */
	private double[] render(Mode mode) {
		WaveOutput out = new WaveOutput(FRAMES);
		SineWaveCell cell = sine();
		cell.setReceptor(out.getWriter(0));
		CellList cells = cells(cell);

		try {
			if (mode == Mode.ITER) {
				iter(cells, FRAMES, false).get().run();
			} else if (mode == Mode.LOOP) {
				cells.setup().get().run();
				Supplier<Runnable> loop = loop(cells, FRAMES);
				Assert.assertTrue("the tick must be repeated by a compiled loop", loop instanceof Loop);
				loop.get().run();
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
	 * Asserts that a render driven by the given mode is audible and matches the frame-by-frame
	 * Java render.
	 *
	 * @param mode how to drive the cell for the render under test
	 */
	private void assertMatchesJavaRender(Mode mode) {
		double[] expected = render(Mode.JAVA);
		double[] actual = render(mode);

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

	/**
	 * The compiled loop over a sine cell's tick must produce an audible signal that
	 * matches the frame-by-frame Java render.
	 */
	@Test(timeout = 120000)
	public void compiledLoopMatchesJavaLoop() {
		assertMatchesJavaRender(Mode.LOOP);
	}

	/**
	 * The setup and the compiled loop, compiled together into one kernel by
	 * {@link #iter(org.almostrealism.time.Temporal, int, boolean)}, must also match the
	 * frame-by-frame Java render. Within that kernel the reshaped envelope is still an argument
	 * computed once before dispatch, which only a reshape that is itself a computation can
	 * avoid, so this is a known issue.
	 */
	@Test(timeout = 120000)
	@TestProperties(knownIssue = true)
	public void compiledIterationMatchesJavaLoop() {
		assertMatchesJavaRender(Mode.ITER);
	}
}
