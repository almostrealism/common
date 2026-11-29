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

package org.almostrealism.collect.computations.test;

import io.almostrealism.compute.Process;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.GradientFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionCustomGradientComputation;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Verifies {@link GradientFeatures#customGradient}: the result evaluates to exactly the values of
 * its forward producer, its output-reduced delta is taken through the source with the supplied
 * rule while its other deltas are those of the forward producer, and
 * {@link org.almostrealism.collect.AggregationFeatures#standardize standardization}, which carries
 * the closed form of its derivative this way, agrees with the graph it replaces in value and in
 * every {@link ReduceAxis mode} of differentiation.
 *
 * @author Michael Murray
 */
public class CustomGradientTests extends TestSuiteBase {
	/** A custom gradient evaluates to the values of its forward producer, unchanged. */
	@Test(timeout = 60000)
	public void valuesPassThrough() {
		PackedCollection x = new PackedCollection(shape(5)).randnFill();
		CollectionProducer in = cp(x);

		CollectionProducer custom = customGradient(in.pow(2.0), in, g -> g.multiply(2.0));
		Assert.assertTrue(custom instanceof CollectionCustomGradientComputation);
		assertEquals(in.pow(2.0).evaluate(), custom.evaluate());
	}

	/**
	 * The output-reduced delta is the supplied rule applied to the weight, even where the rule
	 * differs from the derivative of the forward producer, while the Jacobian and the
	 * input-reduced delta are those of the forward producer. The rule here is deliberately not
	 * the derivative, so that the path each delta takes is visible in its value.
	 */
	@Test(timeout = 60000)
	public void outputReducedDeltaFollowsTheRule() {
		int n = 4;
		PackedCollection x = new PackedCollection(shape(n)).randnFill();
		PackedCollection weight = new PackedCollection(shape(n)).randnFill();
		CollectionProducer in = cp(x);
		CollectionProducer custom = customGradient(in.pow(2.0), in, g -> g.multiply(5.0));

		assertEquals(cp(weight).multiply(5.0).evaluate(),
				custom.delta(in, ReduceAxis.OUT, cp(weight)).evaluate());
		assertEquals(in.pow(2.0).delta(in).evaluate(), custom.delta(in).evaluate());
		assertEquals(cp(x).multiply(cp(weight)).multiply(2.0).evaluate(),
				custom.delta(in, ReduceAxis.IN, cp(weight)).evaluate());
	}

	/**
	 * When the source depends on the target, the output-reduced delta continues from the source:
	 * {@code (3x)^2} with the true rule {@code g -> 2 (3x) g} has the derivative {@code 18 x}.
	 */
	@Test(timeout = 60000)
	public void outputReducedDeltaChainsThroughTheSource() {
		int n = 5;
		PackedCollection x = new PackedCollection(shape(n)).randnFill();
		PackedCollection weight = new PackedCollection(shape(n)).randnFill();
		CollectionProducer in = cp(x);
		CollectionProducer source = in.multiply(3.0);
		CollectionProducer custom = customGradient(source.pow(2.0), source, g -> g.multiply(source).multiply(2.0));

		assertEquals(cp(x).multiply(cp(weight)).multiply(18.0).evaluate(),
				custom.delta(in, ReduceAxis.OUT, cp(weight)).evaluate());
	}

	/**
	 * A custom gradient is regenerated over its children, as the optimizer regenerates it, with
	 * the shape of the regenerated forward producer and the same rule.
	 */
	@Test(timeout = 60000)
	public void regeneratedKeepsTheRule() {
		PackedCollection x = new PackedCollection(shape(2, 3)).randnFill();
		PackedCollection weight = new PackedCollection(shape(2, 3)).randnFill();
		CollectionProducer in = cp(x).traverse(1);

		CollectionCustomGradientComputation custom =
				new CollectionCustomGradientComputation(in.multiply(4.0), in, g -> g.multiply(4.0));
		CollectionProducerParallelProcess regenerated = custom.generate(new ArrayList<>(custom.getChildren()));

		Assert.assertEquals(custom.getShape(), regenerated.getShape());
		assertEquals(cp(x).multiply(4.0).evaluate(), regenerated.evaluate());
		assertEquals(cp(weight).multiply(4.0).evaluate(),
				regenerated.delta(in, ReduceAxis.OUT, cp(weight)).evaluate());
	}

	/**
	 * A custom gradient regenerated over a replaced forward child evaluates, and differentiates
	 * along every path other than the output-reduced one, by the replacement, while the
	 * output-reduced delta keeps the source and rule. The replacement here deliberately computes
	 * different values, so that which producer each result comes from is visible in its value.
	 */
	@Test(timeout = 60000)
	public void regeneratedOverAReplacedChild() {
		PackedCollection x = new PackedCollection(shape(2, 3)).randnFill();
		PackedCollection weight = new PackedCollection(shape(2, 3)).randnFill();
		CollectionProducer in = cp(x).traverse(1);

		CollectionCustomGradientComputation custom =
				new CollectionCustomGradientComputation(in.multiply(4.0), in, g -> g.multiply(4.0));
		List<Process<?, ?>> children = new ArrayList<>(custom.getChildren());
		children.set(1, (Process<?, ?>) in.multiply(6.0));
		CollectionProducerParallelProcess regenerated = custom.generate(children);

		Assert.assertNotSame(custom, regenerated);
		Assert.assertEquals(custom.getShape(), regenerated.getShape());
		assertEquals(cp(x).multiply(6.0).evaluate(), regenerated.evaluate());
		assertEquals(in.multiply(6.0).delta(in).evaluate(), regenerated.delta(in).evaluate());
		assertEquals(cp(weight).multiply(6.0).evaluate(),
				regenerated.delta(in, ReduceAxis.IN, cp(weight)).evaluate());
		assertEquals(cp(weight).multiply(4.0).evaluate(),
				regenerated.delta(in, ReduceAxis.OUT, cp(weight)).evaluate());
	}

	/**
	 * Standardization evaluates to the deviation from the mean divided by the standard
	 * deviation, item by item, as the graph of mean and variance it replaces does.
	 */
	@Test(timeout = 60000)
	public void standardizeMatchesItsGraph() {
		double eps = 1e-5;
		PackedCollection x = new PackedCollection(shape(3, 2, 8)).randnFill();
		CollectionProducer in = cp(x);

		assertEquals(in.subtractMean(2).divide(in.variance(2).add(c(eps)).sqrt()).evaluate(),
				in.standardize(2, eps).evaluate());
	}

	/**
	 * The closed-form output-reduced delta of standardization agrees with the delta the
	 * derivative rules produce from the graph of mean and variance, for several groups, a
	 * weight that varies by element, and a target that the input is computed from.
	 */
	@Test(timeout = 60000)
	public void standardizeDeltaMatchesItsGraph() {
		double eps = 1e-5;
		PackedCollection x = new PackedCollection(shape(3, 2, 8)).randnFill();
		PackedCollection weight = new PackedCollection(shape(3, 2, 8)).randnFill();
		CollectionProducer target = cp(x);
		CollectionProducer in = target.multiply(2.0).add(1.0);

		CollectionProducer graph = in.subtractMean(2).divide(in.variance(2).add(c(eps)).sqrt());
		assertEquals(graph.delta(target, ReduceAxis.OUT, cp(weight)).evaluate(),
				in.standardize(2, eps).delta(target, ReduceAxis.OUT, cp(weight)).evaluate());
		assertEquals(graph.delta(target, ReduceAxis.OUT).evaluate(),
				in.standardize(2, eps).delta(target, ReduceAxis.OUT).evaluate());
	}

	/**
	 * The Jacobian and the input-reduced delta of standardization are those of the graph of
	 * mean and variance it replaces.
	 */
	@Test(timeout = 60000)
	public void standardizeJacobianMatchesItsGraph() {
		double eps = 1e-5;
		PackedCollection x = new PackedCollection(shape(2, 6)).randnFill();
		PackedCollection tangent = new PackedCollection(shape(2, 6)).randnFill();
		CollectionProducer in = cp(x);

		CollectionProducer graph = in.subtractMean(1).divide(in.variance(1).add(c(eps)).sqrt());
		assertEquals(graph.delta(in).evaluate(), in.standardize(1, eps).delta(in).evaluate());
		assertEquals(graph.delta(in, ReduceAxis.IN, cp(tangent)).evaluate(),
				in.standardize(1, eps).delta(in, ReduceAxis.IN, cp(tangent)).evaluate());
	}
}
