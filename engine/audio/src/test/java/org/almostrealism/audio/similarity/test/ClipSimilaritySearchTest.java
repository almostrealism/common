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

package org.almostrealism.audio.similarity.test;

import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.CodeFeatures;
import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDataFeatureProvider;
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.audio.data.WaveDetailsNode;
import org.almostrealism.audio.data.WaveDetailsStore;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.audio.similarity.SimilaritySearch;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Covers searching a library with a clip that is not part of it: describing the clip on the
 * fly ({@link WaveDetailsFactory#forClip}),
 * scoring the library against that description ({@link SimilaritySearch#nearest}), and using it
 * as the root of a {@link WaveDetailsNode}.
 *
 * <p>The library holds tones at three pitches and a noise burst, described by a small spectral
 * feature provider. A query tone close in pitch to one of them, kept outside the library, must
 * find that tone first, and searching must leave the library exactly as it was.</p>
 */
public class ClipSimilaritySearchTest extends TestSuiteBase {

	/** Sample rate of the audio files and the library. */
	private static final int SAMPLE_RATE = 44100;

	/** Frames of audio in each file. */
	private static final int AUDIO_FRAMES = 22050;

	/** The identifier of the feature provider's model. */
	private static final String MODEL = "spectral-test";

	/** Temporary directory holding the library and the query. */
	private Path tempDir;

	/** The library under test. */
	private AudioLibrary library;

	/** Audio a test allocated, destroyed in {@link #tearDown()}. */
	private final List<Destroyable> audio = new ArrayList<>();

	/** Clip descriptions a test made, whose tensors are released in {@link #tearDown()}. */
	private final List<WaveDetails> descriptions = new ArrayList<>();

	/**
	 * Creates the temporary directory.
	 *
	 * @throws IOException if it cannot be created
	 */
	@Before
	public void setUp() throws IOException {
		tempDir = Files.createTempDirectory("clip-similarity-search");
	}

	/**
	 * Stops the library, releases the native memory behind the audio and clip descriptions the
	 * test made, and deletes the temporary directory.
	 *
	 * @throws IOException if the directory cannot be walked
	 */
	@After
	public void tearDown() throws IOException {
		if (library != null) library.stop();

		descriptions.forEach(WaveDetails::releaseAllData);
		descriptions.clear();
		audio.forEach(data -> data.destroy());
		audio.clear();

		if (tempDir != null && Files.exists(tempDir)) {
			try (Stream<Path> walk = Files.walk(tempDir)) {
				walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
			}
		}
	}

	/**
	 * A clip described on the fly carries the current model's features and nothing else: no
	 * identifier, no frequency data and no reference to its samples.
	 */
	@Test(timeout = 60000)
	public void clipIsDescribedWithFeaturesOnly() {
		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setFeatureProvider(new SpectralFeatureProvider());

		WaveDetails query = described(factory.forClip(clip(tone(233.0))));
		Assert.assertNull("a described clip has no identifier", query.getIdentifier());
		Assert.assertNotNull("the clip has features for the current model", query.getFeatures(MODEL));
		Assert.assertEquals(MODEL, query.getActiveModelIdentifier());
		Assert.assertNotNull(query.getFeatureData());
		Assert.assertNull("no frequency analysis is done for a query", query.getFreqData());
		Assert.assertNull("the clip's samples are not kept", query.getData());
		Assert.assertEquals(AUDIO_FRAMES, query.getFrameCount());
		Assert.assertTrue("the clip's sounding frames are known", query.getValidFeatureFrameCount() > 0);
	}

	/** Describing a clip needs a feature provider and audio at the factory's rate. */
	@Test(timeout = 60000)
	public void clipDescriptionRequiresFeaturesAtTheFactoryRate() {
		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		WaveData clip = clip(tone(233.0));
		assertRejects(IllegalStateException.class, () -> factory.forClip(clip));

		factory.setFeatureProvider(new SpectralFeatureProvider());
		assertRejects(IllegalArgumentException.class,
				() -> factory.forClip(track(new WaveData(tone(233.0), 22050))));
	}

	/**
	 * A factory with no feature provider cannot describe any clip, and says so the same way
	 * whatever it is given: a clip, a readable provider, an unreadable provider or no provider
	 * at all. The missing provider is checked before the input, so it is never mistaken for
	 * audio that could not be read.
	 *
	 * @throws IOException if the files cannot be written
	 */
	@Test(timeout = 60000)
	public void missingFeatureProviderIsRejectedForEveryInput() throws IOException {
		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		Assert.assertNull(factory.getFeatureProvider());

		WaveData clip = clip(tone(233.0));
		assertRejects(IllegalStateException.class, () -> factory.forClip(clip));

		FileWaveDataProvider readable = new FileWaveDataProvider(write(tempDir.resolve("Sound.wav"), tone(233.0)));
		Assert.assertTrue(readable.isReadable());
		assertRejects(IllegalStateException.class, () -> factory.forClip(readable));

		File garbage = Files.writeString(tempDir.resolve("Garbage.wav"), "not a sound").toFile();
		FileWaveDataProvider unreadable = new FileWaveDataProvider(garbage);
		Assert.assertFalse(unreadable.isReadable());
		assertRejects(IllegalStateException.class, () -> factory.forClip(unreadable));

		assertRejects(IllegalStateException.class, () -> factory.forClip((WaveDataProvider) null));
	}

	/**
	 * Describing a provider's audio at another rate destroys the resampled copy made for the
	 * description, which nothing else holds, and leaves the provider's own audio intact; audio
	 * already at the factory's rate is the provider's shared data and is never destroyed.
	 */
	@Test(timeout = 60000)
	public void providerClipReleasesOnlyItsResampledCopy() throws IOException {
		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setFeatureProvider(new SpectralFeatureProvider());

		File halfRate = tempDir.resolve("HalfRate.wav").toFile();
		write(halfRate.toPath(), tone(233.0), SAMPLE_RATE / 2);
		RecordingProvider resampling = new RecordingProvider(halfRate);
		WaveDetails resampled = described(factory.forClip(resampling));
		Assert.assertNotNull("audio at another rate is described", resampled);
		Assert.assertEquals(SAMPLE_RATE, resampled.getSampleRate());
		Assert.assertEquals("the copy is twice as long at twice the rate", 2 * AUDIO_FRAMES, resampled.getFrameCount());
		Assert.assertNotNull(resampled.getFeatures(MODEL));
		Assert.assertNotSame("a resampled copy was made", resampling.get(), resampling.supplied);
		Assert.assertNull("the resampled copy is destroyed", resampling.supplied.getData());
		Assert.assertNotNull("the provider's own audio is kept", resampling.get().getData());

		RecordingProvider sameRate = new RecordingProvider(write(tempDir.resolve("SameRate.wav"), tone(233.0)));
		Assert.assertNotNull(described(factory.forClip(sameRate)));
		Assert.assertSame("audio at the factory's rate is the provider's own", sameRate.get(), sameRate.supplied);
		Assert.assertNotNull("the provider's shared audio is not destroyed", sameRate.supplied.getData());
	}

	/**
	 * Searching around a clip through a store's nearest-neighbor index hands the index the
	 * clip's pooled embedding while it is live, and releases that temporary once the index has
	 * answered, so repeated indexed searches do not accumulate native memory.
	 *
	 * @throws IOException if the library folder cannot be created
	 */
	@Test(timeout = 60000)
	public void indexedSearchReleasesThePooledQueryEmbedding() throws IOException {
		Path samples = tempDir.resolve("indexed");
		Files.createDirectories(samples);
		RecordingIndexStore store = new RecordingIndexStore();
		library = new AudioLibrary(new FileWaveDataProviderNode(samples.toFile()), SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new SpectralFeatureProvider());

		WaveDetails query = described(library.getWaveDetailsFactory().forClip(clip(tone(233.0))));
		Assert.assertTrue("an empty index answers nothing",
				new SimilaritySearch(library).nearest(query, 4, Set.of()).isEmpty());

		Assert.assertEquals("the index was asked once", 1, store.queries.size());
		Assert.assertTrue("the index saw a live embedding", store.liveWhenQueried.get(0));
		Assert.assertTrue("the pooled embedding is released after the search", store.queries.get(0).isDestroyed());
		Assert.assertNotNull("the query's own features are untouched", query.getFeatureData());
	}

	/**
	 * Searching a store-backed library reads each candidate as a snapshot the search alone owns,
	 * so the search must release every snapshot it scored once it has ranked them, rather than
	 * leave their feature tensors for the collector; the records the store holds are untouched
	 * and the ranking is unaffected.
	 *
	 * @throws IOException if the library folder cannot be created
	 */
	@Test(timeout = 60000)
	public void storeBackedSearchReleasesTheSnapshotsItScores() throws IOException {
		Path samples = tempDir.resolve("stored");
		Files.createDirectories(samples);

		WaveDetailsFactory describer = new WaveDetailsFactory(SAMPLE_RATE);
		describer.setFeatureProvider(new SpectralFeatureProvider());
		Map<String, WaveDetails> stored = new LinkedHashMap<>();
		for (double frequency : new double[] { 220.0, 880.0, 3520.0 }) {
			stored.put("tone-" + (int) frequency, described(describer.forClip(clip(tone(frequency)))));
		}

		SnapshotStore store = new SnapshotStore(stored);
		library = new AudioLibrary(new FileWaveDataProviderNode(samples.toFile()), SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new SpectralFeatureProvider());
		Assert.assertEquals(stored.keySet(), library.getAllIdentifiers());

		WaveDetails query = described(library.getWaveDetailsFactory().forClip(clip(tone(233.0))));
		for (int run = 0; run < 2; run++) {
			List<WaveDetailsStore.NeighborResult> matches = ranked(query, 3);
			Assert.assertEquals("every stored sound is ranked: " + matches, 3, matches.size());
			Assert.assertEquals("the closest pitch ranks first: " + matches, "tone-220", matches.get(0).identifier());
		}

		Assert.assertEquals("each search reads every stored sound once", 6, store.snapshots.size());
		assertAllReleased(store, stored);
		Assert.assertNotNull("the query's own features are untouched", query.getFeatureData());
	}

	/**
	 * A store-backed library hands each child of a root a snapshot that the tree alone owns, so
	 * destroying the root releases every snapshot read for it, the children's included, while
	 * the records the store holds are kept. When computing the first level fails after the
	 * snapshots were read, they are released before the failure reaches the caller.
	 *
	 * @throws IOException if the files cannot be written
	 */
	@Test(timeout = 120000)
	public void clipRootReleasesTheSnapshotsReadForItsTree() throws IOException {
		Map<String, WaveDetails> stored = new LinkedHashMap<>();
		List<File> files = storedTones(stored);

		SnapshotStore store = new SnapshotStore(stored);
		boolean[] failSecondRanking = { false };
		int[] rankings = { 0 };
		library = new AudioLibrary(new FileWaveDataProviderNode(files.get(0).getParentFile()), SAMPLE_RATE, store) {
			@Override
			public Map<String, Double> getNearestSimilarities(WaveDetails details, int candidates,
															  Set<String> excluded) {
				if (failSecondRanking[0] && ++rankings[0] > 1) throw new IllegalStateException("ranking failed");
				return super.getNearestSimilarities(details, candidates, excluded);
			}
		};
		library.getWaveDetailsFactory().setFeatureProvider(new SpectralFeatureProvider());
		files.forEach(library::indexFile);

		File query = write(tempDir.resolve("outside/Query.wav"), tone(233.0));
		WaveDetailsNode root = WaveDetailsNode.forClip(library,
				new FileWaveDataProvider(query.getPath()), query.getPath(), 3);
		Assert.assertEquals("every stored sound is a child", 3, root.getChildren().size());

		List<WaveDetails> childDetails = root.getChildren().stream().map(WaveDetailsNode::getDetails).toList();
		for (WaveDetails child : childDetails) {
			Assert.assertTrue("a child holds a snapshot of the store",
					store.snapshots.stream().anyMatch(snapshot -> snapshot == child));
			Assert.assertFalse("a child's snapshot is live while the root is",
					child.getFeatures(MODEL).getFeatureData().isDestroyed());
		}

		root.destroy();
		assertAllReleased(store, stored);

		// Three sounds for four places: the first level is ranked again, which fails
		failSecondRanking[0] = true;
		store.snapshots.clear();
		assertRejects(IllegalStateException.class, () -> WaveDetailsNode.forClip(library,
				new FileWaveDataProvider(query.getPath()), query.getPath(), 4));
		Assert.assertEquals("the failed root ranked twice", 2, rankings[0]);
		Assert.assertFalse("the failed root read snapshots", store.snapshots.isEmpty());
		assertAllReleased(store, stored);
	}

	/**
	 * A node destroyed while its children are being computed, as Explore's columns do when a
	 * new root replaces one whose next column is still filling, keeps the details that
	 * computation reads until it ends, and everything is then released, the children just
	 * computed included. A destroyed node computes no children.
	 *
	 * @throws IOException if the files cannot be written
	 */
	@Test(timeout = 120000)
	public void nodeDestroyedWhileItsChildrenAreComputedIsReleasedAfterwards() throws IOException {
		Map<String, WaveDetails> stored = new LinkedHashMap<>();
		List<File> files = storedTones(stored);
		SnapshotStore store = new SnapshotStore(stored);
		WaveDetailsNode[] replaced = new WaveDetailsNode[1];
		List<Boolean> keptWhileRead = new ArrayList<>();

		library = new AudioLibrary(new FileWaveDataProviderNode(files.get(0).getParentFile()), SAMPLE_RATE, store) {
			@Override
			public Map<String, Double> getNearestSimilarities(WaveDetails details, int candidates,
															  Set<String> excluded) {
				if (replaced[0] != null) {
					// From another thread, as the JavaFX thread does, and without waiting for this one
					CompletableFuture.runAsync(replaced[0]::destroy).join();
					keptWhileRead.add(!details.getFeatures(MODEL).getFeatureData().isDestroyed());
				}

				return super.getNearestSimilarities(details, candidates, excluded);
			}
		};
		library.getWaveDetailsFactory().setFeatureProvider(new SpectralFeatureProvider());
		files.forEach(library::indexFile);

		// One child per node, so that the child has sounds left to list itself
		File query = write(tempDir.resolve("outside/Query.wav"), tone(233.0));
		WaveDetailsNode root = WaveDetailsNode.forClip(library,
				new FileWaveDataProvider(query.getPath()), query.getPath(), 1);
		WaveDetailsNode child = root.getChildren().iterator().next();
		int read = store.snapshots.size();

		replaced[0] = root;
		child.prepareChildren();
		Assert.assertEquals("the details being read outlive the destroy", List.of(true), keptWhileRead);
		Assert.assertTrue("the child's column was computed", store.snapshots.size() > read);
		assertAllReleased(store, stored);

		read = store.snapshots.size();
		child.prepareChildren();
		Assert.assertTrue("a destroyed node lists nothing", child.getChildren().isEmpty());
		Assert.assertEquals("a destroyed node reads nothing", read, store.snapshots.size());
	}

	/**
	 * Writes three tones to a folder of their own and describes each, for a store to hold.
	 *
	 * @param stored receives the description of each tone, by identifier
	 * @return the tones' files
	 * @throws IOException if the files cannot be written
	 */
	private List<File> storedTones(Map<String, WaveDetails> stored) throws IOException {
		Path samples = Files.createDirectories(tempDir.resolve("stored"));
		WaveDetailsFactory describer = new WaveDetailsFactory(SAMPLE_RATE);
		describer.setFeatureProvider(new SpectralFeatureProvider());

		List<File> files = new ArrayList<>();
		for (double frequency : new double[] { 220.0, 880.0, 3520.0 }) {
			File file = write(samples.resolve("Tone" + (int) frequency + ".wav"), tone(frequency));
			files.add(file);
			stored.put(FileWaveDataProvider.computeIdentifier(file),
					described(describer.forClip(clip(tone(frequency)))));
		}

		return files;
	}

	/**
	 * Asserts that every snapshot the store handed out has been released and that every record
	 * the store holds has not.
	 *
	 * @param store  the store
	 * @param stored the records the store holds
	 */
	private static void assertAllReleased(SnapshotStore store, Map<String, WaveDetails> stored) {
		for (WaveDetails snapshot : store.snapshots) {
			Assert.assertTrue(snapshot.getIdentifier() + " snapshot's features are released",
					snapshot.getFeatures(MODEL).getFeatureData().isDestroyed());
		}

		for (Map.Entry<String, WaveDetails> record : stored.entrySet()) {
			Assert.assertFalse("the stored features of " + record.getKey() + " are kept",
					record.getValue().getFeatures(MODEL).getFeatureData().isDestroyed());
		}
	}

	/**
	 * After a change of feature model, a sound the library has analysed only for the earlier
	 * model cannot be compared with a clip until it is analysed again, so it is neither scored by a search
	 * around the clip nor listed among the children of a root made from it.
	 *
	 * @throws IOException if the files cannot be written
	 */
	@Test(timeout = 120000)
	public void soundsOfAnEarlierModelAreNotListed() throws IOException {
		Path samples = startLibrary(folder -> new AudioLibrary(new FileWaveDataProviderNode(folder), SAMPLE_RATE));
		String low = addSample(samples.resolve("Low.wav"), tone(220.0));

		library.getWaveDetailsFactory().setFeatureProvider(new SpectralFeatureProvider() {
			@Override
			public String getModelIdentifier() { return "earlier-model"; }
		});
		String waiting = addSample(samples.resolve("Waiting.wav"), tone(233.0));
		library.getWaveDetailsFactory().setFeatureProvider(new SpectralFeatureProvider());
		Assert.assertTrue("the library still lists the sound as analysed",
				library.getAllIdentifiers().contains(new FileWaveDataProvider(waiting).getIdentifier()));

		FileWaveDataProvider query = new FileWaveDataProvider(
				write(tempDir.resolve("outside/Query.wav"), tone(233.0)).getPath());
		WaveDetails clip = described(library.getWaveDetailsFactory().forClip(query));
		Assert.assertEquals("only the analysed sound is ranked",
				List.of(new FileWaveDataProvider(low).getIdentifier()),
				ranked(clip, 4).stream().map(WaveDetailsStore.NeighborResult::identifier).toList());

		WaveDetailsNode root = WaveDetailsNode.forClip(library, query, query.getResourcePath(), 20);
		described(root.getDetails());
		Assert.assertEquals("only the analysed sound is a child", List.of(low),
				root.getChildren().stream().map(WaveDetailsNode::getResourcePath).toList());
	}

	/**
	 * Sounds that score the same against a clip are listed in order of identifier among the
	 * children of a root, so repeating a search gives the same list.
	 *
	 * @throws IOException if the files cannot be written
	 */
	@Test(timeout = 120000)
	public void equallySimilarSoundsKeepOneOrder() throws IOException {
		Path samples = startLibrary(folder -> new AudioLibrary(new FileWaveDataProviderNode(folder), SAMPLE_RATE) {
			@Override
			public Map<String, Double> getNearestSimilarities(WaveDetails details, int candidates,
															  Set<String> excluded) {
				// Every sound equally similar, handed over in the reverse of the expected order
				Map<String, Double> scores = new LinkedHashMap<>();
				getAllIdentifiers().stream().sorted(Comparator.reverseOrder()).forEach(id -> scores.put(id, 0.5));
				return scores;
			}
		});

		for (int i = 0; i < 6; i++) {
			addSample(samples.resolve("Tone" + i + ".wav"), tone(220.0 + 40.0 * i));
		}

		FileWaveDataProvider query = new FileWaveDataProvider(
				write(tempDir.resolve("outside/Query.wav"), tone(233.0)).getPath());
		WaveDetailsNode root = WaveDetailsNode.forClip(library, query, query.getResourcePath(), 4);
		described(root.getDetails());
		Assert.assertEquals("the first four identifiers are listed, in order",
				library.getAllIdentifiers().stream().sorted().limit(4).toList(),
				root.getChildren().stream().map(child -> child.getDetails().getIdentifier()).toList());
	}

	/**
	 * Audio that cannot be read describes nothing, whether its header or only its samples
	 * cannot be read; any other failure to supply it is thrown, so a missing description
	 * always means the clip itself could not be used.
	 *
	 * @throws IOException if the files cannot be written
	 */
	@Test(timeout = 60000)
	public void onlyUnreadableAudioIsNotDescribed() throws IOException {
		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE);
		factory.setFeatureProvider(new SpectralFeatureProvider());

		File garbage = Files.writeString(tempDir.resolve("Garbage.wav"), "not a sound").toFile();
		FileWaveDataProvider unreadable = new FileWaveDataProvider(garbage);
		Assert.assertFalse("a file whose header cannot be read is not readable", unreadable.isReadable());
		FileWaveDataProvider.forgetFile(garbage);
		Assert.assertNull("a file with no readable header", factory.forClip(unreadable));

		File sound = write(tempDir.resolve("Sound.wav"), tone(233.0));
		Assert.assertNull("a file whose samples cannot be read", factory.forClip(
				failingProvider(sound, new UncheckedIOException(new IOException("truncated")))));
		assertRejects(IllegalStateException.class, () -> factory.forClip(
				failingProvider(sound, new IllegalStateException("not the file"))));

		File otherRate = write(tempDir.resolve("OtherRate.wav"), tone(233.0), SAMPLE_RATE / 2);
		Assert.assertNull("a file at another rate whose samples cannot be read", factory.forClip(
				failingProvider(otherRate, new UncheckedIOException(new IOException("truncated")))));
		assertRejects(IllegalStateException.class, () -> factory.forClip(
				failingProvider(otherRate, new IllegalStateException("not the file"))));
	}

	/**
	 * Audio that cannot be read is reported with the failure behind it, whether its header or
	 * only its samples cannot be read, so a fault in a decoder can be told from a damaged file.
	 *
	 * @throws IOException if the files cannot be written
	 */
	@Test(timeout = 60000)
	public void unreadableAudioIsReportedWithItsCause() throws IOException {
		List<Throwable> reported = new ArrayList<>();
		WaveDetailsFactory factory = new WaveDetailsFactory(SAMPLE_RATE) {
			@Override
			public void warn(String message, Throwable ex) { reported.add(ex); }
		};
		factory.setFeatureProvider(new SpectralFeatureProvider());

		UncheckedIOException failure = new UncheckedIOException(
				new IOException("Malformed audio file", new ArrayIndexOutOfBoundsException("decoder")));
		File sound = write(tempDir.resolve("Sound.wav"), tone(233.0));
		Assert.assertNull(factory.forClip(failingProvider(sound, failure)));
		Assert.assertEquals("unreadable samples", List.of(failure), reported);

		File garbage = Files.writeString(tempDir.resolve("Garbage.wav"), "not a sound").toFile();
		reported.clear();
		Assert.assertFalse(new FileWaveDataProvider(garbage) {
			@Override
			public void warn(String message, Throwable ex) { reported.add(ex); }
		}.isReadable());
		Assert.assertEquals("unreadable header", 1, reported.size());
		Assert.assertTrue("the failure itself: " + reported, reported.get(0) instanceof UncheckedIOException);
	}

	/**
	 * Returns a provider of a file whose header can be read but whose samples cannot.
	 *
	 * @param file    the file
	 * @param failure what loading the samples fails with
	 * @return the provider
	 */
	private static FileWaveDataProvider failingProvider(File file, RuntimeException failure) {
		return new FileWaveDataProvider(file) {
			@Override
			protected WaveData load() { throw failure; }
		};
	}

	/**
	 * When the library's records cannot be read, the search for the sounds most like one of
	 * the library's own fails just as a search by a clip does, while the pass that fills in a
	 * sound's similarity map keeps what it has and carries on.
	 *
	 * @throws IOException if the library folder cannot be created
	 */
	@Test(timeout = 60000)
	public void failedLibrarySoundSearchIsNotReportedAsNoMatches() throws IOException {
		startUnreadableLibrary();

		WaveDetails sound = described(new WaveDetails("library-sound", SAMPLE_RATE));
		sound.getSimilarities().put("scored-earlier", 0.5);
		assertRejects(IllegalStateException.class,
				() -> library.getNearestSimilarities(sound, 4, Set.of()));
		Assert.assertEquals("scores computed earlier are kept", Map.of("scored-earlier", 0.5),
				library.computeSimilarities(sound).getSimilarities());
	}

	/**
	 * When the library's records cannot be read, a search by a clip fails rather than
	 * reporting that nothing matches.
	 *
	 * @throws IOException if the library folder cannot be created
	 */
	@Test(timeout = 60000)
	public void failedClipSearchIsNotReportedAsNoMatches() throws IOException {
		startUnreadableLibrary();

		WaveDetails query = described(library.getWaveDetailsFactory().forClip(clip(tone(233.0))));
		assertRejects(IllegalStateException.class, () -> library.getNearestSimilarities(query, 4, Set.of()));
	}

	/**
	 * A {@link WaveDetailsStore} over fixed records with no nearest-neighbor index, which, like a
	 * persistent store, hands out a new caller-owned snapshot (with its own copy of the features)
	 * on every read and remembers each one.
	 */
	private static final class SnapshotStore implements WaveDetailsStore {
		/** The records, by identifier; never handed out themselves. */
		private final Map<String, WaveDetails> records;
		/** Every snapshot returned by {@link #get}. */
		private final List<WaveDetails> snapshots = new ArrayList<>();

		/**
		 * Creates a store over the given records.
		 *
		 * @param records the records, by identifier
		 */
		SnapshotStore(Map<String, WaveDetails> records) {
			this.records = records;
		}

		@Override
		public WaveDetails get(String identifier) {
			WaveDetails record = records.get(identifier);
			if (record == null) return null;

			WaveFeatures features = record.getFeatures(MODEL);
			WaveDetails snapshot = new WaveDetails(identifier, record.getSampleRate());
			snapshot.setFrameCount(record.getFrameCount());
			snapshot.putFeatures(new WaveFeatures(MODEL, features.getFeatureSampleRate(),
					features.getFeatureChannelCount(), features.getFeatureBinCount(),
					features.getFeatureFrameCount(), features.getFeatureData().clone()));
			snapshot.setActiveModelIdentifier(MODEL);
			snapshots.add(snapshot);
			return snapshot;
		}

		@Override public List<NeighborResult> searchNeighbors(PackedCollection queryVector, int topK) { return List.of(); }
		@Override public int indexedEmbeddingCount() { return 0; }
		@Override public Set<String> allIdentifiers() { return records.keySet(); }
		@Override public int size() { return records.size(); }
		@Override public boolean containsKey(String identifier) { return records.containsKey(identifier); }
		@Override public void put(String identifier, WaveDetails details) { }
		@Override public void put(String identifier, WaveDetails details, PackedCollection embeddingVector) { }
		@Override public void delete(String identifier) { }
		@Override public boolean hasEmbedding(String identifier) { return false; }
		@Override public void insertEmbedding(String identifier, PackedCollection embeddingVector) { }
		@Override public void flush() { }
		@Override public void close() { }
	}

	/**
	 * A {@link WaveDetailsStore} with no records whose nearest-neighbor index reports full
	 * coverage and answers nothing, recording every query vector it is given.
	 */
	private static final class RecordingIndexStore implements WaveDetailsStore {
		/** Every query vector passed to {@link #searchNeighbors}. */
		private final List<PackedCollection> queries = new ArrayList<>();
		/** Whether each query vector was live when it was passed. */
		private final List<Boolean> liveWhenQueried = new ArrayList<>();

		@Override
		public List<NeighborResult> searchNeighbors(PackedCollection queryVector, int topK) {
			queries.add(queryVector);
			liveWhenQueried.add(!queryVector.isDestroyed());
			return List.of();
		}

		@Override public int indexedEmbeddingCount() { return 1; }
		@Override public Set<String> allIdentifiers() { return Set.of(); }
		@Override public int size() { return 0; }
		@Override public boolean containsKey(String identifier) { return false; }
		@Override public WaveDetails get(String identifier) { return null; }
		@Override public void put(String identifier, WaveDetails details) { }
		@Override public void put(String identifier, WaveDetails details, PackedCollection embeddingVector) { }
		@Override public void delete(String identifier) { }
		@Override public boolean hasEmbedding(String identifier) { return false; }
		@Override public void insertEmbedding(String identifier, PackedCollection embeddingVector) { }
		@Override public void flush() { }
		@Override public void close() { }
	}

	/** A file provider that remembers the audio it last supplied for a given sample rate. */
	private static final class RecordingProvider extends FileWaveDataProvider {
		/** The audio last returned by {@link #get(int)}. */
		private WaveData supplied;

		/**
		 * Creates a provider for the given file.
		 *
		 * @param file the audio file
		 */
		RecordingProvider(File file) {
			super(file);
		}

		@Override
		public WaveData get(int sampleRate) {
			supplied = super.get(sampleRate);
			return supplied;
		}
	}

	/**
	 * Asserts that an action throws an exception of the given type.
	 *
	 * @param type   the expected exception type
	 * @param action the action
	 */
	private static void assertRejects(Class<? extends RuntimeException> type, Runnable action) {
		try {
			action.run();
		} catch (RuntimeException e) {
			Assert.assertTrue("expected " + type.getSimpleName() + " but got " + e, type.isInstance(e));
			return;
		}

		Assert.fail("expected " + type.getSimpleName());
	}

	/**
	 * A tone outside the library finds the library's tone closest in pitch first, by its
	 * scores and as the first child of a {@link WaveDetailsNode} rooted at it, and the
	 * search neither adds the clip to the library nor stores a score on the library's items.
	 */
	@Test(timeout = 120000)
	public void externalClipFindsTheClosestLibrarySound() throws IOException {
		Path samples = startLibrary(folder -> new AudioLibrary(new FileWaveDataProviderNode(folder), SAMPLE_RATE));

		String low = addSample(samples.resolve("Low.wav"), tone(220.0));
		addSample(samples.resolve("Mid.wav"), tone(880.0));
		addSample(samples.resolve("High.wav"), tone(3520.0));
		addSample(samples.resolve("Noise.wav"), noise(new Random(7)));
		Set<String> before = new HashSet<>(library.getAllIdentifiers());
		Assert.assertEquals(4, before.size());

		File query = write(tempDir.resolve("outside/Query.wav"), tone(233.0));
		String lowId = new FileWaveDataProvider(low).getIdentifier();

		WaveDetails clip = described(library.getWaveDetailsFactory().forClip(new FileWaveDataProvider(query.getPath())));
		List<WaveDetailsStore.NeighborResult> matches = ranked(clip, 4);
		Assert.assertEquals("every library sound is ranked: " + matches, 4, matches.size());
		Assert.assertEquals("the closest pitch ranks first: " + matches, lowId, matches.get(0).identifier());
		for (int i = 1; i < matches.size(); i++) {
			Assert.assertTrue("matches are in descending order: " + matches,
					matches.get(i - 1).similarity() >= matches.get(i).similarity());
		}

		WaveDetailsNode closest = new WaveDetailsNode(library, clip, query.getPath(), 1, Set.of());
		closest.prepareChildren();
		Assert.assertEquals("asking for fewer returns the best ones", List.of(low),
				closest.getChildren().stream().map(WaveDetailsNode::getResourcePath).toList());

		WaveDetailsNode root = new WaveDetailsNode(library, clip, query.getPath(), 20, Set.of());
		root.prepareChildren();
		List<String> children = root.getChildren().stream().map(WaveDetailsNode::getResourcePath).toList();
		Assert.assertEquals("every library sound is a child: " + children, 4, children.size());
		Assert.assertEquals("the closest pitch is the first child: " + children, low, children.get(0));

		Assert.assertEquals("the clip is not added to the library", before, library.getAllIdentifiers());
		for (String id : before) {
			Assert.assertFalse("no score against the clip is stored on " + id,
					library.get(id).getSimilarities().containsKey(null));
		}
	}

	/**
	 * {@link WaveDetailsNode#forClip} describes a clip outside the library and returns a root
	 * whose first level is already computed, closest pitch first, with the clip's file as its
	 * resource path. The root owns the described clip: destroying it releases the clip's
	 * features, while destroying a child (a library sound) releases nothing. When ranking the
	 * library fails, the failure reaches the caller and the described clip's features are
	 * released, since no root is returned to release them.
	 */
	@Test(timeout = 120000)
	public void clipRootListsTheClosestSoundAndReleasesOnFailure() throws IOException {
		List<PackedCollection> describedFeatures = new ArrayList<>();
		Runnable[] ranking = { () -> { } };
		Path samples = startLibrary(folder -> new AudioLibrary(new FileWaveDataProviderNode(folder), SAMPLE_RATE) {
			@Override
			public Map<String, Double> getNearestSimilarities(WaveDetails details, int candidates,
															  Set<String> excluded) {
				PackedCollection features = details.getFeatureData();
				if (describedFeatures.stream().noneMatch(known -> known == features)) describedFeatures.add(features);
				ranking[0].run();
				return super.getNearestSimilarities(details, candidates, excluded);
			}
		});

		String low = addSample(samples.resolve("Low.wav"), tone(220.0));
		addSample(samples.resolve("High.wav"), tone(3520.0));
		File query = write(tempDir.resolve("outside/Query.wav"), tone(233.0));

		WaveDetailsNode root = WaveDetailsNode.forClip(library,
				new FileWaveDataProvider(query.getPath()), query.getPath(), 20);
		described(root.getDetails());
		Assert.assertEquals(query.getPath(), root.getResourcePath());
		List<String> children = root.getChildren().stream().map(WaveDetailsNode::getResourcePath).toList();
		Assert.assertEquals("the closest pitch is the first child: " + children, low, children.get(0));
		Assert.assertFalse("a returned root keeps its features until it is destroyed",
				describedFeatures.get(0).isDestroyed());

		WaveDetailsNode child = root.getChildren().iterator().next();
		PackedCollection childFeatures = child.getDetails().getFeatureData();
		Assert.assertNotNull("the library sound has features", childFeatures);
		child.destroy();
		Assert.assertFalse("destroying a library sound's node releases nothing", childFeatures.isDestroyed());

		root.destroy();
		Assert.assertTrue("destroying the root releases the described clip's features",
				describedFeatures.get(0).isDestroyed());
		Assert.assertFalse("destroying the root leaves the library's sounds", childFeatures.isDestroyed());

		ranking[0] = () -> { throw new IllegalStateException("ranking failed"); };
		assertRejects(IllegalStateException.class, () -> WaveDetailsNode.forClip(library,
				new FileWaveDataProvider(query.getPath()), query.getPath(), 20));
		Assert.assertEquals("the clip was described again", 2, describedFeatures.size());
		Assert.assertTrue("the failed root's features are released", describedFeatures.get(1).isDestroyed());

		ranking[0] = () -> { throw new OutOfMemoryError("ranking ran out of memory"); };
		Assert.assertThrows(OutOfMemoryError.class, () -> WaveDetailsNode.forClip(library,
				new FileWaveDataProvider(query.getPath()), query.getPath(), 20));
		Assert.assertEquals("the clip was described a third time", 3, describedFeatures.size());
		Assert.assertTrue("an error releases them as well", describedFeatures.get(2).isDestroyed());
	}

	/**
	 * A root is made from a clip's file as it is now, without the caller forgetting anything:
	 * a file that could not be read is described once a sound is saved in its place, and one
	 * whose sound is replaced by another is ranked by the new sound, even through a provider
	 * that had read the old one.
	 *
	 * @throws IOException if the files cannot be written
	 */
	@Test(timeout = 120000)
	public void clipRootReadsAFileSavedAgain() throws IOException {
		Path samples = startLibrary(folder -> new AudioLibrary(new FileWaveDataProviderNode(folder), SAMPLE_RATE));
		String low = addSample(samples.resolve("Low.wav"), tone(220.0));
		String high = addSample(samples.resolve("High.wav"), tone(3520.0));

		Path saved = Files.createDirectories(tempDir.resolve("outside")).resolve("Saved.wav");
		FileWaveDataProvider provider = new FileWaveDataProvider(
				Files.writeString(saved, "not a sound").toString());
		Assert.assertNull("a file that is not a sound has no root",
				WaveDetailsNode.forClip(library, provider, provider.getResourcePath(), 1));

		write(saved, tone(233.0));
		assertClosest(low, provider);

		write(saved, tone(3400.0));
		assertClosest(high, provider);
	}

	/**
	 * Asserts which library sound a root made from the given provider's file lists as closest.
	 *
	 * @param expected the path of the library sound
	 * @param clip     the provider of the clip's audio
	 */
	private void assertClosest(String expected, FileWaveDataProvider clip) {
		WaveDetailsNode root = WaveDetailsNode.forClip(library, clip, clip.getResourcePath(), 1);
		Assert.assertNotNull("the sound saved in its place is read", root);
		described(root.getDetails());
		Assert.assertEquals(List.of(expected),
				root.getChildren().stream().map(WaveDetailsNode::getResourcePath).toList());
	}

	/**
	 * The library's own copy of a clip is not listed as similar to it, under the clip's name or
	 * another one, in the root's column or in a deeper one, just as a library sound's copies are
	 * not. The next closest sound is listed first instead.
	 */
	@Test(timeout = 120000)
	public void copiesOfTheClipAreNotListed() throws IOException {
		Path samples = startLibrary(folder -> new AudioLibrary(new FileWaveDataProviderNode(folder), SAMPLE_RATE));

		String renamed = addSample(samples.resolve("Renamed.wav"), tone(233.0));
		String low = addSample(samples.resolve("Low.wav"), tone(220.0));
		String high = addSample(samples.resolve("High.wav"), tone(3520.0));
		File query = write(tempDir.resolve("outside/Query.wav"), tone(233.0));
		Assert.assertEquals("the library holds a copy of the clip",
				FileWaveDataProvider.computeIdentifier(new File(renamed)),
				FileWaveDataProvider.computeIdentifier(query));

		WaveDetailsNode root = WaveDetailsNode.forClip(library,
				new FileWaveDataProvider(query.getPath()), query.getPath(), 1);
		described(root.getDetails());
		Assert.assertEquals("the copy is not its own closest match", List.of(low),
				root.getChildren().stream().map(WaveDetailsNode::getResourcePath).toList());

		WaveDetailsNode child = root.getChildren().iterator().next();
		child.prepareChildren();
		Assert.assertEquals("the copy is not listed in the next column either", List.of(high),
				child.getChildren().stream().map(WaveDetailsNode::getResourcePath).toList());
	}

	/**
	 * Scores the library's items against a clip and puts them in order, as the children of a
	 * {@link WaveDetailsNode} are.
	 *
	 * @param query      the described clip
	 * @param candidates how many nearest items to score, when the store has an index of them
	 * @return the scored items, most similar first
	 */
	private List<WaveDetailsStore.NeighborResult> ranked(WaveDetails query, int candidates) {
		return SimilaritySearch.mostSimilarFirst(new SimilaritySearch(library).nearest(query, candidates, Set.of()));
	}

	/**
	 * Makes a library whose only record cannot be read the test's library.
	 *
	 * @throws IOException if the library folder cannot be created
	 */
	private void startUnreadableLibrary() throws IOException {
		startLibrary(folder -> new AudioLibrary(new FileWaveDataProviderNode(folder), SAMPLE_RATE) {
			@Override
			public Set<String> getAllIdentifiers() { return Set.of("unreadable"); }

			@Override
			public WaveDetails get(String identifier) { throw new IllegalStateException("record lost"); }
		});
	}

	/**
	 * Creates the library folder, makes the library created over it the test's library and
	 * gives it a {@link SpectralFeatureProvider}.
	 *
	 * @param create creates the library over the folder
	 * @return the library's folder
	 * @throws IOException if the folder cannot be created
	 */
	private Path startLibrary(Function<File, AudioLibrary> create) throws IOException {
		Path samples = Files.createDirectories(tempDir.resolve("samples"));
		library = create.apply(samples.toFile());
		library.getWaveDetailsFactory().setFeatureProvider(new SpectralFeatureProvider());
		return samples;
	}

	/**
	 * Writes a WAV file of the given samples into the library folder and records its analysed
	 * details.
	 *
	 * @param file    where to write the file
	 * @param samples the samples
	 * @return the file's path
	 * @throws IOException if the file cannot be written
	 */
	private String addSample(Path file, PackedCollection samples) throws IOException {
		write(file, samples);
		String path = file.toString();
		library.include(library.getWaveDetailsFactory().forProvider(new FileWaveDataProvider(path)));
		library.indexFile(file.toFile());
		return path;
	}

	/**
	 * Writes a mono WAV file of the given samples at {@link #SAMPLE_RATE}, destroying the
	 * samples once they are written.
	 *
	 * @param file    where to write the file
	 * @param samples the samples
	 * @return the file
	 * @throws IOException if the folder cannot be created
	 */
	private static File write(Path file, PackedCollection samples) throws IOException {
		return write(file, samples, SAMPLE_RATE);
	}

	/**
	 * Writes a mono WAV file of the given samples at the given rate, destroying the samples
	 * once they are written.
	 *
	 * @param file       where to write the file
	 * @param samples    the samples
	 * @param sampleRate the rate the file declares
	 * @return the file
	 * @throws IOException if the folder cannot be created
	 */
	private static File write(Path file, PackedCollection samples, int sampleRate) throws IOException {
		Files.createDirectories(file.getParent());
		WaveData data = new WaveData(samples.reshape(1, AUDIO_FRAMES), sampleRate);
		try {
			Assert.assertTrue(data.save(file.toFile()));
		} finally {
			data.destroy();
		}

		return file.toFile();
	}

	/**
	 * Wraps samples as a clip at {@link #SAMPLE_RATE} that is destroyed when the test ends.
	 *
	 * @param samples the samples
	 * @return the clip
	 */
	private WaveData clip(PackedCollection samples) {
		return track(new WaveData(samples, SAMPLE_RATE));
	}

	/**
	 * Records audio to be destroyed when the test ends.
	 *
	 * @param data the audio
	 * @param <T>  the type of the audio
	 * @return {@code data}
	 */
	private <T extends Destroyable> T track(T data) {
		audio.add(data);
		return data;
	}

	/**
	 * Records a clip description whose tensors are released when the test ends.
	 *
	 * @param details the description, possibly {@code null}
	 * @return {@code details}
	 */
	private WaveDetails described(WaveDetails details) {
		if (details != null) descriptions.add(details);
		return details;
	}

	/**
	 * Returns a sine tone of {@link #AUDIO_FRAMES} frames.
	 *
	 * @param frequency the frequency in Hz
	 * @return the samples
	 */
	private PackedCollection tone(double frequency) {
		return sin(integers(0, AUDIO_FRAMES).multiply(2 * Math.PI * frequency / SAMPLE_RATE))
				.multiply(0.5).evaluate();
	}

	/**
	 * Returns white noise of {@link #AUDIO_FRAMES} frames, centred on zero.
	 *
	 * @param random the source of the noise
	 * @return the samples
	 */
	private PackedCollection noise(Random random) {
		PackedCollection uniform = new PackedCollection(AUDIO_FRAMES).randFill(random);
		PackedCollection samples = cp(uniform).subtract(0.5).evaluate();
		uniform.destroy();
		return samples;
	}

	/**
	 * A small stand-in for a learned feature extractor: each feature frame holds the magnitude
	 * of the frame's spectrum at eight octave-spaced frequencies, so sounds of a similar pitch
	 * have features pointing the same way and a tone and noise do not.
	 */
	private static class SpectralFeatureProvider implements WaveDataFeatureProvider, CodeFeatures {
		/** Audio frames per feature frame. */
		private static final int HOP = 2048;

		/** The number of frequencies measured, octaves apart from {@link #LOWEST_BAND}. */
		private static final int BANDS = 8;

		/** The lowest frequency measured, in Hz. */
		private static final double LOWEST_BAND = 110.0;

		/**
		 * Measures each band as the magnitude of the correlation of a frame's samples with a
		 * cosine and a sine at the band's frequency.
		 */
		@Override
		public PackedCollection computeFeatures(WaveData waveData) {
			int totalFrames = waveData.getFrameCount();
			int window = Math.min(HOP, totalFrames);
			int frames = Math.max(1, totalFrames / HOP);

			PackedCollection windows = waveData.getChannelData(0)
					.range(shape(frames * window), 0)
					.reshape(frames, 1, window);

			CollectionProducer bands = exp(integers(0, BANDS).multiply(Math.log(2.0))).multiply(LOWEST_BAND);
			CollectionProducer angle = repeat(1, window, bands.reshape(BANDS, 1))
					.multiply(repeat(0, BANDS, integers(0, window).reshape(1, window)))
					.multiply(2.0 * Math.PI / SAMPLE_RATE)
					.reshape(1, BANDS, window);

			CollectionProducer samples = repeat(1, BANDS, cp(windows));
			CollectionProducer real = samples.multiply(repeat(0, frames, cos(angle))).sum(2);
			CollectionProducer imaginary = samples.multiply(repeat(0, frames, sin(angle))).sum(2);
			CollectionProducer magnitude = real.pow(2.0).add(imaginary.pow(2.0)).sqrt().add(1e-6);
			return Process.optimized(magnitude).get().evaluate().reshape(frames, BANDS);
		}

		@Override
		public int getAudioSampleRate() { return SAMPLE_RATE; }

		@Override
		public double getFeatureSampleRate() { return SAMPLE_RATE / (double) HOP; }

		@Override
		public String getModelIdentifier() { return MODEL; }
	}
}
