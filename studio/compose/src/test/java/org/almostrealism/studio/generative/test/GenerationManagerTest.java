/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.studio.generative.test;

import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.AudioSceneLoader;
import org.almostrealism.studio.generative.GenerationManager;
import org.almostrealism.studio.generative.GenerationProvider;
import org.almostrealism.studio.generative.Generator;
import org.almostrealism.studio.generative.NoOpGenerationProvider;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Verifies that a {@link GenerationManager} whose settings were never restored behaves
 * as a manager with no generators: its generator list is empty rather than absent, a
 * generator can be added to it, a settings snapshot of it holds an empty list, and a
 * scene snapshot or clone that reads those settings completes.
 */
public class GenerationManagerTest extends TestSuiteBase {

	/**
	 * Creates a manager with no source provider and a no-op generation provider, and
	 * never restores settings on it.
	 *
	 * @return a fresh manager
	 */
	private static GenerationManager freshManager() {
		return new GenerationManager(null, new NoOpGenerationProvider());
	}

	/** A fresh manager lists no generators and snapshots to settings with an empty list. */
	@Test(timeout = 30000)
	public void freshManagerHasEmptyGenerators() {
		GenerationManager manager = freshManager();

		Assert.assertEquals(List.of(), manager.getGenerators());

		GenerationManager.Settings settings = manager.getSettings();
		Assert.assertNotNull(settings.getGenerators());
		Assert.assertTrue(settings.getGenerators().isEmpty());
	}

	/**
	 * A generator added before any settings are restored is wired to the manager's
	 * generation provider and is listed and snapshotted.
	 */
	@Test(timeout = 30000)
	public void addGeneratorBeforeSettings() {
		GenerationManager manager = freshManager();
		GenerationProvider provider = manager.getGenerationProvider();

		Generator added = manager.addGenerator();
		Generator given = new Generator("given", "Given", Generator.State.NONE);
		manager.addGenerator(given);

		Assert.assertEquals(List.of(added, given), manager.getGenerators());
		Assert.assertSame(provider, given.getGenerationProvider());
		Assert.assertEquals(List.of(added, given), manager.getSettings().getGenerators());
	}

	/**
	 * Restoring a manager's own snapshot keeps its generators, a later snapshot is not
	 * affected by changes to an earlier one, and settings with no generator list restore
	 * as empty.
	 */
	@Test(timeout = 30000)
	public void settingsRoundTripKeepsGenerators() {
		GenerationManager manager = freshManager();
		Generator first = manager.addGenerator();
		Generator second = manager.addGenerator();

		GenerationManager.Settings snapshot = manager.getSettings();
		manager.setSettings(snapshot);
		Assert.assertEquals(List.of(first, second), manager.getGenerators());

		snapshot.getGenerators().clear();
		Assert.assertEquals(List.of(first, second), manager.getGenerators());

		GenerationManager other = freshManager();
		other.setSettings(manager.getSettings());
		Assert.assertEquals(List.of(first, second), other.getGenerators());
		Assert.assertSame(other.getGenerationProvider(), first.getGenerationProvider());

		GenerationManager.Settings empty = new GenerationManager.Settings();
		empty.setGenerators(null);
		other.setSettings(empty);
		Assert.assertEquals(List.of(), other.getGenerators());
		other.addGenerator();
		Assert.assertEquals(1, other.getGenerators().size());
	}

	/**
	 * A scene whose settings were never restored can be snapshotted and cloned; the
	 * snapshot's generation settings hold an empty generator list.
	 */
	@Test(timeout = 120_000)
	public void sceneWithoutRestoredSettingsSnapshotsAndClones() {
		AudioScene<?> scene = new AudioScene<>(120.0, 2, 2, OutputLine.sampleRate);
		AudioScene<?> clone = null;

		try {
			AudioSceneLoader.Settings settings = AudioSceneLoader.Settings.from(scene);
			Assert.assertTrue(settings.getGeneration().getGenerators().isEmpty());

			clone = scene.clone();
			Assert.assertTrue(clone.getGenerationManager().getGenerators().isEmpty());
		} finally {
			if (clone != null) clone.destroy();
			scene.destroy();
		}
	}

	/**
	 * Cloning is the first operation on a scene whose settings were never restored, as
	 * when an interactive client clones its scene to start live pattern playback. The
	 * clone reads the scene's settings, including its generation settings, and must
	 * complete with the scene's sizes and no generators.
	 */
	@Test(timeout = 120_000)
	public void sceneWithoutRestoredSettingsClonesFirst() {
		AudioScene<?> scene = new AudioScene<>(120.0, 2, 2, OutputLine.sampleRate);
		AudioScene<?> clone = null;

		try {
			clone = scene.clone();
			Assert.assertNotSame(scene, clone);
			Assert.assertEquals(scene.getChannelCount(), clone.getChannelCount());
			Assert.assertTrue(clone.getGenerationManager().getGenerators().isEmpty());
			Assert.assertNotSame(scene.getGenerationManager().getGenerators(),
					clone.getGenerationManager().getGenerators());
		} finally {
			if (clone != null) clone.destroy();
			scene.destroy();
		}
	}
}
