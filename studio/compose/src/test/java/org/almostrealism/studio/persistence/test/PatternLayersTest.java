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

package org.almostrealism.studio.persistence.test;

import com.google.protobuf.InvalidProtocolBufferException;
import org.almostrealism.audio.api.Audio;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.music.notes.PatternNote;
import org.almostrealism.music.pattern.NoteDurationStrategy;
import org.almostrealism.music.pattern.PatternElement;
import org.almostrealism.studio.persistence.PatternLayers;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

/**
 * Tests for {@link PatternLayers}: a pattern layer, the audio layer rendered from it and
 * variations made from it (two levels deep) survive a round trip through bytes with every
 * field, the derivation between them is followed through {@code derived_from}, and the
 * rendered audio is referenced by content identifier, never by path.
 */
public class PatternLayersTest extends TestSuiteBase {

	/** Content identifier of the audio rendered from {@code p0} in the round trip. */
	private static final String P0_AUDIO = "0cc175b9c0f1b6a831c399e269772661";

	/** Content identifier of the audio rendered from {@code p1} in the round trip. */
	private static final String P1_AUDIO = "92eb5ffee6ae2fec3ad71c777531578f";

	/** Every field of a pattern, its rendering and two levels of variations survives a round trip. */
	@Test(timeout = 30000)
	public void patternRenderingAndVariationsRoundTrip() throws InvalidProtocolBufferException {
		List<PatternElement> elements = elements();
		Audio.RenderSettings settings = Audio.RenderSettings.newBuilder()
				.addAllChannels(List.of(1, 3))
				.setChannelName("Bass")
				.setBpm(97.5)
				.setMeasures(8.0)
				.setDurationSeconds(19.6923)
				.build();

		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.setKey("patterns")
				.addLayers(PatternLayers.pattern("p0", elements, List.of(0.1, 0.25), null))
				.addLayers(PatternLayers.rendering("a0", "p0", P0_AUDIO, settings, 1234L))
				.addLayers(PatternLayers.pattern("p1", elements.subList(1, 3), List.of(0.9), "p0"))
				.addLayers(PatternLayers.rendering("a1", "p1", P1_AUDIO,
						Audio.RenderSettings.getDefaultInstance(), null))
				.addLayers(PatternLayers.pattern("p2", (Audio.PatternData) null, null, "p1"))
				.addLayers(PatternLayers.pattern("p3", List.of(), List.of(), "p0"))
				.build();

		Audio.AudioLayerGroup read = Audio.AudioLayerGroup.parseFrom(group.toByteArray());
		Assert.assertEquals(group, read);

		PatternLayers layers = new PatternLayers(read);
		Assert.assertEquals(1, layers.roots().size());

		Audio.AudioLayer pattern = layers.roots().get(0);
		Assert.assertEquals("p0", pattern.getLayerId());
		Assert.assertEquals(Audio.TransformInfo.TransformKind.GENERATE, pattern.getTransform().getTransformKind());
		Assert.assertEquals(List.of(0.1, 0.25), pattern.getTransform().getParametersList());
		assertContentEquals(elements, PatternLayers.elements(pattern));

		Audio.AudioLayer rendering = layers.rendering("p0").orElseThrow();
		Assert.assertEquals("a0", rendering.getLayerId());
		Assert.assertEquals(Audio.AudioLayer.ContentCase.AUDIO_REF, rendering.getContentCase());
		Assert.assertEquals(P0_AUDIO, rendering.getAudioRef());
		Assert.assertTrue(PatternLayers.isRendering(rendering));
		Assert.assertFalse(PatternLayers.isPattern(rendering));
		Assert.assertEquals(1234L, rendering.getTransform().getElapsedMillis());
		Audio.RenderSettings readSettings = rendering.getTransform().getRender();
		Assert.assertEquals(List.of(1, 3), readSettings.getChannelsList());
		Assert.assertEquals("Bass", readSettings.getChannelName());
		Assert.assertEquals(97.5, readSettings.getBpm(), 0.0);
		Assert.assertEquals(8.0, readSettings.getMeasures(), 0.0);
		Assert.assertEquals(19.6923, readSettings.getDurationSeconds(), 0.0);

		List<Audio.AudioLayer> variations = layers.variations("p0");
		Assert.assertEquals(List.of("p1", "p3"), variations.stream().map(Audio.AudioLayer::getLayerId).toList());

		Audio.AudioLayer variation = variations.get(0);
		Assert.assertEquals("p0", variation.getDerivedFrom(0).getLayerId());
		Assert.assertEquals(List.of(0.9), variation.getTransform().getParametersList());
		assertContentEquals(elements.subList(1, 3), PatternLayers.elements(variation));

		Audio.AudioLayer variationRendering = layers.rendering("p1").orElseThrow();
		Assert.assertFalse("an unrecorded render time stays unrecorded",
				variationRendering.getTransform().hasElapsedMillis());
		Assert.assertFalse(variationRendering.getTransform().getRender().hasBpm());
		Assert.assertEquals(P1_AUDIO, variationRendering.getAudioRef());

		Audio.AudioLayer second = layers.variations("p1").get(0);
		Assert.assertEquals("p2", second.getLayerId());
		Assert.assertTrue("a pattern layer without its pattern is still a pattern layer",
				PatternLayers.isPattern(second));
		Assert.assertEquals(Audio.AudioLayer.ContentCase.CONTENT_NOT_SET, second.getContentCase());
		Assert.assertTrue(PatternLayers.elements(second).isEmpty());
		Assert.assertTrue(layers.rendering("p2").isEmpty());

		Audio.AudioLayer empty = variations.get(1);
		Assert.assertTrue("an empty pattern stays present", empty.hasPattern());
		Assert.assertEquals(0, empty.getPattern().getElementsCount());
	}

	/** Layers produced by other transforms are not taken for patterns or renderings. */
	@Test(timeout = 30000)
	public void otherLayersAreNotPatternsOrRenderings() {
		Audio.AudioLayer echo = Audio.AudioLayer.newBuilder()
				.setLayerId("echo")
				.setAudioRef(P1_AUDIO)
				.setTransform(Audio.TransformInfo.newBuilder()
						.setTransformKind(Audio.TransformInfo.TransformKind.ECHO))
				.addDerivedFrom(Audio.LayerRef.newBuilder().setLayerId("a0"))
				.build();
		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.addLayers(PatternLayers.pattern("p0", List.of(), null, null))
				.addLayers(PatternLayers.rendering("a0", "p0", P0_AUDIO,
						Audio.RenderSettings.getDefaultInstance(), null))
				.addLayers(echo)
				.build();

		PatternLayers layers = new PatternLayers(group);
		Assert.assertFalse(PatternLayers.isPattern(echo));
		Assert.assertFalse(PatternLayers.isRendering(echo));
		Assert.assertTrue(layers.variations("a0").isEmpty());
		Assert.assertTrue(layers.rendering("a0").isEmpty());
		Assert.assertEquals("a0", layers.rendering("p0").orElseThrow().getLayerId());
	}

	/**
	 * A corrupt group whose layers repeat an id, or name their own id in
	 * {@code derived_from}, is indexed as a forest: the first layer with an id is kept,
	 * the rest are ignored, and following the variations down from the roots ends.
	 */
	@Test(timeout = 30000)
	public void repeatedAndSelfDerivedIdsAreIgnored() {
		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.addLayers(PatternLayers.pattern("p0", List.of(), null, null))
				.addLayers(PatternLayers.pattern("p1", List.of(), null, "p0"))
				.addLayers(PatternLayers.pattern("p0", List.of(), List.of(0.5), "p0"))
				.addLayers(PatternLayers.pattern("p1", List.of(), null, "p1"))
				.addLayers(PatternLayers.pattern("p2", List.of(), null, "p2"))
				.addLayers(PatternLayers.rendering("p1", "p0", P0_AUDIO,
						Audio.RenderSettings.getDefaultInstance(), null))
				.build();

		PatternLayers layers = new PatternLayers(group);
		Assert.assertEquals(1, layers.roots().size());
		Assert.assertEquals(List.of(), layers.roots().get(0).getTransform().getParametersList());
		Assert.assertEquals(List.of("p1"), layers.variations("p0").stream()
				.map(Audio.AudioLayer::getLayerId).toList());
		Assert.assertTrue(layers.variations("p1").isEmpty());
		Assert.assertTrue(layers.variations("p2").isEmpty());
		Assert.assertTrue("a rendering repeating a pattern's id is ignored", layers.rendering("p0").isEmpty());
		Assert.assertEquals(2, reachable(layers, layers.roots()));
	}

	/**
	 * A rendering layer references rendered audio by the identifier of the file's content
	 * ({@link FileWaveDataProvider#computeIdentifier}) and records nothing of where the file
	 * is: the same audio in another folder, under another name, gives the same layer, and the
	 * layer's bytes contain neither the file's path, its folder nor its name.
	 */
	@Test(timeout = 30000)
	public void renderingLayerCarriesNoPath() throws IOException {
		Path renders = Files.createTempDirectory("rendered-audio-folder");
		Path other = Files.createTempDirectory("another-machine-folder");

		try {
			byte[] audio = new byte[4096];
			new Random(7).nextBytes(audio);
			Path rendered = Files.write(renders.resolve("rendered-take.wav"), audio);
			Path moved = Files.write(other.resolve("renamed-copy.wav"), audio);

			Audio.RenderSettings settings = Audio.RenderSettings.newBuilder().setBpm(120.0).build();
			Audio.AudioLayer layer = PatternLayers.rendering("a0", "p0",
					FileWaveDataProvider.computeIdentifier(rendered.toFile()), settings, 10L).build();

			Assert.assertEquals(Audio.AudioLayer.ContentCase.AUDIO_REF, layer.getContentCase());
			Assert.assertEquals(FileWaveDataProvider.computeIdentifier(rendered.toFile()), layer.getAudioRef());
			Assert.assertEquals("the layer does not depend on where the audio is",
					layer, PatternLayers.rendering("a0", "p0",
							FileWaveDataProvider.computeIdentifier(moved.toFile()), settings, 10L).build());

			String bytes = new String(layer.toByteArray(), StandardCharsets.ISO_8859_1);
			for (String local : List.of(rendered.toString(), renders.toString(),
					renders.getFileName().toString(), "rendered-take")) {
				Assert.assertFalse("layer holds " + local, bytes.contains(local));
			}

			Audio.AudioLayer missing = PatternLayers.rendering("a1", "p0",
					FileWaveDataProvider.computeIdentifier(renders.resolve("never-written.wav").toFile()),
					settings, null).build();
			Assert.assertEquals("audio that cannot be read is left out, not recorded by path",
					Audio.AudioLayer.ContentCase.CONTENT_NOT_SET, missing.getContentCase());
		} finally {
			deleteTree(renders);
			deleteTree(other);
		}
	}

	/** Deletes a temporary directory and the files in it. */
	private static void deleteTree(Path dir) throws IOException {
		try (Stream<Path> files = Files.list(dir)) {
			for (Path file : files.toList()) Files.delete(file);
		}
		Files.delete(dir);
	}

	/** Counts the pattern layers reached by following variations down from the given layers. */
	private static int reachable(PatternLayers layers, List<Audio.AudioLayer> from) {
		return from.stream().mapToInt(layer -> 1 + reachable(layers, layers.variations(layer.getLayerId()))).sum();
	}

	/** Builds three elements with distinct positions, strategies and repeats. */
	private static List<PatternElement> elements() {
		PatternElement first = new PatternElement(new PatternNote(0.2, 0.65), 0.0);
		first.setDurationStrategy(NoteDurationStrategy.NO_OVERLAP);

		PatternElement second = new PatternElement(new PatternNote(0.3), 0.5);
		second.setRepeatCount(2);
		second.setRepeatDuration(0.25);

		PatternElement third = new PatternElement(new PatternNote(0.7), 1.75);
		third.setDurationStrategy(NoteDurationStrategy.FIXED);
		third.setNoteDurationSelection(0.375);

		return List.of(first, second, third);
	}

	/** Asserts that two element lists have equal content, in order. */
	private static void assertContentEquals(List<PatternElement> expected, List<PatternElement> actual) {
		Assert.assertEquals("element count", expected.size(), actual.size());
		for (int i = 0; i < expected.size(); i++) {
			Assert.assertTrue("element " + i, expected.get(i).contentEquals(actual.get(i)));
		}
	}
}
