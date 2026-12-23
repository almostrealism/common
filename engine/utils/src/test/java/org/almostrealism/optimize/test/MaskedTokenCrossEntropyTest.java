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

package org.almostrealism.optimize.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.MaskedTokenCrossEntropy;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.NegativeLogLikelihood;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Random;

/**
 * Tests for {@link MaskedTokenCrossEntropy}: on the unmasked rows it equals the one-hot
 * {@link NegativeLogLikelihood} of the log-softmax of the logits, and masked rows contribute
 * neither loss nor gradient.
 *
 * <p>Targets are {@code (rows, 2)} collections of literal {@code [token id, mask]} pairs. The
 * logits are drawn on the device and read back only to compute the host reference values.</p>
 */
public class MaskedTokenCrossEntropyTest extends TestSuiteBase implements LayerFeatures {
	/** Number of rows (sequence positions). */
	private static final int ROWS = 6;

	/** Size of the vocabulary. */
	private static final int VOCAB = 50;

	/** Relative tolerance of comparisons between device and host values. */
	private static final double TOLERANCE = 1e-4;

	/** Deterministic random source for the logits. */
	private final Random random = new Random(3);

	/**
	 * The mean of the loss terms equals the one-hot negative log likelihood of the log-softmax of
	 * the unmasked rows alone, and the host-computed cross-entropy of those rows.
	 */
	@Test(timeout = 120000)
	public void lossEqualsOneHotLossOnUnmaskedRows() {
		PackedCollection logits = logits();
		PackedCollection target = target();

		double actual = mean(new MaskedTokenCrossEntropy().loss(cp(logits), cp(target)).evaluate());

		double[] z = logits.toArray(0, ROWS * VOCAB);
		double[] t = target.toArray(0, ROWS * MaskedTokenCrossEntropy.TARGET_WIDTH);
		double expected = 0.0;
		int count = 0;
		for (int r = 0; r < ROWS; r++) {
			if (mask(t, r) == 0) continue;
			expected += logSumExp(z, r) - z[r * VOCAB + id(t, r)];
			count++;
		}

		expected /= count;

		double oneHotLoss = new NegativeLogLikelihood()
				.loss(logSoftmax(cp(logits)), maskedOneHot(target)).evaluate()
				.doubleStream().sum() / count;

		log("maskedLoss=" + actual + " oneHotLoss=" + oneHotLoss + " hostLoss=" + expected);
		Assert.assertEquals(oneHotLoss, actual, TOLERANCE * Math.abs(oneHotLoss));
		Assert.assertEquals(expected, actual, TOLERANCE * Math.abs(expected));
	}

	/**
	 * The gradient is {@code (softmax - onehot) / count} on each unmasked row and exactly zero on
	 * every masked row, and changing the logits or the target token of a masked row changes
	 * neither the loss nor the gradient.
	 */
	@Test(timeout = 120000)
	public void maskedRowsContributeNoLossOrGradient() {
		PackedCollection logits = logits();
		PackedCollection target = target();
		MaskedTokenCrossEntropy loss = new MaskedTokenCrossEntropy();

		double[] z = logits.toArray(0, ROWS * VOCAB);
		double[] t = target.toArray(0, ROWS * MaskedTokenCrossEntropy.TARGET_WIDTH);
		double[] gradient = loss.gradient(cp(logits), cp(target)).evaluate().toArray(0, ROWS * VOCAB);
		double count = 0;
		for (int r = 0; r < ROWS; r++) count += mask(t, r);

		for (int r = 0; r < ROWS; r++) {
			double lse = logSumExp(z, r);
			for (int j = 0; j < VOCAB; j++) {
				double g = gradient[r * VOCAB + j];
				if (mask(t, r) == 0) {
					Assert.assertEquals("masked row " + r + " has a gradient", 0.0, g, 0.0);
				} else {
					double expected = (Math.exp(z[r * VOCAB + j] - lse) - (j == id(t, r) ? 1 : 0)) / count;
					Assert.assertEquals("row " + r + " column " + j, expected, g, TOLERANCE);
				}
			}
		}

		PackedCollection changedLogits = cp(logits)
				.add(randn(shape(ROWS, VOCAB), random).multiply(5.0)
						.multiply(c(1.0).subtract(perElement(cp(target), MaskedTokenCrossEntropy.MASK_COLUMN))))
				.evaluate();
		PackedCollection changedTarget = PackedCollection.of(3, 1, 24, 0, 42, 1, 8, 1, 36, 0, 11, 1)
				.reshape(target.getShape());

		double before = mean(loss.loss(cp(logits), cp(target)).evaluate());
		double after = mean(loss.loss(cp(changedLogits), cp(changedTarget)).evaluate());
		Assert.assertEquals("a masked row changed the loss", before, after, TOLERANCE * Math.abs(before));

		double[] changedGradient = loss.gradient(cp(changedLogits), cp(changedTarget))
				.evaluate().toArray(0, ROWS * VOCAB);
		for (int i = 0; i < gradient.length; i++) {
			Assert.assertEquals("a masked row changed the gradient at " + i, gradient[i], changedGradient[i], TOLERANCE);
		}
	}

	/** With every row masked the loss and its gradient are zero rather than undefined. */
	@Test(timeout = 120000)
	public void fullyMaskedTargetHasZeroLoss() {
		PackedCollection none = PackedCollection.of(3, 0, 17, 0, 42, 0, 8, 0, 29, 0, 11, 0)
				.reshape(shape(ROWS, MaskedTokenCrossEntropy.TARGET_WIDTH));
		MaskedTokenCrossEntropy loss = new MaskedTokenCrossEntropy();
		PackedCollection logits = logits();

		Assert.assertEquals(0.0, mean(loss.loss(cp(logits), cp(none)).evaluate()), 0.0);
		for (double g : loss.gradient(cp(logits), cp(none)).evaluate().toArray(0, ROWS * VOCAB)) {
			Assert.assertEquals(0.0, g, 0.0);
		}
	}

	/**
	 * A target that does not hold a token id and a mask for every row of the logits is rejected
	 * when the loss and the gradient are built, whether it has too few or too many values, and a
	 * logits shape with leading dimensions is flattened into rows for the target shape.
	 */
	@Test(timeout = 60000)
	public void rejectsTargetOfWrongSize() {
		MaskedTokenCrossEntropy loss = new MaskedTokenCrossEntropy();
		PackedCollection logits = new PackedCollection(shape(ROWS, VOCAB));
		PackedCollection tooFew = new PackedCollection(shape(ROWS));
		PackedCollection tooMany = new PackedCollection(shape(ROWS, MaskedTokenCrossEntropy.TARGET_WIDTH + 1));

		for (PackedCollection target : List.of(tooFew, tooMany)) {
			assertRejected(() -> loss.loss(cp(logits), cp(target)));
			assertRejected(() -> loss.gradient(cp(logits), cp(target)));
		}

		Assert.assertEquals(shape(ROWS * 3, MaskedTokenCrossEntropy.TARGET_WIDTH),
				loss.targetShape(shape(3, ROWS, VOCAB)));
	}

	/**
	 * {@link ModelOptimizer} trains a projection to logits with this loss, reading each sample's
	 * target in the loss's compact {@code (rows, 2)} target shape, and the loss falls.
	 */
	@Test(timeout = 5 * 60000)
	public void trainsWithModelOptimizer() {
		int dim = 8;
		TraversalPolicy inputShape = shape(ROWS, dim);
		PackedCollection weights = new PackedCollection(shape(VOCAB, dim));
		randn(weights.getShape(), random).multiply(0.1).into(weights.traverseEach()).evaluate();

		Model model = new Model(inputShape, 0.5);
		model.add(dense(inputShape, weights, null, false));
		CompiledModel compiled = model.compile();

		MaskedTokenCrossEntropy loss = new MaskedTokenCrossEntropy();
		Assert.assertEquals(shape(ROWS, MaskedTokenCrossEntropy.TARGET_WIDTH),
				loss.targetShape(compiled.getOutputShape()));

		List<ValueTarget<PackedCollection>> samples = List.of(
				ValueTarget.of(new PackedCollection(inputShape).randnFill(random), target()));
		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(samples));
		optimizer.setLossFunction(loss);
		optimizer.setLogFrequency(0);

		optimizer.optimize(1);
		double first = optimizer.getLoss();
		optimizer.optimize(10);
		double last = optimizer.getLoss();
		log("firstLoss=" + first + " lastLoss=" + last);
		Assert.assertTrue("the loss must fall", Double.isFinite(last) && last < first);
		compiled.destroy();
	}

	/**
	 * Asserts that building a computation fails with an {@link IllegalArgumentException}.
	 *
	 * @param build the construction expected to be rejected
	 */
	private static void assertRejected(Runnable build) {
		try {
			build.run();
		} catch (IllegalArgumentException e) {
			return;
		}

		Assert.fail("a target of the wrong size was accepted");
	}

	/**
	 * Returns random logits drawn on the device.
	 *
	 * @return a {@code (rows, vocabulary)} collection of logits
	 */
	private PackedCollection logits() {
		return randn(shape(ROWS, VOCAB), random).multiply(3.0).evaluate();
	}

	/**
	 * Returns the target used by most tests: rows 1 and 4 are masked out.
	 *
	 * @return the {@code (rows, 2)} target of token ids and masks
	 */
	private PackedCollection target() {
		return PackedCollection.of(3, 1, 17, 0, 42, 1, 8, 1, 29, 0, 11, 1)
				.reshape(shape(ROWS, MaskedTokenCrossEntropy.TARGET_WIDTH));
	}

	/**
	 * Returns the {@code (rows, vocabulary)} one-hot of the target ids, with masked rows zero,
	 * built by gathering each element's row from the target. This is independent of the
	 * comparison the loss itself uses.
	 *
	 * @param target the target
	 * @return the masked one-hot target
	 */
	private CollectionProducer maskedOneHot(PackedCollection target) {
		CollectionProducer columns = integers(0, ROWS * VOCAB).mod(VOCAB);
		return equals(columns, perElement(cp(target), MaskedTokenCrossEntropy.TOKEN_COLUMN).reshape(shape(ROWS * VOCAB)))
				.multiply(perElement(cp(target), MaskedTokenCrossEntropy.MASK_COLUMN).reshape(shape(ROWS * VOCAB)))
				.reshape(shape(ROWS, VOCAB));
	}

	/**
	 * Returns, for every element of a {@code (rows, vocabulary)} collection, the value of one
	 * column of the target at the element's row.
	 *
	 * @param target the target
	 * @param column the target column
	 * @return the gathered values, of shape {@code (rows, vocabulary)}
	 */
	private CollectionProducer perElement(CollectionProducer target, int column) {
		CollectionProducer index = floor(integers(0, ROWS * VOCAB).divide(VOCAB))
				.multiply(MaskedTokenCrossEntropy.TARGET_WIDTH).add(column);
		return c(shape(ROWS * VOCAB), target, index).reshape(shape(ROWS, VOCAB));
	}

	/**
	 * Returns the target token id of a row of a target read back to the host.
	 *
	 * @param target the target values
	 * @param row    the row
	 * @return the token id
	 */
	private static int id(double[] target, int row) {
		return (int) target[row * MaskedTokenCrossEntropy.TARGET_WIDTH + MaskedTokenCrossEntropy.TOKEN_COLUMN];
	}

	/**
	 * Returns the mask of a row of a target read back to the host.
	 *
	 * @param target the target values
	 * @param row    the row
	 * @return the mask weight
	 */
	private static double mask(double[] target, int row) {
		return target[row * MaskedTokenCrossEntropy.TARGET_WIDTH + MaskedTokenCrossEntropy.MASK_COLUMN];
	}

	/**
	 * Returns the log of the sum of the exponentials of one row of logits read back to the host.
	 *
	 * @param logits the logits, row by row
	 * @param row    the row
	 * @return the log-sum-exp of the row
	 */
	private static double logSumExp(double[] logits, int row) {
		double max = Double.NEGATIVE_INFINITY;
		for (int j = 0; j < VOCAB; j++) max = Math.max(max, logits[row * VOCAB + j]);
		double sum = 0.0;
		for (int j = 0; j < VOCAB; j++) sum += Math.exp(logits[row * VOCAB + j] - max);
		return max + Math.log(sum);
	}

	/**
	 * Returns the mean of the values of a collection of loss terms.
	 *
	 * @param terms the loss terms
	 * @return their mean
	 */
	private static double mean(PackedCollection terms) {
		return terms.doubleStream().average().orElse(0);
	}
}
