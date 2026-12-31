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

package org.almostrealism.collect.computations.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DynamicIndexProjectionProducerComputation;
import org.almostrealism.collect.computations.IndexProjectionProducerComputation;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests that the signature of an index projection describes the projection itself, so two
 * projections that differ only in how they map indices are never given the same compiled
 * kernel. Each test evaluates the first projection, so its kernel is available for reuse,
 * and then checks that the second one still produces its own values.
 */
public class IndexProjectionSignatureTest extends TestSuiteBase {

	/**
	 * Two raw projections with the same name, shape and input, one the identity and the
	 * other a reversal, have different signatures and evaluate to different values.
	 */
	@Test(timeout = 60000)
	public void lambdaProjectionsDoNotShareKernel() {
		int n = 6;
		PackedCollection input = pack(0, 1, 2, 3, 4, 5);
		TraversalPolicy shape = shape(n);

		IndexProjectionProducerComputation identity = new IndexProjectionProducerComputation(
				"project", shape, idx -> idx, cp(input));
		IndexProjectionProducerComputation reverse = new IndexProjectionProducerComputation(
				"project", shape, idx -> e(n - 1).subtract(idx), cp(input));

		PackedCollection a = identity.evaluate();
		PackedCollection b = reverse.evaluate();
		for (int i = 0; i < n; i++) {
			assertEquals(i, a.toDouble(i));
			assertEquals(n - 1 - i, b.toDouble(i));
		}

		assertDistinctSignatures(identity, reverse);
	}

	/**
	 * Two projections built from the same lambda, which compute the same thing, still
	 * have the same signature, so the kernel can be reused for them.
	 */
	@Test(timeout = 60000)
	public void equalProjectionsShareSignature() {
		int n = 6;
		PackedCollection input = pack(0, 1, 2, 3, 4, 5);
		TraversalPolicy shape = shape(n);
		Producer<PackedCollection> in = cp(input);

		IndexProjectionProducerComputation first = new IndexProjectionProducerComputation(
				"project", shape, idx -> e(n - 1).subtract(idx), in);
		IndexProjectionProducerComputation second = new IndexProjectionProducerComputation(
				"project", shape, idx -> e(n - 1).subtract(idx), in);

		assertNotNull(first.signature());
		assertEquals(first.signature(), second.signature());
	}

	/**
	 * Two permutations of a cube that produce the same output shape, one swapping the last
	 * two axes and the other the first two, have different signatures and evaluate to
	 * different values.
	 */
	@Test(timeout = 60000)
	public void cubePermutationsDoNotShareKernel() {
		int n = 3;
		PackedCollection input = integers(0, n * n * n).reshape(shape(n, n, n)).evaluate();

		CollectionProducer last = cp(input).permute(0, 2, 1);
		CollectionProducer first = cp(input).permute(1, 0, 2);

		PackedCollection a = last.evaluate();
		PackedCollection b = first.evaluate();
		for (int i = 0; i < n; i++) {
			for (int j = 0; j < n; j++) {
				for (int k = 0; k < n; k++) {
					int out = (i * n + j) * n + k;
					assertEquals((i * n + k) * n + j, a.toDouble(out));
					assertEquals((j * n + i) * n + k, b.toDouble(out));
				}
			}
		}

		assertDistinctSignatures(last, first);
	}

	/**
	 * Two dynamic projections with the same name, shape and inputs, which read their
	 * index input in different ways, have different signatures and evaluate to different
	 * values.
	 */
	@Test(timeout = 60000)
	public void dynamicProjectionsDoNotShareKernel() {
		int n = 4;
		PackedCollection input = pack(0, 10, 20, 30);
		PackedCollection index = pack(3, 2, 1, 0);
		TraversalPolicy shape = shape(n);

		CollectionProducer direct = new DynamicIndexProjectionProducerComputation("gather", shape,
				(args, idx) -> args[2].getValueAt(idx).toInt(), cp(input), cp(index));
		CollectionProducer inverted = new DynamicIndexProjectionProducerComputation("gather", shape,
				(args, idx) -> e(n - 1).subtract(args[2].getValueAt(idx).toInt()), cp(input), cp(index));

		PackedCollection a = direct.evaluate();
		PackedCollection b = inverted.evaluate();
		for (int i = 0; i < n; i++) {
			assertEquals(10 * (n - 1 - i), a.toDouble(i));
			assertEquals(10 * i, b.toDouble(i));
		}

		assertDistinctSignatures(direct, inverted);
	}

	/**
	 * Asserts that two computations cannot be given the same kernel by signature: either
	 * one of them has no signature, so its kernel is never looked up, or the two differ.
	 *
	 * @param a the first computation
	 * @param b the second computation
	 */
	private void assertDistinctSignatures(Producer<?> a, Producer<?> b) {
		String first = Signature.of(a);
		String second = Signature.of(b);
		if (first == null || second == null) return;
		assertNotEquals(first, second);
	}
}
