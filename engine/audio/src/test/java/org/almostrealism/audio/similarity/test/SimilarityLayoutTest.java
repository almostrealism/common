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

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.audio.similarity.SimilarityLayout;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.stream.Stream;

/**
 * Verifies that {@link SimilarityLayout} places samples with similar embeddings
 * closer together than dissimilar ones, gives the same layout every time for the
 * same embeddings, keeps every coordinate within {@code [-1, 1]}, and leaves
 * samples it cannot place unplaced.
 */
public class SimilarityLayoutTest extends TestSuiteBase {
	/** Width of the synthetic embeddings. */
	private static final int WIDTH = 16;

	/** Number of clusters in the synthetic set. */
	private static final int CLUSTERS = 3;

	/** Number of samples in each cluster. */
	private static final int MEMBERS = 5;

	/**
	 * Builds a synthetic set: {@link #CLUSTERS} random directions, each with
	 * {@link #MEMBERS} samples that differ from it by a little noise.
	 *
	 * <p>The embeddings belong to the caller, which releases them with
	 * {@link #destroyAll(Map)}; each cluster's center is released here.</p>
	 *
	 * @return the embedding of each sample, keyed by {@code c<cluster>-<member>}
	 */
	private Map<String, PackedCollection> clusteredEmbeddings() {
		Random random = new Random(11);
		Map<String, PackedCollection> embeddings = new LinkedHashMap<>();

		for (int c = 0; c < CLUSTERS; c++) {
			PackedCollection center = randn(shape(WIDTH), random).evaluate();

			for (int m = 0; m < MEMBERS; m++) {
				embeddings.put("c" + c + "-" + m,
						cp(center).add(randn(shape(WIDTH), random).multiply(0.05)).evaluate());
			}

			center.destroy();
		}

		return embeddings;
	}

	/**
	 * Releases every embedding of a set. A {@link SimilarityLayout} copies the
	 * values it needs and does not own the embeddings it was given, so the test
	 * that supplied them releases them once its last layout is built.
	 *
	 * @param embeddings the set to release; {@code null} values are skipped
	 */
	private static void destroyAll(Map<String, PackedCollection> embeddings) {
		embeddings.values().stream().filter(Objects::nonNull).forEach(PackedCollection::destroy);
	}

	/**
	 * Returns the squared distance between two placed samples.
	 *
	 * @param layout the layout
	 * @param a      the identifier of one sample
	 * @param b      the identifier of the other
	 * @return the squared distance between their positions
	 */
	private static double distanceSquared(SimilarityLayout layout, String a, String b) {
		double[] p = layout.position(layout.indexOf(a)).toArray();
		double[] q = layout.position(layout.indexOf(b)).toArray();
		double total = 0.0;
		for (int i = 0; i < p.length; i++) total += (p[i] - q[i]) * (p[i] - q[i]);
		return total;
	}

	/** Every sample of a cluster is closer to the others of its cluster than to any sample of another. */
	@Test(timeout = 120000)
	public void similarSamplesAreCloserThanDissimilarOnes() {
		Map<String, PackedCollection> embeddings = clusteredEmbeddings();
		SimilarityLayout layout;
		try {
			layout = new SimilarityLayout(embeddings);
		} finally {
			destroyAll(embeddings);
		}

		Assert.assertEquals(CLUSTERS * MEMBERS, layout.size());
		Assert.assertEquals(3, layout.getDimensions());

		List<String> ids = layout.getIdentifiers();
		for (String a : ids) {
			double farthestSame = 0.0;
			double nearestOther = Double.MAX_VALUE;

			for (String b : ids) {
				if (a.equals(b)) continue;
				double d = distanceSquared(layout, a, b);
				if (a.charAt(1) == b.charAt(1)) {
					farthestSame = Math.max(farthestSame, d);
				} else {
					nearestOther = Math.min(nearestOther, d);
				}
			}

			Assert.assertTrue(a + ": same cluster up to " + farthestSame + ", other from " + nearestOther,
					farthestSame < nearestOther);
		}
	}

	/** The same embeddings give the same layout, whatever order they are supplied in. */
	@Test(timeout = 120000)
	public void layoutIsDeterministic() {
		Map<String, PackedCollection> embeddings = clusteredEmbeddings();
		Map<String, PackedCollection> reversed = new LinkedHashMap<>();
		List<String> keys = List.copyOf(embeddings.keySet());
		for (int i = keys.size() - 1; i >= 0; i--) reversed.put(keys.get(i), embeddings.get(keys.get(i)));

		SimilarityLayout first;
		SimilarityLayout second;
		try {
			first = new SimilarityLayout(embeddings);
			second = new SimilarityLayout(reversed);
		} finally {
			destroyAll(embeddings);
		}

		Assert.assertEquals(first.getIdentifiers(), second.getIdentifiers());
		for (int row = 0; row < first.size(); row++) {
			Assert.assertArrayEquals(first.position(row).toArray(), second.position(row).toArray(), 0.0);
		}
	}

	/** Every coordinate lies in [-1, 1] and at least one reaches the boundary. */
	@Test(timeout = 120000)
	public void coordinatesFitTheUnitCube() {
		Map<String, PackedCollection> embeddings = clusteredEmbeddings();
		SimilarityLayout layout;
		try {
			layout = new SimilarityLayout(embeddings);
		} finally {
			destroyAll(embeddings);
		}

		double largest = 0.0;

		for (int row = 0; row < layout.size(); row++) {
			for (double value : layout.position(row).toArray()) {
				Assert.assertTrue(value + " outside [-1, 1]", Math.abs(value) <= 1.0 + 1e-6);
				largest = Math.max(largest, Math.abs(value));
			}
		}

		Assert.assertEquals(1.0, largest, 1e-3);
	}

	/** A sample with no embedding, or one of another width, is left unplaced rather than placed wrongly. */
	@Test(timeout = 120000)
	public void mismatchedSamplesAreUnplaced() {
		Map<String, PackedCollection> embeddings = new HashMap<>(clusteredEmbeddings());
		embeddings.put("missing", null);
		embeddings.put("narrow", PackedCollection.of(1.0, 2.0));

		SimilarityLayout layout;
		try {
			layout = new SimilarityLayout(embeddings);
		} finally {
			destroyAll(embeddings);
		}

		Assert.assertEquals(CLUSTERS * MEMBERS, layout.size());
		Assert.assertEquals(List.of("missing", "narrow"), layout.getUnplaced());
		Assert.assertEquals(-1, layout.indexOf("narrow"));
	}

	/** A layout of no dimensions is rejected, even when there is nothing to place. */
	@Test(timeout = 120000, expected = IllegalArgumentException.class)
	public void zeroDimensionsAreRejected() {
		new SimilarityLayout(Map.of(), 0);
	}

	/**
	 * Embeddings with fewer values than the layout has dimensions are projected
	 * onto as many axes as they have values; only the remaining axes are zero.
	 */
	@Test(timeout = 120000)
	public void narrowEmbeddingsUseTheAxesTheyHave() {
		Map<String, PackedCollection> embeddings = new HashMap<>();
		embeddings.put("east", PackedCollection.of(1.0, 0.0));
		embeddings.put("north", PackedCollection.of(0.0, 1.0));
		embeddings.put("west", PackedCollection.of(-1.0, 0.0));

		SimilarityLayout layout;
		try {
			layout = new SimilarityLayout(embeddings);
		} finally {
			destroyAll(embeddings);
		}

		Assert.assertEquals(3, layout.size());
		Assert.assertEquals(3, layout.getDimensions());
		for (int row = 0; row < layout.size(); row++) {
			Assert.assertEquals(0.0, layout.coordinate(row, 2), 0.0);
		}

		double eastWest = distanceSquared(layout, "east", "west");
		double eastNorth = distanceSquared(layout, "east", "north");
		Assert.assertTrue("east and west are " + eastWest, eastWest > 1.0);
		Assert.assertTrue("east and north (" + eastNorth + ") are closer than east and west (" + eastWest + ")",
				eastNorth < eastWest);
	}

	/**
	 * The positions are one {@code (n, dimensions)} collection whose rows are the
	 * samples' positions, and every accessor reads the same values from it.
	 */
	@Test(timeout = 120000)
	public void coordinatesAreOneCollectionOfRows() {
		Map<String, PackedCollection> embeddings = clusteredEmbeddings();
		SimilarityLayout layout;
		try {
			layout = new SimilarityLayout(embeddings);
		} finally {
			destroyAll(embeddings);
		}

		try {
			PackedCollection coordinates = layout.getCoordinates();
			Assert.assertEquals(CLUSTERS * MEMBERS, coordinates.getShape().length(0));
			Assert.assertEquals(3, coordinates.getShape().length(1));

			double[] all = coordinates.toArray();
			for (int row = 0; row < layout.size(); row++) {
				PackedCollection position = layout.position(row);
				Assert.assertEquals(3, position.getShape().getTotalSize());
				for (int axis = 0; axis < 3; axis++) {
					Assert.assertEquals(all[row * 3 + axis], position.toDouble(axis), 0.0);
					Assert.assertEquals(all[row * 3 + axis], layout.coordinate(row, axis), 0.0);
				}
			}
		} finally {
			layout.destroy();
		}

		Assert.assertNull(layout.getCoordinates());
	}

	/** Narrow embeddings are padded with zero columns, so the collection still has every axis. */
	@Test(timeout = 120000)
	public void narrowEmbeddingsArePaddedToTheLayoutsDimensions() {
		Map<String, PackedCollection> embeddings = new HashMap<>();
		embeddings.put("east", PackedCollection.of(1.0, 0.0));
		embeddings.put("north", PackedCollection.of(0.0, 1.0));
		embeddings.put("west", PackedCollection.of(-1.0, 0.0));

		SimilarityLayout layout;
		try {
			layout = new SimilarityLayout(embeddings, 4);
		} finally {
			destroyAll(embeddings);
		}

		try {
			PackedCollection coordinates = layout.getCoordinates();
			Assert.assertEquals(3, coordinates.getShape().length(0));
			Assert.assertEquals(4, coordinates.getShape().length(1));

			double[] all = coordinates.toArray();
			double largest = 0.0;
			for (int row = 0; row < 3; row++) {
				Assert.assertEquals(0.0, all[row * 4 + 2], 0.0);
				Assert.assertEquals(0.0, all[row * 4 + 3], 0.0);
				largest = Math.max(largest, Math.max(Math.abs(all[row * 4]), Math.abs(all[row * 4 + 1])));
			}

			Assert.assertEquals(1.0, largest, 1e-3);
		} finally {
			layout.destroy();
		}
	}

	/** A single sample sits at the origin; no samples leave no positions at all. */
	@Test(timeout = 120000)
	public void singleAndEmptyLayouts() {
		Map<String, PackedCollection> embeddings = new HashMap<>();
		embeddings.put("only", PackedCollection.of(0.3, 0.4, 0.5));

		SimilarityLayout single;
		try {
			single = new SimilarityLayout(embeddings);
		} finally {
			destroyAll(embeddings);
		}

		try {
			Assert.assertEquals(1, single.size());
			Assert.assertArrayEquals(new double[] { 0.0, 0.0, 0.0 }, single.position(0).toArray(), 0.0);
		} finally {
			single.destroy();
		}

		SimilarityLayout empty = new SimilarityLayout(Map.of());
		Assert.assertEquals(0, empty.size());
		Assert.assertNull(empty.getCoordinates());
		empty.destroy();
	}

	/** Rows and axes outside the layout are rejected rather than read from another sample. */
	@Test(timeout = 120000)
	public void outOfRangeReadsAreRejected() {
		Map<String, PackedCollection> embeddings = new HashMap<>();
		embeddings.put("a", PackedCollection.of(1.0, 0.0, 0.0));
		embeddings.put("b", PackedCollection.of(0.0, 1.0, 0.0));

		SimilarityLayout layout;
		try {
			layout = new SimilarityLayout(embeddings);
		} finally {
			destroyAll(embeddings);
		}

		try {
			assertOutOfBounds(() -> layout.position(2));
			assertOutOfBounds(() -> layout.position(-1));
			assertOutOfBounds(() -> layout.coordinate(2, 0));
			assertOutOfBounds(() -> layout.coordinate(0, 3));
			assertOutOfBounds(() -> layout.coordinate(0, -1));
		} finally {
			layout.destroy();
		}
	}

	/**
	 * Creates a record whose features, from the given model, are a single frame
	 * holding the given values, so its mean-pooled embedding is those values.
	 * The caller releases it with {@link WaveDetails#releaseAllData()}.
	 *
	 * @param id     the record identifier
	 * @param model  the model that produced the features
	 * @param values the feature values, which the record takes ownership of
	 * @return the record
	 */
	private static WaveDetails record(String id, String model, PackedCollection values) {
		int width = values.getShape().getTotalSize();
		PackedCollection data = values.reshape(1, width);
		WaveDetails d = new WaveDetails(id, 44100);
		d.setFrameCount(44100);
		d.putFeatures(new WaveFeatures(model, 10.0, 1, width, 1, data));
		return d;
	}

	/**
	 * {@link SimilarityLayout#pooled} places the records that hold the model's
	 * features, leaves a record with only another model's features unplaced,
	 * and hands every record to {@code release} once, in stream order.
	 */
	@Test(timeout = 120000)
	public void pooledPlacesRecordsWithTheModelsFeatures() {
		List<WaveDetails> records = List.of(
				record("kick", "m", PackedCollection.of(1.0, 0.0, 0.0)),
				record("kick-2", "m", PackedCollection.of(0.9, 0.1, 0.0)),
				record("hat", "m", PackedCollection.of(0.0, 0.0, 1.0)),
				record("other", "n", PackedCollection.of(1.0, 0.0, 0.0)));
		List<String> released = new ArrayList<>();

		SimilarityLayout layout = null;
		try {
			layout = SimilarityLayout.pooled(records.stream(), "m",
					d -> released.add(d.getIdentifier()), 2);

			Assert.assertEquals(List.of("kick", "kick-2", "hat", "other"), released);
			Assert.assertEquals(2, layout.getDimensions());
			Assert.assertEquals(3, layout.size());
			Assert.assertEquals(List.of("other"), layout.getUnplaced());
			Assert.assertEquals(-1, layout.indexOf("other"));

			try (PackedCollection embedding = records.get(0).meanPooledEmbedding("m")) {
				Assert.assertNotNull("the records keep their features after pooling", embedding);
				Assert.assertEquals(1.0, embedding.toDouble(0), 1e-6);
			}
		} finally {
			if (layout != null) layout.destroy();
			records.forEach(WaveDetails::releaseAllData);
		}
	}

	/**
	 * When the layout cannot be built, {@link SimilarityLayout#pooled} still
	 * releases every record it consumed before the constructor's
	 * {@link IllegalArgumentException} reaches the caller.
	 */
	@Test(timeout = 120000)
	public void pooledReleasesEveryRecordWhenTheLayoutIsRejected() {
		List<WaveDetails> records = List.of(record("a", "m", PackedCollection.of(1.0, 0.0)),
				record("b", "m", PackedCollection.of(0.0, 1.0)));
		List<String> released = new ArrayList<>();

		try {
			SimilarityLayout.pooled(records.stream(), "m", d -> released.add(d.getIdentifier()), 0);
			Assert.fail("Expected IllegalArgumentException for zero dimensions");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals(List.of("a", "b"), released);
		} finally {
			records.forEach(WaveDetails::releaseAllData);
		}
	}

	/** An empty stream gives an empty layout and releases nothing. */
	@Test(timeout = 120000)
	public void pooledEmptyStreamGivesAnEmptyLayout() {
		List<String> released = new ArrayList<>();
		SimilarityLayout layout = SimilarityLayout.pooled(Stream.empty(), "m",
				d -> released.add(d.getIdentifier()), 3);

		try {
			Assert.assertEquals(0, layout.size());
			Assert.assertEquals(3, layout.getDimensions());
			Assert.assertTrue(released.isEmpty());
		} finally {
			layout.destroy();
		}
	}

	/**
	 * Destroying a layout releases the positions it computed, a second destroy is harmless, and
	 * the embeddings the caller supplied still read their values.
	 */
	@Test(timeout = 120000)
	public void destroyReleasesPositionsAndKeepsEmbeddings() {
		Map<String, PackedCollection> embeddings = clusteredEmbeddings();
		try {
			SimilarityLayout layout = new SimilarityLayout(embeddings);
			PackedCollection coordinates = layout.getCoordinates();
			Assert.assertFalse(coordinates.isDestroyed());

			layout.destroy();
			layout.destroy();

			Assert.assertTrue(coordinates.isDestroyed());
			Assert.assertNull(layout.getCoordinates());
			for (PackedCollection embedding : embeddings.values()) {
				Assert.assertFalse(embedding.isDestroyed());
				Assert.assertEquals(WIDTH, embedding.toArray().length);
			}
		} finally {
			destroyAll(embeddings);
		}
	}

	/**
	 * Asserts that a read throws {@link IndexOutOfBoundsException}.
	 *
	 * @param read the read
	 */
	private static void assertOutOfBounds(Runnable read) {
		try {
			read.run();
			Assert.fail("Expected IndexOutOfBoundsException");
		} catch (IndexOutOfBoundsException expected) {
			// The read was rejected
		}
	}
}
