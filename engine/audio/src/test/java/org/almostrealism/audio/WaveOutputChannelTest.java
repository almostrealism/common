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

package org.almostrealism.audio;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies the single-frame capture path of {@link WaveOutput} and the three ways
 * captured audio leaves it: {@link WaveOutput#export}, {@link WaveOutput#writeCsv}
 * and {@link WaveOutput#write}, including the write paths that must produce no
 * file.
 *
 * <p>As elsewhere in this class's contract, the reported frame count is one less
 * than the number of frames pushed: the cursor's last advance is not counted.</p>
 */
public class WaveOutputChannelTest extends TestSuiteBase implements CellFeatures {

	/** Sample rate of the outputs under test. */
	private static final int RATE = 8000;

	/** Values pushed, one frame each, into the outputs under test. */
	private static final double[] VALUES = {0.5, -0.25, 0.125, 0.75};

	/**
	 * Pushes every value in {@link #VALUES} into the given channel, one frame each.
	 *
	 * @param out     the output to push into
	 * @param channel the channel to push into
	 * @param scale   the factor applied to every value
	 */
	private void pushAll(WaveOutput out, int channel, double scale) {
		for (double v : VALUES) {
			out.getWriter(channel).push(c(v * scale)).get().run();
		}
	}

	/**
	 * Creates a fresh temporary directory for the files a test writes.
	 *
	 * @return the directory
	 * @throws IOException if it cannot be created
	 */
	private File tempDir() throws IOException {
		File dir = Files.createTempDirectory("wave-output-channel").toFile();
		dir.deleteOnExit();
		return dir;
	}

	/** Single-frame pushes land at consecutive cursor positions and advance the cursor. */
	@Test(timeout = 60000)
	public void framesLandAtConsecutivePositions() {
		WaveOutput out = new WaveOutput(() -> null, 24, RATE, 16, false);

		try {
			pushAll(out, 0, 1.0);

			Assert.assertEquals(VALUES.length, out.getCursor(0).toDouble(0), 0.0);
			Assert.assertEquals(VALUES.length - 1, out.getFrameCount());

			PackedCollection data = out.getChannelData(0).evaluate();
			for (int i = 0; i < VALUES.length; i++) {
				Assert.assertEquals("frame " + i, VALUES[i], data.toDouble(i), 1e-6);
			}

			out.reset();
			Assert.assertEquals("reset rewinds the cursor", 0.0, out.getCursor(0).toDouble(0), 0.0);
		} finally {
			out.destroy();
		}
	}

	/** A stereo output has two independently addressed channels and no third. */
	@Test(timeout = 60000)
	public void stereoChannelsAreIndependent() {
		WaveOutput out = new WaveOutput(() -> null, 24, RATE, 16, true);

		try {
			Assert.assertEquals(2, out.getChannelCount());
			Assert.assertNull(out.getChannelData(2));
			Assert.assertFalse(out.isCircular());

			pushAll(out, 0, 1.0);
			pushAll(out, 1, -1.0);

			PackedCollection left = out.getChannelData(0).evaluate();
			PackedCollection right = out.getChannelData(1).evaluate();
			for (int i = 0; i < VALUES.length; i++) {
				Assert.assertEquals(VALUES[i], left.toDouble(i), 1e-6);
				Assert.assertEquals(-VALUES[i], right.toDouble(i), 1e-6);
			}
		} finally {
			out.destroy();
		}
	}

	/** A circular output wraps its cursor at the buffer size. */
	@Test(timeout = 60000)
	public void circularCursorWraps() {
		WaveOutput out = new WaveOutput(() -> null, 24, RATE, 3, false);
		out.setCircular(true);

		try {
			Assert.assertTrue(out.isCircular());
			pushAll(out, 0, 1.0);

			Assert.assertEquals("four pushes into three slots wrap to 1",
					1.0, out.getCursor(0).toDouble(0), 0.0);
			Assert.assertEquals("the fourth frame overwrote slot 0",
					VALUES[3], out.getChannelData(0).evaluate().toDouble(0), 1e-6);
		} finally {
			out.destroy();
		}
	}

	/** Export copies the captured channel buffer into the destination. */
	@Test(timeout = 60000)
	public void exportCopiesTheChannel() {
		WaveOutput out = new WaveOutput(() -> null, 24, RATE, 8, false);

		try {
			pushAll(out, 0, 2.0);

			PackedCollection destination = new PackedCollection(8);
			out.export(0, destination).get().run();

			for (int i = 0; i < VALUES.length; i++) {
				Assert.assertEquals(2.0 * VALUES[i], destination.toDouble(i), 1e-6);
			}
			Assert.assertEquals("unwritten frames stay zero", 0.0, destination.toDouble(7), 0.0);
		} finally {
			out.destroy();
		}
	}

	/**
	 * A destination shorter than the channel buffer receives the leading frames of the
	 * channel, as many as it holds, and nothing is written past its end.
	 */
	@Test(timeout = 60000)
	public void exportIntoShorterDestinationCopiesLeadingFrames() {
		WaveOutput out = new WaveOutput(() -> null, 24, RATE, 8, false);
		PackedCollection backing = new PackedCollection(6);

		try {
			pushAll(out, 0, 2.0);
			backing.fill(-9.0);

			PackedCollection destination = backing.range(shape(3));
			out.export(0, destination).get().run();

			for (int i = 0; i < 3; i++) {
				Assert.assertEquals("frame " + i, 2.0 * VALUES[i], backing.toDouble(i), 1e-6);
			}
			for (int i = 3; i < 6; i++) {
				Assert.assertEquals("past the destination " + i, -9.0, backing.toDouble(i), 0.0);
			}
		} finally {
			backing.destroy();
			out.destroy();
		}
	}

	/**
	 * A destination longer than the channel buffer receives the whole channel in its
	 * leading range and keeps its remaining values.
	 */
	@Test(timeout = 60000)
	public void exportIntoLongerDestinationKeepsTheRemainder() {
		WaveOutput out = new WaveOutput(() -> null, 24, RATE, 5, false);
		PackedCollection destination = new PackedCollection(9);

		try {
			pushAll(out, 0, 2.0);
			destination.fill(-9.0);

			out.export(0, destination).get().run();

			for (int i = 0; i < VALUES.length; i++) {
				Assert.assertEquals("frame " + i, 2.0 * VALUES[i], destination.toDouble(i), 1e-6);
			}
			Assert.assertEquals("unwritten channel frame", 0.0, destination.toDouble(4), 0.0);
			for (int i = 5; i < 9; i++) {
				Assert.assertEquals("past the channel " + i, -9.0, destination.toDouble(i), 0.0);
			}
		} finally {
			destination.destroy();
			out.destroy();
		}
	}

	/** The CSV export writes one "index,value" line per counted frame. */
	@Test(timeout = 60000)
	public void csvListsEachCountedFrame() throws IOException {
		File csv = new File(tempDir(), "channel.csv");
		WaveOutput out = new WaveOutput(() -> null, 24, RATE, 16, false);

		try {
			pushAll(out, 0, 1.0);
			out.writeCsv(0, csv).get().run();

			List<String> lines = Files.readAllLines(csv.toPath()).stream()
					.filter(l -> !l.isEmpty()).toList();
			Assert.assertEquals(VALUES.length - 1, lines.size());
			for (int i = 0; i < lines.size(); i++) {
				String[] parts = lines.get(i).split(",");
				Assert.assertEquals(String.valueOf(i), parts[0]);
				Assert.assertEquals(VALUES[i], Double.parseDouble(parts[1]), 1e-6);
			}
		} finally {
			out.destroy();
		}
	}

	/**
	 * A mono output is written as a two-channel WAV with the mono channel
	 * duplicated, holding the counted frames at the output's sample rate.
	 */
	@Test(timeout = 60000)
	public void monoWavDuplicatesTheChannel() throws IOException {
		File wavFile = new File(tempDir(), "mono.wav");
		WaveOutput out = new WaveOutput(() -> wavFile, 24, RATE, 16, false);

		try {
			pushAll(out, 0, 1.0);
			out.write().get().run();
		} finally {
			out.destroy();
		}

		Assert.assertTrue(wavFile.exists());
		try (WavFile wav = WavFile.openWavFile(wavFile)) {
			Assert.assertEquals(2, wav.getNumChannels());
			Assert.assertEquals(RATE, wav.getSampleRate());
			int frames = (int) wav.getNumFrames();
			Assert.assertEquals(VALUES.length - 1, frames);

			double[][] samples = new double[2][frames];
			wav.readFrames(samples, frames);
			for (int i = 0; i < frames; i++) {
				Assert.assertEquals(VALUES[i], samples[0][i], 1e-4);
				Assert.assertEquals("mono is duplicated", samples[0][i], samples[1][i], 0.0);
			}
		}
	}

	/** A stereo output keeps its channels distinct in the written WAV. */
	@Test(timeout = 60000)
	public void stereoWavKeepsBothChannels() throws IOException {
		File wavFile = new File(tempDir(), "stereo.wav");
		WaveOutput out = new WaveOutput(() -> wavFile, 16, RATE, 16, true);

		try {
			pushAll(out, 0, 1.0);
			pushAll(out, 1, -1.0);
			out.write().get().run();
		} finally {
			out.destroy();
		}

		try (WavFile wav = WavFile.openWavFile(wavFile)) {
			int frames = (int) wav.getNumFrames();
			Assert.assertEquals(VALUES.length - 1, frames);

			double[][] samples = new double[2][frames];
			wav.readFrames(samples, frames);
			for (int i = 0; i < frames; i++) {
				Assert.assertEquals(VALUES[i], samples[0][i], 1e-4);
				Assert.assertEquals(-VALUES[i], samples[1][i], 1e-4);
			}
		}
	}

	/** Writing an output that has captured no counted frames creates no file. */
	@Test(timeout = 60000)
	public void nothingCapturedWritesNoFile() throws IOException {
		File wavFile = new File(tempDir(), "empty.wav");
		WaveOutput out = new WaveOutput(() -> wavFile, 24, RATE, 16, false);

		try {
			out.write().get().run();
			Assert.assertFalse(wavFile.exists());

			out.getWriter(0).push(c(0.5)).get().run();
			Assert.assertEquals(0, out.getFrameCount());
			out.write().get().run();
			Assert.assertFalse("a single push is not yet a counted frame", wavFile.exists());
		} finally {
			out.destroy();
		}
	}

	/**
	 * Writing an output whose file supplier yields no file completes without writing.
	 * The supplier is counted so the test observes that write() actually reached the
	 * destination lookup (rather than returning early for lack of frames) and then
	 * returned without failing.
	 */
	@Test(timeout = 60000)
	public void missingDestinationWritesNothing() {
		AtomicInteger lookups = new AtomicInteger();
		WaveOutput out = new WaveOutput(() -> {
			lookups.incrementAndGet();
			return null;
		}, 24, RATE, 16, false);

		try {
			pushAll(out, 0, 1.0);
			out.write().get().run();
			Assert.assertEquals("frames remain captured", VALUES.length - 1, out.getFrameCount());
			Assert.assertEquals("the destination is looked up exactly once", 1, lookups.get());
		} finally {
			out.destroy();
		}
	}
}
