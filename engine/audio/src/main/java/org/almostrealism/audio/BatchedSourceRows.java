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

import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The per-layer source buffers a batched dispatch reads, one {@code [rows, sourceLength]}
 * buffer per layer, in which row {@code r} holds the source of the batch's note {@code r}.
 *
 * <p>A dispatch writes its notes into the leading rows and relies on every other element
 * being zero: a padding row must contribute nothing, and a resample that reads past the end
 * of a note's source must read silence. Zeroing every row of every layer before each dispatch
 * satisfies that, but the buffers are sized for the largest batch and the longest source a
 * window may need, so most of what such a clear writes is already zero. These buffers instead
 * remember how many leading rows have been written since they were last zeroed, and
 * {@link #prepare(int)} zeroes only those rows and the rows about to be written.</p>
 *
 * <p>Each clear is one compile-once {@link OperationList} of assignments across the layers, so
 * the layers are zeroed in a single submission rather than one synchronous wait per layer.
 * The number of rows a clear covers is rounded up to a power of two, so at most a handful of
 * clears are compiled for a given set of buffers.</p>
 */
public class BatchedSourceRows implements CollectionFeatures, Destroyable {
	/** The name each compiled clear is given, followed by the number of rows it covers. */
	private final String name;

	/** The number of rows in each layer's buffer. */
	private final int rows;

	/** The number of elements in each row. */
	private final int sourceLength;

	/** The per-layer buffers, each {@code [rows, sourceLength]}. */
	private PackedCollection[] layers;

	/** The compiled clears, keyed by the number of leading rows each zeroes. */
	private final Map<Integer, Runnable> clears;

	/**
	 * The number of leading rows that may hold a non-zero element. Every row at or beyond this
	 * index of every layer is zero.
	 */
	private int writtenRows;

	/**
	 * Allocates the per-layer buffers. Their initial contents are not relied upon: every row
	 * counts as written until the first clear.
	 *
	 * @param name         the name of the compiled clears, for profiles
	 * @param layers       the number of source layers
	 * @param rows         the number of rows (notes) in each layer's buffer
	 * @param sourceLength the number of elements in each row
	 */
	public BatchedSourceRows(String name, int layers, int rows, int sourceLength) {
		this.name = name;
		this.rows = rows;
		this.sourceLength = sourceLength;
		this.layers = new PackedCollection[layers];
		for (int l = 0; l < layers; l++) {
			this.layers[l] = new PackedCollection(rows, sourceLength);
		}
		this.clears = new HashMap<>();
		this.writtenRows = rows;
	}

	/**
	 * Returns the per-layer buffers, each {@code [rows, sourceLength]}.
	 *
	 * @return the buffers, indexed by layer
	 */
	public PackedCollection[] getLayers() { return layers; }

	/**
	 * Zeroes every element of every layer.
	 */
	public void clear() {
		zeroLeadingRows(rows);
		writtenRows = 0;
	}

	/**
	 * Readies the buffers for a dispatch that writes its notes into rows {@code [0, notes)}:
	 * zeroes every row that may still hold data from an earlier dispatch, and the rows about to
	 * be written, so that whatever part of a row the caller does not write reads as zero. The
	 * caller must write nothing outside those rows until the next call, as the rows it writes
	 * are the only ones zeroed by the next call.
	 *
	 * @param notes the number of leading rows the dispatch writes
	 * @return the per-layer buffers, readied for the dispatch to write rows {@code [0, notes)}
	 * @throws IllegalArgumentException if {@code notes} is negative or exceeds the row count
	 */
	public PackedCollection[] prepare(int notes) {
		if (notes < 0 || notes > rows) {
			throw new IllegalArgumentException(notes + " notes do not fit in " + rows + " rows");
		}

		zeroLeadingRows(Math.max(notes, writtenRows));
		writtenRows = notes;
		return layers;
	}

	/**
	 * Zeroes at least the given number of leading rows of every layer, running the compiled
	 * clear of the smallest power of two that covers them (or of every row).
	 *
	 * @param count the number of leading rows that must be zero afterwards
	 */
	private void zeroLeadingRows(int count) {
		if (count <= 0) return;

		int power = count == 1 ? 1 : Integer.highestOneBit(count - 1) << 1;
		int extent = Math.min(rows, power);
		clears.computeIfAbsent(extent, this::compileClear).run();
	}

	/**
	 * Compiles the clear of the given number of leading rows of every layer.
	 *
	 * @param count the number of leading rows the clear zeroes
	 * @return the compiled clear
	 */
	private Runnable compileClear(int count) {
		OperationList clear = new OperationList(name + count);
		for (PackedCollection layer : layers) {
			PackedCollection leading = count == rows ? layer : layer.range(shape(count * sourceLength));
			clear.add(a(traverseEach(cp(leading)), c(0.0)));
		}
		return clear.get();
	}

	/**
	 * Releases the compiled clears and the per-layer buffers.
	 */
	@Override
	public void destroy() {
		List<Runnable> releases = new ArrayList<>();
		for (Runnable clear : clears.values()) releases.add(() -> Destroyable.destroy(clear));
		if (layers != null)
			for (PackedCollection layer : layers) releases.add(() -> Destroyable.destroy(layer));

		try {
			Try.runAll(releases);
		} finally {
			clears.clear();
			layers = null;
		}
	}
}
