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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.Process;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.profile.OperationSource;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.Scope;
import org.almostrealism.algebra.computations.WeightedSumComputation;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.MemoryDataAdapter;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Tests weighted sums whose group is large enough to be summed by a native loop rather than by
 * a single expression (see {@link WeightedSumComputation#loopThreshold}). For each shape that
 * {@code weightedSum} is used for - a one-dimensional convolution (several members per
 * step), a matrix product (one member per step) and a two-dimensional convolution
 * (a two-dimensional block of members per step) - the looped kernel must produce the
 * values of a host evaluation of the same sum and of the single-expression kernel. Where the
 * group extends along a single dimension, each iteration of the loop sums a run of several
 * single-member steps (see {@link WeightedSumComputation#getIterationSteps()}).
 */
public class WeightedSumLoopTests extends TestSuiteBase {

	/** Largest deviation, relative to the magnitude of the expected value, that is accepted. */
	private static final double TOLERANCE = 1e-4;

	/**
	 * Collections allocated by a test, destroyed after it. {@link MemoryDataAdapter} disables
	 * finalizer cleanup by default and {@link TestSuiteBase} only clears profiling, so the
	 * native/device buffers these tests own (for example the 3.6-million-element input of
	 * {@link #largeOutputLoopMatchesReference()}) are released here rather than left allocated.
	 */
	private final List<PackedCollection> allocated = new ArrayList<>();

	/**
	 * Destroys the collections the test allocated. {@code destroy()} is idempotent, so a
	 * collection whose memory a computation already released is unaffected.
	 */
	@After
	public void destroyAllocated() {
		for (PackedCollection c : allocated) {
			c.destroy();
		}
		allocated.clear();
	}

	/**
	 * Registers a collection for destruction after the test and returns it, so an allocation
	 * can be tracked inline where it is created.
	 *
	 * @param collection  the collection to destroy after the test
	 * @return the same collection
	 */
	private PackedCollection track(PackedCollection collection) {
		allocated.add(collection);
		return collection;
	}

	/**
	 * A one-dimensional convolution over 64 channels with a kernel of 7 sums a group of 448
	 * members as a loop over the channels, with the 7 kernel taps of a channel in each
	 * iteration, and matches the host evaluation and the single-expression kernel.
	 */
	@Test(timeout = 120000)
	public void convolutionLoopMatchesReference() {
		assertConvolutionLoop("convolution", 64, 8, 7, 20, 7);
	}

	/**
	 * A one-dimensional convolution whose kernel of 16 taps is exactly
	 * {@link WeightedSumComputation#maxUnrolledMembers} sums all 16 taps of a channel in each
	 * iteration of the loop over 32 channels, and matches the host evaluation and the
	 * single-expression kernel.
	 */
	@Test(timeout = 120000)
	public void convolutionKernelAtUnrollLimit() {
		assertConvolutionLoop("convolution (kernel at unroll limit)", 32, 2, 16, 6, 16);
	}

	/**
	 * A one-dimensional convolution whose kernel of 17 taps exceeds
	 * {@link WeightedSumComputation#maxUnrolledMembers} cannot place a whole channel in one
	 * iteration, so its group of 272 members is summed one member per iteration, and matches
	 * the host evaluation and the single-expression kernel.
	 */
	@Test(timeout = 120000)
	public void convolutionKernelBeyondUnrollLimit() {
		assertConvolutionLoop("convolution (kernel beyond unroll limit)", 16, 2, 17, 6, 1);
	}

	/**
	 * A group of exactly {@link WeightedSumComputation#loopThreshold} members is summed by a
	 * loop and matches the host evaluation, while a group one member smaller is summed by a
	 * single expression.
	 */
	@Test(timeout = 120000)
	public void loopThresholdIsInclusive() {
		int n = WeightedSumComputation.loopThreshold;

		PackedCollection a = track(new PackedCollection(shape(2, n)).randFill());
		PackedCollection b = track(new PackedCollection(shape(n, 3)).randFill());
		assertLoopMatches("matmul at threshold",
				matmulReference(a.toArray(), b.toArray(), 2, n, 3),
				() -> matmul(a, b, 2, n, 3));

		PackedCollection c = track(new PackedCollection(shape(2, n - 1)).randFill());
		PackedCollection d = track(new PackedCollection(shape(n - 1, 3)).randFill());
		Assert.assertFalse("a group below the threshold must not be looped",
				((WeightedSumComputation) matmul(c, d, 2, n - 1, 3)).isLooped());
	}

	/**
	 * The looped and single-expression forms of the same sum generate different kernels, so
	 * their signatures must differ; otherwise a kernel cache keyed by signature would reuse
	 * one form's kernel for the other.
	 */
	@Test(timeout = 30000)
	public void loopedSignatureDiffersFromSingleExpression() {
		int n = 300;

		PackedCollection a = track(new PackedCollection(shape(4, n)).randFill());
		PackedCollection b = track(new PackedCollection(shape(n, 3)).randFill());

		WeightedSumComputation looped = (WeightedSumComputation) matmul(a, b, 4, n, 3);
		Assert.assertTrue(looped.isLooped());
		Assert.assertNotNull(looped.signature());
		Assert.assertTrue(looped.signature().contains("{loop:1}"));

		int threshold = WeightedSumComputation.loopThreshold;
		WeightedSumComputation.loopThreshold = Integer.MAX_VALUE;

		try {
			WeightedSumComputation single = (WeightedSumComputation) matmul(a, b, 4, n, 3);
			Assert.assertFalse(single.isLooped());
			Assert.assertNotNull(single.signature());
			Assert.assertFalse(single.signature().contains("{loop:"));
			Assert.assertNotEquals(looped.signature(), single.signature());
		} finally {
			WeightedSumComputation.loopThreshold = threshold;
		}
	}

	/**
	 * Asserts that a one-dimensional convolution of {@code channels} input channels by
	 * {@code filters} filters of {@code kernel} taps, producing {@code length} outputs per
	 * filter, is looped with {@code loopMembers} members per iteration (as recorded in its
	 * signature) and that both kernel forms match a host evaluation.
	 */
	private void assertConvolutionLoop(String label, int channels, int filters, int kernel,
									   int length, int loopMembers) {
		PackedCollection input = track(new PackedCollection(shape(1, 1, channels, length + kernel - 1)).randFill());
		PackedCollection filter = track(new PackedCollection(shape(1, filters, channels, kernel)).randFill());

		double[] in = input.toArray();
		double[] w = filter.toArray();
		double[] expected = new double[filters * length];
		for (int f = 0; f < filters; f++) {
			for (int t = 0; t < length; t++) {
				double sum = 0;
				for (int c = 0; c < channels; c++) {
					for (int k = 0; k < kernel; k++) {
						sum += in[c * (length + kernel - 1) + t + k] * w[(f * channels + c) * kernel + k];
					}
				}
				expected[f * length + t] = sum;
			}
		}

		Supplier<CollectionProducer> conv = () -> convolution(input, filter, channels, filters, kernel, length);

		String signature = ((WeightedSumComputation) conv.get()).signature();
		Assert.assertNotNull(label + " signature", signature);
		Assert.assertTrue(label + " should sum " + loopMembers + " members per iteration",
				signature.endsWith("{loop:" + loopMembers + "}"));

		assertLoopMatches(label, expected, conv);
	}

	/**
	 * Builds the weighted sum for a one-dimensional convolution of {@code input}, holding
	 * {@code channels} channels of {@code length + kernel - 1} samples, by {@code filter},
	 * holding {@code filters} filters of {@code kernel} taps per channel, producing
	 * {@code length} outputs per filter.
	 */
	private CollectionProducer convolution(PackedCollection input, PackedCollection filter,
										   int channels, int filters, int kernel, int length) {
		TraversalPolicy resultShape = shape(1, filters, 1, length);
		return weightedSum("convolution",
				resultShape.withRate(1, 1, filters).withRate(2, channels, 1),
				resultShape.withRate(2, channels, 1).withRate(3, kernel, length),
				shape(1, 1, channels, kernel), cp(input), cp(filter));
	}

	/**
	 * Builds the weighted sum for a one-dimensional convolution, as {@link #convolution}, over
	 * newly allocated (and tracked) collections, for tests of how its loop is structured.
	 */
	private WeightedSumComputation convolutionOfShape(int channels, int filters, int kernel, int length) {
		PackedCollection input = track(new PackedCollection(shape(1, 1, channels, length + kernel - 1)));
		PackedCollection filter = track(new PackedCollection(shape(1, filters, channels, kernel)));
		return (WeightedSumComputation) convolution(input, filter, channels, filters, kernel, length);
	}

	/**
	 * Builds the weighted sum for the product of an {@code m} by {@code n} matrix and an
	 * {@code n} by {@code p} matrix, whose group is the inner dimension of {@code n} members.
	 */
	private CollectionProducer matmul(PackedCollection a, PackedCollection b, int m, int n, int p) {
		TraversalPolicy resultShape = shape(1, m, 1, p);
		return weightedSum("matmul", resultShape,
				resultShape.withRate(3, n, p), resultShape.withRate(1, 1, m),
				shape(1, 1, n, 1), shape(1, 1, n, 1),
				cp(a.reshape(1, m, n, 1)), cp(b.reshape(1, 1, n, p)));
	}

	/**
	 * Computes on the host the product of the row-major {@code m} by {@code n} matrix
	 * {@code left} and the row-major {@code n} by {@code p} matrix {@code right}.
	 */
	private static double[] matmulReference(double[] left, double[] right, int m, int n, int p) {
		double[] expected = new double[m * p];
		for (int i = 0; i < m; i++) {
			for (int j = 0; j < p; j++) {
				double sum = 0;
				for (int k = 0; k < n; k++) {
					sum += left[i * n + k] * right[k * p + j];
				}
				expected[i * p + j] = sum;
			}
		}
		return expected;
	}

	/**
	 * A matrix product with an inner dimension of 300 sums a group of 300 members as a loop
	 * with one member per iteration, and matches the host evaluation and the single-expression
	 * kernel.
	 */
	@Test(timeout = 120000)
	public void matrixProductLoopMatchesReference() {
		int m = 6;
		int n = 300;
		int p = 5;

		PackedCollection a = track(new PackedCollection(shape(m, n)).randFill());
		PackedCollection b = track(new PackedCollection(shape(n, p)).randFill());

		assertLoopMatches("matrix product", matmulReference(a.toArray(), b.toArray(), m, n, p),
				() -> matmul(a, b, m, n, p));
	}

	/**
	 * A two-dimensional convolution over 32 channels with a 3 by 3 kernel sums a group of 288
	 * members as a loop over the channels, with the 9 taps of a channel in each iteration, and
	 * matches the host evaluation and the single-expression kernel.
	 */
	@Test(timeout = 120000)
	public void convolution2dLoopMatchesReference() {
		int channels = 32;
		int filters = 4;
		int size = 3;
		int height = 6;
		int width = 5;
		int outHeight = height - size + 1;
		int outWidth = width - size + 1;

		PackedCollection input = track(new PackedCollection(shape(1, 1, channels, height, width)).randFill());
		PackedCollection filter = track(new PackedCollection(shape(1, filters, channels, size, size)).randFill());

		double[] in = input.toArray();
		double[] w = filter.toArray();
		double[] expected = new double[filters * outHeight * outWidth];
		for (int f = 0; f < filters; f++) {
			for (int y = 0; y < outHeight; y++) {
				for (int x = 0; x < outWidth; x++) {
					double sum = 0;
					for (int c = 0; c < channels; c++) {
						for (int i = 0; i < size; i++) {
							for (int j = 0; j < size; j++) {
								sum += in[(c * height + y + i) * width + x + j] *
										w[((f * channels + c) * size + i) * size + j];
							}
						}
					}
					expected[(f * outHeight + y) * outWidth + x] = sum;
				}
			}
		}

		assertLoopMatches("two-dimensional convolution", expected, () -> {
			TraversalPolicy resultShape = shape(1, filters, 1, outHeight, outWidth);
			return weightedSum("convolution2d",
					resultShape.withRate(1, 1, filters).withRate(2, channels, 1),
					resultShape.withRate(2, channels, 1)
							.withRate(3, size, outHeight).withRate(4, size, outWidth),
					shape(1, 1, channels, size, size), cp(input), cp(filter));
		});
	}

	/**
	 * A looped weighted sum that is an operand of a larger expression still contributes its
	 * value to that expression.
	 */
	@Test(timeout = 120000)
	public void loopInsideLargerExpression() {
		int n = 512;

		PackedCollection a = track(new PackedCollection(shape(4, n)).randFill());
		PackedCollection b = track(new PackedCollection(shape(n, 3)).randFill());

		double[] sums = matmulReference(a.toArray(), b.toArray(), 4, n, 3);
		double[] expected = new double[sums.length];
		for (int i = 0; i < sums.length; i++) {
			expected[i] = 2.0 * sums[i] + 1.0;
		}

		CollectionProducer product = matmul(a, b, 4, n, 3);
		Assert.assertTrue(((WeightedSumComputation) product).isLooped());

		assertMatches("matmul inside expression", expected,
				track(product.multiply(2.0).add(1.0).evaluate()));
	}

	/**
	 * The loop decision made when a sum is constructed is preserved through
	 * {@link WeightedSumComputation#generate(java.util.List)}, so optimization cannot change
	 * the kernel form (and signature) of a looped sum by rereading a since-changed
	 * {@link WeightedSumComputation#loopThreshold}.
	 */
	@Test(timeout = 30000)
	public void generatePreservesLoopDecision() {
		int m = 4;
		int n = 300;
		int p = 3;

		PackedCollection a = track(new PackedCollection(shape(m, n)).randFill());
		PackedCollection b = track(new PackedCollection(shape(n, p)).randFill());

		WeightedSumComputation looped = (WeightedSumComputation) matmul(a, b, m, n, p);
		Assert.assertTrue(looped.isLooped());
		String signature = looped.signature();

		int threshold = WeightedSumComputation.loopThreshold;
		WeightedSumComputation.loopThreshold = Integer.MAX_VALUE;

		try {
			WeightedSumComputation regenerated = (WeightedSumComputation)
					looped.generate(new ArrayList<>(looped.getChildren()));
			Assert.assertTrue("generate must preserve the loop decision", regenerated.isLooped());
			Assert.assertEquals("generate must preserve the signature",
					signature, regenerated.signature());
		} finally {
			WeightedSumComputation.loopThreshold = threshold;
		}
	}

	/**
	 * A weighted sum whose input and weight groups have different total sizes is rejected when
	 * it is constructed, so the loop form cannot silently sum mismatched groups that the
	 * single-expression form rejects.
	 */
	@Test(timeout = 30000)
	public void mismatchedGroupSizesRejected() {
		int m = 4;
		int n = 300;
		int p = 3;

		PackedCollection a = track(new PackedCollection(shape(m, n)).randFill());
		PackedCollection b = track(new PackedCollection(shape(n + 1, p)).randFill());

		TraversalPolicy resultShape = shape(1, m, 1, p);

		try {
			weightedSum("matmul", resultShape,
					resultShape.withRate(3, n, p), resultShape.withRate(1, 1, m),
					shape(1, 1, n, 1), shape(1, 1, n + 1, 1),
					cp(a.reshape(1, m, n, 1)), cp(b.reshape(1, 1, n + 1, p)));
			Assert.fail("mismatched group sizes must be rejected");
		} catch (IllegalArgumentException expected) {
			// Equal-total-size contract enforced by the constructor for both kernel forms
		}
	}

	/** A group smaller than the loop threshold is still summed by a single expression. */
	@Test(timeout = 30000)
	public void smallGroupIsNotLooped() {
		TraversalPolicy resultShape = shape(1, 2, 1, 5);
		CollectionProducer conv = weightedSum("convolution",
				resultShape.withRate(1, 1, 2).withRate(2, 4, 1),
				resultShape.withRate(2, 4, 1).withRate(3, 3, 5),
				shape(1, 1, 4, 3),
				cp(track(new PackedCollection(shape(1, 1, 4, 7)).randFill())),
				cp(track(new PackedCollection(shape(1, 2, 4, 3)).randFill())));
		Assert.assertFalse(((WeightedSumComputation) conv).isLooped());
	}

	/**
	 * A looped weighted sum evaluated into a destination that already holds values overwrites
	 * them with the sum, rather than adding the sum to them. The single-expression form assigns
	 * the output element, so the loop form must too; a reused render buffer would otherwise
	 * accumulate across evaluations.
	 */
	@Test(timeout = 60000)
	public void loopOverwritesReusedDestination() {
		int m = 6;
		int n = 300;
		int p = 5;

		PackedCollection a = track(new PackedCollection(shape(m, n)).randFill());
		PackedCollection b = track(new PackedCollection(shape(n, p)).randFill());
		double[] expected = matmulReference(a.toArray(), b.toArray(), m, n, p);

		CollectionProducer product = matmul(a, b, m, n, p);
		Assert.assertTrue(((WeightedSumComputation) product).isLooped());

		Evaluable<PackedCollection> ev = product.get();
		PackedCollection destination = track(new PackedCollection(shape(1, m, 1, p)));
		destination.fill(100.0);
		ev.into(destination).evaluate();

		assertMatches("matmul (reused destination)", expected, destination);
	}

	/**
	 * A looped matrix product with a large output (many output elements, each a loop over a
	 * group of at least {@link WeightedSumComputation#loopThreshold} members) matches the host
	 * evaluation. This is the shape a dense projection in a render pipeline produces.
	 */
	@Test(timeout = 120000)
	public void largeOutputLoopMatchesReference() {
		int m = 12000;
		int n = 300;
		int p = 1;

		PackedCollection a = track(new PackedCollection(shape(m, n)).randFill());
		PackedCollection b = track(new PackedCollection(shape(n, p)).randFill());

		assertLoopMatches("large output", matmulReference(a.toArray(), b.toArray(), m, n, p),
				() -> matmul(a, b, m, n, p));
	}

	/**
	 * A matrix product whose group of 300 members advances along one axis, one member per step,
	 * sums a run of {@link WeightedSumComputation#MAX_ITERATION_MEMBERS} steps in each iteration
	 * of its loop, records that number of steps in its signature ahead of the members of a step,
	 * and, with the 12 members after the last whole run summed before the loop, matches the host
	 * evaluation and the single-expression kernel.
	 */
	@Test(timeout = 120000)
	public void iterationSumsRunOfSteps() {
		int m = 4;
		int n = 300;
		int p = 3;

		PackedCollection a = track(new PackedCollection(shape(m, n)).randFill());
		PackedCollection b = track(new PackedCollection(shape(n, p)).randFill());

		WeightedSumComputation product = (WeightedSumComputation) matmul(a, b, m, n, p);
		Assert.assertEquals(WeightedSumComputation.MAX_ITERATION_MEMBERS, product.getIterationSteps());
		Assert.assertTrue(product.signature().endsWith(
				"{steps:" + WeightedSumComputation.MAX_ITERATION_MEMBERS + "}{loop:1}"));

		assertLoopMatches("matrix product (runs of steps)",
				matmulReference(a.toArray(), b.toArray(), m, n, p), () -> matmul(a, b, m, n, p));
	}

	/**
	 * A matrix-vector product whose odd row length of 1001 is not a whole number of runs, and
	 * whose rows therefore do not begin at the same position within a run, sums 31 runs of 32
	 * members in its loop and the remaining 9 members of each row before it, and matches the
	 * host evaluation and the single-expression kernel.
	 */
	@Test(timeout = 120000)
	public void oddRowLengthSumsRemainderBeforeLoop() {
		int m = 7;
		int n = 1001;

		PackedCollection a = track(new PackedCollection(shape(m, n)).randFill());
		PackedCollection b = track(new PackedCollection(shape(n, 1)).randFill());

		Assert.assertEquals(WeightedSumComputation.MAX_ITERATION_MEMBERS,
				((WeightedSumComputation) matmul(a, b, m, n, 1)).getIterationSteps());
		assertLoopMatches("odd row length", matmulReference(a.toArray(), b.toArray(), m, n, 1),
				() -> matmul(a, b, m, n, 1));
	}

	/**
	 * A one-dimensional convolution, whose steps are the 7 taps of a channel, keeps one step in
	 * each iteration of its loop: its group extends along both the channels and the taps, so its
	 * iterations already sum several members, and its signature records no runs.
	 */
	@Test(timeout = 30000)
	public void convolutionKeepsOneStepPerIteration() {
		WeightedSumComputation conv = convolutionOfShape(64, 8, 7, 20);
		Assert.assertEquals(1, conv.getIterationSteps());
		Assert.assertTrue(conv.signature().endsWith("{loop:7}"));
		Assert.assertFalse(conv.signature().contains("{steps:"));
	}

	/**
	 * A convolution whose 17 taps exceed {@link WeightedSumComputation#maxUnrolledMembers}
	 * advances one member at a time along both the taps and the channels. Its steps are single
	 * members, but its group does not extend along a single dimension: a run of members would
	 * cross from one channel into the next. Each iteration sums a single step and the signature
	 * records no runs.
	 */
	@Test(timeout = 30000)
	public void stepsAlongTwoAxesAreNotCombined() {
		WeightedSumComputation conv = convolutionOfShape(16, 2, 17, 6);
		Assert.assertEquals(1, conv.getIterationSteps());
		Assert.assertFalse(conv.signature().contains("{steps:"));
	}

	/**
	 * Matrix-vector products computed on Metal, whose rows are summed by the lanes of each work
	 * item (see {@link io.almostrealism.code.ComputeContext#getLaneCount()}), match the host
	 * evaluation whether every lane takes the same number of members (256 columns) or the members
	 * after the last whole step of the lanes fall to a few lanes (300 and 777 columns) or to one
	 * (257 columns), and whether {@code matmul} takes its single-vector form (at most 1000 rows)
	 * or its general one (more than 1000 rows).
	 */
	@Test(timeout = 180000)
	public void metalMatrixVectorProductsMatchReference() {
		if (!Hardware.getLocalHardware().isAvailable(ComputeRequirement.MTL)) {
			log("skipping, Metal is not available");
			return;
		}

		for (int[] product : new int[][] { { 37, 256 }, { 40, 300 }, { 1001, 257 }, { 1500, 777 } }) {
			int rows = product[0];
			int columns = product[1];
			PackedCollection matrix = track(new PackedCollection(shape(rows, columns)).randFill());
			PackedCollection vector = track(new PackedCollection(shape(columns)).randFill());

			assertMatches("Metal matmul " + rows + "x" + columns,
					matmulReference(matrix.toArray(), vector.toArray(), rows, columns, 1),
					evaluateOnMetal(() -> matmul(cp(matrix), cp(vector))));
		}
	}

	/**
	 * A looped weighted sum whose group runs along the contiguous dimension of both operands,
	 * the dot product of each row of a matrix with a vector, is compiled for Metal with several
	 * lanes for each work item, and matches the host evaluation with the 777 members of each row
	 * leaving nine after the last whole step of 32 lanes.
	 */
	@Test(timeout = 120000)
	public void metalRowSumsAreSummedByLanes() {
		if (!Hardware.getLocalHardware().isAvailable(ComputeRequirement.MTL)) {
			log("skipping, Metal is not available");
			return;
		}

		int rows = 300;
		int columns = 777;
		PackedCollection matrix = track(new PackedCollection(shape(rows, columns)).randFill());
		PackedCollection vector = track(new PackedCollection(shape(1, columns)).randFill());

		TraversalPolicy result = shape(rows, 1);
		TraversalPolicy group = shape(1, columns);
		List<Integer> laneCounts = new ArrayList<>();

		assertMatches("Metal row sums", matmulReference(matrix.toArray(), vector.toArray(), rows, columns, 1),
				evaluateOnMetal(() -> new LaneRecordingWeightedSum(
						new TraversalPolicy[] { result, result, result.withRate(0, 1, rows), group, group },
						cp(matrix), cp(vector), laneCounts)));
		Assert.assertFalse("the weighted sum was compiled", laneCounts.isEmpty());
		Assert.assertTrue("each row was summed by several lanes, not " + laneCounts,
				laneCounts.stream().allMatch(lanes -> lanes > 1));
	}

	/**
	 * A looped weighted sum whose group runs along a dimension that is not contiguous, each
	 * column of a matrix whose rows are contiguous, is compiled for Metal with one thread for each
	 * work item, since lanes summing adjacent members would read a whole row apart, and matches
	 * the host evaluation.
	 */
	@Test(timeout = 120000)
	public void metalColumnSumsAreNotSummedByLanes() {
		if (!Hardware.getLocalHardware().isAvailable(ComputeRequirement.MTL)) {
			log("skipping, Metal is not available");
			return;
		}

		int rows = 300;
		int columns = 40;
		PackedCollection matrix = track(new PackedCollection(shape(rows, columns)).randFill());
		PackedCollection vector = track(new PackedCollection(shape(rows, 1)).randFill());

		TraversalPolicy result = shape(1, columns);
		TraversalPolicy group = shape(rows, 1);
		List<Integer> laneCounts = new ArrayList<>();

		double[] transposed = new double[rows * columns];
		double[] values = matrix.toArray();
		for (int i = 0; i < rows; i++) {
			for (int j = 0; j < columns; j++) {
				transposed[j * rows + i] = values[i * columns + j];
			}
		}

		assertMatches("Metal column sums", matmulReference(transposed, vector.toArray(), columns, rows, 1),
				evaluateOnMetal(() -> new LaneRecordingWeightedSum(
						new TraversalPolicy[] { result, result, result.withRate(1, 1, columns), group, group },
						cp(matrix), cp(vector), laneCounts)));
		Assert.assertFalse("the weighted sum was compiled", laneCounts.isEmpty());
		Assert.assertTrue("each column was summed by one thread, not " + laneCounts,
				laneCounts.stream().allMatch(lanes -> lanes == 1));
	}

	/**
	 * A looped weighted sum along the contiguous dimension whose rows hold fewer members than the
	 * lanes of a Metal work item (24 of 32, looped by lowering {@link WeightedSumComputation#loopThreshold})
	 * declares a constant term count below the lane count, so it is compiled with one thread for
	 * each work item rather than leaving lanes with no member to add, and matches the host
	 * evaluation.
	 */
	@Test(timeout = 120000)
	public void metalShortRowSumsAreNotSummedByLanes() {
		if (!Hardware.getLocalHardware().isAvailable(ComputeRequirement.MTL)) {
			log("skipping, Metal is not available");
			return;
		}

		int rows = 300;
		int columns = 24;
		PackedCollection matrix = track(new PackedCollection(shape(rows, columns)).randFill());
		PackedCollection vector = track(new PackedCollection(shape(1, columns)).randFill());

		TraversalPolicy result = shape(rows, 1);
		TraversalPolicy group = shape(1, columns);
		TraversalPolicy[] shapes = { result, result, result.withRate(0, 1, rows), group, group };
		List<Integer> laneCounts = new ArrayList<>();

		int threshold = WeightedSumComputation.loopThreshold;
		WeightedSumComputation.loopThreshold = 16;

		try {
			LaneRecordingWeightedSum sum = new LaneRecordingWeightedSum(shapes, cp(matrix), cp(vector), laneCounts);
			Assert.assertTrue("the short rows are summed by a loop", sum.isLooped());
			Assert.assertTrue("each iteration sums several members", sum.getIterationSteps() > 1);

			assertMatches("Metal short row sums",
					matmulReference(matrix.toArray(), vector.toArray(), rows, columns, 1),
					evaluateOnMetal(() -> new LaneRecordingWeightedSum(shapes, cp(matrix), cp(vector), laneCounts)));
		} finally {
			WeightedSumComputation.loopThreshold = threshold;
		}

		Assert.assertFalse("the weighted sum was compiled", laneCounts.isEmpty());
		Assert.assertTrue("each short row was summed by one thread, not " + laneCounts,
				laneCounts.stream().allMatch(lanes -> lanes == 1));
	}

	/**
	 * A matrix-vector product consumed by a kernel of the same count on Metal, a bias added to
	 * each row's dot product and the sum passed through a sigmoid, matches the host evaluation:
	 * whether the weighted sum is embedded in its consumer or, summed by lanes, remains a kernel
	 * of its own (see {@link Scope#getLaneCount()}), every output element receives its row's sum.
	 * The 777 columns leave nine members after the last whole step of 32 lanes.
	 */
	@Test(timeout = 180000)
	public void metalMatrixVectorProductConsumersMatchReference() {
		if (!Hardware.getLocalHardware().isAvailable(ComputeRequirement.MTL)) {
			log("skipping, Metal is not available");
			return;
		}

		int rows = 300;
		int columns = 777;
		PackedCollection matrix = track(new PackedCollection(shape(rows, columns)).randFill());
		PackedCollection vector = track(new PackedCollection(shape(columns)).randFill());
		PackedCollection bias = track(new PackedCollection(shape(rows)).randFill());

		double[] sums = matmulReference(matrix.toArray(), vector.toArray(), rows, columns, 1);
		double[] offsets = bias.toArray();
		double[] biased = new double[rows];
		double[] activated = new double[rows];
		for (int i = 0; i < rows; i++) {
			biased[i] = sums[i] + offsets[i];
			activated[i] = 1.0 / (1.0 + Math.exp(-biased[i]));
		}

		assertMatches("Metal matmul plus bias", biased,
				evaluateOnMetal(() -> matmul(cp(matrix), cp(vector)).add(cp(bias))));
		assertMatches("Metal sigmoid of matmul plus bias", activated,
				evaluateOnMetal(() -> sigmoid(matmul(cp(matrix), cp(vector)).add(cp(bias)))));
	}

	/**
	 * The Metal kernel in which the lanes of each work item sum a row of a matrix-vector product
	 * evaluates the sum across the lanes on every lane, into a local variable, and stores it to
	 * the output from the first lane alone: a store executed by every lane would be concurrent
	 * writes of one address, a data race even though the lanes write the same value. Such a race
	 * cannot be made to produce a wrong value deterministically, so the generated source is
	 * inspected instead, and the product is checked against the host evaluation as well.
	 */
	@Test(timeout = 120000)
	public void metalLaneSumIsStoredByOneLane() throws Exception {
		if (!Hardware.getLocalHardware().isAvailable(ComputeRequirement.MTL)) {
			log("skipping, Metal is not available");
			return;
		}

		int rows = 300;
		int columns = 777;
		PackedCollection matrix = track(new PackedCollection(shape(rows, columns)).randFill());
		PackedCollection vector = track(new PackedCollection(shape(columns)).randFill());

		OperationProfileNode profile = new OperationProfileNode("weighted_sum_lanes");
		Hardware.getLocalHardware().assignProfile(profile);

		try {
			assertMatches("Metal matmul", matmulReference(matrix.toArray(), vector.toArray(), rows, columns, 1),
					evaluateOnMetal(() -> matmul(cp(matrix), cp(vector))));
		} finally {
			Hardware.getLocalHardware().clearProfile();
		}

		new File("results").mkdirs();
		profile.save("results/weighted_sum_lanes.xml");

		String source = profile.getOperationSources().values().stream()
				.flatMap(List::stream)
				.map(OperationSource::getSource)
				.filter(s -> s.contains("simd_sum("))
				.findFirst().orElse(null);
		Assert.assertNotNull("no generated source sums across lanes", source);

		List<String> lines = Arrays.stream(source.split("\n")).map(String::trim).collect(Collectors.toList());
		int sum = IntStream.range(0, lines.size())
				.filter(i -> lines.get(i).contains("simd_sum(")).findFirst().getAsInt();
		Matcher local = Pattern.compile("^\\w+ (\\w+) = metal::simd_sum\\(").matcher(lines.get(sum));
		Assert.assertTrue("the lane sum is declared as a local variable: " + lines.get(sum), local.find());
		Assert.assertEquals("the lanes sum once", 1,
				lines.stream().filter(line -> line.contains("simd_sum(")).count());

		String total = local.group(1);
		Pattern store = Pattern.compile("\\] = " + total + ";$");
		List<Integer> stores = IntStream.range(0, lines.size())
				.filter(i -> store.matcher(lines.get(i)).find()).boxed().collect(Collectors.toList());
		Assert.assertEquals("the total is stored once: " + source, 1, stores.size());

		int guard = stores.get(0) - 1;
		Assert.assertTrue("the store follows the sum", guard > sum);
		Assert.assertTrue("only the first lane stores the total: " + lines.get(guard),
				lines.get(guard).startsWith("if (") && lines.get(guard).contains("lane_id") &&
						lines.get(guard).contains("== 0"));
		Assert.assertEquals("the guard encloses the store alone", "}", lines.get(stores.get(0) + 1));
	}

	/**
	 * Saves a profile of a looped matrix product so the generated loop kernel source can be
	 * read with the profile analyzer.
	 */
	@Test(timeout = 120000)
	public void loopKernelSourceProfile() throws Exception {
		int m = 6;
		int n = 300;
		int p = 5;

		PackedCollection a = track(new PackedCollection(shape(m, n)).randFill());
		PackedCollection b = track(new PackedCollection(shape(n, p)).randFill());

		OperationProfileNode profile = new OperationProfileNode("weighted_sum_loop");
		Hardware.getLocalHardware().assignProfile(profile);

		try {
			CollectionProducer product = matmul(a, b, m, n, p);
			Assert.assertTrue(((WeightedSumComputation) product).isLooped());
			Evaluable<PackedCollection> ev = product.get();
			assertMatches("profiled matmul", matmulReference(a.toArray(), b.toArray(), m, n, p),
					track(ev.evaluate()));
		} finally {
			Hardware.getLocalHardware().clearProfile();
		}

		new File("results").mkdirs();
		profile.save("results/weighted_sum_loop.xml");
	}

	/**
	 * Asserts that the weighted sum built by {@code sum} is looped, and that both it and the same
	 * sum built with looping disabled evaluate to {@code expected}.
	 */
	private void assertLoopMatches(String label, double[] expected, Supplier<CollectionProducer> sum) {
		CollectionProducer looped = sum.get();
		Assert.assertTrue(label + " should be summed by a loop",
				((WeightedSumComputation) looped).isLooped());
		assertMatches(label + " (loop)", expected, track(looped.evaluate()));

		int threshold = WeightedSumComputation.loopThreshold;
		WeightedSumComputation.loopThreshold = Integer.MAX_VALUE;

		try {
			CollectionProducer single = sum.get();
			Assert.assertFalse(label + " should be summed by a single expression",
					((WeightedSumComputation) single).isLooped());
			assertMatches(label + " (single expression)", expected, track(single.evaluate()));
		} finally {
			WeightedSumComputation.loopThreshold = threshold;
		}
	}

	/**
	 * Evaluates a producer with its kernel compiled for, and run on, the Metal context, and
	 * registers the result for destruction after the test.
	 *
	 * @param producer the producer to evaluate
	 * @return the result
	 */
	private PackedCollection evaluateOnMetal(Supplier<CollectionProducer> producer) {
		Hardware.getLocalHardware().getComputer().pushRequirements(List.of(ComputeRequirement.MTL));

		try {
			return track(producer.get().evaluate());
		} finally {
			Hardware.getLocalHardware().getComputer().popRequirements();
		}
	}

	/**
	 * A weighted sum that records the lane count of every kernel scope it generates (see
	 * {@link Scope#getLaneCount()}), so that a test can tell whether the lanes of each work item
	 * summed its group.
	 */
	private static class LaneRecordingWeightedSum extends WeightedSumComputation {
		/** Result, input positions, weight positions, input group and weight group. */
		private final TraversalPolicy[] shapes;

		/** The lane counts of the kernel scopes generated so far. */
		private final List<Integer> laneCounts;

		/**
		 * @param shapes     result, input positions, weight positions, input group and weight group
		 * @param input      the input values
		 * @param weights    the weight values
		 * @param laneCounts receives the lane count of every kernel scope generated
		 */
		LaneRecordingWeightedSum(TraversalPolicy[] shapes, Producer<PackedCollection> input,
								 Producer<PackedCollection> weights, List<Integer> laneCounts) {
			super(shapes[0], shapes[1], shapes[2], shapes[3], shapes[4], input, weights);
			this.shapes = shapes;
			this.laneCounts = laneCounts;
		}

		@Override
		public Scope<PackedCollection> getScope(KernelStructureContext context) {
			Scope<PackedCollection> scope = super.getScope(context);
			laneCounts.add(scope.getLaneCount());
			return scope;
		}

		@Override
		public CollectionProducerParallelProcess generate(List<Process<?, ?>> children) {
			return new LaneRecordingWeightedSum(shapes, (Producer<PackedCollection>) children.get(1),
					(Producer<PackedCollection>) children.get(2), laneCounts);
		}
	}

	/** Asserts that every element of {@code actual} is within tolerance of its counterpart. */
	private void assertMatches(String label, double[] expected, PackedCollection actual) {
		double[] values = actual.toArray();
		Assert.assertEquals(label + " (element count)", expected.length, values.length);

		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals(label + " element " + i, expected[i], values[i],
					TOLERANCE * Math.max(1.0, Math.abs(expected[i])));
		}
	}
}
