/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.ml.test;

import io.almostrealism.lifecycle.Owned;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.MeanDirection;
import org.almostrealism.persist.index.HnswIndex;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.List;

/**
 * Destroys machine learning helpers whose own memory is declared {@link Owned} and checks that
 * the memory they created is released, that a second destroy is harmless, and that the vectors
 * the caller supplied still read their values.
 */
public class OwnedMlStateReleaseTest extends TestSuiteBase implements AllocationTestFeatures {

	/**
	 * Destroying a {@link MeanDirection} releases the direction buffer it returned, and the
	 * embedding the caller added is left intact.
	 */
	@Test(timeout = 60000)
	public void meanDirectionReleasesBuffersAndKeepsEmbedding() {
		PackedCollection embedding = pack(3.0, 4.0);
		MeanDirection mean = new MeanDirection(2);
		mean.add(embedding);
		PackedCollection direction = mean.direction();
		assertEquals(0.8, direction.toDouble(1), 1e-6);

		mean.destroy();
		mean.destroy();

		assertTrue(direction.isDestroyed());
		assertFalse(embedding.isDestroyed());
		assertEquals(4.0, embedding.toDouble(1), 0.0);
		embedding.destroy();
	}

	/**
	 * Destroying an {@link HnswIndex} releases at least its vector store, its score destination
	 * and its query buffer, and a vector the caller inserted is left intact.
	 */
	@Test(timeout = 60000)
	public void hnswIndexReleasesStoreAndKeepsInsertedVector() {
		int dimension = 8;
		PackedCollection vector = pack(1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 2.0);
		long numberSize = allocatedMemoryOf(List.of(vector)) / dimension;
		assertTrue("Collections are not held by an accounting memory provider", numberSize > 0);

		HnswIndex index = new HnswIndex(dimension);
		index.insert("a", vector);
		long during = allocatedMemory();

		index.destroy();
		index.destroy();

		long capacity = HnswIndex.INITIAL_CAPACITY;
		long expected = numberSize * (capacity * dimension + capacity + dimension);
		long after = settledAllocatedMemory(during - expected, 2000);
		log("during=" + during + " after=" + after + " expected release=" + expected);
		assertTrue("Destroying released " + (during - after) + " of " + expected + " bytes",
				during - after >= expected);

		assertFalse(vector.isDestroyed());
		assertEquals(2.0, vector.toDouble(7), 0.0);
		vector.destroy();
	}
}
