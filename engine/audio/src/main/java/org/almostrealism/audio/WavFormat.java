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
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.UUID;

/**
 * The sample layout of a WAV file, as its {@code fmt } chunk declares it: channel count,
 * sample rate, block align, container and valid bits per sample, whether samples are IEEE
 * floating point, and the channel mask of an extensible header. It converts samples between
 * their stored and normalised forms, which depends on nothing else. {@link WavFile} holds one
 * for the file it is reading or writing and keeps no copy of these values itself.
 *
 * <p>When reading, three format codes are accepted: integer PCM (1), IEEE float (3), and
 * {@code WAVE_FORMAT_EXTENSIBLE} (0xFFFE), whose 22-byte extension supplies the
 * valid bits per sample, the channel mask and a sub-format GUID that must be the
 * standard PCM or IEEE-float {@code KSDATAFORMAT_SUBTYPE}. For an extensible header
 * the bits-per-sample field is the container width and the valid bits may be fewer
 * (24 valid bits in a 32-bit container); the samples are left-justified in their
 * container as plain PCM narrower than its bytes is. An extensible header that declares
 * zero valid bits leaves them unspecified, and every bit of the container is taken as
 * valid. A container is at most 64 bits wide, however few of its bits are valid.
 * Float samples must be 32 or 64 bits with every bit valid. Any other code or
 * sub-format, a chunk shorter than what it declares, or sizes that disagree with
 * each other is an {@link IOException}.</p>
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
	/** The largest value of the 2-byte channel count and block align fields. */
	private static final int MAX_UNSIGNED_SHORT = 0xFFFF;
	/** The largest value of the 4-byte sample rate and average bytes per second fields. */
	private static final long MAX_UNSIGNED_INT = 0xFFFFFFFFL;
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

	/**
	 * Creates the layout of plain integer PCM samples stored in the fewest whole bytes
	 * that hold them, which is the layout {@link WavFile} writes. The values must fit the
	 * fields of a basic {@code fmt } chunk: 1 to 65535 channels, a sample rate that fits
	 * an unsigned 32-bit field, 2 to 64 valid bits (the width a sample is quantised into),
	 * a frame of at most 65535 bytes, and a byte rate that fits an unsigned 32-bit field.
	 *
	 * @param channels   the number of channels
	 * @param sampleRate the sample rate in Hz
	 * @param validBits  the number of significant bits in each sample
	 * @throws IOException if any value cannot be written as a format chunk
	 */
	WavFormat(int channels, long sampleRate, int validBits) throws IOException {
		if (channels < 1 || channels > MAX_UNSIGNED_SHORT)
			throw new IOException("Illegal number of channels, valid range 1 to " + MAX_UNSIGNED_SHORT);
		if (validBits < 2 || validBits > 64)
			throw new IOException("Illegal number of valid bits, valid range 2 to 64");
		if (sampleRate < 0 || sampleRate > MAX_UNSIGNED_INT)
			throw new IOException("Sample rate must be between 0 and " + MAX_UNSIGNED_INT);
		if ((long) channels * ((validBits + 7) / 8) > MAX_UNSIGNED_SHORT)
			throw new IOException("A frame of " + channels + " channels of " + validBits
					+ " bits exceeds the " + MAX_UNSIGNED_SHORT + " bytes a block align can declare");

		this.channels = channels;
		this.sampleRate = sampleRate;
		this.validBits = validBits;
		this.bytesPerSample = (validBits + 7) / 8;
		this.blockAlign = bytesPerSample * channels;
		this.floatingPoint = false;
		this.channelMask = 0;

		if (getBytesPerSecond() > MAX_UNSIGNED_INT)
			throw new IOException("A byte rate of " + getBytesPerSecond() + " bytes per second exceeds the "
					+ MAX_UNSIGNED_INT + " a format chunk can declare");
	}

	/**
	 * Reads a {@code fmt } chunk body of {@code chunkSize} bytes from {@code stream},
	 * leaving the stream at the end of the body. At most {@link #EXTENSIBLE_SIZE} bytes
	 * are held in memory whatever the declared size. The pad byte that follows an
	 * odd-sized chunk is not part of its body and is not consumed.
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
				long high = (Integer.toUnsignedLong(chunk.getInt(24)) << 32)
						| ((long) Short.toUnsignedInt(chunk.getShort(28)) << 16)
						| Short.toUnsignedInt(chunk.getShort(30));
				UUID subFormat = new UUID(high, ByteBuffer.wrap(bytes).getLong(32));
				throw new IOException("The extensible sub-format " + subFormat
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
		validate(containerBits);
		stream.skipNBytes(chunkSize - wanted);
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
				throw new IOException("IEEE floating-point samples of " + validBits + " valid bits in a "
						+ containerBits + "-bit container are not supported; only 32- and 64-bit floats are");
			}
		} else {
			if (validBits < 2) throw new IOException("Valid Bits specified in header is less than 2");
			if (validBits > 64)
				throw new IOException("Valid Bits specified in header is greater than 64, this is greater than a long can hold");
			if (containerBits > 64) {
				throw new IOException("The header declares a " + containerBits
						+ "-bit container, wider than the 64 bits a sample can be read into");
			}
		}

		if (bytesPerSample * channels != blockAlign)
			throw new IOException("Block Align does not agree with bytes required for validBits and number of channels");
	}

	/**
	 * Writes this layout as the body of a basic integer PCM {@code fmt } chunk, the
	 * {@link #getWrittenSize()} bytes that follow the chunk header, which is the only
	 * layout {@link WavFile} writes.
	 *
	 * @param stream the stream, positioned where the chunk body begins
	 * @throws IOException if this layout is not plain PCM in the fewest whole bytes, or the stream fails
	 */
	void write(OutputStream stream) throws IOException {
		if (floatingPoint || channelMask != 0 || bytesPerSample != (validBits + 7) / 8) {
			throw new IOException("Only plain integer PCM in the fewest whole bytes can be written");
		}

		ByteBuffer body = ByteBuffer.allocate(BASE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
		body.putShort((short) PCM);
		body.putShort((short) channels);
		body.putInt((int) sampleRate);
		body.putInt((int) getBytesPerSecond());
		body.putShort((short) blockAlign);
		body.putShort((short) validBits);
		stream.write(body.array());
	}

	/**
	 * Converts the stored bits of one sample to its normalised value.
	 *
	 * <p>A PCM sample narrower than its byte container (12 bits in two bytes, 20 in
	 * three) is stored left-justified with zero low bits, so signed samples are
	 * normalised by the container's range {@code 2^(8 * bytesPerSample - 1)}, not by
	 * {@code 2^(validBits - 1)}; this is the scaling every other PCM reader in the
	 * library applies. The power of two is applied in floating point because an
	 * integer shift overflows at 64 bits and would sign-invert every sample.
	 * Unsigned samples of 8 bits or fewer are normalised about the midpoint of their
	 * valid-bit range, scaled up by the zero low bits left-justification leaves, so a
	 * 4-bit sample of 15 (stored as {@code 0xF0}) reads as full scale.</p>
	 *
	 * <p>IEEE-float samples are already normalised and are decoded without scaling, so
	 * a float sample of {@code k / 2^15} has the same value as a 16-bit integer sample
	 * of {@code k}.</p>
	 *
	 * @param bits the sample as stored, sign-extended when {@link #isSigned()}
	 * @return the normalised sample
	 */
	double toNormalised(long bits) {
		if (floatingPoint) {
			return bytesPerSample == Double.BYTES
					? Double.longBitsToDouble(bits) : Float.intBitsToFloat((int) bits);
		}

		if (isSigned()) return Math.scalb((double) bits, 1 - 8 * bytesPerSample);
		return -1 + bits / Math.scalb(0.5 * getMaximum(), getPaddingBits());
	}

	/**
	 * Converts a normalised sample to the integer PCM value that stores it, saturating
	 * values outside {@code [-1.0, 1.0]} at full scale. Without the clamp, an
	 * out-of-range value exceeds the sample's byte width and keeping only its low
	 * bytes wraps it to a sample of the opposite sign. The value is quantised to
	 * {@link #getValidBits()} and placed left-justified in its byte container.
	 *
	 * <p>The quantised value is capped at the largest value the valid bits can hold
	 * before it is shifted. Above 53 bits that maximum rounds up to a power of two
	 * when held as a double, so full scale would otherwise reach the sign bit and be
	 * written as negative full scale.</p>
	 *
	 * <p>For signed samples this is not the exact inverse of {@link #toNormalised(long)}: full
	 * scale is written as the largest valid value, {@code 2^(validBits - 1) - 1}, and the
	 * result is truncated toward zero, while reading divides by the container's range. Sample
	 * values that were read and are written again can therefore move one step toward zero.</p>
	 *
	 * <p>Only integer layouts are ever written, so this does not encode IEEE-float samples.</p>
	 *
	 * @param value the normalised sample
	 * @return the integer sample value to store
	 */
	long toSample(double value) {
		double clamped = Math.max(-1.0, Math.min(1.0, value));
		long maximum = getMaximum();
		double scaled = isSigned() ? maximum * clamped : 0.5 * maximum * (1 + clamped);
		return Math.min(maximum, (long) scaled) << getPaddingBits();
	}

	/** Returns the largest integer the valid bits of one sample can hold. */
	private long getMaximum() {
		return isSigned() ? Long.MAX_VALUE >> (64 - validBits) : (1L << validBits) - 1;
	}

	/** Returns the number of bytes {@link #write(OutputStream)} produces. */
	int getWrittenSize() { return BASE_SIZE; }

	/** Returns the number of channels. */
	int getChannels() { return channels; }

	/** Returns the sample rate in Hz. */
	long getSampleRate() { return sampleRate; }

	/** Returns the number of bytes in one frame. */
	int getBlockAlign() { return blockAlign; }

	/** Returns the number of bytes in one second of frames, the average byte rate a format chunk declares. */
	private long getBytesPerSecond() { return sampleRate * blockAlign; }

	/** Returns the number of bytes holding one sample. */
	int getBytesPerSample() { return bytesPerSample; }

	/** Returns the number of significant bits in each sample. */
	int getValidBits() { return validBits; }

	/**
	 * Returns the number of unused low bits below each sample, which is stored
	 * left-justified in its container.
	 */
	int getPaddingBits() { return 8 * bytesPerSample - validBits; }

	/** Returns whether samples are IEEE floating point. */
	boolean isFloatingPoint() { return floatingPoint; }

	/**
	 * Returns whether samples are signed. The WAVE format stores integer samples in a
	 * single byte as unsigned and every wider sample as signed, so this depends on the
	 * container and not on how many of its bits are valid. {@link WavFile} sign-extends
	 * the samples it reads by the same rule.
	 */
	boolean isSigned() { return bytesPerSample > 1; }

	/** Returns the speaker positions of an extensible header's channels, or 0. */
	long getChannelMask() { return channelMask; }
}
