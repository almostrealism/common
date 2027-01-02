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

package org.almostrealism.collect.test;

import io.almostrealism.collect.CollectionExtent;
import io.almostrealism.collect.RepeatTraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.error.Try;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.Supplier;

/**
 * Tests for TraversalPolicy and its dimension manipulation operations.
 */
public class TraversalPolicyTests extends TestSuiteBase {
	/**
	 * Tests flatten required with single dimension.
	 */
	@Test(timeout = 10000)
	public void flattenRequired1() {
		TraversalPolicy shape = shape(10, 2048, 1024)
				.traverse(0)
				.flatten(true, 1024);
		TraversalPolicy expected = shape(10 * 2048, 1024).traverse(0);
		Assert.assertEquals(expected, shape);
	}

	/**
	 * Tests flatten required with multiple dimensions.
	 */
	@Test(timeout = 10000)
	public void flattenRequired2() {
		TraversalPolicy shape = shape(10, 2048, 1024, 4)
				.traverse(3)
				.flatten(true, 1024, 4);
		TraversalPolicy expected = shape(10 * 2048, 1024, 4).traverse(2);
		Assert.assertEquals(expected, shape);
	}

	/**
	 * Tests permute with 3 dimensions.
	 */
	@Test(timeout = 10000)
	public void permute3() {
		TraversalPolicy shape = new TraversalPolicy(2, 4, 3);
		TraversalPolicy permuted = shape.permute(1, 0, 2);

		assertEquals(4, permuted.length(0));
		assertEquals(2, permuted.length(1));
		assertEquals(3, permuted.length(2));

		assertEquals(3, permuted.inputSizeLong(2));
		assertEquals(12, permuted.inputSizeLong(1));
		assertEquals(24, permuted.inputSizeLong(0));

		for (int i = 0; i < 2; i++) {
			for (int j = 0; j < 4; j++) {
				for (int k = 0; k < 3; k++) {
					assertEquals(shape.index(i, j, k), permuted.index(j, i, k));

					int originalIndex = shape.index(i, j, k);
					int[] originalPosition = shape.position(originalIndex);
					int[] permutedPosition = permuted.position(originalIndex);

					assertEquals(i, originalPosition[0]);
					assertEquals(j, originalPosition[1]);
					assertEquals(k, originalPosition[2]);

					assertEquals(j, permutedPosition[0]);
					assertEquals(i, permutedPosition[1]);
					assertEquals(k, permutedPosition[2]);
				}
			}
		}
	}

	/**
	 * A cyclic permutation keeps the input space of the original shape, and maps each output
	 * position to the index of the element it was taken from. {@code permute(2, 0, 1)} is not its
	 * own inverse, unlike the swap in {@link #permute3()}, so reading input axis lengths through
	 * the forward mapping instead of its inverse would give input lengths {@code (3, 4, 2)} and the
	 * wrong strides.
	 */
	@Test(timeout = 10000)
	public void cyclicPermuteKeepsOriginalInputSpace() {
		TraversalPolicy shape = new TraversalPolicy(2, 3, 4);
		TraversalPolicy permuted = shape.permute(2, 0, 1);

		assertEquals(4, permuted.length(0));
		assertEquals(2, permuted.length(1));
		assertEquals(3, permuted.length(2));

		assertEquals(2, permuted.inputLength(0));
		assertEquals(3, permuted.inputLength(1));
		assertEquals(4, permuted.inputLength(2));

		for (int i = 0; i < 2; i++) {
			for (int j = 0; j < 3; j++) {
				for (int k = 0; k < 4; k++) {
					int originalIndex = shape.index(i, j, k);
					assertEquals(originalIndex, permuted.index(k, i, j));

					int[] permutedPosition = permuted.position(originalIndex);
					assertEquals(k, permutedPosition[0]);
					assertEquals(i, permutedPosition[1]);
					assertEquals(j, permutedPosition[2]);
				}
			}
		}
	}

	/**
	 * Dropping leading output axes from a permuted policy must leave a valid permutation over the
	 * surviving input axes, kept in their original relative order. {@code (2, 3, 4).permute(1, 2, 0)}
	 * has output axes {@code (3, 4, 2)} reading input axes {@code (1, 2, 0)}; dropping the first
	 * output axis leaves output {@code (4, 2)} over input axes 2 and 0, i.e. a {@code (2, 4)} input
	 * space read transposed. Subtracting the depth from each surviving order entry instead gives the
	 * order {@code (1, -1)}, which is not a permutation, and indexing then fails.
	 */
	@Test(timeout = 10000)
	public void subsetOfPermutedPolicyKeepsValidOrder() {
		TraversalPolicy subset = new TraversalPolicy(2, 3, 4).permute(1, 2, 0).subset(1);
		assertEquals(2, subset.getDimensions());
		assertEquals(4, subset.length(0));
		assertEquals(2, subset.length(1));
		assertEquals(2, subset.inputLength(0));
		assertEquals(4, subset.inputLength(1));

		TraversalPolicy input = new TraversalPolicy(2, 4);
		for (int i = 0; i < 2; i++) {
			for (int k = 0; k < 4; k++) {
				int index = input.index(i, k);
				assertEquals(index, subset.index(k, i));

				int[] position = subset.position(index);
				assertEquals(k, position[0]);
				assertEquals(i, position[1]);
			}
		}
	}

	/**
	 * The traversal rates of a policy belong to its input axes, so when a subset of a permuted
	 * policy renumbers the surviving input axes their rates must follow them. A {@code (2, 3, 4)}
	 * policy repeated 5x along axis 0 and then permuted by {@code (1, 2, 0)} reads input axis 0
	 * (length 2) through output axis 2 (length 10); after dropping the first output axis that input
	 * axis becomes input axis 0 of the subset and must still report length 2, not 10.
	 */
	@Test(timeout = 10000)
	public void subsetOfPermutedRatedPolicyKeepsRates() {
		TraversalPolicy rated = new TraversalPolicy(2, 3, 4).repeat(0, 5);
		TraversalPolicy subset = rated.permute(1, 2, 0).subset(1);
		assertEquals(4, subset.length(0));
		assertEquals(10, subset.length(1));
		assertEquals(2, subset.inputLengthLong(0));
		assertEquals(4, subset.inputLengthLong(1));

		for (int j = 0; j < 10; j++) {
			for (int k = 0; k < 4; k++) {
				assertEquals((j / 5) * 4 + k, subset.index(k, j));
			}
		}
	}

	/**
	 * Repeating an output axis of a permuted policy must put the traversal rate on the input axis
	 * that output axis reads, because rates belong to input axes. {@code (2, 3).permute(1, 0)} has
	 * output {@code (3, 2)} reading the {@code (2, 3)} input transposed, so output axis 1 reads input
	 * axis 0 and output axis 0 reads input axis 1. Repeating either output axis must leave the input
	 * space {@code (2, 3)} unchanged and map each output position to the element it repeats. Placing
	 * the rate in the slot numbered by the output axis instead rates the other input axis, giving
	 * input lengths such as {@code (4, 1)} and indices into the wrong elements.
	 */
	@Test(timeout = 10000)
	public void repeatOfPermutedPolicyRatesTheAxisItReads() {
		TraversalPolicy permuted = new TraversalPolicy(2, 3).permute(1, 0);

		TraversalPolicy rows = permuted.repeat(1, 4);
		assertEquals(3, rows.length(0));
		assertEquals(8, rows.length(1));
		assertEquals(2, rows.inputLengthLong(0));
		assertEquals(3, rows.inputLengthLong(1));
		assertEquals(6, rows.getTotalInputSizeLong());
		for (int c = 0; c < 3; c++) {
			for (int j = 0; j < 8; j++) {
				assertEquals((j / 4) * 3 + c, rows.index(c, j));
			}
		}

		TraversalPolicy columns = permuted.repeat(0, 2);
		assertEquals(6, columns.length(0));
		assertEquals(2, columns.length(1));
		assertEquals(2, columns.inputLengthLong(0));
		assertEquals(3, columns.inputLengthLong(1));
		for (int i = 0; i < 6; i++) {
			for (int r = 0; r < 2; r++) {
				assertEquals(r * 3 + i / 2, columns.index(i, r));
			}
		}

		TraversalPolicy broadcast = new TraversalPolicy(1, 3).permute(1, 0).broadcast(1, 4);
		assertEquals(3, broadcast.length(0));
		assertEquals(4, broadcast.length(1));
		assertEquals(1, broadcast.inputLengthLong(0));
		assertEquals(3, broadcast.inputLengthLong(1));
		for (int c = 0; c < 3; c++) {
			for (int j = 0; j < 4; j++) {
				assertEquals(c, broadcast.index(c, j));
			}
		}
	}

	/**
	 * {@link TraversalPolicy#withRate(int, int, long)} and {@link TraversalPolicy#withInput(int...)}
	 * on a permuted policy must rate the input axis each output axis reads, and an axis outside
	 * {@code [0, dims)} must be rejected. For {@code (2, 3).permute(1, 0)}, output axis 0 reads
	 * input axis 1 and output axis 1 reads input axis 0.
	 */
	@Test(timeout = 10000)
	public void withRateOfPermutedPolicyRatesTheAxisItReads() {
		TraversalPolicy permuted = new TraversalPolicy(2, 3).permute(1, 0);

		TraversalPolicy rated = permuted.withRate(0, 2, 1);
		assertEquals(2, rated.rateNumeratorLong(1));
		assertEquals(1, rated.rateNumeratorLong(0));
		assertEquals(2, rated.inputLengthLong(0));
		assertEquals(6, rated.inputLengthLong(1));

		TraversalPolicy input = permuted.withInput(6, 2);
		assertEquals(3, input.length(0));
		assertEquals(2, input.length(1));
		assertEquals(2, input.inputLengthLong(0));
		assertEquals(6, input.inputLengthLong(1));
		assertEquals(12, input.getTotalInputSizeLong());

		for (int axis : new int[] { -1, 2 }) {
			try {
				permuted.withRate(axis, 2, 1);
				Assert.fail("Axis " + axis + " is outside a two-dimensional policy");
			} catch (IllegalArgumentException expected) {
				// The axis must be rejected before it is used as an index
			}
		}
	}

	/**
	 * A policy that carries traversal rates — as produced by {@link TraversalPolicy#repeat(int, long)},
	 * {@link TraversalPolicy#withRate(int, int, long)}, and {@link TraversalPolicy#withInput(int...)} —
	 * must still support the dimension-mutating operations. Each of
	 * {@link TraversalPolicy#appendDimension(int)}, {@link TraversalPolicy#prependDimension(int)},
	 * {@link TraversalPolicy#insertDimension(int, long)}, {@link TraversalPolicy#subset(int)}, and
	 * {@link TraversalPolicy#append(TraversalPolicy)} changes the number of dimensions, so it must
	 * resize the rate arrays to match. Before the fix these methods forwarded the original
	 * (now wrong-length) rate arrays to the constructor, which rejects them, so every call threw
	 * {@link IllegalArgumentException} on a rated policy. A newly introduced axis takes a neutral
	 * rate (its input length equals its output length); axes that survive keep their own rate.
	 */
	@Test(timeout = 10000)
	public void ratedPolicySurvivesDimensionMutation() {
		// (2, 3) repeated 4x along axis 0 -> output (8, 3) reading input (2, 3): axis 0 has rate 1/4.
		TraversalPolicy rated = new TraversalPolicy(2, 3).traverse(0).repeat(0, 4);
		assertEquals(8, rated.length(0));
		assertEquals(3, rated.length(1));
		assertEquals(2, rated.inputLengthLong(0));
		assertEquals(3, rated.inputLengthLong(1));

		TraversalPolicy appended = rated.appendDimension(5);
		assertEquals(3, appended.getDimensions());
		assertEquals(120, appended.getTotalSizeLong());
		// The appended axis is neutral (input length == output length); rated axis 0 is preserved.
		assertEquals(2, appended.inputLengthLong(0));
		assertEquals(3, appended.inputLengthLong(1));
		assertEquals(5, appended.inputLengthLong(2));

		TraversalPolicy prepended = rated.prependDimension(5);
		assertEquals(5, prepended.length(0));
		assertEquals(8, prepended.length(1));
		assertEquals(5, prepended.inputLengthLong(0));
		assertEquals(2, prepended.inputLengthLong(1));
		assertEquals(3, prepended.inputLengthLong(2));

		TraversalPolicy inserted = rated.insertDimension(1, 7);
		assertEquals(8, inserted.length(0));
		assertEquals(7, inserted.length(1));
		assertEquals(3, inserted.length(2));
		assertEquals(2, inserted.inputLengthLong(0));
		assertEquals(7, inserted.inputLengthLong(1));
		assertEquals(3, inserted.inputLengthLong(2));

		// Dropping the leading (rated) axis leaves the surviving axis with its own rate.
		TraversalPolicy subset = rated.subset(1);
		assertEquals(1, subset.getDimensions());
		assertEquals(3, subset.length(0));
		assertEquals(3, subset.inputLengthLong(0));

		// Dropping axis 0 keeps a rated inner axis, which must still report input length 3, not 12.
		TraversalPolicy ratedInner = new TraversalPolicy(2, 3, 5).traverse(1).repeat(1, 4);
		assertEquals(12, ratedInner.length(1));
		assertEquals(3, ratedInner.inputLengthLong(1));
		TraversalPolicy innerSubset = ratedInner.subset(1);
		assertEquals(2, innerSubset.getDimensions());
		assertEquals(12, innerSubset.length(0));
		assertEquals(3, innerSubset.inputLengthLong(0));
		assertEquals(5, innerSubset.inputLengthLong(1));

		TraversalPolicy joined = rated.append(new TraversalPolicy(5));
		assertEquals(3, joined.getDimensions());
		assertEquals(2, joined.inputLengthLong(0));
		assertEquals(3, joined.inputLengthLong(1));
		assertEquals(5, joined.inputLengthLong(2));
	}

	/**
	 * {@link TraversalPolicy#append(TraversalPolicy)} must carry the operand's own traversal rates
	 * onto the appended axes rather than neutralizing them, whether or not the receiver is rated.
	 * A (3) policy repeated 4x has output length 12 but reads an input of length 3; after being
	 * appended it must still report input length 3 on that axis, not 12.
	 */
	@Test(timeout = 10000)
	public void appendPreservesOperandRates() {
		TraversalPolicy ratedOperand = new TraversalPolicy(3).traverse(0).repeat(0, 4);
		assertEquals(12, ratedOperand.length(0));
		assertEquals(3, ratedOperand.inputLengthLong(0));

		TraversalPolicy plainJoined = new TraversalPolicy(2).append(ratedOperand);
		assertEquals(2, plainJoined.getDimensions());
		assertEquals(2, plainJoined.length(0));
		assertEquals(12, plainJoined.length(1));
		assertEquals(24, plainJoined.getTotalSizeLong());
		assertEquals(2, plainJoined.inputLengthLong(0));
		assertEquals(3, plainJoined.inputLengthLong(1));
		assertEquals(6, plainJoined.getTotalInputSizeLong());

		TraversalPolicy ratedReceiver = new TraversalPolicy(2, 3).traverse(0).repeat(0, 4);
		TraversalPolicy bothJoined = ratedReceiver.append(ratedOperand);
		assertEquals(3, bothJoined.getDimensions());
		assertEquals(8, bothJoined.length(0));
		assertEquals(3, bothJoined.length(1));
		assertEquals(12, bothJoined.length(2));
		assertEquals(2, bothJoined.inputLengthLong(0));
		assertEquals(3, bothJoined.inputLengthLong(1));
		assertEquals(3, bothJoined.inputLengthLong(2));
		assertEquals(18, bothJoined.getTotalInputSizeLong());

		// Neither side rated: no rate arrays are introduced, so input size equals output size.
		TraversalPolicy plain = new TraversalPolicy(2).append(new TraversalPolicy(5));
		assertEquals(10, plain.getTotalSizeLong());
		assertEquals(10, plain.getTotalInputSizeLong());
		assertTrue(new TraversalPolicy(2, 5).equalsIgnoreAxis(plain));
	}

	/**
	 * The rate resizing must not disturb the common, rate-free case: adding or dropping a
	 * dimension on a policy with no traversal rates must leave the rate arrays absent (all-ones)
	 * so that the index/position round trip is unchanged.
	 */
	@Test(timeout = 10000)
	public void rateFreePolicyDimensionMutationRoundTrips() {
		TraversalPolicy plain = new TraversalPolicy(2, 3);

		TraversalPolicy appended = plain.appendDimension(4);
		assertEquals(24, appended.getTotalSizeLong());
		assertEquals(24, appended.getTotalInputSizeLong());

		int idx = appended.index(1, 2, 3);
		int[] pos = appended.position(idx);
		assertEquals(1, pos[0]);
		assertEquals(2, pos[1]);
		assertEquals(3, pos[2]);
	}

	/**
	 * {@link TraversalPolicy#prependDimension(int)} is {@link TraversalPolicy#insertDimension(int, long)}
	 * at axis 0: it must produce the same shape, ordering, rates, and traversal axis as inserting a new
	 * leading dimension, so the two are interchangeable and share a single implementation. The shared
	 * build also fixes the traversal-axis adjustment (see
	 * {@link #insertDimensionShiftsTraversalAxisAtOrBeforeIt()}).
	 */
	@Test(timeout = 10000)
	public void prependDimensionEqualsInsertAtZero() {
		TraversalPolicy shape = new TraversalPolicy(2, 3, 4).traverse(2);

		TraversalPolicy prepended = shape.prependDimension(5);
		TraversalPolicy insertedAtZero = shape.insertDimension(0, 5);

		assertEquals(insertedAtZero, prepended);
		assertEquals(insertedAtZero.getTraversalAxis(), prepended.getTraversalAxis());

		assertEquals(4, prepended.getDimensions());
		assertEquals(5, prepended.length(0));
		assertEquals(2, prepended.length(1));
		assertEquals(3, prepended.length(2));
		assertEquals(4, prepended.length(3));
		assertEquals(3, prepended.getTraversalAxis());
	}

	/**
	 * Inserting a dimension at or before the traversal axis must shift the traversal axis one position
	 * to the right so it keeps tracking the same logical dimension, mirroring the adjustment
	 * {@link TraversalPolicy#subset(int)} makes when leading dimensions are dropped. Before the shared
	 * build this was handled only by {@link TraversalPolicy#prependDimension(int)} (insert at axis 0);
	 * {@link TraversalPolicy#insertDimension(int, long)} left the traversal axis unchanged for every
	 * axis, which was wrong for an insertion at or before it. The single-argument
	 * {@link TraversalPolicy#insertDimension(long)} inserts at the traversal axis and so shifts it too.
	 */
	@Test(timeout = 10000)
	public void insertDimensionShiftsTraversalAxisAtOrBeforeIt() {
		TraversalPolicy shape = new TraversalPolicy(2, 3, 4).traverse(2);
		assertEquals(2, shape.getTraversalAxis());

		assertEquals(3, shape.insertDimension(1, 7).getTraversalAxis());
		assertEquals(3, shape.insertDimension(2, 7).getTraversalAxis());
		assertEquals(2, shape.insertDimension(3, 7).getTraversalAxis());
		assertEquals(3, shape.insertDimension(7L).getTraversalAxis());
	}

	/**
	 * {@link TraversalPolicy#appendDimension(int)} inserts past every existing axis, so the traversal
	 * axis is never shifted by it. This pins the append side of the shared insertion build, including
	 * the fully traversed case ({@code traversalAxis == getDimensions()}), where
	 * {@link TraversalPolicy#insertDimension(int, long)}'s at-or-before-axis shift would otherwise move
	 * the axis and turn the appended dimension from an item dimension into part of the traversal count.
	 */
	@Test(timeout = 10000)
	public void appendDimensionLeavesTraversalAxisUnchanged() {
		TraversalPolicy shape = new TraversalPolicy(2, 3, 4).traverse(1);
		assertEquals(1, shape.getTraversalAxis());

		TraversalPolicy appended = shape.appendDimension(5);
		assertEquals(4, appended.getDimensions());
		assertEquals(5, appended.length(3));
		assertEquals(1, appended.getTraversalAxis());

		// A fully traversed policy must stay anchored to the same axis, so the appended
		// dimension becomes the item shape rather than being folded into the count.
		TraversalPolicy fullyTraversed = new TraversalPolicy(2, 3, 4).traverseEach();
		assertEquals(3, fullyTraversed.getTraversalAxis());

		TraversalPolicy appendedFull = fullyTraversed.appendDimension(5);
		assertEquals(4, appendedFull.getDimensions());
		assertEquals(5, appendedFull.length(3));
		assertEquals(3, appendedFull.getTraversalAxis());
		assertEquals(5, appendedFull.item().getTotalSizeLong());
	}

	/**
	 * For a fully traversed policy the insertion point {@code getDimensions()} equals the traversal
	 * axis, so {@link TraversalPolicy#insertDimension(int, long)} (and the single-argument
	 * {@link TraversalPolicy#insertDimension(long)}, which inserts at the traversal axis) shift the
	 * axis and keep the policy fully traversed, while {@link TraversalPolicy#appendDimension(int)}
	 * keeps the axis so the new dimension becomes the item. Both must produce the same dimensions.
	 */
	@Test(timeout = 10000)
	public void trailingInsertDiffersFromAppendWhenFullyTraversed() {
		TraversalPolicy fullyTraversed = new TraversalPolicy(2, 3).traverseEach();
		assertEquals(2, fullyTraversed.getTraversalAxis());

		TraversalPolicy inserted = fullyTraversed.insertDimension(2, 4);
		TraversalPolicy insertedAtAxis = fullyTraversed.insertDimension(4L);
		TraversalPolicy appended = fullyTraversed.appendDimension(4);

		assertEquals(3, inserted.getTraversalAxis());
		assertEquals(3, insertedAtAxis.getTraversalAxis());
		assertEquals(2, appended.getTraversalAxis());

		long totalSize = fullyTraversed.getTotalSizeLong() * 4;
		assertEquals(totalSize, inserted.getCountLong());
		assertEquals(0, inserted.item().getDimensions());
		assertEquals(fullyTraversed.getTotalSizeLong(), appended.getCountLong());
		assertEquals(4, appended.item().getTotalSizeLong());

		for (int i = 0; i < 3; i++) {
			assertEquals(inserted.length(i), appended.length(i));
			assertEquals(inserted.length(i), insertedAtAxis.length(i));
		}
	}

	/**
	 * Tests permute with 4 dimensions.
	 */
	@Test(timeout = 10000)
	public void permute4() {
		TraversalPolicy shape = new TraversalPolicy(2, 4, 3, 8);
		TraversalPolicy permuted = shape.permute(0, 2, 1, 3);

		assertEquals(2, permuted.length(0));
		assertEquals(3, permuted.length(1));
		assertEquals(4, permuted.length(2));
		assertEquals(8, permuted.length(3));

		assertEquals(8, permuted.inputSizeLong(3));
		assertEquals(24, permuted.inputSizeLong(2));
		assertEquals(96, permuted.inputSizeLong(1));
		assertEquals(192, permuted.inputSizeLong(0));

		for (int i = 0; i < 2; i++) {
			for (int j = 0; j < 4; j++) {
				for (int k = 0; k < 3; k++) {
					for (int l = 0; l < 8; l++) {
						assertEquals(shape.index(i, j, k, l), permuted.index(i, k, j, l));

						int originalIndex = shape.index(i, j, k, l);
						int[] originalPosition = shape.position(originalIndex);
						int[] permutedPosition = permuted.position(originalIndex);

						assertEquals(i, originalPosition[0]);
						assertEquals(j, originalPosition[1]);
						assertEquals(k, originalPosition[2]);
						assertEquals(l, originalPosition[3]);

						assertEquals(i, permutedPosition[0]);
						assertEquals(k, permutedPosition[1]);
						assertEquals(j, permutedPosition[2]);
						assertEquals(l, permutedPosition[3]);
					}
				}
			}
		}
	}

	/**
	 * Verifies that {@link TraversalPolicy#isBroadcastCompatible} applies the trailing-axis rule
	 * (each aligned axis equal or 1, a missing leading axis counting as 1, a scalar compatible
	 * with anything) and that {@link TraversalPolicy#broadcastsInto} additionally requires the
	 * shape to fit into the given result shape.
	 */
	@Test(timeout = 10000)
	public void broadcastCompatibility() {
		// Trailing-axis broadcast: a length-1 axis and a missing leading axis broadcast.
		assertTrue(new TraversalPolicy(2, 1).isBroadcastCompatible(new TraversalPolicy(2, 3)));
		assertTrue(new TraversalPolicy(3).isBroadcastCompatible(new TraversalPolicy(2, 3)));
		assertTrue(new TraversalPolicy(2, 3).isBroadcastCompatible(new TraversalPolicy(2, 3)));
		assertTrue(new TraversalPolicy(1).isBroadcastCompatible(new TraversalPolicy(4, 6)));

		// Rejected: trailing lengths differ and neither is 1.
		assertFalse(new TraversalPolicy(4).isBroadcastCompatible(new TraversalPolicy(3)));
		assertFalse(new TraversalPolicy(4).isBroadcastCompatible(new TraversalPolicy(2)));
		assertFalse(new TraversalPolicy(2).isBroadcastCompatible(new TraversalPolicy(2, 3)));

		// broadcastsInto is directional: the shape must have no more axes than the result.
		assertTrue(new TraversalPolicy(6).broadcastsInto(new TraversalPolicy(4, 6)));
		assertTrue(new TraversalPolicy(2, 1).broadcastsInto(new TraversalPolicy(2, 3)));
		assertFalse(new TraversalPolicy(2, 3).broadcastsInto(new TraversalPolicy(3)));
		assertFalse(new TraversalPolicy(4).broadcastsInto(new TraversalPolicy(6)));
	}

	/**
	 * Verifies that {@link TraversalPolicy#broadcast} leaves an axis that already has the
	 * target length unchanged, repeats an axis of length one up to it, and rejects any
	 * other length.
	 */
	@Test(timeout = 10000)
	public void broadcast() {
		TraversalPolicy full = new TraversalPolicy(4, 6);
		Assert.assertSame(full, full.broadcast(0, 4));

		TraversalPolicy repeated = new TraversalPolicy(1, 6).broadcast(0, 4);
		assertEquals(4, repeated.length(0));
		assertEquals(6, repeated.length(1));
		assertEquals(24, repeated.getTotalSizeLong());

		try {
			new TraversalPolicy(3, 6).broadcast(0, 4);
			Assert.fail("An axis of length 3 should not broadcast to length 4");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals("Axis 0 of length 3 cannot be broadcast to length 4", expected.getMessage());
		}
	}

	/**
	 * Trimming an all-ones shape must not throw. {@link TraversalPolicy#trim()}
	 * removes trailing unit dimensions, but a single-element collection such as
	 * {@code (1)} or {@code (1, 1)} is a legal shape whose trailing unit cannot
	 * be stripped without leaving zero dimensions. The documented contract is to
	 * return "the trimmed policy, or this policy if no trailing unit dimensions
	 * exist", so trim must stop at the final dimension rather than recursing into
	 * an empty shape — which the {@code tolerateZero=false} constructor rejects
	 * with {@link IllegalArgumentException}. A normal trailing-unit trim
	 * ({@code (3, 1)} to {@code (3)}) must still work.
	 */
	@Test(timeout = 10000)
	public void trimAllOnesShapeKeepsFinalDimension() {
		Assert.assertTrue(new TraversalPolicy(1).trim().equalsIgnoreAxis(new TraversalPolicy(1)));
		Assert.assertTrue(new TraversalPolicy(1, 1).trim().equalsIgnoreAxis(new TraversalPolicy(1)));
		Assert.assertTrue(new TraversalPolicy(1, 1, 1).trim().equalsIgnoreAxis(new TraversalPolicy(1)));

		Assert.assertTrue(new TraversalPolicy(3, 1).trim().equalsIgnoreAxis(new TraversalPolicy(3)));
		Assert.assertTrue(new TraversalPolicy(2, 1, 1).trim().equalsIgnoreAxis(new TraversalPolicy(2)));
	}

	/**
	 * Trimming a zero-dimension policy must return safely rather than evaluating
	 * {@code length(getDimensions() - 1)} with an index of {@code -1}. The
	 * {@code getDimensions() > 1} guard in {@link TraversalPolicy#trim()}
	 * short-circuits before the length lookup, so a zero-dimension policy
	 * (created with the {@code tolerateZero=true} constructor) is returned
	 * unchanged instead of throwing an {@link ArrayIndexOutOfBoundsException}.
	 */
	@Test(timeout = 10000)
	public void trimZeroDimensionPolicyReturnsSafely() {
		TraversalPolicy trimmed = new TraversalPolicy(true).trim();
		Assert.assertEquals(0, trimmed.getDimensions());
	}

	/**
	 * Trimming a fully traversed policy, such as the {@code (m, 1)} result of a
	 * weighted sum, must keep it fully traversed rather than traversing the trimmed
	 * policy along an axis it no longer has. A policy traversed before the trailing
	 * unit keeps its traversal axis.
	 */
	@Test(timeout = 10000)
	public void trimFullyTraversedPolicyStaysFullyTraversed() {
		TraversalPolicy trimmed = new TraversalPolicy(4, 1).traverseEach().trim();
		Assert.assertTrue(trimmed.equalsIgnoreAxis(new TraversalPolicy(4)));
		Assert.assertEquals(1, trimmed.getTraversalAxis());

		TraversalPolicy all = new TraversalPolicy(2, 1, 1).traverseEach().trim();
		Assert.assertTrue(all.equalsIgnoreAxis(new TraversalPolicy(2)));
		Assert.assertEquals(1, all.getTraversalAxis());

		Assert.assertEquals(0, new TraversalPolicy(4, 1).traverse(0).trim().getTraversalAxis());
	}

	/**
	 * {@link TraversalPolicy#requireDimensions(String, int)} returns the same policy when the
	 * dimension count matches, and otherwise throws a message naming the operation, the required
	 * count and the shape, for fewer and for more dimensions alike.
	 */
	@Test(timeout = 10000)
	public void requireDimensionsAcceptsOnlyTheRequiredCount() {
		TraversalPolicy matrix = new TraversalPolicy(4, 3);
		Assert.assertSame(matrix, matrix.requireDimensions("op", 2));

		for (TraversalPolicy wrong : new TraversalPolicy[] {
				new TraversalPolicy(12), new TraversalPolicy(2, 3, 2) }) {
			try {
				wrong.requireDimensions("op", 2);
				Assert.fail("requireDimensions accepted " + wrong);
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().startsWith("op expects a 2-dimensional"));
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains(wrong.toString()));
			}
		}
	}

	/**
	 * {@link TraversalPolicy#requireIntegerAddressable(String)} accepts a shape of exactly
	 * {@link Integer#MAX_VALUE} elements, the largest whose every element offset is an exact
	 * 32-bit integer, and rejects one element more, naming the operation, the size and the limit.
	 */
	@Test(timeout = 10000)
	public void requireIntegerAddressableBoundary() {
		TraversalPolicy largest = new TraversalPolicy(Integer.MAX_VALUE);
		Assert.assertSame(largest, largest.requireIntegerAddressable("op"));

		TraversalPolicy split = new TraversalPolicy(1, Integer.MAX_VALUE);
		Assert.assertSame(split, split.requireIntegerAddressable("op"));

		long tooMany = (long) Integer.MAX_VALUE + 1;
		TraversalPolicy beyond = new TraversalPolicy(2, tooMany / 2);
		Assert.assertEquals(tooMany, beyond.getTotalSizeLong());

		try {
			beyond.requireIntegerAddressable("op");
			Assert.fail("requireIntegerAddressable accepted " + tooMany + " elements");
		} catch (IllegalArgumentException expected) {
			String message = expected.getMessage();
			Assert.assertTrue(message, message.startsWith("op cannot address " + tooMany));
			Assert.assertTrue(message, message.endsWith(String.valueOf(Integer.MAX_VALUE)));
		}
	}

	/**
	 * {@link TraversalPolicy#concat(int, TraversalPolicy)} adds the length of the joined
	 * shape on the joined axis to this shape's own and keeps every other axis, along the first axis
	 * and along an inner one alike, and keeps the traversal axis of this shape.
	 */
	@Test(timeout = 10000)
	public void concatLengthensTheJoinedAxis() {
		TraversalPolicy inner = new TraversalPolicy(2, 3, 4).traverse(1)
				.concat(1, new TraversalPolicy(2, 5, 4));
		Assert.assertTrue(inner.equalsIgnoreAxis(new TraversalPolicy(2, 8, 4)));
		Assert.assertEquals(1, inner.getTraversalAxis());

		TraversalPolicy first = new TraversalPolicy(2, 3).concat(0, new TraversalPolicy(1, 3));
		Assert.assertTrue(first.equalsIgnoreAxis(new TraversalPolicy(3, 3)));
	}

	/**
	 * {@link TraversalPolicy#concat(int, TraversalPolicy)} rejects an axis the shape does
	 * not have, a shape with another number of dimensions, and a shape that differs on an axis other
	 * than the joined one, with a message that {@link Try#forOperation} attributes to the operation.
	 */
	@Test(timeout = 10000)
	public void concatRejectsShapesItCannotJoin() {
		TraversalPolicy shape = new TraversalPolicy(2, 3, 4);
		TraversalPolicy same = new TraversalPolicy(2, 3, 4);
		assertRejected("op axis 3 is out of range", () -> Try.forOperation("op", () -> shape.concat(3, same)));
		assertRejected("op axis -1 is out of range", () -> Try.forOperation("op", () -> shape.concat(-1, same)));
		assertRejected("op cannot join (3, 4) to (2, 3, 4), which has another number of dimensions",
				() -> Try.forOperation("op", () -> shape.concat(1, new TraversalPolicy(3, 4))));
		assertRejected("op cannot join (2, 1, 5) to (2, 3, 4) along axis 1; they differ on axis 2",
				() -> Try.forOperation("op", () -> shape.concat(1, new TraversalPolicy(2, 1, 5))));
	}

	/**
	 * A one-dimensional negative shape is rejected by the constructor. Before the first dimension
	 * was validated, {@code new TraversalPolicy(-1)} was silently accepted.
	 */
	@Test(timeout = 10000)
	public void constructorRejectsNegativeFirstDimension() {
		assertRejected("has a negative size: -1", () -> new TraversalPolicy(-1));
		assertRejected("has a negative size: -7", () -> new TraversalPolicy(-7L));
		assertRejected("has a negative size: -6", () -> new TraversalPolicy(2, -3));
		assertRejected("has a negative size: -4", () -> new TraversalPolicy(-4, 1));
	}

	/**
	 * A one-dimensional zero shape is rejected unless zero is tolerated.
	 */
	@Test(timeout = 10000)
	public void constructorRejectsZeroFirstDimension() {
		assertRejected("Shape [0] has size zero and zero is not permitted", () -> new TraversalPolicy(0));
		assertRejected("Shape [0] has size zero and zero is not permitted", () -> new TraversalPolicy(0L));
		assertRejected("Shape [0, 5] has size zero and zero is not permitted", () -> new TraversalPolicy(0, 5));
		assertRejected("A shape must have at least one dimension", () -> new TraversalPolicy(new long[0]));
	}

	/**
	 * A one-dimensional zero shape remains valid when zero is tolerated, but a shape derived from
	 * it through a strict constructor ({@link TraversalPolicy#flatten(boolean)},
	 * {@link TraversalPolicy#item()}) is rejected.
	 */
	@Test(timeout = 10000)
	public void constructorToleratesZeroWhenRequested() {
		Assert.assertEquals(0, new TraversalPolicy(true, 0).getTotalSizeLong());
		Assert.assertEquals(0, new TraversalPolicy(true, 0L).getTotalSizeLong());
		Assert.assertEquals(0, new TraversalPolicy(true, 0, 1).getTotalSizeLong());
		Assert.assertEquals(0, new TraversalPolicy(true).getDimensions());

		TraversalPolicy empty = new TraversalPolicy(true, 0);
		assertRejected("has size zero and zero is not permitted", () -> empty.flatten(false));
		assertRejected("has size zero and zero is not permitted", empty::item);
	}

	/**
	 * A negative dimension is rejected even when it follows a tolerated zero, whose running product
	 * of zero would otherwise hide it, for every combination of {@code tolerateZero} and
	 * {@code tolerateLarge}. A dimension above {@link CollectionExtent#MAX_SIZE} after a tolerated
	 * zero is rejected unless large sizes are tolerated.
	 */
	@Test(timeout = 10000)
	public void constructorRejectsNegativeDimensionAfterToleratedZero() {
		assertRejected("has a negative dimension -3 at axis 1", () -> new TraversalPolicy(true, 0, -3));
		assertRejected("has a negative dimension -2 at axis 2", () -> new TraversalPolicy(true, 0, 4, -2));
		assertRejected("has a negative dimension -1 at axis 1", () -> new TraversalPolicy(true, 0L, -1L));

		for (boolean tolerateZero : new boolean[] { false, true }) {
			for (boolean tolerateLarge : new boolean[] { false, true }) {
				assertRejected(tolerateZero ? "has a negative dimension -5 at axis 1" : "has size zero",
						() -> new TraversalPolicy(null, tolerateZero, tolerateLarge, false, 0, -5));
				assertRejected("has a negative", () -> new TraversalPolicy(null, tolerateZero, tolerateLarge, false, 3, -5));
				assertRejected("has a negative", () -> new TraversalPolicy(null, tolerateZero, tolerateLarge, false, -5, 0));
			}
		}

		long oversized = CollectionExtent.MAX_SIZE + 1;
		assertRejected("has a dimension " + oversized + " at axis 1, above the maximum of " + CollectionExtent.MAX_SIZE,
				() -> new TraversalPolicy(true, 0, oversized));
		Assert.assertEquals(0, new TraversalPolicy(null, true, true, false, 0, oversized).getTotalSizeLong());
		Assert.assertEquals(0, new TraversalPolicy(true, 0, 7, 0).getTotalSizeLong());
	}

	/**
	 * A one-dimensional shape above {@link CollectionExtent#MAX_SIZE} is rejected unless large
	 * sizes are tolerated.
	 */
	@Test(timeout = 10000)
	public void constructorRejectsOversizedFirstDimension() {
		long oversized = CollectionExtent.MAX_SIZE + 1;
		assertRejected("has a size of at least " + oversized + ", above the maximum of " + CollectionExtent.MAX_SIZE,
				() -> new TraversalPolicy(oversized));

		Assert.assertEquals(CollectionExtent.MAX_SIZE, new TraversalPolicy(CollectionExtent.MAX_SIZE).getTotalSizeLong());
		Assert.assertEquals(oversized,
				new TraversalPolicy(null, false, true, false, oversized).getTotalSizeLong());
	}

	/**
	 * A product of dimensions that wraps {@code long} to a positive value within the accepted
	 * range is rejected as an overflow. {@code 33 * 2^59} wraps to exactly {@code 2^59}, which the
	 * previous {@code total < 0} check could not detect. Overflow is rejected even when large
	 * sizes are tolerated.
	 */
	@Test(timeout = 10000)
	public void constructorRejectsOverflow() {
		long first = 1L << 59;
		Assert.assertEquals(first, new TraversalPolicy(first).getTotalSizeLong());

		String message = "Total size of [" + first + ", 33] overflows a 64-bit element count";
		assertRejected(message, () -> new TraversalPolicy(first, 33));
		assertRejected(message, () -> new TraversalPolicy(null, false, true, false, first, 33));
		assertRejected("overflows a 64-bit element count", () -> new TraversalPolicy(first, -32));
	}

	/**
	 * The batch of an item keeps the leading dimensions of the batch shape that the item does
	 * not have, followed by the item's dimensions, traversed so that its count is the number of
	 * items.
	 */
	@Test(timeout = 10000)
	public void batchOfPrependsLeadingDimensions() {
		TraversalPolicy batch = shape(4, 5, 6).batchOf(shape(2, 3));
		Assert.assertEquals(shape(4, 2, 3).traverse(1), batch);
		Assert.assertEquals(4, batch.getCountLong());
		Assert.assertEquals(24, batch.getTotalSizeLong());

		TraversalPolicy deeper = shape(7, 4, 5).batchOf(shape(3));
		Assert.assertEquals(shape(7, 4, 3).traverse(2), deeper);
		Assert.assertEquals(28, deeper.getCountLong());
	}

	/**
	 * A shape with no more dimensions than the item has no batch dimensions to add, so the item
	 * itself is returned.
	 */
	@Test(timeout = 10000)
	public void batchOfWithoutLeadingDimensionsIsTheItem() {
		TraversalPolicy item = shape(2, 3);
		Assert.assertSame(item, shape(5, 6).batchOf(item));
		Assert.assertSame(item, shape(9).batchOf(item));
	}

	/**
	 * The batch describes a new collection, so it carries no ordering even when the batch shape
	 * it is derived from does.
	 */
	@Test(timeout = 10000)
	public void batchOfDropsTheOrdering() {
		TraversalPolicy ordered = new TraversalPolicy(new RepeatTraversalOrdering(6), 4, 6);
		Assert.assertNotNull(ordered.getOrder());

		TraversalPolicy batch = ordered.batchOf(shape(3));
		Assert.assertNull(batch.getOrder());
		Assert.assertEquals(shape(4, 3).traverse(1), batch);
	}

	/**
	 * Asserts that constructing a shape throws an {@link IllegalArgumentException} whose message
	 * contains the given text.
	 *
	 * @param expectedMessage text the exception message must contain
	 * @param construction    the construction expected to fail
	 */
	private static void assertRejected(String expectedMessage, Supplier<TraversalPolicy> construction) {
		try {
			TraversalPolicy accepted = construction.get();
			Assert.fail("Shape " + accepted + " was accepted");
		} catch (IllegalArgumentException expected) {
			String message = expected.getMessage();
			Assert.assertNotNull(message);
			Assert.assertTrue(message, message.contains(expectedMessage));
		}
	}
}
