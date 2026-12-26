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

import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.api.Audio;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.studio.persistence.AudioLibraryPersistence;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Similarity maps are stored with the version of the similarity rule that computed them,
 * and a map stored under another version (or before versions were recorded) is discarded
 * on load, whether the record comes from the store, from a legacy library file, or from a
 * migration. Scores computed by the current rule survive a round trip.
 */
public class SimilarityVersionTest extends TestSuiteBase {

	/** The feature model of the records. */
	private static final String MODEL = "model";

	/** An old-rule score: far higher than anything the current rule gives the pair. */
	private static final double STALE_SCORE = 0.99;

	/** Root of the temporary directories. */
	private Path tempDir;

	/**
	 * Creates the temporary directory.
	 *
	 * @throws IOException if it cannot be created
	 */
	@Before
	public void setUp() throws IOException {
		tempDir = Files.createTempDirectory("similarity-version-test");
	}

	/**
	 * Deletes the temporary directory.
	 *
	 * @throws IOException if it cannot be walked
	 */
	@After
	public void tearDown() throws IOException {
		if (tempDir != null && Files.exists(tempDir)) {
			try (Stream<Path> walk = Files.walk(tempDir)) {
				walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
			}
		}
	}

	/**
	 * Builds a record carrying features for {@link #MODEL} and a score to {@code other} in
	 * both the model's similarity map and the legacy (unkeyed) map.
	 *
	 * @param id    the record identifier
	 * @param other the identifier the scores point to
	 * @return the details
	 */
	private WaveDetails detailsWithScores(String id, String other) {
		WaveDetails details = new WaveDetails(id, 44100);
		details.setFreqData(new PackedCollection(1));
		details.putFeatures(new WaveFeatures(MODEL, 44100.0, 1, 3, 2,
				new PackedCollection(2, 3).fill(1, 2, 3, 4, 5, 6)));
		details.getFeatures(MODEL).getSimilarities().put(other, STALE_SCORE);
		details.getLegacySimilarities().put(other, STALE_SCORE);
		return details;
	}

	/**
	 * Encodes a record as an older release wrote it: the same scores with no similarity
	 * version recorded on the record or on its feature sets.
	 *
	 * @param details the record
	 * @return the encoded record without similarity versions
	 */
	private static Audio.WaveDetailData oldRuleRecord(WaveDetails details) {
		Audio.WaveDetailData.Builder data = ProtobufWaveDetailsStore.encode(details, null).toBuilder()
				.clearSimilarityVersion();
		for (int i = 0; i < data.getFeatureSetsCount(); i++) {
			data.setFeatureSets(i, data.getFeatureSets(i).toBuilder().clearSimilarityVersion());
		}
		return data.build();
	}

	/**
	 * Asserts that a loaded record holds no score in either similarity map.
	 *
	 * @param details the loaded record
	 */
	private static void assertNoScores(WaveDetails details) {
		Assert.assertNotNull("the record loads", details);
		Assert.assertTrue("old-rule model scores are discarded",
				details.getFeatures(MODEL).getSimilarities().isEmpty());
		Assert.assertTrue("old-rule legacy scores are discarded",
				details.getLegacySimilarities().isEmpty());
		Assert.assertNotNull("the features themselves are kept",
				details.getFeatures(MODEL).getFeatureData());
	}

	/** Scores written by the current rule are written with its version and read back. */
	@Test(timeout = 60000)
	public void currentRuleScoresRoundTrip() {
		Audio.WaveDetailData data = ProtobufWaveDetailsStore.encode(detailsWithScores("a", "b"), null);
		Assert.assertEquals(WaveDetailsFactory.SIMILARITY_VERSION, data.getSimilarityVersion());
		Assert.assertEquals(WaveDetailsFactory.SIMILARITY_VERSION,
				data.getFeatureSets(0).getSimilarityVersion());

		WaveDetails decoded = ProtobufWaveDetailsStore.decode(data, true);
		Assert.assertEquals(Map.of("b", STALE_SCORE), decoded.getFeatures(MODEL).getSimilarities());
		Assert.assertEquals(Map.of("b", STALE_SCORE), decoded.getLegacySimilarities());
	}

	/** A record with no similarity version, or another version, loads without its scores. */
	@Test(timeout = 60000)
	public void otherVersionScoresAreDiscardedOnDecode() {
		assertNoScores(ProtobufWaveDetailsStore.decode(oldRuleRecord(detailsWithScores("a", "b")), true));

		Audio.WaveDetailData future = ProtobufWaveDetailsStore.encode(detailsWithScores("a", "b"), null)
				.toBuilder().setSimilarityVersion(WaveDetailsFactory.SIMILARITY_VERSION + 1).build();
		Assert.assertTrue("legacy scores of another version are discarded",
				ProtobufWaveDetailsStore.decode(future, true).getLegacySimilarities().isEmpty());
	}

	/**
	 * A record an older release left in the store loads without its scores, so a search
	 * that fills in only the missing pairs recomputes every pair instead of reusing the
	 * stale ones; writing the record back records the current version.
	 *
	 * @throws IOException if the store cannot be opened
	 */
	@Test(timeout = 60000)
	public void storedOldRuleRecordLoadsWithoutScores() throws IOException {
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.resolve("store").toFile());

		try {
			store.getDiskStore().put("a", oldRuleRecord(detailsWithScores("a", "b")));

			WaveDetails loaded = store.get("a");
			assertNoScores(loaded);

			loaded.getFeatures(MODEL).getSimilarities().put("b", 0.25);
			store.put("a", loaded);
			Assert.assertEquals("a fresh score is kept once written under the current version",
					Map.of("b", 0.25), store.get("a").getFeatures(MODEL).getSimilarities());
		} finally {
			store.close();
		}
	}

	/**
	 * A legacy library file whose records carry old-rule scores loads into a library
	 * without them, even when similarities are asked for.
	 *
	 * @throws IOException if the file cannot be read
	 */
	@Test(timeout = 60000)
	public void legacyLibraryFileLoadsWithoutScores() throws IOException {
		byte[] file = Audio.AudioLibraryData.newBuilder()
				.putInfo("a", oldRuleRecord(detailsWithScores("a", "b")))
				.build().toByteArray();
		Iterator<InputStream> files = List.<InputStream>of(new ByteArrayInputStream(file)).iterator();
		Supplier<InputStream> in = () -> files.hasNext() ? files.next() : null;

		AudioLibrary library = new AudioLibrary(tempDir.toFile(), 44100);
		try {
			AudioLibraryPersistence.loadLibrary(library, in, true);
			assertNoScores(library.get("a"));
		} finally {
			library.stop();
		}
	}
}
