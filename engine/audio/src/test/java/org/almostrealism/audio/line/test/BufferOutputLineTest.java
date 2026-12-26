/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.audio.line.test;

import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.line.BufferOutputLine;
import org.almostrealism.audio.line.LineUtilities;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.HardwareOperator;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Tests for {@link BufferOutputLine} functionality.
 */
public class BufferOutputLineTest extends TestSuiteBase implements AudioTestFeatures {

	/**
	 * Tests default construction with specific buffer size and sample rate.
	 */
	@Test(timeout = 30000)
	public void testDefaultConstruction() {
		BufferOutputLine buffer = new BufferOutputLine(1024);

		assertEquals(1024, buffer.getBufferSize());
		assertEquals(OutputLine.sampleRate, buffer.getSampleRate());
		assertEquals(0, buffer.getTotalFramesWritten());
		assertEquals(0, buffer.getWritePosition());
		assertFalse(buffer.isActive());
		assertTrue(buffer.isCircular());
	}

	/**
	 * Tests construction with custom sample rate parameter.
	 */
	@Test(timeout = 30000)
	public void testCustomSampleRate() {
		BufferOutputLine buffer = new BufferOutputLine(1024, 48000);

		assertEquals(1024, buffer.getBufferSize());
		assertEquals(48000, buffer.getSampleRate());
	}

	/**
	 * Tests that write operations capture audio data correctly.
	 */
	@Test(timeout = 30000)
	public void testWriteCapturesData() {
		BufferOutputLine buffer = new BufferOutputLine(100);

		PackedCollection samples = new PackedCollection(10);
		integers(0, 10).multiply(0.1).into(samples.traverseEach()).evaluate();

		buffer.write(samples);

		assertEquals(10, buffer.getTotalFramesWritten());
		assertEquals(10, buffer.getWritePosition());

		for (int i = 0; i < 10; i++) {
			assertEquals(i * 0.1, buffer.getBuffer().toDouble(i), 0.0001);
		}
	}

	/**
	 * Tests that circular buffer wraps around when write position exceeds buffer size.
	 */
	@Test(timeout = 30000)
	public void testCircularBufferWraps() {
		BufferOutputLine buffer = new BufferOutputLine(10);

		PackedCollection samples = new PackedCollection(15);
		integers(1, 16).into(samples.traverseEach()).evaluate();

		buffer.write(samples);

		assertEquals(15, buffer.getTotalFramesWritten());
		assertEquals(5, buffer.getWritePosition());

		assertEquals(11.0, buffer.getBuffer().toDouble(0), 0.0001);
		assertEquals(12.0, buffer.getBuffer().toDouble(1), 0.0001);
		assertEquals(15.0, buffer.getBuffer().toDouble(4), 0.0001);

		assertEquals(6.0, buffer.getBuffer().toDouble(5), 0.0001);
		assertEquals(10.0, buffer.getBuffer().toDouble(9), 0.0001);
	}

	/**
	 * A single write longer than twice the capacity wraps more than once, leaving the most
	 * recent frames in place, and a later write that starts mid-buffer wraps across the end.
	 */
	@Test(timeout = 30000)
	public void writeWrapsRepeatedlyAndFromMidBuffer() {
		BufferOutputLine buffer = new BufferOutputLine(4);

		PackedCollection samples = new PackedCollection(11);
		integers(1, 12).into(samples.traverseEach()).evaluate();
		buffer.write(samples);

		assertEquals(11, buffer.getTotalFramesWritten());
		assertEquals(3, buffer.getWritePosition());
		double[] expected = { 9.0, 10.0, 11.0, 8.0 };
		for (int i = 0; i < expected.length; i++) {
			assertEquals("after one write, frame " + i, expected[i], buffer.getBuffer().toDouble(i), 0.0);
		}

		PackedCollection more = new PackedCollection(3);
		integers(21, 24).into(more.traverseEach()).evaluate();
		buffer.write(more);

		assertEquals(14, buffer.getTotalFramesWritten());
		assertEquals(2, buffer.getWritePosition());
		double[] after = { 22.0, 23.0, 11.0, 21.0 };
		for (int i = 0; i < after.length; i++) {
			assertEquals("after the second write, frame " + i, after[i], buffer.getBuffer().toDouble(i), 0.0);
		}
	}

	/**
	 * A non-circular buffer that is partly filled accepts only the frames that fit, and a
	 * further write to the full buffer changes nothing.
	 */
	@Test(timeout = 30000)
	public void nonCircularWriteFromMidBufferStopsAtCapacity() {
		BufferOutputLine buffer = new BufferOutputLine(5);
		buffer.setCircular(false);

		PackedCollection first = new PackedCollection(3);
		integers(1, 4).into(first.traverseEach()).evaluate();
		buffer.write(first);

		PackedCollection second = new PackedCollection(4);
		integers(11, 15).into(second.traverseEach()).evaluate();
		buffer.write(second);

		assertEquals(5, buffer.getTotalFramesWritten());
		assertEquals(5, buffer.getWritePosition());
		double[] expected = { 1.0, 2.0, 3.0, 11.0, 12.0 };
		for (int i = 0; i < expected.length; i++) {
			assertEquals("frame " + i, expected[i], buffer.getBuffer().toDouble(i), 0.0);
		}

		buffer.write(second);
		assertEquals(5, buffer.getTotalFramesWritten());
		assertEquals(12.0, buffer.getBuffer().toDouble(4), 0.0);
	}

	/**
	 * Tests that non-circular buffer stops writing when buffer is full.
	 */
	@Test(timeout = 30000)
	public void testNonCircularBufferStops() {
		BufferOutputLine buffer = new BufferOutputLine(10);
		buffer.setCircular(false);

		PackedCollection samples = new PackedCollection(15);
		integers(1, 16).into(samples.traverseEach()).evaluate();

		buffer.write(samples);

		assertEquals(10, buffer.getWritePosition());
		assertEquals(10, buffer.getTotalFramesWritten());

		assertEquals(1.0, buffer.getBuffer().toDouble(0), 0.0001);
		assertEquals(10.0, buffer.getBuffer().toDouble(9), 0.0001);
	}

	/**
	 * Tests that getCapturedAudio returns all written samples.
	 */
	@Test(timeout = 30000)
	public void testGetCapturedAudio() {
		BufferOutputLine buffer = new BufferOutputLine(100);

		PackedCollection samples = new PackedCollection(50);
		integers(0, 50).multiply(0.01).into(samples.traverseEach()).evaluate();

		buffer.write(samples);

		PackedCollection captured = buffer.getCapturedAudio().evaluate();

		assertEquals(50, captured.getMemLength());
		for (int i = 0; i < 50; i++) {
			assertEquals(i * 0.01, captured.toDouble(i), 0.0001);
		}
	}

	/**
	 * There is no producer for a capture of no frames: getCapturedAudio refuses a line that
	 * has captured nothing, before any write and again after a reset, and serves the capture
	 * once frames are written.
	 */
	@Test(timeout = 30000)
	public void capturedAudioRequiresACapture() {
		BufferOutputLine buffer = new BufferOutputLine(8);
		assertThrows(IllegalStateException.class, buffer::getCapturedAudio);

		buffer.write(pack(0.5, -0.25));
		PackedCollection captured = buffer.getCapturedAudio().evaluate();
		assertEquals(2, captured.getMemLength());
		assertEquals(-0.25, captured.toDouble(1), 1e-6);

		buffer.reset();
		assertThrows(IllegalStateException.class, buffer::getCapturedAudio);
	}

	/**
	 * Tests detection of audio: silent audio has no non-zero frames, non-silent audio has some.
	 */
	@Test(timeout = 30000)
	public void testHasAudio() {
		BufferOutputLine buffer = new BufferOutputLine(100);

		assertFalse(buffer.nonZeroFrames().evaluate().toDouble(0) > 0.0);

		PackedCollection zeros = new PackedCollection(10);
		buffer.write(zeros);
		assertFalse(buffer.nonZeroFrames().evaluate().toDouble(0) > 0.0);

		buffer.reset();

		PackedCollection nonZero = new PackedCollection(10);
		nonZero.setMem(5, 0.5);
		buffer.write(nonZero);
		assertTrue(buffer.nonZeroFrames().evaluate().toDouble(0) > 0.0);
	}

	/**
	 * Tests peak amplitude calculation.
	 */
	@Test(timeout = 30000)
	public void testPeakAmplitude() {
		BufferOutputLine buffer = new BufferOutputLine(100);

		PackedCollection samples = new PackedCollection(10);
		samples.setMem(3, 0.5);
		samples.setMem(7, -0.8);

		buffer.write(samples);

		assertEquals(0.8, buffer.peak().evaluate().toDouble(0), 0.0001);
	}

	/**
	 * Tests RMS amplitude calculation for a square wave pattern.
	 */
	@Test(timeout = 30000)
	public void testRmsAmplitude() {
		BufferOutputLine buffer = new BufferOutputLine(100);

		PackedCollection samples = pack(1.0, -1.0, 1.0, -1.0);

		buffer.write(samples);

		assertEquals(1.0, buffer.rms().evaluate().toDouble(0), 0.0001);
	}

	/**
	 * Tests zero crossing count calculation.
	 */
	@Test(timeout = 30000)
	public void testZeroCrossings() {
		BufferOutputLine buffer = new BufferOutputLine(100);

		PackedCollection samples = pack(1.0, 0.5, -0.5, -1.0, -0.5, 0.5, 1.0, 0.5);

		buffer.write(samples);

		assertEquals(2.0, buffer.zeroCrossings().evaluate().toDouble(0), 0.0);
	}

	/**
	 * Tests frequency estimation from sine wave input.
	 */
	@Test(timeout = 30000)
	public void testEstimateFrequency() {
		int sampleRate = 44100;
		BufferOutputLine buffer = new BufferOutputLine(sampleRate, sampleRate);

		PackedCollection sine = generateTestSine(440.0, 1.0, 0.1, sampleRate);
		buffer.write(sine);

		double estimated = buffer.frequency().evaluate().toDouble(0);
		assertEquals(440.0, estimated, 10.0);
	}

	/**
	 * Tests start and stop lifecycle methods.
	 */
	@Test(timeout = 30000)
	public void testStartStop() {
		BufferOutputLine buffer = new BufferOutputLine(100);

		assertFalse(buffer.isActive());

		buffer.start();
		assertTrue(buffer.isActive());

		buffer.stop();
		assertFalse(buffer.isActive());
	}

	/**
	 * Tests that the simulated read position stays at zero before the line starts and
	 * advances within the buffer once running. This exercises the same
	 * {@link org.almostrealism.audio.line.SimulatedOutputLine#getReadPosition()} behaviour that
	 * {@link org.almostrealism.audio.line.MockOutputLine} inherits.
	 */
	@Test(timeout = 30000)
	public void testReadPositionAdvancesWithTime() throws InterruptedException {
		BufferOutputLine buffer = new BufferOutputLine(44100, 44100);

		assertEquals(0, buffer.getReadPosition());

		buffer.start();

		Thread.sleep(100);

		int position = buffer.getReadPosition();
		assertTrue("Read position should advance after start", position > 0);
		assertTrue("Read position should be reasonable", position < 44100);
	}

	/**
	 * Tests reset clears all written data and positions.
	 */
	@Test(timeout = 30000)
	public void testReset() {
		BufferOutputLine buffer = new BufferOutputLine(100);

		PackedCollection samples = new PackedCollection(50);
		samples.fill(0.5);
		buffer.write(samples);

		assertEquals(50, buffer.getTotalFramesWritten());
		assertEquals(50, buffer.getWritePosition());

		buffer.reset();

		assertEquals(0, buffer.getTotalFramesWritten());
		assertEquals(0, buffer.getWritePosition());
		assertFalse(buffer.nonZeroFrames().evaluate().toDouble(0) > 0.0);
	}

	/**
	 * Tests destroy releases resources and resets state.
	 */
	@Test(timeout = 30000)
	public void testDestroy() {
		BufferOutputLine buffer = new BufferOutputLine(100);
		buffer.start();

		PackedCollection samples = new PackedCollection(50);
		buffer.write(samples);

		buffer.destroy();

		assertFalse(buffer.isActive());
		assertEquals(0, buffer.getTotalFramesWritten());
		assertEquals(0, buffer.getWritePosition());
	}

	/**
	 * Destroying the line leaves the samples in the buffer but empties the capture, so
	 * every measurement must read zero afterwards rather than measure the stale samples.
	 */
	@Test(timeout = 30000)
	public void measurementsAreEmptyAfterDestroy() {
		BufferOutputLine buffer = new BufferOutputLine(64);
		PackedCollection samples = cos(integers(0, 64).multiply(Math.PI)).multiply(0.75).evaluate();
		buffer.write(samples);

		assertEquals(0.75, buffer.peak().evaluate().toDouble(0), 1e-6);
		assertEquals(63.0, buffer.zeroCrossings().evaluate().toDouble(0), 0.0);

		buffer.destroy();

		assertEquals(0.75, buffer.getBuffer().toDouble(10), 1e-6);
		assertFalse(buffer.nonZeroFrames().evaluate().toDouble(0) > 0.0);
		assertEquals(0.0, buffer.peak().evaluate().toDouble(0), 0.0);
		assertEquals(0.0, buffer.rms().evaluate().toDouble(0), 0.0);
		assertEquals(0.0, buffer.zeroCrossings().evaluate().toDouble(0), 0.0);
		assertEquals(0.0, buffer.frequency().evaluate().toDouble(0), 0.0);
	}

	/**
	 * Tests duration calculation based on frames written and sample rate.
	 */
	@Test(timeout = 30000)
	public void testDurationCalculation() {
		BufferOutputLine buffer = new BufferOutputLine(44100, 44100);

		PackedCollection samples = new PackedCollection(22050);
		buffer.write(samples);

		assertEquals(0.5, buffer.getDurationWritten(), 0.001);
	}

	/**
	 * Tests LineUtilities.getBufferLine with specific buffer size.
	 */
	@Test(timeout = 30000)
	public void testLineUtilitiesGetBufferLine() {
		BufferOutputLine buffer = LineUtilities.getBufferLine(2048);
		assertNotNull(buffer);
		assertEquals(2048, buffer.getBufferSize());
	}

	/**
	 * Tests LineUtilities.getBufferLine with default parameters.
	 */
	@Test(timeout = 30000)
	public void testLineUtilitiesGetBufferLineDefault() {
		BufferOutputLine buffer = LineUtilities.getBufferLine();
		assertNotNull(buffer);
		assertEquals(OutputLine.sampleRate, buffer.getBufferSize());
	}

	/**
	 * Tests AudioTestFeatures assertions on buffer output.
	 */
	@Test(timeout = 30000)
	public void testAudioTestFeaturesAssertions() {
		BufferOutputLine buffer = bufferOutput(44100);

		PackedCollection sine = generateTestSine(440.0, 0.8, 0.1);
		buffer.write(sine);

		assertHasAudio(buffer);
		assertNoClipping(buffer);
		assertPeakAmplitudeInRange(buffer, 0.7, 0.9);
		assertFrequencyApprox(buffer, 440.0, 20.0);
		assertMinFramesWritten(buffer, 4000);
		assertMinDurationWritten(buffer, 0.09);
	}

	/**
	 * Tests correlation computation between generated sine signals.
	 */
	@Test(timeout = 30000)
	public void testCorrelationWithGeneratedSine() {
		PackedCollection reference = generateTestSine(440.0, 1.0, 0.1);
		PackedCollection similar = generateTestSine(440.0, 1.0, 0.1);
		PackedCollection different = generateTestSine(880.0, 1.0, 0.1);

		double sameCorrelation = computeCorrelation(reference, similar);
		assertTrue("Same signals should have high correlation",
				sameCorrelation > 0.99);

		double diffCorrelation = computeCorrelation(reference, different);
		assertTrue("Different frequencies should have lower correlation",
				Math.abs(diffCorrelation) < sameCorrelation);
	}

	/**
	 * Tests assertAudioSimilar utility for comparing audio signals.
	 */
	@Test(timeout = 30000)
	public void testAssertAudioSimilar() {
		PackedCollection reference = generateTestSine(440.0, 1.0, 0.1);
		PackedCollection similar = generateTestSine(440.0, 1.0, 0.1);

		assertAudioSimilar(reference, similar, 0.99);
	}

	/**
	 * Peak and RMS cover only the captured frames: a value placed in the buffer beyond
	 * the frames written does not contribute to either.
	 */
	@Test(timeout = 30000)
	public void levelsIgnoreFramesBeyondTheCapture() {
		BufferOutputLine buffer = new BufferOutputLine(16);
		buffer.write(pack(0.3, -0.4));
		buffer.getBuffer().setMem(10, 5.0);

		assertEquals(0.4, buffer.peak().evaluate().toDouble(0), 1e-6);
		assertEquals(Math.sqrt((0.09 + 0.16) / 2), buffer.rms().evaluate().toDouble(0), 1e-6);
	}

	/**
	 * The measurement producers are built once and read the capture when they are
	 * evaluated: a producer built before a write measures the frames that write added,
	 * and a sign change beyond the captured frames is not counted as a zero crossing.
	 */
	@Test(timeout = 30000)
	public void measurementProducersFollowTheCapture() {
		BufferOutputLine buffer = new BufferOutputLine(16);
		CollectionProducer peak = buffer.peak();
		CollectionProducer crossings = buffer.zeroCrossings();

		assertEquals(0.0, peak.evaluate().toDouble(0), 0.0);
		assertEquals(0.0, buffer.rms().evaluate().toDouble(0), 0.0);

		buffer.write(pack(0.5, -0.25, 0.75));
		buffer.getBuffer().setMem(3, -2.0);

		assertEquals(0.75, peak.evaluate().toDouble(0), 1e-6);
		assertEquals(2.0, crossings.evaluate().toDouble(0), 0.0);
	}

	/**
	 * The device peak and RMS of a generated two-partial tone agree with the same
	 * quantities computed on the host, in double precision, from the same samples. The
	 * bound, {@code 1e-6}, allows for accumulation of the sum of squares in single
	 * precision on the device.
	 */
	@Test(timeout = 30000)
	public void levelsMatchADoublePrecisionHostSum() {
		int frames = 4410;
		CollectionProducer time = integers(0, frames).divide(OutputLine.sampleRate);
		PackedCollection tone = sin(time.multiply(2 * Math.PI * 440.0)).multiply(0.7)
				.add(sin(time.multiply(2 * Math.PI * 3000.0)).multiply(0.05))
				.evaluate();

		double peak = 0.0;
		double sumSquares = 0.0;
		for (double sample : tone.toArray(0, frames)) {
			peak = Math.max(peak, Math.abs(sample));
			sumSquares += sample * sample;
		}

		BufferOutputLine buffer = new BufferOutputLine(8192);
		buffer.write(tone);

		assertEquals(peak, buffer.peak().evaluate().toDouble(0), 1e-6);
		assertEquals(Math.sqrt(sumSquares / frames), buffer.rms().evaluate().toDouble(0), 1e-6);
	}

	/**
	 * Over a full second of loud audio, the RMS stays within the error its documentation
	 * states for single precision, one part in ten thousand of the double precision value.
	 * This is the length at which the running total of the device sum loses accuracy, which
	 * the shorter capture of {@link #levelsMatchADoublePrecisionHostSum()} does not reach.
	 */
	@Test(timeout = 60000)
	public void rmsOfALongCaptureStaysWithinTheDocumentedError() {
		int frames = OutputLine.sampleRate;
		PackedCollection tone = generateTestSine(441.0, 0.9, 1.0, frames);

		double sumSquares = 0.0;
		for (double sample : tone.toArray(0, frames)) {
			sumSquares += sample * sample;
		}

		BufferOutputLine buffer = new BufferOutputLine(frames, frames);
		buffer.write(tone);

		double expected = Math.sqrt(sumSquares / frames);
		assertEquals(1.0, buffer.rms().evaluate().toDouble(0) / expected, 1e-4);
	}

	/**
	 * After the first measurements compile the level kernels, measuring again, for any
	 * number of captured frames, compiles no kernel: the line keeps no compiled operation,
	 * and each freshly built measurement producer has the same shape, so the framework's
	 * instruction cache serves it. A repeated measurement of unchanged audio returns the
	 * same value.
	 */
	@Test(timeout = 60000)
	public void repeatedMeasurementCompilesNothing() {
		BufferOutputLine buffer = new BufferOutputLine(1024);
		PackedCollection frame = new PackedCollection(1);
		frame.fill(0.25);
		buffer.write(frame);
		assertEquals(0.25, buffer.peak().evaluate().toDouble(0), 1e-6);
		assertEquals(0.25, buffer.rms().evaluate().toDouble(0), 1e-6);

		long compiles = 0;
		for (int i = 1; i <= 50; i++) {
			frame.fill(i / 100.0);
			buffer.write(frame);

			long compilesBefore = HardwareOperator.cpuCompileCount + HardwareOperator.gpuCompileCount;
			double peak = buffer.peak().evaluate().toDouble(0);
			double rms = buffer.rms().evaluate().toDouble(0);
			double again = buffer.rms().evaluate().toDouble(0);
			compiles += HardwareOperator.cpuCompileCount + HardwareOperator.gpuCompileCount - compilesBefore;

			assertEquals(Math.max(0.25, i / 100.0), peak, 1e-6);
			assertTrue(rms > 0.0);
			assertEquals(rms, again, 0.0);
		}

		assertEquals("kernels compiled by repeated measurement", 0, compiles);
	}

	/**
	 * Once circular writing wraps, the capture is the whole buffer: every frame, including
	 * the oldest ones not overwritten, counts toward the peak, the RMS and the zero
	 * crossings, and the frames written before the wrap are no longer measured.
	 */
	@Test(timeout = 30000)
	public void levelsCoverTheWholeBufferAfterWrapping() {
		BufferOutputLine buffer = new BufferOutputLine(4);
		buffer.write(pack(9.0, 0.5, -0.5, 0.5, -1.0, 0.25));

		assertEquals(6, buffer.getTotalFramesWritten());
		assertEquals(1.0, buffer.peak().evaluate().toDouble(0), 1e-6);
		assertEquals(Math.sqrt((1.0 + 0.0625 + 0.25 + 0.25) / 4), buffer.rms().evaluate().toDouble(0), 1e-6);
		assertEquals(3.0, buffer.zeroCrossings().evaluate().toDouble(0), 0.0);
	}

	/**
	 * Fewer than two zero crossings is not enough to estimate a frequency: a single
	 * crossing, and audio with no crossing at all, both estimate zero, as does a line
	 * with nothing captured.
	 */
	@Test(timeout = 30000)
	public void frequencyNeedsTwoCrossings() {
		BufferOutputLine empty = new BufferOutputLine(16);
		assertEquals(0.0, empty.frequency().evaluate().toDouble(0), 0.0);

		BufferOutputLine oneCrossing = new BufferOutputLine(16);
		oneCrossing.write(pack(0.5, 0.5, -0.5, -0.5));
		assertEquals(1.0, oneCrossing.zeroCrossings().evaluate().toDouble(0), 0.0);
		assertEquals(0.0, oneCrossing.frequency().evaluate().toDouble(0), 0.0);

		BufferOutputLine noCrossing = new BufferOutputLine(16);
		noCrossing.write(pack(0.5, 0.25, 0.75));
		assertEquals(0.0, noCrossing.zeroCrossings().evaluate().toDouble(0), 0.0);
		assertEquals(0.0, noCrossing.frequency().evaluate().toDouble(0), 0.0);
	}

	/**
	 * Over a full second of audio, the zero crossings are exactly those of the samples.
	 */
	@Test(timeout = 60000)
	public void crossingsOfALongCaptureAreExact() {
		int frames = OutputLine.sampleRate;
		PackedCollection tone = generateTestSine(441.0, 0.9, 1.0, frames);
		double[] samples = tone.toArray(0, frames);

		int crossings = 0;
		for (int i = 1; i < frames; i++) {
			if (samples[i - 1] >= 0 != samples[i] >= 0) crossings++;
		}

		BufferOutputLine buffer = new BufferOutputLine(frames, frames);
		buffer.write(tone);

		assertEquals(crossings, buffer.zeroCrossings().evaluate().toDouble(0), 0.0);
	}

	/**
	 * The value of a measurement does not depend on the optimizer: a graph realized
	 * without optimization measures the same as an optimized one. The buffer is short, since
	 * an unoptimized graph inlines the reduction over all of it.
	 */
	@Test(timeout = 60000)
	public void measurementsAgreeWithoutOptimization() {
		BufferOutputLine buffer = new BufferOutputLine(64, 64);
		buffer.write(generateTestSine(5.0, 0.9, 0.5, 64));

		assertEquals(buffer.rms().evaluate().toDouble(0),
				buffer.rms().get().evaluate().toDouble(0), 1e-6);
		assertEquals(buffer.frequency().evaluate().toDouble(0),
				buffer.frequency().get().evaluate().toDouble(0), 1e-6);
	}

	/**
	 * A buffer holding a sample that is not a number is not silent, while such a sample
	 * beyond the capture is not measured.
	 */
	@Test(timeout = 30000)
	public void notANumberIsNotSilence() {
		BufferOutputLine buffer = new BufferOutputLine(16);
		buffer.write(pack(0.0, Double.NaN, 0.0));
		assertEquals(1.0, buffer.nonZeroFrames().evaluate().toDouble(0), 0.0);
		assertThrows(AssertionError.class, () -> assertSilent(buffer));
		assertHasAudio(buffer);

		buffer.destroy();
		assertTrue(Double.isNaN(buffer.getBuffer().toDouble(1)));
		assertSilent(buffer);

		buffer.write(pack(0.5));
		assertEquals(0.5, buffer.peak().evaluate().toDouble(0), 1e-6);
		assertEquals(0.5, buffer.rms().evaluate().toDouble(0), 1e-6);
	}

	/**
	 * A sample that is not a number has no sign, so it takes part in no zero crossing, on
	 * either side and next to either sign: corrupt audio does not measure as a tone.
	 */
	@Test(timeout = 30000)
	public void notANumberIsNotACrossing() {
		BufferOutputLine corrupt = new BufferOutputLine(16);
		corrupt.write(pack(Double.NaN, -0.5, Double.NaN, -0.5, Double.NaN, 0.5, Double.NaN, 0.5));
		assertEquals(0.0, corrupt.zeroCrossings().evaluate().toDouble(0), 0.0);
		assertEquals(0.0, corrupt.frequency().evaluate().toDouble(0), 0.0);

		BufferOutputLine partial = new BufferOutputLine(16);
		partial.write(pack(0.5, -0.5, Double.NaN, 0.0, -0.5));
		assertEquals(2.0, partial.zeroCrossings().evaluate().toDouble(0), 0.0);
	}

	/**
	 * The count of non-zero frames covers positive and negative samples within the capture
	 * only, and separates a silent capture from one with audio.
	 */
	@Test(timeout = 30000)
	public void nonZeroFramesCountsCapturedAudio() {
		BufferOutputLine buffer = new BufferOutputLine(16);
		assertEquals(0.0, buffer.nonZeroFrames().evaluate().toDouble(0), 0.0);

		buffer.write(pack(0.0, 0.0));
		buffer.getBuffer().setMem(9, 0.5);
		assertEquals(0.0, buffer.nonZeroFrames().evaluate().toDouble(0), 0.0);
		assertSilent(buffer);
		assertThrows(AssertionError.class, () -> assertHasAudio(buffer));

		buffer.write(pack(0.5, 0.0, -0.25));
		assertEquals(2.0, buffer.nonZeroFrames().evaluate().toDouble(0), 0.0);
		assertHasAudio(buffer);
		assertThrows(AssertionError.class, () -> assertSilent(buffer));
	}

	/**
	 * The compiled kernels do not belong to one line: once every measurement of one line has
	 * been compiled, another line of the same capacity compiles nothing to measure its own,
	 * different, audio.
	 */
	@Test(timeout = 60000)
	public void anotherLineOfTheSameCapacityCompilesNothing() {
		BufferOutputLine first = new BufferOutputLine(1024, 1024);
		first.write(generateTestSine(8.0, 0.5, 1.0, 1024));
		assertEquals(0.5, first.peak().evaluate().toDouble(0), 1e-6);
		first.rms().evaluate();
		first.zeroCrossings().evaluate();
		first.frequency().evaluate();
		first.nonZeroFrames().evaluate();

		BufferOutputLine second = new BufferOutputLine(1024, 1024);
		second.write(pack(0.5, -0.5, 0.5, -0.5));

		long compilesBefore = HardwareOperator.cpuCompileCount + HardwareOperator.gpuCompileCount;
		double peak = second.peak().evaluate().toDouble(0);
		double rms = second.rms().evaluate().toDouble(0);
		double crossings = second.zeroCrossings().evaluate().toDouble(0);
		double frequency = second.frequency().evaluate().toDouble(0);
		double nonZero = second.nonZeroFrames().evaluate().toDouble(0);
		long compiles = HardwareOperator.cpuCompileCount + HardwareOperator.gpuCompileCount - compilesBefore;

		assertEquals(0.5, peak, 1e-6);
		assertEquals(0.5, rms, 1e-6);
		assertEquals(3.0, crossings, 0.0);
		assertEquals(384.0, frequency, 1e-6);
		assertEquals(4.0, nonZero, 0.0);
		assertEquals("kernels compiled to measure a second line", 0, compiles);
	}

	/**
	 * Two crossings over a known number of captured frames estimate exactly one cycle over
	 * that duration: the estimate divides by the captured frames, not the buffer capacity.
	 */
	@Test(timeout = 30000)
	public void frequencyDividesByTheCapturedDuration() {
		BufferOutputLine buffer = new BufferOutputLine(1000, 1000);
		buffer.write(pack(0.5, -0.5, -0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5));

		assertEquals(2.0, buffer.zeroCrossings().evaluate().toDouble(0), 0.0);
		assertEquals(100.0, buffer.frequency().evaluate().toDouble(0), 1e-6);
	}

	/**
	 * A one-frame buffer has no pair of consecutive frames, so it never counts a zero
	 * crossing, while its peak still measures the single captured frame.
	 */
	@Test(timeout = 30000)
	public void singleFrameBufferHasNoCrossings() {
		BufferOutputLine buffer = new BufferOutputLine(1);
		buffer.write(pack(-0.5));

		assertEquals(0.0, buffer.zeroCrossings().evaluate().toDouble(0), 0.0);
		assertEquals(0.0, buffer.frequency().evaluate().toDouble(0), 0.0);
		assertEquals(0.5, buffer.peak().evaluate().toDouble(0), 1e-6);
	}
}
