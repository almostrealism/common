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

package org.almostrealism.layers.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionExponentialComputation;
import org.almostrealism.collect.computations.CollectionLogarithmComputation;
import org.almostrealism.collect.computations.IndexOfExtremumComputation;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.stats.DistributionFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Establishes what the two ways of building a softmax computed before they were unified, and
 * pins the one computation every entry point now builds,
 * {@link org.almostrealism.collect.CollectionFeatures#softmax(Producer)}.
 *
 * <p>The two forms were the quotient {@code exp(x - m) / sum(exp(x - m))} of
 * {@link DistributionFeatures} and the exponential of the log-softmax,
 * {@code exp((x - m) - log(sum(exp(x - m))))}, of the softmax layers. Both subtract the row
 * maximum {@code m}, so both are finite for logits far above the single-precision overflow of
 * {@code exp} and for rows of logits far below its underflow, and both differentiate to
 * {@code p * (g - sum(p * g))}. They differ in the program: the exponential of the log-softmax
 * exponentiates every element twice and takes a logarithm of every sum, which the quotient does
 * not. The quotient was therefore kept, with the maximum held constant for differentiation as
 * the log-softmax holds it, and every entry point builds it.</p>
 */
public class SoftmaxProgramTests extends TestSuiteBase implements LayerFeatures, DistributionFeatures {

	/** The softmax of each row of {@link #logits()}. */
	private static final double[] PROBABILITIES = {
			0.7310586, 0.0, 0.2689414,
			0.6652410, 0.2447285, 0.0900306,
			0.2447285, 0.6652410, 0.0900306
	};

	/**
	 * Three rows of logits: one above the overflow of {@code exp}, one below its underflow, and
	 * one of small logits.
	 *
	 * @return the logits, {@code [3, 3]}
	 */
	private PackedCollection logits() {
		return pack(1000.0, 0.0, 999.0,
				-1000.0, -1001.0, -1002.0,
				-1.0, 0.0, -2.0).reshape(shape(3, 3));
	}

	/** The operator of the most recent layer built through {@link #layer}. */
	private Factor<PackedCollection> operator;

	/**
	 * Records the operator of the layer before building it, so that a test can compare the
	 * computation a layer builds with the one another entry point builds.
	 */
	@Override
	public CellularLayer layer(String name, TraversalPolicy inputShape, TraversalPolicy outputShape,
							   Factor<PackedCollection> operator, ComputeRequirement... requirements) {
		this.operator = operator;
		return super.layer(name, inputShape, outputShape, operator, requirements);
	}

	/**
	 * The softmax layer, the PDSL built-in (which builds that layer) and the softmax of
	 * {@link DistributionFeatures} build the same computation for the same rows.
	 */
	@Test(timeout = 60000)
	public void everyEntryPointBuildsOneProgram() {
		PackedCollection input = logits();
		softmax2d(input.getShape());
		Producer<PackedCollection> layer = operator.getResultant(cp(input));
		CollectionProducer direct = softmax(traverse(1, cp(input)));

		Assert.assertEquals(direct.getClass(), layer.getClass());
		Assert.assertNotNull(Signature.of(direct));
		Assert.assertEquals(Signature.of(direct), Signature.of(layer));
		assertValues(PROBABILITIES, direct.evaluate().toArray(), 1e-5);
		assertValues(PROBABILITIES, layer.evaluate().toArray(), 1e-5);
	}

	/**
	 * For a single row, the layer that normalizes the whole tensor and the layer that normalizes each
	 * row are the same request, and build the same computation.
	 */
	@Test(timeout = 60000)
	public void singleRowLayersBuildOneProgram() {
		assertSingleRowBuildsOneProgram(shape(1, 3));
	}

	/**
	 * A single row held in the last axis of a shape of more than two dimensions is the same request for
	 * both layers too, and both build the same computation.
	 */
	@Test(timeout = 60000)
	public void singleRowOfHigherRankBuildsOneProgram() {
		assertSingleRowBuildsOneProgram(shape(1, 1, 3));
	}

	/**
	 * Asserts that the whole-tensor and the per-row softmax layers build the same computation for one
	 * row of three logits in the given shape, and that it has the softmax of that row as its values.
	 *
	 * @param shape a shape of three elements whose last axis holds all of them
	 */
	private void assertSingleRowBuildsOneProgram(TraversalPolicy shape) {
		PackedCollection input = pack(-1.0, 0.0, -2.0).reshape(shape);
		softmax(shape);
		Producer<PackedCollection> whole = operator.getResultant(cp(input));
		softmax2d(shape);
		Producer<PackedCollection> rows = operator.getResultant(cp(input));

		Assert.assertNotNull(Signature.of(whole));
		Assert.assertEquals(Signature.of(rows), Signature.of(whole));
		assertValues(new double[] { 0.2447285, 0.6652410, 0.0900306 }, whole.evaluate().toArray(), 1e-5);
	}

	/**
	 * Both forms are finite and correct for a logit far above the point where {@code exp} overflows
	 * and for a row of logits far below the point where it underflows; the quotient written without
	 * subtracting the maximum overflows to a value that is not finite.
	 */
	@Test(timeout = 60000)
	public void overflowAndUnderflow() {
		PackedCollection input = logits();
		assertValues(PROBABILITIES, softmax(traverse(1, cp(input))).evaluate().toArray(), 1e-5);
		assertValues(PROBABILITIES, logSoftmax(cp(input)).exp().evaluate().toArray(), 1e-5);

		double[] unshifted = quotient(cp(input)).evaluate().toArray();
		Assert.assertFalse("exp(1000) overflows without the maximum subtracted",
				Double.isFinite(unshifted[0]));
		assertValues(new double[] { 0.2447285, 0.6652410, 0.0900306 },
				new double[] { unshifted[6], unshifted[7], unshifted[8] }, 1e-5);
	}

	/**
	 * The quotient exponentiates every element once and takes no logarithm; the exponential of the
	 * log-softmax exponentiates every element twice and takes a logarithm of every sum.
	 */
	@Test(timeout = 60000)
	public void quotientHasOneExponentialAndNoLogarithm() {
		CollectionProducer x = traverse(1, cp(logits()));

		Process<?, ?> quotient = (Process<?, ?>) softmax(x);
		Process<?, ?> logForm = (Process<?, ?>) logSoftmax(cp(logits())).exp();

		Assert.assertEquals(1, count(quotient, CollectionExponentialComputation.class));
		Assert.assertEquals(0, count(quotient, CollectionLogarithmComputation.class));
		Assert.assertEquals(2, count(logForm, CollectionExponentialComputation.class));
		Assert.assertEquals(1, count(logForm, CollectionLogarithmComputation.class));
	}

	/**
	 * The output-reduced delta of the softmax is {@code p * (g - sum(p * g))} for each row, the
	 * same as that of the exponential of the log-softmax, and it is not taken through the row
	 * maximum: the backward graph selects no largest element.
	 */
	@Test(timeout = 60000)
	public void gradientMatchesTheLogSoftmaxForm() {
		int rows = 2;
		int size = 3;
		PackedCollection input = pack(0.3, -1.2, 2.0, 0.7, 1.1, -0.4).reshape(shape(rows, size));
		PackedCollection gradient = pack(0.5, -1.0, 0.25, 2.0, 0.0, -0.75).reshape(shape(rows, size));
		CollectionProducer in = cp(input);

		CollectionProducer delta = softmax(traverse(1, in)).delta(in, ReduceAxis.OUT, cp(gradient));
		Assert.assertFalse("the backward pass of softmax selects the maximum",
				((Process<?, ?>) delta).all().anyMatch(IndexOfExtremumComputation.class::isInstance));

		double[] actual = delta.evaluate().toArray();
		double[] logForm = logSoftmax(in).exp().delta(in, ReduceAxis.OUT, cp(gradient)).evaluate().toArray();
		double[] p = softmax(traverse(1, in)).evaluate().toArray();
		double[] g = gradient.toArray();

		for (int r = 0; r < rows; r++) {
			double weighted = 0.0;
			for (int j = 0; j < size; j++) weighted += p[r * size + j] * g[r * size + j];

			for (int j = 0; j < size; j++) {
				int i = r * size + j;
				Assert.assertEquals("gradient " + i, p[i] * (g[i] - weighted), actual[i], 1e-5);
				Assert.assertEquals("log-softmax form gradient " + i, actual[i], logForm[i], 1e-5);
			}
		}
	}

	/**
	 * The gradient is {@code p * (g - sum(p * g))} also where several elements share the maximum, at
	 * which the maximum itself has no single derivative.
	 */
	@Test(timeout = 60000)
	public void gradientWithTiedMaximum() {
		CollectionProducer in = cp(pack(2.0, -1.0, 2.0).reshape(shape(1, 3)));
		PackedCollection gradient = pack(0.5, -1.0, 0.25).reshape(shape(1, 3));

		double[] actual = softmax(traverse(1, in)).delta(in, ReduceAxis.OUT, cp(gradient)).evaluate().toArray();
		double low = Math.exp(-3.0) / (2.0 + Math.exp(-3.0));
		double high = (1.0 - low) / 2.0;
		double weighted = high * 0.75 - low;
		assertValues(new double[] { high * (0.5 - weighted), low * (-1.0 - weighted), high * (0.25 - weighted) },
				actual, 1e-5);
	}

	/**
	 * Holding the subtracted maximum constant leaves the gradient exactly as it is when the shift is
	 * differentiated: the gradient of the softmax of logits shifted by their unstopped row maximum,
	 * which does select the largest element in its backward graph, has the same values.
	 */
	@Test(timeout = 60000)
	public void stoppedMaximumLeavesTheGradientUnchanged() {
		int rows = 2;
		int size = 3;
		PackedCollection input = pack(0.3, -1.2, 2.0, 0.7, 1.1, -0.4).reshape(shape(rows, size));
		PackedCollection gradient = pack(0.5, -1.0, 0.25, 2.0, 0.0, -0.75).reshape(shape(rows, size));
		CollectionProducer in = cp(input);

		CollectionProducer shifted = traverse(1, in).traverse()
				.subtract(traverse(1, in).max().expand(size)).reshape(shape(rows, size));
		CollectionProducer throughMax = quotient(shifted).delta(in, ReduceAxis.OUT, cp(gradient));
		Assert.assertTrue("the unstopped shift is differentiated through the maximum",
				((Process<?, ?>) throughMax).all().anyMatch(IndexOfExtremumComputation.class::isInstance));

		double[] stopped = softmax(traverse(1, in)).delta(in, ReduceAxis.OUT, cp(gradient))
				.evaluate().toArray();
		assertValues(stopped, throughMax.evaluate().toArray(), 1e-5);
	}

	/**
	 * The softmax formula {@code exp(x) / sum(exp(x))} of each row as it is written, with no
	 * maximum subtracted, for comparison with the framework's computation.
	 *
	 * @param rows the logits, a matrix
	 * @return the quotient, in the shape of the logits
	 */
	private CollectionProducer quotient(CollectionProducer rows) {
		CollectionProducer e = traverse(1, rows.each().exp().reshape(shape(rows)));
		return e.divide(e.sum().expand(shape(rows).length(1)));
	}

	/**
	 * Counts the distinct computations of a type in a graph; a computation read by several others
	 * is counted once.
	 *
	 * @param graph the graph
	 * @param type  the type of computation to count
	 * @return the number of distinct computations of that type
	 */
	private static long count(Process<?, ?> graph, Class<?> type) {
		return graph.all().filter(type::isInstance).distinct().count();
	}

	/**
	 * Asserts that every value is finite and matches the expected value.
	 *
	 * @param expected  the expected values
	 * @param actual    the actual values
	 * @param tolerance the largest difference allowed
	 */
	private static void assertValues(double[] expected, double[] actual, double tolerance) {
		Assert.assertEquals(expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			Assert.assertTrue("value " + i + " is not finite: " + actual[i], Double.isFinite(actual[i]));
			Assert.assertEquals("value " + i, expected[i], actual[i], tolerance);
		}
	}
}
