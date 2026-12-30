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
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.audio.similarity.PrototypeIndexData;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.persist.index.HnswIndex;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Measures how many of the best matches of a sound
 * {@link AudioLibrary#getNearestSimilarities} finds by scoring only the
 * candidates the store's index offers, against scoring the whole library.
 *
 * <p>The library is synthetic and its best matches are known: it holds a number of
 * timbres, each played at a number of lengths, and {@link #TAKES} takes of each
 * timbre at each length. The takes of one timbre and length are each other's best
 * matches. As in features computed over a fixed-length clip, every frame after the
 * end of a sound holds the features of silence, and a sound decays toward them.
 * Takes differ in level, which scales the features of a sound but not those of
 * silence; the similarity of two sounds ignores the difference, and a mean of sound
 * and silence together does not.</p>
 */
public class NearestCandidateRecallTest extends TestSuiteBase {
	/** Sample rate recorded on every record. */
	private static final int SAMPLE_RATE = 44100;

	/** Audio samples per feature frame. */
	private static final int SAMPLES_PER_FRAME = 4096;

	/** Feature frames per record. */
	private static final int FRAMES = 184;

	/** Feature bins per frame. */
	private static final int BINS = 64;

	/** Number of timbres in the library. */
	private static final int TIMBRES = 40;

	/** The lengths, in feature frames, each timbre is played at. */
	private static final int[] LENGTHS = { 2, 3, 5, 8, 13, 21, 34, 55, 90, 145 };

	/** Number of takes of each timbre at each length: a sound and its ten best matches. */
	private static final int TAKES = 11;

	/** Number of best matches counted for each query. */
	private static final int TOP = 10;

	/** Number of candidates scored for each query, as a list of twenty similar sounds asks for. */
	private static final int CANDIDATES = 100;

	/** Temporary directory holding the store. */
	private Path tempDir;

	/** The library under test. */
	private AudioLibrary library;

	/** The store backing {@link #library}. */
	private ProtobufWaveDetailsStore store;

	/**
	 * Opens an empty store-backed library.
	 *
	 * @throws IOException if its directory cannot be created
	 */
	@Before
	public void setUp() throws IOException {
		tempDir = Files.createTempDirectory("nearest-candidate-recall");
		Path samples = Files.createDirectories(tempDir.resolve("samples"));
		store = new ProtobufWaveDetailsStore(tempDir.resolve("store").toFile());
		library = new AudioLibrary(new FileWaveDataProviderNode(samples.toFile()), SAMPLE_RATE, store);
	}

	/**
	 * Closes the library and deletes its directory.
	 *
	 * @throws IOException if the directory cannot be walked
	 */
	@After
	public void tearDown() throws IOException {
		library.stop();
		store.close();

		try (Stream<Path> walk = Files.walk(tempDir)) {
			walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
		}
	}

	/**
	 * Scoring the index's candidates must find at least 95 of every 100 matches that
	 * scoring the whole library finds, and more than candidates chosen by the mean of
	 * every feature frame, padding included, which is measured beside it.
	 */
	@Test(timeout = 600000)
	public void candidatesIncludeTheBestMatches() {
		Random random = new Random(17);
		int queries = 20;
		int found = 0;
		int foundByWholeClip = 0;
		int known = 0;
		long candidateTime = 0;
		long exhaustiveTime = 0;
		long indexTime = 0;
		long wholeClipIndexTime = 0;

		try (HnswIndex wholeClip = new HnswIndex(BINS)) {
			addSounds(random, wholeClip);
			Set<String> everything = library.getAllIdentifiers();
			Assert.assertEquals("every sound is indexed", everything.size(), store.indexedEmbeddingCount());

			// Compile everything once before timing
			nearest(identifier(0, 0, 0), CANDIDATES);

			for (int q = 0; q < queries; q++) {
				String query = identifier(random.nextInt(TIMBRES), q % LENGTHS.length, random.nextInt(TAKES));

				long start = System.nanoTime();
				Map<String, Double> narrowed = nearest(query, CANDIDATES);
				candidateTime += System.nanoTime() - start;
				Assert.assertEquals("only the candidates are scored", CANDIDATES, narrowed.size());

				start = System.nanoTime();
				Map<String, Double> scores = nearest(query, 0);
				exhaustiveTime += System.nanoTime() - start;
				Assert.assertEquals(everything.size() - 1, scores.size());
				Set<String> exact = best(scores);

				String group = query.substring(0, query.lastIndexOf('-') + 1);
				known += (int) exact.stream().filter(id -> id.startsWith(group)).count();

				WaveDetails details = library.get(query);
				start = System.nanoTime();
				store.searchNeighbors(details, null, CANDIDATES + 1);
				indexTime += System.nanoTime() - start;

				try (PackedCollection pooled = wholeClipEmbedding(details)) {
					start = System.nanoTime();
					Set<String> candidates = wholeClip.search(pooled, CANDIDATES + 1).stream()
							.map(result -> result.id).collect(Collectors.toSet());
					wholeClipIndexTime += System.nanoTime() - start;
					foundByWholeClip += count(exact, candidates);
				}

				found += count(exact, best(narrowed));
			}
		}

		double total = queries * TOP;
		log(String.format("Best matches found among %d candidates of %d sounds: %.1f%% (mean of the whole clip: %.1f%%)",
				CANDIDATES, TIMBRES * LENGTHS.length * TAKES, 100 * found / total, 100 * foundByWholeClip / total));
		log(String.format("Per query: %.1f ms with candidates (index search %.2f ms, whole-clip index %.2f ms), %.1f ms for every sound",
				candidateTime / 1e6 / queries, indexTime / 1e6 / queries,
				wholeClipIndexTime / 1e6 / queries, exhaustiveTime / 1e6 / queries));

		Assert.assertTrue("most best matches are other takes of the sound: " + known, known >= 0.75 * total);
		Assert.assertTrue("found " + found + " of " + total, found >= 0.95 * total);
		Assert.assertTrue("whole-clip mean found " + foundByWholeClip, foundByWholeClip < 0.8 * total);
	}

	/**
	 * An index written by a version that pooled whole clips is discarded when the
	 * store is opened, and is rebuilt from the stored features when the model is
	 * declared, with no record analysed again. The prototypes discovered from its
	 * similarities are discarded with it; those of a current index are kept.
	 */
	@Test(timeout = 120000)
	public void anIndexOfOtherVectorsIsRebuilt() {
		String model = "m";
		int sounds = 6;
		File root = tempDir.resolve("earlier").toFile();
		PrototypeIndexData prototypes = new PrototypeIndexData(1234L, model,
				List.of(new PrototypeIndexData.Community("s-0", 0.5, List.of("s-0"))));

		ProtobufWaveDetailsStore earlier = new ProtobufWaveDetailsStore(root);
		try (PackedCollection silence = new PackedCollection(1, BINS).randnFill()) {
			for (int i = 0; i < sounds; i++) {
				try (PackedCollection sound = new PackedCollection(1, BINS).randnFill()) {
					WaveDetails details = details("s-" + i, 5 + i);
					details.putFeatures(new WaveFeatures(model, featureRate(), 1, BINS, FRAMES,
							features(cp(sound), cp(silence), 5 + i, 1.0)));
					details.setActiveModelIdentifier(model);
					earlier.put("s-" + i, details);

					// The vector and marker an earlier version stored
					earlier.getDiskStore().setIndexModel(model);
					try (PackedCollection pooled = wholeClipEmbedding(details)) {
						earlier.getDiskStore().insertEmbedding("s-" + i, pooled);
					}
				}
			}

			earlier.setPrototypeIndex(prototypes);
		} finally {
			earlier.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(root);
		try {
			Assert.assertEquals("the earlier vectors are gone", 0, reopened.indexedEmbeddingCount());
			Assert.assertNull("the prototypes found with them are gone", reopened.getPrototypeIndex());

			reopened.setEmbeddingModel(model);
			Assert.assertEquals("every record is indexed again", sounds, reopened.indexedEmbeddingCount());

			for (int i = 0; i < sounds; i++) {
				List<?> nearest = reopened.searchNeighbors(reopened.get("s-" + i), model, 1).stream()
						.map(result -> result.identifier()).toList();
				Assert.assertEquals(List.of("s-" + i), nearest);
			}

			reopened.setPrototypeIndex(prototypes);
		} finally {
			reopened.close();
		}

		ProtobufWaveDetailsStore again = new ProtobufWaveDetailsStore(root);
		try {
			Assert.assertEquals("a current index is kept", sounds, again.indexedEmbeddingCount());
			Assert.assertNotNull("its prototypes are kept", again.getPrototypeIndex());
		} finally {
			again.close();
		}
	}

	/**
	 * Adds every take to the library, and the mean of all of its feature frames to
	 * the given index.
	 *
	 * @param random    source of the variation in length
	 * @param wholeClip the index to add whole-clip means to
	 */
	private void addSounds(Random random, HnswIndex wholeClip) {
		PackedCollection common = new PackedCollection(1, BINS).randnFill(random);
		PackedCollection silence = cp(new PackedCollection(1, BINS).randnFill(random)).multiply(2.0).evaluate();

		for (int t = 0; t < TIMBRES; t++) {
			PackedCollection timbre = add(cp(common), cp(new PackedCollection(1, BINS).randnFill(random))).evaluate();

			for (int l = 0; l < LENGTHS.length; l++) {
				for (int take = 0; take < TAKES; take++) {
					int frames = LENGTHS[l] + random.nextInt(1 + LENGTHS[l] / 20);
					PackedCollection variation = new PackedCollection(1, BINS).randnFill(random);
					double level = Math.exp(0.8 * random.nextGaussian());

					WaveDetails details = details(identifier(t, l, take), frames);
					details.setFeatureSampleRate(featureRate());
					details.setFeatureChannelCount(1);
					details.setFeatureBinCount(BINS);
					details.setFeatureFrameCount(FRAMES);
					details.setFeatureData(features(cp(timbre).add(cp(variation).multiply(0.4)), cp(silence), frames, level));
					variation.destroy();
					library.include(details);
					library.persist(details);

					try (PackedCollection pooled = wholeClipEmbedding(details)) {
						wholeClip.insert(details.getIdentifier(), pooled);
					}
				}
			}
		}
	}

	/**
	 * Creates the features of a sound that decays from its own features toward those
	 * of silence, with silence in every frame after its end.
	 *
	 * @param sound   the features of the sound, one {@code [1, bins]} frame
	 * @param silence the features of silence, one {@code [1, bins]} frame
	 * @param length  the number of frames the sound lasts
	 * @param gain    the level of the sound, which scales its features
	 * @return the features
	 */
	private PackedCollection features(CollectionProducer sound, CollectionProducer silence, int length, double gain) {
		try (PackedCollection count = pack((double) length);
			 PackedCollection scale = pack(gain);
			 PackedCollection noise = new PackedCollection(FRAMES, BINS).randnFill()) {
			CollectionProducer frame = integers(0, FRAMES);
			CollectionProducer total = cp(count).repeat(FRAMES).reshape(shape(FRAMES));
			CollectionProducer level = exp(frame.divide(total).minus())
					.multiply(bound(total.subtract(frame), 0.0, 1.0));
			CollectionProducer weight = level.reshape(shape(FRAMES, 1)).repeat(1, BINS)
					.reshape(shape(FRAMES, BINS));
			CollectionProducer sounding = sound.repeat(FRAMES).reshape(shape(FRAMES, BINS))
					.add(cp(noise).multiply(0.4))
					.multiply(cp(scale).repeat(FRAMES * BINS).reshape(shape(FRAMES, BINS)));
			CollectionProducer rest = silence.repeat(FRAMES).reshape(shape(FRAMES, BINS));
			return sounding.multiply(weight).add(rest.multiply(c(1.0).subtract(weight))).evaluate();
		}
	}

	/**
	 * Creates details for a sound of the given length, with no features.
	 *
	 * @param identifier the identifier
	 * @param frames     the length in feature frames
	 * @return the details
	 */
	private WaveDetails details(String identifier, int frames) {
		WaveDetails details = new WaveDetails(identifier, SAMPLE_RATE);
		details.setFrameCount(frames * SAMPLES_PER_FRAME);
		details.setFreqData(new PackedCollection(1));
		return details;
	}

	/** Returns the number of feature frames per second. */
	private static double featureRate() { return SAMPLE_RATE / (double) SAMPLES_PER_FRAME; }

	/** Returns the mean of every feature frame of the given details, padding included. */
	private static PackedCollection wholeClipEmbedding(WaveDetails details) {
		return new WaveFeatures(null, featureRate(), 1, BINS, FRAMES, details.getFeatureData()).meanPooledEmbedding();
	}

	/**
	 * Scores a sound against others.
	 *
	 * @param query      the sound's identifier
	 * @param candidates how many of the index's nearest sounds to score, or {@code 0} for every sound
	 * @return the scores
	 */
	private Map<String, Double> nearest(String query, int candidates) {
		return library.getNearestSimilarities(library.get(query), candidates, Set.of());
	}

	/** Returns the identifiers with the {@link #TOP} highest scores. */
	private static Set<String> best(Map<String, Double> scores) {
		return scores.entrySet().stream()
				.sorted(Map.Entry.<String, Double>comparingByValue().reversed())
				.limit(TOP).map(Map.Entry::getKey).collect(Collectors.toSet());
	}

	/** Returns how many of the expected identifiers are among those found. */
	private static int count(Set<String> expected, Set<String> found) {
		List<String> both = new ArrayList<>(new HashSet<>(expected));
		both.retainAll(found);
		return both.size();
	}

	/** Returns the identifier of one take of a timbre at a length. */
	private static String identifier(int timbre, int length, int take) {
		return "timbre" + timbre + "-length" + length + "-" + take;
	}
}
