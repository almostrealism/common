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

/**
 * Encodes PCM as a layer III stream (MPEG-1, MPEG-2 or MPEG-2.5 by its sample
 * rate), so the tests can make their MP3 inputs.
 *
 * <p>It has no psychoacoustic model: every granule is quantised as finely as its
 * share of the bits allows. In place of one, it goes through the features of the
 * bitstream a decoder must handle in a fixed rotation: the ways of coding
 * scalefactors, both scalefactor steps, pre-emphasis, window gains, and in stereo
 * mid/side coding switched on for two frames and off for two. Blocks are short
 * around sharp attacks in the signal, with the transitional block types on either
 * side of them, and frames with short blocks draw on a reservoir of bits that
 * the others leave.</p>
 *
 * <p>A conservative encoder leaves out two features, table B for quadruples and
 * mid/side coding of short blocks, so that a stream can be checked against the
 * {@code javamp3} library, which misreads them: it looks table B up in the wrong place,
 * and it reorders the lines of short blocks before it undoes mid/side coding, then
 * leaves out those that moved past the last coded one.</p>
 */
final class Layer3Encoder {
	/**
	 * Samples by which a decode lags the encoded audio: 1057 of the filterbank and
	 * the rest added, which makes the total what common encoders and decoders have.
	 */
	static final int DELAY = 1105;

	/** Samples of delay the filterbank has of its own. */
	private static final int FILTERBANK_DELAY = 1057;

	/** Rise in high-frequency energy between sixths of a block that makes blocks short. */
	private static final double ATTACK = 10;

	/** The stream's format. */
	private final Layer3Format format;

	/** Whether table B and mid/side coding of short blocks are left out. */
	private final boolean conservative;

	/** The subband samples of each channel. */
	private final double[][][] subbands;

	/** The number of frames the audio takes. */
	private final int frames;

	/**
	 * Creates an encoder that uses every feature it has.
	 *
	 * @param audio the audio
	 */
	Layer3Encoder(PcmAudio audio) {
		this(audio, false);
	}

	/**
	 * Creates an encoder.
	 *
	 * @param audio        the audio
	 * @param conservative whether to leave out table B and mid/side coding of short blocks
	 */
	Layer3Encoder(PcmAudio audio, boolean conservative) {
		this.conservative = conservative;
		this.format = new Layer3Format(audio.rate(), audio.channels());
		this.frames = (audio.frames() + DELAY + format.samplesPerFrame() - 1) / format.samplesPerFrame();
		this.subbands = new double[audio.channels()][][];
		for (int c = 0; c < subbands.length; c++) {
			subbands[c] = Layer3Filterbank.analyze(audio.normalized(c), DELAY - FILTERBANK_DELAY,
					frames * format.samplesPerFrame() / 32);
		}
	}

	/**
	 * Encodes the audio at a constant bitrate.
	 *
	 * @param bitrate     the bitrate in kbit/s
	 * @param information whether an informational frame comes first
	 * @return the stream
	 */
	Layer3Stream encode(int bitrate, boolean information) {
		Layer3Stream stream = new Layer3Stream(format, true);
		if (information) stream.addInformation(bitrate, frames);
		for (int f = 0; f < frames; f++) encodeFrame(stream, f, bitrate);
		return stream;
	}

	/**
	 * Encodes the audio at a variable bitrate, without padding, after an
	 * informational frame.
	 *
	 * @param information the bitrate of the informational frame in kbit/s
	 * @param bitrates    the bitrate of every other frame in kbit/s
	 * @return the stream
	 */
	Layer3Stream encodeVariable(int information, int... bitrates) {
		if (bitrates.length != frames) throw new IllegalArgumentException("The audio takes " + frames + " frames");
		Layer3Stream stream = new Layer3Stream(format, false);
		stream.addInformation(information, frames);
		for (int f = 0; f < frames; f++) encodeFrame(stream, f, bitrates[f]);
		return stream;
	}

	/**
	 * Encodes a frame.
	 *
	 * @param stream  the stream to add it to
	 * @param frame   the frame's index
	 * @param bitrate its bitrate in kbit/s
	 */
	private void encodeFrame(Layer3Stream stream, int frame, int bitrate) {
		int channels = format.channels();
		Layer3Granule[][] granules = new Layer3Granule[format.granules()][channels];
		int first = frame * granules.length;

		boolean demanding = false;
		for (int g = 0; g < granules.length; g++) demanding |= blockType(first + g) == Layer3Format.SHORT;
		boolean midSide = channels == 2 && frame % 4 >= 2 && !(conservative && demanding);
		int bits = 8 * (demanding ? stream.available(bitrate) : stream.slot(bitrate) * 9 / 10);
		int parts = granules.length * channels;

		for (int g = 0; g < granules.length; g++) {
			int blockType = blockType(first + g);
			double[][] spectra = new double[channels][];
			for (int c = 0; c < channels; c++) {
				spectra[c] = Layer3Filterbank.forward(subbands[c], first + g, blockType);
			}

			for (int i = 0; i < Layer3Format.GRANULE && midSide; i++) {
				double left = spectra[0][i];
				double right = spectra[1][i];
				spectra[0][i] = (left + right) / Math.sqrt(2);
				spectra[1][i] = (left - right) / Math.sqrt(2);
			}

			for (int c = 0; c < channels; c++) {
				granules[g][c] = granule(first + g + c, blockType);
				if (conservative) granules[g][c].useTableAOnly();
				granules[g][c].quantize(spectra[c], Math.min(bits / parts, Layer3Granule.MAX_BITS));
				bits -= granules[g][c].mainData().length();
				parts--;
			}
		}

		stream.add(bitrate, midSide, false, granules);
	}

	/**
	 * Creates an empty granule whose scalefactors and gains are next in the rotation.
	 *
	 * @param turn      the position in the rotation
	 * @param blockType the block type
	 * @return the granule
	 */
	private Layer3Granule granule(int turn, int blockType) {
		boolean isShort = blockType == Layer3Format.SHORT;
		int[] codes = format.mpeg1() ? new int[] { 9, 5, 8 } : new int[] { 197, 446, 507 };
		// Short blocks have no pre-emphasis, which the last code implies in MPEG-2
		int choice = turn % (isShort ? 2 : 3);
		int[] widths = format.scalefactorWidths(blockType, codes[choice], false);
		int[] scalefactors = new int[widths.length];
		for (int i = 0; i < widths.length; i++) scalefactors[i] = (i + turn) % (1 << widths[i]);

		int[] gains = new int[3];
		if (isShort) gains[turn % 3] = 1;
		return new Layer3Granule(format, blockType, codes[choice], scalefactors, turn % 5 == 4, choice == 2, gains);
	}

	/**
	 * Returns the block type of a granule.
	 *
	 * @param granule the granule's index
	 * @return 2 if its blocks are short, 1 or 3 if only those after or before it
	 *         are, otherwise 0
	 */
	private int blockType(int granule) {
		if (isShort(granule)) return Layer3Format.SHORT;
		if (isShort(granule + 1)) return 1;
		return isShort(granule - 1) ? 3 : 0;
	}

	/**
	 * Returns whether the blocks of a granule are short: where there is an attack,
	 * and between two granules with attacks, since a single long block cannot
	 * follow one short block and precede another.
	 *
	 * @param granule the granule's index
	 * @return true for short blocks
	 */
	private boolean isShort(int granule) {
		return hasAttack(granule) || (hasAttack(granule - 1) && hasAttack(granule + 1));
	}

	/**
	 * Returns whether the high frequencies of any channel rise sharply inside the
	 * block of a granule.
	 *
	 * @param granule the granule's index
	 * @return true if they do, false outside the audio
	 */
	private boolean hasAttack(int granule) {
		if (granule < 1 || granule >= frames * format.granules()) return false;

		double[] energies = new double[6];
		for (double[][] channel : subbands) {
			for (int i = 0; i < 36; i++) {
				double[] slot = channel[(granule - 1) * 18 + i];
				for (int band = 8; band < slot.length; band++) energies[i / 6] += slot[band] * slot[band];
			}
		}

		for (int i = 1; i < energies.length; i++) {
			if (energies[i] > ATTACK * (energies[i - 1] + 1e-3)) return true;
		}

		return false;
	}
}
