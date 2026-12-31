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

package org.almostrealism.collect.computations.test;

import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Tests for {@link org.almostrealism.collect.CollectionProducer#cosineSimilarity}, which must
 * reduce over every element of its inputs so that collections of any rank (such as a
 * {@code [batch, channels, frames]} audio latent) yield a single similarity value, and of its
 * form with an axis, which yields one value for each item of that axis.
 */
public class CosineSimilarityTest extends TestSuiteBase {

	/**
	 * A three-dimensional input must reduce to one element equal to the cosine of the two
	 * inputs flattened, not a per-slice value along the first axis.
	 */
	@Test(timeout = 60000)
	public void multiDimensionalReducesOverAllElements() {
		PackedCollection a = new PackedCollection(shape(1, 4, 6)).randnFill();
		PackedCollection b = new PackedCollection(shape(1, 4, 6)).randnFill();

		PackedCollection result = cp(a).cosineSimilarity(cp(b)).evaluate();
		Assert.assertEquals(1, result.getShape().getTotalSize());
		assertEquals(expectedCosine(a, b), result.toDouble(0));
	}

	/**
	 * A two-dimensional input whose rows have different directions must give the cosine
	 * over the whole collection; a per-row reduction would give a different value.
	 */
	@Test(timeout = 60000)
	public void twoDimensionalMatchesFlattenedFormula() {
		PackedCollection a = pack(1.0, 0.0, 0.0, 2.0).reshape(2, 2);
		PackedCollection b = pack(1.0, 1.0, 3.0, 0.0).reshape(2, 2);

		PackedCollection result = cp(a).cosineSimilarity(cp(b)).evaluate();
		Assert.assertEquals(1, result.getShape().getTotalSize());
		assertEquals(1.0 / (Math.sqrt(5.0) * Math.sqrt(11.0) + 1e-6), result.toDouble(0));
	}

	/**
	 * Inputs traversed past axis 0 must still reduce over every element. Without
	 * re-traversing at axis 0, {@code sum()} and {@code magnitude()} would reduce each
	 * traversal item separately and yield one value per row (or per element for
	 * {@code each()}).
	 */
	@Test(timeout = 60000)
	public void traversedInputsReduceOverAllElements() {
		PackedCollection a = pack(1.0, 0.0, 0.0, 2.0).reshape(2, 2);
		PackedCollection b = pack(1.0, 1.0, 3.0, 0.0).reshape(2, 2);
		double expected = 1.0 / (Math.sqrt(5.0) * Math.sqrt(11.0) + 1e-6);

		PackedCollection rows = cp(a).traverse(1).cosineSimilarity(cp(b).traverse(1)).evaluate();
		Assert.assertEquals(1, rows.getShape().getTotalSize());
		assertEquals(expected, rows.toDouble(0));

		PackedCollection each = cp(a).each().cosineSimilarity(cp(b).each()).evaluate();
		Assert.assertEquals(1, each.getShape().getTotalSize());
		assertEquals(expected, each.toDouble(0));
	}

	/**
	 * Identical inputs must have similarity 1 and opposite inputs similarity -1, up to the
	 * stabilizing constant added to the product of the magnitudes.
	 */
	@Test(timeout = 60000)
	public void identicalAndOppositeVectors() {
		PackedCollection a = pack(3.0, -1.0, 2.0, 5.0, 0.5, -4.0).reshape(2, 3);
		PackedCollection negated = pack(-3.0, 1.0, -2.0, -5.0, -0.5, 4.0).reshape(2, 3);
		double squaredNorm = 9.0 + 1.0 + 4.0 + 25.0 + 0.25 + 16.0;
		double unit = squaredNorm / (squaredNorm + 1e-6);

		assertEquals(unit, cp(a).cosineSimilarity(cp(a)).evaluate().toDouble(0));
		assertEquals(-unit, cp(a).cosineSimilarity(cp(negated)).evaluate().toDouble(0));
	}

	/**
	 * Orthogonal inputs must have similarity 0, and a zero input must give 0 rather than NaN.
	 */
	@Test(timeout = 60000)
	public void orthogonalAndZeroVectors() {
		PackedCollection a = pack(1.0, 0.0, 0.0, 0.0);
		PackedCollection b = pack(0.0, 0.0, 1.0, 0.0);
		PackedCollection zero = pack(0.0, 0.0, 0.0, 0.0);

		assertEquals(0.0, cp(a).cosineSimilarity(cp(b)).evaluate().toDouble(0));

		double zeroSimilarity = cp(a).cosineSimilarity(cp(zero)).evaluate().toDouble(0);
		Assert.assertFalse(Double.isNaN(zeroSimilarity));
		assertEquals(0.0, zeroSimilarity);
	}

	/**
	 * With axis 1, each row is compared with the matching row, whatever the traversal axis of
	 * the inputs, and a zero row gives 0 rather than NaN.
	 */
	@Test(timeout = 60000)
	public void axisComparesEachItem() {
		PackedCollection a = pack(1.0, 0.0, 0.0, 2.0, 0.0, 0.0).reshape(3, 2);
		PackedCollection b = pack(1.0, 1.0, 0.0, -3.0, 1.0, 1.0).reshape(3, 2);
		double[] expected = { 1.0 / (Math.sqrt(2.0) + 1e-6), -6.0 / (6.0 + 1e-6), 0.0 };

		for (CollectionProducer rows : List.of(cosineSimilarity(1, cp(a), cp(b)),
				cosineSimilarity(1, cp(a).each(), cp(b).each()))) {
			double[] result = rows.evaluate().toArray();
			Assert.assertEquals(3, result.length);
			for (int i = 0; i < expected.length; i++) {
				assertEquals(expected[i], result[i]);
			}
		}
	}

	/**
	 * Comparing whole collections is the comparison at axis 0: both requests build one
	 * computation with one {@link Signature}, the key under which a compiled kernel is shared.
	 */
	@Test(timeout = 60000)
	public void wholeCollectionIsAxisZero() {
		PackedCollection a = pack(1.0, 0.0, 0.0, 2.0).reshape(2, 2);
		PackedCollection b = pack(1.0, 1.0, 3.0, 0.0).reshape(2, 2);
		CollectionProducer axisZero = cosineSimilarity(0, cp(a), cp(b));
		CollectionProducer whole = cosineSimilarity(cp(a), cp(b));

		Assert.assertEquals(axisZero.getClass(), whole.getClass());
		Assert.assertNotNull(Signature.of(axisZero));
		Assert.assertEquals(Signature.of(axisZero), Signature.of(whole));
	}

	/**
	 * The traversal axis the inputs arrive with does not change the computation: the same
	 * rows compared at axis 1 have one {@link Signature}, so they share a compiled kernel.
	 */
	@Test(timeout = 60000)
	public void inputTraversalDoesNotChangeTheSignature() {
		PackedCollection a = pack(1.0, 0.0, 0.0, 2.0, 0.0, 0.0).reshape(3, 2);
		PackedCollection b = pack(1.0, 1.0, 0.0, -3.0, 1.0, 1.0).reshape(3, 2);
		String expected = Signature.of(cosineSimilarity(1, cp(a), cp(b)));

		Assert.assertNotNull(expected);
		Assert.assertEquals(expected, Signature.of(cosineSimilarity(1, cp(a).each(), cp(b).each())));
		Assert.assertEquals(expected,
				Signature.of(cosineSimilarity(1, cp(a).traverse(1), cp(b).traverse(1))));
		Assert.assertNotEquals(expected, Signature.of(cosineSimilarity(0, cp(a), cp(b))));
	}

	/**
	 * Computes the expected cosine similarity over all elements of both collections.
	 *
	 * @param a the first collection
	 * @param b the second collection
	 * @return the cosine similarity of the flattened inputs
	 */
	private static double expectedCosine(PackedCollection a, PackedCollection b) {
		double[] x = a.toArray();
		double[] y = b.toArray();
		double dot = 0.0;
		double normX = 0.0;
		double normY = 0.0;
		for (int i = 0; i < x.length; i++) {
			dot += x[i] * y[i];
			normX += x[i] * x[i];
			normY += y[i] * y[i];
		}
		return dot / (Math.sqrt(normX) * Math.sqrt(normY) + 1e-6);
	}
}
