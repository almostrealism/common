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

import io.almostrealism.relation.Evaluable;
import org.almostrealism.Ops;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Builds the vectors a store of records keeps in its nearest-neighbor index: a
 * record's pooled embedding together with its length.
 *
 * <p>The similarity of two records is the average cosine of the feature frames
 * both sound in, multiplied by the ratio of their lengths. A pooled embedding
 * approximates the first factor and holds nothing of the second, so an index of
 * pooled embeddings alone ranks records of every length together, and the best
 * matches are crowded out by records that sound alike but are much longer or
 * shorter.</p>
 *
 * <p>A vector is therefore the embedding, scaled to unit length, followed by
 * {@link #LENGTH_VALUES} values that describe the length, also scaled to unit
 * length. The dot product of two length parts is close to the ratio of the
 * shorter length to the longer: the values stand for consecutive ranges of
 * lengths, each filled as far as the length reaches and weighted by the square
 * root of the difference between the squares of the ends of its range, so the
 * product of two of them is the square of the shorter length and each has the
 * length itself as its norm. The cosine of two whole vectors is the average of the
 * two parts, which orders the most similar records as the product does, since for
 * factors near one the product falls by the sum of what each lacks.</p>
 */
public final class NeighborVector {
	/** The number of values describing the length of a record. */
	public static final int LENGTH_VALUES = 41;

	/** The number of consecutive length ranges in which the length doubles. */
	private static final double RANGES_PER_OCTAVE = 4.0;

	/**
	 * Factor relating the index's score for a query without a length to the cosine
	 * of the two embeddings: the embedding is half of a stored vector's squared
	 * norm, and all of such a query's.
	 */
	public static final float CONTENT_SCALE = (float) Math.sqrt(2.0);

	/**
	 * The computation that builds a vector from a pooled embedding, by the width of the
	 * embedding: the embedding is argument 0 and the length in frames argument 1.
	 */
	private static final Map<Integer, Evaluable<PackedCollection>> fromEmbedding = new ConcurrentHashMap<>();

	/**
	 * The computation that pools a record's feature rows and builds its vector in one program,
	 * by the frames and bins of the rows: the rows are argument 0 and the number of frames the
	 * record sounds for, which is both the number of rows pooled and the length, argument 1.
	 */
	private static final Map<List<Integer>, Evaluable<PackedCollection>> fromFeatures = new ConcurrentHashMap<>();

	/** Not instantiated. */
	private NeighborVector() { }

	/**
	 * Builds the vector of a record: the pooled embedding of the feature frames it
	 * sounds for, with that number of frames as its length. This is the vector a
	 * store indexes for a record and searches with for it, so a caller that keeps an
	 * index of its own finds the candidates a store's index finds. The pooling and the
	 * vector are one computation, evaluated once.
	 *
	 * @param details the record
	 * @param modelId the model whose features are pooled, or {@code null} for the
	 *                record's active model
	 * @return the vector, owned by the caller, or {@code null} when the record has
	 *         no features for the model
	 * @see WaveFeatures#soundingFrames(WaveDetails, String)
	 */
	public static PackedCollection of(WaveDetails details, String modelId) {
		WaveFeatures features = WaveFeatures.of(details, modelId);
		PackedCollection rows = features == null ? null : features.getPoolableRows();
		if (rows == null) return null;

		int frames = rows.getShape().length(0);
		int bins = rows.getShape().length(1);

		try (PackedCollection length = Ops.o().pack((double) WaveFeatures.soundingFrames(details, modelId))) {
			return fromFeatures.computeIfAbsent(List.of(frames, bins), key -> {
				Ops o = Ops.o();
				CollectionProducer sounding = o.cv(o.shape(1), 1);
				return vector(WaveFeatures.meanOfLeadingRows(o.cv(o.shape(frames, bins), 0), sounding),
						sounding, bins).get();
			}).evaluate(rows, length);
		}
	}

	/**
	 * Builds the vector for a pooled embedding a caller already holds, such as one
	 * given to a store, and a length. The length is an argument of the computation,
	 * so one compiled program serves every record.
	 *
	 * @param embedding the pooled embedding, which stays owned by the caller
	 * @param frames    the length in feature frames; {@code 0} leaves the length out
	 * @return the vector, owned by the caller
	 */
	public static PackedCollection of(PackedCollection embedding, int frames) {
		int bins = embedding.getMemLength();

		try (PackedCollection length = Ops.o().pack((double) frames)) {
			return fromEmbedding.computeIfAbsent(bins, key -> {
				Ops o = Ops.o();
				return vector(o.cv(o.shape(bins), 0), o.cv(o.shape(1), 1), bins).get();
			}).evaluate(embedding.range(Ops.o().shape(bins)), length);
		}
	}

	/**
	 * Returns the computation that builds the vector for a pooled embedding and a length.
	 *
	 * @param embedding the pooled embedding
	 * @param frames    the length in feature frames
	 * @param bins      the width of the embedding
	 * @return the vector
	 */
	public static CollectionProducer vector(CollectionProducer embedding, CollectionProducer frames, int bins) {
		Ops o = Ops.o();
		CollectionProducer range = o.integers(0, LENGTH_VALUES).reshape(o.shape(LENGTH_VALUES));
		CollectionProducer end = o.exp(range.multiply(Math.log(2.0) / RANGES_PER_OCTAVE));
		// The first range starts at zero
		CollectionProducer start = end.multiply(Math.pow(2.0, -1.0 / RANGES_PER_OCTAVE))
				.multiply(o.greaterThan(range, o.c(0.0), o.c(1.0), o.c(0.0)));
		CollectionProducer length = frames.repeat(LENGTH_VALUES).reshape(o.shape(LENGTH_VALUES));
		CollectionProducer reached = o.bound(length.subtract(start).divide(end.subtract(start)), 0.0, 1.0);
		CollectionProducer weight = o.sqrt(end.multiply(end).subtract(start.multiply(start)));

		return o.concat(unit(embedding, bins),
				unit(reached.multiply(weight), LENGTH_VALUES));
	}

	/**
	 * Scales a vector to unit length, leaving a vector of zeros as it is.
	 *
	 * @param values the vector
	 * @param size   the number of values in it
	 * @return the scaled vector
	 */
	private static CollectionProducer unit(CollectionProducer values, int size) {
		Ops o = Ops.o();
		CollectionProducer vector = values.reshape(o.shape(size));
		CollectionProducer norm = o.sqrt(vector.multiply(vector).sum(0)).add(1e-9);
		return vector.divide(norm.repeat(size).reshape(o.shape(size)));
	}
}
