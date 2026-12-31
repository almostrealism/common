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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.audio.DiffusionNoiseScheduler;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.DoubleStream;

/**
 * Tests the in-memory behavior of {@link AudioLatentDataset}: its reported dimensions, index
 * and random access, order-preserving iteration as reconstruction targets, in-place shuffle,
 * and conversion to a diffusion training dataset.
 */
public class AudioLatentDatasetTest extends TestSuiteBase implements AllocationTestFeatures {
	/** Number of latent channels used by the test latents. */
	private static final int CHANNELS = 64;

	/** Sequence length used by the test latents. */
	private static final int LENGTH = 8;

	/**
	 * The dataset reports the latent count and the channel and sequence dimensions it was
	 * constructed with, and returns the latent stored at each index.
	 */
	@Test(timeout = 60000)
	public void reportsDimensionsAndIndexedLatents() {
		List<PackedCollection> latents = latents(3);
		AudioLatentDataset dataset = new AudioLatentDataset(latents, CHANNELS, LENGTH);

		Assert.assertEquals(3, dataset.size());
		Assert.assertEquals(CHANNELS, dataset.getLatentChannels());
		Assert.assertEquals(LENGTH, dataset.getLatentLength());

		for (int i = 0; i < 3; i++) {
			Assert.assertSame(latents.get(i), dataset.getLatent(i));
		}
	}

	/**
	 * The dataset copies its input list, so mutating the original list afterward does not
	 * change the dataset.
	 */
	@Test(timeout = 60000)
	public void copiesInputList() {
		List<PackedCollection> latents = latents(2);
		AudioLatentDataset dataset = new AudioLatentDataset(latents, CHANNELS, LENGTH);

		latents.add(latent());

		Assert.assertEquals(2, dataset.size());
	}

	/**
	 * A single-element dataset always returns its only latent from {@link
	 * AudioLatentDataset#getRandomLatent()}.
	 */
	@Test(timeout = 60000)
	public void randomLatentOfSingletonIsDeterministic() {
		PackedCollection only = latent();
		AudioLatentDataset dataset = new AudioLatentDataset(List.of(only), CHANNELS, LENGTH);

		Assert.assertSame(only, dataset.getRandomLatent());
		Assert.assertSame(only, dataset.getRandomLatent());
	}

	/**
	 * Iteration yields one {@link ValueTarget} per latent, in order, whose input and expected
	 * output are both the clean latent.
	 */
	@Test(timeout = 60000)
	public void iteratesLatentsAsReconstructionTargets() {
		List<PackedCollection> latents = latents(3);
		AudioLatentDataset dataset = new AudioLatentDataset(latents, CHANNELS, LENGTH);

		int index = 0;
		for (ValueTarget<PackedCollection> target : dataset) {
			Assert.assertSame(latents.get(index), target.getInput());
			Assert.assertSame(latents.get(index), target.getExpectedOutput());
			index++;
		}

		Assert.assertEquals(3, index);
	}

	/**
	 * Shuffling reorders the latents in place while preserving the complete multiset, so the
	 * size is unchanged and every original latent is still present.
	 */
	@Test(timeout = 60000)
	public void shufflePreservesMembership() {
		List<PackedCollection> latents = latents(6);
		AudioLatentDataset dataset = new AudioLatentDataset(latents, CHANNELS, LENGTH);

		dataset.shuffle();

		Assert.assertEquals(6, dataset.size());
		Set<PackedCollection> seen = new HashSet<>();
		for (int i = 0; i < dataset.size(); i++) {
			seen.add(dataset.getLatent(i));
		}
		Assert.assertEquals(new HashSet<>(latents), seen);
	}

	/**
	 * Converting to a diffusion dataset wraps the same latents: its unique size is the latent
	 * count and its effective size multiplies that by the repeat factor.
	 */
	@Test(timeout = 60000)
	public void convertsToDiffusionDatasetWithRepeatFactor() {
		AudioLatentDataset dataset = new AudioLatentDataset(latents(4), CHANNELS, LENGTH);
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(4);

		Assert.assertEquals(4, dataset.toDiffusionDataset(scheduler).size());
		Assert.assertEquals(4, dataset.toDiffusionDataset(scheduler).uniqueSize());
		Assert.assertEquals(12, dataset.toDiffusionDataset(scheduler, 3).size());
	}

	/**
	 * A mono file is encoded as two equal channels, scaled so the peak of the whole file is 1, in
	 * whole segments only. The encoder doubles its input, so each latent shows what it was given.
	 */
	@Test(timeout = 120000)
	public void encodesMonoFileAsNormalizedStereoSegments() throws IOException {
		assertEncoded(pack(0.1, -0.2, 0.3, -0.4, 0.5, 0.25, -0.125, 0.05, 0.2).reshape(shape(1, 9)));
	}

	/** The first two channels of a file are encoded, scaled by the peak of both. */
	@Test(timeout = 120000)
	public void encodesStereoFileAsNormalizedSegments() throws IOException {
		assertEncoded(pack(
				0.1, -0.2, 0.3, -0.4, 0.05, 0.25, -0.125, 0.05, 0.2,
				-0.3, 0.2, 0.1, 0.0, 0.15, -0.5, 0.35, 0.45, 0.1).reshape(shape(2, 9)));
	}

	/** A silent file is encoded as silence rather than being divided by its peak. */
	@Test(timeout = 120000)
	public void encodesSilentFileAsSilence() throws IOException {
		assertEncoded(new PackedCollection(shape(1, 9)));
	}

	/**
	 * A file whose second segment cannot be encoded adds nothing, and the latent already copied
	 * for its first segment is released. The latent is far larger than the audio, so holding on
	 * to it would show in the memory that remains allocated.
	 */
	@Test(timeout = 120000)
	public void failedFileAddsNothingAndReleasesItsLatents() throws IOException {
		int segment = 4;
		PackedCollection latent = new PackedCollection(1 << 22);
		int[] calls = new int[1];
		CompiledModel failing = new CompiledModel(List.of(), latent, null, null, null, null, null) {
			@Override
			public PackedCollection forward(PackedCollection input, PackedCollection... args) {
				if (++calls[0] == 2) throw new IllegalStateException("Forced failure of the second segment");
				return latent;
			}
		};

		WaveData audio = new WaveData(new PackedCollection(shape(1, 2 * segment)).fill(0.5), 44100);
		File file = File.createTempFile("latent-dataset", ".wav");

		try {
			Assert.assertTrue(audio.save(file));

			AudioLatentDataset dataset = new AudioLatentDataset(List.of(), 1, latent.getMemLength());
			long limit = allocatedMemory() + allocatedMemoryOf(List.of(latent)) / 2;

			try {
				dataset.addAudioFile(file.toPath(), failing, segment);
				Assert.fail("The forced failure was not propagated");
			} catch (IllegalStateException e) {
				Assert.assertEquals("Forced failure of the second segment", e.getMessage());
			}

			Assert.assertEquals(2, calls[0]);
			Assert.assertEquals(0, dataset.size());
			Assert.assertTrue("The latent of the first segment was not released",
					settledAllocatedMemory(limit, 5000) <= limit);
		} finally {
			latent.destroy();
			audio.destroy();
			Assert.assertTrue(file.delete());
		}
	}

	/**
	 * Adds a file holding the given audio to a dataset, in segments of four frames, and
	 * asserts that its latents are the segments of the normalized stereo audio doubled.
	 *
	 * @param data the samples of each channel, shaped {@code (channels, frames)}
	 */
	private void assertEncoded(PackedCollection data) throws IOException {
		int segment = 4;
		int channels = data.getShape().length(0);
		int frames = data.getShape().length(1);
		double[] samples = data.toArray();
		double peak = DoubleStream.of(samples).map(Math::abs).max().orElseThrow();

		WaveData audio = new WaveData(data, 44100);

		File file = File.createTempFile("latent-dataset", ".wav");
		TraversalPolicy input = shape(1, 2, segment);
		Model model = new Model(input);
		model.add(layer("double", input, input, in -> c(in).multiply(2.0)));
		CompiledModel encoder = model.compile(false);

		try {
			Assert.assertTrue(audio.save(file));

			AudioLatentDataset dataset = new AudioLatentDataset(List.of(), 2, segment);
			Assert.assertEquals(frames / segment, dataset.addAudioFile(file.toPath(), encoder, segment));
			Assert.assertEquals(frames / segment, dataset.size());

			for (int s = 0; s < dataset.size(); s++) {
				double[] latent = dataset.getLatent(s).toArray();
				Assert.assertEquals(2 * segment, latent.length);

				for (int i = 0; i < latent.length; i++) {
					double sample = samples[Math.min(i / segment, channels - 1) * frames + s * segment + i % segment];
					Assert.assertEquals("segment " + s + " at " + i,
							peak > 0.0 ? 2.0 * sample / peak : 0.0, latent[i], 1e-4);
				}
			}
		} finally {
			encoder.destroy();
			model.destroy();
			audio.destroy();
			Assert.assertTrue(file.delete());
		}
	}

	/** Returns a list of {@code count} distinct latents shaped {@code (CHANNELS, LENGTH)}. */
	private List<PackedCollection> latents(int count) {
		List<PackedCollection> latents = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			latents.add(latent());
		}
		return latents;
	}

	/** Returns a fresh, distinct latent instance shaped {@code (CHANNELS, LENGTH)}. */
	private PackedCollection latent() {
		return new PackedCollection(shape(CHANNELS, LENGTH));
	}
}
