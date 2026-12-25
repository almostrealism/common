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

import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.time.ResynthesisFeatures;
import org.almostrealism.time.StreamingPhaseVocoder;
import org.almostrealism.time.computations.WindowComputation;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests that {@link StreamingPhaseVocoder}, the block-wise time-stretch, reproduces the
 * whole-signal {@code stft -> phaseVocoder -> istft} of the same signal, and that pushing the signal
 * in pieces of any size changes nothing.
 *
 * <p>The signal is a sum of two sinusoids with a click train on top, so the comparison covers
 * steady phase propagation carried across block boundaries and onset resets that fall at arbitrary
 * frames, some of them the first frame of a block. The blocks are small (eight frames), so a short
 * signal crosses many block boundaries.</p>
 *
 * <h2>Tolerance</h2>
 * <p>Both paths perform the same arithmetic on the same frames, except that the whole-signal path
 * scans the phase of a bin from the start of the signal (or its last onset) while the block path
 * restarts that scan at every block from the wrapped phase it carried. The scan works in turns and
 * sums only integers along the frame axis (see {@link ResynthesisFeatures#phaseVocoderPhase}), so
 * the two results agree modulo one turn exactly and each phase is rounded a fixed few times however
 * far it lies from where its scan started: the difference is a few {@code eps} turns, about
 * {@code 1e-15} in double precision, and the same order of amplitude error at unit magnitude. The
 * asserted bound of {@code 1e-9} (or {@code 1e-3} on a single-precision backend, where {@code eps}
 * is {@code 1e-7}) is several orders of magnitude above that and far below any audible or
 * structural difference: a dropped or doubled frame, a phase restarted at the wrong frame, or a lost
 * overlap-add tail all produce errors of order one.</p>
 */
public class StreamingPhaseVocoderTest extends TestSuiteBase implements ResynthesisFeatures {

	/** The frame size of the comparisons. */
	private static final int FFT_SIZE = 1024;

	/** The analysis hop of the comparisons. */
	private static final int ANALYSIS_HOP = 256;

	/** The number of frames per block of the comparisons, small so the signal crosses many blocks. */
	private static final int BLOCK_FRAMES = 8;

	/** The number of samples of the comparison signal. */
	private static final int LENGTH = 30000;

	/**
	 * A stretch by 1.5 and a compression by 0.75, computed block by block, match the whole-signal
	 * stretch at every sample, and in particular at the samples around each block boundary, where a
	 * lost carry or a misplaced overlap-add tail would show.
	 */
	@Test(timeout = 600000)
	public void blockWiseMatchesWholeSignal() {
		PackedCollection signal = testSignal(LENGTH);
		for (int synthesisHop : new int[] {384, 192}) {
			int outLength = (int) Math.round(LENGTH * (double) synthesisHop / ANALYSIS_HOP);
			PackedCollection whole = wholeSignalStretch(signal, synthesisHop, outLength);
			PackedCollection blocks = streamedStretch(signal, synthesisHop, outLength, new int[] {LENGTH});

			double[] expected = whole.toArray(0, outLength);
			double[] actual = blocks.toArray(0, outLength);
			double peak = 0.0;
			double largest = 0.0;
			double boundary = 0.0;
			int advance = BLOCK_FRAMES * synthesisHop;
			for (int i = 0; i < outLength; i++) {
				double error = Math.abs(actual[i] - expected[i]);
				assertTrue("non-finite sample " + i, Double.isFinite(actual[i]));
				peak = Math.max(peak, Math.abs(expected[i]));
				largest = Math.max(largest, error);
				int fromBoundary = Math.floorMod(i + FFT_SIZE / 2, advance);
				if (fromBoundary < synthesisHop || fromBoundary >= advance - synthesisHop) {
					boundary = Math.max(boundary, error);
				}
			}

			log("synthesisHop=" + synthesisHop + " peak=" + peak + " maxError=" + largest +
					" blockBoundaryMaxError=" + boundary);
			assertTrue("output is silent", peak > 0.1);
			assertTrue("max error " + largest, largest < tolerance());
			assertTrue("block-boundary error " + boundary, boundary < tolerance());
		}
	}

	/**
	 * Pushing the signal in irregular pieces, from a single sample to several blocks at once, gives
	 * exactly the output of pushing it whole: the input window is filled and slid the same way, so
	 * the kernels see the same data.
	 */
	@Test(timeout = 600000)
	public void piecewisePushMatchesSinglePush() {
		PackedCollection signal = testSignal(LENGTH);
		int synthesisHop = 384;
		int outLength = (int) Math.round(LENGTH * (double) synthesisHop / ANALYSIS_HOP);
		PackedCollection single = streamedStretch(signal, synthesisHop, outLength, new int[] {LENGTH});
		PackedCollection pieces = streamedStretch(signal, synthesisHop, outLength,
				new int[] {1, 999, 4096, 3, 2500, 7000, 1, 15400});

		double[] expected = single.toArray(0, outLength);
		double[] actual = pieces.toArray(0, outLength);
		double largest = 0.0;
		for (int i = 0; i < outLength; i++) {
			largest = Math.max(largest, Math.abs(actual[i] - expected[i]));
		}
		log("piecewise max difference=" + largest);
		assertEquals(0.0, largest, 0.0);
	}

	/**
	 * The stream produces nothing until {@link StreamingPhaseVocoder#getInputLatency()} samples have
	 * been pushed, and produces output as soon as they have.
	 */
	@Test(timeout = 300000)
	public void outputBeginsAfterInputLatency() {
		PackedCollection signal = testSignal(LENGTH);
		AtomicInteger produced = new AtomicInteger();
		try (StreamingPhaseVocoder stream = new StreamingPhaseVocoder(FFT_SIZE, ANALYSIS_HOP, 384, BLOCK_FRAMES,
				block -> produced.addAndGet(block.getMemLength()))) {
			int latency = stream.getInputLatency();
			stream.push(signal, 0, latency - 1);
			assertEquals(0, produced.get());
			stream.push(signal, latency - 1, 1);
			log("inputLatency=" + latency + " samples, first output=" + produced.get() + " samples");
			assertTrue("no output after the latency", produced.get() > 0);
		}
	}

	/**
	 * The received and emitted counts follow the stream, an unspecified length finishes at the
	 * received count scaled by the hop ratio, and the stream rejects a length shorter than what it
	 * has already delivered and any samples pushed after it has finished.
	 */
	@Test(timeout = 300000)
	public void finishedStreamReportsCountsAndRejectsMore() {
		int length = 5001;
		int synthesisHop = 384;
		PackedCollection signal = testSignal(length);
		AtomicInteger produced = new AtomicInteger();
		try (StreamingPhaseVocoder stream = new StreamingPhaseVocoder(FFT_SIZE, ANALYSIS_HOP, synthesisHop,
				BLOCK_FRAMES, block -> produced.addAndGet(block.getMemLength()))) {
			Assert.assertEquals(0L, stream.getReceivedCount());
			Assert.assertEquals(0L, stream.getEmittedCount());
			stream.push(signal);
			Assert.assertEquals(length, stream.getReceivedCount());
			Assert.assertEquals(produced.get(), stream.getEmittedCount());
			assertTrue("nothing delivered before the end", stream.getEmittedCount() > 0);
			Assert.assertThrows(IllegalArgumentException.class, () -> stream.finish(1));

			stream.finish();
			long expected = Math.round(length * (double) synthesisHop / ANALYSIS_HOP);
			Assert.assertEquals(expected, stream.getEmittedCount());
			Assert.assertEquals(expected, produced.get());
			Assert.assertThrows(IllegalStateException.class, () -> stream.push(signal));
			Assert.assertEquals(length, stream.getReceivedCount());
		}
	}

	/** A stream that receives nothing finishes with a single silent sample. */
	@Test(timeout = 300000)
	public void emptyStreamFinishesSilent() {
		PackedCollection output = new PackedCollection(shape(1)).fill(1.0);
		AtomicInteger produced = new AtomicInteger();
		try (StreamingPhaseVocoder stream = new StreamingPhaseVocoder(FFT_SIZE, ANALYSIS_HOP, 384, BLOCK_FRAMES,
				block -> output.setFrom(produced.getAndAdd(block.getMemLength()), block))) {
			stream.finish();
		}
		Assert.assertEquals(1, produced.get());
		Assert.assertEquals(0.0, output.toDouble(0), 0.0);
	}

	/** Each configuration bound rejects the first value outside it. */
	@Test(timeout = 60000)
	public void invalidConfigurationsAreRejected() {
		int[][] invalid = {
				{ 0, 384, BLOCK_FRAMES, 8 }, { ANALYSIS_HOP, 0, BLOCK_FRAMES, 8 },
				{ FFT_SIZE + 1, 384, BLOCK_FRAMES, 8 }, { ANALYSIS_HOP, FFT_SIZE / 2 + 1, BLOCK_FRAMES, 8 },
				{ ANALYSIS_HOP, 384, 0, 8 }, { ANALYSIS_HOP, 384, BLOCK_FRAMES, -1 },
				{ ANALYSIS_HOP, 384, BLOCK_FRAMES, FFT_SIZE + 1 } };
		for (int[] config : invalid) {
			Assert.assertThrows(IllegalArgumentException.class, () -> new StreamingPhaseVocoder(FFT_SIZE,
					config[0], config[1], config[2], config[3], block -> { }));
		}
	}

	/**
	 * Compiles and runs the operations of the stream's blocks under an {@link OperationProfileNode}
	 * saved to {@code results/}, so their generated source and timing can be inspected with
	 * ar-profile-analyzer, and checks that a short stretch through them is finite.
	 *
	 * @throws IOException if the profile cannot be saved
	 */
	@Test(timeout = 300000)
	public void profiledBlockKernels() throws IOException {
		PackedCollection signal = testSignal(8000);
		OperationProfileNode profile = new OperationProfileNode("StreamingPhaseVocoderTest.profiledBlockKernels");
		Hardware.getLocalHardware().assignProfile(profile);
		try {
			int outLength = 8000 * 320 / ANALYSIS_HOP;
			PackedCollection output = new PackedCollection(shape(outLength));
			AtomicInteger written = new AtomicInteger();
			try (StreamingPhaseVocoder stream = new StreamingPhaseVocoder(FFT_SIZE, ANALYSIS_HOP, 320, 4,
					block -> output.setFrom(written.getAndAdd(block.getMemLength()), block))) {
				stream.push(signal);
				stream.finish(outLength);
			}
			for (double value : output.toArray(0, outLength)) {
				assertTrue("non-finite output", Double.isFinite(value));
			}
		} finally {
			Hardware.getLocalHardware().assignProfile(null);
			profile.save("results/StreamingPhaseVocoderTest.profiledBlockKernels.xml");
		}
	}

	/**
	 * A steady unit sinusoid (440 Hz at 44.1 kHz) keeps its level through the stretch, and the stream
	 * matches the whole-signal stretch, across frame sizes, hop ratios from 1.5 to 4 and block sizes,
	 * including the default block size and frame size the audio time-stretch uses. The level is the
	 * RMS away from the two ends, which must be within 1% of {@code 1/sqrt(2)}: a phase propagated
	 * from a partly filled window at the start of the signal, whose synthesis frames then overlap
	 * incoherently, loses most of it (an RMS near 0.17 at ratio 4).
	 */
	@Test(timeout = 900000)
	public void steadyToneKeepsLevelAcrossConfigurations() {
		int length = 22050;
		PackedCollection tone = new PackedCollection(shape(length));
		sin(integers(0, length).multiply(2.0 * Math.PI * 440.0 / 44100.0)).into(tone.traverseEach()).evaluate();

		int[][] configurations = {{1024, 256, 512, 8}, {2048, 256, 512, 8}, {2048, 256, 1024, 8},
				{2048, 256, 1024, StreamingPhaseVocoder.DEFAULT_BLOCK_FRAMES}, {1024, 256, 384, 32},
				{2048, 512, 768, StreamingPhaseVocoder.DEFAULT_BLOCK_FRAMES}};
		for (int[] configuration : configurations) {
			int fftSize = configuration[0];
			int outLength = (int) Math.round(length * (double) configuration[2] / configuration[1]);
			double[] whole = wholeSignalStretch(tone, fftSize, configuration[1], configuration[2], outLength)
					.toArray(0, outLength);
			double[] stream = streamedStretch(tone, fftSize, configuration[1], configuration[2], configuration[3],
					outLength, new int[] {length}).toArray(0, outLength);

			double largest = 0.0;
			double energy = 0.0;
			for (int i = 0; i < outLength; i++) {
				largest = Math.max(largest, Math.abs(whole[i] - stream[i]));
			}
			for (int i = 2 * fftSize; i < outLength - 2 * fftSize; i++) {
				energy += stream[i] * stream[i];
			}
			double rms = Math.sqrt(energy / (outLength - 4 * fftSize));
			log("frame=" + fftSize + " analysisHop=" + configuration[1] + " synthesisHop=" + configuration[2] +
					" block=" + configuration[3] + " rms=" + rms + " maxError=" + largest);
			assertTrue("max error " + largest, largest < tolerance());
			assertEquals(Math.sqrt(0.5), rms, 0.01 * Math.sqrt(0.5));
		}
	}

	/**
	 * Returns the largest block-versus-whole difference the comparison accepts on the current
	 * backend (see the class documentation).
	 *
	 * @return the tolerance, in signal units
	 */
	private double tolerance() {
		return Hardware.getLocalHardware().getPrecision().epsilon() > 1e-10 ? 1e-3 : 1e-9;
	}

	/**
	 * Builds the comparison signal: two sinusoids, at 0.031 and 0.11 cycles per sample, and a click
	 * every 4999 samples, so the clicks drift across the block grid.
	 *
	 * @param length the number of samples
	 * @return the signal
	 */
	private PackedCollection testSignal(int length) {
		CollectionProducer index = integers(0, length);
		CollectionProducer tones = sin(index.multiply(2.0 * Math.PI * 0.031)).multiply(c(0.4))
				.add(sin(index.multiply(2.0 * Math.PI * 0.11)).multiply(c(0.3)));
		CollectionProducer clicks = greaterThan(c(0.5), mod(index.add(c(1200.0)), c(4999.0)), c(0.8), c(0.0));
		PackedCollection signal = new PackedCollection(shape(length));
		tones.add(clicks).into(signal.traverseEach()).evaluate();
		return signal;
	}

	/**
	 * Stretches a signal with the whole-signal graph, centred as the stream centres it: the signal
	 * is placed half a frame into a zero-padded analysis signal, every frame is analysed and
	 * re-phased at once, and the first half frame of the reconstruction is dropped.
	 *
	 * @param signal       the signal
	 * @param synthesisHop the synthesis hop
	 * @param outLength    the number of output samples to keep
	 * @return the stretched signal
	 */
	private PackedCollection wholeSignalStretch(PackedCollection signal, int synthesisHop, int outLength) {
		return wholeSignalStretch(signal, FFT_SIZE, ANALYSIS_HOP, synthesisHop, outLength);
	}

	/**
	 * Stretches a signal with the whole-signal {@code stft -> phaseVocoder -> istft}, with the analysis
	 * frames centred on the samples {@code k * analysisHop} as the stream centres them.
	 *
	 * @param signal       the signal
	 * @param fftSize      the frame size
	 * @param analysisHop  the analysis hop
	 * @param synthesisHop the synthesis hop
	 * @param outLength    the number of output samples
	 * @return the stretched signal
	 */
	private PackedCollection wholeSignalStretch(PackedCollection signal, int fftSize, int analysisHop,
												int synthesisHop, int outLength) {
		int length = signal.getMemLength();
		int numFrames = (length + analysisHop - 1) / analysisHop + 1;
		int analysisLength = (numFrames - 1) * analysisHop + fftSize;
		CollectionProducer padded = pad(shape(analysisLength), cp(signal), fftSize / 2);
		CollectionProducer frames = stft(fftSize, analysisHop, WindowComputation.Type.HANN, padded, numFrames);
		PackedCollection reconstructed = istft(phaseVocoder(frames, analysisHop, synthesisHop),
				WindowComputation.Type.HANN, synthesisHop).evaluate();
		return reconstructed.range(shape(outLength), fftSize / 2);
	}

	/**
	 * Stretches a signal with a {@link StreamingPhaseVocoder}, pushing it in pieces of the given
	 * sizes.
	 *
	 * @param signal       the signal
	 * @param synthesisHop the synthesis hop
	 * @param outLength    the number of output samples
	 * @param pieces       the sizes of the successive pushes, summing to the signal length
	 * @return the stretched signal
	 */
	private PackedCollection streamedStretch(PackedCollection signal, int synthesisHop, int outLength, int[] pieces) {
		return streamedStretch(signal, FFT_SIZE, ANALYSIS_HOP, synthesisHop, BLOCK_FRAMES, outLength, pieces);
	}

	/**
	 * Stretches a signal with a {@link StreamingPhaseVocoder} of the given configuration, pushing it
	 * in pieces of the given sizes.
	 *
	 * @param signal       the signal
	 * @param fftSize      the frame size
	 * @param analysisHop  the analysis hop
	 * @param synthesisHop the synthesis hop
	 * @param blockFrames  the number of frames per block
	 * @param outLength    the number of output samples
	 * @param pieces       the sizes of the successive pushes, summing to the signal length
	 * @return the stretched signal
	 */
	private PackedCollection streamedStretch(PackedCollection signal, int fftSize, int analysisHop, int synthesisHop,
											 int blockFrames, int outLength, int[] pieces) {
		int total = 0;
		for (int piece : pieces) {
			total += piece;
		}
		assertEquals(signal.getMemLength(), total);

		PackedCollection output = new PackedCollection(shape(outLength));
		AtomicInteger written = new AtomicInteger();
		try (StreamingPhaseVocoder stream = new StreamingPhaseVocoder(fftSize, analysisHop, synthesisHop, blockFrames,
				block -> output.setFrom(written.getAndAdd(block.getMemLength()), block))) {
			int offset = 0;
			for (int piece : pieces) {
				stream.push(signal, offset, piece);
				offset += piece;
			}
			stream.finish(outLength);
		}
		assertEquals(outLength, written.get());
		return output;
	}
}
