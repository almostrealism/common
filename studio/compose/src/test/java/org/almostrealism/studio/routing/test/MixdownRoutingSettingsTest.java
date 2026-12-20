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

package org.almostrealism.studio.routing.test;

import com.fasterxml.jackson.databind.JsonNode;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.tone.DefaultKeyboardTuning;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.AudioSceneLoader;
import org.almostrealism.studio.routing.MixdownRouting;
import org.almostrealism.studio.routing.MixdownRoutingCheck;
import org.almostrealism.studio.routing.MixdownRoutingResolution;
import org.almostrealism.studio.routing.MixdownRoutingResolver;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Tests that a scene's mixdown routing is stored with its settings: absent for the bundled
 * default, saved and reloaded unchanged when supplied (including through a settings file
 * seeded with a routing, the way a project carrying one is opened), kept as opaque text so a
 * broken document cannot stop the rest of the settings loading, and carried by a clone.
 */
public class MixdownRoutingSettingsTest extends TestSuiteBase {
	/** Scenes created by a test, destroyed after it. */
	private final List<AudioScene<?>> scenes = new ArrayList<>();

	/** Releases the scenes and cached routing outcomes a test created. */
	@After
	public void cleanUp() {
		scenes.forEach(AudioScene::destroy);
		scenes.clear();
		MixdownRoutingResolver.clearCache();
	}

	/**
	 * Creates a lightweight two-channel scene with no library and no settings applied yet.
	 * Settings are applied to a scene once, as the application does: applying them again
	 * would add their sections a second time.
	 *
	 * @return the scene
	 */
	private AudioScene<?> emptyScene() {
		AudioScene<?> scene = new AudioScene<>(120.0, 2,
				AudioScene.DEFAULT_DELAY_LAYERS, OutputLine.sampleRate);
		scene.setTuning(new DefaultKeyboardTuning());
		scenes.add(scene);
		return scene;
	}

	/**
	 * Creates a scene carrying the default settings, as a scene does once it has loaded a
	 * missing settings file.
	 *
	 * @return the scene
	 */
	private AudioScene<?> scene() {
		AudioScene<?> scene = emptyScene();
		scene.loadSettings(null, root -> null, null);
		return scene;
	}

	/**
	 * Writes a settings file derived from a fresh scene's settings, adjusted by the caller —
	 * the test seam for a project whose settings already carry a routing.
	 *
	 * @param adjust changes to make before writing
	 * @return the written file
	 * @throws IOException if it cannot be written
	 */
	private File seedSettingsFile(Consumer<AudioSceneLoader.Settings> adjust) throws IOException {
		AudioSceneLoader.Settings settings = scene().getSettings();
		adjust.accept(settings);
		File file = File.createTempFile("scene-settings", ".json");
		file.deleteOnExit();
		AudioSceneLoader.defaultMapper().writeValue(file, settings);
		return file;
	}

	/**
	 * Loads a settings file into a fresh scene, without a library.
	 *
	 * @param file the settings file
	 * @return the loaded scene
	 */
	private AudioScene<?> load(File file) {
		AudioScene<?> scene = emptyScene();
		scene.loadSettings(file, root -> null, null);
		return scene;
	}

	/**
	 * Reads a settings file as a JSON tree.
	 *
	 * @param file the file
	 * @return the JSON tree
	 * @throws IOException if it cannot be read
	 */
	private static JsonNode json(File file) throws IOException {
		return AudioSceneLoader.defaultMapper().readTree(file);
	}

	/** A scene with the bundled default writes no routing fields, and reloads with the default. */
	@Test(timeout = 120000)
	public void defaultRoutingIsNotWritten() throws IOException {
		File file = File.createTempFile("scene-settings", ".json");
		file.deleteOnExit();
		scene().saveSettings(file);

		JsonNode tree = json(file);
		Assert.assertFalse(tree.has("routing"));
		Assert.assertFalse(tree.has("routingVersion"));
		Assert.assertTrue(load(file).getMixdownRouting().getSource().isDefault());
	}

	/** A routing seeded into a settings file loads, and survives a save and reload unchanged. */
	@Test(timeout = 120000)
	public void seededRoutingSurvivesSaveAndReload() throws IOException {
		String document = MixdownRouting.defaultDocument(MixdownRoutingResolver.newLoader())
				.replace("clip(-1.0, 1.0)", "clip(-0.9, 0.9)");
		File seeded = seedSettingsFile(s -> {
			s.setRouting(document);
			s.setRoutingVersion(MixdownRouting.FORMAT_VERSION);
		});

		AudioScene<?> loaded = load(seeded);
		MixdownRouting expected = MixdownRouting.of(MixdownRouting.FORMAT_VERSION, document);
		Assert.assertEquals(expected, loaded.getMixdownRouting().getSource());

		File resaved = File.createTempFile("scene-settings", ".json");
		resaved.deleteOnExit();
		loaded.saveSettings(resaved);
		Assert.assertEquals(document, json(resaved).get("routing").asText());
		Assert.assertEquals(MixdownRouting.FORMAT_VERSION, json(resaved).get("routingVersion").asText());
		Assert.assertEquals(expected, load(resaved).getMixdownRouting().getSource());

		Assert.assertEquals("a clone renders through the same routing",
				expected, loaded.clone().getMixdownRouting().getSource());
	}

	/**
	 * A broken routing, or one with an unknown version, does not disturb the rest of the
	 * settings, is kept exactly as stored, and falls back to the default when validated.
	 */
	@Test(timeout = 120000)
	public void brokenRoutingLoadsOpaquelyAndFallsBack() throws IOException {
		File seeded = seedSettingsFile(s -> {
			s.setBpm(97.0);
			s.setRouting("layer mixdown_master_wet(channels: int {");
			s.setRoutingVersion(MixdownRouting.FORMAT_VERSION);
		});

		AudioScene<?> loaded = load(seeded);
		Assert.assertEquals("the rest of the settings must load", 97.0, loaded.getBPM(), 0.0);
		MixdownRoutingResolution resolution = loaded.validateMixdownRouting();
		Assert.assertTrue(resolution.isFallback());
		Assert.assertEquals(MixdownRoutingCheck.PARSE, resolution.getFailedCheck());
		Assert.assertSame(resolution, loaded.getMixdownRouting().getStatus());

		File future = seedSettingsFile(s -> {
			s.setRouting("a document in a later format");
			s.setRoutingVersion("7");
		});
		AudioScene<?> newer = load(future);
		Assert.assertEquals(MixdownRoutingCheck.VERSION, newer.validateMixdownRouting().getFailedCheck());

		File resaved = File.createTempFile("scene-settings", ".json");
		resaved.deleteOnExit();
		newer.saveSettings(resaved);
		Assert.assertEquals("an unknown version is kept, not dropped",
				"7", json(resaved).get("routingVersion").asText());
	}
}
