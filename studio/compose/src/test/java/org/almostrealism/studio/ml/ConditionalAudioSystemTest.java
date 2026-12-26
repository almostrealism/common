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

import org.almostrealism.ml.Tokenizer;
import org.almostrealism.ml.audio.AudioAttentionConditioner;
import org.almostrealism.ml.audio.AutoEncoder;
import org.almostrealism.ml.diffusion.DiffusionModel;
import org.almostrealism.studio.ml.AudioModelStubs.StubAutoEncoder;
import org.almostrealism.studio.ml.AudioModelStubs.StubConditioner;
import org.almostrealism.studio.ml.AudioModelStubs.StubDiffusionModel;
import org.almostrealism.studio.ml.AudioModelStubs.StubTokenizer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests that {@link ConditionalAudioSystem} exposes the collaborators it was constructed with
 * and propagates {@link ConditionalAudioSystem#destroy()} to the conditioner, autoencoder, and
 * diffusion model.
 */
public class ConditionalAudioSystemTest extends TestSuiteBase {
	/**
	 * A minimal concrete subclass that uses the protected constructor accepting an explicit
	 * diffusion model, so the test can supply lightweight stubs instead of building a full
	 * diffusion transformer from a state dictionary.
	 */
	private static class TestSystem extends ConditionalAudioSystem {
		/**
		 * Creates a test system wrapping the provided collaborators.
		 *
		 * @param tokenizer   the tokenizer stub
		 * @param conditioner the conditioner stub
		 * @param autoencoder the autoencoder stub
		 * @param ditModel    the diffusion model stub
		 */
		TestSystem(Tokenizer tokenizer, AudioAttentionConditioner conditioner,
				   AutoEncoder autoencoder, DiffusionModel ditModel) {
			super(tokenizer, conditioner, autoencoder, ditModel);
		}
	}

	/** The system returns the exact collaborators it was constructed with. */
	@Test(timeout = 60000)
	public void exposesConstructedCollaborators() {
		StubTokenizer tokenizer = new StubTokenizer();
		StubConditioner conditioner = new StubConditioner();
		StubAutoEncoder autoencoder = new StubAutoEncoder(44100, 21.5, 11.0);
		StubDiffusionModel ditModel = new StubDiffusionModel();

		TestSystem system = new TestSystem(tokenizer, conditioner, autoencoder, ditModel);

		Assert.assertSame(tokenizer, system.getTokenizer());
		Assert.assertSame(conditioner, system.getConditioner());
		Assert.assertSame(autoencoder, system.getAutoencoder());
		Assert.assertSame(ditModel, system.getDiffusionModel());
	}

	/**
	 * Destroying the system destroys its conditioner, autoencoder, and diffusion model.
	 */
	@Test(timeout = 60000)
	public void destroyPropagatesToComponents() {
		StubConditioner conditioner = new StubConditioner();
		StubAutoEncoder autoencoder = new StubAutoEncoder(44100, 21.5, 11.0);
		StubDiffusionModel ditModel = new StubDiffusionModel();

		TestSystem system = new TestSystem(new StubTokenizer(), conditioner, autoencoder, ditModel);
		system.destroy();

		Assert.assertTrue("conditioner should be destroyed", conditioner.isDestroyed());
		Assert.assertTrue("autoencoder should be destroyed", autoencoder.isDestroyed());
		Assert.assertTrue("diffusion model should be destroyed", ditModel.isDestroyed());
	}
}
