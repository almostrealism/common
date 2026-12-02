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
 *   <li>For each frequency frame, extract magnitude values</li>
 *   <li>Generate random phase to create complex spectrum</li>
 *   <li>Ensure conjugate symmetry for real-valued output</li>
 *   <li>Apply IFFT to get time-domain frame</li>
 *   <li>Apply Hann window and overlap-add to output</li>
 * </ol>
 *
 * <p>Random phase is used because the drawing only captures magnitude
 * information. While this produces imperfect audio reconstruction, it's
 * sufficient for autoencoder feature extraction used in generation.</p>
 *
 * @see WaveDetails
 * @see FourierTransform
 */
public class FrequencyToAudioConverter implements TemporalFeatures, ConsoleFeatures {

	/** Random number generator used for phase initialization during synthesis. */
	private final Random random;

	/**
	 * Creates a converter with a new random seed.
	 */
	public FrequencyToAudioConverter() {
		this(new Random());
	}

	/**
	 * Creates a converter with the specified random generator.
	 *
	 * @param random random generator for phase estimation
	 */
	public FrequencyToAudioConverter(Random random) {
		this.random = random;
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
	 * <p>The transient buffers used for synthesis are released in a {@code finally} block,
	 * so a failure part-way through (allocation, kernel compilation, or evaluation) does not
	 * strand their native allocations. The returned audio buffer stored in {@code details}
	 * is not among them and survives a successful conversion.</p>
	 *
	 * @param details the WaveDetails to convert
	 * @throws IllegalArgumentException if required frequency data is missing, the declared
	 *                                  channel count is negative, or the data size does not
	 *                                  match the declared channels, frames and bins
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

		// FFT size is 2x frequency bins for real signals
		int fftSize = freqBins * 2;

		// Hop size between frames
		int hopSize = (int) (sampleRate / freqSampleRate);

		// Output length
		int outputLength = details.getFrameCount();
		if (outputLength <= 0) {
			outputLength = (int) (freqFrames * sampleRate / freqSampleRate);
			details.setFrameCount(outputLength);
		}

		// Accumulator long enough that every frame contributes a full window
		int accumulatedLength = Math.max(outputLength, (freqFrames - 1) * hopSize + fftSize);

		PackedCollection accumulated = null;
		PackedCollection window = null;
		PackedCollection spectra = null;
		PackedCollection frameSpectrum = null;
		PackedCollection transformed = null;
		PackedCollection frameSamples = null;
		PackedCollection segment = null;

		try {
			accumulated = new PackedCollection(accumulatedLength);
			window = createHannWindow(fftSize);
			spectra = createComplexSpectra(freqData, freqChannels, freqFrames, freqBins);
			frameSpectrum = new PackedCollection(shape(fftSize, 2));

			// Fixed-position buffers for the inverse transform, so one compiled operation serves every frame
			transformed = new PackedCollection(shape(fftSize, 2));
			frameSamples = new PackedCollection(fftSize);
			Evaluable inverse = new FourierTransform(1, fftSize, true, cp(frameSpectrum)).get().into(transformed);
			Evaluable realPart = realPart(transformed, fftSize).into(frameSamples.traverseEach());

			// Fixed-position buffer for the overlap-add, for the same reason
			segment = new PackedCollection(fftSize);
			Evaluable windowedAdd = cp(segment)
					.add(cp(frameSamples).multiply(cp(window)))
					.into(segment.traverseEach());

			for (int frame = 0; frame < freqFrames; frame++) {
				frameSpectrum.setFrom(0, spectra.range(shape(fftSize * 2), frame * fftSize * 2));
				inverse.evaluate();
				realPart.evaluate();

				int startSample = frame * hopSize;
				segment.setFrom(accumulated, startSample, fftSize);
				windowedAdd.evaluate();
				accumulated.setFrom(startSample, segment);
			}

			PackedCollection output = new PackedCollection(outputLength);
			output.setFrom(accumulated, 0, outputLength);

			normalizeAudio(output);

			details.setData(output);
			details.setChannelCount(1);

			log("Converted " + freqFrames + " frames to " + outputLength + " samples");
		} finally {
			List<Runnable> releases = new ArrayList<>();
			for (PackedCollection buffer : new PackedCollection[] {
					accumulated, window, spectra, frameSpectrum, transformed, frameSamples, segment }) {
				if (buffer != null) releases.add(buffer::destroy);
			}
			Destroyable.releaseAll(releases);
		}
	}

	/**
	 * Creates the complex spectrum of every frame, with random phase.
	 *
	 * <p>For real-valued output, each spectrum must be conjugate symmetric:
	 * X[N-k] = conj(X[k]). Random phase is assigned to the positive frequencies
	 * and {@link #conjugateSymmetric(io.almostrealism.relation.Producer)} mirrors
	 * them into the negative frequencies. The DC bin of each frame is given zero
	 * phase, so that it stays real as conjugate symmetry requires.</p>
	 *
	 * <p>Every frame is built by the same computation rather than one at a time:
	 * the phase draw, the polar to rectangular conversion and the symmetric
	 * extension do not depend on each other across frames, and running them once
	 * for the whole sequence avoids paying for a separate evaluation per frame.</p>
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
	 * @return the spectra, shaped (frames, 2 * bins, 2), each in interleaved
	 *         format [re0, im0, re1, im1, ...]
	 */
	private PackedCollection createComplexSpectra(PackedCollection freqData, int channels, int frames, int bins) {
		// Zero phase for the DC bin of each frame, random phase elsewhere. The draw
		// is realized once, so the real and imaginary parts describe the same angle.
		PackedCollection angle = rand(shape(frames, bins), random)
				.multiply(2 * Math.PI)
				.multiply(greaterThan(integers(0, frames * bins).mod((double) bins),
						c(0.5), c(1.0), c(0.0)).reshape(shape(frames, bins)))
				.evaluate();

		CollectionProducer magnitude = channels == 1 ? cp(freqData).reshape(shape(frames, bins, 1)) :
				cp(freqData).reshape(shape(channels, frames * bins)).permute(1, 0)
						.sum(1).divide(channels).reshape(shape(frames, bins, 1));
		CollectionProducer phase = cp(angle).reshape(shape(frames, bins, 1));

		CollectionProducer half = concat(2,
				magnitude.multiply(cos(phase)),
				magnitude.multiply(sin(phase)));

		PackedCollection spectra = conjugateSymmetric(half).evaluate();
		angle.destroy();
		return spectra;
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
	 */
	private void normalizeAudio(PackedCollection audio) {
		Evaluable scale = Process.optimized(scaleToPeak(cp(audio), 1e-6, 0.9)).get();
		scale.into(audio.traverseEach()).evaluate();
	}
}
