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

package org.almostrealism.ml.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.AttentionFeatures;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.GradientRecorder;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.DoubleSupplier;

/**
 * Verifies that the backward pass of
 * {@link org.almostrealism.ml.SequenceAttentionFeatures#sequenceCrossAttention} delivers a
 * finite-difference-correct, non-zero gradient to the key and value halves of the fused context
 * projection {@code toKvWeight}, to the key normalization weights, and to the query and output
 * projections.
 *
 * <p>The keys and values of cross-attention are computed on a {@link org.almostrealism.model.Block#branch()
 * branch} of an auxiliary context input and fed to the score and context products as graph operands,
 * so a backward pass reaches them. On {@code master} the same projections were buffered through fixed
 * tensors and read back as constants, so their analytic gradient was exactly zero — this test fails
 * against that implementation and passes only when the projections carry gradient.</p>
 *
 * <p>The scalar loss is {@code L = sum(output * G)} for a fixed random tensor {@code G}, so
 * {@code dL/dOutput = G}. The analytic gradient is captured from the backward pass through
 * {@link ModelTestFeatures#gradientRecorder(List) a parameter update that records the gradient}
 * instead of applying it, and is compared against a central finite-difference estimate per slice.</p>
 */
public class SequenceCrossAttentionGradientTest extends TestSuiteBase
		implements AttentionFeatures, ModelTestFeatures {
	/** Query sequence length of the tiny cross-attention block. */
	private static final int QUERY_SEQ = 4;
	/** Context (key/value) sequence length, deliberately different from the query length. */
	private static final int CONTEXT_SEQ = 5;
	/** Model dimension of the tiny cross-attention block. */
	private static final int DIM = 8;
	/** Number of attention heads. */
	private static final int HEADS = 2;
	/** Finite-difference step. */
	private static final double EPS = 1e-2;
	/** Tolerance on the difference relative to the largest gradient magnitude of the slice. */
	private static final double RELATIVE_TOLERANCE = 0.02;
	/** Smallest largest-magnitude a gradient may have: below it the gradient is trivially zero. */
	private static final double MINIMUM_GRADIENT = 1e-3;

	/**
	 * Gradient of cross-attention with respect to the K and V halves of {@code toKvWeight}, the query
	 * input, the key normalization weights, the query normalization weights and biases, and the query
	 * and output projections matches finite differences. The key normalization bias is not checked: it
	 * shifts every score of a query equally, which the softmax cancels, so its gradient is zero.
	 */
	@Test(timeout = 10 * 60000)
	public void crossAttentionProjectionGradients() {
		Random random = new Random(7);
		int dimHead = DIM / HEADS;
		TraversalPolicy queryShape = shape(1, QUERY_SEQ, DIM);
		TraversalPolicy contextShape = shape(1, CONTEXT_SEQ, DIM);

		PackedCollection toQ = randn(shape(DIM, DIM), 0.0, 0.5, random).evaluate();
		PackedCollection toKv = randn(shape(2 * DIM, DIM), 0.0, 0.5, random).evaluate();
		PackedCollection toOut = randn(shape(DIM, DIM), 0.0, 0.5, random).evaluate();
		PackedCollection qNormWeight = randn(shape(dimHead), 0.0, 0.5, random).evaluate();
		PackedCollection qNormBias = randn(shape(dimHead), 0.0, 0.5, random).evaluate();
		PackedCollection kNormWeight = randn(shape(dimHead), 0.0, 0.5, random).evaluate();
		PackedCollection kNormBias = randn(shape(dimHead), 0.0, 0.5, random).evaluate();
		PackedCollection queryInput = randn(queryShape, 0.0, 1.0, random).evaluate();
		PackedCollection contextInput = randn(contextShape, 0.0, 1.0, random).evaluate();
		PackedCollection outputGradient = randn(queryShape, 0.0, 1.0, random).evaluate();

		List<PackedCollection> captured = new ArrayList<>();
		GradientRecorder recorder = gradientRecorder(captured);
		Model model = new Model(queryShape, recorder);
		SequentialBlock context = new SequentialBlock(contextShape);
		model.addInput(context);

		SequentialBlock main = model.sequential();
		main.add(sequenceCrossAttention(1, QUERY_SEQ, CONTEXT_SEQ, DIM, HEADS,
				toQ, toKv, toOut, qNormWeight, qNormBias, kNormWeight, kNormBias,
				context, null));
		CompiledModel compiled = model.compile(true, true);

		compiled.forward(queryInput, contextInput);
		double[] inputAnalytic = compiled.backward(outputGradient).toArray();

		DoubleSupplier objective = outputObjective(compiled, outputGradient, queryInput, contextInput);

		int half = DIM * DIM;
		double[] kvAnalytic = recorder.gradientOfSize(2 * half);
		double[] kvNumeric = centralDifferences(toKv, EPS, objective);
		assertGradientMatches("toKvWeight K half", Arrays.copyOfRange(kvNumeric, 0, half),
				Arrays.copyOfRange(kvAnalytic, 0, half), RELATIVE_TOLERANCE, MINIMUM_GRADIENT);
		assertGradientMatches("toKvWeight V half", Arrays.copyOfRange(kvNumeric, half, 2 * half),
				Arrays.copyOfRange(kvAnalytic, half, 2 * half), RELATIVE_TOLERANCE, MINIMUM_GRADIENT);
		assertGradientMatches("query input", centralDifferences(queryInput, EPS, objective), inputAnalytic,
				RELATIVE_TOLERANCE, MINIMUM_GRADIENT);

		// The query and key normalization weights and biases are all [dimHead], and the query and output
		// projections are both [dim, dim]; match each finite difference against whichever recorded
		// gradient of that size it corresponds to, rather than relying on the order of recording.
		assertMatchingGradient("kNormWeight", centralDifferences(kNormWeight, EPS, objective), captured, dimHead);
		assertMatchingGradient("qNormWeight", centralDifferences(qNormWeight, EPS, objective), captured, dimHead);
		assertMatchingGradient("qNormBias", centralDifferences(qNormBias, EPS, objective), captured, dimHead);
		assertMatchingGradient("toQWeight", centralDifferences(toQ, EPS, objective), captured, DIM * DIM);
		assertMatchingGradient("toOutWeight", centralDifferences(toOut, EPS, objective), captured, DIM * DIM);

		compiled.destroy();
	}

	/**
	 * Asserts that some recorded gradient of the given size matches the finite-difference estimate and
	 * is not trivially zero. Used for weights that share a shape with another weight (the query and
	 * output projections, the normalization weights and biases) and so cannot be told apart by size.
	 *
	 * @param label    what the gradient is of, for the messages
	 * @param numeric  the finite-difference estimate
	 * @param recorded every gradient the backward pass recorded
	 * @param size     the number of values of the weight
	 */
	private void assertMatchingGradient(String label, double[] numeric,
										List<PackedCollection> recorded, int size) {
		double maxAbs = 0.0;
		for (double value : numeric) maxAbs = Math.max(maxAbs, Math.abs(value));
		Assert.assertTrue(label + " gradient is trivially zero", maxAbs > MINIMUM_GRADIENT);

		double best = Double.POSITIVE_INFINITY;
		for (PackedCollection candidate : recorded) {
			if (candidate.getShape().getTotalSize() != size) continue;

			double maxDiff = 0.0;
			for (int i = 0; i < numeric.length; i++) {
				maxDiff = Math.max(maxDiff, Math.abs(numeric[i] - candidate.toDouble(i)));
			}
			best = Math.min(best, maxDiff);
		}

		log(label + ": max |numeric|=" + maxAbs + " best match |diff|=" + best);
		Assert.assertTrue(label + " has no recorded gradient of size " + size,
				best < Double.POSITIVE_INFINITY);
		Assert.assertTrue(label + " gradient differs from finite difference by " + best
				+ " (max magnitude " + maxAbs + ")", best <= RELATIVE_TOLERANCE * maxAbs);
	}
}
