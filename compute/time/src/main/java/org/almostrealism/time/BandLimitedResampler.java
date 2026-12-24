/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.time;

import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Input;

import java.math.BigInteger;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Converts a signal from one sample rate to another with the band-limited (windowed-sinc)
 * interpolator of {@link TemporalFeatures#bandLimitedResample}, so that reading a signal at fewer
 * samples than it was recorded with low-pass filters it rather than folding the content above the
 * new Nyquist frequency back into the band, as linear interpolation does.
 *
 * <p>Output sample {@code i} is the signal at input position {@code i * P / Q}, where {@code P / Q}
 * is the ratio of the input rate to the output rate in lowest terms. Its filter spans
 * {@link #ZERO_CROSSINGS} zero crossings either side, scaled by the step when it exceeds one, with a
 * Blackman window, and its pass band ends at {@link #ROLLOFF} of the lower of the input and output
 * Nyquist frequencies, so the window's transition band lies below the output Nyquist frequency.
 * Samples before the start and after the end of the signal are zero.</p>
 *
 * <p>The output is produced {@link #BLOCK_LENGTH} samples at a time by one kernel, compiled once per
 * number of taps and reused for every block of every signal, whatever its length. Its inputs are a
 * fixed-length window of the signal, the block's fractional start, the step and the cutoff. The host
 * only chooses where each window starts, {@code floor(b * BLOCK_LENGTH * P / Q)} in integer
 * arithmetic; the fractional starts {@code ((b * BLOCK_LENGTH * P) mod Q) / Q} of all blocks are
 * computed on the device in one evaluation, exactly with {@link #multiplyMod}, so the position stays
 * exact however long the signal is (in single precision while {@code Q} is at most {@code 2^16}),
 * and every operation on a sample happens in a kernel.</p>
 *
 * @author Michael Murray
 */
public class BandLimitedResampler implements TemporalFeatures {
	/** The number of output samples each kernel launch produces. */
	public static final int BLOCK_LENGTH = 512;

	/** The number of zero crossings of the interpolating sinc each side of an output sample. */
	public static final int ZERO_CROSSINGS = 32;

	/**
	 * The end of the pass band as a fraction of the lower Nyquist frequency. A Blackman-windowed
	 * sinc of {@link #ZERO_CROSSINGS} crossings each side has a transition band about
	 * {@code 5.5 / (4 * ZERO_CROSSINGS)} of the sample rate wide, so a pass band ending at 0.9 of
	 * the Nyquist frequency reaches full attenuation just below it.
	 */
	public static final double ROLLOFF = 0.9;

	/** The compiled kernels used so far, keyed by the number of taps. */
	private static final Map<Integer, Evaluable<? extends PackedCollection>> KERNELS = new ConcurrentHashMap<>();

	/** The input samples per output sample, {@code P} of the reduced ratio. */
	private final int inputStep;

	/** The output samples per {@link #inputStep} input samples, {@code Q} of the reduced ratio. */
	private final int outputStep;

	/** The number of input samples each output sample is formed from. */
	private final int taps;

	/** The number of input samples one block reads. */
	private final int windowLength;

	/** The compiled kernel of this resampler's ratio. */
	private final Evaluable<? extends PackedCollection> kernel;

	/** The step {@code P / Q}, the kernel's step input. */
	private final PackedCollection stepValue;

	/** The pass band's end as a fraction of the input Nyquist frequency, the kernel's cutoff input. */
	private final PackedCollection cutoff;

	/**
	 * Creates a resampler from one sample rate to another. A lower output rate reads fewer samples
	 * (and, played at the input rate, raises the pitch).
	 *
	 * @param fromRate the sample rate of the input; positive
	 * @param toRate   the sample rate of the output; positive
	 * @throws IllegalArgumentException if a rate is not positive
	 */
	public BandLimitedResampler(int fromRate, int toRate) {
		if (fromRate <= 0 || toRate <= 0) {
			throw new IllegalArgumentException("Sample rates must be positive, not " + fromRate + " and " + toRate);
		}

		int divisor = BigInteger.valueOf(fromRate).gcd(BigInteger.valueOf(toRate)).intValue();
		this.inputStep = fromRate / divisor;
		this.outputStep = toRate / divisor;

		double step = getStep();
		int reach = (int) Math.max(1, Math.ceil(step));
		this.taps = 2 * ZERO_CROSSINGS * reach;
		this.windowLength = BLOCK_LENGTH * reach + taps + 2;

		this.kernel = KERNELS.computeIfAbsent(taps, t -> Process.optimized(bandLimitedResample(
				Input.value(shape(windowLength), 0), Input.value(shape(1), 1),
				Input.value(shape(1), 2), Input.value(shape(1), 3), BLOCK_LENGTH, t)).get());
		this.stepValue = c(step).evaluate();
		this.cutoff = c(ROLLOFF * Math.min(1.0, 1.0 / step)).evaluate();
	}

	/** Returns the number of input samples per output sample. */
	public double getStep() { return (double) inputStep / outputStep; }

	/** Returns the number of input samples each output sample is formed from. */
	public int getTaps() { return taps; }

	/**
	 * Resamples a signal: output sample {@code i} is the band-limited signal at input position
	 * {@code i * P / Q}.
	 *
	 * @param signal    the input samples, a flat collection
	 * @param outLength the number of output samples; positive
	 * @return a new collection of {@code outLength} samples, owned by the caller
	 * @throws IllegalArgumentException if {@code outLength} is not positive or the signal is too
	 *                                  long to index
	 */
	public PackedCollection resample(PackedCollection signal, int outLength) {
		if (outLength <= 0) {
			throw new IllegalArgumentException("Resampled length must be positive, not " + outLength);
		}

		int half = taps / 2;
		int length = signal.getShape().getTotalSize();
		int blocks = (outLength + BLOCK_LENGTH - 1) / BLOCK_LENGTH;
		long lastWindow = windowStart(blocks - 1);
		long paddedLength = Math.max(lastWindow + windowLength, (long) length + half);
		if (paddedLength > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Resampling " + length + " samples by " + inputStep + "/" +
					outputStep + " exceeds the integer buffer range");
		}

		try (PackedCollection starts = blockStarts(blocks);
			 PackedCollection padded = new PackedCollection((int) paddedLength);
			 PackedCollection blocksOut = new PackedCollection(blocks * BLOCK_LENGTH)) {
			padded.clear();
			padded.setFrom(half, signal, 0, length);

			for (int b = 0; b < blocks; b++) {
				kernel.into(blocksOut.range(shape(BLOCK_LENGTH), b * BLOCK_LENGTH))
						.evaluate(padded.range(shape(windowLength), (int) windowStart(b)),
								starts.range(shape(1), b), stepValue, cutoff);
			}

			PackedCollection result = new PackedCollection(outLength);
			result.setFrom(blocksOut, 0, outLength);
			return result;
		}
	}

	/**
	 * Returns where in the zero-padded signal block {@code b}'s input window starts: the whole part
	 * of its first output sample's position, {@code floor(b * BLOCK_LENGTH * P / Q)}, which lies half
	 * the taps into the window because the padding is half the taps long.
	 *
	 * @param b the block index
	 * @return the window's first index in the padded signal
	 */
	private long windowStart(int b) {
		return (long) b * BLOCK_LENGTH * inputStep / outputStep;
	}

	/**
	 * Computes, on the device, the position of each block's first output sample within its input
	 * window: {@code ((b * BLOCK_LENGTH * P) mod Q) / Q} past the window's centre tap, half the taps
	 * in. The remainder is formed exactly with {@link #multiplyMod}, so it stays exact however many
	 * blocks there are (in single precision while {@code Q} is at most {@code 2^16}). The count is
	 * rounded up to a power of two, so the computation is compiled for a handful of sizes rather than
	 * for every signal length.
	 *
	 * @param blocks the number of blocks
	 * @return at least {@code blocks} starts, one per block, owned by the caller
	 */
	private PackedCollection blockStarts(int blocks) {
		int capacity = Integer.highestOneBit(Math.max(1, blocks - 1)) << 1;
		int q = outputStep;
		CollectionProducer block = integers(0, capacity).mod((double) q);
		CollectionProducer advance = c((double) Math.floorMod((long) BLOCK_LENGTH * inputStep, (long) q));
		return multiplyMod(block, advance, q).divide(c((double) q)).add(c(taps / 2.0)).evaluate();
	}
}
