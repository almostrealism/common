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

package org.almostrealism.audio.test;

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import org.almostrealism.audio.WaveOutput;
import org.almostrealism.audio.filter.FilterEnvelopeProcessor;
import org.almostrealism.audio.filter.MultiOrderFilterEnvelopeProcessor;
import org.almostrealism.audio.line.MockOutputLine;
import org.almostrealism.audio.line.SilenceDetectionOutputLine;
import org.almostrealism.audio.synth.LFO;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.List;
import java.util.function.Supplier;

/**
 * Destroys audio components whose own memory is declared {@link Owned} and checks that the
 * memory they created is released, that a second destroy is harmless, and that whatever the
 * caller supplied is left intact.
 */
public class OwnedAudioStateReleaseTest extends TestSuiteBase implements AllocationTestFeatures {

	/** Sample rate of the envelope processors, small so their buffers are small. */
	private static final int SAMPLE_RATE = 8000;

	/** Maximum duration, in seconds, sizing the envelope processors' buffers. */
	private static final double MAX_SECONDS = 0.05;

	/**
	 * Destroying a {@link FilterEnvelopeProcessor} releases at least its input and output
	 * buffers, its five ADSR parameters and its clock's counter and reset slot.
	 */
	@Test(timeout = 120000)
	public void filterEnvelopeReleasesBuffersAndParameters() {
		int frames = (int) (SAMPLE_RATE * MAX_SECONDS);
		assertReleases(() -> new FilterEnvelopeProcessor(SAMPLE_RATE, MAX_SECONDS), 2L * frames + 5 + 3);
	}

	/**
	 * Destroying a {@link MultiOrderFilterEnvelopeProcessor} releases at least its cutoff buffer
	 * and its five ADSR parameters.
	 */
	@Test(timeout = 120000)
	public void multiOrderEnvelopeReleasesCutoffAndParameters() {
		int frames = (int) (SAMPLE_RATE * MAX_SECONDS);
		assertReleases(() -> new MultiOrderFilterEnvelopeProcessor(SAMPLE_RATE, MAX_SECONDS), frames + 5L);
	}

	/**
	 * Destroying a {@link SilenceDetectionOutputLine} releases the collection it tracks the
	 * maximum in, which it never released before, and leaves the delegate line, which belongs to
	 * the caller, usable.
	 */
	@Test(timeout = 60000)
	public void silenceDetectionReleasesMaximumAndKeepsDelegate() {
		MockOutputLine delegate = new MockOutputLine();
		assertReleases(() -> new SilenceDetectionOutputLine(delegate), 1);

		delegate.start();
		delegate.stop();
		delegate.destroy();
	}

	/** The output an {@link LFO} writes is released with it. */
	@Test(timeout = 60000)
	public void lfoReleasesState() {
		LFO lfo = new LFO(LFO.Shape.SAMPLE_HOLD, 2.0, SAMPLE_RATE);
		PackedCollection output = lfo.getOutput().get().evaluate();
		assertFalse(output.isDestroyed());

		lfo.destroy();
		lfo.destroy();

		assertTrue(output.isDestroyed());
	}

	/**
	 * The write cursor of every channel of a {@link WaveOutput} is released with it, while a
	 * buffer the caller supplied is left to the caller and still reads its values.
	 */
	@Test(timeout = 60000)
	public void waveOutputReleasesCursorsAndKeepsSuppliedBuffer() {
		PackedCollection supplied = pack(0.25, 0.5, 0.75);
		WaveOutput output = new WaveOutput(supplied);
		PackedCollection cursor = output.getCursor(0);
		assertFalse(cursor.isDestroyed());

		output.destroy();
		output.destroy();

		assertTrue(cursor.isDestroyed());
		assertFalse(supplied.isDestroyed());
		assertEquals(0.75, supplied.toDouble(2), 0.0);
		supplied.destroy();
	}

	/**
	 * Creates a component, destroys it twice, and asserts that the allocated memory fell by at
	 * least the given number of values.
	 *
	 * @param create creates the component
	 * @param values the number of values the component's owned collections hold
	 */
	private void assertReleases(Supplier<? extends Destroyable> create, long values) {
		PackedCollection probe = new PackedCollection(1024);
		long numberSize = allocatedMemoryOf(List.of(probe)) / 1024;
		probe.destroy();
		assertTrue("Collections are not held by an accounting memory provider", numberSize > 0);

		Destroyable component = create.get();
		long during = allocatedMemory();
		component.destroy();
		component.destroy();

		long expected = numberSize * values;
		long after = settledAllocatedMemory(during - expected, 2000);
		log("during=" + during + " after=" + after + " expected release=" + expected);
		assertTrue("Destroying released " + (during - after) + " of " + expected + " bytes",
				during - after >= expected);
	}
}
