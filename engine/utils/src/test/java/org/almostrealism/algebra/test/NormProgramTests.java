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

package org.almostrealism.algebra.test;

import io.almostrealism.uml.Signature;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the one computation of the L2 norm: {@code length(v)} is {@code magnitude} of the vectors
 * traversed at their last axis, and {@code lengthSq(v)} is the sum of squares {@code magnitude}
 * takes the square root of, so each pair builds one program with one signature, one value and
 * one gradient.
 */
public class NormProgramTests extends TestSuiteBase {

	/** The length of each of the {@link #vectors()}. */
	private static final double[] LENGTHS = { 5.0, 3.0, Math.sqrt(0.75), 2.5 };

	/**
	 * Four vectors of three components, some of them with negative components.
	 *
	 * @return the vectors, {@code [4, 3]}
	 */
	private PackedCollection vectors() {
		return pack(3.0, 4.0, 0.0,
				-1.0, 2.0, -2.0,
				0.5, -0.5, 0.5,
				2.0, 0.0, -1.5).reshape(shape(4, 3));
	}

	/** For a batch of vectors, {@code length} is the magnitude of each vector. */
	@Test(timeout = 60000)
	public void lengthIsTheMagnitudeOfEachVector() {
		CollectionProducer vectors = cp(vectors());

		CollectionProducer length = length(vectors);
		CollectionProducer magnitude = magnitude(traverse(1, vectors));
		Assert.assertEquals(magnitude.getClass(), length.getClass());
		Assert.assertNotNull(Signature.of(magnitude));
		Assert.assertEquals(Signature.of(magnitude), Signature.of(length));
		Assert.assertEquals(shape(4, 1).getTotalSize(), shape(length).getTotalSize());
		Assert.assertArrayEquals(LENGTHS, length.evaluate().toArray(), 1e-5);

		CollectionProducer lengthSq = lengthSq(vectors);
		Assert.assertEquals(Signature.of(sq(traverse(1, vectors)).sum()), Signature.of(lengthSq));
		double[] squares = lengthSq.evaluate().toArray();
		for (int i = 0; i < LENGTHS.length; i++) {
			Assert.assertEquals(LENGTHS[i] * LENGTHS[i], squares[i], 1e-5);
		}
	}

	/** For a single vector, {@code length} is the magnitude of the whole vector. */
	@Test(timeout = 60000)
	public void lengthOfOneVectorIsItsMagnitude() {
		CollectionProducer vector = cp(pack(-1.0, 2.0, -2.0));
		Assert.assertEquals(Signature.of(magnitude(vector)), Signature.of(length(vector)));
		Assert.assertEquals(3.0, length(vector).evaluate().toDouble(0), 1e-6);
	}

	/**
	 * The output-reduced delta of {@code length} is {@code g * v / |v|} for each vector and that of
	 * {@code lengthSq} is {@code 2 * g * v}.
	 */
	@Test(timeout = 60000)
	public void gradients() {
		PackedCollection values = vectors();
		PackedCollection gradient = pack(0.5, -1.0, 2.0, 0.25).reshape(shape(4, 1));
		CollectionProducer v = cp(values);

		double[] length = length(v).delta(v, ReduceAxis.OUT, cp(gradient)).evaluate().toArray();
		double[] lengthSq = lengthSq(v).delta(v, ReduceAxis.OUT, cp(gradient)).evaluate().toArray();

		double[] x = values.toArray();
		double[] g = gradient.toArray();
		for (int i = 0; i < x.length; i++) {
			int vectorIndex = i / 3;
			Assert.assertEquals("length gradient " + i,
					g[vectorIndex] * x[i] / LENGTHS[vectorIndex], length[i], 1e-5);
			Assert.assertEquals("lengthSq gradient " + i,
					2.0 * g[vectorIndex] * x[i], lengthSq[i], 1e-5);
		}
	}
}
