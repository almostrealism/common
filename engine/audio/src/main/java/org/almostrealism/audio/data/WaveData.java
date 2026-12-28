/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.audio.data;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.Ops;
import org.almostrealism.audio.SamplingFeatures;
import org.almostrealism.audio.WavFile;
import org.almostrealism.audio.format.AudioFileType;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.audio.sources.BufferDetails;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.TimeCell;
import org.almostrealism.graph.temporal.WaveCell;
import org.almostrealism.graph.temporal.WaveCellData;
import org.almostrealism.io.Console;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.time.computations.MultiOrderFilter;

import io.almostrealism.uml.Signature;
import org.apache.commons.codec.digest.DigestUtils;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Primary container for audio sample data with FFT analysis capabilities.
 *
 * <p>WaveData wraps a {@link PackedCollection} containing audio samples along with
 * metadata like sample rate. It provides methods for loading/saving WAV files,
 * frequency domain analysis via FFT, and conversion to audio cells for processing.</p>
 *
 * <h2>Loading Audio</h2>
 * <pre>{@code
 * // Load from WAV file
 * WaveData data = WaveData.load(new File("audio.wav"));
 *
 * // Access properties
 * int sampleRate = data.getSampleRate();
 * double duration = data.getDuration();
 * PackedCollection samples = data.getCollection();
 * }</pre>
 *
 * <h2>Saving Audio</h2>
 * <pre>{@code
 * // Create from samples
 * PackedCollection samples = new PackedCollection(44100);
 * // ... fill samples ...
 * WaveData data = new WaveData(samples, 44100);
 * data.save(new File("output.wav"));
 * }</pre>
 *
 * <h2>FFT Analysis</h2>
 * <p>WaveData provides frequency domain analysis using {@value #FFT_BINS}-bin FFT:</p>
 * <pre>{@code
 * // Get frequency spectrum at sample position 1000
 * PackedCollection spectrum = data.getFrequencyDomain(1000);
 * }</pre>
 *
 * <h2>Creating Audio Cells</h2>
 * <pre>{@code
 * // Convert to WaveCell for processing
 * WaveCell cell = data.toCell(0, duration, null, c(1.0))
 *     .apply(new DefaultWaveCellData());
 * }</pre>
 *
 * <h2>Constants</h2>
 * <ul>
 *   <li>{@link #FFT_BINS} - Number of FFT bins (1024 for CPU, 256 for GPU)</li>
 *   <li>{@link #enableGpu} - Whether to use GPU acceleration for FFT</li>
 * </ul>
 *
 * @see WaveDataProvider
 * @see org.almostrealism.audio.WavFile
 * @see org.almostrealism.graph.temporal.WaveCell
 */
public class WaveData implements Destroyable, Signature, SamplingFeatures, CollectionFeatures, TemporalFeatures {
	/** When true, uses GPU-accelerated FFT (256 bins); when false, uses CPU FFT (1024 bins). */
	public static final boolean enableGpu = false;

	/** Number of FFT frequency bins; 256 when GPU is enabled, 1024 otherwise. */
	public static final int FFT_BINS = enableGpu ? 256 : 1024;

	/** Pooling reduction factor applied to each FFT dimension during 2D pooling. */
	public static final int FFT_POOL = 4;

	/** Number of frequency bins per pool tile after 2D max pooling. */
	public static final int FFT_POOL_BINS = FFT_BINS / FFT_POOL / 2;

	/** Number of frequency bins in a single pooling batch input dimension. */
	public static final int POOL_BATCH_IN = FFT_BINS / 2;

	/** Number of frequency bins in a single pooling batch output dimension. */
	public static final int POOL_BATCH_OUT = POOL_BATCH_IN / FFT_POOL;

	/** When true, emits warnings for unusual conditions such as null wave data. */
	public static boolean enableWarnings = false;

	/** Number of samples read from the host at a time by {@link #signature()}. */
	private static final int DIGEST_BLOCK = 1 << 16;

	/** Compiled magnitude computation applied to FFT output to obtain real-valued spectrum. */
	private static final Evaluable<PackedCollection> magnitude;

	/** Compiled FFT kernel operating on interleaved real/imaginary input. */
	private static final Evaluable<PackedCollection> fft;

	/** Compiled 2D max-pooling kernel for compressing FFT output. */
	private static final Evaluable<PackedCollection> pool2d;

	/** Compiled scaled-add operation used for accumulating aggregated FFT results. */
	private static final Evaluable<PackedCollection> scaledAdd;

	/**
	 * Compiled mixdowns of {@link #monoPadded(int, int)}, one per channel count and padded length,
	 * keyed by {@code channels:length}.
	 */
	private static final Map<String, Evaluable<PackedCollection>> MIXDOWNS = new ConcurrentHashMap<>();

	static {
		fft = Ops.op(o ->
				o.fft(FFT_BINS, o.v(o.shape(FFT_BINS, 2), 0),
						enableGpu ? ComputeRequirement.GPU : ComputeRequirement.CPU)).get();
		magnitude = Ops.op(o ->
				o.complexFromParts(
						o.v(o.shape(FFT_BINS / 2), 0),
						o.v(o.shape(FFT_BINS / 2), 1)).magnitude()).get();
		pool2d = Ops.op(o ->
				o.c(o.v(o.shape(POOL_BATCH_IN, POOL_BATCH_IN, 1), 0))
						.enumerate(2, 1)
						.enumerate(2, FFT_POOL)
						.enumerate(2, FFT_POOL)
						.traverse(3)
						.max()
						.reshape(POOL_BATCH_OUT, POOL_BATCH_OUT, 1)).get();
		scaledAdd = Ops.op(o -> o.add(o.v(o.shape(-1), 0),
					o.multiply(o.v(o.shape(-1), 1), o.v(o.shape(1), 2))))
				.get();
		// mfcc = new FeatureComputer(getDefaultFeatureSettings());
	}

	/**
	 * Cutoff of the low-pass {@link #mono(int)} applies before lowering the sample rate, as a
	 * fraction of the new Nyquist frequency: below one, so the filter's transition band ends near
	 * the frequencies the new rate can represent.
	 */
	public static final double ANTI_ALIASING_CUTOFF = 0.9;

	/** Order of the windowed-sinc low-pass {@link #mono(int)} applies before lowering the sample rate. */
	public static final int ANTI_ALIASING_ORDER = 128;

	/**
	 * The integers below this bound are all exactly representable in single precision
	 * (2<sup>24</sup>); {@link #resample(int, int)} keeps every intermediate of its position
	 * tables below it so they are exact on any backend.
	 */
	private static final int EXACT_INTEGER_LIMIT = 1 << 24;

	/**
	 * The largest rate period {@link #resample(int, int)} supports: the target rate divided by
	 * the greatest common divisor of the two rates. Up to this bound the position tables split
	 * each residue into at most five digits of a base of at least 16, so the digit products and
	 * the sum of their remainders all stay below {@link #EXACT_INTEGER_LIMIT}.
	 */
	public static final int MAX_RESAMPLE_PERIOD = 1 << 20;

	/** The underlying audio sample data stored as a PackedCollection. */
	private PackedCollection collection;

	/** The sample rate of this audio data in Hz. */
	private int sampleRate;

	/**
	 * Creates a WaveData with an empty buffer of the specified channel count, frame count, and sample rate.
	 *
	 * @param channels   number of audio channels
	 * @param frames     number of sample frames
	 * @param sampleRate sample rate in Hz
	 */
	public WaveData(int channels, int frames, int sampleRate) {
		this(new PackedCollection(channels, frames), sampleRate);
	}

	/**
	 * Creates a WaveData wrapping an existing PackedCollection at the given sample rate.
	 *
	 * @param wave       the sample data; may be mono (shape [N]) or multi-channel (shape [C, N])
	 * @param sampleRate sample rate in Hz
	 */
	public WaveData(PackedCollection wave, int sampleRate) {
		if (wave == null) {
			warn("Wave data is null");
		}

		this.collection = wave;
		this.sampleRate = sampleRate;
	}

	/** Returns the raw PackedCollection containing all audio sample data. */
	public PackedCollection getData() { return collection; }

	/**
	 * Returns the sample data for a single channel as a flat, traverseEach-shaped collection.
	 *
	 * @param channel channel index (0-based)
	 * @return slice of the underlying collection for the specified channel
	 * @throws IndexOutOfBoundsException if channel is negative
	 * @throws IllegalArgumentException  if channel exceeds the channel count
	 */
	public PackedCollection getChannelData(int channel) {
		if (channel < 0) {
			throw new IndexOutOfBoundsException();
		} else if (getChannelCount() == 1) {
			return getData().range(shape(getFrameCount()).traverseEach(), 0);
		} else if (channel < getChannelCount()) {
			return getData().range(shape(getFrameCount()).traverseEach(), channel * getFrameCount());
		} else {
			throw new IllegalArgumentException();
		}
	}

	/**
	 * Returns a producer of this audio mixed down to one channel: the mean of its channels at
	 * each frame. Single-channel audio is returned as its own channel data, without a mixdown.
	 *
	 * @return a producer of the mono signal, shaped {@code [frames]}, one value per frame
	 */
	public CollectionProducer mono() {
		int channels = getChannelCount();
		int frames = getFrameCount();
		if (channels <= 1) {
			return cp(getChannelData(0));
		}

		return cp(getData()).reshape(shape(channels, frames)).transpose().mean(1).reshape(shape(frames));
	}

	/**
	 * Returns the first {@code frames} frames of this audio {@link #mono() mixed down to one channel},
	 * in a new collection of {@code length} values whose entries after those frames are zero. Only
	 * {@code length} and the channel count shape the computation, never the length of this audio, so
	 * a caller that always asks for the same {@code length} &mdash; a fixed-size analysis buffer
	 * &mdash; mixes audio of every length with one compiled kernel per channel count. Single-channel
	 * audio is copied without a mixdown.
	 *
	 * @param frames the number of frames to mix down, at most the frame count of this audio and at
	 *               most {@code length}
	 * @param length the length of the returned collection
	 * @return a new collection of shape {@code [length]} that the caller owns
	 * @throws IllegalArgumentException if {@code frames} is negative or exceeds either bound
	 */
	public PackedCollection monoPadded(int frames, int length) {
		if (frames < 0 || frames > getFrameCount() || frames > length) {
			throw new IllegalArgumentException("Cannot mix down " + frames + " frames of "
					+ getFrameCount() + " into " + length + " values");
		}

		int channels = getChannelCount();
		if (channels <= 1) {
			PackedCollection mono = new PackedCollection(shape(length));
			mono.setFrom(0, getChannelData(0), 0, frames);
			return mono;
		}

		try (PackedCollection staged = new PackedCollection(shape(channels, length))) {
			for (int channel = 0; channel < channels; channel++) {
				staged.setFrom(channel * length, getChannelData(channel), 0, frames);
			}

			Evaluable<PackedCollection> mixdown = MIXDOWNS.computeIfAbsent(channels + ":" + length,
					key -> c(v(shape(channels, length), 0)).transpose().mean(1).reshape(shape(length)).get());
			return mixdown.evaluate(staged);
		}
	}

	/** Returns the sample rate of this audio data in Hz. */
	public int getSampleRate() { return sampleRate; }

	/**
	 * Sets the sample rate without resampling the underlying data.
	 *
	 * @param sampleRate new sample rate in Hz
	 */
	public void setSampleRate(int sampleRate) {
		this.sampleRate = sampleRate;
	}

	/**
	 * Returns the duration of this audio data in seconds.
	 *
	 * @return duration = frameCount / sampleRate
	 */
	public double getDuration() {
		return getFrameCount() / (double) sampleRate;
	}

	/**
	 * Returns the number of audio channels (1 for mono, 2 for stereo, etc.).
	 *
	 * @return channel count derived from the shape of the underlying collection
	 */
	public int getChannelCount() {
		if (getData().getShape().getDimensions() == 1) {
			return 1;
		}

		return getData().getShape().length(0);
	}

	/**
	 * Returns the number of sample frames per channel.
	 *
	 * @return total frame count
	 */
	public int getFrameCount() {
		if (getData().getShape().getDimensions() == 1) {
			return getData().getMemLength();
		}

		return getData().getShape().length(1);
	}

	/**
	 * Returns the {@link Signature} of this audio as it sounds: a SHA-256 digest of
	 * its channel count, frame count, sample rate and every sample value. Two
	 * {@link WaveData} that hold the same audio have the same signature however
	 * they were loaded, so two files that decode to the same audio match even when
	 * their bytes differ (other metadata chunks, a different container), which the
	 * content identifier of a file, a hash of its bytes, cannot tell. The samples
	 * are read from the host in blocks, so the signature never holds a second copy
	 * of the whole recording.
	 *
	 * @return the SHA-256 digest of the decoded audio, as lower-case hexadecimal
	 */
	@Override
	public String signature() {
		MessageDigest digest = DigestUtils.getSha256Digest();
		int total = getData().getMemLength();
		digest.update(ByteBuffer.allocate(3 * Integer.BYTES)
				.putInt(getChannelCount()).putInt(getFrameCount()).putInt(getSampleRate()).array());

		ByteBuffer block = ByteBuffer.allocate(DIGEST_BLOCK * Double.BYTES);
		for (int offset = 0; offset < total; offset += DIGEST_BLOCK) {
			block.clear();
			for (double sample : getData().toArray(offset, Math.min(DIGEST_BLOCK, total - offset))) {
				block.putDouble(sample);
			}

			digest.update(block.array(), 0, block.position());
		}

		return Signature.hex(digest.digest());
	}

	/**
	 * Returns the peak absolute sample across all channels, in dBFS (decibels
	 * relative to a full-scale sample of 1.0). The maximum is computed by a
	 * single reduction over the whole collection, so only the resulting scalar
	 * is transferred to the host.
	 *
	 * @return the peak level in dBFS, or negative infinity for digital silence
	 *         or audio with no frames
	 */
	public double peakDbfs() {
		int length = getData().getMemLength();
		if (length == 0) return Double.NEGATIVE_INFINITY;

		try (PackedCollection result = cp(getData().reshape(length)).abs().max().evaluate()) {
			double peak = result.toDouble(0);
			return peak > 0 ? 20 * Math.log10(peak) : Double.NEGATIVE_INFINITY;
		}
	}

	/**
	 * Returns a BufferDetails describing this audio data's sample rate and duration.
	 *
	 * @return a BufferDetails with sample rate and duration
	 */
	public BufferDetails getBufferDetails() {
		return new BufferDetails(getSampleRate(), getDuration());
	}

	/**
	 * Returns a new WaveData containing samples from the specified time range.
	 *
	 * @param channel channel index
	 * @param start   start time in seconds
	 * @param length  duration in seconds
	 * @return new WaveData for the specified range
	 */
	public WaveData range(int channel, double start, double length) {
		return range(channel, (int) (start * sampleRate), (int) (length * sampleRate));
	}

	/**
	 * Returns a new WaveData containing samples from the specified frame range.
	 *
	 * @param channel channel index
	 * @param start   start frame index
	 * @param length  number of frames
	 * @return new WaveData for the specified range
	 */
	public WaveData range(int channel, int start, int length) {
		return new WaveData(getChannelData(channel).range(new TraversalPolicy(length), start), sampleRate);
	}

	/**
	 * Returns a copy of the first {@code frames} frames of every channel, in the same layout as
	 * this audio. Unlike {@link #range(int, int, int)}, which is a view of one channel, the result
	 * holds its own memory and keeps all of the channels, so the caller owns and releases it.
	 * It is the truncating case of {@link #withFrameCount(int)}.
	 *
	 * @param frames the number of frames to keep
	 * @return a new {@link WaveData} of {@code frames} frames at this audio's sample rate
	 * @throws IllegalArgumentException if {@code frames} is not positive or exceeds the
	 *                                  {@link #getFrameCount() frame count}
	 */
	public WaveData leading(int frames) {
		if (frames <= 0 || frames > getFrameCount()) {
			throw new IllegalArgumentException("Cannot keep " + frames + " of " + getFrameCount() + " frames");
		}

		return withFrameCount(frames);
	}

	/**
	 * Returns a copy of this audio with exactly {@code frames} frames per channel: each channel
	 * is truncated or zero-padded by {@link #conform(int, int)}, and the result keeps this
	 * audio's sample rate, channel count and rank (mono stays {@code [frames]}). This is the one
	 * length-fitting path that {@link #leading(int)} and {@link #padTo(int)} share; the result
	 * holds its own memory, which the caller owns and releases.
	 *
	 * @param frames the number of frames the result has
	 * @return a new {@link WaveData} of {@code frames} frames
	 * @throws IllegalArgumentException if {@code frames} is not positive
	 */
	public WaveData withFrameCount(int frames) {
		if (frames <= 0) {
			throw new IllegalArgumentException("Cannot fit audio to " + frames + " frames");
		}

		PackedCollection fitted = conform(getChannelCount(), frames);
		if (getData().getShape().getDimensions() == 1) fitted = fitted.reshape(frames);
		return new WaveData(fitted, sampleRate);
	}

	/**
	 * Returns the number of frames {@link #resample(int, int)} produces for a source of
	 * {@code frames} frames converted from {@code fromRate} to {@code toRate}: the frame
	 * count scaled by the rate ratio and rounded half up, never below one. The count is
	 * computed in integer arithmetic, so it is exact for every pair of rates rather than
	 * subject to the rounding of a double-precision product. This lets a caller
	 * size or reject a resampled clip (for example against a model's minimum analysis
	 * window) without performing the resample itself.
	 *
	 * @param frames   the source frame count
	 * @param fromRate the source sample rate in Hz
	 * @param toRate   the target sample rate in Hz
	 * @return the resampled frame count, at least one
	 * @throws IllegalArgumentException if either sample rate is not positive, or if the
	 *                                  resampled count exceeds {@link Integer#MAX_VALUE}
	 */
	public static int resampledFrameCount(int frames, int fromRate, int toRate) {
		if (fromRate <= 0 || toRate <= 0) {
			throw new IllegalArgumentException("Sample rates must be positive");
		}
		if (fromRate == toRate) return Math.max(1, frames);

		long count = Math.floorDiv(2L * frames * toRate + fromRate, 2L * fromRate);
		if (count > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Resampling " + frames + " frames from " + fromRate
					+ " to " + toRate + " Hz produces " + count + " frames, above " + Integer.MAX_VALUE);
		}

		return Math.max(1, (int) count);
	}

	/**
	 * Returns one channel of this audio at the given sample rate, keeping its duration:
	 * the channel itself when it is already at that rate, otherwise a copy resampled by
	 * linear interpolation with {@code round(frames * sampleRate / getSampleRate())}
	 * frames (at least one), whose frame {@code i} is read at source position
	 * {@code i * getSampleRate() / sampleRate}.
	 *
	 * <p>No anti-aliasing filter is applied when downsampling, so content above the
	 * target rate's Nyquist frequency folds back. Callers whose consumer ignores the
	 * folded band (for example a mel front end with a low upper cutoff) can accept
	 * that; others should filter first.</p>
	 *
	 * <p>The interpolation is expressed as a producer computation so it runs through
	 * the framework's compiled, device-resident path rather than copying the samples to
	 * a host {@code double[]} and looping in Java. Output frame {@code i} reads source
	 * position {@code i * getSampleRate() / sampleRate}; the floor of that position is the left neighbour and
	 * {@code position-floor} its fraction, each neighbour clamped to the last source frame
	 * so the final frames do not read past the end. The position is never formed as a
	 * single-precision product: with the rates reduced to {@code advance/period} by their
	 * greatest common divisor, frame {@code n*period + r} sits {@code r*advance/period}
	 * frames after source frame {@code n*advance}, so the floor is a sum of integers and the
	 * fraction a ratio of integers within one period. Both are therefore exact up to the one
	 * rounding of that ratio, and every
	 * output frame is the same however the computation is split into kernels. The period
	 * origin {@code n*advance} and the floor added to it are source frame indices, so on a
	 * single-precision backend they are exact only while the source is shorter than
	 * 2<sup>24</sup> frames; beyond that the neighbours read can be off by the spacing of
	 * single-precision values at that magnitude. The per-period floor and fraction tables are part of the
	 * same computation, derived from {@code integers(0, period)} with
	 * {@code advance = whole*period + step}: residue {@code r} lies
	 * {@code r*whole + (r*step - m)/period} frames after its period's origin with fraction
	 * {@code m/period}, where {@code m = r*step mod period}. {@code r*step} itself can exceed
	 * 2<sup>24</sup> for coprime rates (44101 to 16000), so it is never formed: {@code r} is
	 * split into digits of a base {@code B} with {@code B*period} at most 2<sup>24</sup>, and
	 * digit {@code d} of weight {@code B^k} contributes {@code d*(B^k*step mod period)}, whose
	 * remainder and quotient by {@code period} are exact, plus {@code d*floor(B^k*step/period)}
	 * frames; the digit remainders are summed and reduced once more. Every intermediate is
	 * therefore an integer below 2<sup>24</sup>, exact in single precision for any rate pair
	 * whose period is at most {@link #MAX_RESAMPLE_PERIOD}, and each fraction is the single
	 * rounded product of {@code m} and {@code 1/period}. {@code frames} is always at least one: a
	 * {@link WaveData} wraps a {@link PackedCollection}, which rejects a zero-size buffer,
	 * so an empty channel can neither reach this code nor be returned from it.</p>
	 *
	 * @param channel    channel index
	 * @param sampleRate the desired sample rate in Hz
	 * @return mono audio for the channel at {@code sampleRate}
	 * @throws IllegalArgumentException if either sample rate is not positive, if the target
	 *                                  rate divided by the greatest common divisor of the two
	 *                                  rates exceeds {@link #MAX_RESAMPLE_PERIOD}, or if the
	 *                                  resampled frame count, or that count rounded up to whole
	 *                                  periods, exceeds {@link Integer#MAX_VALUE}
	 */
	public WaveData resample(int channel, int sampleRate) {
		if (this.sampleRate <= 0 || sampleRate <= 0) {
			throw new IllegalArgumentException("Sample rates must be positive");
		}

		PackedCollection source = getChannelData(channel);
		if (this.sampleRate == sampleRate) return new WaveData(source, sampleRate);

		int frames = getFrameCount();
		int length = resampledFrameCount(frames, this.sampleRate, sampleRate);
		return new WaveData(resampled(cp(source).reshape(shape(1, frames)), sampleRate, length)
				.reshape(shape(length)).evaluate(), sampleRate);
	}

	/**
	 * Returns the computation that resamples each row of a signal at this audio's rate to the
	 * given rate, as {@link #resample(int, int)} describes, keeping the first {@code length}
	 * output frames. Only those frames are computed, so the cost is bounded by {@code length}
	 * rather than by the length of the signal.
	 *
	 * @param signal     the signal, shaped {@code [channels, frames]}
	 * @param sampleRate the desired sample rate in Hz, other than this audio's
	 * @param length     the number of output frames, at most the resampled frame count
	 * @return the resampled signal, shaped {@code [channels, length]}
	 */
	private CollectionProducer resampled(CollectionProducer signal, int sampleRate, int length) {
		int channels = shape(signal).length(0);
		int frames = shape(signal).length(1);
		int divisor = BigInteger.valueOf(this.sampleRate).gcd(BigInteger.valueOf(sampleRate)).intValue();
		int advance = this.sampleRate / divisor;
		int period = sampleRate / divisor;
		if (period > MAX_RESAMPLE_PERIOD) {
			throw new IllegalArgumentException("Resampling " + this.sampleRate + " to " + sampleRate
					+ " Hz needs a period of " + period + " frames, above " + MAX_RESAMPLE_PERIOD);
		}

		long paddedLength = ((long) length + period - 1) / period * period;
		if (paddedLength > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Resampling to " + length + " frames needs a position table of "
					+ paddedLength + " entries, above " + Integer.MAX_VALUE);
		}

		int periods = (int) (paddedLength / period);

		int whole = advance / period;
		int step = advance % period;

		int base = EXACT_INTEGER_LIMIT / period;
		CollectionProducer residues = integers(0, period);
		CollectionProducer quotients = residues.multiply(c(whole));
		CollectionProducer remainderSum = null;
		CollectionProducer remaining = residues;
		long scale = 1;
		boolean lastDigit;
		do {
			long shifted = scale * step;
			lastDigit = scale * base >= period;
			CollectionProducer digit = lastDigit ? remaining : mod(remaining, c(base));
			CollectionProducer part = digit.multiply(c(shifted % period));
			CollectionProducer partRemainder = mod(part, c(period));
			quotients = quotients.add(digit.multiply(c(shifted / period)))
					.add(exactQuotient(part.subtract(partRemainder), period));
			remainderSum = remainderSum == null ? partRemainder : remainderSum.add(partRemainder);
			if (!lastDigit) remaining = exactQuotient(remaining.subtract(digit), base);
			scale *= base;
		} while (!lastDigit);

		CollectionProducer remainders = mod(remainderSum, c(period));
		CollectionProducer offsetTable = quotients.add(exactQuotient(remainderSum.subtract(remainders), period));
		CollectionProducer fractionTable = remainders.multiply(c(1.0 / period));

		CollectionProducer origins = repeat(period, traverse(1,
				integers(0, periods).multiply(c(advance)).reshape(periods, 1)));
		CollectionProducer offsets = repeat(periods, traverse(0, offsetTable));
		CollectionProducer fractions = repeat(periods, traverse(0, fractionTable));

		CollectionProducer floors = subset(shape(length),
				add(origins.reshape(periods * period), offsets.reshape(periods * period)), 0);
		CollectionProducer fraction = subset(shape(length), fractions.reshape(periods * period), 0);
		Producer<PackedCollection> last = c((double) (frames - 1));
		CollectionProducer left = min(floors, last);
		CollectionProducer right = min(add(floors, c(1.0)), last);

		// Each row reads its own frames of the flattened signal
		CollectionProducer rows = repeat(length, traverse(1,
				integers(0, channels).multiply(c(frames)).reshape(channels, 1)));
		CollectionProducer samples = signal.reshape(shape(channels * frames));
		CollectionProducer leftValues = c(shape(channels, length), samples, rows.add(repeat(channels, traverse(0, left))));
		CollectionProducer rightValues = c(shape(channels, length), samples, rows.add(repeat(channels, traverse(0, right))));
		return leftValues.add(repeat(channels, traverse(0, fraction)).multiply(rightValues.subtract(leftValues)));
	}

	/**
	 * Divides values known to be exact multiples of {@code divisor}, rounding the quotient to
	 * the nearest integer so an inexactly rounded division cannot fall just below it and floor
	 * to the integer beneath.
	 *
	 * @param multiples values that are each an integer multiple of {@code divisor}
	 * @param divisor   the positive divisor
	 * @return the integer quotients
	 */
	private CollectionProducer exactQuotient(CollectionProducer multiples, int divisor) {
		return floor(multiples.divide(c(divisor)).add(c(0.5)));
	}

	/**
	 * Returns this audio mixed down to one channel at the given sample rate, as a model whose
	 * front end expects mono audio at a fixed rate is fed. When the rate is lower than this
	 * audio's, the mixdown is first low-passed at {@link #ANTI_ALIASING_CUTOFF} of the new Nyquist
	 * frequency with a windowed-sinc filter of order {@link #ANTI_ALIASING_ORDER}, so the content
	 * the new rate cannot represent is attenuated rather than folded into the band below it, as
	 * {@link #resample(int, int)} alone would leave it.
	 *
	 * <p>Mono audio already at the given rate is returned itself; any other result is a new
	 * {@link WaveData} the caller owns, so a caller releases the result only when it is not this
	 * audio.</p>
	 *
	 * @param sampleRate the desired sample rate in Hz
	 * @return mono audio at {@code sampleRate}
	 * @throws IllegalArgumentException if either sample rate is not positive
	 */
	public WaveData mono(int sampleRate) {
		return mono(sampleRate, Integer.MAX_VALUE);
	}

	/**
	 * Returns at most the first {@code maxFrames} frames of {@link #mono(int) this audio mixed
	 * down to one channel at the given sample rate}, without converting the rest of it: only the
	 * source frames those output frames are computed from, plus {@link #ANTI_ALIASING_ORDER}
	 * frames for the filter and the interpolation, are mixed down and resampled. The frames kept
	 * are therefore the same as the beginning of {@link #mono(int)}, while the cost of a long
	 * recording is bounded by {@code maxFrames} rather than by its length.
	 *
	 * <p>Mono audio already at the given rate and no longer than {@code maxFrames} is returned
	 * itself; any other result is a new {@link WaveData} the caller owns.</p>
	 *
	 * @param sampleRate the desired sample rate in Hz
	 * @param maxFrames  the most frames to return
	 * @return mono audio at {@code sampleRate} of at most {@code maxFrames} frames
	 * @throws IllegalArgumentException if either sample rate or {@code maxFrames} is not positive
	 */
	public WaveData mono(int sampleRate, int maxFrames) {
		int frames = frameCountAt(sampleRate, maxFrames);
		if (getChannelCount() == 1 && frames == getFrameCount() && sampleRate == getSampleRate()) return this;

		return new WaveData(converted(mono().reshape(shape(1, getFrameCount())), sampleRate, maxFrames)
				.reshape(shape(frames)).evaluate(), sampleRate);
	}

	/**
	 * Returns the computation of at most the first {@code maxFrames} frames of this audio at the
	 * given sample rate, keeping its channels. Each channel is converted as {@link #mono(int, int)}
	 * converts mono audio, so content a lower rate cannot represent is attenuated rather than
	 * folded into the band below it, and only the source frames the kept frames are computed from
	 * are read.
	 *
	 * <p>The result is a computation rather than a collection, so a caller that goes on to encode,
	 * conform or analyse the audio keeps the conversion in the same computation, and only the
	 * caller decides where the result is needed as a collection.</p>
	 *
	 * @param sampleRate the desired sample rate in Hz
	 * @param maxFrames  the most frames to keep
	 * @return the converted samples, shaped as this audio's ({@code [channels, frames]}, or
	 *         {@code [frames]} for one-dimensional audio) with {@link #frameCountAt(int, int)} frames
	 * @throws IllegalArgumentException if either sample rate or {@code maxFrames} is not positive
	 */
	public CollectionProducer atRate(int sampleRate, int maxFrames) {
		int frames = frameCountAt(sampleRate, maxFrames);
		CollectionProducer converted = converted(cp(getData()).reshape(shape(getChannelCount(), getFrameCount())),
				sampleRate, maxFrames);
		return getData().getShape().getDimensions() == 1 ? converted.reshape(shape(frames)) : converted;
	}

	/**
	 * Returns the number of frames {@link #atRate(int, int)} and {@link #mono(int, int)} keep.
	 *
	 * @param sampleRate the desired sample rate in Hz
	 * @param maxFrames  the most frames to keep
	 * @return the frame count of this audio at {@code sampleRate}, at most {@code maxFrames}
	 * @throws IllegalArgumentException if either sample rate or {@code maxFrames} is not positive
	 */
	public int frameCountAt(int sampleRate, int maxFrames) {
		if (sampleRate <= 0 || getSampleRate() <= 0) {
			throw new IllegalArgumentException("Sample rates must be positive");
		} else if (maxFrames <= 0) {
			throw new IllegalArgumentException("Cannot keep " + maxFrames + " frames");
		}

		return Math.min(maxFrames, resampledFrameCount(getFrameCount(), getSampleRate(), sampleRate));
	}

	/**
	 * Returns the computation that converts each row of a signal at this audio's rate to the
	 * given rate, keeping at most {@code maxFrames} frames. When the rate is lower than this
	 * audio's, each row is first low-passed at {@link #ANTI_ALIASING_CUTOFF} of the new Nyquist
	 * frequency with a windowed-sinc filter of order {@link #ANTI_ALIASING_ORDER}, so the content
	 * the new rate cannot represent is attenuated rather than folded into the band below it, as
	 * {@link #resample(int, int)} alone would leave it. Only the source frames the kept frames are
	 * computed from, plus that order, are filtered and resampled.
	 *
	 * @param signal     the signal, shaped {@code [channels, frames]}
	 * @param sampleRate the desired sample rate in Hz
	 * @param maxFrames  the most frames to keep
	 * @return the converted signal, shaped {@code [channels, n]} with {@code n} at most {@code maxFrames}
	 */
	private CollectionProducer converted(CollectionProducer signal, int sampleRate, int maxFrames) {
		int channels = shape(signal).length(0);
		int frames = shape(signal).length(1);

		if (sampleRate == getSampleRate()) {
			return frames <= maxFrames ? signal : subset(shape(channels, maxFrames), signal, 0, 0);
		}

		long needed = (long) Math.ceil(maxFrames * (double) getSampleRate() / sampleRate) + ANTI_ALIASING_ORDER;
		if (needed < frames) {
			frames = (int) needed;
			signal = subset(shape(channels, frames), signal, 0, 0);
		}

		if (sampleRate < getSampleRate()) {
			CollectionProducer coefficients = lowPassCoefficients(c(ANTI_ALIASING_CUTOFF * sampleRate / 2.0),
					getSampleRate(), ANTI_ALIASING_ORDER);
			// One row of coefficients per channel keeps each channel's window inside its own row
			signal = c(MultiOrderFilter.create(signal,
					channels == 1 ? coefficients : repeat(channels, coefficients)));
		}

		return resampled(signal, sampleRate,
				Math.min(maxFrames, resampledFrameCount(frames, getSampleRate(), sampleRate)));
	}

	/**
	 * Conforms these samples to a fixed {@code [channels, frames]} tensor: a source
	 * with fewer channels than {@code channels} has its last channel duplicated (so a
	 * mono source fills every channel), a source with more is truncated to
	 * {@code channels}, and each channel is truncated or zero-padded to {@code frames}.
	 *
	 * <p>This reshapes the audio to a target channel count and clip length without
	 * resampling; {@link #conform(int, int, int)} also converts the sample rate.</p>
	 *
	 * @param channels the target channel count
	 * @param frames   the target frame count
	 * @return the conformed samples, shape {@code [channels, frames]}
	 */
	public PackedCollection conform(int channels, int frames) {
		return conform(getSampleRate(), channels, frames).evaluate();
	}

	/**
	 * Returns the computation of these samples {@link #atRate(int, int) at the given sample
	 * rate}, conformed to a fixed {@code [channels, frames]} tensor as {@link #conform(int, int)}
	 * conforms them. The conversion reads only the source frames the conformed frames are
	 * computed from, and stays in the same computation as the conforming, so a fixed-size model
	 * input is produced in one evaluation.
	 *
	 * @param sampleRate the sample rate in Hz the conformed samples are at
	 * @param channels   the target channel count
	 * @param frames     the target frame count
	 * @return the conformed samples, shape {@code [channels, frames]}
	 */
	public CollectionProducer conform(int sampleRate, int channels, int frames) {
		int sourceChannels = getChannelCount();
		int copy = frameCountAt(sampleRate, frames);
		CollectionProducer audio = converted(cp(getData()).reshape(shape(sourceChannels, getFrameCount())),
				sampleRate, frames);

		// Each target channel is a row of the converted audio; the rows are joined and the
		// joined channels are zero-padded to the clip length once.
		Producer<PackedCollection>[] rows = new Producer[channels];
		for (int c = 0; c < channels; c++) {
			rows[c] = subset(shape(1, copy), audio, Math.min(c, sourceChannels - 1), 0);
		}

		CollectionProducer joined = concat(shape(channels, copy), rows);
		return copy == frames ? joined : pad(shape(channels, frames), joined, 0, 0);
	}

	/**
	 * Returns these samples extended with trailing silence to at least {@code frames}
	 * frames, keeping the sample rate and channel layout. When the audio is already at
	 * least that long it is returned unchanged; otherwise each channel's existing samples
	 * are kept and the remainder is zero-filled, so a clip shorter than a feature
	 * provider's {@link WaveDataFeatureProvider#getMinimumAnalysisFrames() minimum analysis
	 * window} can be analysed with what it has rather than starving the provider.
	 *
	 * <p>The padded data preserves this audio's rank: mono stays shape {@code [frames]} and
	 * multi-channel stays {@code [channels, frames]}. Padding is the extending case of
	 * {@link #withFrameCount(int)}, so truncation and padding share one implementation.</p>
	 *
	 * @param frames the minimum frame count the result must have
	 * @return this audio when already at least {@code frames} long, otherwise a padded copy
	 */
	public WaveData padTo(int frames) {
		if (frames <= getFrameCount()) return this;
		return withFrameCount(frames);
	}

	/**
	 * Applies an analysis to these samples, {@link #padTo(int) padded} with trailing silence
	 * to at least {@code frames} frames, and releases the padded copy once the analysis
	 * returns. Audio already that long is passed as it is (the same instance, same frame
	 * count) and is never released here, since it belongs to the caller.
	 *
	 * <p>The analysis must not return anything that shares memory with the audio it is given,
	 * because a padded copy is destroyed as soon as it returns.</p>
	 *
	 * @param frames   the minimum frame count the analysis needs
	 * @param analysis the analysis to apply
	 * @param <T>      the analysis result type
	 * @return the analysis result
	 */
	public <T> T withMinimumFrames(int frames, Function<WaveData, T> analysis) {
		WaveData audio = padTo(frames);
		try {
			return analysis.apply(audio);
		} finally {
			if (audio != this) audio.destroy();
		}
	}

	/**
	 * Applies a factor to each frame of the specified channel and returns a new WaveData.
	 *
	 * @param channel   channel index to process
	 * @param processor factor that maps each frame to a transformed value
	 * @return new WaveData containing the processed samples
	 */
	public WaveData sample(int channel, Factor<PackedCollection> processor) {
		return sample(channel, () -> processor);
	}

	/**
	 * Applies a factor (from a supplier) to each frame of the specified channel and returns a new WaveData.
	 *
	 * @param channel   channel index to process
	 * @param processor supplier of the factor used to transform each frame
	 * @return new WaveData containing the processed samples
	 */
	public WaveData sample(int channel, Supplier<Factor<PackedCollection>> processor) {
		PackedCollection result = new PackedCollection(getChannelData(channel).getShape());
		sampling(getSampleRate(), getDuration(),
					() -> processor.get().getResultant(c(p(getChannelData(channel)), frame())))
				.get().into(result).evaluate();
		return new WaveData(result, getSampleRate());
	}

	/**
	 * Return the fourier transform of this {@link WaveData}.
	 *
	 * @param channel  Audio channel to apply the transform to.
	 * @return  The fourier transform of this {@link WaveData} over time in the
	 *          {@link TraversalPolicy shape} (time slices, bins, 1).
	 */
	public PackedCollection fft(int channel) {
		return fft(channel, false);
	}

	/**
	 * Return the fourier transform of this {@link WaveData}.
	 *
	 * @param channel  Audio channel to apply the transform to, or -1 to transform the
	 *                 {@link #mono() mono mixdown} of all channels.
	 * @param pooling If true, the fourier transform will be pooled to reduce its size
	 *                by {@value FFT_POOL} in each dimension.
	 * @return The fourier transform of this {@link WaveData} over time in the
	 * {@link TraversalPolicy shape} (time slices, bins, 1).
	 */
	public PackedCollection fft(int channel, boolean pooling) {
		return fft(channel, pooling, false, false);
	}

	/**
	 * Return the aggregated fourier transform of this {@link WaveData}: the mean over time
	 * of the spectrum of its {@link #mono() mono mixdown}, so every channel contributes.
	 * Single-channel audio is transformed directly.
	 *
	 * @param includeAll  If true, all {@value WaveData#FFT_BINS} bins of transform data
	 *                    will be included in the result.  If false, only the first half
	 *                    of the bins will be included.
	 * @return  The aggregated fourier transform of this {@link WaveData} in the
	 *          {@link TraversalPolicy shape} (bins, 1).
	 */
	public PackedCollection aggregatedFft(boolean includeAll) {
		return fft(-1, false, true, includeAll);
	}

	/**
	 * Core FFT implementation shared by all public FFT methods.
	 *
	 * <p>Each transform frame, and each batch of the pooled spectrum, is copied into a
	 * scratch buffer reused across frames and batches. A copy that does not fill the
	 * buffer (the final frame of a clip shorter than one frame, or the final pooling
	 * batch) clears it first, so the result depends only on this audio and never on
	 * an earlier frame or batch left in the unfilled part.</p>
	 *
	 * @param channel    channel index, or -1 to transform the {@link #mono() mono mixdown}
	 *                   of all channels
	 * @param pooling    if true, applies 2D max pooling to reduce resolution
	 * @param sum        if true, aggregates time slices into a single spectrum
	 * @param includeAll if true, returns all FFT_BINS; otherwise returns only the first half
	 * @return PackedCollection containing the FFT result in the appropriate shape
	 */
	protected PackedCollection fft(int channel, boolean pooling, boolean sum, boolean includeAll) {
		if (channel == -1 && getChannelCount() > 1) {
			WaveData mixdown = new WaveData(mono().evaluate(), getSampleRate());

			try {
				return mixdown.fft(0, pooling, sum, includeAll);
			} finally {
				mixdown.destroy();
			}
		} else if (channel == -1) {
			channel = 0;
		}

		PackedCollection inRoot = new PackedCollection(FFT_BINS * FFT_BINS);
		PackedCollection outRoot = new PackedCollection(POOL_BATCH_OUT * POOL_BATCH_OUT);

		int count = getFrameCount() > FFT_BINS ? getFrameCount() / FFT_BINS : 1;
		int finalBins = includeAll ? FFT_BINS : (FFT_BINS / 2);
		PackedCollection out =
				new PackedCollection(count * finalBins)
				.reshape(count, finalBins, 1);

		try {
			if (enableGpu && count > 1) {
				PackedCollection frameIn = getChannelData(channel).range(shape(count, FFT_BINS, 2));
				PackedCollection frameOut = new PackedCollection(shape(count, FFT_BINS, 2));

				fft.into(frameOut.traverse()).evaluate(frameIn.traverse());

				for (int i = 0; i < count; i++) {
					int offset = i * FFT_BINS;

					magnitude
							.into(out.range(shape(finalBins, 1), i * finalBins).traverseEach())
							.evaluate(
									frameOut.range(shape(finalBins), offset).traverseEach(),
									frameOut.range(shape(finalBins), offset + finalBins).traverseEach());
				}
			} else {
				PackedCollection frameIn = inRoot.range(shape(FFT_BINS, 2));
				PackedCollection frameOut = outRoot.range(shape(FFT_BINS, 2));

				for (int i = 0; i < count; i++) {
					int length = Math.min(FFT_BINS, getFrameCount() - i * FFT_BINS);
					if (length < FFT_BINS) frameIn.clear();
					frameIn.setFrom(0, getChannelData(channel), i * FFT_BINS, length);
					fft.into(frameOut).evaluate(frameIn);

					// TODO This may not work correctly when finalBins != FFT_BINS / 2
					magnitude
							.into(out.range(shape(finalBins, 1), i * finalBins).traverseEach())
							.evaluate(
									frameOut.range(shape(finalBins), 0).traverseEach(),
									frameOut.range(shape(finalBins), finalBins).traverseEach());
				}
			}

			if (pooling) {
				if (sum) {
					// TODO  This should also be supported
					throw new UnsupportedOperationException();
				}

				int resultSize = count / FFT_POOL;
				if (count % FFT_POOL != 0) resultSize++;

				PackedCollection pool = PackedCollection.factory().apply(resultSize * FFT_POOL_BINS)
						.reshape(resultSize, FFT_POOL_BINS, 1);

				int window = POOL_BATCH_IN * POOL_BATCH_IN;
				int poolWindow = POOL_BATCH_OUT * POOL_BATCH_OUT;
				int pcount = resultSize / POOL_BATCH_OUT;
				if (resultSize % POOL_BATCH_OUT != 0) pcount++;

				PackedCollection poolIn = inRoot.range(shape(POOL_BATCH_IN, POOL_BATCH_IN, 1));
				PackedCollection poolOut = outRoot.range(shape(POOL_BATCH_OUT, POOL_BATCH_OUT, 1));

				if (pcount < 1) {
					throw new IllegalArgumentException();
				}

				for (int i = 0; i < pcount; i++) {
					int remaining = out.getMemLength() - i * window;
					if (remaining < window) poolIn.clear();
					poolIn.setFrom(0, out, i * window, Math.min(window, remaining));

					pool2d.into(poolOut.traverseEach()).evaluate(poolIn.traverseEach());

					remaining = pool.getMemLength() - i * poolWindow;
					pool.setFrom(i * poolWindow, poolOut, 0, Math.min(poolWindow, remaining));
				}

				return pool.range(shape(resultSize, FFT_POOL_BINS, 1));
			} else if (sum) {
				PackedCollection sumOut = new PackedCollection(finalBins, 1);

				for (int i = 0; i < count; i++) {
					scaledAdd.into(sumOut.each()).evaluate(
							sumOut.each(),
							out.range(shape(finalBins, 1), i * finalBins).each(),
							pack(1.0 / count));
				}

				return sumOut;
			} else {
				return out;
			}
		} finally {
			inRoot.destroy();
			outRoot.destroy();
			if (pooling || sum) out.destroy();
		}
	}

	/**
	 * Saves this audio data to a 24-bit stereo WAV file.
	 *
	 * @param file destination file to write
	 * @return true if the file was written successfully; false if there are no frames or an I/O error occurs
	 */
	public boolean save(File file) {
		return save(file, (WavFile.SamplerInfo) null);
	}

	/**
	 * Saves this audio data to a 24-bit stereo WAV file, recording the MIDI unity (root) note the
	 * recording represents as a standard RIFF {@code smpl} chunk, so that a sampler loading the file
	 * plays it at the right pitch rather than assuming its own default root key.
	 *
	 * @param file     destination file to write
	 * @param rootNote the MIDI unity (root) note, 0 to 127
	 * @return true if the file was written successfully; false if there are no frames or an I/O error occurs
	 */
	public boolean save(File file, int rootNote) {
		return save(file, new WavFile.SamplerInfo(rootNote));
	}

	/**
	 * Saves this audio data to a 24-bit stereo WAV file. When {@code samplerInfo} is supplied it is
	 * recorded as a standard RIFF {@code smpl} chunk; when it is null the file is written with only
	 * the format and data chunks.
	 *
	 * @param file        destination file to write
	 * @param samplerInfo the sampler metadata to record, or null for none
	 * @return true if the file was written successfully; false if there are no frames or an I/O error occurs
	 */
	public boolean save(File file, WavFile.SamplerInfo samplerInfo) {
		if (getFrameCount() <= 0) {
			Console.root.features(WavFile.class).log("No frames to write");
			return false;
		}

		int frameCount = getFrameCount();

		try (WavFile wav = WavFile.newWavFile(file, 2, frameCount, 24, getSampleRate(), samplerInfo)) {
			// Each channel leaves the device in one transfer and every frame is written in one
			// call; the file buffers its own output. Mono audio fills both channels.
			double[][] frames = { getChannelData(0).toArray(0, frameCount), getChannelData(1).toArray(0, frameCount) };
			return wav.writeFrames(frames, frameCount) == frameCount;
		} catch (IOException e) {
			Console.root().warn(e.getMessage());
			return false;
		}
	}

	/**
	 * Converts this WaveData to a WaveCell using the clock's frame position, on channel 0.
	 *
	 * @param clock the TimeCell providing the frame position producer
	 * @return a WaveCell for channel 0 driven by the clock
	 */
	public WaveCell toCell(TimeCell clock) {
		return toCell(clock, 0);
	}

	/**
	 * Converts the specified channel of this WaveData to a WaveCell driven by the given clock.
	 *
	 * @param clock   the TimeCell providing the frame position producer
	 * @param channel channel index
	 * @return a WaveCell for the specified channel
	 */
	public WaveCell toCell(TimeCell clock, int channel) {
		return toCell(clock.frame(), channel);
	}

	/**
	 * Converts the specified channel of this WaveData to a WaveCell driven by a frame position producer.
	 *
	 * @param frame   producer supplying the current frame index
	 * @param channel channel index
	 * @return a WaveCell reading from the specified channel
	 */
	public WaveCell toCell(Producer<PackedCollection> frame, int channel) {
		return new WaveCell(getChannelData(channel), frame);
	}

	/**
	 * Returns a factory function that creates a WaveCell from a WaveCellData for the specified channel.
	 *
	 * @param channel   channel index
	 * @param amplitude playback amplitude scaling factor
	 * @param offset    optional producer for a playback offset in frames; null for no offset
	 * @param repeat    optional producer for the repeat frame count; null for no repeat
	 * @return function mapping WaveCellData to a configured WaveCell
	 */
	public Function<WaveCellData, WaveCell> toCell(int channel, double amplitude,
												   Producer<PackedCollection> offset,
												   Producer<PackedCollection> repeat) {
		return data -> new WaveCell(data, getChannelData(channel),
									getSampleRate(), amplitude,
									offset == null ? null : Ops.o().c(offset),
									repeat == null ? null : Ops.o().c(repeat),
									Ops.o().c(0.0), Ops.o().c(getFrameCount()));
	}

	/**
	 * Generates a spectrogram image from this audio data.
	 *
	 * <p>The spectrogram shows frequency content over time, with:</p>
	 * <ul>
	 *   <li>X-axis: time (left to right)</li>
	 *   <li>Y-axis: frequency (low at bottom, high at top)</li>
	 *   <li>Brightness: magnitude (log-scaled for better visibility)</li>
	 * </ul>
	 *
	 * <p>The returned collection has shape (height, width, 3) suitable for
	 * saving as an RGB image. All computation is hardware-accelerated.</p>
	 *
	 * @param channel the audio channel to analyze
	 * @return PackedCollection with shape (bins, timeSlices, 3) containing RGB data
	 */
	public PackedCollection spectrogram(int channel) {
		return spectrogram(channel, true);
	}

	/**
	 * Generates a spectrogram image from this audio data.
	 *
	 * @param channel the audio channel to analyze
	 * @param pooling if true, reduces resolution for faster processing
	 * @return PackedCollection with shape (bins, timeSlices, 3) containing RGB data
	 */
	public PackedCollection spectrogram(int channel, boolean pooling) {
		PackedCollection spectrum = fft(channel, pooling);

		int timeSlices = spectrum.getShape().length(0);
		int bins = spectrum.getShape().length(1);

		// Find max value using hardware-accelerated max operation
		double maxVal = cp(spectrum).max().evaluate().toDouble(0);

		if (maxVal <= 0) {
			// Return black image if no signal
			return new PackedCollection(bins, timeSlices, 3);
		}

		// Compute log(1 + maxVal) for normalization denominator
		double logMaxPlusOne = Math.log1p(maxVal);

		// Transpose spectrum from (time, bins, 1) to (bins, time) for proper memory layout
		// and flip vertically (low frequencies at bottom = high Y index)
		PackedCollection transposed = cp(spectrum).reshape(timeSlices, bins).transpose().evaluate();
		// transposed now has shape (bins, timeSlices) with frequency bins as rows

		// Normalize: log(1 + x) / log(1 + max) for all values
		CollectionProducer normalized = c(1.0).add(cp(transposed)).log().divide(c(logMaxPlusOne));
		PackedCollection normalizedData = normalized.evaluate();

		// Flip vertically: row 0 becomes row (bins-1), etc.
		PackedCollection flipped = new PackedCollection(bins, timeSlices);
		for (int b = 0; b < bins; b++) {
			int srcBin = bins - 1 - b;  // Flip: low frequencies at bottom
			flipped.setFrom(b * timeSlices, normalizedData, srcBin * timeSlices, timeSlices);
		}

		// Create RGB image by repeating grayscale values across 3 channels
		// Output shape: (bins, timeSlices, 3)
		PackedCollection image = new PackedCollection(bins, timeSlices, 3);

		// Use hardware-accelerated repeat operation
		// Reshape flipped to (bins * timeSlices, 1) and repeat 3x for RGB channels
		CollectionProducer gray = cp(flipped).reshape(bins * timeSlices, 1);
		CollectionProducer rgb = gray.repeat(3).reshape(bins, timeSlices, 3);

		rgb.into(image).evaluate();

		// Clean up intermediate collections
		transposed.destroy();
		normalizedData.destroy();
		flipped.destroy();

		return image;
	}

	@Override
	public void destroy() {
		Destroyable.super.destroy();
		if (collection != null) collection.destroy();
		collection = null;
	}

	/** Forces static initialization of FFT kernels. Call once during application startup. */
	public static void init() { }

	/**
	 * Loads an audio file from disk and returns its data as a WaveData instance.
	 *
	 * <p>The file's extension selects the decoder (see {@link AudioFileType}): WAV,
	 * AIFF/AIFF-C, FLAC and MP3 are read. Every format produces the same
	 * representation — a {@code [channels, frames]} collection of samples
	 * normalised to {@code [-1.0, 1.0]} at the file's native sample rate and native
	 * channel count — so nothing downstream observes which format a file was.</p>
	 *
	 * @param f audio file to load
	 * @return WaveData containing the decoded audio data and sample rate
	 * @throws IOException if the file cannot be read, has an unsupported
	 *                     extension, or is not valid for the format its extension names
	 */
	public static WaveData load(File f) throws IOException {
		return AudioFileType.decode(f);
	}
}
