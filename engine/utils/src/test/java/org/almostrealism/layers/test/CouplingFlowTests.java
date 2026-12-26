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

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.ConvolutionWeights;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.UnaryOperator;

/**
 * Tests of {@link org.almostrealism.layers.CouplingFlowFeatures}: a hand-checked coupling,
 * and numerical invertibility of mean-only and scaling couplings, of the channel flip, and of a
 * whole flow of couplings conditioned by gated residual stacks.
 */
public class CouplingFlowTests extends TestSuiteBase implements LayerFeatures {

	/** Channels of the coupled signal. */
	private static final int CHANNELS = 6;

	/** Hidden channels of the coupling networks. */
	private static final int HIDDEN = 4;

	/** Length of the signal. */
	private static final int LENGTH = 9;

	/** A mean-only coupling whose network doubles {@code x0} adds {@code 2 * x0} to {@code x1}. */
	@Test(timeout = 60000)
	public void meanOnlyHandChecked() {
		PackedCollection x = pack(1, 2, 10, 20).reshape(1, 2, 2);
		PackedCollection forward = affineCoupling(cp(x), x0 -> x0.multiply(2.0), false).evaluate();
		Assert.assertArrayEquals(new double[] {1, 2, 12, 24}, forward.doubleStream().toArray(), 1e-6);

		PackedCollection back = affineCoupling(cp(forward), x0 -> x0.multiply(2.0), true).evaluate();
		Assert.assertArrayEquals(x.doubleStream().toArray(), back.doubleStream().toArray(), 1e-6);
	}

	/** A scaling coupling computes {@code m + x1 * exp(logs)}: checked by hand. */
	@Test(timeout = 60000)
	public void scalingHandChecked() {
		PackedCollection x = pack(1, 3).reshape(1, 2, 1);
		// stats = [m, logs] = [x0, x0 - 1] = [1, 0] -> x1' = 1 + 3 * exp(0) = 4
		UnaryOperator<CollectionProducer> network = x0 -> concat(1, x0, x0.subtract(c(1.0)));
		PackedCollection forward = affineCoupling(cp(x), network, false).evaluate();
		Assert.assertArrayEquals(new double[] {1, 4}, forward.doubleStream().toArray(), 1e-6);
	}

	/**
	 * A coupling rejects an odd channel count, and a network whose statistics have neither
	 * half nor all of the channels.
	 */
	@Test(timeout = 60000)
	public void rejectsInvalidShapes() {
		PackedCollection odd = pack(1, 2, 3).reshape(1, 3, 1);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> affineCoupling(cp(odd), x0 -> x0, false));

		PackedCollection x = pack(1, 2, 3, 4, 5, 6, 7, 8).reshape(1, 4, 2);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> affineCoupling(cp(x), x0 -> concat(1, x0, x0, x0), false));
	}

	/** The channel flip reverses the channels and is its own inverse. */
	@Test(timeout = 60000)
	public void flipIsInvolution() {
		PackedCollection x = new PackedCollection(shape(1, CHANNELS, LENGTH)).randnFill(new Random(2));
		PackedCollection twice = flipChannels(flipChannels(cp(x))).evaluate();
		Assert.assertArrayEquals(x.doubleStream().toArray(), twice.doubleStream().toArray(), 0.0);

		PackedCollection once = flipChannels(cp(x)).evaluate();
		assertEquals(x.toDouble((CHANNELS - 1) * LENGTH + 3), once.toDouble(3));
	}

	/** A mean-only coupling with a gated-stack network is inverted to rounding error. */
	@Test(timeout = 180000)
	public void meanOnlyCouplingInverts() {
		assertInverts(new Random(5), false);
	}

	/** A scaling coupling with a gated-stack network is inverted to rounding error. */
	@Test(timeout = 180000)
	public void scalingCouplingInverts() {
		assertInverts(new Random(7), true);
	}

	/**
	 * A flow of three couplings separated by channel flips, evaluated forward and then in
	 * reverse (reverse coupling order, each coupling inverted), recovers its input.
	 */
	@Test(timeout = 300000)
	public void flowInverts() {
		Random random = new Random(11);
		PackedCollection x = new PackedCollection(shape(1, CHANNELS, LENGTH)).randnFill(random);
		int flows = 3;
		List<UnaryOperator<CollectionProducer>> networks = new ArrayList<>();
		for (int i = 0; i < flows; i++) networks.add(network(random, false));

		CollectionProducer z = cp(x);
		for (int i = 0; i < flows; i++) {
			z = flipChannels(affineCoupling(z, networks.get(i), false));
		}

		PackedCollection latent = z.evaluate();
		Assert.assertTrue("the flow must change its input",
				maxDifference(x, latent) > 1e-2);

		CollectionProducer y = cp(latent);
		for (int i = flows - 1; i >= 0; i--) {
			y = affineCoupling(flipChannels(y), networks.get(i), true);
		}

		PackedCollection recovered = y.evaluate();
		Assert.assertTrue("flow inverse error " + maxDifference(x, recovered),
				maxDifference(x, recovered) < 1e-4);
	}

	/**
	 * Applies one coupling and its inverse and checks the input is recovered and was changed.
	 *
	 * @param random  the weight source
	 * @param scaling whether the coupling scales as well as shifts
	 */
	private void assertInverts(Random random, boolean scaling) {
		PackedCollection x = new PackedCollection(shape(1, CHANNELS, LENGTH)).randnFill(random);
		UnaryOperator<CollectionProducer> network = network(random, scaling);

		PackedCollection forward = affineCoupling(cp(x), network, false).evaluate();
		Assert.assertTrue("the coupling must change x1", maxDifference(x, forward) > 1e-2);
		for (int i = 0; i < CHANNELS / 2 * LENGTH; i++) {
			assertEquals(x.toDouble(i), forward.toDouble(i));
		}

		PackedCollection back = affineCoupling(cp(forward), network, true).evaluate();
		Assert.assertTrue("coupling inverse error " + maxDifference(x, back), maxDifference(x, back) < 1e-5);
	}

	/**
	 * A coupling network: pointwise projection, a two-layer gated residual stack, and a
	 * pointwise projection to the statistics.
	 *
	 * @param random  the weight source
	 * @param scaling whether to produce both shift and log-scale
	 * @return the network
	 */
	private UnaryOperator<CollectionProducer> network(Random random, boolean scaling) {
		int half = CHANNELS / 2;
		ConvolutionWeights pre = weights(random, HIDDEN, half, 1, 1.0);
		ConvolutionWeights[] in = {weights(random, 2 * HIDDEN, HIDDEN, 3, 1.0),
				weights(random, 2 * HIDDEN, HIDDEN, 3, 1.0)};
		ConvolutionWeights[] rs = {weights(random, 2 * HIDDEN, HIDDEN, 1, 1.0),
				weights(random, HIDDEN, HIDDEN, 1, 1.0)};
		ConvolutionWeights post = weights(random, scaling ? CHANNELS : half, HIDDEN, 1, 0.3);
		return x0 -> sameConvolution1d(
				gatedResidualStack(sameConvolution1d(x0, pre, 1), null, in, rs, null, 2), post, 1);
	}

	/**
	 * Random convolution parameters.
	 *
	 * @param random the source
	 * @param out    output channels
	 * @param in     input channels
	 * @param kernel kernel size
	 * @param gain   scale of the filters
	 * @return the parameters
	 */
	private ConvolutionWeights weights(Random random, int out, int in, int kernel, double gain) {
		PackedCollection w = new PackedCollection(shape(out, in, kernel)).randnFill(random);
		PackedCollection scaled = cp(w).multiply(gain / Math.sqrt(in * kernel)).evaluate();
		return new ConvolutionWeights(scaled, new PackedCollection(shape(out)).randnFill(random));
	}

	/**
	 * Largest absolute element difference.
	 *
	 * @param a first
	 * @param b second
	 * @return the difference
	 */
	private static double maxDifference(PackedCollection a, PackedCollection b) {
		double[] x = a.doubleStream().toArray();
		double[] y = b.doubleStream().toArray();
		double max = 0;
		for (int i = 0; i < x.length; i++) max = Math.max(max, Math.abs(x[i] - y[i]));
		return max;
	}
}
