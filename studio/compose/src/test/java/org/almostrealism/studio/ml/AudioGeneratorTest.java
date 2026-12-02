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
import org.almostrealism.studio.ml.AudioModelStubs.StubAutoEncoder;
import org.almostrealism.studio.ml.AudioModelStubs.StubConditioner;
import org.almostrealism.studio.ml.AudioModelStubs.StubDiffusionModel;
import org.almostrealism.studio.ml.AudioModelStubs.StubTokenizer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.DoubleConsumer;

/**
 * Tests the configuration surface of {@link AudioGenerator} that does not require running the
 * diffusion sampling loop: durations, the strength parameter and its bounds, the composer and
 * its dimension, source accumulation, and the progress monitor. The generator is built through
 * the constructor that accepts an explicit diffusion model so lightweight stubs can stand in
 * for a trained model.
 */
public class AudioGeneratorTest extends TestSuiteBase {
	/** Latent interpolation dimension used by the test generators. */
	private static final int COMPOSER_DIM = 4;

	/** Seed used by the test generators' composers. */
	private static final long SEED = 17L;

	/** The generator defaults the duration to ten seconds and reflects a new target. */
	@Test(timeout = 60000)
	public void durationDefaultsAndUpdates() {
		AudioGenerator generator = generator();

		Assert.assertEquals(10.0, generator.getAudioDuration(), 0.0);

		generator.setAudioDurationSeconds(3.5);
		Assert.assertEquals(3.5, generator.getAudioDuration(), 0.0);
	}

	/**
	 * Strength defaults to {@code 0.5}, accepts the inclusive bounds {@code 0} and {@code 1},
	 * and rejects values outside that range without changing the current value.
	 */
	@Test(timeout = 60000)
	public void strengthIsBounded() {
		AudioGenerator generator = generator();
		Assert.assertEquals(0.5, generator.getStrength(), 0.0);

		generator.setStrength(0.0);
		Assert.assertEquals(0.0, generator.getStrength(), 0.0);
		generator.setStrength(1.0);
		Assert.assertEquals(1.0, generator.getStrength(), 0.0);

		try {
			generator.setStrength(1.5);
			Assert.fail("Expected a strength above one to be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals(1.0, generator.getStrength(), 0.0);
		}

		try {
			generator.setStrength(-0.1);
			Assert.fail("Expected a negative strength to be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals(1.0, generator.getStrength(), 0.0);
		}
	}

	/**
	 * The composer is created with the requested dimension, and the diffusion generator and its
	 * sampler are shared consistently.
	 */
	@Test(timeout = 60000)
	public void exposesComposerAndSampler() {
		AudioGenerator generator = generator();

		Assert.assertNotNull(generator.getComposer());
		Assert.assertEquals(COMPOSER_DIM, generator.getComposerDimension());
		Assert.assertNotNull(generator.getGenerator());
		Assert.assertSame(generator.getGenerator().getSampler(), generator.getSampler());
	}

	/**
	 * Adding pre-encoded features and raw audio each append one source to the composer.
	 */
	@Test(timeout = 60000)
	public void addingSourcesGrowsComposer() {
		AudioGenerator generator = generator();
		Assert.assertEquals(0, generator.getComposer().getSourceCount());

		generator.addFeatures(pack(1, 2, 3, 4).reshape(shape(2, 2)));
		Assert.assertEquals(1, generator.getComposer().getSourceCount());

		generator.addAudio(pack(0.1, 0.2, 0.3, 0.4).reshape(shape(2, 2)));
		Assert.assertEquals(2, generator.getComposer().getSourceCount());
	}

	/** The progress monitor defaults to {@code null} and reflects the one that is set. */
	@Test(timeout = 60000)
	public void progressMonitorIsStored() {
		AudioGenerator generator = generator();
		Assert.assertNull(generator.getProgressMonitor());

		DoubleConsumer monitor = value -> { };
		generator.setProgressMonitor(monitor);

		Assert.assertSame(monitor, generator.getProgressMonitor());
	}

	/** Creates a generator backed by lightweight stubs and an explicit diffusion model. */
	private AudioGenerator generator() {
		return new AudioGenerator(new StubTokenizer(), new StubConditioner(),
				new StubAutoEncoder(44100, 21.5, 11.0), new StubDiffusionModel(), COMPOSER_DIM, SEED);
	}
}
