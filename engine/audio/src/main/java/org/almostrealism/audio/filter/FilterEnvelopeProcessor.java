/*
 * Copyright 2024 Michael Murray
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

package org.almostrealism.audio.filter;

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.TimeCell;

/**
 * A low-pass filter with ADSR-controlled cutoff frequency.
 *
 * <p>FilterEnvelopeProcessor applies a low-pass filter whose cutoff frequency
 * varies over time according to an ADSR envelope. The cutoff sweeps from
 * 0 Hz to {@code filterPeak} Hz based on the envelope shape.</p>
 *
 * <p>The input and output buffers and the clock are created here and declared {@link Owned};
 * {@link #destroy()} releases them together with the ADSR parameter collections. The processor
 * must not be used after it is destroyed.</p>
 *
 * @see EnvelopeProcessor
 * @see MultiOrderFilterEnvelopeProcessor
 */
// TODO  This should implement AudioProcessor
public class FilterEnvelopeProcessor extends AbstractEnvelopeProcessor implements Destroyable, CellFeatures {
	/** Maximum cutoff frequency in Hz that the ADSR envelope can sweep the filter to. */
	public static double filterPeak = 20000;

	/** Time source driving the filter's sample-by-sample processing. */
	@Owned
	private TimeCell clock;

	/** Input audio buffer; audio is copied here before processing. */
	@Owned
	private PackedCollection input;

	/** Output audio buffer; processed audio is written here. */
	@Owned
	private PackedCollection output;

	/** Compiled processing pipeline that applies the filter envelope to the input buffer. */
	private final Runnable process;

	/**
	 * Creates a FilterEnvelopeProcessor with the given sample rate and maximum buffer duration.
	 *
	 * @param sampleRate audio sample rate in Hz
	 * @param maxSeconds maximum supported audio duration in seconds; determines buffer size
	 */
	public FilterEnvelopeProcessor(int sampleRate, double maxSeconds) {
		input = new PackedCollection((int) (sampleRate * maxSeconds));
		output = new PackedCollection((int) (sampleRate * maxSeconds));

		EnvelopeSection env = envelope();

		clock = new TimeCell();
		Producer<PackedCollection> freq = frames(clock.frame(), () -> env.get().getResultant(c(filterPeak)));

		WaveData audio = new WaveData(input.traverse(1), sampleRate);
		process = cells(1, i -> audio.toCell(clock.frame(), 0))
				.addRequirement(clock)
				.f(i -> lp(freq, c(0.1)))
				.export(output).get();
	}

	@Override
	public void process(PackedCollection input, PackedCollection output) {
		// TODO  This can be done without the copy to input
		// TODO  by just using a Provider that can be made to
		// TODO  refer to the provided data collection directly.
		int inputLength = input.getMemLength();
		copy("FilterEnvelopeProcessor input", p(input.delegate(0, inputLength)),
				p(this.input.delegate(0, inputLength)), inputLength).get().run();
		process.run();
		int outputLength = output.getMemLength();
		copy("FilterEnvelopeProcessor output", p(this.output.delegate(0, outputLength)),
				p(output.delegate(0, outputLength)), outputLength).get().run();
	}
}
