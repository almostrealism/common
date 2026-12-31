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

import java.io.IOException;
import java.io.InputStream;

/**
 * Decodes a layer III stream (MPEG-1, MPEG-2 or MPEG-2.5; 8 to 48 kHz) to
 * interleaved signed 16-bit little-endian PCM, read as a stream of bytes.
 *
 * <p>The source must hold only audio frames, back to back, all consistent with
 * the first, as {@link MpegFrameScanner.Scan#openFrames()} provides. Every
 * frame decodes to 1152 samples per channel in MPEG-1, two granules of 576, and
 * to one granule in MPEG-2 and MPEG-2.5. A frame whose main data starts in
 * bytes the stream does not hold (the bit reservoir of a stream cut from a
 * longer one) cannot be decoded, and reading it fails. The stream ends early,
 * at the end of the last good frame,
 * when a frame's side information is invalid, so that
 * {@link Mp3FileDecoder#validate(java.io.File)} can tell a damaged file from a
 * whole one.</p>
 *
 * <p>The decoding follows the public-domain (CC0) minimp3 decoder by Lieff; see
 * {@link Layer3GranuleInfo}, {@link Layer3Spectrum} and {@link Layer3Synthesis}.</p>
 */
final class Layer3InputStream extends InputStream {
	/** Most bytes of main data a frame can take from earlier frames. */
	private static final int MAX_RESERVOIR = 511;

	/** Bytes of a frame header. */
	private static final int HEADER = 4;

	/** Room for the longest frame (320 kbit/s at 32 kHz or 160 kbit/s at 8 kHz, padded). */
	private static final int MAX_FRAME = 1441;

	/** The frames. */
	private final InputStream frames;

	/** The frame being decoded. */
	private final byte[] frame = new byte[MAX_FRAME];

	/** The main data of the frame being decoded: the reservoir it uses, then its own. */
	private final byte[] mainData = new byte[MAX_RESERVOIR + MAX_FRAME];

	/** The trailing main data of earlier frames, available to the next frame. */
	private final byte[] reservoir = new byte[MAX_RESERVOIR];

	/** Number of valid bytes in {@link #reservoir}. */
	private int reserved;

	/** Reader of the frame's side information. */
	private final MpegBitReader frameBits = new MpegBitReader();

	/** Reader of the frame's main data. */
	private final MpegBitReader mainBits = new MpegBitReader();

	/** Side information of each granule and channel. */
	private final Layer3GranuleInfo[][] info = {
			{ new Layer3GranuleInfo(), new Layer3GranuleInfo() },
			{ new Layer3GranuleInfo(), new Layer3GranuleInfo() } };

	/** The spectrum decoder. */
	private final Layer3Spectrum spectrum = new Layer3Spectrum();

	/** The synthesis state of the stream. */
	private final Layer3Synthesis synthesis = new Layer3Synthesis();

	/** The samples of the last decoded granule. */
	private final short[] pcm = new short[2 * Layer3Spectrum.GRANULE];

	/** The bytes of the last decoded frame. */
	private final byte[] output = new byte[2 * 4 * Layer3Spectrum.GRANULE];

	/** Index of the next byte of {@link #output} to return. */
	private int outputPosition;

	/** Number of valid bytes in {@link #output}. */
	private int outputLength;

	/** Whether the frames are exhausted or decoding stopped. */
	private boolean ended;

	/**
	 * Wraps a stream of frames.
	 *
	 * @param frames the frames, closed with this stream
	 */
	Layer3InputStream(InputStream frames) {
		this.frames = frames;
	}

	@Override
	public int read() throws IOException {
		byte[] one = new byte[1];
		return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
	}

	@Override
	public int read(byte[] b, int off, int len) throws IOException {
		if (len == 0) return 0;

		while (outputPosition == outputLength) {
			if (ended || !decodeFrame()) {
				ended = true;
				return -1;
			}
		}

		int count = Math.min(len, outputLength - outputPosition);
		System.arraycopy(output, outputPosition, b, off, count);
		outputPosition += count;
		return count;
	}

	/**
	 * Decodes the next frame into {@link #output}.
	 *
	 * @return false if there is no further frame or its side information is invalid
	 * @throws IOException if the frames cannot be read, or the next frame is not
	 *                     a layer III frame or needs data the stream does not hold
	 */
	private boolean decodeFrame() throws IOException {
		if (frames.readNBytes(frame, 0, HEADER) < HEADER) return false;

		MpegHeader header = new MpegHeader(((frame[0] & 0xFF) << 24) | ((frame[1] & 0xFF) << 16)
				| ((frame[2] & 0xFF) << 8) | (frame[3] & 0xFF));
		if (!header.isValid() || !header.isLayer3()) {
			throw new IOException("Not a layer III frame");
		}

		int length = header.frameLength();
		if (frames.readNBytes(frame, HEADER, length - HEADER) < length - HEADER) return false;

		frameBits.reset(frame, HEADER, length - HEADER);
		if (header.hasCrc()) frameBits.skip(16);

		int mainDataBegin = readSideInformation(header);
		if (mainDataBegin < 0 || frameBits.position() > frameBits.limit()) return false;

		int channels = header.channels();
		int samples = Layer3Spectrum.GRANULE * channels;

		restoreReservoir(mainDataBegin);
		outputPosition = 0;
		outputLength = 0;

		for (int granule = 0; granule < granules(header); granule++) {
			spectrum.decode(header, mainBits, info[0], info[granule]);
			synthesis.synthesize(spectrum.spectrum(), info[granule], channels, pcm);

			for (int i = 0; i < samples; i++) {
				output[outputLength++] = (byte) pcm[i];
				output[outputLength++] = (byte) (pcm[i] >> 8);
			}
		}

		saveReservoir();
		return true;
	}

	/**
	 * Returns the number of granules a frame holds.
	 *
	 * @param header the frame header
	 * @return 2 for MPEG-1, otherwise 1
	 */
	private static int granules(MpegHeader header) {
		return header.samplesPerFrame() / Layer3Spectrum.GRANULE;
	}

	/**
	 * Reads the side information of the frame: {@code main_data_begin}, in MPEG-1
	 * the flags for sharing scalefactors between its granules, then every channel
	 * of every granule.
	 *
	 * @param header the frame header
	 * @return {@code main_data_begin}, the number of bytes of the frame's main
	 *         data held by earlier frames, or -1 if the side information is invalid
	 */
	private int readSideInformation(MpegHeader header) {
		int channels = header.channels();
		int mainDataBegin = frameBits.bits(header.isMpeg1() ? 9 : 8);
		int mainDataBits = 0;
		int shared = 0;

		if (header.isMpeg1()) {
			frameBits.skip(channels == 1 ? 5 : 3);
			shared = frameBits.bits(4 * channels);
		} else {
			frameBits.skip(channels);
		}

		for (int granule = 0; granule < granules(header); granule++) {
			for (int ch = 0; ch < channels; ch++) {
				int flags = granule == 0 ? 0 : (shared >> 4 * (channels - 1 - ch)) & 15;
				if (!info[granule][ch].read(header, flags, frameBits)) return -1;
				mainDataBits += info[granule][ch].getPart23Length();
			}
		}

		if (mainDataBits + frameBits.position() > frameBits.limit() + mainDataBegin * 8) return -1;
		return mainDataBegin;
	}

	/**
	 * Assembles the frame's main data from the reservoir and the bytes after
	 * the side information.
	 *
	 * @param mainDataBegin the number of bytes of main data held by earlier frames
	 * @throws IOException if the reservoir does not hold that many
	 */
	private void restoreReservoir(int mainDataBegin) throws IOException {
		if (mainDataBegin > reserved) {
			throw new IOException("Layer III frame needs " + mainDataBegin
					+ " bytes of earlier frames, of which the stream holds " + reserved);
		}

		int frameBytes = (frameBits.limit() - frameBits.position()) / 8;
		System.arraycopy(reservoir, reserved - mainDataBegin, mainData, 0, mainDataBegin);
		System.arraycopy(frame, HEADER + frameBits.position() / 8, mainData, mainDataBegin, frameBytes);
		mainBits.reset(mainData, 0, mainDataBegin + frameBytes);
	}

	/** Keeps the main data the frame did not use, up to the reservoir's size, for the next frame. */
	private void saveReservoir() {
		int position = (mainBits.position() + 7) / 8;
		int remains = mainBits.limit() / 8 - position;
		if (remains > MAX_RESERVOIR) {
			position += remains - MAX_RESERVOIR;
			remains = MAX_RESERVOIR;
		}

		reserved = Math.max(0, remains);
		if (reserved > 0) System.arraycopy(mainData, position, reservoir, 0, reserved);
	}

	@Override
	public void close() throws IOException {
		frames.close();
	}
}
