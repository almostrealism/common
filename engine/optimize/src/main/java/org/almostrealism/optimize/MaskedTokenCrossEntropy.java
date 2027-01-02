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

package org.almostrealism.optimize;

import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * Cross-entropy of next-token logits against integer target token ids, with a per-row loss
 * mask, computed without a {@code (rows, vocabulary)} one-hot target.
 *
 * <p>The output is the raw logits of a language model, of shape {@code (rows, vocabulary)}
 * (any leading dimensions are flattened into rows). The target holds two values for each row:
 * the id of the target token at {@link #TOKEN_COLUMN} and the weight of the row at
 * {@link #MASK_COLUMN}, 1 for a row that is trained on and 0 for a row that is masked out
 * (a prompt token, or padding). It is a {@code (rows, }{@value #TARGET_WIDTH}{@code )}
 * collection, so a sample of a long sequence over a large vocabulary carries two values per
 * position rather than a whole vocabulary of them.</p>
 *
 * <p>The negative log likelihood of row {@code r} is the log-softmax of its logits at the
 * target token, negated: {@code nll[r] = logsumexp(z[r]) - z[r, id[r]]}. The loss is the mean
 * of {@code nll} over the rows whose mask is 1, which is the loss a one-hot
 * {@link NegativeLogLikelihood} over log-softmax outputs gives for those rows alone; masked rows
 * contribute nothing to it, and nothing to its gradient. When every row is masked the loss and
 * its gradient are zero.</p>
 *
 * <p>The target token's logit and the one-hot term of the gradient are formed from a comparison
 * of each column position with the row's target id inside the computation, so neither the
 * target nor any intermediate of the loss is a vocabulary-wide one-hot collection.</p>
 *
 * @see NegativeLogLikelihood
 * @see LossProvider
 */
public class MaskedTokenCrossEntropy implements LossProvider, CollectionFeatures {
	/** The position, within a target row, of the target token id. */
	public static final int TOKEN_COLUMN = 0;

	/** The position, within a target row, of the row's mask weight. */
	public static final int MASK_COLUMN = 1;

	/** The number of values in a target row. */
	public static final int TARGET_WIDTH = 2;

	/**
	 * Returns the loss terms, one for each row: {@code mask[r] * nll[r] * rows / count}, where
	 * {@code count} is the number of unmasked rows, so that the mean of the terms is the mean
	 * negative log likelihood of the unmasked rows.
	 *
	 * @param output the logits, of shape {@code (rows, vocabulary)}
	 * @param target the target token id and mask of each row, of shape
	 *               {@code (rows, }{@value #TARGET_WIDTH}{@code )}
	 * @return a producer of the loss term of each row
	 * @throws IllegalArgumentException if either producer has no shape, or the target does not
	 *                                  hold {@value #TARGET_WIDTH} values for each row of the output
	 */
	@Override
	public CollectionProducer loss(Producer<PackedCollection> output,
								   Producer<PackedCollection> target) {
		TraversalPolicy logits = logits(output);
		int rows = logits.length(0);
		int vocab = logits.length(1);
		CollectionProducer z = c(output).reshape(logits);

		CollectionProducer picked = z.multiply(oneHot(target, rows, vocab)).traverse(1).sum().reshape(shape(rows));
		return logSumExp(z, rows, vocab).subtract(picked).multiply(rowWeights(target, rows)).multiply(c(rows));
	}

	/**
	 * Returns the gradient of the loss with respect to the logits: for each row,
	 * {@code mask[r] / count * (softmax(z[r]) - onehot(id[r]))}, in the shape of the output.
	 * Masked rows have a zero gradient.
	 *
	 * @param output the logits, of shape {@code (rows, vocabulary)}
	 * @param target the target token id and mask of each row
	 * @return a producer of the gradient, in the shape of the output
	 * @throws IllegalArgumentException if either producer has no shape, or the target does not
	 *                                  hold {@value #TARGET_WIDTH} values for each row of the output
	 */
	@Override
	public Producer<PackedCollection> gradient(Producer<PackedCollection> output,
											   Producer<PackedCollection> target) {
		TraversalPolicy logits = logits(output);
		int rows = logits.length(0);
		int vocab = logits.length(1);

		CollectionProducer z = c(output).reshape(logits);
		CollectionProducer softmax = z.subtract(perRow(logSumExp(z, rows, vocab), rows, vocab)).exp();
		return softmax.subtract(oneHot(target, rows, vocab)).multiply(perRow(rowWeights(target, rows), rows, vocab))
				.reshape(Shape.requireShape("Masked Token Cross Entropy", output));
	}

	/**
	 * Returns the log of the sum of the exponentials of each row of logits, in the numerically
	 * stable form {@code m + log(sum(exp(z - m)))} where {@code m} is the row maximum. The maximum
	 * is held constant for differentiation, since the result does not depend on it.
	 *
	 * @param z     the logits, of shape {@code (rows, vocabulary)}
	 * @param rows  the number of rows
	 * @param vocab the size of the vocabulary
	 * @return a producer of the log-sum-exp of each row, of shape {@code (rows)}
	 */
	private CollectionProducer logSumExp(CollectionProducer z, int rows, int vocab) {
		CollectionProducer max = stopGradient(traverse(1, z).max());
		return z.subtract(perRow(max, rows, vocab)).exp().traverse(1).sum()
				.log().reshape(shape(rows)).add(max.reshape(shape(rows)));
	}

	/**
	 * Returns a {@code (rows, vocabulary)} computation that repeats one value of each row across
	 * the vocabulary.
	 *
	 * @param values a producer of one value for each row
	 * @param rows   the number of rows
	 * @param vocab  the size of the vocabulary
	 * @return the values repeated along every row
	 */
	private CollectionProducer perRow(CollectionProducer values, int rows, int vocab) {
		return repeat(vocab, values.reshape(shape(rows)).traverseEach()).reshape(shape(rows, vocab));
	}

	/**
	 * Returns the shape of the target for logits of the given shape:
	 * {@code (rows, }{@value #TARGET_WIDTH}{@code )}, a token id and a mask weight for each row.
	 *
	 * @param outputShape the shape of the logits
	 * @return the shape of the target
	 */
	@Override
	public TraversalPolicy targetShape(TraversalPolicy outputShape) {
		return shape(logits(outputShape).length(0), TARGET_WIDTH);
	}

	/**
	 * Returns the weight of each row in the mean: {@code mask[r] / max(count, 1)}, where
	 * {@code count} is the sum of the mask, so that a fully masked target weighs every row zero.
	 *
	 * @param target the target token id and mask of each row
	 * @param rows   the number of rows
	 * @return a producer of the weight of each row, of shape {@code (rows)}
	 */
	private CollectionProducer rowWeights(Producer<PackedCollection> target, int rows) {
		CollectionProducer mask = column(target, rows, MASK_COLUMN);
		return mask.divide(max(mask.sum(), c(1.0)));
	}

	/**
	 * Returns a {@code (rows, vocabulary)} computation that is 1 where the column is the row's
	 * target token id and 0 elsewhere. It is an expression of the column position and the
	 * target id, evaluated where it is used rather than stored.
	 *
	 * @param target the target token id and mask of each row
	 * @param rows   the number of rows
	 * @param vocab  the size of the vocabulary
	 * @return the one-hot comparison
	 */
	private CollectionProducer oneHot(Producer<PackedCollection> target, int rows, int vocab) {
		TraversalPolicy logits = shape(rows, vocab);
		CollectionProducer columns = repeat(rows, integers(0, vocab).traverse(0)).reshape(logits);
		return equals(columns, perRow(column(target, rows, TOKEN_COLUMN), rows, vocab));
	}

	/**
	 * Returns one column of the target, one value for each row.
	 *
	 * @param target the target token id and mask of each row
	 * @param rows   the number of rows
	 * @param column the column, {@link #TOKEN_COLUMN} or {@link #MASK_COLUMN}
	 * @return a producer of the column, of shape {@code (rows)}
	 * @throws IllegalArgumentException if the target does not hold {@value #TARGET_WIDTH} values
	 *                                  for each row
	 */
	private CollectionProducer column(Producer<PackedCollection> target, int rows, int column) {
		long size = Shape.requireShape("Masked Token Cross Entropy", target).getTotalSizeLong();
		if (size != (long) rows * TARGET_WIDTH) {
			throw new IllegalArgumentException("The target must hold " + TARGET_WIDTH +
					" values for each of the " + rows + " rows of the output, not " + size);
		}

		return subset(shape(rows, 1), c(target).reshape(shape(rows, TARGET_WIDTH)), 0, column)
				.reshape(shape(rows));
	}

	/**
	 * Returns the shape of the logits as {@code (rows, vocabulary)}.
	 *
	 * @param output the logits
	 * @return the shape of the logits as rows of the vocabulary
	 * @throws IllegalArgumentException if the output has no shape
	 */
	private TraversalPolicy logits(Producer<PackedCollection> output) {
		return logits(Shape.requireShape("Masked Token Cross Entropy", output));
	}

	/**
	 * Returns the given shape of logits as {@code (rows, vocabulary)}: the last dimension is the
	 * vocabulary and every leading dimension is flattened into rows.
	 *
	 * @param shape the shape of the logits
	 * @return the shape of the logits as rows of the vocabulary
	 */
	private TraversalPolicy logits(TraversalPolicy shape) {
		int vocab = shape.length(shape.getDimensions() - 1);
		return shape((int) (shape.getTotalSizeLong() / vocab), vocab);
	}
}
