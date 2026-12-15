/*
 * Copyright 2025 Michael Murray
 * All Rights Reserved
 */

package org.almostrealism.audio.data;

import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.time.computations.FourierTransform;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Converts frequency magnitude data to audio waveform via IFFT.
 *
 * <p>This utility enables spatial frequency drawings to be used as audio
 * conditions for generation. It takes a {@link WaveDetails} with populated
 * {@code freqData} (magnitude spectrum) and computes the corresponding
 * audio waveform, storing it in {@code data}.</p>
 *
 * <h2>Algorithm</h2>
 * <ol>
 *   <li>For each frequency frame, extract magnitude values, spreading each bin across
 *       the transform bins of its band when the transform is enlarged to overlap the
 *       hop (see {@link #synthesisSize(int, int)})</li>
 *   <li>Give each bin one phase, continued coherently from frame to frame, to
 *       create the complex spectrum</li>
 *   <li>Ensure conjugate symmetry for real-valued output</li>
 *   <li>Apply IFFT to get time-domain frame</li>
 *   <li>Apply a Hann window and overlap-add the frames into the output</li>
 *   <li>Divide the overlap-added output by the overlap-added window (weighted
 *       overlap-add), so the synthesis window leaves no envelope ripple</li>
 * </ol>
 *
 * <p>The drawing captures only magnitude, so a phase is still chosen for every
 * bin. Rather than drawing a fresh phase for each frame, which modulates the
 * amplitude of a held band at the frame rate, each bin is given one phase and
 * then advanced by {@code 2*pi*k*hop/fftSize} per frame. A constant bin is then
 * one continuous sinusoid across frames, so a held band reconstructs as a steady
 * tone rather than a train of windowed grains.</p>
 *
 * @see WaveDetails
 * @see FourierTransform
 */
public class FrequencyToAudioConverter implements TemporalFeatures, ConsoleFeatures {

	/**
	 * Floor applied to the overlap-added window before dividing by it, so a sample
	 * no synthesis window covers comes out as {@code 0 / COLA_EPSILON = 0} rather
	 * than a division by zero. Matches the constant of the same name in Common's
	 * {@code ResynthesisFeatures}.
	 */
	private static final double COLA_EPSILON = 1e-6;

	/**
	 * Seed used by the no-argument constructor. With coherent synthesis the output
	 * depends only on the seed and the magnitudes, never on the content, so a fixed
	 * seed makes the no-argument converter reproduce the same audio for the same
	 * input. The value is arbitrary; it only has to be constant.
	 */
	private static final long DEFAULT_SEED = 0x46726571L; // "Freq"

	/**
	 * Largest supported transform size. The per-frame phase advance is computed with
	 * modular products whose intermediates stay below {@code N * ceil(sqrt(N))} (see
	 * {@link #multiplyMod(CollectionProducer, CollectionProducer, int)}), which is within
	 * the {@code 2^24} exact-integer range of single-precision kernels only up to
	 * {@code N = 2^16}, i.e. 32768 frequency bins.
	 */
	public static final int MAX_FFT_SIZE = 1 << 16;

	/**
	 * Random number generator used for phase initialization during synthesis, or
	 * {@code null} when every conversion draws from a fresh generator seeded with
	 * {@link #DEFAULT_SEED}.
	 */
	private final Random random;

	/**
	 * Creates a converter with a fixed default seed, so the same magnitude frames
	 * always synthesize the same audio.
	 *
	 * <p>This is a deliberate change from the earlier fresh-seed behavior: with
	 * phase-coherent synthesis the base phases are the only random choice, and they do
	 * not depend on the content, so a fresh seed adds nothing but run-to-run variation.
	 * The default seed is applied anew to every {@link #convert(WaveDetails)} call, so a
	 * single instance reused across conversions is deterministic too, not just a newly
	 * constructed one. Callers that want varied phases pass their own {@link Random} to
	 * {@link #FrequencyToAudioConverter(Random)}.</p>
	 *
	 * @see #DEFAULT_SEED
	 */
	public FrequencyToAudioConverter() {
		this.random = null;
	}

	/**
	 * Creates a converter with the specified random generator. The generator is
	 * consumed by each conversion, so successive conversions through the same instance
	 * draw different base phases.
	 *
	 * @param random random generator for phase estimation
	 */
	public FrequencyToAudioConverter(Random random) {
		this.random = random;
	}

	/**
	 * Returns the generator the next conversion draws its base phases from: the one
	 * supplied to the constructor, or a fresh generator seeded with {@link #DEFAULT_SEED}.
	 *
	 * @return the generator for the next conversion
	 */
	private Random phaseRandom() {
		return random == null ? new Random(DEFAULT_SEED) : random;
	}

	/**
	 * Converts frequency data to audio and populates {@code WaveDetails.data}.
	 *
	 * <p>The WaveDetails must have {@code freqData}, {@code freqBinCount},
	 * {@code freqFrameCount}, {@code freqSampleRate}, and {@code sampleRate}
	 * already set. After conversion, {@code data} and {@code frameCount}
	 * will be populated.</p>
	 *
	 * <p>{@code freqData} may hold several channels, laid out as (channels, frames,
	 * bins) according to {@code freqChannelCount}; an unset channel count is read as a
	 * single channel. The reconstruction is always mono, with each bin's magnitude
	 * averaged across the channels.</p>
	 *
	 * <p>Every frame's spectrum is built by one computation, but the inverse
	 * transform runs a frame at a time and reads from a buffer that stays in the
	 * same place. An operation compiled against a particular offset into a larger
	 * buffer is not the operation the next frame needs, so handing the transform a
	 * moving view of the spectra would compile one program per frame. The overlap-add
	 * follows the same rule: each frame is copied into a fixed segment buffer, windowed
	 * and accumulated there by a single compiled operation, and copied back to its
	 * position in an accumulator padded so that every frame contributes a full window.
	 * Accumulating directly into a view at each frame's start sample would compile and
	 * load a separate native program for every frame.</p>
	 *
	 * <p>Overlap-add is weighted: alongside the windowed frames, the window itself is
	 * overlap-added into a second accumulator, and the output is the frame accumulator
	 * divided by the window accumulator (floored at {@link #COLA_EPSILON}). With
	 * coherent phase every overlapping frame is the same periodic signal, so this
	 * division reconstructs a held band exactly and the Hann window leaves no envelope
	 * ripple. A synthesis-only {@code sum(w)} denominator is used, not {@code sum(w^2)},
	 * because no analysis window was ever applied.</p>
	 *
	 * <p>The transform is twice the bin count, enlarged by {@link #synthesisSize(int, int)}
	 * when the hop is not smaller than that, so in the normal case {@code hop < fftSize}
	 * and consecutive windows overlap: every sample but the first (where the periodic Hann
	 * window is zero) is covered. When enlarging it would pass {@link #MAX_FFT_SIZE}, the
	 * output is gapped instead, which is supported: a sample no window covers has a zero
	 * window accumulator and a zero frame accumulator, so it comes out silent rather than
	 * not-a-number. A gapped conversion is logged once.</p>
	 *
	 * <p>The transient buffers used for synthesis are released in a {@code finally} block,
	 * so a failure part-way through (allocation, kernel compilation, or evaluation) does not
	 * strand their native allocations. The audio buffer is released there too unless it has
	 * already been handed to {@code details}: a failure while it is being filled or
	 * normalized releases it, while a successful conversion leaves it owned by
	 * {@code details}.</p>
	 *
	 * @param details the WaveDetails to convert
	 * @throws IllegalArgumentException if required frequency data is missing, the declared
	 *                                  channel count is negative, the data size does not
	 *                                  match the declared channels, frames and bins, or the
	 *                                  transform would exceed {@link #MAX_FFT_SIZE}
	 */
	public void convert(WaveDetails details) {
		PackedCollection freqData = details.getFreqData();
		if (freqData == null) {
			throw new IllegalArgumentException("WaveDetails has no frequency data");
		}

		int freqBins = details.getFreqBinCount();
		int freqFrames = details.getFreqFrameCount();
		double sampleRate = details.getSampleRate();
		double freqSampleRate = details.getFreqSampleRate();

		if (freqBins <= 0 || freqFrames <= 0) {
			throw new IllegalArgumentException("Invalid frequency dimensions: " +
					freqBins + " bins, " + freqFrames + " frames");
		}

		int declaredChannels = details.getFreqChannelCount();
		if (declaredChannels < 0) {
			throw new IllegalArgumentException("Frequency channel count cannot be negative: " + declaredChannels);
		}

		int freqChannels = Math.max(1, declaredChannels);
		long expectedSize = (long) freqChannels * freqFrames * freqBins;
		if (freqData.getMemLength() != expectedSize) {
			throw new IllegalArgumentException("Frequency data holds " + freqData.getMemLength() +
					" values, but " + freqChannels + " channels of " + freqFrames + " frames of " +
					freqBins + " bins require " + expectedSize);
		}

		// The source spectrum is 2x frequency bins for real signals
		int sourceSize = freqBins * 2;
		if (sourceSize > MAX_FFT_SIZE) {
			throw new IllegalArgumentException("Frequency data has " + freqBins + " bins, but at most " +
					(MAX_FFT_SIZE / 2) + " are supported");
		}

		// Hop size between frames, and a transform long enough to overlap it
		int hopSize = (int) (sampleRate / freqSampleRate);
		int fftSize = synthesisSize(sourceSize, hopSize);

		if (hopSize >= fftSize) {
			warn("Hop size " + hopSize + " is not smaller than the largest transform size " + fftSize +
					"; samples between windows will be silent");
		}

		// Output length
		int outputLength = details.getFrameCount();
		if (outputLength <= 0) {
			outputLength = (int) (freqFrames * sampleRate / freqSampleRate);
			details.setFrameCount(outputLength);
		}

		// Accumulator long enough that every frame contributes a full window
		int accumulatedLength = Math.max(outputLength, (freqFrames - 1) * hopSize + fftSize);

		PackedCollection accumulated = null;
		PackedCollection windowSum = null;
		PackedCollection window = null;
		PackedCollection spectra = null;
		PackedCollection frameSpectrum = null;
		PackedCollection transformed = null;
		PackedCollection frameSamples = null;
		PackedCollection segment = null;
		PackedCollection windowSegment = null;
		PackedCollection output = null;

		try {
			accumulated = new PackedCollection(accumulatedLength);
			windowSum = new PackedCollection(accumulatedLength);
			window = createHannWindow(fftSize);
			spectra = createComplexSpectra(freqData, freqChannels, freqFrames, freqBins,
					fftSize, hopSize, phaseRandom());
			frameSpectrum = new PackedCollection(shape(fftSize, 2));

			// Fixed-position buffers for the inverse transform, so one compiled operation serves every frame
			transformed = new PackedCollection(shape(fftSize, 2));
			frameSamples = new PackedCollection(fftSize);
			Evaluable inverse = new FourierTransform(1, fftSize, true, cp(frameSpectrum)).get().into(transformed);
			Evaluable realPart = realPart(transformed, fftSize).into(frameSamples.traverseEach());

			// Fixed-position buffers for the overlap-add, for the same reason: one for the
			// windowed frames and one for the window itself (weighted overlap-add).
			segment = new PackedCollection(fftSize);
			windowSegment = new PackedCollection(fftSize);
			Evaluable windowedAdd = cp(segment)
					.add(cp(frameSamples).multiply(cp(window)))
					.into(segment.traverseEach());
			Evaluable windowAdd = cp(windowSegment)
					.add(cp(window))
					.into(windowSegment.traverseEach());

			for (int frame = 0; frame < freqFrames; frame++) {
				frameSpectrum.setFrom(0, spectra.range(shape(fftSize * 2), frame * fftSize * 2));
				inverse.evaluate();
				realPart.evaluate();

				int startSample = frame * hopSize;
				overlapAdd(accumulated, segment, windowedAdd, startSample, fftSize);
				overlapAdd(windowSum, windowSegment, windowAdd, startSample, fftSize);
			}

			output = new PackedCollection(outputLength);
			PackedCollection numerator = accumulated.range(shape(outputLength));
			PackedCollection denominator = windowSum.range(shape(outputLength));
			cp(numerator).divide(max(cp(denominator), c(COLA_EPSILON)))
					.into(output.traverseEach()).evaluate();

			normalizeAudio(output);

			details.setData(output);

			// Ownership has passed to details, so the cleanup below must not release it
			output = null;
			details.setChannelCount(1);

			log("Converted " + freqFrames + " frames to " + outputLength + " samples");
		} finally {
			release(accumulated, windowSum, window, spectra, frameSpectrum, transformed,
					frameSamples, segment, windowSegment, output);
		}
	}

	/**
	 * Returns the transform size used to synthesize frames {@code hop} samples apart from a
	 * spectrum of {@code sourceSize / 2} bins: {@code sourceSize} itself when it already
	 * exceeds the hop, and otherwise {@code sourceSize} doubled until it does, so consecutive
	 * windows overlap. The doubling stops at {@link #MAX_FFT_SIZE}, so a hop at or above
	 * that leaves gaps between windows.
	 *
	 * <p>The frequency analysis in {@link WaveDetailsFactory} measures each bin over a
	 * stride much longer than {@code 2 * bins} samples (with its defaults, 32 bins every
	 * 8192 samples at 44.1 kHz), so a transform of only {@code 2 * bins} would cover a
	 * small fraction of each hop and leave the rest silent.</p>
	 *
	 * @param sourceSize twice the number of source bins
	 * @param hop        the number of samples between consecutive frames
	 * @return the transform size, {@code sourceSize} times a power of two
	 */
	public static int synthesisSize(int sourceSize, int hop) {
		int size = sourceSize;
		while (size <= hop && size * 2 <= MAX_FFT_SIZE) {
			size *= 2;
		}

		return size;
	}

	/**
	 * Overlap-adds one frame's {@code fftSize}-length contribution into a padded
	 * accumulator at {@code startSample}, through a fixed-position segment buffer so
	 * that a single compiled operation serves every frame. The accumulator's current
	 * contents at that position are gathered into the segment, {@code add} combines the
	 * frame's contribution in place, and the segment is scattered back.
	 *
	 * @param accumulator the padded accumulator to add into
	 * @param segment     the fixed-position segment buffer the {@code add} operation reads and writes
	 * @param add         the compiled operation that adds the frame's contribution into {@code segment}
	 * @param startSample the accumulator offset at which this frame begins
	 * @param fftSize     the length of a frame
	 */
	private void overlapAdd(PackedCollection accumulator, PackedCollection segment,
							Evaluable add, int startSample, int fftSize) {
		segment.setFrom(accumulator, startSample, fftSize);
		add.evaluate();
		accumulator.setFrom(startSample, segment);
	}

	/**
	 * Creates the complex spectrum of every frame, with phase-coherent synthesis.
	 *
	 * <p>For real-valued output, each spectrum must be conjugate symmetric:
	 * X[N-k] = conj(X[k]). A phase is assigned to the positive frequencies and
	 * {@link #conjugateSymmetric(io.almostrealism.relation.Producer)} mirrors them into
	 * the negative frequencies. The DC bin is given zero phase, so that it stays real as
	 * conjugate symmetry requires.</p>
	 *
	 * <p>Each bin draws one random base phase, once, and that draw is realized before use
	 * so that every frame, and both the cosine and the sine, see the same angle. The base
	 * phase does not vary with the frame; it is advanced by
	 * {@code 2*pi*k*hop/fftSize} per frame. With the transform's {@code e^{+2*pi*i*k*n/N}}
	 * inverse convention, frame {@code t} placed at sample {@code t*hop} is then the same
	 * sinusoid as frame {@code t-1} continued, so a bin held constant reconstructs as one
	 * continuous tone rather than an independently windowed grain per frame. The advance
	 * is {@code m(t,k) = ((t mod N) * ((k * (hop mod N)) mod N)) mod N} with
	 * {@code N = fftSize}, where each modular product is formed by
	 * {@link #multiplyMod(CollectionProducer, CollectionProducer, int)} so that no
	 * intermediate reaches {@code N * ceil(sqrt(N))}. That stays within the exact-integer
	 * range of single-precision kernels for every supported size ({@link #MAX_FFT_SIZE}),
	 * where the plain product {@code t*k*hop}, or even {@code (t mod N) * (k*hop mod N)},
	 * would be rounded before the modulo. The bin number and the frame number mod
	 * {@code N} come from two separate index sequences broadcast across the table, never
	 * decoded from one flattened index, and the frame sequence is built by
	 * {@link #frameResidues(int, int)} so that the absolute frame number is never held as a
	 * value. Every value therefore stays below {@code N}, and exact, however long the input
	 * is.</p>
	 *
	 * <p>Every frame is built by the same computation rather than one at a time: the
	 * phase table (the base phase repeated across frames, plus the advance), the polar to
	 * rectangular conversion and the symmetric extension do not depend on each other across
	 * frames, and running them once for the whole sequence avoids paying for a separate
	 * evaluation or copy per frame.</p>
	 *
	 * <p>The intermediate phase buffers are released in a {@code finally} block, so a
	 * failure part-way through does not strand their native allocations.</p>
	 *
	 * <p>The output is a single channel. When the magnitudes describe more than one
	 * channel, the magnitude of each bin is averaged across the channels before the
	 * phase is applied, so a multi-channel analysis yields a mono reconstruction.</p>
	 *
	 * @param freqData the magnitude spectrum for every frame of every channel,
	 *                 laid out as (channels, frames, bins)
	 * @param channels the number of channels in {@code freqData}
	 * @param frames   the number of frames
	 * @param bins     the number of magnitude values per frame
	 * @param fftSize  the transform size, {@code 2 * bins} times a power of two (see
	 *                 {@link #synthesisSize(int, int)}); each source bin then fills
	 *                 {@code fftSize / (2 * bins)} adjacent transform bins
	 * @param hopSize  the number of samples between consecutive frames
	 * @param random   the generator the base phases are drawn from
	 * @return the spectra, shaped (frames, fftSize, 2), each in interleaved
	 *         format [re0, im0, re1, im1, ...]
	 */
	private PackedCollection createComplexSpectra(PackedCollection freqData, int channels,
												  int frames, int bins, int fftSize, int hopSize,
												  Random random) {
		int spread = fftSize / (2 * bins);
		int synthesisBins = fftSize / 2;

		PackedCollection binPhase = null;
		PackedCollection angle = null;

		try {
			// One realized base phase per transform bin; the DC bin is zeroed so that it stays real.
			binPhase = rand(shape(synthesisBins), random)
					.multiply(2 * Math.PI)
					.multiply(greaterThan(integers(0, synthesisBins), c(0.5), c(1.0), c(0.0)))
					.evaluate();

			// The base phase repeated across every frame: basePhase[t][k] = binPhase[k].
			CollectionProducer basePhase = repeat(frames, traverse(0, cp(binPhase)))
					.reshape(shape(frames, synthesisBins));

			// Frame number mod N and bin number, each from its own bounded sequence broadcast
			// over the table. The absolute frame number is never formed as a value.
			CollectionProducer frameIndex = repeat(synthesisBins, traverse(1, frameResidues(frames, fftSize)))
					.reshape(shape(frames, synthesisBins));
			CollectionProducer binIndex = repeat(frames, traverse(0, integers(0, synthesisBins)))
					.reshape(shape(frames, synthesisBins));

			// Per (frame, bin) advance 2*pi*m/N, m = (t mod N) * (k * (hop mod N) mod N) mod N.
			CollectionProducer binStep = multiplyMod(binIndex, c((double) (hopSize % fftSize)), fftSize);
			CollectionProducer advance = multiplyMod(frameIndex, binStep, fftSize)
					.multiply(2 * Math.PI / fftSize);

			// Realize the full phase table once: the per-bin base phase plus the advance.
			angle = basePhase.add(advance).evaluate();

			CollectionProducer sourceMagnitude = channels == 1 ? cp(freqData).reshape(shape(frames, bins)) :
					cp(freqData).reshape(shape(channels, frames * bins)).permute(1, 0)
							.sum(1).divide(channels).reshape(shape(frames, bins));

			// Each source bin covers 'spread' adjacent transform bins, the band it was measured over.
			CollectionProducer magnitude = (spread == 1 ? sourceMagnitude :
					repeat(spread, traverse(2, sourceMagnitude))).reshape(shape(frames, synthesisBins, 1));
			CollectionProducer phase = cp(angle).reshape(shape(frames, synthesisBins, 1));

			CollectionProducer half = concat(2,
					magnitude.multiply(cos(phase)),
					magnitude.multiply(sin(phase)));

			return conjugateSymmetric(half).evaluate();
		} finally {
			release(binPhase, angle);
		}
	}

	/**
	 * Describes the sequence {@code t mod n} for {@code t = 0 .. frames - 1} without ever
	 * holding the absolute frame number {@code t} as a value.
	 *
	 * <p>A sequence such as {@code integers(0, frames).mod(n)} forms {@code t} first, and a
	 * single-precision kernel cannot represent adjacent integers beyond {@code 2^24}, so a
	 * long input would skip or repeat frame numbers before the modulo is applied. Instead,
	 * the residues {@code 0 .. n - 1} are produced once and repeated for as many cycles as
	 * cover {@code frames}, and the excess of the last cycle is cut off. The only values
	 * produced are residues below {@code n}; selecting which residue belongs to which frame
	 * is left to the kernel's integer index arithmetic.</p>
	 *
	 * @param frames the number of frames, at least one
	 * @param n      the modulus, at least one
	 * @return the producer of the residues, shaped {@code (frames)}
	 * @throws IllegalArgumentException if {@code frames} or {@code n} is below one, or if
	 *                                  the covering cycles exceed the largest indexable length
	 */
	public CollectionProducer frameResidues(int frames, int n) {
		if (frames < 1) {
			throw new IllegalArgumentException("frames must be at least 1, but was " + frames);
		}
		if (n < 1) {
			throw new IllegalArgumentException("n must be at least 1, but was " + n);
		}

		int cycles = (int) ((frames + (long) n - 1) / n);
		long length = (long) cycles * n;
		if (length > Integer.MAX_VALUE) {
			throw new IllegalArgumentException(frames + " frames cannot be indexed modulo " + n);
		}

		CollectionProducer residues = repeat(cycles, traverse(0, integers(0, n)))
				.reshape(shape((int) length));
		return length == frames ? residues : subset(shape(frames), residues, 0);
	}

	/**
	 * Destroys every buffer given that is not {@code null}, attempting all of them even
	 * when one fails (see {@link Destroyable#releaseAll(Iterable)}).
	 *
	 * @param buffers the buffers to release; {@code null} entries are skipped
	 */
	private static void release(PackedCollection... buffers) {
		List<Runnable> releases = new ArrayList<>();
		for (PackedCollection buffer : buffers) {
			if (buffer != null) releases.add(buffer::destroy);
		}
		Destroyable.releaseAll(releases);
	}

	/**
	 * Describes {@code (a * b) mod n} for non-negative integers {@code a, b < n} without
	 * forming the full product, which for {@code n} beyond {@code 2^12} can exceed the
	 * {@code 2^24} exact-integer range of single-precision kernels and be rounded before
	 * the modulo.
	 *
	 * <p>{@code b} is split at the radix {@code r = ceil(sqrt(n))} into
	 * {@code b = high * r + low}, with {@code high, low < r}, and the result is
	 * {@code (((a * high) mod n) * r mod n + (a * low) mod n) mod n}. Every intermediate
	 * is then below {@code n * r}, which stays exact for every {@code n} up to
	 * {@link #MAX_FFT_SIZE}. The split itself is exact too: {@code b - low} is a multiple
	 * of {@code r}, so dividing it by {@code r} leaves no remainder to round.</p>
	 *
	 * @param a the first factor, an integer in {@code [0, n)}
	 * @param b the second factor, an integer in {@code [0, n)}
	 * @param n the modulus
	 * @return the producer of {@code (a * b) mod n}
	 */
	private CollectionProducer multiplyMod(CollectionProducer a, CollectionProducer b, int n) {
		double radix = Math.ceil(Math.sqrt(n));
		double modulus = n;

		CollectionProducer low = b.mod(radix);
		CollectionProducer high = b.subtract(low).divide(radix);

		CollectionProducer highPart = a.multiply(high).mod(modulus).multiply(radix).mod(modulus);
		CollectionProducer lowPart = a.multiply(low).mod(modulus);
		return highPart.add(lowPart).mod(modulus);
	}

	/**
	 * Describes the real part of the inverse transform's output.
	 *
	 * @param transformed the inverse transform's output, as interleaved (real, imaginary) pairs
	 * @param fftSize     number of samples in the transform
	 * @return the real part of each sample, column 0 of the interleaved pairs
	 */
	private CollectionProducer realPart(PackedCollection transformed, int fftSize) {
		return subset(shape(fftSize, 1), cp(transformed.reshape(shape(fftSize, 2))), 0, 0)
				.reshape(shape(fftSize));
	}

	/**
	 * Creates a Hann window of the specified size.
	 */
	private PackedCollection createHannWindow(int size) {
		return c(1.0).subtract(cos(integers(0, size).multiply(2 * Math.PI / size)))
				.multiply(0.5).evaluate();
	}

	/**
	 * Normalizes audio to prevent clipping, scaling any signal that is not silent
	 * to a peak of 0.9 with {@link #scaleToPeak(io.almostrealism.relation.Producer, double, double)}.
	 *
	 * <p>The scale is evaluated through {@link Process#optimized(java.util.function.Supplier)}
	 * rather than by calling {@link io.almostrealism.relation.Producer#into(Object)}
	 * directly. Isolation is only consulted during optimization, so an unoptimized
	 * consumer embeds the whole-collection peak reduction at every element and the
	 * expression depth grows with the length of the buffer, exceeding
	 * {@code ScopeSettings.maxDepth} once the audio is long enough. Deciding where
	 * to split belongs to the process tree, not to this method.</p>
	 *
	 * <p>This is the last step that runs before the audio buffer is handed to the
	 * {@link WaveDetails}, so a subclass may override it to post-process the audio in
	 * place. If it throws, {@link #convert(WaveDetails)} releases the buffer.</p>
	 *
	 * @param audio the audio to normalize in place
	 */
	protected void normalizeAudio(PackedCollection audio) {
		Evaluable scale = Process.optimized(scaleToPeak(cp(audio), 1e-6, 0.9)).get();
		scale.into(audio.traverseEach()).evaluate();
	}
}
