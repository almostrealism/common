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

package org.almostrealism.audio.format.test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A layer III stream built frame by frame, which knows both its bytes and, by
 * {@link #reference()}, the audio they decode to.
 *
 * <p>Main data runs through the frames continuously, as the bit reservoir
 * allows: a frame's data starts where that of the frame before it ended, in
 * bytes of earlier frames when they were not used up.</p>
 */
final class Layer3Stream {
	/** The stream's format. */
	private final Layer3Format format;

	/** Whether padding bytes keep the frames at the exact bitrate on average. */
	private final boolean padded;

	/** Whether every frame has a CRC. */
	private final boolean crc;

	/** The header, any CRC and the side information of every frame. */
	private final List<byte[]> heads = new ArrayList<>();

	/** The number of main data bytes in every frame. */
	private final List<Integer> slots = new ArrayList<>();

	/** The main data of all frames, without the heads between them. */
	private final ByteArrayOutputStream mainData = new ByteArrayOutputStream();

	/** The spectra of every channel, granule by granule. */
	private final List<List<double[]>> spectra = new ArrayList<>();

	/** The block type of every granule, which both channels share. */
	private final List<Integer> blockTypes = new ArrayList<>();

	/** Total number of main data bytes in the frames added so far. */
	private int capacity;

	/** What rounding the frame lengths down has left out so far, in bytes times the sample rate. */
	private int remainder;

	/**
	 * Creates an empty stream without CRCs.
	 *
	 * @param format the format
	 * @param padded whether to use padding bytes
	 */
	Layer3Stream(Layer3Format format, boolean padded) {
		this(format, padded, false);
	}

	/**
	 * Creates an empty stream.
	 *
	 * @param format the format
	 * @param padded whether to use padding bytes
	 * @param crc    whether every frame has a CRC
	 */
	Layer3Stream(Layer3Format format, boolean padded, boolean crc) {
		this.format = format;
		this.padded = padded;
		this.crc = crc;
		for (int c = 0; c < format.channels(); c++) spectra.add(new ArrayList<>());
	}

	/**
	 * Returns whether the next frame gets a padding byte.
	 *
	 * @param bitrate the frame's bitrate in kbit/s
	 * @return true if it is padded
	 */
	private boolean isNextPadded(int bitrate) {
		return padded && remainder + format.scaledFrameLength(bitrate) % format.rate() >= format.rate();
	}

	/**
	 * Returns how many bytes of main data the next frame holds itself.
	 *
	 * @param bitrate the frame's bitrate in kbit/s
	 * @return the number of bytes
	 */
	int slot(int bitrate) {
		int length = format.scaledFrameLength(bitrate) / format.rate() + (isNextPadded(bitrate) ? 1 : 0);
		return length - 4 - (crc ? 2 : 0) - format.sideInfoBytes();
	}

	/**
	 * Returns how many bytes of main data the next frame can use, with the reservoir.
	 *
	 * @param bitrate the frame's bitrate in kbit/s
	 * @return the number of bytes
	 */
	int available(int bitrate) { return capacity - mainData.size() + slot(bitrate); }

	/**
	 * Adds the informational frame an encoder puts first, whose main data is not
	 * audio but a tag giving the number of frames. It decodes as silence.
	 *
	 * @param bitrate the frame's bitrate in kbit/s
	 * @param frames  the number of frames that will follow
	 */
	void addInformation(int bitrate, int frames) {
		int slot = slot(bitrate);
		// add(...) would fill part of a longer frame with zeros before the tag is written
		if (slot >= 1 << format.mainDataBeginBits()) throw new IllegalArgumentException("Frame too long for a tag");
		Layer3Granule[][] silence = new Layer3Granule[format.granules()][format.channels()];
		for (Layer3Granule[] granule : silence) {
			for (int c = 0; c < granule.length; c++) granule[c] = new Layer3Granule(format);
		}
		add(bitrate, false, false, silence);

		BitWriter tag = new BitWriter();
		tag.write("Info".getBytes(StandardCharsets.US_ASCII));
		// Only the frame count is present
		tag.write(1, 32);
		tag.write(frames, 32);
		mainData.writeBytes(tag.toByteArray());
		mainData.writeBytes(new byte[slot - tag.length() / 8]);
	}

	/**
	 * Adds a frame.
	 *
	 * @param bitrate   the frame's bitrate in kbit/s
	 * @param midSide   whether the channels are coded as mid and side
	 * @param intensity whether the high bands of the channels are coded by intensity
	 * @param granules  the granules, indexed {@code [granule][channel]}
	 */
	void add(int bitrate, boolean midSide, boolean intensity, Layer3Granule[][] granules) {
		int slot = slot(bitrate);
		int available = available(bitrate);
		int header = format.header(bitrate, isNextPadded(bitrate), midSide, intensity, crc);
		BitWriter side = new BitWriter();
		side.write(capacity - mainData.size(), format.mainDataBeginBits());
		// Private bits, and in MPEG-1 the flags for sharing scalefactors between granules
		if (format.mpeg1()) {
			side.write(0, format.channels() == 1 ? 5 : 3);
			for (Layer3Granule channel : granules[1]) side.write(channel.sharedGroups(), 4);
		} else {
			side.write(0, format.channels());
		}

		BitWriter data = new BitWriter();
		for (Layer3Granule[] granule : granules) {
			for (Layer3Granule channel : granule) {
				channel.writeSideInfo(side);
				data.append(channel.mainData());
			}
			addSpectra(granule, midSide, intensity);
		}

		byte[] bytes = data.toByteArray();
		if (side.length() != 8 * format.sideInfoBytes()) throw new IllegalStateException("Wrong side information");
		if (bytes.length > available) throw new IllegalArgumentException("Frame does not fit in " + available + " bytes");

		if (padded) {
			remainder += format.scaledFrameLength(bitrate) % format.rate();
			remainder %= format.rate();
		}

		BitWriter head = new BitWriter();
		head.write(header, 32);
		if (crc) {
			// It covers the second half of the header and the side information
			BitWriter covered = new BitWriter();
			covered.write(header, 16);
			covered.append(side);
			head.write(covered.crc(16, 0x8005, 0xFFFF), 16);
		}
		head.append(side);

		mainData.writeBytes(bytes);
		heads.add(head.toByteArray());
		slots.add(slot);
		capacity += slot;

		// The next frame can only point so far back, so anything older is filled with zeros
		int excess = capacity - mainData.size() - ((1 << format.mainDataBeginBits()) - 1);
		if (excess > 0) mainData.writeBytes(new byte[excess]);
	}

	/**
	 * Records the spectra of a granule, as left and right.
	 *
	 * @param granule   the granule's channels
	 * @param midSide   whether they are mid and side
	 * @param intensity whether their high bands are coded by intensity
	 */
	private void addSpectra(Layer3Granule[] granule, boolean midSide, boolean intensity) {
		blockTypes.add(granule[0].blockType());
		for (int c = 0; c < granule.length; c++) {
			if (granule[c].blockType() != granule[0].blockType()) throw new IllegalArgumentException("Block types differ");
			spectra.get(c).add(granule[c].spectrum());
		}

		if (midSide || intensity) {
			int last = blockTypes.size() - 1;
			double[] first = spectra.get(0).get(last);
			double[] second = spectra.get(1).get(last);
			boolean[] split = new boolean[first.length];
			if (intensity) split = granule[1].splitByIntensity(first, second);

			for (int i = 0; i < first.length && midSide; i++) {
				if (split[i]) continue;
				double mid = first[i];
				double side = second[i];
				first[i] = (mid + side) / Math.sqrt(2);
				second[i] = (mid - side) / Math.sqrt(2);
			}
		}
	}

	/**
	 * Returns the stream.
	 *
	 * @return the frames, back to back
	 */
	byte[] toByteArray() {
		byte[] data = mainData.toByteArray();
		byte[] out = new byte[capacity + heads.stream().mapToInt(head -> head.length).sum()];
		int position = 0;
		int used = 0;

		for (int i = 0; i < heads.size(); i++) {
			byte[] head = heads.get(i);
			System.arraycopy(head, 0, out, position, head.length);
			position += head.length;

			int length = Math.max(0, Math.min(slots.get(i), data.length - used));
			System.arraycopy(data, used, out, position, length);
			position += slots.get(i);
			used += length;
		}

		return out;
	}

	/**
	 * Returns the audio a decoder must produce: the synthesis, by the standard's
	 * formulas, of the spectra the frames were built from. No bitstream is parsed.
	 *
	 * @return the 16-bit audio of every frame, with no delay removed
	 */
	PcmAudio reference() {
		double[][] channels = new double[format.channels()][];
		for (int c = 0; c < channels.length; c++) {
			channels[c] = Layer3Filterbank.synthesize(format, spectra.get(c), blockTypes);
		}
		return PcmAudio.quantize(format.rate(), 16, channels);
	}
}
