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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.ExplicitIndexTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import com.sun.management.UnixOperatingSystemMXBean;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Behavioral tests for {@link WavFile}, the low-level PCM WAV reader/writer.
 *
 * <p>{@link WavFile} is pure host-side file I/O — it does not build a computation
 * graph — so these tests exercise it directly: header metadata accessors, the
 * signed 16-bit and unsigned 8-bit normalization paths, the several
 * array/buffer read and write shapes, RIFF word-alignment padding, partial
 * reads/writes, and the header/parameter validation error paths.</p>
 */
public class WavFileTest extends TestSuiteBase {

	/** Sample rate used for most fixtures. */
	private static final long SAMPLE_RATE = 44100L;

	/**
	 * Tolerance for 16-bit round-trip normalization. The write path scales by
	 * 32767 while the read path scales by 32768, so a written normalized value
	 * returns within roughly one part in 32768.
	 */
	private static final double TOL_16 = 1.0 / 16000.0;

	/**
	 * Creates a temporary file that is deleted on JVM exit.
	 *
	 * @return a fresh temp file path with a {@code .wav} suffix
	 * @throws IOException if the temp file cannot be created
	 */
	private File tempWav() throws IOException {
		File f = File.createTempFile("ar-wavfile-test", ".wav");
		f.deleteOnExit();
		return f;
	}

	/**
	 * A {@code [channels, frames]} collection is written channel by channel, in the layout the
	 * {@code double[][]} overload uses, and reads back as the same samples.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void roundTripCollectionStereo() throws IOException {
		File file = tempWav();
		double[][] out = {
				{0.0, 0.5, -0.5, 0.999, -0.999},
				{0.25, -0.25, 0.75, -0.75, 0.1}
		};

		try (PackedCollection audio = pack(
				0.0, 0.5, -0.5, 0.999, -0.999,
				0.25, -0.25, 0.75, -0.75, 0.1).reshape(2, 5)) {
			try (WavFile wav = WavFile.newWavFile(file, 2, 5, 16, SAMPLE_RATE)) {
				Assert.assertEquals(5, wav.writeFrames(audio));
			}
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals(2, wav.getNumChannels());
			Assert.assertEquals(5, wav.getNumFrames());

			double[][] in = new double[2][5];
			Assert.assertEquals(5, wav.readFrames(in, 5));

			for (int c = 0; c < 2; c++) {
				for (int f = 0; f < 5; f++) {
					Assert.assertEquals("channel " + c + " frame " + f,
							out[c][f], in[c][f], TOL_16);
				}
			}
		}
	}

	/**
	 * Samples held frame-major are written in logical channel/frame order by reordering them with a
	 * kernel first. The buffer is a {@code [frames, channels]} memory layout, so a contiguous read
	 * would interleave the channels; applying the permutation as a computation produces a
	 * {@code [channels, frames]} collection whose memory is restructured, which is what the writer
	 * accepts.
	 *
	 * <p>The reordering is applied to the regular source, not to a permuted view of it. Wrapping a
	 * view in a provider and copying it into a destination is refused by {@code CollectionProvider.into},
	 * because a flat copy would move the view's backing memory in its own order and discard the
	 * reordering, so the permutation belongs in the computation.</p>
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void roundTripPermutedCollectionRespectsLogicalOrder() throws IOException {
		File file = tempWav();
		double[][] out = {
				{0.0, 0.1, 0.2, 0.3, 0.4},
				{-0.1, -0.2, -0.3, -0.4, -0.5}
		};

		try (PackedCollection frameMajor = pack(
				0.0, -0.1, 0.1, -0.2, 0.2, -0.3, 0.3, -0.4, 0.4, -0.5).reshape(5, 2);
			 PackedCollection audio = new PackedCollection(shape(2, 5))) {
			cp(frameMajor).permute(1, 0).get().into(audio).evaluate();
			Assert.assertTrue("the materialized collection should be regular",
					audio.getShape().isRegular());

			try (WavFile wav = WavFile.newWavFile(file, 2, 5, 16, SAMPLE_RATE)) {
				Assert.assertEquals(5, wav.writeFrames(audio));
			}
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals(2, wav.getNumChannels());
			Assert.assertEquals(5, wav.getNumFrames());

			double[][] in = new double[2][5];
			Assert.assertEquals(5, wav.readFrames(in, 5));

			for (int c = 0; c < 2; c++) {
				for (int f = 0; f < 5; f++) {
					Assert.assertEquals("channel " + c + " frame " + f,
							out[c][f], in[c][f], TOL_16);
				}
			}
		}
	}

	/**
	 * A one-dimensional collection is written as a single channel.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void roundTripCollectionMono() throws IOException {
		File file = tempWav();
		try (PackedCollection audio = pack(0.0, 0.5, -0.5, 0.25);
			 WavFile wav = WavFile.newWavFile(file, 1, 4, 16, SAMPLE_RATE)) {
			Assert.assertEquals(4, wav.writeFrames(audio));
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals(1, wav.getNumChannels());

			double[][] in = new double[1][4];
			Assert.assertEquals(4, wav.readFrames(in, 4));
			Assert.assertEquals(0.5, in[0][1], TOL_16);
			Assert.assertEquals(-0.5, in[0][2], TOL_16);
		}
	}

	/**
	 * A collection whose channel count disagrees with the file's is rejected rather than written
	 * into the wrong layout.
	 *
	 * @throws IOException if the file cannot be created
	 */
	@Test(timeout = 60000)
	public void collectionChannelMismatchIsRejected() throws IOException {
		File file = tempWav();
		PackedCollection audio = pack(0.0, 0.5, -0.5, 0.25).reshape(2, 2);

		try (WavFile wav = WavFile.newWavFile(file, 1, 2, 16, SAMPLE_RATE)) {
			wav.writeFrames(audio);
			Assert.fail("a two-channel collection was written to a one-channel file");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("channel"));
		} finally {
			audio.destroy();
		}
	}

	/**
	 * A collection with more frames than the file has remaining is rejected, and rejected before
	 * anything is written, so a caller who miscounted gets an error rather than a short file. The
	 * {@code double[][]} overloads remain available to a caller who wants to write what fits and be
	 * told how far it got.
	 *
	 * @throws IOException if the file cannot be created
	 */
	@Test(timeout = 60000)
	public void oversizedCollectionIsRejected() throws IOException {
		File file = tempWav();

		try (PackedCollection audio = pack(
				0.1, 0.2, 0.3, 0.4, 0.5,
				-0.1, -0.2, -0.3, -0.4, -0.5).reshape(2, 5);
			 WavFile wav = WavFile.newWavFile(file, 2, 3, 16, SAMPLE_RATE)) {
			try {
				wav.writeFrames(audio);
				Assert.fail("a five-frame collection was written to a three-frame file");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage().contains("room for"));
			}

			Assert.assertEquals("nothing should have been written", 3, wav.getFramesRemaining());
		}
	}

	/**
	 * A collection that views other memory through a reordering shape is rejected, naming what to do
	 * instead, rather than being rearranged one element at a time on the host.
	 *
	 * @throws IOException if the file cannot be created
	 */
	@Test(timeout = 60000)
	public void viewOfOtherMemoryIsRejected() throws IOException {
		File file = tempWav();

		try (PackedCollection frameMajor = pack(
				0.0, -0.1, 0.1, -0.2, 0.2, -0.3, 0.3, -0.4, 0.4, -0.5).reshape(5, 2);
			 WavFile wav = WavFile.newWavFile(file, 2, 5, 16, SAMPLE_RATE)) {
			PackedCollection view = frameMajor.reshape(frameMajor.getShape().permute(1, 0));
			Assert.assertFalse("permuted shape should be irregular", view.getShape().isRegular());

			try {
				wav.writeFrames(view);
				Assert.fail("a view of other memory was written");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage().contains("view of other memory"));
			}
		}
	}

	/**
	 * A collection whose outer shape is regular but which reads its memory through a
	 * {@link org.almostrealism.hardware.MemoryData#getMemOrdering() memory ordering} inherited from a
	 * delegate is rejected, just as an irregularly shaped view is. Checking only
	 * {@link TraversalPolicy#isRegular()} would admit it and then fall back to one device read per
	 * sample while writing backing-memory order, so the memory ordering is inspected as well.
	 *
	 * @throws IOException if the file cannot be created
	 */
	@Test(timeout = 60000)
	public void inheritedMemoryOrderingIsRejected() throws IOException {
		File file = tempWav();

		try (PackedCollection values = pack(0.0, 0.1, 0.2, 0.3);
			 PackedCollection indices = pack(2, 0, 3, 1);
			 WavFile wav = WavFile.newWavFile(file, 1, 4, 16, SAMPLE_RATE)) {
			ExplicitIndexTraversalOrdering order = new ExplicitIndexTraversalOrdering(indices);
			PackedCollection ordered = new PackedCollection(shape(4), 0, values, 0, order);
			PackedCollection view = new PackedCollection(shape(4), 0, ordered, 0);

			Assert.assertTrue("the view's outer shape should be regular", view.getShape().isRegular());
			Assert.assertNotNull("the view should inherit the delegate's memory ordering",
					view.getMemOrdering());

			try {
				wav.writeFrames(view);
				Assert.fail("a collection with an inherited memory ordering was written");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage().contains("view of other memory"));
			}
		}
	}

	/**
	 * Writing a collection to a file opened for reading is rejected by the writer-state check before
	 * anything about the collection is examined or copied: a collection whose channel count also
	 * disagrees with the file's still fails with the state error, not the channel error.
	 *
	 * @throws IOException if the file cannot be created or opened
	 */
	@Test(timeout = 60000)
	public void collectionWriteToReaderIsRejected() throws IOException {
		File file = tempWav();
		try (PackedCollection mono = pack(0.0, 0.5);
			 WavFile wav = WavFile.newWavFile(file, 1, 2, 16, SAMPLE_RATE)) {
			Assert.assertEquals(2, wav.writeFrames(mono));
		}

		PackedCollection stereo = pack(0.0, 0.5, -0.5, 0.25).reshape(2, 2);

		try (WavFile wav = WavFile.openWavFile(file)) {
			wav.writeFrames(stereo);
			Assert.fail("a collection was written to a file opened for reading");
		} catch (IOException expected) {
			Assert.assertTrue(expected.getMessage().contains("Cannot write"));
		} finally {
			stereo.destroy();
		}
	}

	/**
	 * Returns a one-element collection that reports a shape with no dimensions. A backing
	 * {@link PackedCollection} cannot hold a zero-dimensional shape (its size would be zero), so
	 * the shape is reported by overriding {@link PackedCollection#getShape()}.
	 *
	 * @return a collection whose shape has no dimensions
	 */
	private static PackedCollection shapelessCollection() {
		return new PackedCollection(1) {
			@Override
			public TraversalPolicy getShape() {
				return new TraversalPolicy(true);
			}
		};
	}

	/**
	 * A collection whose shape has no dimensions is neither {@code [channels, frames]} nor
	 * {@code [frames]}, so it is rejected with the documented shape error rather than reaching a
	 * {@code length(-1)} lookup on an empty shape. The collection comes from
	 * {@link #shapelessCollection()}, which is enough to drive the guard.
	 *
	 * @throws IOException if the file cannot be created
	 */
	@Test(timeout = 60000)
	public void collectionWithoutDimensionsIsRejected() throws IOException {
		File file = tempWav();
		PackedCollection audio = shapelessCollection();

		try (WavFile wav = WavFile.newWavFile(file, 1, 1, 16, SAMPLE_RATE)) {
			wav.writeFrames(audio);
			Assert.fail("a zero-dimensional collection was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("[channels, frames] or [frames]"));
		} finally {
			audio.destroy();
		}
	}

	/**
	 * Writes a two-channel signed 16-bit file and reads it back, asserting the
	 * normalized samples survive the round trip and the header metadata matches
	 * what was written.
	 */
	@Test(timeout = 60000)
	public void roundTrip16BitStereo() throws IOException {
		File file = tempWav();
		double[][] out = {
				{0.0, 0.5, -0.5, 0.999, -0.999},
				{0.25, -0.25, 0.75, -0.75, 0.1}
		};

		try (WavFile wav = WavFile.newWavFile(file, 2, out[0].length, 16, SAMPLE_RATE)) {
			int written = wav.writeFrames(out);
			Assert.assertEquals(5, written);
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals(2, wav.getNumChannels());
			Assert.assertEquals(5, wav.getNumFrames());
			Assert.assertEquals(SAMPLE_RATE, wav.getSampleRate());
			Assert.assertEquals(16, wav.getValidBits());
			Assert.assertEquals(5.0 / SAMPLE_RATE, wav.getDuration(), 1e-12);

			double[][] in = new double[2][5];
			int read = wav.readFrames(in, 5);
			Assert.assertEquals(5, read);

			for (int c = 0; c < 2; c++) {
				for (int f = 0; f < 5; f++) {
					Assert.assertEquals("channel " + c + " frame " + f,
							out[c][f], in[c][f], TOL_16);
				}
			}
		}
	}

	/**
	 * Verifies the unsigned 8-bit path: the write offset/scale and the read
	 * offset/scale invert one another at the range endpoints, so the extreme
	 * values -1.0 and +1.0 survive the round trip. The midpoint does not survive
	 * exactly — 8-bit quantization truncates the written 127.5 to 127, so 0.0
	 * maps back to roughly -0.004 — hence only the two endpoints are asserted.
	 */
	@Test(timeout = 60000)
	public void roundTrip8BitEndpoints() throws IOException {
		File file = tempWav();
		double[][] out = {{-1.0, 1.0, -1.0, 1.0}};

		try (WavFile wav = WavFile.newWavFile(file, 1, out[0].length, 8, 22050L)) {
			wav.writeFrames(out);
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals(1, wav.getNumChannels());
			Assert.assertEquals(8, wav.getValidBits());
			Assert.assertEquals(22050L, wav.getSampleRate());

			double[][] in = new double[1][4];
			wav.readFrames(in, 4);
			Assert.assertArrayEquals(out[0], in[0], 1e-9);
		}
	}

	/**
	 * Exercises the integer sample path (no normalization): raw sample values
	 * written via the channel-indexed int overload are returned bit-for-bit.
	 */
	@Test(timeout = 60000)
	public void roundTripIntSamples() throws IOException {
		File file = tempWav();
		int[][] out = {{0, 1000, -1000, 32000, -32000}};

		try (WavFile wav = WavFile.newWavFile(file, 1, out[0].length, 16, SAMPLE_RATE)) {
			wav.writeFrames(out, out[0].length);
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			int[][] in = new int[1][5];
			int read = wav.readFrames(in, 5);
			Assert.assertEquals(5, read);
			Assert.assertArrayEquals(out[0], in[0]);
		}
	}

	/**
	 * Exercises the long sample path via the flat (interleaved) overloads for a
	 * two-channel file.
	 */
	@Test(timeout = 60000)
	public void roundTripLongInterleaved() throws IOException {
		File file = tempWav();
		long[] out = {5L, -5L, 100L, -100L, 20000L, -20000L};

		try (WavFile wav = WavFile.newWavFile(file, 2, 3, 16, SAMPLE_RATE)) {
			int written = wav.writeFrames(out, 3);
			Assert.assertEquals(3, written);
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			long[] in = new long[6];
			int read = wav.readFrames(in, 3);
			Assert.assertEquals(3, read);
			Assert.assertArrayEquals(out, in);
		}
	}

	/**
	 * Reads normalized samples into channel-major {@link DoubleBuffer} and
	 * {@link FloatBuffer} staging views and checks the de-interleaving layout,
	 * where channel {@code c}, frame {@code f} lands at {@code c * stride + f}.
	 */
	@Test(timeout = 60000)
	public void readIntoNioBuffers() throws IOException {
		File file = tempWav();
		double[][] out = {
				{0.5, -0.5, 0.25},
				{-0.5, 0.5, -0.25}
		};

		try (WavFile wav = WavFile.newWavFile(file, 2, 3, 16, SAMPLE_RATE)) {
			wav.writeFrames(out);
		}

		int stride = 3;
		try (WavFile wav = WavFile.openWavFile(file)) {
			DoubleBuffer db = DoubleBuffer.allocate(2 * stride);
			int read = wav.readFrames(db, stride, 3);
			Assert.assertEquals(3, read);
			for (int c = 0; c < 2; c++) {
				for (int f = 0; f < 3; f++) {
					Assert.assertEquals(out[c][f], db.get(c * stride + f), TOL_16);
				}
			}
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			FloatBuffer fb = FloatBuffer.allocate(2 * stride);
			int read = wav.readFrames(fb, stride, 3);
			Assert.assertEquals(3, read);
			for (int c = 0; c < 2; c++) {
				for (int f = 0; f < 3; f++) {
					Assert.assertEquals(out[c][f], fb.get(c * stride + f), (float) TOL_16);
				}
			}
		}
	}

	/**
	 * Verifies that requesting more frames than remain returns only the frames
	 * available and that {@link WavFile#getFramesRemaining()} tracks progress.
	 */
	@Test(timeout = 60000)
	public void partialReadStopsAtEnd() throws IOException {
		File file = tempWav();
		double[][] out = {{0.1, 0.2, 0.3}};

		try (WavFile wav = WavFile.newWavFile(file, 1, 3, 16, SAMPLE_RATE)) {
			wav.writeFrames(out);
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals(3, wav.getFramesRemaining());

			double[][] first = new double[1][2];
			Assert.assertEquals(2, wav.readFrames(first, 2));
			Assert.assertEquals(1, wav.getFramesRemaining());

			double[][] rest = new double[1][5];
			Assert.assertEquals(1, wav.readFrames(rest, 5));
			Assert.assertEquals(0, wav.getFramesRemaining());
		}
	}

	/**
	 * A write that supplies more frames than the file was declared to hold stops
	 * once the declared frame count is reached, returning the count actually
	 * written, and the persisted samples match the truncated prefix.
	 */
	@Test(timeout = 60000)
	public void writeStopsAtDeclaredFrameCount() throws IOException {
		File file = tempWav();
		double[][] out = {{0.1, 0.2, 0.3, 0.4, 0.5}};

		try (WavFile wav = WavFile.newWavFile(file, 1, 3, 16, SAMPLE_RATE)) {
			int written = wav.writeFrames(out, 5);
			Assert.assertEquals(3, written);
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals(3, wav.getNumFrames());
			double[][] in = new double[1][3];
			Assert.assertEquals(3, wav.readFrames(in, 3));
			Assert.assertEquals(0.1, in[0][0], TOL_16);
			Assert.assertEquals(0.2, in[0][1], TOL_16);
			Assert.assertEquals(0.3, in[0][2], TOL_16);
		}
	}

	/**
	 * An odd number of 8-bit mono frames produces an odd data-chunk size, which
	 * forces the RIFF word-alignment padding byte on close. The file must still
	 * reopen cleanly and report the original (odd) frame count.
	 */
	@Test(timeout = 60000)
	public void wordAlignmentPaddingRoundTrips() throws IOException {
		File file = tempWav();
		double[][] out = {{-1.0, 1.0, -1.0}};

		try (WavFile wav = WavFile.newWavFile(file, 1, 3, 8, SAMPLE_RATE)) {
			wav.writeFrames(out);
		}

		Assert.assertEquals(48L, file.length());

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals(3, wav.getNumFrames());
			double[][] in = new double[1][3];
			Assert.assertEquals(3, wav.readFrames(in, 3));
			Assert.assertArrayEquals(out[0], in[0], 1e-9);
		}
	}

	/**
	 * Writing to an output stream with no backing {@link File} produces a valid
	 * RIFF/WAVE byte stream of the expected total length beginning with the
	 * ASCII {@code RIFF} magic.
	 */
	@Test(timeout = 60000)
	public void writeToStreamProducesExpectedByteCount() throws IOException {
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		double[][] out = {{0.0, 0.5, -0.5, 0.25}};

		try (WavFile wav = WavFile.newWavFile(bos, 1, 4, 16, SAMPLE_RATE)) {
			wav.writeFrames(out);
		}

		byte[] bytes = bos.toByteArray();
		Assert.assertEquals(52, bytes.length);
		Assert.assertEquals('R', bytes[0]);
		Assert.assertEquals('I', bytes[1]);
		Assert.assertEquals('F', bytes[2]);
		Assert.assertEquals('F', bytes[3]);
	}

	/**
	 * After {@link WavFile#close()}, the instance is in the CLOSED state and any
	 * further read must be rejected.
	 */
	@Test(timeout = 60000)
	public void readAfterCloseIsRejected() throws IOException {
		File file = tempWav();
		try (WavFile wav = WavFile.newWavFile(file, 1, 2, 16, SAMPLE_RATE)) {
			wav.writeFrames(new double[][]{{0.1, 0.2}});
		}

		WavFile wav = WavFile.openWavFile(file);
		wav.close();
		try {
			wav.readFrames(new double[1][1], 1);
			Assert.fail("Expected IOException reading from a closed WavFile");
		} catch (IOException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}

	/**
	 * A WavFile opened for reading rejects write calls, and one opened for
	 * writing rejects read calls.
	 */
	@Test(timeout = 60000)
	public void stateMismatchIsRejected() throws IOException {
		File file = tempWav();

		WavFile writer = WavFile.newWavFile(file, 1, 2, 16, SAMPLE_RATE);
		try {
			writer.readFrames(new double[1][1], 1);
			Assert.fail("Expected IOException reading from a writing WavFile");
		} catch (IOException expected) {
			Assert.assertNotNull(expected.getMessage());
		} finally {
			writer.writeFrames(new double[][]{{0.0, 0.0}});
			writer.close();
		}

		try (WavFile reader = WavFile.openWavFile(file)) {
			try {
				reader.writeFrames(new double[][]{{0.0}});
				Assert.fail("Expected IOException writing to a reading WavFile");
			} catch (IOException expected) {
				Assert.assertNotNull(expected.getMessage());
			}
		}
	}

	/**
	 * {@link WavFile#newWavFile} validates its parameters and rejects an illegal
	 * channel count.
	 */
	@Test(timeout = 60000)
	public void newWavFileRejectsZeroChannels() throws IOException {
		try {
			WavFile.newWavFile(new ByteArrayOutputStream(), 0, 4, 16, SAMPLE_RATE);
			Assert.fail("Expected IOException for zero channels");
		} catch (IOException expected) {
			Assert.assertTrue(expected.getMessage().toLowerCase().contains("channels"));
		}
	}

	/**
	 * {@link WavFile#newWavFile} rejects a bit depth below the supported minimum.
	 */
	@Test(timeout = 60000)
	public void newWavFileRejectsTooFewValidBits() throws IOException {
		try {
			WavFile.newWavFile(new ByteArrayOutputStream(), 1, 4, 1, SAMPLE_RATE);
			Assert.fail("Expected IOException for validBits < 2");
		} catch (IOException expected) {
			Assert.assertTrue(expected.getMessage().toLowerCase().contains("valid bits"));
		}
	}

	/**
	 * {@link WavFile#newWavFile} rejects a negative frame count.
	 */
	@Test(timeout = 60000)
	public void newWavFileRejectsNegativeFrames() throws IOException {
		try {
			WavFile.newWavFile(new ByteArrayOutputStream(), 1, -1, 16, SAMPLE_RATE);
			Assert.fail("Expected IOException for negative frame count");
		} catch (IOException expected) {
			Assert.assertTrue(expected.getMessage().toLowerCase().contains("frames"));
		}
	}

	/**
	 * Opening a file whose first twelve bytes are not a RIFF/WAVE header fails
	 * with an error rather than returning a malformed WavFile.
	 */
	@Test(timeout = 60000)
	public void openRejectsNonWavContent() throws IOException {
		File file = tempWav();
		try (FileOutputStream fos = new FileOutputStream(file)) {
			fos.write(new byte[]{'N', 'O', 'T', 'A', 'W', 'A', 'V', 'F', 'I', 'L', 'E', '!', 0, 0});
		}

		try {
			WavFile.openWavFile(file);
			Assert.fail("Expected IOException opening non-WAV content");
		} catch (IOException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}

	/**
	 * Opening a file shorter than the twelve-byte header fails cleanly.
	 */
	@Test(timeout = 60000)
	public void openRejectsTruncatedHeader() throws IOException {
		File file = tempWav();
		try (FileOutputStream fos = new FileOutputStream(file)) {
			fos.write(new byte[]{'R', 'I', 'F', 'F'});
		}

		try {
			WavFile.openWavFile(file);
			Assert.fail("Expected IOException opening truncated header");
		} catch (IOException expected) {
			Assert.assertTrue(expected.getMessage().toLowerCase().contains("header"));
		}
	}

	/**
	 * Exercises the flat (interleaved) {@code double[]} and {@code int[]} read
	 * and write overloads for a mono file.
	 */
	@Test(timeout = 60000)
	public void roundTripFlatDoubleAndInt() throws IOException {
		File dfile = tempWav();
		double[] dout = {0.0, 0.5, -0.5, 0.25};
		try (WavFile wav = WavFile.newWavFile(dfile, 1, 4, 16, SAMPLE_RATE)) {
			Assert.assertEquals(4, wav.writeFrames(dout, 4));
		}
		try (WavFile wav = WavFile.openWavFile(dfile)) {
			double[] din = new double[4];
			Assert.assertEquals(4, wav.readFrames(din, 4));
			Assert.assertArrayEquals(dout, din, TOL_16);
		}

		File ifile = tempWav();
		int[] iout = {0, 500, -500, 12345};
		try (WavFile wav = WavFile.newWavFile(ifile, 1, 4, 16, SAMPLE_RATE)) {
			Assert.assertEquals(4, wav.writeFrames(iout, 4));
		}
		try (WavFile wav = WavFile.openWavFile(ifile)) {
			int[] iin = new int[4];
			Assert.assertEquals(4, wav.readFrames(iin, 4));
			Assert.assertArrayEquals(iout, iin);
		}
	}

	/**
	 * Exercises the nonzero-offset read and write overloads. Writing starts
	 * partway into the source buffer and reading fills the destination partway
	 * in, so the untouched prefix and suffix retain their initialized values.
	 * This covers the {@code (buffer, offset, count)} forms directly rather than
	 * only through the offset-0 convenience delegations.
	 */
	@Test(timeout = 60000)
	public void nonzeroOffsetReadAndWrite() throws IOException {
		// Flat interleaved (mono): write frames from source index 2 onward.
		File flat = tempWav();
		double[] src = {9.9, 9.9, 0.1, -0.2, 0.3};
		try (WavFile wav = WavFile.newWavFile(flat, 1, 3, 16, SAMPLE_RATE)) {
			Assert.assertEquals(3, wav.writeFrames(src, 2, 3));
		}
		try (WavFile wav = WavFile.openWavFile(flat)) {
			double[] dst = {7.0, 7.0, 0.0, 0.0, 0.0, 7.0};
			Assert.assertEquals(3, wav.readFrames(dst, 2, 3));
			Assert.assertEquals(7.0, dst[0], 0.0);
			Assert.assertEquals(7.0, dst[1], 0.0);
			Assert.assertEquals(0.1, dst[2], TOL_16);
			Assert.assertEquals(-0.2, dst[3], TOL_16);
			Assert.assertEquals(0.3, dst[4], TOL_16);
			Assert.assertEquals(7.0, dst[5], 0.0);
		}

		// Channel-indexed (stereo): write starting at frame offset 1 in each channel.
		File chan = tempWav();
		double[][] cout = {
				{5.5, 0.4, -0.4},
				{5.5, -0.6, 0.6}
		};
		try (WavFile wav = WavFile.newWavFile(chan, 2, 2, 16, SAMPLE_RATE)) {
			Assert.assertEquals(2, wav.writeFrames(cout, 1, 2));
		}
		try (WavFile wav = WavFile.openWavFile(chan)) {
			double[][] cin = {
					{3.0, 0.0, 0.0},
					{3.0, 0.0, 0.0}
			};
			Assert.assertEquals(2, wav.readFrames(cin, 1, 2));
			Assert.assertEquals(3.0, cin[0][0], 0.0);
			Assert.assertEquals(3.0, cin[1][0], 0.0);
			Assert.assertEquals(0.4, cin[0][1], TOL_16);
			Assert.assertEquals(-0.4, cin[0][2], TOL_16);
			Assert.assertEquals(-0.6, cin[1][1], TOL_16);
			Assert.assertEquals(0.6, cin[1][2], TOL_16);
		}
	}

	/**
	 * Exercises the channel-indexed {@code long[][]} read and write overloads.
	 */
	@Test(timeout = 60000)
	public void roundTripLongChannelIndexed() throws IOException {
		File file = tempWav();
		long[][] out = {
				{1L, -2L, 3L},
				{-10L, 20L, -30L}
		};

		try (WavFile wav = WavFile.newWavFile(file, 2, 3, 16, SAMPLE_RATE)) {
			Assert.assertEquals(3, wav.writeFrames(out, 3));
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			long[][] in = new long[2][3];
			Assert.assertEquals(3, wav.readFrames(in, 3));
			Assert.assertArrayEquals(out[0], in[0]);
			Assert.assertArrayEquals(out[1], in[1]);
		}
	}

	/**
	 * The zero-argument {@link WavFile#writeFrames(double[][])} convenience
	 * writes every frame supplied, inferred from the buffer length.
	 */
	@Test(timeout = 60000)
	public void writeFramesConvenienceWritesAllFrames() throws IOException {
		File file = tempWav();
		double[][] out = {{0.1, -0.1, 0.2, -0.2, 0.3}};

		try (WavFile wav = WavFile.newWavFile(file, 1, 5, 16, SAMPLE_RATE)) {
			Assert.assertEquals(5, wav.writeFrames(out));
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals(5, wav.getNumFrames());
			double[][] in = new double[1][5];
			Assert.assertEquals(5, wav.readFrames(in, 5));
			Assert.assertArrayEquals(out[0], in[0], TOL_16);
		}
	}

	/**
	 * {@link WavFile#display(PrintStream)} reports the parsed header fields.
	 */
	@Test(timeout = 60000)
	public void displayReportsHeaderFields() throws IOException {
		File file = tempWav();
		try (WavFile wav = WavFile.newWavFile(file, 2, 7, 16, SAMPLE_RATE)) {
			wav.writeFrames(new double[][]{new double[7], new double[7]});
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			ByteArrayOutputStream bos = new ByteArrayOutputStream();
			wav.display(new PrintStream(bos, true, StandardCharsets.UTF_8));
			String text = bos.toString(StandardCharsets.UTF_8);
			Assert.assertTrue(text.contains("Channels: 2"));
			Assert.assertTrue(text.contains("Frames: 7"));
			Assert.assertTrue(text.contains("Sample Rate: " + SAMPLE_RATE));
			Assert.assertTrue(text.contains("Valid Bits: 16"));
		}
	}

	/**
	 * Writing and then reading more than one internal buffer's worth of audio
	 * exercises the buffer-flush path on write and the buffer-refill path on
	 * read; the first and last samples must still survive the round trip.
	 */
	@Test(timeout = 60000)
	public void largeBufferRoundTrips() throws IOException {
		File file = tempWav();
		int frames = 4000;
		double[][] out = {new double[frames]};
		for (int i = 0; i < frames; i++) {
			out[0][i] = ((i % 2 == 0) ? 1 : -1) * (0.5 + 0.25 * (i % 3));
		}

		try (WavFile wav = WavFile.newWavFile(file, 1, frames, 16, SAMPLE_RATE)) {
			Assert.assertEquals(frames, wav.writeFrames(out));
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			double[][] in = new double[1][frames];
			Assert.assertEquals(frames, wav.readFrames(in, frames));
			Assert.assertEquals(out[0][0], in[0][0], TOL_16);
			Assert.assertEquals(out[0][frames - 1], in[0][frames - 1], TOL_16);
			Assert.assertEquals(out[0][2047], in[0][2047], TOL_16);
			Assert.assertEquals(out[0][2048], in[0][2048], TOL_16);
		}
	}

	/**
	 * Normalized samples outside {@code [-1.0, 1.0]} — which a mix routinely
	 * produces when it peaks slightly over full scale — must saturate at full
	 * scale of the same polarity. Converting them without a clamp overflows the
	 * sample's byte width, and the truncated bits wrap around to a near
	 * full-scale sample of the opposite sign: a loud click in the written file
	 * instead of ordinary clipping. Checked at the signed 16-bit and 24-bit
	 * depths and at the unsigned 8-bit depth, whose offset encoding wraps too.
	 */
	@Test(timeout = 60000)
	public void outOfRangeSamplesSaturateInsteadOfWrapping() throws IOException {
		double[] out = {1.01, -1.01, 1.5, -1.5, 2.0, -2.0};

		for (int bits : new int[] {8, 16, 24}) {
			File file = tempWav();
			try (WavFile wav = WavFile.newWavFile(file, 1, out.length, bits, SAMPLE_RATE)) {
				Assert.assertEquals(out.length, wav.writeFrames(new double[][] {out}));
			}

			try (WavFile wav = WavFile.openWavFile(file)) {
				double[][] in = new double[1][out.length];
				Assert.assertEquals(out.length, wav.readFrames(in, out.length));

				for (int i = 0; i < out.length; i++) {
					Assert.assertEquals(bits + "-bit sample " + i + " (written " + out[i] + ")",
							Math.signum(out[i]), in[0][i], TOL_16);
				}
			}
		}
	}

	/**
	 * The same saturation guarantee applies to the flat interleaved
	 * {@code double[]} write overload, which converts samples through a separate
	 * call site from the channel-indexed one. A two-channel buffer whose frames
	 * peak over full scale in both channels must clip to full scale of the
	 * matching polarity, not wrap to the opposite sign.
	 */
	@Test(timeout = 60000)
	public void outOfRangeSamplesSaturateOnFlatWritePath() throws IOException {
		double[] interleaved = {1.01, -1.01, -1.5, 1.5, 2.0, -2.0};
		int frames = interleaved.length / 2;

		File file = tempWav();
		try (WavFile wav = WavFile.newWavFile(file, 2, frames, 16, SAMPLE_RATE)) {
			Assert.assertEquals(frames, wav.writeFrames(interleaved, frames));
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			double[] in = new double[interleaved.length];
			Assert.assertEquals(frames, wav.readFrames(in, frames));

			for (int i = 0; i < interleaved.length; i++) {
				Assert.assertEquals("sample " + i + " (written " + interleaved[i] + ")",
						Math.signum(interleaved[i]), in[i], TOL_16);
			}
		}
	}

	/**
	 * A RIFF container whose type id is not {@code WAVE} is rejected.
	 */
	@Test(timeout = 60000)
	public void openRejectsWrongRiffType() throws IOException {
		File file = tempWav();
		try (FileOutputStream fos = new FileOutputStream(file)) {
			fos.write(new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'X', 'A', 'V', 'E'});
		}

		try {
			WavFile.openWavFile(file);
			Assert.fail("Expected IOException for wrong RIFF type id");
		} catch (IOException expected) {
			Assert.assertTrue(expected.getMessage().toLowerCase().contains("riff type"));
		}
	}

	/**
	 * A header whose declared chunk size does not match the file length is
	 * rejected.
	 */
	@Test(timeout = 60000)
	public void openRejectsChunkSizeMismatch() throws IOException {
		File file = tempWav();
		try (FileOutputStream fos = new FileOutputStream(file)) {
			fos.write(new byte[]{'R', 'I', 'F', 'F', 99, 0, 0, 0, 'W', 'A', 'V', 'E'});
		}

		try {
			WavFile.openWavFile(file);
			Assert.fail("Expected IOException for chunk size mismatch");
		} catch (IOException expected) {
			Assert.assertTrue(expected.getMessage().toLowerCase().contains("size"));
		}
	}

	/**
	 * A file whose header is rejected does not leak the input stream opened to
	 * read it: opening the same malformed file many times leaves the process's
	 * open file-descriptor count where it was. The count is read from the platform
	 * MXBean, which reports it on Unix-like systems.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void rejectedHeaderClosesStream() throws IOException {
		File file = tempWav();
		try (FileOutputStream fos = new FileOutputStream(file)) {
			fos.write(new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'X', 'A', 'V', 'E'});
		}

		OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
		UnixOperatingSystemMXBean unix = os instanceof UnixOperatingSystemMXBean u ? u : null;
		long before = unix == null ? 0 : unix.getOpenFileDescriptorCount();

		int attempts = 500;
		int rejected = 0;
		for (int i = 0; i < attempts; i++) {
			try {
				WavFile.openWavFile(file);
			} catch (IOException expected) {
				rejected++;
			}
		}

		Assert.assertEquals(attempts, rejected);
		if (unix != null) {
			long after = unix.getOpenFileDescriptorCount();
			Assert.assertTrue("open descriptors grew from " + before + " to " + after,
					after - before < attempts / 10);
		}
	}

	/**
	 * Reads a little-endian signed 32-bit integer from a byte array.
	 *
	 * @param bytes the byte array
	 * @param pos   the starting offset
	 * @return the value
	 */
	private static int leInt(byte[] bytes, int pos) {
		return (bytes[pos] & 0xFF) | ((bytes[pos + 1] & 0xFF) << 8)
				| ((bytes[pos + 2] & 0xFF) << 16) | ((bytes[pos + 3] & 0xFF) << 24);
	}

	/**
	 * Writes a little-endian value of the given width into a byte array.
	 *
	 * @param bytes    the byte array
	 * @param pos      the starting offset
	 * @param value    the value to write
	 * @param numBytes the number of bytes to write
	 */
	private static void putLe(byte[] bytes, int pos, long value, int numBytes) {
		for (int b = 0; b < numBytes; b++) {
			bytes[pos + b] = (byte) (value & 0xFF);
			value >>= 8;
		}
	}

	/**
	 * Writing with a root note emits a standard {@code smpl} chunk, positioned after the format
	 * chunk and before the data chunk, that carries the MIDI unity note, a zero pitch fraction, the
	 * sample period derived from the sample rate, and no sample loops. The RIFF container size in the
	 * header stays consistent with the file length, and the reader exposes the unity note.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void samplerChunkRecordsUnityNoteWithCorrectRiffSize() throws IOException {
		File file = tempWav();
		double[][] out = {{0.0, 0.5, -0.5}, {0.25, -0.25, 0.75}};

		try (WavFile wav = WavFile.newWavFile(file, 2, 3, 16, SAMPLE_RATE, new WavFile.SamplerInfo(69))) {
			Assert.assertEquals(3, wav.writeFrames(out));
		}

		byte[] bytes = Files.readAllBytes(file.toPath());

		Assert.assertEquals((int) (file.length() - 8), leInt(bytes, 4));
		Assert.assertEquals('s', bytes[36]);
		Assert.assertEquals('m', bytes[37]);
		Assert.assertEquals('p', bytes[38]);
		Assert.assertEquals('l', bytes[39]);
		Assert.assertEquals(36, leInt(bytes, 40));
		Assert.assertEquals("manufacturer", 0, leInt(bytes, 44));
		Assert.assertEquals("product", 0, leInt(bytes, 48));
		Assert.assertEquals("sample period", (int) (1_000_000_000.0 / SAMPLE_RATE), leInt(bytes, 52));
		Assert.assertEquals("unity note", 69, leInt(bytes, 56));
		Assert.assertEquals("pitch fraction", 0, leInt(bytes, 60));
		Assert.assertEquals("num sample loops", 0, leInt(bytes, 72));
		Assert.assertEquals("sampler data", 0, leInt(bytes, 76));

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals(69, wav.getUnityNote());
			Assert.assertEquals(0, wav.getPitchFraction());
			Assert.assertEquals(3, wav.getNumFrames());

			double[][] in = new double[2][3];
			Assert.assertEquals(3, wav.readFrames(in, 3));
			for (int c = 0; c < 2; c++) {
				for (int f = 0; f < 3; f++) {
					Assert.assertEquals("channel " + c + " frame " + f, out[c][f], in[c][f], TOL_16);
				}
			}
		}
	}

	/**
	 * A file written with a null {@link WavFile.SamplerInfo} is byte-for-byte identical to one written
	 * through the overload that predates sampler metadata, so the default write path is unchanged.
	 *
	 * @throws IOException if a file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void nullSamplerInfoMatchesLegacyBytes() throws IOException {
		double[][] out = {{0.0, 0.5, -0.5, 0.25, -0.25}};

		File legacy = tempWav();
		try (WavFile wav = WavFile.newWavFile(legacy, 1, 5, 16, SAMPLE_RATE)) {
			wav.writeFrames(out);
		}

		File withNull = tempWav();
		try (WavFile wav = WavFile.newWavFile(withNull, 1, 5, 16, SAMPLE_RATE, null)) {
			wav.writeFrames(out);
		}

		Assert.assertArrayEquals(Files.readAllBytes(legacy.toPath()),
				Files.readAllBytes(withNull.toPath()));

		try (WavFile wav = WavFile.openWavFile(legacy)) {
			Assert.assertEquals("a file with no smpl chunk reports no unity note", -1, wav.getUnityNote());
		}
	}

	/**
	 * A single sample loop requested through {@link WavFile.SamplerInfo#looping} is written as a loop
	 * record in the {@code smpl} chunk, the loop count becomes one, and the RIFF size accounts for the
	 * extra loop record.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void samplerChunkWritesRequestedLoop() throws IOException {
		File file = tempWav();
		double[][] out = {{0.1, 0.2, 0.3, 0.4}};

		try (WavFile wav = WavFile.newWavFile(file, 1, 4, 16, SAMPLE_RATE,
				WavFile.SamplerInfo.looping(48, 0, 1, 3))) {
			wav.writeFrames(out);
		}

		byte[] bytes = Files.readAllBytes(file.toPath());

		Assert.assertEquals((int) (file.length() - 8), leInt(bytes, 4));
		Assert.assertEquals(36 + 24, leInt(bytes, 40));
		Assert.assertEquals("unity note", 48, leInt(bytes, 56));
		Assert.assertEquals("num sample loops", 1, leInt(bytes, 72));
		Assert.assertEquals("loop start", 1, leInt(bytes, 88));
		Assert.assertEquals("loop end", 3, leInt(bytes, 92));

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals(48, wav.getUnityNote());
			Assert.assertEquals(4, wav.getNumFrames());
		}
	}

	/**
	 * A {@code smpl} chunk whose data carries sampler-specific bytes after the fixed fields — which
	 * the RIFF specification permits — is parsed by reading the fixed fields and skipping the rest,
	 * so the MIDI unity note is read and the following data chunk is still found at the right offset.
	 * This exercises the chunk parser's skip of trailing bytes within a {@code smpl} chunk.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void samplerChunkWithTrailingDataSkipsToDataChunk() throws IOException {
		File file = tempWav();

		// RIFF/WAVE header, a 16-byte PCM format chunk, a smpl chunk of 36 fixed bytes plus 8 bytes
		// of trailing sampler-specific data, and a 4-byte (two mono 16-bit frames) data chunk.
		byte[] b = new byte[100];
		b[0] = 'R'; b[1] = 'I'; b[2] = 'F'; b[3] = 'F';
		putLe(b, 4, 92, 4);
		b[8] = 'W'; b[9] = 'A'; b[10] = 'V'; b[11] = 'E';

		b[12] = 'f'; b[13] = 'm'; b[14] = 't'; b[15] = ' ';
		putLe(b, 16, 16, 4);
		putLe(b, 20, 1, 2);        // PCM compression code
		putLe(b, 22, 1, 2);        // mono
		putLe(b, 24, SAMPLE_RATE, 4);
		putLe(b, 28, SAMPLE_RATE * 2, 4);  // byte rate
		putLe(b, 32, 2, 2);        // block align
		putLe(b, 34, 16, 2);       // valid bits

		b[36] = 's'; b[37] = 'm'; b[38] = 'p'; b[39] = 'l';
		putLe(b, 40, 44, 4);       // 36 fixed bytes + 8 trailing
		putLe(b, 56, 60, 4);       // MIDI unity note, at offset 12 of the smpl data (byte 44 + 12)

		b[88] = 'd'; b[89] = 'a'; b[90] = 't'; b[91] = 'a';
		putLe(b, 92, 4, 4);        // two 16-bit mono frames

		try (FileOutputStream fos = new FileOutputStream(file)) {
			fos.write(b);
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			Assert.assertEquals("unity note read from the fixed smpl fields", 60, wav.getUnityNote());
			Assert.assertEquals("trailing smpl bytes skipped to reach the data chunk", 2, wav.getNumFrames());
		}
	}

	/**
	 * Writes a minimal mono PCM WAV file whose format chunk declares the given bit depth, holding
	 * the given 24-bit container samples exactly as they are to appear in the data chunk.
	 *
	 * @param file      the file to write
	 * @param validBits the bits per sample the format chunk declares
	 * @param samples   the 24-bit container values, one per frame
	 * @throws IOException if the file cannot be written
	 */
	private static void writeMono24BitContainerWav(File file, int validBits, int[] samples) throws IOException {
		int dataBytes = 3 * samples.length;
		byte[] b = new byte[44 + dataBytes];
		b[0] = 'R'; b[1] = 'I'; b[2] = 'F'; b[3] = 'F';
		putLe(b, 4, 36 + dataBytes, 4);
		b[8] = 'W'; b[9] = 'A'; b[10] = 'V'; b[11] = 'E';

		b[12] = 'f'; b[13] = 'm'; b[14] = 't'; b[15] = ' ';
		putLe(b, 16, 16, 4);
		putLe(b, 20, 1, 2);
		putLe(b, 22, 1, 2);
		putLe(b, 24, SAMPLE_RATE, 4);
		putLe(b, 28, SAMPLE_RATE * 3, 4);
		putLe(b, 32, 3, 2);
		putLe(b, 34, validBits, 2);

		b[36] = 'd'; b[37] = 'a'; b[38] = 't'; b[39] = 'a';
		putLe(b, 40, dataBytes, 4);
		for (int i = 0; i < samples.length; i++) {
			putLe(b, 44 + 3 * i, samples[i], 3);
		}

		try (FileOutputStream fos = new FileOutputStream(file)) {
			fos.write(b);
		}
	}

	/**
	 * A PCM WAV sample narrower than its byte container is stored left-justified, with the unused
	 * low bits zero, so a 20-bit sample occupies the top 20 bits of three bytes. Such a file must
	 * normalise against the container's range, as the AIFF reader does for its left-justified
	 * samples, so that half scale reads as 0.5 rather than 8.0.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void twentyBitSamplesNormaliseLeftJustified() throws IOException {
		File file = tempWav();
		int half = 1 << 18;
		writeMono24BitContainerWav(file, 20, new int[] {
				half << 4, -half << 4, ((1 << 19) - 1) << 4, -(1 << 19) << 4 });

		try (WavFile wav = WavFile.openWavFile(file)) {
			double[][] in = new double[1][4];
			Assert.assertEquals(4, wav.readFrames(in, 4));
			Assert.assertEquals("half scale", 0.5, in[0][0], 1e-6);
			Assert.assertEquals("negative half scale", -0.5, in[0][1], 1e-6);
			Assert.assertEquals("positive full scale", 1.0, in[0][2], 1e-5);
			Assert.assertEquals("negative full scale", -1.0, in[0][3], 1e-6);
		}
	}

	/**
	 * Writing at a bit depth narrower than its byte container produces standard left-justified
	 * samples, whose unused low bits are zero, and the file reads back to the values written.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void twentyBitWriteStoresLeftJustifiedSamples() throws IOException {
		File file = tempWav();
		double[][] out = {{0.5, -0.5}};

		try (WavFile wav = WavFile.newWavFile(file, 1, 2, 20, SAMPLE_RATE)) {
			Assert.assertEquals(2, wav.writeFrames(out));
		}

		byte[] bytes = Files.readAllBytes(file.toPath());
		Assert.assertEquals("unused low bits of the first sample", 0, bytes[44] & 0x0F);
		Assert.assertEquals("unused low bits of the second sample", 0, bytes[47] & 0x0F);

		int first = (bytes[44] & 0xFF) | ((bytes[45] & 0xFF) << 8) | (bytes[46] << 16);
		Assert.assertEquals("half scale in the top 20 bits", 0.5, first / (double) (1 << 23), 1e-5);

		try (WavFile wav = WavFile.openWavFile(file)) {
			double[][] in = new double[1][2];
			Assert.assertEquals(2, wav.readFrames(in, 2));
			Assert.assertEquals(0.5, in[0][0], 1e-5);
			Assert.assertEquals(-0.5, in[0][1], 1e-5);
		}
	}

	/**
	 * Unsigned samples narrower than a byte are written left-justified, with the unused low bits
	 * zero, and read back against the valid-bit range: 4-bit full scale is stored as {@code 0xF0}
	 * and reads back as 1.0 rather than the 0.882 a whole-byte scale would give.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void fourBitUnsignedRoundTripsLeftJustified() throws IOException {
		File file = tempWav();
		double[][] out = {{1.0, -1.0, 0.5, -0.5}};

		try (WavFile wav = WavFile.newWavFile(file, 1, 4, 4, SAMPLE_RATE)) {
			Assert.assertEquals(4, wav.getPaddingBits());
			Assert.assertEquals(4, wav.writeFrames(out));
		}

		byte[] bytes = Files.readAllBytes(file.toPath());
		Assert.assertEquals("positive full scale", 0xF0, bytes[44] & 0xFF);
		Assert.assertEquals("negative full scale", 0x00, bytes[45] & 0xFF);
		for (int i = 44; i < 48; i++) {
			Assert.assertEquals("unused low bits of sample " + (i - 44), 0, bytes[i] & 0x0F);
		}

		try (WavFile wav = WavFile.openWavFile(file)) {
			double[][] in = new double[1][4];
			Assert.assertEquals(4, wav.readFrames(in, 4));
			Assert.assertEquals(1.0, in[0][0], 1e-12);
			Assert.assertEquals(-1.0, in[0][1], 1e-12);
			Assert.assertEquals(0.5, in[0][2], 1.0 / 7.5);
			Assert.assertEquals(-0.5, in[0][3], 1.0 / 7.5);
		}
	}

	/**
	 * Above 53 bits the signed maximum rounds up to a power of two when held as a double, so the
	 * quantised full-scale value must be capped before it is left-justified: otherwise +1.0 at 55
	 * bits, or at 57 to 63 bits, is shifted into the container's sign bit and written as negative
	 * full scale. Every depth around those widths must round-trip both full scales and half scale.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void wideDepthsKeepFullScalePositive() throws IOException {
		double[] out = {1.0, -1.0, 0.5, -0.5};

		for (int bits : new int[] {53, 54, 55, 56, 57, 60, 63, 64}) {
			File file = tempWav();
			try (WavFile wav = WavFile.newWavFile(file, 1, out.length, bits, SAMPLE_RATE)) {
				Assert.assertEquals(out.length, wav.writeFrames(new double[][] {out}));
			}

			try (WavFile wav = WavFile.openWavFile(file)) {
				double[][] in = new double[1][out.length];
				Assert.assertEquals(out.length, wav.readFrames(in, out.length));

				for (int i = 0; i < out.length; i++) {
					Assert.assertEquals(bits + "-bit sample " + i + " (written " + out[i] + ")",
							out[i], in[0][i], 1e-9);
				}
			}
		}
	}

	/**
	 * Eight-bit unsigned samples fill their byte, so they have no padding bits and full scale is
	 * stored as {@code 0xFF} and read back as 1.0, as before narrower depths were left-justified.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void eightBitUnsignedHasNoPaddingAndRoundTrips() throws IOException {
		File file = tempWav();
		double[][] out = {{1.0, -1.0}};

		try (WavFile wav = WavFile.newWavFile(file, 1, 2, 8, SAMPLE_RATE)) {
			Assert.assertEquals(0, wav.getPaddingBits());
			Assert.assertEquals(2, wav.writeFrames(out));
		}

		byte[] bytes = Files.readAllBytes(file.toPath());
		Assert.assertEquals(0xFF, bytes[44] & 0xFF);
		Assert.assertEquals(0x00, bytes[45] & 0xFF);

		try (WavFile wav = WavFile.openWavFile(file)) {
			double[][] in = new double[1][2];
			Assert.assertEquals(2, wav.readFrames(in, 2));
			Assert.assertEquals(1.0, in[0][0], 1e-12);
			Assert.assertEquals(-1.0, in[0][1], 1e-12);
		}
	}

	/**
	 * A data chunk that appears before the format chunk is rejected, because the
	 * format information is required to interpret the data.
	 */
	@Test(timeout = 60000)
	public void openRejectsDataBeforeFormat() throws IOException {
		File file = tempWav();
		try (FileOutputStream fos = new FileOutputStream(file)) {
			fos.write(new byte[]{
					'R', 'I', 'F', 'F', 12, 0, 0, 0, 'W', 'A', 'V', 'E',
					'd', 'a', 't', 'a', 0, 0, 0, 0
			});
		}

		try {
			WavFile.openWavFile(file);
			Assert.fail("Expected IOException for data chunk before format chunk");
		} catch (IOException expected) {
			Assert.assertTrue(expected.getMessage().toLowerCase().contains("format"));
		}
	}
}
