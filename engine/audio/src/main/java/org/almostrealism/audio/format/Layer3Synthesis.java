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

import java.util.Arrays;

/**
 * Turns the decoded spectrum of a layer III granule into PCM: reordering of
 * short blocks, alias reduction, the inverse MDCT with overlap-add, and the
 * 32-band polyphase synthesis filterbank. Carries the overlap and filterbank
 * state from one granule to the next, so one instance decodes one stream.
 *
 * <p>Ported from the public-domain (CC0) minimp3 decoder by Lieff (its scalar
 * code path), producing 16-bit samples rounded as minimp3 rounds them. Unlike
 * minimp3, the overlap a granule leaves is kept with the granule's own window
 * applied: minimp3 applies the window of the next granule to it, which is the
 * same only where the shapes of the two match. They do not where a mixed block
 * follows a start block that is not mixed.</p>
 */
final class Layer3Synthesis {
	/** Number of spectral values per channel in a granule. */
	private static final int GRANULE = Layer3Spectrum.GRANULE;

	/** Alias-reduction butterfly coefficients: cs, then ca. */
	private static final float[][] ALIAS = {
			{ 0.85749293f, 0.88174200f, 0.94962865f, 0.98331459f, 0.99551782f, 0.99916056f, 0.99989920f, 0.99999316f },
			{ 0.51449576f, 0.47173197f, 0.31337745f, 0.18191320f, 0.09457419f, 0.04096558f, 0.01419856f, 0.00369997f } };

	/** Twiddle factors of the 36-point inverse MDCT. */
	private static final float[] TWIDDLE_9 = {
			0.73727734f, 0.79335334f, 0.84339145f, 0.88701083f, 0.92387953f, 0.95371695f, 0.97629601f, 0.99144486f,
			0.99904822f, 0.67559021f, 0.60876143f, 0.53729961f, 0.46174861f, 0.38268343f, 0.30070580f, 0.21643961f,
			0.13052619f, 0.04361938f };

	/** Twiddle factors of the 12-point inverse MDCT. */
	private static final float[] TWIDDLE_3 = {
			0.79335334f, 0.92387953f, 0.99144486f, 0.60876143f, 0.38268343f, 0.13052619f };

	/**
	 * Halves of the long-block windows: that of a normal block, then the steeper
	 * one next to short blocks, which ends a start block and, reversed, begins a
	 * stop block. Each has the first 9 values of the falling half, then the last 9
	 * from the end.
	 */
	private static final float[][] MDCT_WINDOW = {
			{ 0.99904822f, 0.99144486f, 0.97629601f, 0.95371695f, 0.92387953f, 0.88701083f, 0.84339145f,
					0.79335334f, 0.73727734f, 0.04361938f, 0.13052619f, 0.21643961f, 0.30070580f, 0.38268343f,
					0.46174861f, 0.53729961f, 0.60876143f, 0.67559021f },
			{ 1, 1, 1, 1, 1, 1, 0.99144486f, 0.92387953f, 0.79335334f, 0, 0, 0, 0, 0, 0,
					0.13052619f, 0.38268343f, 0.60876143f } };

	/** Secant factors of the 32-point DCT-II of the filterbank. */
	private static final float[] SEC = {
			10.19000816f, 0.50060302f, 0.50241929f, 3.40760851f, 0.50547093f, 0.52249861f, 2.05778098f,
			0.51544732f, 0.56694406f, 1.48416460f, 0.53104258f, 0.64682180f, 1.16943991f, 0.55310392f,
			0.78815460f, 0.97256821f, 0.58293498f, 1.06067765f, 0.83934963f, 0.62250412f, 1.72244716f,
			0.74453628f, 0.67480832f, 5.10114861f };

	/** The synthesis window, in pairs per step, scaled to 16-bit output. */
	private static final float[] SYNTH_WINDOW = {
			-1, 26, -31, 208, 218, 401, -519, 2063, 2000, 4788, -5517, 7134, 5959, 35640, -39336, 74992,
			-1, 24, -35, 202, 222, 347, -581, 2080, 1952, 4425, -5879, 7640, 5288, 33791, -41176, 74856,
			-1, 21, -38, 196, 225, 294, -645, 2087, 1893, 4063, -6237, 8092, 4561, 31947, -43006, 74630,
			-1, 19, -41, 190, 227, 244, -711, 2085, 1822, 3705, -6589, 8492, 3776, 30112, -44821, 74313,
			-1, 17, -45, 183, 228, 197, -779, 2075, 1739, 3351, -6935, 8840, 2935, 28289, -46617, 73908,
			-1, 16, -49, 176, 228, 153, -848, 2057, 1644, 3004, -7271, 9139, 2037, 26482, -48390, 73415,
			-2, 14, -53, 169, 227, 111, -919, 2032, 1535, 2663, -7597, 9389, 1082, 24694, -50137, 72835,
			-2, 13, -58, 161, 224, 72, -991, 2001, 1414, 2330, -7910, 9592, 70, 22929, -51853, 72169,
			-2, 11, -63, 154, 221, 36, -1064, 1962, 1280, 2006, -8209, 9750, -998, 21189, -53534, 71420,
			-2, 10, -68, 147, 215, 2, -1137, 1919, 1131, 1692, -8491, 9863, -2122, 19478, -55178, 70590,
			-3, 9, -73, 139, 208, -29, -1210, 1870, 970, 1388, -8755, 9935, -3300, 17799, -56778, 69679,
			-3, 8, -79, 132, 200, -57, -1283, 1817, 794, 1095, -8998, 9966, -4533, 16155, -58333, 68692,
			-4, 7, -85, 125, 189, -83, -1356, 1759, 605, 814, -9219, 9959, -5818, 14548, -59838, 67629,
			-4, 7, -91, 117, 177, -106, -1428, 1698, 402, 545, -9416, 9916, -7154, 12980, -61289, 66494,
			-5, 6, -97, 111, 163, -127, -1498, 1634, 185, 288, -9585, 9838, -8540, 11455, -62684, 65290 };

	/** Windowed overlap of the inverse MDCT of each channel, 18 values per subband. */
	private final float[][] overlap = new float[2][GRANULE];

	/** Filterbank history shared by both channels, interleaved. */
	private final float[] qmfState = new float[15 * 64];

	/** Workspace of the filterbank, and of the short-block reordering. */
	private final float[] lins = new float[(18 + 15) * 64];

	/**
	 * Synthesises one granule of every channel.
	 *
	 * @param spectrum the decoded spectrum of both channels, the second at 576;
	 *                 overwritten
	 * @param info     the side information of each channel
	 * @param channels the channel count
	 * @param pcm      receives 576 interleaved 16-bit samples per channel
	 */
	void synthesize(float[] spectrum, Layer3GranuleInfo[] info, int channels, short[] pcm) {
		for (int ch = 0; ch < channels; ch++) {
			Layer3GranuleInfo gr = info[ch];
			int start = ch * GRANULE;
			int aliasBands = 31;

			if (gr.hasShortBands()) {
				aliasBands = gr.getMixedSubbands() - 1;
				reorder(spectrum, start + gr.getMixedSubbands() * 18, gr);
			}

			antialias(spectrum, start, aliasBands);
			imdct(spectrum, start, overlap[ch], gr);
			changeSign(spectrum, start);
		}

		synthesizeGranule(spectrum, channels, pcm);
	}

	/**
	 * Reorders short-block values from window-major to frequency-major order,
	 * interleaving the three windows of each band.
	 *
	 * @param buf   the spectrum
	 * @param start the index of the first short-block value
	 * @param gr    the channel's side information
	 */
	private void reorder(float[] buf, int start, Layer3GranuleInfo gr) {
		int src = start;
		int dst = 0;

		for (int b = gr.getFirstShortBand(); gr.getBandWidth(b) != 0; b += 3) {
			int len = gr.getBandWidth(b);
			for (int i = 0; i < len; i++, src++) {
				lins[dst++] = buf[src];
				lins[dst++] = buf[src + len];
				lins[dst++] = buf[src + 2 * len];
			}

			src += 2 * len;
		}

		System.arraycopy(lins, 0, buf, start, dst);
	}

	/**
	 * Applies the alias-reduction butterflies between adjacent subbands.
	 *
	 * @param buf   the spectrum
	 * @param start the index of the channel's first value
	 * @param bands the number of subband boundaries to process
	 */
	private static void antialias(float[] buf, int start, int bands) {
		for (int g = start; bands > 0; bands--, g += 18) {
			for (int i = 0; i < 8; i++) {
				float u = buf[g + 18 + i];
				float d = buf[g + 17 - i];
				buf[g + 18 + i] = u * ALIAS[0][i] - d * ALIAS[1][i];
				buf[g + 17 - i] = u * ALIAS[1][i] + d * ALIAS[0][i];
			}
		}
	}

	/**
	 * Applies the inverse MDCT to every subband of a channel, as normal long
	 * blocks in a mixed block's lowest subbands and otherwise according to the
	 * block type.
	 *
	 * @param buf     the spectrum
	 * @param start   the index of the channel's first value
	 * @param overlap the channel's overlap
	 * @param gr      the channel's side information
	 */
	private static void imdct(float[] buf, int start, float[] overlap, Layer3GranuleInfo gr) {
		int longBands = gr.getMixedSubbands();
		int split = 18 * longBands;
		imdct36(buf, start, overlap, 0, MDCT_WINDOW[0], MDCT_WINDOW[0], longBands);

		if (gr.hasShortBands()) {
			imdctShort(buf, start + split, overlap, split, 32 - longBands);
		} else {
			float[] rise = MDCT_WINDOW[gr.isStopBlock() ? 1 : 0];
			float[] fall = MDCT_WINDOW[gr.isStartBlock() ? 1 : 0];
			imdct36(buf, start + split, overlap, split, rise, fall, 32 - longBands);
		}
	}

	/**
	 * A 9-point DCT-III in place.
	 *
	 * @param y   the values
	 * @param off the index of the first value
	 */
	private static void dct3n9(float[] y, int off) {
		float s0 = y[off];
		float s2 = y[off + 2];
		float s4 = y[off + 4];
		float s6 = y[off + 6];
		float s8 = y[off + 8];
		float t0 = s0 + s6 * 0.5f;
		s0 -= s6;
		float t4 = (s4 + s2) * 0.93969262f;
		float t2 = (s8 + s2) * 0.76604444f;
		s6 = (s4 - s8) * 0.17364818f;
		s4 += s8 - s2;

		s2 = s0 - s4 * 0.5f;
		y[off + 4] = s4 + s0;
		s8 = t0 - t2 + s6;
		s0 = t0 - t4 + t2;
		s4 = t0 + t4 - s6;

		float s1 = y[off + 1];
		float s3 = y[off + 3];
		float s5 = y[off + 5];
		float s7 = y[off + 7];

		s3 *= 0.86602540f;
		t0 = (s5 + s1) * 0.98480775f;
		t4 = (s5 - s7) * 0.34202014f;
		t2 = (s1 + s7) * 0.64278761f;
		s1 = (s1 - s5 - s7) * 0.86602540f;

		s5 = t0 - s3 - t2;
		s7 = t4 - s3 - t0;
		s3 = t4 + s3 - t2;

		y[off] = s4 - s7;
		y[off + 1] = s2 + s1;
		y[off + 2] = s0 - s3;
		y[off + 3] = s8 + s5;
		y[off + 5] = s8 - s5;
		y[off + 6] = s0 + s3;
		y[off + 7] = s2 - s1;
		y[off + 8] = s4 + s7;
	}

	/**
	 * The 36-point inverse MDCT with windowing and overlap-add.
	 *
	 * @param buf     the spectrum
	 * @param g       the index of the first subband's first value
	 * @param overlap the overlap
	 * @param o       the index in {@code overlap} of the first subband's overlap
	 * @param rise    the window half, reversed, that the block begins with
	 * @param fall    the window half that the block ends with
	 * @param bands   the number of subbands
	 */
	private static void imdct36(float[] buf, int g, float[] overlap, int o,
								float[] rise, float[] fall, int bands) {
		float[] co = new float[9];
		float[] si = new float[9];

		for (int j = 0; j < bands; j++, g += 18, o += 18) {
			co[0] = -buf[g];
			si[0] = buf[g + 17];
			for (int i = 0; i < 4; i++) {
				si[8 - 2 * i] = buf[g + 4 * i + 1] - buf[g + 4 * i + 2];
				co[1 + 2 * i] = buf[g + 4 * i + 1] + buf[g + 4 * i + 2];
				si[7 - 2 * i] = buf[g + 4 * i + 4] - buf[g + 4 * i + 3];
				co[2 + 2 * i] = -(buf[g + 4 * i + 3] + buf[g + 4 * i + 4]);
			}

			dct3n9(co, 0);
			dct3n9(si, 0);

			si[1] = -si[1];
			si[3] = -si[3];
			si[5] = -si[5];
			si[7] = -si[7];

			for (int i = 0; i < 9; i++) {
				float first = co[i] * TWIDDLE_9[9 + i] + si[i] * TWIDDLE_9[i];
				float second = co[i] * TWIDDLE_9[i] - si[i] * TWIDDLE_9[9 + i];
				buf[g + i] = overlap[o + i] - first * rise[9 + i];
				buf[g + 17 - i] = overlap[o + 17 - i] + first * rise[i];
				overlap[o + i] = second * fall[i];
				overlap[o + 17 - i] = second * fall[9 + i];
			}
		}
	}

	/**
	 * A 3-point inverse DCT.
	 *
	 * @param x0  the first input
	 * @param x1  the second input
	 * @param x2  the third input
	 * @param dst receives the three outputs
	 */
	private static void idct3(float x0, float x1, float x2, float[] dst) {
		float m1 = x1 * 0.86602540f;
		float a1 = x0 - x2 * 0.5f;
		dst[1] = x0 + x2;
		dst[0] = a1 + m1;
		dst[2] = a1 - m1;
	}

	/**
	 * The 12-point inverse MDCT of one short window, windowed and added to a block.
	 *
	 * @param x   the source values (every third value is the window's)
	 * @param xo  the index of the window's first value in {@code x}
	 * @param dst the block, to which twelve outputs are added
	 * @param d   the index in {@code dst} of the first output
	 */
	private static void imdct12(float[] x, int xo, float[] dst, int d) {
		float[] co = new float[3];
		float[] si = new float[3];
		idct3(-x[xo], x[xo + 6] + x[xo + 3], x[xo + 12] + x[xo + 9], co);
		idct3(x[xo + 15], x[xo + 12] - x[xo + 9], x[xo + 6] - x[xo + 3], si);
		si[1] = -si[1];

		for (int i = 0; i < 3; i++) {
			float first = co[i] * TWIDDLE_3[3 + i] + si[i] * TWIDDLE_3[i];
			float second = co[i] * TWIDDLE_3[i] - si[i] * TWIDDLE_3[3 + i];
			dst[d + i] -= first * TWIDDLE_3[5 - i];
			dst[d + 5 - i] += first * TWIDDLE_3[2 - i];
			dst[d + 6 + i] += second * TWIDDLE_3[2 - i];
			dst[d + 11 - i] += second * TWIDDLE_3[5 - i];
		}
	}

	/**
	 * The inverse MDCT of short-block subbands: three overlapping 12-point
	 * transforms per subband, in the middle of the 36 samples a long one covers.
	 *
	 * @param buf     the spectrum
	 * @param g       the index of the first subband's first value
	 * @param overlap the overlap
	 * @param o       the index in {@code overlap} of the first subband's overlap
	 * @param bands   the number of subbands
	 */
	private static void imdctShort(float[] buf, int g, float[] overlap, int o, int bands) {
		float[] values = new float[18];
		float[] block = new float[36];

		for (; bands > 0; bands--, o += 18, g += 18) {
			System.arraycopy(buf, g, values, 0, 18);
			System.arraycopy(overlap, o, block, 0, 18);
			Arrays.fill(block, 18, 36, 0);
			for (int w = 0; w < 3; w++) imdct12(values, w, block, 6 + 6 * w);
			System.arraycopy(block, 0, buf, g, 18);
			System.arraycopy(block, 18, overlap, o, 18);
		}
	}

	/**
	 * Negates every odd sample of every odd subband, the frequency inversion the
	 * filterbank expects.
	 *
	 * @param buf   the spectrum
	 * @param start the index of the channel's first value
	 */
	private static void changeSign(float[] buf, int start) {
		for (int b = 0, g = start + 18; b < 32; b += 2, g += 36) {
			for (int i = 1; i < 18; i += 2) buf[g + i] = -buf[g + i];
		}
	}

	/**
	 * The 32-point DCT-II of the filterbank, applied across the subbands of
	 * each of {@code n} time slots.
	 *
	 * @param buf   the subband samples (subband-major, 18 per subband)
	 * @param start the index of the channel's first value
	 * @param n     the number of time slots
	 */
	private static void dct2(float[] buf, int start, int n) {
		float[][] t = new float[4][8];

		for (int k = 0; k < n; k++) {
			int y = start + k;

			for (int i = 0; i < 8; i++) {
				float x0 = buf[y + i * 18];
				float x1 = buf[y + (15 - i) * 18];
				float x2 = buf[y + (16 + i) * 18];
				float x3 = buf[y + (31 - i) * 18];
				float t0 = x0 + x3;
				float t1 = x1 + x2;
				float t2 = (x1 - x2) * SEC[3 * i];
				float t3 = (x0 - x3) * SEC[3 * i + 1];
				t[0][i] = t0 + t1;
				t[1][i] = (t0 - t1) * SEC[3 * i + 2];
				t[2][i] = t3 + t2;
				t[3][i] = (t3 - t2) * SEC[3 * i + 2];
			}

			for (float[] x : t) dct8(x);

			for (int i = 0; i < 7; i++, y += 4 * 18) {
				buf[y] = t[0][i];
				buf[y + 18] = t[2][i] + t[3][i] + t[3][i + 1];
				buf[y + 2 * 18] = t[1][i] + t[1][i + 1];
				buf[y + 3 * 18] = t[2][i + 1] + t[3][i] + t[3][i + 1];
			}

			buf[y] = t[0][7];
			buf[y + 18] = t[2][7] + t[3][7];
			buf[y + 2 * 18] = t[1][7];
			buf[y + 3 * 18] = t[3][7];
		}
	}

	/**
	 * The 8-point DCT stage of {@link #dct2(float[], int, int)}, in place.
	 *
	 * @param x the eight values
	 */
	private static void dct8(float[] x) {
		float x0 = x[0];
		float x1 = x[1];
		float x2 = x[2];
		float x3 = x[3];
		float x4 = x[4];
		float x5 = x[5];
		float x6 = x[6];
		float x7 = x[7];
		float xt;
		xt = x0 - x7;
		x0 += x7;
		x7 = x1 - x6;
		x1 += x6;
		x6 = x2 - x5;
		x2 += x5;
		x5 = x3 - x4;
		x3 += x4;
		x4 = x0 - x3;
		x0 += x3;
		x3 = x1 - x2;
		x1 += x2;
		x[0] = x0 + x1;
		x[4] = (x0 - x1) * 0.70710677f;
		x5 = x5 + x6;
		x6 = (x6 + x7) * 0.70710677f;
		x7 = x7 + xt;
		x3 = (x3 + x4) * 0.70710677f;
		x5 -= x7 * 0.198912367f;
		x7 += x5 * 0.382683432f;
		x5 -= x7 * 0.198912367f;
		x0 = xt - x6;
		xt += x6;
		x[1] = (xt + x7) * 0.50979561f;
		x[2] = (x4 + x3) * 0.54119611f;
		x[3] = (x0 - x5) * 0.60134488f;
		x[5] = (x0 + x5) * 0.89997619f;
		x[6] = (x4 - x3) * 1.30656302f;
		x[7] = (xt - x7) * 2.56291556f;
	}

	/**
	 * Runs the polyphase filterbank over the 18 time slots of a granule.
	 *
	 * @param buf      the spectrum after the inverse MDCT
	 * @param channels the channel count
	 * @param pcm      receives the interleaved samples
	 */
	private void synthesizeGranule(float[] buf, int channels, short[] pcm) {
		int slots = 18;
		for (int ch = 0; ch < channels; ch++) dct2(buf, ch * GRANULE, slots);

		System.arraycopy(qmfState, 0, lins, 0, 15 * 64);
		Arrays.fill(lins, 15 * 64, 15 * 64 + 64 * slots, 0);

		for (int i = 0; i < slots; i += 2) {
			synth(buf, i, channels, pcm, 32 * channels * i, i * 64);
		}

		if (channels == 1) {
			for (int i = 0; i < 15 * 64; i += 2) qmfState[i] = lins[slots * 64 + i];
		} else {
			System.arraycopy(lins, slots * 64, qmfState, 0, 15 * 64);
		}
	}

	/**
	 * Computes two output samples from the filterbank history, the boundary
	 * pair of {@link #synth(float[], int, int, short[], int, int)}.
	 *
	 * @param pcm      the output
	 * @param p        the index of the first output sample
	 * @param channels the channel count (the output stride)
	 * @param z        the index in {@link #lins} of the history to read
	 */
	private void synthPair(short[] pcm, int p, int channels, int z) {
		float a;
		a = (lins[z + 14 * 64] - lins[z]) * 29;
		a += (lins[z + 64] + lins[z + 13 * 64]) * 213;
		a += (lins[z + 12 * 64] - lins[z + 2 * 64]) * 459;
		a += (lins[z + 3 * 64] + lins[z + 11 * 64]) * 2037;
		a += (lins[z + 10 * 64] - lins[z + 4 * 64]) * 5153;
		a += (lins[z + 5 * 64] + lins[z + 9 * 64]) * 6574;
		a += (lins[z + 8 * 64] - lins[z + 6 * 64]) * 37489;
		a += lins[z + 7 * 64] * 75038;
		pcm[p] = scale(a);

		z += 2;
		a = lins[z + 14 * 64] * 104;
		a += lins[z + 12 * 64] * 1567;
		a += lins[z + 10 * 64] * 9727;
		a += lins[z + 8 * 64] * 64019;
		a += lins[z + 6 * 64] * -9975;
		a += lins[z + 4 * 64] * -45;
		a += lins[z + 2 * 64] * 146;
		a += lins[z] * -5;
		pcm[p + 16 * channels] = scale(a);
	}

	/**
	 * Produces 64 samples per channel from two time slots.
	 *
	 * @param buf      the subband samples
	 * @param x        the index of the first time slot of the left channel
	 * @param channels the channel count
	 * @param pcm      the output
	 * @param dst      the index of the first output sample of the left channel
	 * @param base     the index in {@link #lins} of this pair of slots' history
	 */
	private void synth(float[] buf, int x, int channels, short[] pcm, int dst, int base) {
		int xr = x + GRANULE * (channels - 1);
		int dstr = dst + (channels - 1);
		int zlin = base + 15 * 64;

		lins[zlin + 4 * 15] = buf[x + 18 * 16];
		lins[zlin + 4 * 15 + 1] = buf[xr + 18 * 16];
		lins[zlin + 4 * 15 + 2] = buf[x];
		lins[zlin + 4 * 15 + 3] = buf[xr];

		lins[zlin + 4 * 31] = buf[x + 1 + 18 * 16];
		lins[zlin + 4 * 31 + 1] = buf[xr + 1 + 18 * 16];
		lins[zlin + 4 * 31 + 2] = buf[x + 1];
		lins[zlin + 4 * 31 + 3] = buf[xr + 1];

		synthPair(pcm, dstr, channels, base + 4 * 15 + 1);
		synthPair(pcm, dstr + 32 * channels, channels, base + 4 * 15 + 64 + 1);
		synthPair(pcm, dst, channels, base + 4 * 15);
		synthPair(pcm, dst + 32 * channels, channels, base + 4 * 15 + 64);

		float[] a = new float[4];
		float[] b = new float[4];

		for (int i = 14; i >= 0; i--) {
			lins[zlin + 4 * i] = buf[x + 18 * (31 - i)];
			lins[zlin + 4 * i + 1] = buf[xr + 18 * (31 - i)];
			lins[zlin + 4 * i + 2] = buf[x + 1 + 18 * (31 - i)];
			lins[zlin + 4 * i + 3] = buf[xr + 1 + 18 * (31 - i)];
			lins[zlin + 4 * (i + 16)] = buf[x + 1 + 18 * (1 + i)];
			lins[zlin + 4 * (i + 16) + 1] = buf[xr + 1 + 18 * (1 + i)];
			lins[zlin + 4 * (i - 16) + 2] = buf[x + 18 * (1 + i)];
			lins[zlin + 4 * (i - 16) + 3] = buf[xr + 18 * (1 + i)];

			int w = (14 - i) * 16;
			for (int k = 0; k < 8; k++, w += 2) {
				float w0 = SYNTH_WINDOW[w];
				float w1 = SYNTH_WINDOW[w + 1];
				int vz = zlin + 4 * i - k * 64;
				int vy = zlin + 4 * i - (15 - k) * 64;

				for (int j = 0; j < 4; j++) {
					float bj = lins[vz + j] * w1 + lins[vy + j] * w0;
					float aj = (k & 1) == 0 ? lins[vz + j] * w0 - lins[vy + j] * w1
							: lins[vy + j] * w1 - lins[vz + j] * w0;
					b[j] = k == 0 ? bj : b[j] + bj;
					a[j] = k == 0 ? aj : a[j] + aj;
				}
			}

			pcm[dstr + (15 - i) * channels] = scale(a[1]);
			pcm[dstr + (17 + i) * channels] = scale(b[1]);
			pcm[dst + (15 - i) * channels] = scale(a[0]);
			pcm[dst + (17 + i) * channels] = scale(b[0]);
			pcm[dstr + (47 - i) * channels] = scale(a[3]);
			pcm[dstr + (49 + i) * channels] = scale(b[3]);
			pcm[dst + (47 - i) * channels] = scale(a[2]);
			pcm[dst + (49 + i) * channels] = scale(b[2]);
		}
	}

	/**
	 * Rounds a filterbank output to a 16-bit sample, half away from zero, with
	 * saturation.
	 *
	 * @param sample the output, scaled to the 16-bit range
	 * @return the sample
	 */
	private static short scale(float sample) {
		if (sample >= 32766.5f) return (short) 32767;
		if (sample <= -32767.5f) return (short) -32768;

		int s = (int) (sample + .5f);
		if (s < 0) s--;
		return (short) s;
	}
}
