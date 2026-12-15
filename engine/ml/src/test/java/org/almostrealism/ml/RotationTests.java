/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.TestSuiteBase;
import org.almostrealism.util.TestUtils;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for rotary position embedding (RoPE) and rotation features.
 * Validates both compilation correctness and numerical accuracy of RoPE implementation.
 *
 * @see RotationFeatures
 */
public class RotationTests extends TestSuiteBase implements RotationFeatures {

	/**
	 * Tests that permutation compilation works correctly in SequentialBlock.
	 * Double permutation (0,2,1,3 twice) should result in identity.
	 */
	@Test(timeout = 30000)
	public void permutationCompilation() {
		int batchSize = 1, seqLen = 4, heads = 2, dimHead = 8;
		TraversalPolicy inputShape = shape(batchSize, seqLen, heads, dimHead);

		PackedCollection input = new PackedCollection(inputShape).randnFill();

		// Test 1: Direct permutation evaluation
		CollectionProducer directPermute = c(p(input))
				.permute(0, 2, 1, 3)
				.permute(0, 2, 1, 3); // Should be identity
		PackedCollection directResult = directPermute.evaluate();

		// Test 2: Sequential model permutation compilation
		Model model = new Model(inputShape);
		SequentialBlock main = model.sequential();
		main.permute(0, 2, 1, 3);
		main.permute(0, 2, 1, 3); // Should be identity

		CompiledModel compiled = model.compile(false);
		PackedCollection compiledResult = compiled.forward(input);

		log("Input total: " + input.doubleStream().sum());
		log("Direct result total: " + directResult.doubleStream().sum());
		log("Compiled result total: " + compiledResult.doubleStream().sum());

		double diff = compare(input, compiledResult);
		log("Permutation compilation difference: " + diff);

		if (Math.abs(diff) > 1e-6) {
			log("SequentialBlock permutation compilation is broken!");

			// Print detailed comparison
			for (int i = 0; i < Math.min(20, input.getShape().getTotalSize()); i++) {
				log("  [" + i + "] input=" + input.toDouble(i) +
						", compiled=" + compiledResult.toDouble(i));
			}
		}

		assertEquals(input, compiledResult);
	}

	/**
	 * Tests batch cosine product computation with frequency expansion.
	 * Verifies that cos(expandedFreqs) produces correct values across batch and heads.
	 */
	@Test(timeout = 30000)
	public void batchCosineProduct() {
		int batchSize = 2;
		int heads = 3;
		int seqLen = 8;
		int rotaryDim = 16;

		PackedCollection input = new PackedCollection(shape(batchSize, heads, seqLen, rotaryDim))
				.randFill();
		PackedCollection freqs = new PackedCollection(shape(seqLen, rotaryDim))
				.randFill();

		// Expand freqs from (seqLen, rotaryDim) to (batchSize, heads, seqLen, rotaryDim)
		CollectionProducer expandedFreqs = cp(freqs)
				.repeat(0, batchSize)    // (batchSize, seqLen, rotaryDim)
				.repeat(1, heads);       // (batchSize, heads, seqLen, rotaryDim)

		CollectionProducer cosFreqs = cos(expandedFreqs);
		CollectionProducer product = cp(input).multiply(cosFreqs);

		PackedCollection cosValues = product.evaluate();

		double diff = compare(shape(batchSize, heads, seqLen, rotaryDim), pos -> {
			int b = pos[0];
			int h = pos[1];
			int s = pos[2];
			int d = pos[3];
			double freqValue = freqs.valueAt(s, d);
			return input.valueAt(b, h, s, d) * Math.cos(freqValue);
		}, cosValues);
		log("Diff = " + diff);
		assertTrue("Cosine values should match expected", diff < 1e-6);
	}

	/**
	 * Tests batch rotary sum: left * cos(freqs) + right * sin(freqs).
	 * Verifies the combined rotation operation with both inputs.
	 */
	@Test(timeout = 30000)
	public void batchRotarySum() {
		int batchSize = 2;
		int heads = 3;
		int seqLen = 8;
		int rotaryDim = 16;

		PackedCollection leftIn = new PackedCollection(shape(batchSize, heads, seqLen, rotaryDim))
				.randFill();
		PackedCollection rightIn = new PackedCollection(shape(batchSize, heads, seqLen, rotaryDim))
				.randFill();
		PackedCollection freqs = new PackedCollection(shape(seqLen, rotaryDim))
				.randFill();

		CollectionProducer expandedFreqs = cp(freqs)
				.repeat(0, batchSize)    // (batchSize, seqLen, rotaryDim)
				.repeat(1, heads);       // (batchSize, heads, seqLen, rotaryDim)

		CollectionProducer cosFreqs = cos(expandedFreqs);
		CollectionProducer sinFreqs = sin(expandedFreqs);

		// left * cos(freqs) + right * sin(freqs)
		CollectionProducer sum = cp(leftIn).multiply(cosFreqs).add(cp(rightIn).multiply(sinFreqs));
		PackedCollection result = sum.evaluate();

		double diff = compare(shape(batchSize, heads, seqLen, rotaryDim), pos -> {
					int b = pos[0];
					int h = pos[1];
					int s = pos[2];
					int d = pos[3];

					double freqValue = freqs.valueAt(s, d);
					double cosFreq = Math.cos(freqValue);
					double sinFreq = Math.sin(freqValue);
					return leftIn.valueAt(b, h, s, d) * cosFreq +
							rightIn.valueAt(b, h, s, d) * sinFreq;
				}, result);
		log("Diff = " + diff);
		assertTrue("Cosine values should match expected", diff < 1e-6);
	}

	/**
	 * Tests the rotateHalf operation that interleaves and negates halves of the input.
	 * First half becomes negated second half, second half becomes first half.
	 */
	@Test(timeout = 30000)
	public void rotateHalf() {
		int batchSize = 1;
		int heads = 2;
		int seqLen = 8;
		int rotaryDim = 16;

		PackedCollection input = new PackedCollection(shape(batchSize, heads, seqLen, rotaryDim)).randFill();

		PackedCollection out = rotateHalf(cp(input), batchSize, heads, seqLen, rotaryDim).evaluate();

		int halfDim = rotaryDim / 2;

		for (int h = 0; h < heads; h++) {
			for (int s = 0; s < seqLen; s++) {
				for (int d = 0; d < rotaryDim; d++) {
					double actual = out.valueAt(0, h, s, d);

					if (d < halfDim) {
						// First half should be -input[..., halfDim:] (negated second half of input)
						double expected = -input.valueAt(0, h, s, d + halfDim);
						assertEquals(expected, actual);
					} else {
						// Second half should be input[..., :halfDim] (first half of input)
						double expected = input.valueAt(0, h, s, d - halfDim);
						assertEquals(expected, actual);
					}
				}
			}
		}
	}

	/**
	 * Tests the rotateHalf sum: input + rotateHalf(input).
	 * Verifies that the sum of original and rotated input produces expected values.
	 */
	@Test(timeout = 30000)
	public void rotateHalfSum() {
		int batchSize = 1;
		int heads = 2;
		int seqLen = 8;
		int rotaryDim = 16;

		PackedCollection input = new PackedCollection(
				shape(batchSize, heads, seqLen, rotaryDim)).randFill();

		CollectionProducer sum =
				cp(input).add(rotateHalf(cp(input), batchSize, heads, seqLen, rotaryDim));
		PackedCollection result = sum.evaluate();

		int halfDim = rotaryDim / 2;

		double diff = compare(shape(batchSize, heads, seqLen, rotaryDim), pos -> {
					int b = pos[0];
					int h = pos[1];
					int s = pos[2];
					int d = pos[3];

					double orig = input.valueAt(b, h, s, d);
					if (d < halfDim) {
						// First half should be -input[..., halfDim:] (negated second half of input)
						return orig - input.valueAt(b, h, s, d + halfDim);
					} else {
						// Second half should be input[..., :halfDim] (first half of input)
						return orig + input.valueAt(b, h, s, d - halfDim);
					}
				}, result);
		log("Diff = " + diff);
		assertTrue("Average difference exceeded", diff < 1e-6);
	}

	/**
	 * Tests the full rotary product sum: input * cos(freqs) + rotateHalf(input) * sin(freqs).
	 * This is the complete rotary embedding application used in transformers.
	 */
	@Test(timeout = 30000)
	public void rotateHalfProductSum() {
		int batchSize = 1;
		int heads = 2;
		int seqLen = 8;
		int rotaryDim = 16;

		PackedCollection freqs = new PackedCollection(shape(seqLen, rotaryDim))
				.randFill();
		PackedCollection input = new PackedCollection(
				shape(batchSize, heads, seqLen, rotaryDim)).randFill();

		CollectionProducer in = cp(input);

		// Expand freqs from (seqLen, rotaryDim) to (batchSize, heads, seqLen, rotaryDim)
		CollectionProducer expandedFreqs = cp(freqs)
				.repeat(0, batchSize)    // (batchSize, seqLen, rotaryDim)
				.repeat(1, heads);       // (batchSize, heads, seqLen, rotaryDim)

		CollectionProducer cosFreqs = cos(expandedFreqs);
		CollectionProducer sinFreqs = sin(expandedFreqs);

		CollectionProducer rotateHalfInput =
				rotateHalf(in, batchSize, heads, seqLen, rotaryDim);
		CollectionProducer sum =
				in.multiply(cosFreqs).add(rotateHalfInput.multiply(sinFreqs));
		PackedCollection result = sum.evaluate();

		int halfDim = rotaryDim / 2;

		double diff = compare(shape(batchSize, heads, seqLen, rotaryDim), pos -> {
					int b = pos[0];
					int h = pos[1];
					int s = pos[2];
					int d = pos[3];

					// Get the frequency value for this position and dimension
					double freqValue = freqs.valueAt(s, d);
					double cosFreq = Math.cos(freqValue);
					double sinFreq = Math.sin(freqValue);

					// Get the input value
					double inputValue = input.valueAt(b, h, s, d);

					// Compute rotate_half value for this position
					double rotateHalfValue;
					if (d < halfDim) {
						// First half gets negated second half
						rotateHalfValue = -input.valueAt(b, h, s, d + halfDim);
					} else {
						// Second half gets first half
						rotateHalfValue = input.valueAt(b, h, s, d - halfDim);
					}

					// input * cos(freq) + rotate_half(input) * sin(freq)
					return inputValue * cosFreq + rotateHalfValue * sinFreq;
				}, result);
		log("Diff = " + diff);
		assertTrue("Average difference exceeded", diff < 1e-6);
	}

	/**
	 * Tests the applyRotaryTransform method directly.
	 * Verifies that the rotary transform produces correct values matching manual computation.
	 */
	@Test(timeout = 30000)
	public void applyRotaryTransform() {
		int batchSize = 2;
		int heads = 3;
		int seqLen = 8;
		int rotaryDim = 16;

		// Create random input and frequency tensors
		PackedCollection input = new PackedCollection(shape(batchSize, heads, seqLen, rotaryDim))
				.randFill();
		PackedCollection freqs = new PackedCollection(shape(seqLen, rotaryDim))
				.randFill();

		// Apply the rotary transform using the method under test
		CollectionProducer transform = applyRotaryTransform(
				cp(input), cp(freqs), batchSize, heads, seqLen, rotaryDim);
		PackedCollection result = transform.evaluate();

		int halfDim = rotaryDim / 2;

		double diff = compare(shape(batchSize, heads, seqLen, rotaryDim), pos -> {
					int b = pos[0];
					int h = pos[1];
					int s = pos[2];
					int d = pos[3];

					// Get the frequency value for this position and dimension
					double freqValue = freqs.valueAt(s, d);
					double cosFreq = Math.cos(freqValue);
					double sinFreq = Math.sin(freqValue);

					// Get the input value
					double inputValue = input.valueAt(b, h, s, d);

					// Compute rotate_half value for this position
					double rotateHalfValue;
					if (d < halfDim) {
						// First half gets negated second half
						rotateHalfValue = -input.valueAt(b, h, s, d + halfDim);
					} else {
						// Second half gets first half
						rotateHalfValue = input.valueAt(b, h, s, d - halfDim);
					}

					// input * cos(freq) + rotate_half(input) * sin(freq)
					return inputValue * cosFreq + rotateHalfValue * sinFreq;
				}, result);
		log("Diff = " + diff);
		assertTrue("Average difference exceeded", diff < 1e-6);
	}

	/**
	 * Tests applyRotaryTransform against reference data from PyTorch rotary embedding.
	 * Compares computeRotaryFreqs and applyRotaryPositionEmbedding against expected outputs.
	 *
	 * @throws Exception if reference data cannot be loaded
	 */
	@Test(timeout = 30000)
	public void applyRotaryTransformCompare() throws Exception {
		if (testProfileIs(TestUtils.PIPELINE)) return;

		String referenceDir = "/Users/michael/Documents/AlmostRealism/models/rotary_transform";

		// Load reference data
		StateDictionary referenceData = new StateDictionary(referenceDir);
		referenceData.keySet()
				.forEach(key -> log("\t" + key + " " + referenceData.get(key).getShape()));

		// Extract test configuration
		PackedCollection testConfig = referenceData.get("test_config");
		int batchSize = (int) testConfig.valueAt(0);
		int seqLen = (int) testConfig.valueAt(1);
		int heads = (int) testConfig.valueAt(2);
		int dimHead = (int) testConfig.valueAt(3);
		int rotaryDim = (int) testConfig.valueAt(4);

		log("Test configuration:");
		log("  batchSize=" + batchSize + ", seqLen=" + seqLen +
				", heads=" + heads + ", dimHead=" + dimHead + ", rotaryDim=" + rotaryDim);

		// Load test data
		PackedCollection input = referenceData.get("input");
		PackedCollection freqs = referenceData.get("freqs");
		PackedCollection invFreq = referenceData.get("inv_freq");
		PackedCollection expectedOutput = referenceData.get("expected_output");

		log("\n=== Testing computeRotaryFreqs ===");
		PackedCollection computedFreqs = computeRotaryFreqs(seqLen, invFreq).evaluate();
		log("Computed freqs shape - " + computedFreqs.getShape());
		log("Expected freqs shape - " + freqs.getShape());

		double freqDiff = compare(freqs, computedFreqs);
		log("Total frequency difference = " + freqDiff);
		assertTrue(freqDiff < 1e-6);


		log("\n=== Testing applyRotaryPositionEmbedding ===");
		Model model = new Model(shape(batchSize, heads, seqLen, dimHead));
		SequentialBlock main = model.sequential();
		main.add(applyRotaryPositionEmbedding(invFreq));

		CompiledModel compiled = model.compile(false);
		PackedCollection actualOutput = compiled.forward(input);

		double diff = compare(expectedOutput, actualOutput);
		log("Expected output shape - " + expectedOutput.getShape());
		log("Actual output shape - " + actualOutput.getShape());
		log("Average difference per element = " + diff);
		assertTrue(expectedOutput.getShape().equalsIgnoreAxis(actualOutput.getShape()));
		assertTrue(diff < 1e-4);
	}

	/**
	 * Tests ropeRotation with pre-computed weights at a specific position.
	 * Verifies that complex multiplication produces expected rotated values.
	 */
	@Test(timeout = 60000)
	public void ropeRotation() {
		if (testProfileIs(TestUtils.PIPELINE)) return;

		int heads = 12;
		int headSize = 32;

		TraversalPolicy shape = shape(heads, headSize, 2);

		PackedCollection in = new PackedCollection(shape).randFill();
		PackedCollection weights = new PackedCollection(shape(1024, headSize, 2)).randFill();

		int p = 28;

		Producer<PackedCollection> pos = c(p, 0, 0);

		CollectionProducer r = subset(shape(1, headSize, 2),
				c(p(weights)), pos);
		// r = c(p(r.get().evaluate()));

		// CollectionProducer o = multiplyComplex(traverse(1, p(in)), r.reshape(headSize, 2));
		// Repeat frequencies for each head - multiplyComplex doesn't properly broadcast
		CollectionProducer o = multiplyComplex(traverse(1, p(in)), r.traverse(1).repeat(heads));

		// TODO  Optimization should not be necessary
		// PackedCollection out = o.get().evaluate();
		PackedCollection out = ((Evaluable<PackedCollection>) ((ParallelProcess) o).optimize().get()).evaluate();

		for (int h = 0; h < heads; h++) {
			for (int i = 0; i < headSize; i++) {
				double q0 = in.valueAt(h, i, 0);
				double q1 = in.valueAt(h, i, 1);
				double fcr = weights.valueAt(p, i, 0);
				double fci = weights.valueAt(p, i, 1);

				double expected = q0 * fcr - q1 * fci;
				double actual = out.valueAt(h, i, 0);
				log("RotationTests[" + h + "][" + i + "]: " + expected + " vs " + actual);
				assertEquals(expected, actual);

				expected = q0 * fci + q1 * fcr;
				actual = out.valueAt(h, i, 1);
				log("RotationTests[" + h + "][" + i + "]: " + expected + " vs " + actual);
				assertEquals(expected, actual);
			}
		}
	}

	/**
	 * {@link RotationFeatures#ropeRotation} given the inverse frequencies rotates at any position:
	 * at every position a {@link RotationFeatures#computeRopeFreqs(int, PackedCollection) table}
	 * built from the same inverse frequencies covers, it applies the rotation the table-driven
	 * rotation applies, and at positions beyond the table — where the table has no row — it applies
	 * the split-pair rotation by {@code position * invFreq[f]} computed independently here. Inverse
	 * frequencies of the wrong length are rejected.
	 */
	@Test(timeout = 120000)
	public void ropeRotationFromInverseFrequenciesReachesAnyPosition() {
		int heads = 2;
		int headSize = 8;
		int freqDim = headSize / 2;
		int seqLen = 6;
		TraversalPolicy shape = shape(heads, freqDim, 2);

		PackedCollection invFreq = computeInvFreq(headSize, 10000.0).evaluate();
		PackedCollection input = new PackedCollection(shape).randFill();
		PackedCollection position = new PackedCollection(1);

		Model tabulated = new Model(shape);
		tabulated.add(ropeRotation(shape, computeRopeFreqs(seqLen, invFreq), p(position)));
		Model computed = new Model(shape);
		computed.add(ropeRotation(shape, cp(invFreq), p(position)));
		CompiledModel fromTable = tabulated.compile(false);
		CompiledModel fromInverse = computed.compile(false);

		try {
			for (int p = 0; p < seqLen; p++) {
				position.fill((double) p);
				double[] expected = fromTable.forward(input).toArray(0, shape.getTotalSize());
				double[] actual = fromInverse.forward(input).toArray(0, shape.getTotalSize());
				Assert.assertArrayEquals("position " + p + " within the table", expected, actual, 1e-6);
			}

			for (int p : new int[] { seqLen, 37, 300 }) {
				position.fill((double) p);
				PackedCollection out = fromInverse.forward(input);
				for (int h = 0; h < heads; h++) {
					for (int f = 0; f < freqDim; f++) {
						double angle = p * invFreq.toDouble(f);
						double x0 = input.valueAt(h, f, 0);
						double x1 = input.valueAt(h, f, 1);
						assertEquals("position " + p + " head " + h + " pair " + f + " first",
								x0 * Math.cos(angle) - x1 * Math.sin(angle), out.valueAt(h, f, 0), 1e-4);
						assertEquals("position " + p + " head " + h + " pair " + f + " second",
								x1 * Math.cos(angle) + x0 * Math.sin(angle), out.valueAt(h, f, 1), 1e-4);
					}
				}
			}

			try {
				ropeRotation(shape, cp(new PackedCollection(freqDim + 1)), p(position));
				Assert.fail("inverse frequencies of the wrong length must be rejected");
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().contains(String.valueOf(freqDim)));
			}
		} finally {
			fromTable.destroy();
			fromInverse.destroy();
			position.destroy();
			input.destroy();
			invFreq.destroy();
		}
	}

	/**
	 * {@link RotationFeatures#splitHalfRopeRotation} rotates the flat per-head layout directly:
	 * element {@code i} of each head is rotated with element {@code i + headSize / 2} by the angle
	 * of pair {@code i} at the position, from either a table or the inverse frequencies, and the
	 * result is laid out per head, as a split-half gather, {@link RotationFeatures#ropeRotation} and
	 * a merge would produce. An odd head size is rejected.
	 */
	@Test(timeout = 120000)
	public void splitHalfRopeRotationRotatesPerHeadLayout() {
		int heads = 3;
		int headSize = 8;
		int freqDim = headSize / 2;
		int seqLen = 6;
		TraversalPolicy shape = shape(1, heads * headSize);

		PackedCollection invFreq = computeInvFreq(headSize, 10000.0).evaluate();
		PackedCollection input = new PackedCollection(shape).randFill();
		PackedCollection position = new PackedCollection(1);

		Model tabulated = new Model(shape);
		tabulated.add(splitHalfRopeRotation(heads, headSize, computeRopeFreqs(seqLen, invFreq), p(position)));
		Model computed = new Model(shape);
		computed.add(splitHalfRopeRotation(heads, headSize, cp(invFreq), p(position)));
		CompiledModel fromTable = tabulated.compile(false);
		CompiledModel fromInverse = computed.compile(false);

		try {
			for (int p : new int[] { 0, 3, seqLen - 1 }) {
				position.fill((double) p);
				assertSplitHalfRotation(fromTable.forward(input), input, invFreq, p, heads, headSize);
				assertSplitHalfRotation(fromInverse.forward(input), input, invFreq, p, heads, headSize);
			}

			position.fill(300.0);
			assertSplitHalfRotation(fromInverse.forward(input), input, invFreq, 300, heads, headSize);

			try {
				splitHalfRopeRotation(heads, freqDim * 2 + 1, cp(invFreq), p(position));
				Assert.fail("an odd head size must be rejected");
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().contains(String.valueOf(freqDim * 2 + 1)));
			}
		} finally {
			fromTable.destroy();
			fromInverse.destroy();
			position.destroy();
			input.destroy();
			invFreq.destroy();
		}
	}

	/**
	 * Asserts that {@code out}, of shape {@code (heads, headSize)}, is {@code input} rotated in the
	 * split-half pairing by the angles {@code position * invFreq}.
	 *
	 * @param out      the rotated output
	 * @param input    the flat {@code heads * headSize} input
	 * @param invFreq  the inverse frequency of each pair
	 * @param position the position the angles are taken at
	 * @param heads    the number of heads
	 * @param headSize the size of each head
	 */
	private void assertSplitHalfRotation(PackedCollection out, PackedCollection input, PackedCollection invFreq,
										 int position, int heads, int headSize) {
		int freqDim = headSize / 2;
		Assert.assertEquals(heads * headSize, out.getShape().getTotalSize());

		for (int h = 0; h < heads; h++) {
			for (int i = 0; i < freqDim; i++) {
				double angle = position * invFreq.toDouble(i);
				double first = input.toDouble(h * headSize + i);
				double second = input.toDouble(h * headSize + freqDim + i);
				assertEquals("position " + position + " head " + h + " element " + i,
						first * Math.cos(angle) - second * Math.sin(angle),
						out.toDouble(h * headSize + i), 1e-4);
				assertEquals("position " + position + " head " + h + " element " + (freqDim + i),
						second * Math.cos(angle) + first * Math.sin(angle),
						out.toDouble(h * headSize + freqDim + i), 1e-4);
			}
		}
	}

	/**
	 * {@link RotationFeatures#ropeRotation} rejects frequency weights that are neither a
	 * {@code (seqLen, headSize/2, 2)} table nor {@code (headSize/2)} inverse frequencies: a table
	 * holding the wrong number of pairs, a table whose last dimension is not a {@code [cos, sin]}
	 * pair, and a two-dimensional weight. A well-formed table and inverse-frequency vector of the
	 * same pair count are both accepted.
	 */
	@Test(timeout = 60000)
	public void ropeRotationRejectsMalformedFrequencies() {
		int freqDim = 4;
		TraversalPolicy shape = shape(2, freqDim, 2);
		PackedCollection position = new PackedCollection(1);

		try {
			Assert.assertNotNull(ropeRotation(shape, cp(new PackedCollection(shape(6, freqDim, 2))), p(position)));
			Assert.assertNotNull(ropeRotation(shape, cp(new PackedCollection(freqDim)), p(position)));

			TraversalPolicy[] malformed = {
					shape(6, freqDim + 1, 2),
					shape(6, freqDim, 3),
					shape(freqDim, 2)
			};

			for (TraversalPolicy weights : malformed) {
				try {
					ropeRotation(shape, cp(new PackedCollection(weights)), p(position));
					Assert.fail("frequency weights " + weights + " must be rejected");
				} catch (IllegalArgumentException expected) {
					assertTrue(expected.getMessage().contains("(seqLen, " + freqDim + ", 2)"));
				}
			}
		} finally {
			position.destroy();
		}
	}

	/**
	 * Verify that {@link RotationFeatures#computeRopeFreqs} produces a frequency tensor
	 * with the correct shape and numerically correct cos/sin values.
	 *
	 * <p>This test is the direct guard against reverting {@code computeRopeFreqs} to a
	 * manual Java loop. If the CollectionProducer implementation is broken, this test
	 * will fail with wrong values — do NOT work around a failure by switching to Java math.</p>
	 */
	@Test(timeout = 30000)
	public void computeRopeFreqsShape() {
		double theta = 10000.0;
		int headDim = 8;
		int seqLen = 4;
		int freqDim = headDim / 2;

		PackedCollection freqCis = RotationFeatures.computeRopeFreqs(theta, headDim, seqLen).evaluate();

		assertEquals("Shape dim 0 (seqLen)", seqLen, freqCis.getShape().length(0));
		assertEquals("Shape dim 1 (freqDim)", freqDim, freqCis.getShape().length(1));
		assertEquals("Shape dim 2 (cos/sin pair)", 2, freqCis.getShape().length(2));
	}

	/**
	 * Verify that {@link RotationFeatures#computeInvFreq} rejects a base for which the inverse
	 * frequencies would be {@code NaN} — zero, negative, infinite or {@code NaN} — both directly
	 * and through {@link RotationFeatures#computeRopeFreqs}, while a valid base below one still
	 * yields {@code theta^(-2i / dimHead)}.
	 */
	@Test(timeout = 30000)
	public void computeInvFreqRejectsInvalidBase() {
		double[] invalid = { 0.0, -1.0, -10000.0, Double.POSITIVE_INFINITY,
				Double.NEGATIVE_INFINITY, Double.NaN };

		for (double theta : invalid) {
			try {
				computeInvFreq(8, theta);
				Assert.fail("Expected IllegalArgumentException for theta=" + theta);
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().contains(String.valueOf(theta)));
			}

			try {
				RotationFeatures.computeRopeFreqs(theta, 8, 4);
				Assert.fail("Expected IllegalArgumentException from computeRopeFreqs for theta=" + theta);
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().contains(String.valueOf(theta)));
			}
		}

		PackedCollection invFreq = computeInvFreq(8, 0.5).evaluate();
		assertEquals(4, invFreq.getShape().getTotalSize());
		for (int i = 0; i < 4; i++) {
			assertEquals("invFreq[" + i + "]", Math.pow(0.5, -2.0 * i / 8), invFreq.toDouble(i), 1e-6);
		}
	}

	/**
	 * Verify that {@link RotationFeatures#computeInvFreq} rejects a positive base so small that
	 * the largest inverse frequency would overflow single precision to infinity, both directly and
	 * through {@link RotationFeatures#computeRopeFreqs}, while a small base whose frequencies still
	 * fit is accepted, and a head dimension of two, whose only frequency is one, accepts any base.
	 */
	@Test(timeout = 30000)
	public void computeInvFreqRejectsOverflowingBase() {
		double[] overflowing = { Double.MIN_VALUE, 1e-100, 1e-50 };

		for (double theta : overflowing) {
			try {
				computeInvFreq(64, theta);
				Assert.fail("Expected IllegalArgumentException for theta=" + theta);
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().contains(String.valueOf(theta)));
			}

			try {
				RotationFeatures.computeRopeFreqs(theta, 64, 4);
				Assert.fail("Expected IllegalArgumentException from computeRopeFreqs for theta=" + theta);
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().contains(String.valueOf(theta)));
			}
		}

		PackedCollection small = computeInvFreq(64, 1e-30).evaluate();
		assertEquals(32, small.getShape().getTotalSize());
		double largest = Math.pow(1e-30, -62.0 / 64);
		assertTrue(Double.isFinite(small.toDouble(31)));
		assertEquals(1.0, small.toDouble(31) / largest, 1e-3);

		PackedCollection single = computeInvFreq(2, Double.MIN_VALUE).evaluate();
		assertEquals(1, single.getShape().getTotalSize());
		assertEquals(1.0, single.toDouble(0), 0.0);
	}

	/**
	 * Verify that {@link RotationFeatures#computeInvFreq} rejects a base so large that the
	 * smallest inverse frequency would fall below the smallest normal single-precision value
	 * (and be flushed to zero, leaving part of each head unrotated), both directly and through
	 * {@link RotationFeatures#computeRopeFreqs}, while a large base whose frequencies remain
	 * normal is accepted, and a head dimension of two, whose only frequency is one, accepts any
	 * finite base.
	 */
	@Test(timeout = 30000)
	public void computeInvFreqRejectsUnderflowingBase() {
		double[] underflowing = { Double.MAX_VALUE, 1e100, 1e50 };

		for (double theta : underflowing) {
			try {
				computeInvFreq(64, theta);
				Assert.fail("Expected IllegalArgumentException for theta=" + theta);
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().contains(String.valueOf(theta)));
				assertTrue(expected.getMessage().contains("underflow"));
			}

			try {
				RotationFeatures.computeRopeFreqs(theta, 64, 4);
				Assert.fail("Expected IllegalArgumentException from computeRopeFreqs for theta=" + theta);
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().contains(String.valueOf(theta)));
			}
		}

		PackedCollection large = computeInvFreq(64, 1e30).evaluate();
		assertEquals(32, large.getShape().getTotalSize());
		double smallest = Math.pow(1e30, -62.0 / 64);
		assertTrue(large.toDouble(31) > 0.0);
		assertEquals(1.0, large.toDouble(31) / smallest, 1e-3);

		PackedCollection single = computeInvFreq(2, Double.MAX_VALUE).evaluate();
		assertEquals(1, single.getShape().getTotalSize());
		assertEquals(1.0, single.toDouble(0), 0.0);
	}

	/**
	 * Verify that {@link RotationFeatures#computeInvFreq} rejects a head dimension that is not
	 * positive and even — zero would divide by zero, and an odd dimension would leave the last
	 * dimension of each head unrotated — both directly and through
	 * {@link RotationFeatures#computeRopeFreqs}, while the smallest valid dimension, two, yields
	 * the single frequency one.
	 */
	@Test(timeout = 30000)
	public void computeInvFreqRejectsInvalidHeadDimension() {
		int[] invalid = { 0, -2, -1, 1, 7 };

		for (int dimHead : invalid) {
			try {
				computeInvFreq(dimHead, 10000.0);
				Assert.fail("Expected IllegalArgumentException for dimHead=" + dimHead);
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().endsWith(" " + dimHead));
			}

			try {
				RotationFeatures.computeRopeFreqs(10000.0, dimHead, 4);
				Assert.fail("Expected IllegalArgumentException from computeRopeFreqs for dimHead=" + dimHead);
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().endsWith(" " + dimHead));
			}
		}

		PackedCollection invFreq = computeInvFreq(2, 10000.0).evaluate();
		assertEquals(1, invFreq.getShape().getTotalSize());
		assertEquals(1.0, invFreq.toDouble(0), 1e-6);
	}

	/**
	 * Verify that {@link RotationFeatures#computeRopeFreqs} produces numerically correct
	 * cos/sin values matching the expected RoPE formula.
	 *
	 * <p>For position {@code pos} and frequency index {@code f}:
	 * <pre>
	 * invFreq[f] = theta^(-2f/headDim)
	 * angle      = pos * invFreq[f]
	 * freqCis[pos, f, 0] = cos(angle)
	 * freqCis[pos, f, 1] = sin(angle)
	 * </pre>
	 */
	@Test(timeout = 30000)
	public void computeRopeFreqsValues() {
		double theta = 10000.0;
		int headDim = 8;
		int seqLen = 4;
		int freqDim = headDim / 2;

		PackedCollection freqCis = RotationFeatures.computeRopeFreqs(theta, headDim, seqLen).evaluate();

		for (int pos = 0; pos < seqLen; pos++) {
			for (int f = 0; f < freqDim; f++) {
				double invFreq = Math.pow(theta, -2.0 * f / headDim);
				double angle = pos * invFreq;

				double expectedCos = Math.cos(angle);
				double expectedSin = Math.sin(angle);

				double actualCos = freqCis.valueAt(pos, f, 0);
				double actualSin = freqCis.valueAt(pos, f, 1);

				assertEquals("cos[" + pos + "," + f + "]", expectedCos, actualCos, 1e-6);
				assertEquals("sin[" + pos + "," + f + "]", expectedSin, actualSin, 1e-6);
			}
		}
	}
}