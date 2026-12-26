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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.diffusion.DiffusionNoiseScheduler;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Tests the in-memory behavior of {@link AudioLatentDataset}: its reported dimensions, index
 * and random access, order-preserving iteration as reconstruction targets, in-place shuffle,
 * and conversion to a diffusion training dataset.
 */
public class AudioLatentDatasetTest extends TestSuiteBase {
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
