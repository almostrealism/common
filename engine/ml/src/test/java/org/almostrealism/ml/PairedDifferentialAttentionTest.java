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

package org.almostrealism.ml;

import io.almostrealism.collect.Algebraic;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.model.Block;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Tests of {@link AttentionVariant#PAIRED_DIFFERENTIAL}, the differential attention of the Stable
 * Audio 3 Medium diffusion transformer, whose reference computes
 * {@code sdpa(q, k, v) - sdpa(q_diff, k_diff, v)} in both its self- and its cross-attention.
 *
 * <p>Each attention is checked three ways. A case small enough to work by hand pins the published
 * combination exactly: one head of two features, two positions, identity inputs, a first query section
 * of zero (so the first map is uniform and its output is the mean of the values) and a second query
 * section scaled so that each softmax row is {@code [3/4, 1/4]}; the output is then
 * {@code (1/2, 1/2) - (3/4, 1/4) = (-1/4, 1/4)} at the first position and its mirror at the second, and
 * with a lambda of zero it is the first map alone, {@code (1/2, 1/2)}. With random weights and a lambda
 * of zero the variant must equal ordinary attention built from the first query, key and value
 * sections. With random weights, RMS query/key norms and a partial rotation, the self-attention must
 * match a double-precision host reference that reads the sections in the published order
 * {@code [Q1, K1, V, Q2, K2]}.</p>
 */
public class PairedDifferentialAttentionTest extends TestSuiteBase implements DifferentialAttentionFeatures, ModelTestFeatures {

	/** Batch size the attention supports. */
	private static final int BATCH = 1;

	/** Agreement required with a hand-computed or host-computed expectation. */
	private static final double TOLERANCE = 1e-4;

	/** Agreement required between two framework computations of the same function. */
	private static final double FRAMEWORK_TOLERANCE = 1e-5;

	/** Step of the central finite differences the analytic gradients are compared with. */
	private static final double FINITE_DIFFERENCE_STEP = 1e-2;

	/** Permitted gradient error relative to the largest gradient magnitude of a section. */
	private static final double GRADIENT_TOLERANCE = 0.02;

	/** Magnitude a section's largest gradient must exceed, so that a zero gradient cannot pass. */
	private static final double MINIMUM_GRADIENT = 1e-3;

	/** Source of the random weights and inputs. */
	private final Random random = new Random(7L);

	/**
	 * The hand-checked self-attention: identity input, {@code Q1 = 0}, {@code K1 = V = K2 = I} and
	 * {@code Q2 = sqrt(2) ln(3) I}, no normalization or rotation, and an identity output projection.
	 * The first map is uniform, the second has rows {@code [3/4, 1/4]} and {@code [1/4, 3/4]}, and the
	 * output is their difference applied to the values; with a lambda of zero it is the first map's.
	 */
	@Test(timeout = 120000)
	public void selfAttentionIsTheDifferenceOfTwoMaps() {
		double a = Math.sqrt(2.0) * Math.log(3.0);
		PackedCollection unitRows = PackedCollection.of(
				0, 0, 0, 0,
				1, 0, 0, 1,
				1, 0, 0, 1,
				0, 0, 0, 0,
				1, 0, 0, 1);
		PackedCollection secondQueryRows = PackedCollection.of(
				0, 0, 0, 0,
				0, 0, 0, 0,
				0, 0, 0, 0,
				1, 0, 0, 1,
				0, 0, 0, 0);
		PackedCollection qkv = cp(unitRows).add(cp(secondQueryRows).multiply(a))
				.reshape(shape(10, 2)).evaluate();
		PackedCollection identity = PackedCollection.of(1, 0, 0, 1).reshape(shape(2, 2));
		PackedCollection sequence = PackedCollection.of(1, 0, 0, 1).reshape(shape(BATCH, 2, 2));
		PackedCollection noRotation = PackedCollection.of(0.0);

		double[] differential = runSelf(1, 2, AttentionVariant.PAIRED_DIFFERENTIAL, qkv, identity,
				null, null, noRotation, null, sequence);
		assertClose("lambda one", new double[] {-0.25, 0.25, 0.25, -0.25}, differential, TOLERANCE);

		double[] firstMapOnly = runSelf(1, 2, AttentionVariant.PAIRED_DIFFERENTIAL, qkv, identity,
				null, null, noRotation, constant(shape(BATCH, 1), 0.0), sequence);
		assertClose("lambda zero", new double[] {0.5, 0.5, 0.5, 0.5}, firstMapOnly, TOLERANCE);
	}

	/**
	 * With a lambda of zero the differential self-attention is ordinary attention over its first
	 * query, key and value sections: random weights, RMS query/key norms and a partial rotation, the
	 * paired variant with a zero lambda against {@link AttentionVariant#STANDARD} given the leading
	 * {@code 3 * dim} rows of the same fused projection.
	 */
	@Test(timeout = 300000)
	public void selfAttentionWithZeroLambdaIsOrdinaryAttention() {
		int heads = 2;
		int dimHead = 4;
		int dim = heads * dimHead;
		int seqLen = 5;
		PackedCollection qkv = gaussian(5 * dim, dim);
		PackedCollection out = gaussian(dim, dim);
		PackedCollection qNorm = gaussian(dimHead);
		PackedCollection kNorm = gaussian(dimHead);
		PackedCollection invFreq = PackedCollection.of(0.5);
		PackedCollection input = gaussian(BATCH, seqLen, dim);

		PackedCollection standardQkv = cp(qkv.range(shape(3 * dim, dim), 0)).evaluate();
		double[] standard = runSelf(heads, seqLen, AttentionVariant.STANDARD, standardQkv, out,
				qNorm, kNorm, invFreq, null, input);
		double[] differential = runSelf(heads, seqLen, AttentionVariant.PAIRED_DIFFERENTIAL, qkv, out,
				qNorm, kNorm, invFreq, constant(shape(BATCH, heads), 0.0), input);

		assertClose("zero lambda vs standard attention", standard, differential, FRAMEWORK_TOLERANCE);
	}

	/**
	 * The differential self-attention reads its sections in the published order and subtracts the
	 * second map with a lambda of one: random weights, RMS query/key norms without biases and a
	 * partial rotation, against a host reference computed in double precision from the definition.
	 */
	@Test(timeout = 300000)
	public void selfAttentionMatchesHostReference() {
		int heads = 2;
		int dimHead = 4;
		int dim = heads * dimHead;
		int seqLen = 5;
		PackedCollection qkv = gaussian(5 * dim, dim);
		PackedCollection out = gaussian(dim, dim);
		PackedCollection qNorm = gaussian(dimHead);
		PackedCollection kNorm = gaussian(dimHead);
		PackedCollection invFreq = PackedCollection.of(0.5);
		PackedCollection input = gaussian(BATCH, seqLen, dim);

		double[] actual = runSelf(heads, seqLen, AttentionVariant.PAIRED_DIFFERENTIAL, qkv, out,
				qNorm, kNorm, invFreq, null, input);

		HostAttention host = new HostAttention(heads, dimHead, qNorm, kNorm, invFreq);
		double[][] sections = host.project(input.doubleStream().toArray(), seqLen, qkv, 5);
		double[][] first = host.map(sections, 0, 1, 2, seqLen, true);
		double[][] second = host.map(sections, 3, 4, 2, seqLen, true);
		double[] expected = host.output(first, second, out, seqLen);

		assertClose("paired differential vs host reference", expected, actual, TOLERANCE);
	}

	/**
	 * A lambda given as the four vectors it is built from follows the section layout of the variant, as
	 * the same lambda given as a fixed producer does: with the paired layout both give one output.
	 */
	@Test(timeout = 300000)
	public void lambdaVectorsFollowTheLayoutOfTheVariant() {
		int heads = 2;
		int dimHead = 4;
		int dim = heads * dimHead;
		int seqLen = 5;
		PackedCollection qkv = gaussian(5 * dim, dim);
		PackedCollection out = gaussian(dim, dim);
		PackedCollection invFreq = PackedCollection.of(0.5);
		PackedCollection input = gaussian(BATCH, seqLen, dim);
		PackedCollection q1 = gaussian(heads, 3);
		PackedCollection k1 = gaussian(heads, 3);
		PackedCollection q2 = gaussian(heads, 3);
		PackedCollection k2 = gaussian(heads, 3);

		double[] fixed = runSelf(heads, seqLen, AttentionVariant.PAIRED_DIFFERENTIAL, qkv, out,
				null, null, invFreq, differentialLambda(q1, k1, q2, k2, 0.6), input);

		Model model = new Model(shape(BATCH, seqLen, dim));
		model.add(differentialSequenceAttention(BATCH, seqLen, dim, heads, AttentionVariant.PAIRED_DIFFERENTIAL,
				qkv, out, null, null, null, null, invFreq, q1, k1, q2, k2, 0.6,
				ProjectionFactory.dense(), NormalizationType.RMS, null));
		try (CompiledModel compiled = model.compile(false)) {
			assertClose("lambda vectors vs fixed lambda", fixed,
					compiled.forward(input).doubleStream().toArray(), FRAMEWORK_TOLERANCE);
		}
	}

	/**
	 * The hand-checked cross-attention: identity queries and context, {@code to_q = [0, I]},
	 * {@code to_kv = [I, I, I]}, RMS norms whose query scale is {@code ln(3) / sqrt(2)} (so that each
	 * normalized second query scores {@code ln 3} against its own key and zero against the other) and an
	 * identity output projection. The output is the uniform first map minus the second map, applied to
	 * the values; with a lambda of zero it is the first map's.
	 */
	@Test(timeout = 120000)
	public void crossAttentionIsTheDifferenceOfTwoMaps() {
		double g = Math.log(3.0) / Math.sqrt(2.0);
		PackedCollection toQ = PackedCollection.of(0, 0, 0, 0, 1, 0, 0, 1).reshape(shape(4, 2));
		PackedCollection toKv = PackedCollection.of(1, 0, 0, 1, 1, 0, 0, 1, 1, 0, 0, 1).reshape(shape(6, 2));
		PackedCollection identity = PackedCollection.of(1, 0, 0, 1).reshape(shape(2, 2));
		PackedCollection sequence = PackedCollection.of(1, 0, 0, 1).reshape(shape(BATCH, 2, 2));
		PackedCollection qNorm = cp(PackedCollection.of(1.0, 1.0)).multiply(g).evaluate();
		PackedCollection kNorm = PackedCollection.of(1.0, 1.0);

		double[] differential = runCross(1, 2, 2, toQ, toKv, identity, qNorm, null, kNorm, null,
				NormalizationType.RMS, constant(shape(BATCH, 1), 1.0), sequence, sequence);
		assertClose("lambda one", new double[] {-0.25, 0.25, 0.25, -0.25}, differential, TOLERANCE);

		double[] firstMapOnly = runCross(1, 2, 2, toQ, toKv, identity, qNorm, null, kNorm, null,
				NormalizationType.RMS, constant(shape(BATCH, 1), 0.0), sequence, sequence);
		assertClose("lambda zero", new double[] {0.5, 0.5, 0.5, 0.5}, firstMapOnly, TOLERANCE);
	}

	/**
	 * With a lambda of zero the differential cross-attention is ordinary cross-attention over its
	 * first query section and its first key and value sections, with RMS query/key norms.
	 */
	@Test(timeout = 300000)
	public void crossAttentionWithZeroLambdaIsOrdinaryCrossAttention() {
		assertZeroLambdaIsOrdinaryCrossAttention(NormalizationType.RMS);
	}

	/**
	 * As {@link #crossAttentionWithZeroLambdaIsOrdinaryCrossAttention}, with layer normalization of the
	 * queries and keys, which carries biases and builds the asset's other cross-attention layer.
	 */
	@Test(timeout = 300000)
	public void layerNormCrossAttentionWithZeroLambdaIsOrdinaryCrossAttention() {
		assertZeroLambdaIsOrdinaryCrossAttention(NormalizationType.LAYER);
	}

	/**
	 * The backward pass of the differential cross-attention reaches every section of both fused
	 * projections: the gradients of {@code Q1}, {@code Q2}, {@code K1}, {@code K2} and {@code V}, and of
	 * the output projection, match central finite differences of {@code L = sum(output * G)}. The value
	 * section is an operand of both maps, so its gradient is right only if both contribute.
	 */
	@Test(timeout = 600000)
	public void crossAttentionDeliversGradientsToEverySection() {
		int heads = 2;
		int dim = 8;
		int section = dim * dim;
		TraversalPolicy inputShape = shape(BATCH, 3, dim);
		TraversalPolicy contextShape = shape(BATCH, 4, dim);
		PackedCollection toQ = randn(shape(2 * dim, dim), 0.0, 0.5, random).evaluate();
		PackedCollection toKv = randn(shape(3 * dim, dim), 0.0, 0.5, random).evaluate();
		PackedCollection out = randn(shape(dim, dim), 0.0, 0.5, random).evaluate();
		PackedCollection qNorm = PackedCollection.of(1.0, 0.8, 1.2, 0.9);
		PackedCollection kNorm = PackedCollection.of(0.9, 1.1, 0.7, 1.0);
		PackedCollection input = randn(inputShape, 0.0, 1.0, random).evaluate();
		PackedCollection contextInput = randn(contextShape, 0.0, 1.0, random).evaluate();
		PackedCollection outputGradient = randn(inputShape, 0.0, 1.0, random).evaluate();

		GradientRecorder recorder = new GradientRecorder();
		Model model = new Model(inputShape, recorder);
		SequentialBlock context = new SequentialBlock(contextShape);
		model.addInput(context);
		model.sequential().add(differentialCrossAttention(BATCH, 3, 4, dim, heads,
				toQ, toKv, out, qNorm, null, kNorm, null, context, constant(shape(BATCH, heads), 1.0),
				ProjectionFactory.dense(), NormalizationType.RMS));

		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(input, contextInput);
			compiled.backward(outputGradient);
			double[] queryGradient = recorder.gradientOfSize(2 * section);
			double[] contextGradient = recorder.gradientOfSize(3 * section);
			double[] outGradient = recorder.gradientOfSize(section);

			Evaluable<PackedCollection> loss = multiply(cv(inputShape, 0), cv(inputShape, 1)).sum().get();
			DoubleSupplier objective = () ->
					loss.evaluate(compiled.forward(input, contextInput), outputGradient).toDouble();
			assertSectionGradients(new String[] {"Q1", "Q2"}, section,
					centralDifferences(toQ, FINITE_DIFFERENCE_STEP, objective), queryGradient);
			assertSectionGradients(new String[] {"K1", "K2", "V"}, section,
					centralDifferences(toKv, FINITE_DIFFERENCE_STEP, objective), contextGradient);
			assertSectionGradients(new String[] {"out"}, section,
					centralDifferences(out, FINITE_DIFFERENCE_STEP, objective), outGradient);
		}
	}

	/**
	 * Asserts, section by section, that the gradient of a fused projection matches its finite
	 * differences and is not trivially zero.
	 *
	 * @param names    the names of the sections, in the order the projection holds them
	 * @param size     the number of values of each section
	 * @param numeric  the finite differences of the whole projection
	 * @param analytic the gradient the backward pass delivered to the whole projection
	 */
	private void assertSectionGradients(String[] names, int size, double[] numeric, double[] analytic) {
		assertEquals("values of " + Arrays.toString(names), names.length * size, analytic.length);
		for (int i = 0; i < names.length; i++) {
			assertGradientMatches(names[i], Arrays.copyOfRange(numeric, i * size, (i + 1) * size),
					Arrays.copyOfRange(analytic, i * size, (i + 1) * size), GRADIENT_TOLERANCE, MINIMUM_GRADIENT);
		}
	}

	/**
	 * Asserts that the differential cross-attention with a lambda of zero equals
	 * {@link #sequenceCrossAttention} given {@code to_q}'s first {@code dim} rows and the {@code K1} and
	 * {@code V} rows of {@code to_kv}, over random weights.
	 *
	 * @param normType the family of the query/key norms; layer normalization is given biases
	 */
	private void assertZeroLambdaIsOrdinaryCrossAttention(NormalizationType normType) {
		int heads = 2;
		int dimHead = 4;
		int dim = heads * dimHead;
		int seqLen = 3;
		int contextLen = 5;
		PackedCollection toQ = gaussian(2 * dim, dim);
		PackedCollection toKv = gaussian(3 * dim, dim);
		PackedCollection out = gaussian(dim, dim);
		PackedCollection qNorm = gaussian(dimHead);
		PackedCollection kNorm = gaussian(dimHead);
		PackedCollection qBias = normType == NormalizationType.LAYER ? gaussian(dimHead) : null;
		PackedCollection kBias = normType == NormalizationType.LAYER ? gaussian(dimHead) : null;
		PackedCollection input = gaussian(BATCH, seqLen, dim);
		PackedCollection context = gaussian(BATCH, contextLen, dim);

		PackedCollection standardQ = cp(toQ.range(shape(dim, dim), 0)).evaluate();
		PackedCollection standardKv = concat(0,
				cp(toKv.range(shape(dim, dim), 0)),
				cp(toKv.range(shape(dim, dim), 2 * dim * dim))).evaluate();

		Model contextModel = new Model(shape(BATCH, contextLen, dim));
		SequentialBlock contextBlock = contextModel.sequential();
		Block standard = sequenceCrossAttention(BATCH, seqLen, contextLen, dim, heads,
				standardQ, standardKv, out, qNorm, qBias, kNorm, kBias,
				contextBlock, null, ProjectionFactory.dense(), normType);
		double[] expected = forward(contextModel, standard, context, input);

		double[] actual = runCross(heads, seqLen, contextLen, toQ, toKv, out, qNorm, qBias, kNorm, kBias,
				normType, constant(shape(BATCH, heads), 0.0), context, input);
		assertClose("zero lambda vs standard cross-attention", expected, actual, FRAMEWORK_TOLERANCE);
	}

	/** A lambda that does not hold one value per head is rejected by the differential cross-attention. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void crossAttentionRejectsLambdaOfWrongSize() {
		buildCross(1, null, PackedCollection.of(1.0, 1.0), constant(shape(BATCH, 3), 1.0));
	}

	/**
	 * A lambda with the right number of values laid out {@code [heads, batch]} is rejected: read in
	 * memory order, it would give each head of an entry the lambdas of other entries.
	 */
	@Test(timeout = 60000)
	public void crossAttentionRejectsTransposedLambda() {
		int batch = 3;
		PackedCollection qNorm = PackedCollection.of(1.0, 1.0);
		buildCross(batch, null, qNorm, cp(gaussian(batch, 2)));
		buildCross(batch, null, qNorm, cp(gaussian(2)));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> buildCross(batch, null, qNorm, cp(gaussian(2, batch))));
	}

	/**
	 * A lambda of one value per batch entry, {@code [batch, 1]}, is rejected even when there are as many
	 * entries as heads: its values would otherwise be taken for one per head.
	 */
	@Test(timeout = 60000)
	public void crossAttentionRejectsLambdaPerEntry() {
		int batch = 2;
		PackedCollection qNorm = PackedCollection.of(1.0, 1.0);
		buildCross(batch, null, qNorm, cp(gaussian(2)));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> buildCross(batch, null, qNorm, cp(gaussian(batch, 1))));
	}

	/** The differential cross-attention requires a query norm. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void crossAttentionRequiresQueryNorm() {
		buildCross(1, null, null, constant(shape(BATCH, 2), 1.0));
	}

	/**
	 * Over a batch, each entry of the paired cross-attention attends to its own context: its output and
	 * its input gradient are those it has alone, and the gradient of every weight is the sum over the
	 * entries.
	 */
	@Test(timeout = 300000)
	public void batchedCrossAttentionMatchesEachEntryAlone() {
		int batch = 2;
		int dim = 8;
		int size = 3 * dim;
		PackedCollection[] weights = { gaussian(2 * dim, dim), gaussian(3 * dim, dim), gaussian(dim, dim) };
		PackedCollection input = gaussian(batch, 3, dim);
		PackedCollection context = gaussian(batch, 4, dim);
		PackedCollection outputGradient = gaussian(batch, 3, dim);

		List<double[]> batched = pairedCrossResults(batch, weights, input, context, outputGradient);
		List<List<double[]>> alone = new ArrayList<>();
		for (int b = 0; b < batch; b++) {
			alone.add(pairedCrossResults(1, weights, input.range(shape(1, 3, dim), b * size),
					context.range(shape(1, 4, dim), b * 4 * dim),
					outputGradient.range(shape(1, 3, dim), b * size)));
			for (int i = 0; i < 2; i++) {
				Assert.assertArrayEquals((i == 0 ? "output" : "input gradient") + " of entry " + b,
						alone.get(b).get(i), Arrays.copyOfRange(batched.get(i), b * size, (b + 1) * size), 1e-4);
			}
		}

		assertTrue("the three projections are trained", batched.size() >= 5);
		for (int i = 2; i < batched.size(); i++) {
			double[] expected = new double[batched.get(i).length];
			double largest = 0.0;
			for (int j = 0; j < expected.length; j++) {
				for (int b = 0; b < batch; b++) expected[j] += alone.get(b).get(i)[j];
				largest = Math.max(largest, Math.abs(expected[j]));
			}
			Assert.assertArrayEquals("weight gradient " + i, expected, batched.get(i),
					1e-4 * Math.max(1.0, largest));
		}
	}

	/**
	 * Runs the paired cross-attention of three queries over four context positions forward and backward.
	 *
	 * @param batch          the batch entries
	 * @param weights        the query, context and output projections
	 * @param input          the queries' sequences
	 * @param context        the contexts
	 * @param outputGradient the gradient of the output
	 * @return the output, the gradient of the queries' sequences, and the gradient of each weight
	 */
	private List<double[]> pairedCrossResults(int batch, PackedCollection[] weights, PackedCollection input,
											  PackedCollection context, PackedCollection outputGradient) {
		int dim = 8;
		PackedCollection norm = PackedCollection.of(1.0, 0.8, 1.2, 0.9);
		List<PackedCollection> recorded = new ArrayList<>();
		SequentialBlock contextInput = new SequentialBlock(shape(batch, 4, dim));
		Model model = new Model(shape(batch, 3, dim), gradientRecorder(recorded));
		model.addInput(contextInput);
		model.add(crossAttention(AttentionVariant.PAIRED_DIFFERENTIAL, batch, 3, 4, dim, 2,
				weights[0], weights[1], weights[2], norm, null, norm, null,
				contextInput, null, ProjectionFactory.dense(), NormalizationType.RMS));
		try (CompiledModel compiled = model.compile(true, true)) {
			List<double[]> results = new ArrayList<>();
			results.add(compiled.forward(input, context).doubleStream().toArray());
			results.add(compiled.backward(outputGradient).doubleStream().toArray());
			recorded.forEach(gradient -> results.add(gradient.doubleStream().toArray()));
			return results;
		}
	}

	/**
	 * The paired variant's cross-attention has two maps and no single score tensor, so asking it to
	 * capture scores is refused at build time rather than leaving the capture buffer untouched.
	 */
	@Test(timeout = 60000, expected = UnsupportedOperationException.class)
	public void crossAttentionRejectsScoreCapture() {
		buildCross(1, scores -> () -> () -> { }, PackedCollection.of(1.0, 1.0), null);
	}

	/** Without a score receptor the paired cross-attention builds a block of the query's shape. */
	@Test(timeout = 60000)
	public void crossAttentionBuildsWithoutScoreCapture() {
		Block block = buildCross(1, null, PackedCollection.of(1.0, 1.0), null);
		assertEquals(BATCH * 2 * 4, block.getOutputShape().getTotalSize());
	}

	/**
	 * A context projection of whole {@code dim}-wide sections, with key sections followed by a value
	 * section, gives one operand per section, each of shape {@code [batch, heads, contextSeqLen, dimHead]}.
	 */
	@Test(timeout = 60000)
	public void crossAttentionOperandsSplitEverySection() {
		List<Block> operands = buildOperands(gaussian(12, 4), 2);
		assertEquals(3, operands.size());
		for (Block operand : operands) {
			Assert.assertEquals(shape(BATCH, 2, 3, 2), operand.getOutputShape());
		}
	}

	/** A context projection whose rows are not a whole number of {@code dim}-wide sections is rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void crossAttentionOperandsRejectPartialSection() {
		buildOperands(gaussian(10, 4), 1);
	}

	/** A context projection with no value section after its key sections is rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void crossAttentionOperandsRejectMissingValues() {
		buildOperands(gaussian(8, 4), 2);
	}

	/** A context projection read with no key section is rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void crossAttentionOperandsRejectNoKeys() {
		buildOperands(gaussian(8, 4), 0);
	}

	/**
	 * Builds the cross-attention operands of a context of three positions of width four, read by two
	 * heads, with an RMS key norm.
	 *
	 * @param toKvWeight the fused context projection
	 * @param keys       how many leading sections are keys
	 * @return the operand blocks
	 */
	private List<Block> buildOperands(PackedCollection toKvWeight, int keys) {
		return crossAttentionOperands(BATCH, 3, 4, 2, toKvWeight, keys, PackedCollection.of(1.0, 1.0), null,
				new Model(shape(BATCH, 3, 4)).sequential(), ProjectionFactory.dense(), NormalizationType.RMS);
	}

	/**
	 * A features type without {@link DifferentialAttentionFeatures} cannot build the paired variant's
	 * cross-attention, and says so instead of silently building standard cross-attention.
	 */
	@Test(timeout = 60000, expected = UnsupportedOperationException.class)
	public void baseCrossAttentionRejectsPairedVariant() {
		AttentionFeatures base = new AttentionFeatures() { };
		base.crossAttention(AttentionVariant.PAIRED_DIFFERENTIAL, BATCH, 2, 3, 4, 2,
				gaussian(8, 4), gaussian(12, 4), gaussian(4, 4), PackedCollection.of(1.0, 1.0), null,
				PackedCollection.of(1.0, 1.0), null, new Model(shape(BATCH, 3, 4)).sequential(), null,
				ProjectionFactory.dense(), NormalizationType.RMS);
	}

	/**
	 * The paired variant's lambda is one by definition, so a self-attention request that supplies a
	 * lambda is rejected rather than silently applying either value.
	 */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void selfAttentionRejectsSuppliedLambda() {
		selfAttention(BATCH, 2, 2, 1, AttentionVariant.PAIRED_DIFFERENTIAL, gaussian(10, 2), gaussian(2, 2),
				null, null, null, null, PackedCollection.of(0.0), constant(shape(BATCH, 1), 0.0),
				ProjectionFactory.dense(), NormalizationType.RMS, null, false);
	}

	/** The paired variant is not causal, so a causal self-attention request is rejected. */
	@Test(timeout = 60000, expected = UnsupportedOperationException.class)
	public void causalSelfAttentionIsRejected() {
		selfAttention(BATCH, 2, 2, 1, AttentionVariant.PAIRED_DIFFERENTIAL, gaussian(10, 2), gaussian(2, 2),
				null, null, null, null, PackedCollection.of(0.0), null, ProjectionFactory.dense(),
				NormalizationType.RMS, null, true);
	}

	/**
	 * The banded logit mask of a sliding window is zero exactly where {@code i - left <= j <= i + right}
	 * and the masking penalty elsewhere, for every head, with an asymmetric window so that swapping the
	 * two sides would be detected. Built over the query and key axes alone, it is the mask of one head.
	 */
	@Test(timeout = 60000)
	public void bandedLogitMaskBandsEachQuery() {
		int length = 5;
		int left = 2;
		int right = 1;
		double[] mask = bandedLogitMask(shape(1, 2, length, length), -left, right).evaluate()
				.doubleStream().toArray();
		assertEquals(2 * length * length, mask.length);

		PackedCollection shared = bandedLogitMask(shape(length, length), -left, right).evaluate();
		assertEquals(shape(length, length), shared.getShape());
		Assert.assertArrayEquals(Arrays.copyOf(mask, length * length),
				shared.doubleStream().toArray(), 0.0);
		for (int h = 0; h < 2; h++) {
			for (int i = 0; i < length; i++) {
				for (int j = 0; j < length; j++) {
					boolean inside = j >= i - left && j <= i + right;
					assertEquals("head " + h + " query " + i + " key " + j,
							inside ? 0.0 : -MASKED_LOGIT_PENALTY, mask[(h * length + i) * length + j], 1.0);
				}
			}
		}
	}

	/**
	 * The band that holds every earlier key and no later one is the causal mask: it is zero exactly
	 * where the key is not after the query. A band holding every key excludes none and masks nothing.
	 */
	@Test(timeout = 60000)
	public void causalMaskIsTheBandWithNoLaterKeys() {
		int length = 4;
		TraversalPolicy scores = shape(1, 2, length, length);
		double[] causal = bandedLogitMask(scores, 1 - length, 0).evaluate().doubleStream().toArray();
		Assert.assertArrayEquals(causal, causalLogitMask(scores).evaluate().doubleStream().toArray(), 0.0);
		for (int h = 0; h < 2; h++) {
			for (int i = 0; i < length; i++) {
				for (int j = 0; j < length; j++) {
					assertEquals("head " + h + " query " + i + " key " + j,
							j <= i ? 0.0 : -MASKED_LOGIT_PENALTY, causal[(h * length + i) * length + j], 1.0);
				}
			}
		}

		assertTrue(Algebraic.isZero(bandedLogitMask(scores, 1 - length, length - 1)));
		assertFalse(Algebraic.isZero(bandedLogitMask(scores, 1 - length, length - 2)));
		assertFalse(Algebraic.isZero(bandedLogitMask(scores, 2 - length, length - 1)));
		double[] spanning = bandedLogitMask(scores, -length, length).evaluate().doubleStream().toArray();
		assertClose("spanning band", new double[spanning.length], spanning, 0.0);
	}

	/**
	 * The lambda of one that {@link AttentionVariant#PAIRED_DIFFERENTIAL} binds is a constant, so the
	 * per-head scaling of the second map by it is the map itself: the multiplication adds nothing to
	 * the graph, and the paired variant compiles no work the subtraction does not need.
	 */
	@Test(timeout = 60000)
	public void unitLambdaScalingIsTheMapItself() {
		TraversalPolicy maps = shape(1, 2, 3, 4);
		CollectionProducer map = cp(new PackedCollection(maps));
		Assert.assertSame(map, map.multiply(broadcast(maps, 1, constant(shape(1, 2), 1.0))));
	}

	/**
	 * A per-axis scale by the constant one is a pass-through: it hands on the very producer it is given,
	 * so differential attention with a lambda of one builds the operations of one that subtracts its
	 * second map whole. So is a scale of the whole input by one. A scale by any other constant, or one
	 * with a weight to train, computes.
	 */
	@Test(timeout = 60000)
	public void constantOneAxisScaleIsAPassThrough() {
		TraversalPolicy maps = shape(1, 2, 3, 4);
		CollectionProducer ones = constant(shape(1, 2), 1.0);
		Producer<PackedCollection> map = cp(new PackedCollection(maps));

		Assert.assertSame(map, forwarded(scale(maps, 1, ones), map));
		Assert.assertSame(map, forwarded(scale(maps, 1.0), map));
		Assert.assertNotSame(map, forwarded(scale(maps, 1, constant(shape(1, 2), 0.5)), map));
		Assert.assertNotSame(map, forwarded(scale(maps, 0.5), map));
		Assert.assertNotSame(map, forwarded(scale(maps, 1, ones, List.of(PackedCollection.of(1.0))), map));
	}

	/**
	 * A scale of the whole input by a single factor is the same block whichever entry point builds it:
	 * a factor of the constant one is a pass-through from the producer overload and from the PDSL
	 * {@code scale(f)} built-in, as it is from the numeric overload, and any other factor computes.
	 */
	@Test(timeout = 60000)
	public void constantOneScaleIsAPassThroughFromEveryEntryPoint() {
		TraversalPolicy maps = shape(1, 2, 3, 4);
		Producer<PackedCollection> map = cp(new PackedCollection(maps));

		Assert.assertSame(map, forwarded(scale(maps, c(1.0), List.of()), map));
		Assert.assertNotSame(map, forwarded(scale(maps, c(0.5), List.of()), map));

		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(
				"layer unit() {\n    scale(1.0)\n}\nlayer half() {\n    scale(0.5)\n}\n");
		Assert.assertSame(map, forwarded(loader.buildLayer(program, "unit", maps, new HashMap<>()), map));
		Assert.assertNotSame(map, forwarded(loader.buildLayer(program, "half", maps, new HashMap<>()), map));
	}

	/**
	 * A constant lambda of one given to a PDSL layer as its {@code producer([batch, heads])} parameter,
	 * which is how the paired variant gives it to the differential attention layers, is still known to
	 * be one where the layer scales by it: the stage builds no operation. Any other lambda computes.
	 */
	@Test(timeout = 60000)
	public void unitLambdaParameterScalesNothing() {
		TraversalPolicy maps = shape(1, 2, 3, 4);
		Producer<PackedCollection> map = cp(new PackedCollection(maps));
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse("layer weighted(batch: int, heads: int, "
				+ "lambda: producer([batch, heads]), q: weight, k: weight) {\n    scale(lambda, 1, q, k)\n}\n");

		for (double lambda : new double[] { 1.0, 0.5 }) {
			Map<String, Object> args = new HashMap<>();
			args.put("batch", 1);
			args.put("heads", 2);
			args.put("lambda", constant(shape(1, 2), lambda));
			args.put("q", null);
			args.put("k", null);

			Producer<PackedCollection> scaled =
					forwarded(loader.buildLayer(program, "weighted", maps, args), map);
			if (lambda == 1.0) {
				Assert.assertSame(map, scaled);
			} else {
				Assert.assertNotSame(map, scaled);
			}
		}
	}

	/**
	 * Every form of the scale of a whole input takes a single value: a factor of several values is
	 * rejected whether it is a producer, a producer with weights or a learnable collection. A
	 * learnable scale of one is not a pass-through, since training changes it.
	 */
	@Test(timeout = 60000)
	public void scaleTakesASingleValueFromEveryEntryPoint() {
		TraversalPolicy maps = shape(1, 2, 3, 4);
		Producer<PackedCollection> map = cp(new PackedCollection(maps));
		PackedCollection several = PackedCollection.of(1.0, 1.0);
		PackedCollection one = PackedCollection.of(1.0);

		Assert.assertThrows(IllegalArgumentException.class, () -> scale(maps, cp(several), List.of()));
		Assert.assertThrows(IllegalArgumentException.class, () -> scale(maps, constant(shape(2), 1.0), List.of()));
		Assert.assertThrows(IllegalArgumentException.class, () -> scale(maps, cp(several), List.of(several)));
		Assert.assertThrows(IllegalArgumentException.class, () -> scale(maps, several));

		Assert.assertNotSame(map, forwarded(scale(maps, one), map));
		Assert.assertNotSame(map, forwarded(scale(maps, c(1.0), List.of(one)), map));
	}

	/**
	 * A scale by one constant builds the same operations whether the constant is given once or for
	 * every position of an axis, so the choice of entry point does not change the kernels.
	 */
	@Test(timeout = 60000)
	public void constantScaleBuildsTheSameOperationsFromEveryEntryPoint() {
		TraversalPolicy maps = shape(1, 2, 3, 4);
		Producer<PackedCollection> map = cp(new PackedCollection(maps));

		List<String> single = signatures(scale(maps, 0.5).getForward().push(map));
		assertFalse(single.isEmpty());
		single.forEach(Assert::assertNotNull);

		Assert.assertEquals(single, signatures(
				scale(maps, 1, constant(shape(1, 2), 0.5)).getForward().push(map)));
		Assert.assertNotEquals(single, signatures(
				scale(maps, 1, constant(shape(1, 2), 0.25)).getForward().push(map)));
	}

	/**
	 * The signatures of the operations nested in {@code operation}, in the order they run.
	 *
	 * @param operation an operation, which may be a list of others
	 * @return the signature of each operation that is not itself a list
	 */
	private List<String> signatures(Supplier<Runnable> operation) {
		if (!(operation instanceof OperationList)) {
			return Collections.singletonList(Signature.of(operation));
		}

		return ((OperationList) operation).stream()
				.flatMap(nested -> signatures(nested).stream()).collect(Collectors.toList());
	}

	/**
	 * The producer a block hands to its receptor when {@code input} is pushed to it.
	 *
	 * @param block the block
	 * @param input the input
	 * @return the output producer
	 */
	private Producer<PackedCollection> forwarded(Block block, Producer<PackedCollection> input) {
		List<Producer<PackedCollection>> received = new ArrayList<>();
		block.getForward().setReceptor(output -> {
			received.add(output);
			return new OperationList();
		});
		block.getForward().push(input);
		assertEquals(1, received.size());
		return received.get(0);
	}

	/** A window extending a negative number of positions before the query is rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void windowedAttentionRejectsNegativeBefore() {
		CollectionProducer rows = cp(new PackedCollection(shape(1, 1, 3, 2)));
		windowedScaledDotProductAttention(1, 3, 1, 2, -1, 0, rows, rows, null);
	}

	/** A window extending a negative number of positions after the query is rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void windowedAttentionRejectsNegativeAfter() {
		CollectionProducer rows = cp(new PackedCollection(shape(1, 1, 3, 2)));
		windowedScaledDotProductAttention(1, 3, 1, 2, 0, -1, rows, rows, null);
	}

	/**
	 * Builds, without running it, the paired differential cross-attention of two heads of two features
	 * over three context positions and two query positions, through {@link #crossAttention} when
	 * {@code lambda} is {@code null} and through {@link #differentialCrossAttention} otherwise.
	 *
	 * @param batch  the batch dimension
	 * @param scores the score receptor (only for the {@link #crossAttention} route)
	 * @param qNorm  the query norm scale, or {@code null} for none
	 * @param lambda the lambda, or {@code null} to route through {@link #crossAttention}
	 * @return the block
	 */
	private Block buildCross(int batch, Receptor<PackedCollection> scores, PackedCollection qNorm,
							 Producer<PackedCollection> lambda) {
		PackedCollection kNorm = PackedCollection.of(1.0, 1.0);
		SequentialBlock context = new Model(shape(batch, 3, 4)).sequential();
		if (lambda == null) {
			return crossAttention(AttentionVariant.PAIRED_DIFFERENTIAL, batch, 2, 3, 4, 2,
					gaussian(8, 4), gaussian(12, 4), gaussian(4, 4), qNorm, null, kNorm, null,
					context, scores, ProjectionFactory.dense(), NormalizationType.RMS);
		}

		return differentialCrossAttention(batch, 2, 3, 4, 2, gaussian(8, 4), gaussian(12, 4), gaussian(4, 4),
				qNorm, null, kNorm, null, context, lambda, ProjectionFactory.dense(), NormalizationType.RMS);
	}

	/**
	 * Builds the self-attention of a variant and runs it once: through {@link #selfAttention} when
	 * {@code lambda} is {@code null}, and otherwise, since the paired variant's own lambda is one,
	 * through {@link #differentialSequenceAttention} with the paired variant's sections and the given
	 * lambda.
	 *
	 * @param heads   the number of heads
	 * @param seqLen  the sequence length
	 * @param variant the attention variant
	 * @param qkv     the fused projection
	 * @param out     the output projection
	 * @param qNorm   the RMS query norm scale, or {@code null} for no query/key normalization
	 * @param kNorm   the RMS key norm scale, or {@code null}
	 * @param invFreq the rotary inverse frequencies
	 * @param lambda  the per-head lambda of the paired layout, or {@code null} for the variant's own
	 * @param input   the sequence, {@code [1, seqLen, dim]}
	 * @return the output, flattened
	 */
	private double[] runSelf(int heads, int seqLen, AttentionVariant variant, PackedCollection qkv,
							 PackedCollection out, PackedCollection qNorm, PackedCollection kNorm,
							 PackedCollection invFreq, Producer<PackedCollection> lambda, PackedCollection input) {
		int dim = out.getShape().length(0);
		Model model = new Model(shape(BATCH, seqLen, dim));
		if (lambda == null) {
			model.add(selfAttention(BATCH, seqLen, dim, heads, variant, qkv, out, qNorm, null, kNorm, null,
					invFreq, null, ProjectionFactory.dense(), NormalizationType.RMS, null, false));
		} else {
			model.add(differentialSequenceAttention(BATCH, seqLen, dim, heads, AttentionVariant.PAIRED_DIFFERENTIAL,
					qkv, out, qNorm, null, kNorm, null, invFreq, lambda,
					ProjectionFactory.dense(), NormalizationType.RMS, null));
		}
		try (CompiledModel compiled = model.compile(false)) {
			return compiled.forward(input).doubleStream().toArray();
		}
	}

	/**
	 * Builds {@link #differentialCrossAttention} and runs it once over a context.
	 *
	 * @param heads      the number of heads
	 * @param seqLen     the query sequence length
	 * @param contextLen the context length
	 * @param toQ        the {@code [Q1, Q2]} projection
	 * @param toKv       the {@code [K1, K2, V]} context projection
	 * @param out        the output projection
	 * @param qNorm      the query norm scale
	 * @param qBias      the query norm bias, or {@code null} for none
	 * @param kNorm      the key norm scale
	 * @param kBias      the key norm bias, or {@code null} for none
	 * @param normType   the family of the query/key norms
	 * @param lambda     the per-head lambda
	 * @param context    the context, {@code [1, contextLen, dim]}
	 * @param input      the queries' sequence, {@code [1, seqLen, dim]}
	 * @return the output, flattened
	 */
	private double[] runCross(int heads, int seqLen, int contextLen, PackedCollection toQ, PackedCollection toKv,
							  PackedCollection out, PackedCollection qNorm, PackedCollection qBias,
							  PackedCollection kNorm, PackedCollection kBias, NormalizationType normType,
							  Producer<PackedCollection> lambda, PackedCollection context, PackedCollection input) {
		int dim = out.getShape().length(0);
		Model contextModel = new Model(shape(BATCH, contextLen, dim));
		SequentialBlock contextBlock = contextModel.sequential();
		Block attention = differentialCrossAttention(BATCH, seqLen, contextLen, dim, heads,
				toQ, toKv, out, qNorm, qBias, kNorm, kBias, contextBlock, lambda,
				ProjectionFactory.dense(), normType);
		return forward(contextModel, attention, context, input);
	}

	/**
	 * Compiles a cross-attention block and the model of its context, runs the context and then the
	 * queries, and releases the compiled models. The models themselves are not destroyed, since that
	 * would release the weights the test reuses.
	 *
	 * @param contextModel the model whose input is the context the block attends over
	 * @param attention    the cross-attention block
	 * @param context      the context
	 * @param input        the queries' sequence
	 * @return the output, flattened
	 */
	private double[] forward(Model contextModel, Block attention, PackedCollection context, PackedCollection input) {
		Model model = new Model(input.getShape());
		model.sequential().add(attention);
		try (CompiledModel compiled = model.compile(false);
			 CompiledModel compiledContext = contextModel.compile(false)) {
			compiledContext.forward(context);
			return compiled.forward(input).doubleStream().toArray();
		}
	}

	/**
	 * Asserts that two outputs agree element by element and logs their largest difference.
	 *
	 * @param label     a label for the messages
	 * @param expected  the reference output
	 * @param actual    the output under test
	 * @param tolerance the largest permitted absolute difference
	 */
	private void assertClose(String label, double[] expected, double[] actual, double tolerance) {
		assertEquals(label + " size", expected.length, actual.length);
		double difference = 0.0;
		for (int i = 0; i < expected.length; i++) {
			difference = Math.max(difference, Math.abs(expected[i] - actual[i]));
		}
		log(label + " expected=" + Arrays.toString(expected) + " maxDifference=" + difference);
		assertTrue(label + " differs by " + difference, difference <= tolerance);
	}

	/**
	 * A new tensor of standard normal draws from {@link #random}, scaled by a quarter so that neither
	 * softmax saturates.
	 *
	 * @param dims the tensor dimensions
	 * @return the tensor
	 */
	private PackedCollection gaussian(int... dims) {
		TraversalPolicy shape = shape(dims);
		PackedCollection draws = new org.almostrealism.collect.computations.Random(shape, true, random)
				.get().into(new PackedCollection(shape)).evaluate();
		return cp(draws).multiply(0.25).evaluate();
	}

	/**
	 * Differential attention computed on the host in double precision from its definition, for the
	 * reference of {@link #selfAttentionMatchesHostReference}: RMS query/key norms without biases
	 * (epsilon {@code 1e-6}) and a rotation that pairs feature {@code i} with {@code i + n} for
	 * {@code n} inverse frequencies.
	 */
	private static final class HostAttention {
		/** The number of heads. */
		private final int heads;

		/** The features per head. */
		private final int dimHead;

		/** The query norm scale. */
		private final double[] qNorm;

		/** The key norm scale. */
		private final double[] kNorm;

		/** The rotary inverse frequencies. */
		private final double[] invFreq;

		/**
		 * Captures the weights the reference reads.
		 *
		 * @param heads   the number of heads
		 * @param dimHead the features per head
		 * @param qNorm   the query norm scale
		 * @param kNorm   the key norm scale
		 * @param invFreq the rotary inverse frequencies
		 */
		HostAttention(int heads, int dimHead, PackedCollection qNorm, PackedCollection kNorm,
					  PackedCollection invFreq) {
			this.heads = heads;
			this.dimHead = dimHead;
			this.qNorm = qNorm.doubleStream().toArray();
			this.kNorm = kNorm.doubleStream().toArray();
			this.invFreq = invFreq.doubleStream().toArray();
		}

		/**
		 * Projects every position with a fused projection and splits the result into sections.
		 *
		 * @param x        the sequence, row-major {@code [seqLen, dim]}
		 * @param seqLen   the sequence length
		 * @param weight   the projection, {@code [sections * dim, dim]}
		 * @param sections the number of sections
		 * @return {@code [section * seqLen + position][feature]}
		 */
		double[][] project(double[] x, int seqLen, PackedCollection weight, int sections) {
			int dim = heads * dimHead;
			double[] w = weight.doubleStream().toArray();
			double[][] projected = new double[sections * seqLen][dim];
			for (int p = 0; p < seqLen; p++) {
				for (int row = 0; row < sections * dim; row++) {
					double sum = 0.0;
					for (int i = 0; i < dim; i++) {
						sum += w[row * dim + i] * x[p * dim + i];
					}
					projected[(row / dim) * seqLen + p][row % dim] = sum;
				}
			}
			return projected;
		}

		/**
		 * One attention map: each query row of one section over the key rows of a second, weighting
		 * the value rows of a third.
		 *
		 * @param sections the projected sections
		 * @param query    the query section
		 * @param key      the key section
		 * @param value    the value section
		 * @param seqLen   the sequence length
		 * @param rotate   whether queries and keys are rotated by position
		 * @return {@code [position][feature]}
		 */
		double[][] map(double[][] sections, int query, int key, int value, int seqLen, boolean rotate) {
			double[][] result = new double[seqLen][heads * dimHead];
			for (int h = 0; h < heads; h++) {
				int from = h * dimHead;
				for (int i = 0; i < seqLen; i++) {
					double[] q = head(sections[query * seqLen + i], from, qNorm, rotate ? i : 0);
					double[] weights = new double[seqLen];
					double total = 0.0;
					for (int j = 0; j < seqLen; j++) {
						double[] k = head(sections[key * seqLen + j], from, kNorm, rotate ? j : 0);
						double dot = 0.0;
						for (int d = 0; d < dimHead; d++) {
							dot += q[d] * k[d];
						}
						weights[j] = Math.exp(dot / Math.sqrt(dimHead));
						total += weights[j];
					}
					for (int j = 0; j < seqLen; j++) {
						for (int d = 0; d < dimHead; d++) {
							result[i][from + d] += weights[j] / total * sections[value * seqLen + j][from + d];
						}
					}
				}
			}
			return result;
		}

		/**
		 * The output projection of the first map minus the second.
		 *
		 * @param first  the first map
		 * @param second the second map
		 * @param out    the output projection, {@code [dim, dim]}
		 * @param seqLen the sequence length
		 * @return the output, row-major {@code [seqLen, dim]}
		 */
		double[] output(double[][] first, double[][] second, PackedCollection out, int seqLen) {
			int dim = heads * dimHead;
			double[] w = out.doubleStream().toArray();
			double[] result = new double[seqLen * dim];
			for (int p = 0; p < seqLen; p++) {
				for (int o = 0; o < dim; o++) {
					double sum = 0.0;
					for (int f = 0; f < dim; f++) {
						sum += w[o * dim + f] * (first[p][f] - second[p][f]);
					}
					result[p * dim + o] = sum;
				}
			}
			return result;
		}

		/**
		 * One head row, RMS-normalized, scaled and rotated for its position.
		 *
		 * @param row      the section row
		 * @param from     the first feature of the head
		 * @param scale    the norm scale
		 * @param position the position the row is rotated for
		 * @return the head row
		 */
		private double[] head(double[] row, int from, double[] scale, int position) {
			double[] r = Arrays.copyOfRange(row, from, from + dimHead);
			double meanSquare = Arrays.stream(r).map(v -> v * v).average().orElse(0.0);
			for (int d = 0; d < dimHead; d++) {
				r[d] = r[d] / Math.sqrt(meanSquare + 1e-6) * scale[d];
			}
			int pairs = invFreq.length;
			double[] rotated = r.clone();
			for (int i = 0; i < pairs; i++) {
				double cos = Math.cos(position * invFreq[i]);
				double sin = Math.sin(position * invFreq[i]);
				rotated[i] = r[i] * cos - r[i + pairs] * sin;
				rotated[i + pairs] = r[i + pairs] * cos + r[i] * sin;
			}
			return rotated;
		}
	}
}
