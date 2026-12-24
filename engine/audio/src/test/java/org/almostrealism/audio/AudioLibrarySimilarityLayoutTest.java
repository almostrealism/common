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

package org.almostrealism.audio;

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDataFeatureProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.audio.similarity.SimilarityLayout;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Verifies {@link AudioLibrary#toSimilarityLayout(int)} against an in-memory
 * library: samples with the current model's features are placed so that similar
 * samples sit nearer each other, samples with only another model's features are
 * left out, and the library's own records keep their feature data after the
 * layout has released the pooled embeddings.
 */
public class AudioLibrarySimilarityLayoutTest extends TestSuiteBase {

	/** Sample rate of the items in the library. */
	private static final int SAMPLE_RATE = 44100;

	/** The model whose features the layout reads. */
	private static final String CURRENT_MODEL = "model-a";

	/** A feature provider that only identifies the current model; it is never asked to analyse. */
	private static class CurrentModel implements WaveDataFeatureProvider {
		@Override
		public PackedCollection computeFeatures(WaveData waveData) {
			throw new UnsupportedOperationException("no analysis is expected in this test");
		}

		@Override
		public int getAudioSampleRate() { return SAMPLE_RATE; }

		@Override
		public double getFeatureSampleRate() { return 10.0; }

		@Override
		public String getModelIdentifier() { return CURRENT_MODEL; }
	}

	/** The libraries created by the running test, stopped after it so their analysis workers end. */
	private final List<AudioLibrary> libraries = new ArrayList<>();

	/**
	 * The items created by the running test. An in-memory library does not release
	 * the tensors of the records it holds, so {@link #stopLibraries()} releases them.
	 */
	private final List<WaveDetails> items = new ArrayList<>();

	/**
	 * Creates a library over an empty temporary directory with the current-model provider.
	 * The library is stopped by {@link #stopLibraries()} after the test.
	 *
	 * @return the library
	 * @throws IOException if the directory cannot be created
	 */
	private AudioLibrary library() throws IOException {
		File root = Files.createTempDirectory("library-similarity-layout").toFile();
		root.deleteOnExit();
		AudioLibrary library = new AudioLibrary(root, SAMPLE_RATE);
		libraries.add(library);
		library.getWaveDetailsFactory().setFeatureProvider(new CurrentModel());
		return library;
	}

	/**
	 * Stops the background analysis worker of every library the test created, then
	 * releases the frequency and feature tensors of every item the test created
	 * (including the values each item's features were built from, which they view
	 * in full).
	 */
	@After
	public void stopLibraries() {
		libraries.forEach(AudioLibrary::stop);
		libraries.clear();
		items.forEach(WaveDetails::releaseAllData);
		items.clear();
	}

	/**
	 * Creates a complete item whose features, from the given model, are a single
	 * frame holding the given values (so its mean-pooled embedding is those values).
	 * The item and the values are released by {@link #stopLibraries()} after the test.
	 *
	 * @param id     the item identifier
	 * @param model  the model that produced the features
	 * @param values the feature values, as a one-dimensional collection
	 * @return the item
	 */
	private WaveDetails item(String id, String model, PackedCollection values) {
		int bins = values.getShape().getTotalSize();
		PackedCollection data = values.reshape(1, bins);

		WaveDetails d = new WaveDetails(id, SAMPLE_RATE);
		d.setFrameCount(SAMPLE_RATE);
		d.setFreqData(new PackedCollection(1));
		d.putFeatures(new WaveFeatures(model, 10.0, 1, bins, 1, data));
		items.add(d);
		return d;
	}

	/**
	 * Returns the distance between two placed samples of a layout.
	 *
	 * @param layout the layout
	 * @param a      the identifier of one sample
	 * @param b      the identifier of the other
	 * @return the Euclidean distance between their positions
	 */
	private static double distance(SimilarityLayout layout, String a, String b) {
		double[] p = layout.position(layout.indexOf(a)).toArray();
		double[] q = layout.position(layout.indexOf(b)).toArray();
		double sum = 0;
		for (int i = 0; i < p.length; i++) sum += (p[i] - q[i]) * (p[i] - q[i]);
		return Math.sqrt(sum);
	}

	/**
	 * Samples with the current model's features are placed with similar samples
	 * nearer each other. A sample with only another model's features is not
	 * complete for the current model, so it is not part of the layout at all.
	 */
	@Test(timeout = 60000)
	public void placesCurrentModelSamplesOnly() throws IOException {
		AudioLibrary library = library();

		library.include(item("kick", CURRENT_MODEL, PackedCollection.of(1.0, 0.0, 0.0)));
		library.include(item("kick-2", CURRENT_MODEL, PackedCollection.of(0.9, 0.1, 0.0)));
		library.include(item("hat", CURRENT_MODEL, PackedCollection.of(0.0, 0.0, 1.0)));
		library.include(item("other-model", "model-b", PackedCollection.of(1.0, 0.0, 0.0)));

		SimilarityLayout layout = library.toSimilarityLayout(2);

		Assert.assertEquals(2, layout.getDimensions());
		Assert.assertEquals(3, layout.size());
		Assert.assertTrue(layout.getIdentifiers().containsAll(List.of("kick", "kick-2", "hat")));
		Assert.assertTrue(layout.getUnplaced().isEmpty());
		Assert.assertEquals(-1, layout.indexOf("other-model"));

		Assert.assertTrue("similar samples are nearer than dissimilar ones",
				distance(layout, "kick", "kick-2") < distance(layout, "kick", "hat"));
	}

	/**
	 * The pooled embeddings are released, but the library's own in-memory records
	 * still hold their features afterwards, so a second layout gives the same result.
	 */
	@Test(timeout = 60000)
	public void libraryRecordsKeepTheirFeatures() throws IOException {
		AudioLibrary library = library();

		library.include(item("a", CURRENT_MODEL, PackedCollection.of(1.0, 0.0, 0.0)));
		library.include(item("b", CURRENT_MODEL, PackedCollection.of(0.0, 1.0, 0.0)));
		library.include(item("c", CURRENT_MODEL, PackedCollection.of(0.0, 0.0, 1.0)));

		SimilarityLayout first = library.toSimilarityLayout(2);
		SimilarityLayout second = library.toSimilarityLayout(2);

		Assert.assertEquals(3, second.size());
		Assert.assertTrue(second.getUnplaced().isEmpty());
		for (String id : List.of("a", "b", "c")) {
			Assert.assertArrayEquals(first.position(first.indexOf(id)).toArray(),
					second.position(second.indexOf(id)).toArray(), 1e-9);
		}

		try (PackedCollection embedding = library.get("a").meanPooledEmbedding(CURRENT_MODEL)) {
			Assert.assertNotNull(embedding);
			Assert.assertEquals(1.0, embedding.toDouble(0), 1e-6);
		}
	}

	/** An empty library gives an empty layout of the requested dimensions. */
	@Test(timeout = 60000)
	public void emptyLibraryGivesAnEmptyLayout() throws IOException {
		SimilarityLayout layout = library().toSimilarityLayout(3);
		Assert.assertEquals(0, layout.size());
		Assert.assertEquals(3, layout.getDimensions());
		Assert.assertTrue(layout.getUnplaced().isEmpty());
	}
}
