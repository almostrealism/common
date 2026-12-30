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

import io.almostrealism.scope.ArrayVariable;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.audio.CellList;
import org.almostrealism.audio.WaveOutput;
import org.almostrealism.audio.computations.DefaultEnvelopeComputation;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.sources.SineWaveCell;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedComputationOperation;
import org.almostrealism.hardware.ProcessDetailsFactory;
import org.almostrealism.hardware.computations.Loop;
import org.almostrealism.hardware.mem.MemoryDataDestination;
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
 *
 * <p>A delay cell gives the tick arguments that are {@link MemoryDataDestination destinations}
 * the kernel writes. Those compute nothing before dispatch, so a loop whose only such
 * arguments are destinations must remain a single kernel.</p>
 */
public class CompiledCellLoopTest extends TestSuiteBase implements CellFeatures {
	/** Number of frames rendered by each variant. */
	private static final int FRAMES = 2048;

	/** Tolerance for frame-by-frame comparison of the two renders. */
	private static final double TOLERANCE = 1e-5;

	/** Delay, in seconds, applied by the delayed source; shorter than {@link #FRAMES}. */
	private static final double DELAY = 0.01;

	/**
	 * Creates a sine cell whose note is audible for the whole render.
	 *
	 * @param envelope whether the cell applies an envelope, which it reads through a reshape
	 * @return the configured cell
	 */
	private SineWaveCell sine(boolean envelope) {
		SineWaveCell cell = new SineWaveCell();
		cell.setFreq(440.0);
		cell.setNoteLength(1000);
		cell.setAmplitude(1.0);
		if (envelope) cell.setEnvelope(DefaultEnvelopeComputation::new);
		return cell;
	}

	/** The cells {@link #render(Mode, Source)} drives. */
	private enum Source {
		/** A sine cell with an envelope, written directly to the output. */
		ENVELOPED,
		/** A sine cell without an envelope, passed through a delay cell to the output. */
		DELAYED,
		/** A sine cell without an envelope, written directly to the output. */
		PLAIN
	}

	/** How {@link #render(Mode, Source)} drives the cell. */
	private enum Mode {
		/** A Java loop that runs the compiled per-frame tick once per frame. */
		JAVA,
		/** The setup, then a {@link Loop} of the per-frame tick run on its own. */
		LOOP,
		/** The setup and the {@link Loop} together, as {@link #iter(org.almostrealism.time.Temporal, int, boolean)} builds them. */
		ITER
	}

	/**
	 * Builds the cells for the given source, writing their signal to channel 0 of the output.
	 *
	 * @param source which cells to build
	 * @param out the output the cells write to
	 * @return the cells
	 */
	private CellList build(Source source, WaveOutput out) {
		if (source == Source.DELAYED) {
			return cells(sine(false)).d(i -> c(DELAY)).map(i -> out.getWriterCell(0));
		}

		SineWaveCell cell = sine(source == Source.ENVELOPED);
		cell.setReceptor(out.getWriter(0));
		return cells(cell);
	}

	/**
	 * Renders {@link #FRAMES} frames of the given source into a {@link WaveOutput}.
	 *
	 * @param mode how to drive the cells
	 * @param source which cells to render
	 * @return the rendered frames
	 */
	private double[] render(Mode mode, Source source) {
		WaveOutput out = new WaveOutput(FRAMES);
		CellList cells = build(source, out);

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
	 * Java render of the same source.
	 *
	 * @param mode how to drive the cells for the render under test
	 * @param source which cells to render
	 */
	private void assertMatchesJavaRender(Mode mode, Source source) {
		double[] expected = render(Mode.JAVA, source);
		double[] actual = render(mode, source);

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
	 * Asserts that, driven by the given mode, the delayed source renders silence for the
	 * frames of the delay and then the undelayed sine rendered in the same mode, shifted by
	 * the delay.
	 *
	 * <p>Both renders accumulate the sine's phase in the same way, so the comparison isolates
	 * the delay cell from the rounding of that accumulation, which differs between a loop
	 * compiled into one kernel and one kernel dispatched per frame.</p>
	 *
	 * @param mode how to drive the cells
	 */
	private void assertDelaysSource(Mode mode) {
		int delayFrames = (int) Math.round(DELAY * OutputLine.sampleRate);
		Assert.assertTrue("the delay must leave frames to compare", delayFrames > 0 && delayFrames < FRAMES / 2);

		double[] source = render(mode, Source.PLAIN);
		double[] delayed = render(mode, Source.DELAYED);

		for (int i = 0; i < delayFrames; i++) {
			Assert.assertEquals(mode + " frame " + i + " precedes the delay", 0.0, delayed[i], TOLERANCE);
		}

		double peak = 0.0;
		for (int i = delayFrames; i < FRAMES; i++) {
			Assert.assertEquals(mode + " frame " + i, source[i - delayFrames], delayed[i], TOLERANCE);
			peak = Math.max(peak, Math.abs(delayed[i]));
		}

		Assert.assertTrue(mode + " delayed render must be audible (peak " + peak + ")", peak > 0.1);
	}

	/**
	 * The compiled loop over a sine cell's tick must produce an audible signal that
	 * matches the frame-by-frame Java render.
	 */
	@Test(timeout = 120000)
	public void compiledLoopMatchesJavaLoop() {
		assertMatchesJavaRender(Mode.LOOP, Source.ENVELOPED);
	}

	/**
	 * The compiled loop over the tick of a sine cell passed through a delay cell must render
	 * the sine shifted by the delay, exactly as the frame-by-frame Java render does.
	 *
	 * <p>The delayed render is compared with the undelayed render in the same mode rather than
	 * with the Java render: without an envelope, the one-kernel loop and the per-frame kernels
	 * round the accumulated phase differently in single precision, by more than
	 * {@link #TOLERANCE} after a few hundred frames, which says nothing about the delay.</p>
	 */
	@Test(timeout = 120000)
	public void compiledDelayLoopDelaysItsSource() {
		assertDelaysSource(Mode.JAVA);
		assertDelaysSource(Mode.LOOP);
	}

	/**
	 * The loop over a delayed sine cell's tick has destination arguments and no argument
	 * computed before dispatch, so {@link Loop#get()} must return the single kernel that
	 * performs every iteration rather than repeating the atom from Java once per frame.
	 */
	@Test(timeout = 120000)
	public void delayLoopWithDestinationArgumentsIsOneKernel() {
		WaveOutput out = new WaveOutput(FRAMES);

		try {
			CellList cells = build(Source.DELAYED, out);
			cells.setup().get().run();
			Loop loop = (Loop) loop(cells, FRAMES);

			AcceleratedComputationOperation<Void> compiled = compileRunnable(loop);
			compiled.load();
			ProcessDetailsFactory<?> details = compiled.getDetailsFactory();

			boolean destination = compiled.getArgumentVariables().stream()
					.filter(argument -> argument.getProducerArgumentReference() == null)
					.map(argument -> details.getEvaluator().getEvaluable((ArrayVariable) argument))
					.anyMatch(MemoryDataDestination.class::isInstance);
			Assert.assertTrue("the delay must give the kernel a destination argument", destination);
			Assert.assertFalse("a destination is not computed before dispatch",
					details.hasComputedArguments());

			Assert.assertTrue("the loop must compile to one kernel",
					loop.get() instanceof AcceleratedComputationOperation);
		} finally {
			out.destroy();
		}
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
		assertMatchesJavaRender(Mode.ITER, Source.ENVELOPED);
	}
}
