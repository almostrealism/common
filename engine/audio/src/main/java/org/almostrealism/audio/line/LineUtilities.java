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

package org.almostrealism.audio.line;

import org.almostrealism.io.Console;
import org.almostrealism.collect.PackedCollection;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.UnsupportedAudioFileException;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Utility methods for creating and managing Java Sound API audio lines and converting
 * between {@link PackedCollection} audio data and byte-level audio formats.
 * This class bridges the Rings audio framework with the Java Sound API, handling
 * format conversion, endianness, and sample encoding (PCM signed/unsigned, 8/16/24/32-bit).
 * <p>
 * Key capabilities include:
 * </p>
 * <ul>
 *   <li>Creating {@link SourceDataOutputLine} instances for hardware playback</li>
 *   <li>Converting PackedCollection audio to interleaved byte arrays</li>
 *   <li>Handling mono-to-stereo duplication and multi-channel layouts</li>
 *   <li>Managing audio format initialization and caching</li>
 * </ul>
 *
 * @see SourceDataOutputLine
 * @see PackedCollection
 */
public class LineUtilities {
	/** The most recently used AudioFormat, cached to avoid recomputing the default format. */
	protected static AudioFormat lastFormat;

	/**
	 * Returns the standard 16-bit signed PCM audio format for the specified channel count.
	 * The frame size is computed as {@code channels * 2} (2 bytes per 16-bit sample).
	 *
	 * @param channels the number of audio channels
	 * @return a 16-bit signed PCM format at the standard sample rate
	 */
	public static AudioFormat getDefaultFormat(int channels) {
		int frameSize = channels * 2;
		return new AudioFormat(AudioFormat.Encoding.PCM_SIGNED,
				OutputLine.sampleRate, 16, channels, frameSize,
				OutputLine.sampleRate, false);
	}

	/**
	 * Returns a SourceDataOutputLine for the most recent format requested.
	 */
	public static OutputLine getLine() {
		if (lastFormat == null) {
			lastFormat = getDefaultFormat(2);
		}

		return getLine(lastFormat, BufferDefaults.defaultBufferSize);
	}

	/**
	 * Returns the number of audio frames in the given sample collection.
	 * For 1D collections, the length is the frame count directly.
	 * For higher-dimensional collections, the second dimension is used.
	 *
	 * @param sample the audio data collection
	 * @return number of audio frames
	 */
	public static int frameCount(PackedCollection sample) {
		if (sample.getShape().getDimensions() == 1) {
			return sample.getShape().length(0);
		} else {
			return sample.getShape().length(1);
		}
	}

	/**
	 * Returns a SourceDataOutputLine for the specified format with the default buffer size.
	 *
	 * @param format the audio format for the line
	 * @return an OutputLine backed by a native audio line
	 */
	public static OutputLine getLine(AudioFormat format) {
		return getLine(format, 1024);
	}
	
	/**
	 * Returns a SourceDataOutputLine for the specified format.
	 */
	public static OutputLine getLine(AudioFormat format, int bufferFrames) {
		SourceDataLine line;
		DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
		if (!AudioSystem.isLineSupported(info)) {
			Console.root().warn("Not supported");
			return null;
		}
		
		lastFormat = format;
		
		try {
			line = (SourceDataLine) AudioSystem.getLine(info);
			line.open(format, Math.max(1024, bufferFrames * 4));
			line.start();
		} catch (LineUnavailableException ex) {
			Console.root().warn("Unavailable (" + ex.getMessage() + ")");
			return null;
		}
		
		return new SourceDataOutputLine(line, bufferFrames);
	}

	/**
	 * Converts multi-channel audio frames to bytes in the specified format.
	 * The input array format is frames[channel][sample].
	 *
	 * @param frames 2D array where first dimension is channel, second is sample
	 * @param format The target audio format
	 * @return Byte array containing interleaved audio frames
	 */
	public static byte[] toBytes(double[][] frames, AudioFormat format) {
		if (frames.length == 0 || frames[0].length == 0) {
			return new byte[0];
		}

		int channels = Math.min(frames.length, format.getChannels());
		int sampleCount = frames[0].length;
		int frameSize = format.getFrameSize();
		int bytesPerSample = frameSize / format.getChannels();

		ByteBuffer buf = ByteBuffer.allocate(sampleCount * frameSize);

		if (!format.isBigEndian()) {
			buf.order(ByteOrder.LITTLE_ENDIAN);
		}

		double[] scaleOffset = pcmScaleOffset(format);

		// Interleave channels: for each frame, write all channels
		for (int s = 0; s < sampleCount; s++) {
			for (int c = 0; c < format.getChannels(); c++) {
				// Use channel data if available, otherwise use last available channel (or 0)
				double sample = (c < channels) ? frames[c][s] : (channels > 0 ? frames[channels - 1][s] : 0.0);
				putSample(buf, sample, scaleOffset[0], scaleOffset[1], bytesPerSample, format.isBigEndian());
			}
		}

		return buf.array();
	}

	/**
	 * Converts the specified PackedCollection to bytes representing audio frames
	 * in the format specified by the AudioFormat.
	 * <p>
	 * The PackedCollection shape is interpreted as:
	 * - 1D (length): Mono audio with 'length' frames
	 * - 2D (channels, frames): Multi-channel audio
	 * <p>
	 * If the input is mono and the format expects stereo, the mono channel is duplicated.
	 * If the input has more than 2 channels and format expects stereo, the first 2 channels are used.
	 *
	 * @param samples The audio samples as a PackedCollection
	 * @param format The target audio format
	 * @return Byte array containing the encoded audio frames
	 */
	public static byte[] toFrame(PackedCollection samples, AudioFormat format) {
		// Determine the shape of the input
		int inputChannels;
		int frameCount;

		if (samples.getShape().getDimensions() == 1) {
			// 1D collection: mono audio
			inputChannels = 1;
			frameCount = samples.getShape().length(0);
		} else {
			// 2D collection: (channels, frames)
			inputChannels = samples.getShape().length(0);
			frameCount = samples.getShape().length(1);
		}

		int outputChannels = format.getChannels();
		int frameSize = format.getFrameSize();
		int bytesPerSample = frameSize / outputChannels;

		byte[] frameBytes = new byte[frameCount * frameSize];
		ByteBuffer buf = ByteBuffer.wrap(frameBytes);

		if (!format.isBigEndian()) {
			buf.order(ByteOrder.LITTLE_ENDIAN);
		}

		double[] scaleOffset = pcmScaleOffset(format);

		// Write frames
		for (int frame = 0; frame < frameCount; frame++) {
			// Write each output channel
			for (int outChan = 0; outChan < outputChannels; outChan++) {
				double sample;

				if (inputChannels == 1) {
					// Mono input: duplicate to all output channels
					// For 1D: index is just frame
					sample = samples.toDouble(frame);
				} else {
					// Multi-channel input: use flat index (channel * frameCount + frame)
					int channel = Math.min(outChan, inputChannels - 1);
					int flatIndex = channel * frameCount + frame;
					sample = samples.toDouble(flatIndex);
				}

				putSample(buf, sample, scaleOffset[0], scaleOffset[1], bytesPerSample, format.isBigEndian());
			}
		}

		return frameBytes;
	}

	/**
	 * Computes the {@code scale} and {@code offset} used to map a normalized sample in
	 * {@code [-1, 1]} to an integer PCM value for the given format's encoding. This is the
	 * shared encoding parameterization used by both {@link #toBytes(double[][], AudioFormat)}
	 * and {@link #toFrame(PackedCollection, AudioFormat)}.
	 *
	 * @param format the target audio format
	 * @return a two-element array holding the scale factor at index {@code 0} and the offset
	 *         at index {@code 1}
	 * @throws UnsupportedOperationException if the encoding is neither signed nor unsigned PCM
	 */
	private static double[] pcmScaleOffset(AudioFormat format) {
		int bitRate = format.getSampleSizeInBits();

		if (format.getEncoding() == AudioFormat.Encoding.PCM_SIGNED) {
			return new double[] {(1L << (bitRate - 1)) - 1, 0}; // e.g., 32767 for 16-bit
		} else if (format.getEncoding() == AudioFormat.Encoding.PCM_UNSIGNED) {
			return new double[] {0.5 * ((1L << bitRate) - 1), 1};
		} else {
			throw new UnsupportedOperationException("Encoding " + format.getEncoding() + " is not supported");
		}
	}

	/**
	 * Writes a single normalized sample to the buffer in the given PCM layout. The sample is
	 * clamped to {@code [-1, 1]}, scaled to an integer value using the {@code scale}/{@code offset}
	 * from {@link #pcmScaleOffset(AudioFormat)}, and written as 1, 2, 3 (24-bit, honoring
	 * {@code bigEndian}) or 4 bytes. This is the shared per-sample encoding used by both
	 * {@link #toBytes(double[][], AudioFormat)} and {@link #toFrame(PackedCollection, AudioFormat)}.
	 *
	 * @param buf            the destination buffer, positioned at the sample to write
	 * @param sample         the normalized sample value
	 * @param floatScale     the scale factor from {@link #pcmScaleOffset(AudioFormat)}
	 * @param floatOffset    the offset from {@link #pcmScaleOffset(AudioFormat)}
	 * @param bytesPerSample the number of bytes per sample (1-4)
	 * @param bigEndian      whether 24-bit samples are written high-byte first
	 * @throws UnsupportedOperationException if {@code bytesPerSample} is not in {@code [1, 4]}
	 */
	private static void putSample(ByteBuffer buf, double sample, double floatScale,
								  double floatOffset, int bytesPerSample, boolean bigEndian) {
		// Clamp to [-1.0, 1.0] range
		double clamped = Math.max(-1.0, Math.min(1.0, sample));
		long val = (long) (floatScale * (floatOffset + clamped));

		// Write the sample in the appropriate format
		if (bytesPerSample == 1) {
			buf.put((byte) val);
		} else if (bytesPerSample == 2) {
			buf.putShort((short) val);
		} else if (bytesPerSample == 3) {
			// 24-bit audio (3 bytes per sample)
			if (bigEndian) {
				buf.put((byte) ((val >> 16) & 0xFF));
				buf.put((byte) ((val >> 8) & 0xFF));
				buf.put((byte) (val & 0xFF));
			} else {
				buf.put((byte) (val & 0xFF));
				buf.put((byte) ((val >> 8) & 0xFF));
				buf.put((byte) ((val >> 16) & 0xFF));
			}
		} else if (bytesPerSample == 4) {
			buf.putInt((int) val);
		} else {
			throw new UnsupportedOperationException("Sample size " + bytesPerSample + " bytes is not supported");
		}
	}
	
	/**
	 * Returns a SourceDataOutputLine opened on the specified mixer device. A device
	 * that is busy, that is no longer installed, or that does not offer the format is
	 * unavailable.
	 *
	 * @param mixerInfo   the mixer device to open the line on
	 * @param format      the audio format for the line
	 * @param bufferFrames the buffer size in frames
	 * @return an OutputLine backed by the specified device, or null if unavailable
	 */
	public static OutputLine getLine(Mixer.Info mixerInfo,
									 AudioFormat format, int bufferFrames) {
		DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
		lastFormat = format;

		try {
			Mixer mixer = AudioSystem.getMixer(mixerInfo);
			SourceDataLine line = (SourceDataLine) mixer.getLine(info);
			line.open(format, Math.max(1024, bufferFrames * 4));
			line.start();
			return new SourceDataOutputLine(line, bufferFrames, mixerInfo);
		} catch (LineUnavailableException | IllegalArgumentException ex) {
			Console.root().warn("Unavailable on " + mixerInfo.getName()
					+ " (" + ex.getMessage() + ")");
			return null;
		}
	}

	/**
	 * Returns the most recently used AudioFormat, or null if no line has been opened yet.
	 *
	 * @return the last AudioFormat used, or {@code null}
	 */
	public static AudioFormat getAudioFormat() {
		return lastFormat;
	}

	/**
	 * Checks if hardware audio output is available on this system.
	 * This is useful for determining whether to use real audio output or a mock.
	 *
	 * @return true if hardware audio output is available
	 */
	public static boolean isHardwareAvailable() {
		if (lastFormat == null) {
			lastFormat = getDefaultFormat(2);
		}

		DataLine.Info info = new DataLine.Info(SourceDataLine.class, lastFormat);
		if (!AudioSystem.isLineSupported(info)) {
			return false;
		}

		try {
			SourceDataLine line = (SourceDataLine) AudioSystem.getLine(info);
			line.open(lastFormat, 1024);
			line.close();
			return true;
		} catch (LineUnavailableException | IllegalArgumentException e) {
			return false;
		}
	}

	/**
	 * Returns an output line, falling back to a mock if hardware is unavailable.
	 * This is useful for writing tests that work both with and without audio hardware.
	 *
	 * @return A hardware OutputLine if available, otherwise a MockOutputLine
	 */
	public static OutputLine getLineOrMock() {
		OutputLine line = getLine();
		return line != null ? line : new MockOutputLine();
	}

	/**
	 * Returns an output line, falling back to a mock if hardware is unavailable.
	 *
	 * @param bufferFrames The buffer size in frames
	 * @return A hardware OutputLine if available, otherwise a MockOutputLine
	 */
	public static OutputLine getLineOrMock(int bufferFrames) {
		if (lastFormat == null) {
			lastFormat = getDefaultFormat(2);
		}

		OutputLine line = getLine(lastFormat, bufferFrames);
		return line != null ? line : new MockOutputLine(bufferFrames);
	}

	/**
	 * Returns a mock output line for testing without audio hardware.
	 *
	 * @return A new MockOutputLine with default settings
	 */
	public static MockOutputLine getMockLine() {
		return new MockOutputLine();
	}

	/**
	 * Returns a mock output line with the specified buffer size.
	 *
	 * @param bufferFrames The buffer size in frames
	 * @return A new MockOutputLine
	 */
	public static MockOutputLine getMockLine(int bufferFrames) {
		return new MockOutputLine(bufferFrames);
	}

	/**
	 * Returns a buffer output line for capturing audio data.
	 *
	 * @param capacityFrames The buffer capacity in frames
	 * @return A new BufferOutputLine
	 */
	public static BufferOutputLine getBufferLine(int capacityFrames) {
		return new BufferOutputLine(capacityFrames);
	}

	/**
	 * Returns a buffer output line with default capacity (1 second at sample rate).
	 *
	 * @return A new BufferOutputLine
	 */
	public static BufferOutputLine getBufferLine() {
		return new BufferOutputLine(OutputLine.sampleRate);
	}

	/**
	 * Initializes the default audio format using that data read from the specified stream.
	 * This method buffers the stream for you.
	 * 
	 * @param instream  Stream to read initial audio data from.
	 * @throws UnsupportedAudioFileException
	 * @throws IOException
	 * @return  The format of the data that was read.
	 */
	public static AudioFormat initDefaultAudioFormat(InputStream instream) throws UnsupportedAudioFileException, IOException {
		instream = new BufferedInputStream(instream);
		AudioInputStream in = AudioSystem.getAudioInputStream(instream);
		return lastFormat = in.getFormat();
	}
}
