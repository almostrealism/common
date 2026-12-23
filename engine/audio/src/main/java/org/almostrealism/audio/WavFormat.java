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

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * The sample layout a WAV file's {@code fmt } chunk declares: channel count, sample
 * rate, block align, container and valid bits per sample, whether samples are IEEE
 * floating point, and the channel mask of an extensible header.
 *
 * <p>Three format codes are accepted: integer PCM (1), IEEE float (3), and
 * {@code WAVE_FORMAT_EXTENSIBLE} (0xFFFE), whose 22-byte extension supplies the
 * valid bits per sample, the channel mask and a sub-format GUID that must be the
 * standard PCM or IEEE-float {@code KSDATAFORMAT_SUBTYPE}. For an extensible header
 * the bits-per-sample field is the container width and the valid bits may be fewer
 * (24 valid bits in a 32-bit container); the samples are left-justified in their
 * container as plain PCM narrower than its bytes is. Float samples must be 32 or 64
 * bits with every bit valid. Any other code or sub-format, a chunk shorter than what
 * it declares, or sizes that disagree with each other is an {@link IOException}.</p>
 */
final class WavFormat {
	/** Format code of integer PCM samples. */
	private static final int PCM = 1;
	/** Format code of IEEE floating-point samples. */
	private static final int IEEE_FLOAT = 3;
	/** Format code of a {@code WAVE_FORMAT_EXTENSIBLE} header. */
	private static final int EXTENSIBLE = 0xFFFE;
	/** Size in bytes of the fixed fields every {@code fmt } chunk carries. */
	private static final int BASE_SIZE = 16;
	/** Size in bytes of an extensible {@code fmt } chunk, extension included. */
	private static final int EXTENSIBLE_SIZE = 40;
	/** Size in bytes of the extension an extensible header declares after its fixed fields. */
	private static final int EXTENSION_SIZE = 22;
	/** Bytes 2 to 15 of every standard {@code KSDATAFORMAT_SUBTYPE} GUID; bytes 0 and 1 hold the format code. */
	private static final byte[] GUID_SUFFIX = {0x00, 0x00, 0x00, 0x00, 0x10, 0x00, (byte) 0x80, 0x00,
			0x00, (byte) 0xAA, 0x00, 0x38, (byte) 0x9B, 0x71};

	/** The number of channels. */
	private final int channels;
	/** The sample rate in Hz. */
	private final long sampleRate;
	/** The number of bytes in one frame. */
	private final int blockAlign;
	/** The number of bytes holding one sample. */
	private final int bytesPerSample;
	/** The number of significant bits in each sample. */
	private final int validBits;
	/** Whether samples are IEEE floating point rather than integers. */
	private final boolean floatingPoint;
	/** The speaker positions of an extensible header's channels, or 0. */
	private final long channelMask;
	/** The number of chunk bytes read to parse this format. */
	private final int bytesRead;

	/**
	 * Reads a {@code fmt } chunk body of {@code chunkSize} bytes from {@code stream},
	 * consuming at most {@link #EXTENSIBLE_SIZE} bytes whatever the declared size; the
	 * caller skips the rest of the chunk.
	 *
	 * @param stream    the stream, positioned at the start of the chunk body
	 * @param chunkSize the size the chunk header declares
	 * @throws IOException if the chunk is truncated, its sizes disagree, or its format is unsupported
	 */
	WavFormat(InputStream stream, long chunkSize) throws IOException {
		if (chunkSize < BASE_SIZE) {
			throw new IOException("WAV format chunk of " + chunkSize
					+ " bytes is shorter than the " + BASE_SIZE + " bytes every format chunk holds");
		}

		byte[] bytes = new byte[EXTENSIBLE_SIZE];
		int wanted = (int) Math.min(chunkSize, EXTENSIBLE_SIZE);
		if (stream.readNBytes(bytes, 0, wanted) < wanted) {
			throw new IOException("Reached end of file while reading the WAV format chunk");
		}

		ByteBuffer chunk = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
		int code = Short.toUnsignedInt(chunk.getShort(0));
		int containerBits = Short.toUnsignedInt(chunk.getShort(14));
		channels = Short.toUnsignedInt(chunk.getShort(2));
		sampleRate = Integer.toUnsignedLong(chunk.getInt(4));
		blockAlign = Short.toUnsignedInt(chunk.getShort(12));

		int format = code;
		int valid = containerBits;
		long mask = 0;

		if (code == EXTENSIBLE) {
			if (chunkSize < EXTENSIBLE_SIZE) {
				throw new IOException("The extensible format chunk of " + chunkSize
						+ " bytes is shorter than the " + EXTENSIBLE_SIZE + " bytes its extension requires");
			}

			int extensionSize = Short.toUnsignedInt(chunk.getShort(16));
			if (extensionSize < EXTENSION_SIZE) {
				throw new IOException("The extensible format chunk declares a " + extensionSize
						+ "-byte extension, shorter than the " + EXTENSION_SIZE + " bytes required");
			}

			int declaredValid = Short.toUnsignedInt(chunk.getShort(18));
			valid = declaredValid == 0 ? containerBits : declaredValid;
			mask = Integer.toUnsignedLong(chunk.getInt(20));
			format = Short.toUnsignedInt(chunk.getShort(24));

			boolean standard = Arrays.equals(bytes, 26, EXTENSIBLE_SIZE, GUID_SUFFIX, 0, GUID_SUFFIX.length);
			if (!standard || (format != PCM && format != IEEE_FLOAT)) {
				throw new IOException("The extensible sub-format " + guid(chunk)
						+ " is neither integer PCM nor IEEE float");
			}

			if (containerBits % 8 != 0) {
				throw new IOException("The extensible container of " + containerBits + " bits is not whole bytes");
			}

			if (valid > containerBits) {
				throw new IOException("The header declares " + valid + " valid bits in a "
						+ containerBits + "-bit container");
			}
		} else if (code != PCM && code != IEEE_FLOAT) {
			throw new IOException("Compression Code " + code + " not supported");
		}

		floatingPoint = format == IEEE_FLOAT;
		validBits = valid;
		channelMask = mask;
		bytesPerSample = (containerBits + 7) / 8;
		bytesRead = wanted;
		validate(containerBits);
	}

	/**
	 * Checks the parsed sizes against each other.
	 *
	 * @param containerBits the bits per sample container the header declares
	 * @throws IOException if the sizes are zero, out of range or disagree
	 */
	private void validate(int containerBits) throws IOException {
		if (channels == 0) throw new IOException("Number of channels specified in header is equal to zero");
		if (blockAlign == 0) throw new IOException("Block Align specified in header is equal to zero");

		if (floatingPoint) {
			if ((containerBits != 32 && containerBits != 64) || validBits != containerBits) {
				throw new IOException("IEEE floating-point samples of " + validBits + " valid bits in "
						+ containerBits + " are not supported; only 32- and 64-bit floats are");
			}
		} else {
			if (validBits < 2) throw new IOException("Valid Bits specified in header is less than 2");
			if (validBits > 64)
				throw new IOException("Valid Bits specified in header is greater than 64, this is greater than a long can hold");
		}

		if (bytesPerSample * channels != blockAlign)
			throw new IOException("Block Align does not agree with bytes required for validBits and number of channels");
	}

	/**
	 * Formats the sub-format GUID of an extensible chunk, held at offset 24 of
	 * {@code chunk}, in its registry form.
	 *
	 * @param chunk the little-endian chunk bytes
	 * @return the GUID, e.g. {@code 00000001-0000-0010-8000-00AA00389B71}
	 */
	private static String guid(ByteBuffer chunk) {
		StringBuilder guid = new StringBuilder(String.format("%08X-%04X-%04X-",
				Integer.toUnsignedLong(chunk.getInt(24)),
				Short.toUnsignedInt(chunk.getShort(28)), Short.toUnsignedInt(chunk.getShort(30))));
		for (int i = 32; i < EXTENSIBLE_SIZE; i++) {
			if (i == 34) guid.append('-');
			guid.append(String.format("%02X", chunk.get(i) & 0xFF));
		}
		return guid.toString();
	}

	/** Returns the number of channels. */
	int getChannels() { return channels; }

	/** Returns the sample rate in Hz. */
	long getSampleRate() { return sampleRate; }

	/** Returns the number of bytes in one frame. */
	int getBlockAlign() { return blockAlign; }

	/** Returns the number of bytes holding one sample. */
	int getBytesPerSample() { return bytesPerSample; }

	/** Returns the number of significant bits in each sample. */
	int getValidBits() { return validBits; }

	/** Returns whether samples are IEEE floating point. */
	boolean isFloatingPoint() { return floatingPoint; }

	/** Returns the speaker positions of an extensible header's channels, or 0. */
	long getChannelMask() { return channelMask; }

	/** Returns the number of chunk bytes read to parse this format. */
	int getBytesRead() { return bytesRead; }
}
