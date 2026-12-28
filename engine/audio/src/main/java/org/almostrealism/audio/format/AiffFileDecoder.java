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

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * Reads AIFF and uncompressed AIFF-C files.
 *
 * <p>The header comes from the {@code COMM} chunk; samples come from the
 * {@code SSND} chunk. Plain AIFF holds big-endian two's-complement integers.
 * AIFF-C is read when its compression type is one that stores plain samples:
 * {@code NONE}/{@code twos} (big-endian integers), {@code sowt} (little-endian
 * integers) and {@code fl32}/{@code fl64} (big-endian floats). Any other
 * compression type — real codecs, which sample libraries rarely use — is
 * reported as an unreadable file.</p>
 *
 * <p>This reader is used instead of the platform's {@code javax.sound.sampled}
 * AIFF support because that support rejects every AIFF-C file, including the
 * uncompressed variants.</p>
 */
final class AiffFileDecoder implements AudioFileDecoder {
	/**
	 * Target size in bytes of the read buffer used while decoding. The buffer holds
	 * as many whole frames as fit (at least one), so its size does not scale with
	 * the channel count and sample width a header declares.
	 */
	private static final int READ_BUFFER_BYTES = 1 << 16;

	@Override
	public AudioFileHeader readHeader(File file) throws IOException {
		try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
			return parse(in, file).header;
		}
	}

	@Override
	public WaveData decode(File file) throws IOException {
		try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
			Layout layout = parse(in, file);
			int channels = layout.header.getChannelCount();
			int frames = Math.toIntExact(layout.header.getFrameCount());
			int frameBytes = channels * layout.bytesPerSample;

			float[][] samples = new float[channels][frames];
			int framesPerRead = Math.max(1, READ_BUFFER_BYTES / frameBytes);
			byte[] buffer = new byte[Math.multiplyExact(framesPerRead, frameBytes)];
			in.seek(layout.dataStart);

			for (int done = 0; done < frames; done += framesPerRead) {
				int count = Math.min(framesPerRead, frames - done);
				in.readFully(buffer, 0, count * frameBytes);
				layout.encoding.deinterleave(buffer, count, layout.bytesPerSample, samples, done);
			}

			return PcmStaging.stage(samples, layout.header.getSampleRate());
		}
	}

	/**
	 * Walks the chunks of a file, reading {@code COMM} and locating the sample
	 * data in {@code SSND}, and checks the file is long enough to hold every frame.
	 *
	 * @param in   the open file
	 * @param file the file, for messages
	 * @return the stream layout
	 * @throws IOException if the file is not a readable AIFF/AIFF-C file
	 */
	private static Layout parse(RandomAccessFile in, File file) throws IOException {
		long length = in.length();
		if (length < 12 || !"FORM".equals(fourCC(in))) {
			throw new IOException("Not an AIFF file (missing FORM chunk): " + file.getName());
		}

		in.readInt();
		String form = fourCC(in);
		boolean compressed = "AIFC".equals(form);
		if (!compressed && !"AIFF".equals(form)) {
			throw new IOException("Not an AIFF file (form type " + form + "): " + file.getName());
		}

		int channels = 0;
		long frames = 0;
		int sampleBits = 0;
		int sampleRate = 0;
		PcmEncoding encoding = PcmEncoding.SIGNED_BIG_ENDIAN;
		long dataStart = -1;
		long dataBytes = 0;

		while (in.getFilePointer() + 8 <= length) {
			String id = fourCC(in);
			long size = in.readInt() & 0xFFFFFFFFL;
			long body = in.getFilePointer();

			if ("COMM".equals(id)) {
				channels = in.readUnsignedShort();
				frames = in.readInt() & 0xFFFFFFFFL;
				sampleBits = in.readUnsignedShort();
				sampleRate = (int) Math.round(readExtended(in));

				if (compressed) {
					String compression = fourCC(in);
					encoding = encodingFor(compression, sampleBits, file);
				}
			} else if ("SSND".equals(id)) {
				long offset = in.readInt() & 0xFFFFFFFFL;
				in.readInt();
				dataStart = body + 8 + offset;
				dataBytes = size - 8 - offset;
			}

			// Chunks are padded to an even length
			in.seek(body + size + (size & 1));
		}

		if (channels == 0) throw new IOException("No COMM chunk in " + file.getName());
		if (dataStart < 0) throw new IOException("No SSND chunk in " + file.getName());
		if (sampleBits < 1 || sampleBits > 64) {
			throw new IOException("Unsupported sample size " + sampleBits + " in " + file.getName());
		}

		int bytesPerSample = (sampleBits + 7) / 8;
		long required = frames * channels * bytesPerSample;
		if (dataBytes < required || dataStart + required > length) {
			throw new IOException("Truncated AIFF sample data in " + file.getName());
		}

		if (encoding == PcmEncoding.FLOAT_BIG_ENDIAN && bytesPerSample != 4 && bytesPerSample != 8) {
			throw new IOException("Unsupported float sample size " + sampleBits + " in " + file.getName());
		}

		return new Layout(new AudioFileHeader(sampleRate, channels, frames),
				encoding, bytesPerSample, dataStart);
	}

	/**
	 * Maps an AIFF-C compression type to the sample layout it stores.
	 *
	 * @param compression the four-character compression type
	 * @param sampleBits  the sample size from {@code COMM}
	 * @param file        the file, for messages
	 * @return the encoding
	 * @throws IOException if the compression type is a codec rather than plain samples
	 */
	private static PcmEncoding encodingFor(String compression, int sampleBits, File file) throws IOException {
		switch (compression) {
			case "NONE":
			case "twos":
				return PcmEncoding.SIGNED_BIG_ENDIAN;
			case "sowt":
				return PcmEncoding.SIGNED_LITTLE_ENDIAN;
			case "fl32":
			case "FL32":
			case "fl64":
			case "FL64":
				return PcmEncoding.FLOAT_BIG_ENDIAN;
			default:
				throw new IOException("Unsupported AIFF-C compression '" + compression
						+ "' (" + sampleBits + " bit) in " + file.getName());
		}
	}

	/**
	 * Reads a four-character chunk identifier.
	 *
	 * @param in the file
	 * @return the identifier
	 * @throws IOException if the file ends first
	 */
	private static String fourCC(RandomAccessFile in) throws IOException {
		byte[] id = new byte[4];
		in.readFully(id);
		return new String(id, StandardCharsets.ISO_8859_1);
	}

	/**
	 * Reads an 80-bit IEEE 754 extended-precision number, the form AIFF uses for
	 * the sample rate.
	 *
	 * @param in the file
	 * @return the value
	 * @throws IOException if the file ends first
	 */
	private static double readExtended(RandomAccessFile in) throws IOException {
		int signAndExponent = in.readUnsignedShort();
		long mantissa = in.readLong();

		int exponent = signAndExponent & 0x7FFF;
		if (exponent == 0 && mantissa == 0) return 0.0;

		// The mantissa is an unsigned 64-bit integer with an explicit leading bit
		double unsigned = (mantissa >>> 1) * 2.0 + (mantissa & 1);
		double value = Math.scalb(unsigned, exponent - 16383 - 63);
		return (signAndExponent & 0x8000) != 0 ? -value : value;
	}

	/** Where and how the samples of a parsed file are stored. */
	private static final class Layout {
		/** The stream properties. */
		private final AudioFileHeader header;

		/** The sample byte layout. */
		private final PcmEncoding encoding;

		/** Bytes per stored sample. */
		private final int bytesPerSample;

		/** File offset of the first sample frame. */
		private final long dataStart;

		/**
		 * Creates a layout.
		 *
		 * @param header         the stream properties
		 * @param encoding       the sample byte layout
		 * @param bytesPerSample bytes per stored sample
		 * @param dataStart      file offset of the first sample frame
		 */
		private Layout(AudioFileHeader header, PcmEncoding encoding, int bytesPerSample, long dataStart) {
			this.header = header;
			this.encoding = encoding;
			this.bytesPerSample = bytesPerSample;
			this.dataStart = dataStart;
		}
	}
}
