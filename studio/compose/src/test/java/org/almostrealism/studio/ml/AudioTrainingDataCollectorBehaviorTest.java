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

package org.almostrealism.studio.ml;

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.audio.DataCollectionConfig;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Tests the in-memory preprocessing steps of {@link AudioTrainingDataCollector} directly,
 * without any audio asset on disk: amplitude normalization, stereo-to-mono conversion,
 * segmentation, Gaussian-noise augmentation, and the graceful handling of unreadable inputs
 * by {@link AudioTrainingDataCollector#collect(List, DataCollectionConfig)}.
 */
public class AudioTrainingDataCollectorBehaviorTest extends TestSuiteBase {
	/** Sample rate used by the in-memory wave data. */
	private static final int SAMPLE_RATE = 10;

	/**
	 * Normalization scales the samples in place so the peak magnitude becomes one, preserving
	 * their signs, and returns the same wave instance.
	 */
	@Test(timeout = 60000)
	public void normalizesAmplitudeInPlace() {
		AudioTrainingDataCollector collector = new AudioTrainingDataCollector();
		WaveData audio = new WaveData(pack(2, -4, 1, 0), SAMPLE_RATE);

		WaveData result = collector.normalizeAmplitude(audio);

		Assert.assertSame(audio, result);
		Assert.assertArrayEquals(new double[] { 0.5, -1.0, 0.25, 0.0 },
				result.getData().toArray(), 1e-5);
	}

	/**
	 * Converting stereo audio to mono averages the two channels into a single mono channel.
	 */
	@Test(timeout = 60000)
	public void convertsStereoToMonoByAveraging() {
		AudioTrainingDataCollector collector = new AudioTrainingDataCollector();
		WaveData stereo = new WaveData(pack(1, 2, 3, 4).reshape(shape(2, 2)), SAMPLE_RATE);

		WaveData mono = collector.convertToMono(stereo);

		Assert.assertEquals(1, mono.getChannelCount());
		Assert.assertEquals(2, mono.getFrameCount());
		Assert.assertArrayEquals(new double[] { 2.0, 3.0 }, mono.getChannelData(0).toArray(), 1e-5);
	}

	/** Every channel counts in the mono result, not only the first two. */
	@Test(timeout = 60000)
	public void monoConversionAveragesEveryChannel() {
		AudioTrainingDataCollector collector = new AudioTrainingDataCollector();
		WaveData audio = new WaveData(pack(1, 2, 3, 4, 8, 12).reshape(shape(3, 2)), SAMPLE_RATE);

		WaveData mono = collector.convertToMono(audio);

		Assert.assertEquals(shape(1, 2), mono.getData().getShape());
		Assert.assertArrayEquals(new double[] { 4.0, 6.0 }, mono.getChannelData(0).toArray(), 1e-5);
	}

	/** Mono audio is returned unchanged by the mono conversion. */
	@Test(timeout = 60000)
	public void monoConversionOfMonoIsIdentity() {
		AudioTrainingDataCollector collector = new AudioTrainingDataCollector();
		WaveData mono = new WaveData(pack(1, 2, 3), SAMPLE_RATE);

		Assert.assertSame(mono, collector.convertToMono(mono));
	}

	/**
	 * Splitting produces one segment of the target length per whole segment, plus a final
	 * shorter segment when the leftover meets the minimum duration.
	 */
	@Test(timeout = 60000)
	public void splitsIntoSegmentsWithTrailingRemainder() {
		AudioTrainingDataCollector collector = new AudioTrainingDataCollector();
		WaveData audio = new WaveData(new PackedCollection(shape(25)), SAMPLE_RATE);
		DataCollectionConfig config = DataCollectionConfig.forTesting()
				.segmentLength(1.0)
				.minDuration(0.5);

		List<PackedCollection> segments = collector.splitIntoSegments(audio, config);

		Assert.assertEquals(3, segments.size());
		Assert.assertEquals(10, segments.get(0).getMemLength());
		Assert.assertEquals(10, segments.get(1).getMemLength());
		Assert.assertEquals(5, segments.get(2).getMemLength());
	}

	/**
	 * A leftover shorter than the minimum duration is dropped, leaving only the whole segments.
	 */
	@Test(timeout = 60000)
	public void splitDropsShortRemainder() {
		AudioTrainingDataCollector collector = new AudioTrainingDataCollector();
		WaveData audio = new WaveData(new PackedCollection(shape(25)), SAMPLE_RATE);
		DataCollectionConfig config = DataCollectionConfig.forTesting()
				.segmentLength(1.0)
				.minDuration(0.6);

		List<PackedCollection> segments = collector.splitIntoSegments(audio, config);

		Assert.assertEquals(2, segments.size());
	}

	/**
	 * Gaussian-noise augmentation produces a same-length segment whose samples are clamped to
	 * {@code [-1, 1]} and which actually differs from the clean input, so a no-op implementation
	 * that returned the input unchanged would not pass.
	 */
	@Test(timeout = 60000)
	public void gaussianNoiseIsClampedToUnitRange() {
		AudioTrainingDataCollector collector = new AudioTrainingDataCollector();
		double[] original = { 0.9, -0.9, 0.5, -0.5, 0.0 };
		PackedCollection segment = pack(0.9, -0.9, 0.5, -0.5, 0.0);

		PackedCollection noisy = collector.addGaussianNoise(segment, 0.5);

		Assert.assertEquals(segment.getMemLength(), noisy.getMemLength());
		double[] noisyData = noisy.toArray();
		boolean anyChanged = false;
		for (int i = 0; i < noisyData.length; i++) {
			double v = noisyData[i];
			Assert.assertTrue("noisy sample " + v + " should be within [-1, 1]",
					v >= -1.0 && v <= 1.0);
			if (Math.abs(v - original[i]) > 1e-6) {
				anyChanged = true;
			}
		}
		Assert.assertTrue("noise augmentation must change at least one sample", anyChanged);
	}

	/**
	 * With noise augmentation enabled, augmenting a segment yields one extra sample whose
	 * target is the clean segment; with it disabled, no samples are produced.
	 */
	@Test(timeout = 60000)
	public void augmentationAddsNoisyPairOnlyWhenEnabled() {
		AudioTrainingDataCollector collector = new AudioTrainingDataCollector();
		PackedCollection segment = pack(0.2, -0.3, 0.1);

		DataCollectionConfig noiseOn = DataCollectionConfig.forTesting().addNoise(true).noiseLevel(0.01);
		List<ValueTarget<PackedCollection>> augmented = collector.augmentSample(segment, noiseOn);
		Assert.assertEquals(1, augmented.size());
		Assert.assertSame(segment, augmented.get(0).getExpectedOutput());

		DataCollectionConfig noiseOff = DataCollectionConfig.forTesting().addNoise(false);
		Assert.assertTrue(collector.augmentSample(segment, noiseOff).isEmpty());
	}

	/**
	 * Collecting from an unreadable file does not throw; the file is skipped and both the
	 * train and validation splits come back empty.
	 */
	@Test(timeout = 60000)
	public void collectSkipsUnreadableFiles() {
		AudioTrainingDataCollector collector = new AudioTrainingDataCollector();
		DataCollectionConfig config = DataCollectionConfig.forTesting().segmentLength(1.0);

		List<Dataset<PackedCollection>> splits =
				collector.collect(List.of(Path.of("/nonexistent/missing-audio-file.wav")), config);

		Assert.assertEquals(2, splits.size());
		Assert.assertEquals(0, count(splits.get(0)));
		Assert.assertEquals(0, count(splits.get(1)));
	}

	/**
	 * Processing a stereo file with mono conversion gives the average of its channels, and frees
	 * the stereo audio that the mono audio replaces.
	 *
	 * @throws IOException if the temporary file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void processingFreesTheStereoSourceOfMonoAudio() throws IOException {
		List<PackedCollection> sources = new ArrayList<>();
		AudioTrainingDataCollector collector = new AudioTrainingDataCollector() {
			@Override
			protected WaveData convertToMono(WaveData audio) {
				sources.add(audio.getData());
				return super.convertToMono(audio);
			}
		};
		DataCollectionConfig config = DataCollectionConfig.forTesting()
				.segmentLength(1.0).normalizeAmplitude(false).convertToMono(true);

		File file = File.createTempFile("stereo", ".wav");

		try (PackedCollection data = pack(
				0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5,
				-0.25, -0.25, -0.25, -0.25, -0.25, -0.25, -0.25, -0.25, -0.25, -0.25)
				.reshape(shape(2, SAMPLE_RATE))) {
			Assert.assertTrue(new WaveData(data, SAMPLE_RATE).save(file));

			List<ValueTarget<PackedCollection>> samples = collector.processAudioFile(file.toPath(), config);

			Assert.assertEquals(1, samples.size());
			double[] segment = samples.get(0).getInput().toArray();
			Assert.assertEquals(SAMPLE_RATE, segment.length);
			for (double value : segment) Assert.assertEquals(0.125, value, 1e-5);

			Assert.assertEquals(1, sources.size());
			Assert.assertTrue("the stereo audio is freed", sources.get(0).isDestroyed());
		} finally {
			Files.delete(file.toPath());
		}
	}

	/** Counts the number of value targets in a dataset. */
	private int count(Dataset<PackedCollection> dataset) {
		int count = 0;
		for (ValueTarget<PackedCollection> ignored : dataset) {
			count++;
		}
		return count;
	}
}
