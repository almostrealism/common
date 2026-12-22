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

package org.almostrealism.audio.similarity;

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import org.almostrealism.algebra.VectorFeatures;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.stats.PrincipalComponents;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Places a set of audio samples in a low-dimensional space (three dimensions by
 * default) so that samples with similar embeddings sit near each other, for
 * display as a map of a collection.
 *
 * <h2>Method</h2>
 * <ol>
 *   <li>Each sample's embedding (typically its mean-pooled feature vector, see
 *       {@link WaveDetails#meanPooledEmbedding(String)})
 *       is scaled to unit length, so the distance between two samples depends
 *       only on the angle between their embeddings, which is what cosine
 *       similarity measures: {@code |a - b|^2 = 2 - 2 cos(a, b)}.</li>
 *   <li>The unit embeddings are projected onto their leading
 *       {@link PrincipalComponents principal components}.</li>
 *   <li>The coordinates are divided by their largest absolute value, the same
 *       factor on every axis, so the layout fits in {@code [-1, 1]} on each axis
 *       without stretching any axis relative to another.</li>
 * </ol>
 *
 * <p>Samples are ordered by identifier before the layout is computed, so the
 * same embeddings always give the same layout, whatever order they arrive in.
 * Only embeddings of the most common width take part (ties go to the larger
 * width); a sample whose embedding has another width (for example one analysed by
 * a different feature extractor) is reported by {@link #getUnplaced()} instead
 * of being placed. When the embeddings have fewer values than the layout has
 * dimensions, they are projected onto as many components as they have values and
 * the remaining coordinates are zero.</p>
 *
 * <h2>Distortions</h2>
 * <p>A linear projection to three dimensions keeps only the three directions of
 * greatest variation, so the layout is an approximation:</p>
 * <ul>
 *   <li>Samples that are far apart in the full space can land close together when
 *       they differ mainly along directions that were dropped. Nearness on the map
 *       suggests similarity; it does not prove it. Distance along the map is more
 *       trustworthy than the absence of distance.</li>
 *   <li>The embedding is an average over a sample's whole duration, so two samples
 *       whose average character matches but whose development over time differs
 *       can land together, and a similarity ranking that compares samples frame by
 *       frame can order neighbours differently from the map.</li>
 *   <li>The axes have no fixed meaning, and adding or removing samples changes the
 *       components and so can rotate, reflect or rescale the whole layout.</li>
 * </ul>
 *
 * <p>Every step, including widening a narrow projection to the layout's
 * dimensions, is a {@link CollectionProducer} computation. The positions are kept
 * in a {@link PackedCollection} that belongs to the layout and is released by
 * {@link #destroy()}, or when the layout is garbage collected if it is never
 * destroyed.</p>
 */
public class SimilarityLayout implements VectorFeatures, Destroyable {
	/** The number of dimensions of a layout unless another is requested. */
	public static final int DEFAULT_DIMENSIONS = 3;

	/** Added to every length a value is divided by, so a zero vector stays zero. */
	private static final double EPSILON = 1e-12;

	/** The identifiers of the placed samples, in layout order. */
	private final List<String> identifiers;

	/** The row of each placed identifier. */
	private final Map<String, Integer> rows;

	/** The identifiers given that could not be placed. */
	private final List<String> unplaced;

	/** The number of dimensions of the layout. */
	private final int dimensions;

	/**
	 * The position of every placed sample, shape {@code (n, dimensions)}, each
	 * value in {@code [-1, 1]}; {@code null} when no sample is placed.
	 */
	@Owned
	private PackedCollection coordinates;

	/**
	 * Lays out the given samples in {@link #DEFAULT_DIMENSIONS} dimensions.
	 *
	 * @param embeddings the embedding of each sample, keyed by identifier
	 */
	public SimilarityLayout(Map<String, PackedCollection> embeddings) {
		this(embeddings, DEFAULT_DIMENSIONS);
	}

	/**
	 * Lays out the given samples.
	 *
	 * @param embeddings the embedding of each sample, keyed by identifier; a
	 *                   {@code null} embedding leaves its sample unplaced
	 * @param dimensions the number of dimensions of the layout, at least one
	 * @throws IllegalArgumentException if {@code dimensions} is less than one
	 */
	public SimilarityLayout(Map<String, PackedCollection> embeddings, int dimensions) {
		if (dimensions < 1) {
			throw new IllegalArgumentException("A layout needs at least one dimension, not " + dimensions);
		}

		Map<String, PackedCollection> ordered = new TreeMap<>();
		embeddings.forEach((id, embedding) -> {
			if (id != null) ordered.put(id, embedding);
		});

		int width = commonWidth(ordered);
		this.dimensions = dimensions;
		this.identifiers = new ArrayList<>();
		this.unplaced = new ArrayList<>();
		ordered.forEach((id, embedding) -> {
			if (embedding != null && embedding.getMemLength() == width) {
				identifiers.add(id);
			} else {
				unplaced.add(id);
			}
		});

		this.rows = new HashMap<>();
		for (int i = 0; i < identifiers.size(); i++) rows.put(identifiers.get(i), i);

		this.coordinates = layout(identifiers.stream().map(ordered::get).toList(), width);
	}

	/**
	 * Lays out the given records from the mean-pooled embedding of one model's
	 * features (see {@link WaveDetails#meanPooledEmbedding(String)}). Records with
	 * no features for that model are left unplaced. Each record is handed to
	 * {@code release} as soon as its embedding has been pooled, and every pooled
	 * embedding is released before this returns or throws.
	 *
	 * @param records    the records to lay out
	 * @param modelId    the model whose features are pooled
	 * @param release    releases a record once its embedding has been pooled
	 * @param dimensions the number of dimensions of the layout, at least one
	 * @return the layout
	 * @throws IllegalArgumentException if {@code dimensions} is less than one
	 */
	public static SimilarityLayout pooled(Stream<WaveDetails> records, String modelId,
										  Consumer<WaveDetails> release, int dimensions) {
		Map<String, PackedCollection> embeddings = new HashMap<>();

		try {
			records.forEach(d -> {
				try {
					embeddings.put(d.getIdentifier(), d.meanPooledEmbedding(modelId));
				} finally {
					release.accept(d);
				}
			});

			return new SimilarityLayout(embeddings, dimensions);
		} finally {
			embeddings.values().stream().filter(Objects::nonNull).forEach(PackedCollection::destroy);
		}
	}

	/**
	 * Returns the number of placed samples.
	 *
	 * @return the number of samples with a position
	 */
	public int size() { return identifiers.size(); }

	/**
	 * Returns the number of dimensions of the layout.
	 *
	 * @return the number of coordinates of each position
	 */
	public int getDimensions() { return dimensions; }

	/**
	 * Returns the identifiers of the placed samples, in layout order.
	 *
	 * @return the placed identifiers
	 */
	public List<String> getIdentifiers() { return Collections.unmodifiableList(identifiers); }

	/**
	 * Returns the identifiers that were given but could not be placed, because they
	 * had no embedding or one of a different width from the rest.
	 *
	 * @return the unplaced identifiers, in identifier order
	 */
	public List<String> getUnplaced() { return Collections.unmodifiableList(unplaced); }

	/**
	 * Returns the row of a placed sample.
	 *
	 * @param identifier the sample's identifier
	 * @return its row, or {@code -1} if it is not placed
	 */
	public int indexOf(String identifier) {
		Integer row = rows.get(identifier);
		return row == null ? -1 : row;
	}

	/**
	 * Returns the positions of every placed sample, one row per sample in layout
	 * order. The collection belongs to this layout and is released with it.
	 *
	 * @return the positions, shape {@code (n, dimensions)}, each value in
	 *         {@code [-1, 1]}; {@code null} when no sample is placed
	 */
	public PackedCollection getCoordinates() { return coordinates; }

	/**
	 * Reads one coordinate of a placed sample, for code outside the framework
	 * (such as a scene graph) that needs a single number.
	 *
	 * @param row       the sample's row
	 * @param dimension the axis, from {@code 0} to {@link #getDimensions()} - 1
	 * @return the coordinate, in {@code [-1, 1]}
	 * @throws IndexOutOfBoundsException if the row or axis is outside the layout
	 */
	public double coordinate(int row, int dimension) {
		checkRow(row);
		if (dimension < 0 || dimension >= dimensions) {
			throw new IndexOutOfBoundsException("Axis " + dimension + " of a layout of " + dimensions);
		}

		return coordinates.toDouble(row * dimensions + dimension);
	}

	/**
	 * Returns the position of a placed sample, as a view of its row of
	 * {@link #getCoordinates()} (so it is released with this layout).
	 *
	 * @param row the sample's row
	 * @return its coordinates, shape {@code (dimensions)}, each in {@code [-1, 1]}
	 * @throws IndexOutOfBoundsException if the row is outside the layout
	 */
	public PackedCollection position(int row) {
		checkRow(row);
		return coordinates.range(shape(dimensions), row * dimensions);
	}

	/**
	 * Releases the positions. The layout must not be read afterwards.
	 */
	@Override
	public void destroy() {
		if (coordinates != null) coordinates.destroy();
		coordinates = null;
	}

	/**
	 * Checks that a row belongs to a placed sample.
	 *
	 * @param row the row
	 * @throws IndexOutOfBoundsException if it does not
	 */
	private void checkRow(int row) {
		if (row < 0 || row >= size()) {
			throw new IndexOutOfBoundsException("Row " + row + " of a layout of " + size());
		}
	}

	/**
	 * Returns the embedding width shared by the most samples, preferring the larger
	 * width when two are equally common.
	 *
	 * @param embeddings the embeddings
	 * @return the width, or {@code 0} if there are no embeddings
	 */
	private static int commonWidth(Map<String, PackedCollection> embeddings) {
		Map<Integer, Long> counts = embeddings.values().stream()
				.filter(e -> e != null && e.getMemLength() > 0)
				.collect(Collectors.groupingBy(PackedCollection::getMemLength, Collectors.counting()));
		return counts.entrySet().stream()
				.max(Map.Entry.<Integer, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
				.map(Map.Entry::getKey)
				.orElse(0);
	}

	/**
	 * Computes the layout of the given embeddings as described on this class.
	 * When the embeddings are narrower than the layout, the projection is padded
	 * with zero columns up to the layout's dimensions.
	 *
	 * @param embeddings the embeddings, in layout order, each of the given width
	 * @param width      the width of every embedding
	 * @return the positions, shape {@code (n, dimensions)}, or {@code null} when
	 *         there are no embeddings
	 */
	private PackedCollection layout(List<PackedCollection> embeddings, int width) {
		int n = embeddings.size();
		if (n == 0) return null;
		if (n == 1) return new PackedCollection(shape(1, dimensions));

		int axes = Math.min(dimensions, width);
		PackedCollection matrix = new PackedCollection(shape(n, width));
		PackedCollection unit = null;
		PrincipalComponents components = null;

		try {
			for (int i = 0; i < n; i++) matrix.setFrom(i * width, embeddings.get(i), 0, width);

			CollectionProducer stacked = cp(matrix);
			unit = scale(stacked, length(stacked).add(EPSILON).pow(-1.0)).evaluate();
			components = new PrincipalComponents(unit.reshape(shape(n, width)), axes);
			CollectionProducer projected = components.project(cp(unit.reshape(shape(n, width))));
			CollectionProducer flat = projected.reshape(shape(n * axes));
			CollectionProducer scaled = flat.divide(flat.abs().max().add(EPSILON)).reshape(shape(n, axes));
			CollectionProducer positions = axes < dimensions ? pad(shape(n, dimensions), scaled, 0, 0) : scaled;
			return positions.reshape(shape(n, dimensions)).evaluate();
		} finally {
			matrix.destroy();
			if (unit != null) unit.destroy();
			if (components != null) components.destroy();
		}
	}
}
