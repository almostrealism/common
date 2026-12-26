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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.audio.similarity.NeighborVector;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies what the dot product of two {@link NeighborVector}s measures.
 */
public class NeighborVectorTest extends TestSuiteBase {

	/**
	 * For two records with the same embedding the product is one plus the ratio of
	 * their lengths, over the whole range of lengths.
	 */
	@Test(timeout = 120000)
	public void lengthsCompareByTheirRatio() {
		PackedCollection embedding = pack(3.0, 0.0, 4.0);
		int[] lengths = { 1, 2, 3, 9, 30, 184, 900 };

		for (int a : lengths) {
			for (int b : lengths) {
				double ratio = Math.min(a, b) / (double) Math.max(a, b);
				Assert.assertEquals(a + " and " + b, 1.0 + ratio,
						product(NeighborVector.of(embedding, a), NeighborVector.of(embedding, b)), 0.09);
			}
		}
	}

	/** A vector without a length compares embeddings alone, whatever their scale. */
	@Test(timeout = 120000)
	public void aVectorWithoutALengthComparesEmbeddings() {
		PackedCollection query = NeighborVector.of(pack(3.0, 0.0, 4.0), 0);

		Assert.assertEquals(1.0, product(query, NeighborVector.of(pack(0.3, 0.0, 0.4), 12)), 1e-4);
		Assert.assertEquals(0.6, product(query, NeighborVector.of(pack(2.0, 0.0, 0.0), 80)), 1e-4);
	}

	/** Returns the dot product of two vectors. */
	private double product(PackedCollection a, PackedCollection b) {
		Assert.assertEquals(a.getMemLength(), b.getMemLength());
		return cp(a).multiply(cp(b)).sum(0).evaluate().toDouble();
	}
}
