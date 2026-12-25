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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.FrequencyToAudioConverter;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.computations.WindowComputation;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Random;

/**
 * Verifies that {@link FrequencyToAudioConverter} reconstructs audio with the
 * properties its stages are responsible for: the requested number of frames, a
 * signal that is actually present, and amplitude held inside the headroom the
 * normalization stage is supposed to leave.
 */
public class FrequencyToAudioConverterTest extends TestSuiteBase {
	/** Frequency bins per analysis frame. */
	private static final int BINS = 16;

	/**
	 * Number of analysis frames in the synthetic input.
	 *
	 * <p>Chosen so the reconstruction is long enough to exercise normalization at a
	 * realistic length. A short buffer will compile a peak reduction that has been
	 * inlined per element, and so would not detect that regression.</p>
	 */
	private static final int FRAMES = 256;

	/** Sample rate of the reconstructed audio. */
	private static final int SAMPLE_RATE = 8000;

	/** Rate at which analysis frames occur. */
	private static final double FREQ_SAMPLE_RATE = 500.0;

	/**
	 * Frequency bins per frame in the non-constant-overlap fixture.
	 *
	 * <p>This second fixture uses a window/hop pair that does NOT give a constant
	 * overlap-add: 256 bins at 44100 Hz, 100 frames/s, is a 512-point transform at a
	 * 441-sample hop. The periodic Hann window sum dips between frames, so it exposes a
	 * missing weighted overlap-add, which the BINS/SAMPLE_RATE/FREQ_SAMPLE_RATE fixture
	 * (a half-window hop, already constant overlap-add) cannot.</p>
	 */
	private static final int STEADY_BINS = 256;

	/** Sample rate of the non-constant-overlap fixture, as the drawing canvas uses. */
	private static final int STEADY_SAMPLE_RATE = 44100;

	/** Frame rate of the non-constant-overlap fixture, as the drawing canvas uses. */
	private static final double STEADY_FREQ_SAMPLE_RATE = 100.0;

	/** Frames in the non-constant-overlap fixture: about two seconds. */
	private static final int STEADY_FRAMES = 200;

	/** Transform size of the non-constant-overlap fixture, {@code 2 * STEADY_BINS}. */
	private static final int STEADY_FFT = 2 * STEADY_BINS;

	/** Hop of the non-constant-overlap fixture, {@code STEADY_SAMPLE_RATE / STEADY_FREQ_SAMPLE_RATE}. */
	private static final int STEADY_HOP = (int) (STEADY_SAMPLE_RATE / STEADY_FREQ_SAMPLE_RATE);

	/**
	 * Builds frequency data with energy concentrated in one bin.
	 *
	 * @return the details to convert
	 */
	private WaveDetails tonalDetails() {
		PackedCollection freqData = new PackedCollection(shape(FRAMES, BINS));

		for (int f = 0; f < FRAMES; f++) {
			freqData.setMem(f * BINS + 3, 1.0);
		}

		WaveDetails details = new WaveDetails("tone", SAMPLE_RATE);
		details.setFreqData(freqData);
		details.setFreqBinCount(BINS);
		details.setFreqFrameCount(FRAMES);
		details.setFreqSampleRate(FREQ_SAMPLE_RATE);
		details.setSampleRate(SAMPLE_RATE);
		return details;
	}

	/**
	 * The converted audio should fill the expected number of frames, carry
	 * signal, and stay within the normalization headroom.
	 */
	@Test(timeout = 120000)
	public void convertProducesNormalizedAudio() {
		WaveDetails details = tonalDetails();
		new FrequencyToAudioConverter(new Random(1234)).convert(details);

		PackedCollection audio = details.getData();
		Assert.assertNotNull("Converter produced no audio", audio);

		int expected = (int) (FRAMES * SAMPLE_RATE / FREQ_SAMPLE_RATE);
		Assert.assertEquals(expected, details.getFrameCount());
		Assert.assertEquals(expected, audio.getMemLength());

		assertAllFinite("Audio contains a non-finite sample", audio);

		double peak = max(cp(audio).abs()).evaluate().toDouble(0);

		assertTrue("Converted audio is silent", peak > 1e-6);
		assertTrue("Normalization left no headroom: peak was " + peak, peak <= 0.9 + 1e-4);
		Assert.assertEquals("Normalization should scale the peak to the headroom",
				0.9, peak, 1e-3);
	}

	/**
	 * Energy placed in a single frequency bin must come out at that bin's frequency.
	 * Each transform frame spans {@code 2 * BINS} samples, so bin 3 completes three
	 * cycles per frame. Measuring the energy at that frequency and at an unrelated
	 * bin over every frame-length block of the output distinguishes the real part of
	 * the inverse transform from any other column of its output, which would carry
	 * the same normalized peak but not the requested tone.
	 */
	@Test(timeout = 120000)
	public void convertedAudioCarriesTheRequestedTone() {
		WaveDetails details = tonalDetails();
		new FrequencyToAudioConverter(new Random(1234)).convert(details);

		double[] audio = details.getData().toArray(0, details.getData().getMemLength());
		double toneEnergy = blockEnergy(audio, 3);
		double offToneEnergy = blockEnergy(audio, 7);

		assertTrue("No energy at the requested tone", toneEnergy > 1e-3);
		assertTrue("Tone energy " + toneEnergy + " does not dominate off-tone energy " + offToneEnergy,
				toneEnergy > 20 * offToneEnergy);
	}

	/**
	 * Sums, over every transform-frame-length block of the signal, the squared
	 * magnitude of the block's discrete Fourier coefficient at the given bin.
	 *
	 * @param signal the samples to measure
	 * @param bin    the bin, in cycles per block
	 * @return the total energy at that bin
	 */
	private static double blockEnergy(double[] signal, int bin) {
		int block = 2 * BINS;
		double energy = 0.0;

		for (int start = 0; start + block <= signal.length; start += block) {
			double re = 0.0;
			double im = 0.0;

			for (int n = 0; n < block; n++) {
				double angle = 2 * Math.PI * bin * n / block;
				re += signal[start + n] * Math.cos(angle);
				im -= signal[start + n] * Math.sin(angle);
			}

			energy += re * re + im * im;
		}

		return energy;
	}

	/**
	 * Conversion must reject details that carry no frequency data rather than
	 * dereferencing a missing spectrum.
	 */
	@Test(timeout = 120000)
	public void missingFrequencyDataIsRejected() {
		WaveDetails details = new WaveDetails("empty", SAMPLE_RATE);
		details.setFreqBinCount(BINS);
		details.setFreqFrameCount(FRAMES);
		details.setFreqSampleRate(FREQ_SAMPLE_RATE);
		details.setSampleRate(SAMPLE_RATE);

		assertConvertRejects(details);
		Assert.assertNull("No audio should be produced for missing frequency data", details.getData());
	}

	/**
	 * Non-positive frequency dimensions describe no spectrum and must be rejected
	 * before any synthesis buffer is allocated.
	 */
	@Test(timeout = 120000)
	public void invalidFrequencyDimensionsAreRejected() {
		WaveDetails details = tonalDetails();
		details.setFreqFrameCount(0);

		assertConvertRejects(details);
		Assert.assertNull("No audio should be produced for invalid dimensions", details.getData());
	}

	/**
	 * Asserts that converting the given details raises {@link IllegalArgumentException}.
	 *
	 * @param details the details expected to be rejected
	 */
	private void assertConvertRejects(WaveDetails details) {
		try {
			new FrequencyToAudioConverter(new Random(1234)).convert(details);
			Assert.fail("Conversion should have been rejected");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * Stereo frequency data, laid out as (channels, frames, bins, 1) the way
	 * {@code WaveDetailsFactory} stores the analysis of a stereo file, must convert
	 * to the same mono audio as a single channel holding the average magnitudes.
	 */
	@Test(timeout = 120000)
	public void stereoFrequencyDataMatchesItsMonoAverage() {
		WaveDetails mono = tonalDetails();

		PackedCollection stereoData = new PackedCollection(shape(2, FRAMES, BINS, 1));
		for (int f = 0; f < FRAMES; f++) {
			stereoData.setMem(f * BINS + 3, 0.5);
			stereoData.setMem((FRAMES + f) * BINS + 3, 1.5);
		}

		WaveDetails stereo = tonalDetails();
		stereo.setFreqData(stereoData);
		stereo.setFreqChannelCount(2);

		new FrequencyToAudioConverter(new Random(1234)).convert(mono);
		new FrequencyToAudioConverter(new Random(1234)).convert(stereo);

		Assert.assertEquals(1, stereo.getChannelCount());
		Assert.assertEquals(mono.getData().getMemLength(), stereo.getData().getMemLength());
		Assert.assertEquals("Stereo input should reconstruct the average of its channels",
				0.0, largestDeviation(mono.getData(), stereo.getData()), 1e-6);
	}

	/**
	 * Frequency data whose size does not match the declared channels, frames
	 * and bins must be rejected with a message naming the mismatch.
	 */
	@Test(timeout = 120000)
	public void mismatchedChannelCountIsRejected() {
		WaveDetails details = tonalDetails();
		details.setFreqChannelCount(2);

		try {
			new FrequencyToAudioConverter(new Random(1234)).convert(details);
			Assert.fail("Frequency data smaller than the declared channels was accepted");
		} catch (IllegalArgumentException e) {
			assertTrue("Unexpected message: " + e.getMessage(),
					e.getMessage().contains("2 channels"));
		}
	}

	/**
	 * A negative declared channel count is malformed metadata and must be rejected
	 * rather than silently treated as a single channel.
	 */
	@Test(timeout = 120000)
	public void negativeChannelCountIsRejected() {
		WaveDetails details = tonalDetails();
		details.setFreqChannelCount(-1);

		try {
			new FrequencyToAudioConverter(new Random(1234)).convert(details);
			Assert.fail("Negative declared channel count was accepted");
		} catch (IllegalArgumentException e) {
			assertTrue("Unexpected message: " + e.getMessage(),
					e.getMessage().contains("negative"));
		}
	}

	/**
	 * Frequency data that is entirely zero should stay silent rather than being
	 * scaled by a division that has no meaningful peak to divide by.
	 */
	@Test(timeout = 120000)
	public void silentInputStaysSilent() {
		WaveDetails details = tonalDetails();
		details.getFreqData().clear();

		new FrequencyToAudioConverter(new Random(1234)).convert(details);

		assertAllFinite("Silent input produced a non-finite sample", details.getData());

		Assert.assertEquals("Silent input must stay silent",
				0.0, largestDeviation(0.0, details.getData()), 1e-9);
	}

	// ---- weighted overlap-add and phase-coherent synthesis -----------------------------

	/**
	 * Builds a fixture over {@link #STEADY_BINS} bins with the given bins held at unit
	 * magnitude for every one of {@code frames} frames.
	 *
	 * @param frames number of frames to hold the magnitude
	 * @param bins   the bins to hold
	 * @return the details to convert
	 */
	private WaveDetails steadyDetails(int frames, int... bins) {
		return bandDetails(frames, 0, frames - 1, bins);
	}

	/**
	 * Builds a fixture over {@link #STEADY_BINS} bins with the given bins held at unit
	 * magnitude for frames {@code firstFrame} through {@code lastFrame} inclusive, and
	 * silent elsewhere.
	 *
	 * @param frames     total number of frames
	 * @param firstFrame first frame the band is drawn in
	 * @param lastFrame  last frame the band is drawn in
	 * @param bins       the bins to hold within the drawn span
	 * @return the details to convert
	 */
	private WaveDetails bandDetails(int frames, int firstFrame, int lastFrame, int... bins) {
		CollectionProducer index = integers(0, frames * STEADY_BINS);
		CollectionProducer bin = index.mod(STEADY_BINS);
		CollectionProducer frame = index.subtract(bin).divide(STEADY_BINS);

		CollectionProducer inSpan = greaterThanOrEqual(frame, c(firstFrame))
				.multiply(lessThanOrEqual(frame, c(lastFrame)));
		CollectionProducer inBins = equals(bin, c(bins[0]));
		for (int i = 1; i < bins.length; i++) {
			inBins = inBins.add(equals(bin, c(bins[i])));
		}

		PackedCollection freqData = inSpan.multiply(inBins).evaluate()
				.reshape(shape(frames, STEADY_BINS));

		WaveDetails details = new WaveDetails("steady", STEADY_SAMPLE_RATE);
		details.setFreqData(freqData);
		details.setFreqBinCount(STEADY_BINS);
		details.setFreqFrameCount(frames);
		details.setFreqSampleRate(STEADY_FREQ_SAMPLE_RATE);
		details.setSampleRate(STEADY_SAMPLE_RATE);
		return details;
	}

	/**
	 * Asserts that the signal's envelope is flat: its RMS, measured over
	 * {@code block}-sample windows stepped by {@code step}, varies across the interior
	 * (one transform skipped at each edge, where the overlap-add necessarily ramps) by
	 * less than {@code maxDb} dB.
	 *
	 * @param audio the samples to measure
	 * @param block the length of each RMS window
	 * @param step  the step between RMS windows
	 * @param maxDb the largest permitted ripple, in dB
	 */
	private void assertFlatEnvelope(double[] audio, int block, int step, double maxDb) {
		double min = Double.POSITIVE_INFINITY;
		double max = 0.0;

		for (int start = STEADY_FFT; start + block <= audio.length - STEADY_FFT; start += step) {
			double sum = 0.0;
			for (int n = 0; n < block; n++) sum += audio[start + n] * audio[start + n];
			double rms = Math.sqrt(sum / block);
			min = Math.min(min, rms);
			max = Math.max(max, rms);
		}

		double ripple = 20 * Math.log10(max / min);
		log(String.format("Envelope ripple %.3f dB (min %.4g, max %.4g)", ripple, min, max));
		Assert.assertTrue("Envelope ripple " + String.format("%.3f", ripple) + " dB exceeds " +
				maxDb + " dB", ripple < maxDb);
	}

	/**
	 * A single bin held for every frame must synthesize a steady tone. The period
	 * {@code STEADY_FFT / 32 = 16} divides the transform, so the per-cycle RMS of a pure
	 * tone is constant; any ripple is the overlap-add envelope dipping between frames or
	 * the phase being re-randomized per frame. Before the fix this fixture rippled about
	 * 33 dB.
	 */
	@Test(timeout = 120000)
	public void constantToneHasFlatEnvelope() {
		WaveDetails details = steadyDetails(STEADY_FRAMES, 32);
		new FrequencyToAudioConverter(new Random(1234)).convert(details);

		double[] audio = details.getData().toArray(0, details.getData().getMemLength());
		assertAllFinite("Audio contains a non-finite sample", details.getData());
		assertFlatEnvelope(audio, 16, 16, 1.0);
	}

	/**
	 * A band of four adjacent bins held for every frame must synthesize with a flat
	 * envelope. The coherent output repeats every {@code STEADY_FFT} samples, so any
	 * window of that length has the same RMS; a dip between frames would show up as
	 * ripple across the stepped windows. Before the fix this fixture rippled about 12 dB.
	 */
	@Test(timeout = 120000)
	public void constantBandHasFlatEnvelope() {
		WaveDetails details = steadyDetails(STEADY_FRAMES, 10, 11, 12, 13);
		new FrequencyToAudioConverter(new Random(1234)).convert(details);

		double[] audio = details.getData().toArray(0, details.getData().getMemLength());
		assertAllFinite("Audio contains a non-finite sample", details.getData());
		assertFlatEnvelope(audio, STEADY_FFT, 64, 1.0);
	}

	/**
	 * The transform only grows when the hop would otherwise leave gaps: below the hop it
	 * doubles until it exceeds it, and it never passes
	 * {@link FrequencyToAudioConverter#MAX_FFT_SIZE}.
	 */
	@Test(timeout = 10000)
	public void synthesisSizeOverlapsTheHop() {
		Assert.assertEquals(STEADY_FFT, FrequencyToAudioConverter.synthesisSize(STEADY_FFT, STEADY_HOP));
		Assert.assertEquals(4 * STEADY_FFT, FrequencyToAudioConverter.synthesisSize(STEADY_FFT, 2 * STEADY_FFT));
		Assert.assertEquals(16384, FrequencyToAudioConverter.synthesisSize(64, 8192));
		Assert.assertEquals(FrequencyToAudioConverter.MAX_FFT_SIZE,
				FrequencyToAudioConverter.synthesisSize(64, 4 * FrequencyToAudioConverter.MAX_FFT_SIZE));
	}

	/**
	 * At a hop of twice the source transform size, a transform of {@code 2 * bins} would
	 * leave most of each hop uncovered. The converter must enlarge the transform instead,
	 * so the held band carries through every block of the output with no silent gap.
	 */
	@Test(timeout = 120000)
	public void hopBeyondSourceTransformLeavesNoGaps() {
		int hop = 2 * STEADY_FFT;
		int frames = 20;
		WaveDetails details = steadyDetails(frames, 32);
		details.setFreqSampleRate((double) STEADY_SAMPLE_RATE / hop);
		new FrequencyToAudioConverter(new Random(1234)).convert(details);

		Assert.assertEquals(frames * hop, details.getData().getMemLength());
		assertNoSilentBlock(details.getData(), STEADY_FFT / 4);
	}

	/**
	 * A hop at or above {@link FrequencyToAudioConverter#MAX_FFT_SIZE} cannot be overlapped,
	 * so the output is gapped. The weighted overlap-add divides a zero numerator by the
	 * floored zero window sum at the samples no window covers, so they must come out exactly
	 * silent (and finite, never not-a-number), while the samples each window does cover
	 * still carry the held band.
	 */
	@Test(timeout = 240000)
	public void hopBeyondLargestTransformSilencesUncoveredSamples() {
		int fft = FrequencyToAudioConverter.MAX_FFT_SIZE;
		int hop = 2 * fft;
		int frames = 3;
		WaveDetails details = steadyDetails(frames, 32);
		details.setFreqSampleRate((double) STEADY_SAMPLE_RATE / hop);
		new FrequencyToAudioConverter(new Random(1234)).convert(details);

		double[] audio = details.getData().toArray(0, details.getData().getMemLength());
		assertAllFinite("Audio contains a non-finite sample", details.getData());
		Assert.assertEquals(frames * hop, audio.length);

		for (int t = 0; t < frames; t++) {
			int start = t * hop;
			Assert.assertEquals("First sample of frame " + t + " is under a zero window",
					0.0, audio[start], 0.0);

			for (int n = start + fft; n < start + hop; n++) {
				Assert.assertEquals("Uncovered sample " + n + " must be silent", 0.0, audio[n], 0.0);
			}

			double sum = 0.0;
			for (int n = start + fft / 4; n < start + 3 * fft / 4; n++) {
				sum += audio[n] * audio[n];
			}

			Assert.assertTrue("Frame " + t + " lost its band where the window covers it",
					Math.sqrt(sum / (fft / 2)) > 0.01);
		}
	}

	/**
	 * Frequency data produced by {@link WaveDetailsFactory} at its default bins and window
	 * must reconstruct with full overlap. The factory measures each frame over a stride of
	 * several thousand samples (8192 at 44.1 kHz with the defaults) but only
	 * {@link WaveDetailsFactory#defaultBins} bins, so a transform of {@code 2 * bins} would
	 * cover 64 samples of every 8192 and leave the rest silent. Here a tone is analysed by the
	 * factory, its audio is discarded, and the frequency-only details go back through
	 * {@link WaveDetailsFactory#forExisting(WaveDetails)}, the path spatial drawings take.
	 */
	@Test(timeout = 240000)
	public void factoryDefaultAnalysisReconstructsWithoutGaps() {
		int sampleRate = 44100;
		int frames = 2 * sampleRate;
		WaveDetails analysed = new WaveDetails("analysed", sampleRate);
		analysed.setChannelCount(1);
		analysed.setFrameCount(frames);
		analysed.setData(sin(integers(0, frames).multiply(2 * Math.PI * 440.0 / sampleRate))
				.reshape(shape(1, frames)).evaluate());

		WaveDetailsFactory factory = new WaveDetailsFactory(sampleRate);
		factory.forExisting(analysed);

		int hop = (int) (analysed.getSampleRate() / analysed.getFreqSampleRate());
		int sourceSize = 2 * analysed.getFreqBinCount();
		log("Factory defaults: hop " + hop + ", source transform " + sourceSize +
				", synthesis transform " + FrequencyToAudioConverter.synthesisSize(sourceSize, hop));
		Assert.assertEquals(WaveDetailsFactory.defaultBins, analysed.getFreqBinCount());
		Assert.assertTrue("The fixture must exercise a hop beyond the source transform",
				hop >= sourceSize);

		WaveDetails drawing = new WaveDetails("frequency-only", sampleRate);
		drawing.setFreqData(analysed.getFreqData());
		drawing.setFreqChannelCount(analysed.getFreqChannelCount());
		drawing.setFreqBinCount(analysed.getFreqBinCount());
		drawing.setFreqFrameCount(analysed.getFreqFrameCount());
		drawing.setFreqSampleRate(analysed.getFreqSampleRate());
		factory.forExisting(drawing);

		Assert.assertNotNull("The frequency-only path produced no audio", drawing.getData());
		Assert.assertEquals(drawing.getFreqFrameCount() * hop, drawing.getData().getMemLength());
		assertNoSilentBlock(drawing.getData(), 256);
	}

	/**
	 * Asserts that the audio is finite and that every {@code block}-sample block carries
	 * at least a hundredth of the whole signal's RMS, so no stretch of it is a silent gap.
	 *
	 * @param data  the audio to check
	 * @param block the length of each block
	 */
	private void assertNoSilentBlock(PackedCollection data, int block) {
		assertAllFinite("Audio contains a non-finite sample", data);
		double[] audio = data.toArray(0, data.getMemLength());

		double total = 0.0;
		for (double sample : audio) total += sample * sample;
		double rms = Math.sqrt(total / audio.length);

		for (int start = 0; start + block <= audio.length; start += block) {
			double sum = 0.0;
			for (int n = start; n < start + block; n++) sum += audio[n] * audio[n];
			double blockRms = Math.sqrt(sum / block);
			Assert.assertTrue("Block at sample " + start + " is silent (RMS " + blockRms +
					" against " + rms + " overall)", blockRms > 0.01 * rms);
		}
	}

	/**
	 * A band drawn only in the middle frames must keep its energy in the drawn bins and
	 * the drawn span, and the audio before the span must be silent: the weighted
	 * overlap-add must not spread a band's energy backwards in time.
	 */
	@Test(timeout = 120000)
	public void bandEnergyStaysInItsBinsAndSpan() {
		int firstFrame = 50;
		int lastFrame = 149;
		int lowBin = 10;
		int highBin = 13;

		WaveDetails details = bandDetails(STEADY_FRAMES, firstFrame, lastFrame, 10, 11, 12, 13);
		new FrequencyToAudioConverter(new Random(1234)).convert(details);

		double[] audio = details.getData().toArray(0, details.getData().getMemLength());
		assertAllFinite("Audio contains a non-finite sample", details.getData());

		int window = 2048;
		int hop = window / 2;
		int frames = (audio.length - window) / hop + 1;

		double[] spectra = stft(window, hop, WindowComputation.Type.HANN_PERIODIC,
				cp(details.getData()), frames).evaluate().toArray();

		// Band widened by one bin on each side; span widened by half an analysis window.
		double lowHz = (lowBin - 1) * STEADY_SAMPLE_RATE / (double) STEADY_FFT;
		double highHz = (highBin + 2) * STEADY_SAMPLE_RATE / (double) STEADY_FFT;
		double startSeconds = firstFrame * STEADY_HOP / (double) STEADY_SAMPLE_RATE;
		double endSeconds = (lastFrame * STEADY_HOP + STEADY_FFT) / (double) STEADY_SAMPLE_RATE;
		double margin = (window / 2.0) / STEADY_SAMPLE_RATE;

		double inSpan = 0.0;
		double inBand = 0.0;
		double inBoth = 0.0;
		for (int f = 0; f < frames; f++) {
			double seconds = (f * hop + window / 2.0) / STEADY_SAMPLE_RATE;
			boolean span = seconds >= startSeconds - margin && seconds <= endSeconds + margin;
			for (int k = 1; k < window / 2; k++) {
				int index = 2 * (f * window + k);
				double re = spectra[index];
				double im = spectra[index + 1];
				double power = re * re + im * im;
				double hz = k * STEADY_SAMPLE_RATE / (double) window;
				boolean band = hz >= lowHz && hz <= highHz;
				if (span) inSpan += power;
				if (band) inBand += power;
				if (span && band) inBoth += power;
			}
		}

		log(String.format("%.3f of the span's energy in band, %.3f of the band's energy in span",
				inBoth / inSpan, inBoth / inBand));
		Assert.assertTrue("Only " + (inBoth / inSpan) + " of the span's energy is in the drawn band",
				inBoth >= 0.95 * inSpan);
		Assert.assertTrue("Only " + (inBoth / inBand) + " of the drawn band's energy is in the span",
				inBoth >= 0.95 * inBand);

		// The audio before the first drawn frame must be silent.
		int spanStart = firstFrame * STEADY_HOP;
		double before = 0.0;
		double total = 0.0;
		for (int n = 0; n < audio.length; n++) {
			double sq = audio[n] * audio[n];
			total += sq;
			if (n < spanStart) before += sq;
		}
		Assert.assertTrue("Energy before the drawn span (" + before + ") is not silent",
				before < 1e-9 * total);
	}

	/**
	 * The same seed must reproduce the same audio, and the no-argument constructor must
	 * be deterministic too: coherent synthesis makes the output a pure function of the
	 * magnitudes and the seed, so the no-argument converter's fixed default seed makes
	 * the same input always synthesize the same audio.
	 */
	@Test(timeout = 120000)
	public void sameSeedReproducesOutput() {
		WaveDetails seededA = steadyDetails(STEADY_FRAMES, 10, 11, 12, 13);
		WaveDetails seededB = steadyDetails(STEADY_FRAMES, 10, 11, 12, 13);
		new FrequencyToAudioConverter(new Random(1234)).convert(seededA);
		new FrequencyToAudioConverter(new Random(1234)).convert(seededB);
		Assert.assertEquals("The same seed must reproduce the same audio",
				0.0, largestDeviation(seededA.getData(), seededB.getData()), 1e-9);

		WaveDetails defaultA = steadyDetails(STEADY_FRAMES, 10, 11, 12, 13);
		WaveDetails defaultB = steadyDetails(STEADY_FRAMES, 10, 11, 12, 13);
		new FrequencyToAudioConverter().convert(defaultA);
		new FrequencyToAudioConverter().convert(defaultB);
		Assert.assertEquals("The no-argument constructor must be deterministic",
				0.0, largestDeviation(defaultA.getData(), defaultB.getData()), 1e-9);

		// The default seed applies to every conversion, not only to a new instance.
		FrequencyToAudioConverter reused = new FrequencyToAudioConverter();
		WaveDetails reusedA = steadyDetails(STEADY_FRAMES, 10, 11, 12, 13);
		WaveDetails reusedB = steadyDetails(STEADY_FRAMES, 10, 11, 12, 13);
		reused.convert(reusedA);
		reused.convert(reusedB);
		Assert.assertEquals("A reused no-argument converter must be deterministic",
				0.0, largestDeviation(reusedA.getData(), reusedB.getData()), 1e-9);
		Assert.assertEquals("A reused no-argument converter must match a new one",
				0.0, largestDeviation(defaultA.getData(), reusedB.getData()), 1e-9);
	}

	/**
	 * A transform larger than {@link FrequencyToAudioConverter#MAX_FFT_SIZE} cannot have
	 * its phase advance computed exactly in a single-precision kernel, so it must be
	 * rejected before any synthesis buffer is allocated.
	 */
	@Test(timeout = 120000)
	public void oversizedTransformIsRejected() {
		int bins = FrequencyToAudioConverter.MAX_FFT_SIZE / 2 + 1;
		WaveDetails details = new WaveDetails("oversized", SAMPLE_RATE);
		details.setFreqData(new PackedCollection(shape(1, bins)));
		details.setFreqBinCount(bins);
		details.setFreqFrameCount(1);
		details.setFreqSampleRate(FREQ_SAMPLE_RATE);
		details.setSampleRate(SAMPLE_RATE);

		assertConvertRejects(details);
		Assert.assertNull("No audio should be produced for an oversized transform", details.getData());
	}

	/**
	 * If a step fails after the audio buffer has been allocated but before it is handed
	 * to the {@link WaveDetails}, the conversion must release that buffer rather than
	 * strand its native allocation. The failure is forced in the normalization step,
	 * after the overlap-added output has already been written into the buffer.
	 */
	@Test(timeout = 120000)
	public void failureAfterOutputAllocationReleasesIt() {
		PackedCollection[] allocated = new PackedCollection[1];
		FrequencyToAudioConverter failing = new FrequencyToAudioConverter(new Random(1234)) {
			@Override
			protected void normalizeAudio(PackedCollection audio) {
				allocated[0] = audio;
				throw new IllegalStateException("Forced failure after output allocation");
			}
		};

		WaveDetails details = tonalDetails();
		try {
			failing.convert(details);
			Assert.fail("The forced failure was not propagated");
		} catch (IllegalStateException expected) {
			// expected
		}

		Assert.assertNotNull("The failure was not reached after the output was allocated", allocated[0]);
		Assert.assertTrue("The output buffer was stranded by the failure", allocated[0].isDestroyed());
		Assert.assertNull("No audio should be stored after a failure", details.getData());
	}

	/**
	 * The per-frame phase advance needs {@code t mod N} for every frame {@code t}. On a
	 * single-precision kernel, a frame number beyond {@code 2^24} cannot be held exactly,
	 * so the residues must be produced without ever forming it. Past that limit, and
	 * across a final partial cycle (the frame count is not a multiple of {@code N}), each
	 * residue must still be exactly {@code t mod N}.
	 */
	@Test(timeout = 240000)
	public void frameResiduesStayExactPastSinglePrecisionLimit() {
		int n = STEADY_FFT;
		int frames = (1 << 24) + 7;
		Assert.assertNotEquals("The fixture must end in a partial cycle", 0, frames % n);

		PackedCollection residues = new FrequencyToAudioConverter().frameResidues(frames, n).evaluate();
		try {
			Assert.assertEquals(frames, residues.getMemLength());
			assertResidues(residues, 0, 2 * n, n);
			assertResidues(residues, (1 << 24) - 2 * n, frames - ((1 << 24) - 2 * n), n);
		} finally {
			residues.destroy();
		}
	}

	/**
	 * A frame count below one would describe an empty or negative shape, so it is
	 * rejected before any producer is built.
	 */
	@Test(timeout = 10000)
	public void frameResiduesRejectsNonPositiveFrames() {
		assertResiduesRejected(0, STEADY_FFT);
		assertResiduesRejected(-1, STEADY_FFT);
	}

	/**
	 * A modulus below one has no residues (and zero would divide by zero), so it is
	 * rejected before any producer is built.
	 */
	@Test(timeout = 10000)
	public void frameResiduesRejectsNonPositiveModulus() {
		assertResiduesRejected(16, 0);
		assertResiduesRejected(16, -4);
	}

	/**
	 * Asserts that {@link FrequencyToAudioConverter#frameResidues(int, int)} rejects the
	 * given arguments with an {@link IllegalArgumentException}.
	 *
	 * @param frames the number of frames
	 * @param n      the modulus
	 */
	private static void assertResiduesRejected(int frames, int n) {
		try {
			new FrequencyToAudioConverter().frameResidues(frames, n);
			Assert.fail("frameResidues(" + frames + ", " + n + ") should have been rejected");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * Asserts that {@code residues[t] == t mod n} for {@code t} in {@code [start, start + count)}.
	 *
	 * @param residues the evaluated residues
	 * @param start    the first frame to check
	 * @param count    the number of frames to check
	 * @param n        the modulus
	 */
	private static void assertResidues(PackedCollection residues, int start, int count, int n) {
		double[] values = residues.toArray(start, count);
		for (int i = 0; i < count; i++) {
			int t = start + i;
			Assert.assertEquals("Residue of frame " + t, t % n, values[i], 0.0);
		}
	}

	/**
	 * The overlap-add must itself reconstruct a held bin at one absolute amplitude, without the
	 * final peak rescale hiding any error in it. With normalisation disabled, bin 32 is converted
	 * at the non-constant-overlap hop of 441 samples and at a 256-sample hop, which is a
	 * constant overlap-add for the 512-point periodic Hann window. Each output must have a flat
	 * envelope, and the two must have the same RMS: an overlap-add that were not normalised by
	 * its window sum would be louder where more frames overlap, and so louder at the shorter hop.
	 */
	@Test(timeout = 240000)
	public void heldToneAmplitudeIsIndependentOfOverlap() {
		double sparseRms = unnormalizedToneRms(STEADY_FREQ_SAMPLE_RATE, STEADY_FRAMES);
		double denseRms = unnormalizedToneRms(STEADY_SAMPLE_RATE / 256.0, 345);

		double differenceDb = 20 * Math.log10(denseRms / sparseRms);
		log(String.format("Unnormalized tone RMS %.6g at hop 441, %.6g at hop 256 (%.4f dB)",
				sparseRms, denseRms, differenceDb));
		Assert.assertTrue("Converted tone is silent", sparseRms > 1e-6);
		Assert.assertEquals("Tone level depends on the overlap", 0.0, differenceDb, 0.05);
	}

	/**
	 * Converts bin 32 held for every frame, at the given frame rate and with normalisation
	 * disabled, asserts that its envelope is flat, and returns the RMS of the interior.
	 *
	 * @param freqSampleRate the frame rate, which sets the hop
	 * @param frames         the number of frames
	 * @return the RMS of the output, one transform in from each end
	 */
	private double unnormalizedToneRms(double freqSampleRate, int frames) {
		WaveDetails details = steadyDetails(frames, 32);
		details.setFreqSampleRate(freqSampleRate);
		new FrequencyToAudioConverter(new Random(1234)) {
			/** Leaves the overlap-added amplitude unscaled, so it can be measured directly. */
			@Override
			protected void normalizeAudio(PackedCollection audio) {
			}
		}.convert(details);

		double[] audio = details.getData().toArray(0, details.getData().getMemLength());
		assertAllFinite("Audio contains a non-finite sample", details.getData());
		assertFlatEnvelope(audio, 16, 16, 0.1);

		double sum = 0.0;
		for (int n = STEADY_FFT; n < audio.length - STEADY_FFT; n++) sum += audio[n] * audio[n];
		return Math.sqrt(sum / (audio.length - 2 * STEADY_FFT));
	}

	/**
	 * A high bin held over a long input must stay coherent: the per-frame phase advance
	 * {@code t*k*hop mod N} is factored so that no intermediate leaves the exact-integer
	 * range of a single-precision kernel. Here {@code t*k*hop} reaches about
	 * {@code 1099 * 128 * 441 ≈ 6.2e7}, well past {@code 2^24}, so a converter that
	 * computed the plain product would corrupt the phase and ripple the envelope. The
	 * period {@code STEADY_FFT / 128 = 4} divides the transform, so a coherent tone's
	 * four-sample RMS is constant.
	 */
	@Test(timeout = 240000)
	@TestDepth(1)
	public void highBinToneStaysCoherentOverLongInput() {
		WaveDetails details = steadyDetails(1100, 128);
		new FrequencyToAudioConverter(new Random(1234)).convert(details);

		double[] audio = details.getData().toArray(0, details.getData().getMemLength());
		assertAllFinite("Audio contains a non-finite sample", details.getData());
		assertFlatEnvelope(audio, 4, 4, 1.0);
	}
}
