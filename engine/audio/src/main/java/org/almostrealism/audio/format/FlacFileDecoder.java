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

package org.almostrealism.audio.format;

import org.almostrealism.audio.data.WaveData;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Arrays;

/**
 * Reads FLAC files with a self-contained decoder (no external library and no
 * service-provider discovery, so it behaves identically on any classpath).
 *
 * <p>The header is the {@code STREAMINFO} metadata block, which gives the sample
 * rate, channel count, bit depth and total frame count without touching audio
 * frames. Decoding supports every subframe type (constant, verbatim, fixed and
 * LPC prediction), both residual coding methods with escape partitions, wasted
 * bits, and all four channel assignments (independent, left/side, side/right
 * and mid/side), for bit depths up to 32.</p>
 *
 * <p>Samples are normalised by {@code 2^(bitsPerSample - 1)}, the same scaling
 * {@link org.almostrealism.audio.WavFile} applies to signed WAV samples, so a
 * lossless FLAC and a WAV of the same master decode to the same values.</p>
 *
 * <p>A stream whose {@code STREAMINFO} leaves the total frame count unknown
 * (zero, which only streamed encodes produce) is counted by decoding it, so the
 * header always reports the frame count a decode produces. A stream that does
 * declare its length must hold exactly that much audio: fewer frames is a
 * truncated stream and more (a frame running past the total, or another frame
 * after it) is rejected, never silently dropped. Non-frame data after the last
 * frame, such as a trailing tag, is ignored, whether or not the total is
 * declared.</p>
 */
final class FlacFileDecoder implements AudioFileDecoder {
	/** Sample rates selected by the 4-bit frame-header code, indexed by code. */
	private static final int[] SAMPLE_RATE_CODES = {
			0, 88200, 176400, 192000, 8000, 16000, 22050, 24000, 32000, 44100, 48000, 96000 };

	/** Bit depths selected by the 3-bit frame-header code; 0 means "from STREAMINFO", -1 reserved. */
	private static final int[] SAMPLE_SIZE_CODES = { 0, 8, 12, -1, 16, 20, 24, 32 };

	/** Coefficients of the fixed predictors, indexed by order. */
	private static final int[][] FIXED_COEFFICIENTS = {
			{}, { 1 }, { 2, -1 }, { 3, -3, 1 }, { 4, -6, 4, -1 } };

	/** Frames per channel the output buffer starts with before it grows with decoded audio. */
	private static final int INITIAL_CAPACITY = 1 << 16;

	/** The largest number of frames per channel a decode can hold (a Java array bound). */
	private static final int MAX_FRAMES = Integer.MAX_VALUE - 8;

	@Override
	public AudioFileHeader readHeader(File file) throws IOException {
		try (InputStream in = open(file)) {
			FlacBitReader reader = new FlacBitReader(in);
			StreamInfo info = readMetadata(reader, file);

			long frames = info.totalFrames;
			if (frames == 0) frames = walkFrames(reader, info, file, DISCARD);
			return new AudioFileHeader(info.sampleRate, info.channels, frames);
		}
	}

	@Override
	public WaveData decode(File file) throws IOException {
		try (InputStream in = open(file)) {
			FlacBitReader reader = new FlacBitReader(in);
			StreamInfo info = readMetadata(reader, file);
			return PcmStaging.stage(decodeSamples(reader, info, file), info.sampleRate);
		}
	}

	/**
	 * Decodes every audio frame on the host, discarding the samples, because a
	 * FLAC header (STREAMINFO, at the start of the file) reads cleanly even when
	 * the audio frames after it are truncated or damaged. Each block is checked and
	 * counted as it is decoded; no buffer for the whole stream is allocated.
	 */
	@Override
	public AudioFileHeader validate(File file) throws IOException {
		try (InputStream in = open(file)) {
			FlacBitReader reader = new FlacBitReader(in);
			StreamInfo info = readMetadata(reader, file);
			long frames = walkFrames(reader, info, file, DISCARD);
			return new AudioFileHeader(info.sampleRate, info.channels, frames);
		}
	}

	/**
	 * Opens a file for buffered reading.
	 *
	 * @param file the file
	 * @return the stream
	 * @throws IOException if the file cannot be opened
	 */
	private static InputStream open(File file) throws IOException {
		return new BufferedInputStream(Files.newInputStream(file.toPath()), 1 << 16);
	}

	/**
	 * Reads the stream marker and every metadata block, keeping {@code STREAMINFO}
	 * and leaving the reader at the first audio frame. A leading ID3v2 tag, which
	 * some tools prepend, is skipped.
	 *
	 * @param reader the reader, at the start of the file
	 * @param file   the file, for messages
	 * @return the stream properties
	 * @throws IOException if the file is not a FLAC stream
	 */
	private static StreamInfo readMetadata(FlacBitReader reader, File file) throws IOException {
		int marker = reader.readUnsigned(32);

		if ((marker >>> 8) == 0x494433) {
			// "ID3" and the major version byte are the marker just read; the
			// 10-byte header continues with the minor version, the flags and
			// the four-byte syncsafe size, in that order
			reader.readUnsigned(8);
			int flags = reader.readUnsigned(8);
			int size = 0;
			for (int i = 0; i < 4; i++) size = (size << 7) | (reader.readUnsigned(8) & 0x7F);
			if ((flags & 0x10) != 0) size += 10;
			for (int i = 0; i < size; i++) reader.readUnsigned(8);
			marker = reader.readUnsigned(32);
		}

		if (marker != 0x664C6143) {
			throw new IOException("Not a FLAC stream (missing fLaC marker): " + file.getName());
		}

		StreamInfo info = null;
		boolean last = false;

		while (!last) {
			last = reader.readUnsigned(1) == 1;
			int type = reader.readUnsigned(7);
			int length = reader.readUnsigned(24);

			if (type == 0) {
				if (length < 34) throw new IOException("Malformed STREAMINFO in " + file.getName());
				info = readStreamInfo(reader);
				length -= 34;
			} else if (type == 127) {
				throw new IOException("Invalid metadata block in " + file.getName());
			}

			for (int i = 0; i < length; i++) reader.readUnsigned(8);
		}

		if (info == null) throw new IOException("No STREAMINFO block in " + file.getName());
		return info;
	}

	/**
	 * Reads the 34-byte body of a {@code STREAMINFO} block.
	 *
	 * @param reader the reader, at the start of the block body
	 * @return the stream properties
	 * @throws IOException if the stream ends first
	 */
	private static StreamInfo readStreamInfo(FlacBitReader reader) throws IOException {
		// Minimum and maximum block size, then minimum and maximum frame size
		reader.readUnsigned(16);
		reader.readUnsigned(16);
		reader.readUnsigned(24);
		reader.readUnsigned(24);
		int sampleRate = reader.readUnsigned(20);
		int channels = reader.readUnsigned(3) + 1;
		int bitsPerSample = reader.readUnsigned(5) + 1;
		long totalFrames = ((long) reader.readUnsigned(4) << 32) | (reader.readUnsigned(32) & 0xFFFFFFFFL);
		// MD5 signature of the decoded audio
		for (int i = 0; i < 16; i++) reader.readUnsigned(8);

		return new StreamInfo(sampleRate, channels, bitsPerSample, totalFrames);
	}

	/**
	 * Decodes every audio frame into normalised planar samples.
	 *
	 * @param reader the reader, at the first audio frame
	 * @param info   the stream properties
	 * @param file   the file, for messages
	 * @return samples indexed {@code [channel][frame]}
	 * @throws IOException if a frame is malformed or the stream ends inside a frame
	 */
	private static float[][] decodeSamples(FlacBitReader reader, StreamInfo info, File file) throws IOException {
		SampleBuffer buffer = new SampleBuffer(info);
		return buffer.toArray(walkFrames(reader, info, file, buffer::append));
	}

	/**
	 * Decodes every audio frame in turn, handing each decoded block to a sink,
	 * and checks the stream as a whole: it must hold at least one frame and, when
	 * {@code STREAMINFO} declares a total, exactly that many frames. Only one block
	 * is held at a time, so the memory this needs is independent of the stream's
	 * length; whatever the sink keeps is its own.
	 *
	 * <p>Once the declared total is reached, data that is not another audio frame
	 * (such as a trailing tag) ends the stream; another frame is audio beyond the
	 * declared length and is rejected. A stream of unknown length ends the same way
	 * after its first decoded block, so a trailing tag is ignored there too, while an
	 * empty or malformed stream still fails on its first frame.</p>
	 *
	 * @param reader the reader, at the first audio frame
	 * @param info   the stream properties
	 * @param file   the file, for messages
	 * @param sink   receives each block with the number of frames before it
	 * @return the number of frames per channel decoded
	 * @throws IOException if a frame is malformed, the stream ends inside a frame,
	 *                     or the frame count disagrees with {@code STREAMINFO}
	 */
	private static int walkFrames(FlacBitReader reader, StreamInfo info, File file,
								  BlockSink sink) throws IOException {
		if (info.sampleRate <= 0) throw new IOException("Invalid sample rate in " + file.getName());

		long expected = info.totalFrames;
		if (expected > MAX_FRAMES) {
			throw new IOException("FLAC stream declares too many frames (" + expected + ") in " + file.getName());
		}

		int written = 0;

		while (!reader.atEnd()) {
			// After the expected audio, anything but a frame sync (e.g. a trailing tag) ends the stream
			boolean complete = expected > 0 ? written == expected : written > 0;
			if (complete && !reader.atFrameSync()) break;

			long[][] block = decodeFrame(reader, info, file);
			long total = written + (long) block[0].length;

			if (expected > 0 && total > expected) {
				throw new IOException("FLAC stream holds more audio than STREAMINFO declares (at least "
						+ total + " of " + expected + " frames) in " + file.getName());
			}

			if (total > MAX_FRAMES) throw new IOException("FLAC stream is too long to decode: " + file.getName());

			sink.accept(block, written);
			written = (int) total;
		}

		if (written == 0) {
			throw new IOException("No FLAC audio frames in " + file.getName());
		}

		if (expected > 0 && written < expected) {
			throw new IOException("Truncated FLAC stream (" + written + " of "
					+ expected + " frames) in " + file.getName());
		}

		return written;
	}

	/** Receives the decoded blocks of a stream, in order. */
	@FunctionalInterface
	private interface BlockSink {
		/**
		 * Receives one decoded block.
		 *
		 * @param block  the block's integer samples, indexed {@code [channel][sample]}
		 * @param offset the number of frames per channel decoded before this block
		 */
		void accept(long[][] block, int offset);
	}

	/** A sink that keeps nothing, for walks that only check and count the frames. */
	private static final BlockSink DISCARD = (block, offset) -> { };

	/**
	 * Collects decoded blocks as normalised planar samples in a buffer that starts
	 * small and grows with decoded audio, because the declared total is untrusted
	 * until the frames are decoded.
	 */
	private static final class SampleBuffer {
		/** The divisor that normalises an integer sample to {@code [-1.0, 1.0]}. */
		private final double scale;

		/** The largest number of frames per channel the buffer may need to hold. */
		private final int maximum;

		/** The samples collected so far, indexed {@code [channel][frame]}. */
		private float[][] out;

		/**
		 * Creates an empty buffer for a stream.
		 *
		 * @param info the stream properties
		 */
		private SampleBuffer(StreamInfo info) {
			this.scale = Math.scalb(1.0, info.bitsPerSample - 1);
			this.maximum = info.totalFrames > 0 ? (int) info.totalFrames : MAX_FRAMES;
			this.out = new float[info.channels][Math.min(maximum, INITIAL_CAPACITY)];
		}

		/**
		 * Normalises a block into the buffer, enlarging it if needed.
		 *
		 * @param block  the block's integer samples, indexed {@code [channel][sample]}
		 * @param offset the frame at which the block starts
		 */
		private void append(long[][] block, int offset) {
			int size = block[0].length;

			if (offset + size > out[0].length) {
				// The walk bounds every block end by maximum, so this cannot overflow it
				int length = (int) Math.min(maximum, Math.max(offset + size, out[0].length * 2L));
				for (int c = 0; c < out.length; c++) out[c] = Arrays.copyOf(out[c], length);
			}

			for (int c = 0; c < out.length; c++) {
				long[] channel = block[c];
				float[] target = out[c];
				for (int i = 0; i < size; i++) {
					target[offset + i] = (float) (channel[i] / scale);
				}
			}
		}

		/**
		 * Returns the collected samples, trimmed to the decoded length.
		 *
		 * @param frames the number of frames per channel decoded
		 * @return samples indexed {@code [channel][frame]}
		 */
		private float[][] toArray(int frames) {
			if (frames != out[0].length) {
				for (int c = 0; c < out.length; c++) out[c] = Arrays.copyOf(out[c], frames);
			}

			return out;
		}
	}

	/**
	 * Decodes one audio frame, including channel decorrelation.
	 *
	 * @param reader the reader, at a frame header
	 * @param info   the stream properties
	 * @param file   the file, for messages
	 * @return the frame's samples as integers, indexed {@code [channel][sample]}
	 * @throws IOException if the frame is malformed
	 */
	private static long[][] decodeFrame(FlacBitReader reader, StreamInfo info, File file) throws IOException {
		if (reader.readUnsigned(14) != 0x3FFE) {
			throw new IOException("Lost FLAC frame sync in " + file.getName());
		}

		reader.readUnsigned(2);
		int blockSizeCode = reader.readUnsigned(4);
		int sampleRateCode = reader.readUnsigned(4);
		int assignment = reader.readUnsigned(4);
		int sampleSizeCode = reader.readUnsigned(3);
		reader.readUnsigned(1);
		readCodedNumber(reader);

		int blockSize;
		if (blockSizeCode == 1) {
			blockSize = 192;
		} else if (blockSizeCode >= 2 && blockSizeCode <= 5) {
			blockSize = 576 << (blockSizeCode - 2);
		} else if (blockSizeCode == 6) {
			blockSize = reader.readUnsigned(8) + 1;
		} else if (blockSizeCode == 7) {
			blockSize = reader.readUnsigned(16) + 1;
		} else if (blockSizeCode >= 8) {
			blockSize = 256 << (blockSizeCode - 8);
		} else {
			throw new IOException("Reserved FLAC block size in " + file.getName());
		}

		if (sampleRateCode == 12) {
			reader.readUnsigned(8);
		} else if (sampleRateCode == 13 || sampleRateCode == 14) {
			reader.readUnsigned(16);
		} else if (sampleRateCode == 15) {
			throw new IOException("Invalid FLAC sample rate code in " + file.getName());
		} else if (sampleRateCode != 0 && SAMPLE_RATE_CODES[sampleRateCode] != info.sampleRate) {
			throw new IOException("FLAC frame sample rate differs from STREAMINFO in " + file.getName());
		}

		int bitsPerSample = SAMPLE_SIZE_CODES[sampleSizeCode];
		if (bitsPerSample < 0) throw new IOException("Reserved FLAC sample size in " + file.getName());
		if (bitsPerSample == 0) bitsPerSample = info.bitsPerSample;
		if (bitsPerSample != info.bitsPerSample) {
			throw new IOException("FLAC frame bit depth differs from STREAMINFO in " + file.getName());
		}

		int channels = assignment < 8 ? assignment + 1 : 2;
		if (assignment > 10) throw new IOException("Reserved FLAC channel assignment in " + file.getName());
		if (channels != info.channels) {
			throw new IOException("FLAC frame channel count differs from STREAMINFO in " + file.getName());
		}

		// Header CRC-8
		reader.readUnsigned(8);

		long[][] samples = new long[channels][];
		for (int c = 0; c < channels; c++) {
			boolean side = (assignment == 8 && c == 1) || (assignment == 9 && c == 0)
					|| (assignment == 10 && c == 1);
			samples[c] = decodeSubframe(reader, blockSize, bitsPerSample + (side ? 1 : 0), file);
		}

		reader.alignToByte();
		// Frame CRC-16
		reader.readUnsigned(16);

		decorrelate(samples, assignment);
		return samples;
	}

	/**
	 * Reads the UTF-8-style coded frame or sample number of a frame header.
	 *
	 * @param reader the reader
	 * @throws IOException if the coding is invalid
	 */
	private static void readCodedNumber(FlacBitReader reader) throws IOException {
		int first = reader.readUnsigned(8);
		int extra = 0;
		while (extra < 8 && (first & (0x80 >>> extra)) != 0) extra++;
		if (extra == 1 || extra == 8) throw new IOException("Invalid coded number in FLAC frame header");

		for (int i = 1; i < extra; i++) {
			if ((reader.readUnsigned(8) & 0xC0) != 0x80) {
				throw new IOException("Invalid coded number in FLAC frame header");
			}
		}
	}

	/**
	 * Restores left/right channels from a stereo decorrelation.
	 *
	 * @param samples    the subframe samples, modified in place
	 * @param assignment the frame's channel assignment code
	 */
	private static void decorrelate(long[][] samples, int assignment) {
		if (assignment < 8) return;

		long[] a = samples[0];
		long[] b = samples[1];

		for (int i = 0; i < a.length; i++) {
			if (assignment == 8) {
				b[i] = a[i] - b[i];
			} else if (assignment == 9) {
				a[i] = a[i] + b[i];
			} else {
				long mid = (a[i] << 1) | (b[i] & 1);
				long side = b[i];
				a[i] = (mid + side) >> 1;
				b[i] = (mid - side) >> 1;
			}
		}
	}

	/**
	 * Decodes one subframe.
	 *
	 * @param reader        the reader, at the subframe header
	 * @param blockSize     the number of samples in the subframe
	 * @param bitsPerSample the bit depth of this subframe (one more for a side channel)
	 * @param file          the file, for messages
	 * @return the samples
	 * @throws IOException if the subframe is malformed
	 */
	private static long[] decodeSubframe(FlacBitReader reader, int blockSize, int bitsPerSample,
										 File file) throws IOException {
		if (reader.readUnsigned(1) != 0) throw new IOException("Invalid FLAC subframe padding in " + file.getName());

		int type = reader.readUnsigned(6);
		int wasted = 0;
		if (reader.readUnsigned(1) == 1) wasted = reader.readUnary() + 1;
		int bits = bitsPerSample - wasted;
		if (bits <= 0) throw new IOException("Invalid FLAC wasted-bits count in " + file.getName());

		long[] samples = new long[blockSize];

		if (type == 0) {
			Arrays.fill(samples, reader.readSigned(bits));
		} else if (type == 1) {
			for (int i = 0; i < blockSize; i++) samples[i] = reader.readSigned(bits);
		} else if (type >= 8 && type <= 12) {
			int order = type - 8;
			readWarmup(reader, samples, order, bits, blockSize, file);
			readResidual(reader, samples, order, file);
			predict(samples, order, FIXED_COEFFICIENTS[order], 0);
		} else if (type >= 32) {
			int order = type - 31;
			readWarmup(reader, samples, order, bits, blockSize, file);

			int precision = reader.readUnsigned(4) + 1;
			if (precision == 16) throw new IOException("Invalid LPC precision in " + file.getName());
			int shift = (int) reader.readSigned(5);
			// The field is signed, but the format forbids negative shifts and the
			// reference decoder rejects them, so no valid encoder writes one
			if (shift < 0) throw new IOException("Negative LPC shift in " + file.getName());

			int[] coefficients = new int[order];
			for (int j = 0; j < order; j++) coefficients[j] = (int) reader.readSigned(precision);

			readResidual(reader, samples, order, file);
			predict(samples, order, coefficients, shift);
		} else {
			throw new IOException("Reserved FLAC subframe type " + type + " in " + file.getName());
		}

		if (wasted > 0) {
			for (int i = 0; i < blockSize; i++) samples[i] <<= wasted;
		}

		return samples;
	}

	/**
	 * Reads the unencoded warm-up samples of a predicted subframe.
	 *
	 * @param reader    the reader
	 * @param samples   the destination
	 * @param order     the predictor order
	 * @param bits      the sample width
	 * @param blockSize the number of samples in the subframe
	 * @param file      the file, for messages
	 * @throws IOException if the order exceeds the block size or the stream ends
	 */
	private static void readWarmup(FlacBitReader reader, long[] samples, int order, int bits,
								   int blockSize, File file) throws IOException {
		if (order > blockSize) throw new IOException("FLAC predictor order exceeds block size in " + file.getName());
		for (int i = 0; i < order; i++) samples[i] = reader.readSigned(bits);
	}

	/**
	 * Reads the Rice-coded residual of a predicted subframe into
	 * {@code samples[order..]}.
	 *
	 * @param reader  the reader
	 * @param samples the destination
	 * @param order   the predictor order (number of warm-up samples)
	 * @param file    the file, for messages
	 * @throws IOException if the residual is malformed
	 */
	private static void readResidual(FlacBitReader reader, long[] samples, int order, File file) throws IOException {
		int method = reader.readUnsigned(2);
		if (method > 1) throw new IOException("Reserved FLAC residual coding method in " + file.getName());

		int parameterBits = method == 0 ? 4 : 5;
		int escape = (1 << parameterBits) - 1;
		int partitionOrder = reader.readUnsigned(4);
		int partitions = 1 << partitionOrder;
		int partitionSize = samples.length >> partitionOrder;

		if ((partitionSize << partitionOrder) != samples.length || partitionSize < order) {
			throw new IOException("Invalid FLAC residual partitioning in " + file.getName());
		}

		int index = order;
		for (int p = 0; p < partitions; p++) {
			int end = (p + 1) * partitionSize;
			int parameter = reader.readUnsigned(parameterBits);

			if (parameter == escape) {
				int raw = reader.readUnsigned(5);
				for (; index < end; index++) samples[index] = reader.readSigned(raw);
			} else {
				for (; index < end; index++) samples[index] = reader.readRice(parameter);
			}
		}
	}

	/**
	 * Replaces residuals with predicted samples:
	 * {@code s[i] = r[i] + (sum(c[j] * s[i - 1 - j]) >> shift)}.
	 *
	 * @param samples      warm-up samples followed by residuals; modified in place
	 * @param order        the predictor order
	 * @param coefficients the predictor coefficients, nearest sample first
	 * @param shift        the quantisation shift
	 */
	private static void predict(long[] samples, int order, int[] coefficients, int shift) {
		for (int i = order; i < samples.length; i++) {
			long sum = 0;
			for (int j = 0; j < order; j++) sum += coefficients[j] * samples[i - 1 - j];
			samples[i] += sum >> shift;
		}
	}

	/** The properties a {@code STREAMINFO} block declares. */
	private static final class StreamInfo {
		/** Sample rate in Hz. */
		private final int sampleRate;

		/** Channel count. */
		private final int channels;

		/** Bits per sample. */
		private final int bitsPerSample;

		/** Total frames, or 0 if unknown. */
		private final long totalFrames;

		/**
		 * Creates stream properties.
		 *
		 * @param sampleRate    sample rate in Hz
		 * @param channels      channel count
		 * @param bitsPerSample bits per sample
		 * @param totalFrames   total frames, or 0 if unknown
		 */
		private StreamInfo(int sampleRate, int channels, int bitsPerSample, long totalFrames) {
			this.sampleRate = sampleRate;
			this.channels = channels;
			this.bitsPerSample = bitsPerSample;
			this.totalFrames = totalFrames;
		}
	}
}
