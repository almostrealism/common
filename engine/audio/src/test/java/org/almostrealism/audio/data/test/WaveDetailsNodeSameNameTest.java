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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

/**
 * Covers how a {@link WaveDetailsNode} column treats two files with the same
 * name in different folders. The same sound stored with different bytes (here,
 * one copy carries an extra {@code LIST} metadata chunk) has two content
 * identifiers and features that need not score identically, so the column must
 * recognise it by its decoded audio and list it once. Two different sounds that
 * share a name must both be listed.
 */
public class WaveDetailsNodeSameNameTest extends TestSuiteBase {

	/** Sample rate of the audio files and the library. */
	private static final int SAMPLE_RATE = 44100;

	/** Frames of audio in each file. */
	private static final int AUDIO_FRAMES = 4410;

	/** Feature frames per record. */
	private static final int FEATURE_FRAMES = 32;

	/** Feature bins per frame. */
	private static final int FEATURE_BINS = 16;

	/** Temporary directory holding the sample files. */
	private Path tempDir;

	/** The library under test. */
	private AudioLibrary library;

	/**
	 * Creates the temporary directory.
	 *
	 * @throws IOException if it cannot be created
	 */
	@Before
	public void setUp() throws IOException {
		tempDir = Files.createTempDirectory("wave-details-node-same-name");
	}

	/**
	 * Stops the library and deletes the temporary directory.
	 *
	 * @throws IOException if the directory cannot be walked
	 */
	@After
	public void tearDown() throws IOException {
		if (library != null) library.stop();

		if (tempDir != null && Files.exists(tempDir)) {
			try (Stream<Path> walk = Files.walk(tempDir)) {
				walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
			}
		}
	}

	/**
	 * A column over a library holding the same sound under one name in two
	 * folders (with different bytes, and features that score differently) lists
	 * it once, and lists both of two different sounds that share a name.
	 */
	@Test(timeout = 120000)
	public void sameNameIsListedOnceOnlyForTheSameAudio() throws IOException {
		Path samples = tempDir.resolve("samples");
		Files.createDirectories(samples);
		library = new AudioLibrary(new FileWaveDataProviderNode(samples.toFile()), SAMPLE_RATE);
		Random random = new Random(3);

		PackedCollection base = features(random, null);
		WaveDetails query = describe("query", features(random, base));

		// The same audio, with different bytes and features that score differently
		double[] tom = audio(random);
		String plainTom = addSample(samples.resolve("PackA/Tom 01.wav"), tom, false, features(random, base));
		String taggedTom = addSample(samples.resolve("PackB/Tom 01.wav"), tom, true, features(random, base));
		Assert.assertNotEquals("the copies have different content identifiers",
				new FileWaveDataProvider(plainTom).getIdentifier(),
				new FileWaveDataProvider(taggedTom).getIdentifier());

		Map<String, Double> scores = library.getNearestSimilarities(query, 100, Collections.emptySet());
		double difference = Math.abs(scores.get(new FileWaveDataProvider(plainTom).getIdentifier())
				- scores.get(new FileWaveDataProvider(taggedTom).getIdentifier()));
		Assert.assertTrue("the copies score differently (" + difference + ")", difference > 1e-3);

		// Two different sounds that share a name
		addSample(samples.resolve("PackA/Kick.wav"), audio(random), false, features(random, base));
		addSample(samples.resolve("PackB/Kick.wav"), audio(random), false, features(random, base));

		addSample(samples.resolve("Snare.wav"), audio(random), false, features(random, null));

		WaveDetailsNode root = new WaveDetailsNode(library, query, 20);
		root.prepareChildren();

		List<String> children = root.getChildren().stream()
				.map(WaveDetailsNode::getResourcePath).toList();
		Assert.assertEquals("the same sound in two folders is listed once: " + children,
				1, children.stream().filter(p -> p.endsWith("Tom 01.wav")).count());
		Assert.assertEquals("distinct sounds sharing a name are both listed: " + children,
				2, children.stream().filter(p -> p.endsWith("Kick.wav")).count());
		Assert.assertEquals("every other sound is listed: " + children, 4, children.size());
	}

	/**
	 * A node for a file that cannot be analysed has no details, and preparing it
	 * gives it no children rather than failing.
	 */
	@Test(timeout = 120000)
	public void aFileThatCannotBeAnalysedHasNoChildren() throws IOException {
		Path samples = Files.createDirectories(tempDir.resolve("samples"));
		library = new AudioLibrary(new FileWaveDataProviderNode(samples.toFile()), SAMPLE_RATE);
		Random random = new Random(5);
		addSample(samples.resolve("Snare.wav"), audio(random), false, features(random, null));

		WaveDetailsNode node = new WaveDetailsNode(library, null,
				samples.resolve("Broken.wav").toString(), 20, Collections.emptySet());
		node.prepareChildren();
		Assert.assertTrue(node.getChildren().isEmpty());
	}

	/**
	 * A node made for the path of a file that cannot be analysed reports it, rather
	 * than becoming a node with no similar sounds.
	 */
	@Test(timeout = 120000, expected = IllegalStateException.class)
	public void aNodeForAFileThatCannotBeAnalysedIsAFailure() throws IOException {
		Path samples = Files.createDirectories(tempDir.resolve("samples"));
		Path broken = Files.write(samples.resolve("Broken.wav"), new byte[] { 1, 2, 3 });
		library = new AudioLibrary(new FileWaveDataProviderNode(samples.toFile()), SAMPLE_RATE);
		library.start();

		new WaveDetailsNode(library, broken.toString());
	}

	/**
	 * A node's own file is not one of its children, even when the library still holds
	 * a record of that path's earlier content, under which the file would otherwise be
	 * found, and the file can no longer be decoded to compare the two.
	 */
	@Test(timeout = 120000)
	public void aNodesOwnFileIsNotItsChild() throws IOException {
		Path samples = Files.createDirectories(tempDir.resolve("samples"));
		library = new AudioLibrary(new FileWaveDataProviderNode(samples.toFile()), SAMPLE_RATE);
		Random random = new Random(7);
		PackedCollection base = features(random, null);
		String path = addSample(samples.resolve("Tom.wav"), audio(random), false, features(random, base));
		String near = addSample(samples.resolve("Kick.wav"), audio(random), false, features(random, base));
		Files.write(Path.of(path), new byte[] { 1, 2, 3 });

		WaveDetailsNode node = new WaveDetailsNode(library, describe("current", features(random, base)),
				path, 20, Collections.emptySet());
		node.prepareChildren();
		Assert.assertEquals(List.of(near), node.getChildren().stream()
				.map(WaveDetailsNode::getResourcePath).toList());
	}

	/**
	 * Writes a mono WAV file of the given samples, optionally with a
	 * {@code LIST} metadata chunk ahead of its format chunk so that its bytes
	 * differ from a plain copy while its audio does not, and records details
	 * for it carrying the given features.
	 *
	 * @param file     where to write the file
	 * @param samples  the samples
	 * @param tagged   whether to add the metadata chunk
	 * @param features the features to record for the file
	 * @return the file's path
	 * @throws IOException if the file cannot be written
	 */
	private String addSample(Path file, double[] samples, boolean tagged,
							 PackedCollection features) throws IOException {
		Files.createDirectories(file.getParent());

		PackedCollection data = new PackedCollection(1, samples.length);
		data.set(0, samples);
		Assert.assertTrue(new WaveData(data, SAMPLE_RATE).save(file.toFile()));
		if (tagged) insertListChunk(file);

		String path = file.toString();
		library.include(describe(new FileWaveDataProvider(path).getIdentifier(), features));
		library.indexFile(file.toFile());
		return path;
	}

	/**
	 * Creates complete details for a sound of {@link #AUDIO_FRAMES} frames
	 * carrying the given features, which span the whole sound.
	 *
	 * @param identifier the content identifier
	 * @param features   the features
	 * @return the details
	 */
	private static WaveDetails describe(String identifier, PackedCollection features) {
		WaveDetails details = new WaveDetails(identifier, SAMPLE_RATE);
		details.setFrameCount(AUDIO_FRAMES);
		details.setFreqData(new PackedCollection(1));
		details.setFeatureSampleRate(FEATURE_FRAMES * SAMPLE_RATE / (double) AUDIO_FRAMES);
		details.setFeatureChannelCount(1);
		details.setFeatureBinCount(FEATURE_BINS);
		details.setFeatureFrameCount(FEATURE_FRAMES);
		details.setFeatureData(features);
		return details;
	}

	/**
	 * Inserts a {@code LIST/INFO} chunk naming an artist directly after the
	 * RIFF header of a WAV file, and corrects the RIFF size to match.
	 *
	 * @param file the WAV file
	 * @throws IOException if the file cannot be read or written
	 */
	private static void insertListChunk(Path file) throws IOException {
		byte[] wav = Files.readAllBytes(file);
		byte[] artist = "Someone\0".getBytes(StandardCharsets.US_ASCII);

		ByteBuffer chunk = ByteBuffer.allocate(20 + artist.length).order(ByteOrder.LITTLE_ENDIAN);
		chunk.put("LIST".getBytes(StandardCharsets.US_ASCII)).putInt(12 + artist.length);
		chunk.put("INFO".getBytes(StandardCharsets.US_ASCII));
		chunk.put("IART".getBytes(StandardCharsets.US_ASCII)).putInt(artist.length).put(artist);

		ByteBuffer out = ByteBuffer.allocate(wav.length + chunk.capacity()).order(ByteOrder.LITTLE_ENDIAN);
		out.put(wav, 0, 12).put(chunk.array()).put(wav, 12, wav.length - 12);
		out.putInt(4, out.capacity() - 8);
		Files.write(file, out.array());
	}

	/**
	 * Creates random audio samples in {@code [-0.5, 0.5]}.
	 *
	 * @param random source of the values
	 * @return the samples
	 */
	private static double[] audio(Random random) {
		double[] samples = new double[AUDIO_FRAMES];
		for (int i = 0; i < samples.length; i++) samples[i] = random.nextDouble() - 0.5;
		return samples;
	}

	/**
	 * Creates gaussian features.
	 *
	 * @param random   source of the values
	 * @param centroid features the result varies around, or {@code null} for
	 *                 features unrelated to any other
	 * @return a {@code [frames, bins]} feature collection
	 */
	private static PackedCollection features(Random random, PackedCollection centroid) {
		double[] values = new double[FEATURE_FRAMES * FEATURE_BINS];
		double[] center = centroid == null ? null : centroid.toArray(0, values.length);
		for (int i = 0; i < values.length; i++) {
			values[i] = center == null ? random.nextGaussian() : center[i] + 0.5 * random.nextGaussian();
		}

		PackedCollection features = new PackedCollection(FEATURE_FRAMES, FEATURE_BINS);
		features.set(0, values);
		return features;
	}
}
