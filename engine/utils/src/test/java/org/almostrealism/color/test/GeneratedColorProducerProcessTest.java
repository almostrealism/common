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

package org.almostrealism.color.test;

import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.computations.ProducerWithRankAdapter;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.computations.GeneratedColorProducer;
import org.almostrealism.util.IsolateEveryChildStrategy;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;

/**
 * Verifies that a {@link GeneratedColorProducer} is a transparent {@link Process}: it survives
 * {@link Process#generate(java.util.List)}, {@link Process#isolate()} and optimization, keeps
 * its generator, and evaluates to the same value as the unoptimized producer.
 *
 * <p>Before this, {@code generate} was inherited from a computation interface that throws, and
 * {@code isolate} returned a wrapper that a parent cannot read back as a producer.</p>
 */
public class GeneratedColorProducerProcessTest extends TestSuiteBase {

	/** The generator recorded with every color producer under test. */
	private static final String GENERATOR = "generator";

	/** The left operand of the wrapped color. */
	private final PackedCollection left = pack(0.5, 0.25, 1.0);

	/** The right operand of the wrapped color. */
	private final PackedCollection right = pack(0.4, 0.8, 0.2);

	/**
	 * Creates a color producer wrapping {@code (left + right) * right}.
	 *
	 * @return the color producer
	 */
	private GeneratedColorProducer<String> color() {
		CollectionProducer sum = cp(left).add(cp(right));
		return GeneratedColorProducer.fromProducer(GENERATOR, sum.multiply(cp(right)));
	}

	/**
	 * Asserts that the result is {@code (left + right) * right}.
	 *
	 * @param result the evaluated color
	 */
	private void assertColor(PackedCollection result) {
		for (int i = 0; i < 3; i++) {
			assertEquals((left.toDouble(i) + right.toDouble(i)) * right.toDouble(i), result.toDouble(i));
		}
	}

	/** Regenerating with the presented children keeps the generator and the value. */
	@Test(timeout = 60000)
	public void generateRoundTripKeepsGeneratorAndValue() {
		GeneratedColorProducer<String> color = color();
		assertColor(color.evaluateExplicit());

		Process<?, ?> generated = color.generate(new ArrayList<>(color.getChildren()));
		Assert.assertTrue(generated instanceof GeneratedColorProducer);
		Assert.assertEquals(GENERATOR, ((GeneratedColorProducer<?>) generated).getGenerator());
		assertColor(((Producer<PackedCollection>) generated).evaluateExplicit());
	}

	/** Isolation yields a producer that keeps the generator and the value. */
	@Test(timeout = 60000)
	public void isolateYieldsProducer() {
		GeneratedColorProducer<String> color = color();

		Process<?, ?> isolated = color.isolate();
		Assert.assertTrue(isolated instanceof GeneratedColorProducer);
		Assert.assertEquals(GENERATOR, ((GeneratedColorProducer<?>) isolated).getGenerator());
		assertColor(((Producer<PackedCollection>) isolated).evaluateExplicit());
	}

	/**
	 * Bulk isolation of the color producer's children regenerates it around isolated children,
	 * and full optimization of a graph that consumes it succeeds, both without changing the
	 * value.
	 */
	@Test(timeout = 60000)
	public void optimizationKeepsValue() {
		GeneratedColorProducer<String> color = color();
		Process<Process<?, ?>, Evaluable<? extends PackedCollection>> parent = color;

		Process<Process<?, ?>, Evaluable<? extends PackedCollection>> generated =
				new IsolateEveryChildStrategy().isolateChildren(parent);
		Assert.assertTrue(generated instanceof GeneratedColorProducer);
		assertColor(((Producer<PackedCollection>) generated).evaluateExplicit());

		CollectionProducer consumer = cp(left).multiply(0.0).add(color());
		assertColor(consumer.evaluate());
	}

	/**
	 * Optimizing a color producer whose wrapped producer is a leaf {@link Process} (a ranked
	 * producer, which reports no children but optimizes its own wrapped producer) descends into
	 * that leaf: it carries the ranked producer through, keeps the generator, and evaluates to the
	 * same value. The inherited optimizer short-circuits on the empty child list and would leave the
	 * leaf's wrapped producer unoptimized, so this exercises the wrapper's own optimization.
	 */
	@Test(timeout = 60000)
	public void optimizeDescendsIntoLeafProcessProducer() {
		CollectionProducer sum = cp(left).add(cp(right));
		ProducerWithRankAdapter<PackedCollection> ranked =
				new ProducerWithRankAdapter<>(sum.multiply(cp(right)), c(1.0));
		GeneratedColorProducer<String> color = GeneratedColorProducer.fromProducer(GENERATOR, ranked);
		Assert.assertTrue(color.getChildren().isEmpty());

		Process<?, ?> optimized = color.optimize(ProcessContext.base());
		Assert.assertNotSame(color, optimized);
		Assert.assertTrue(optimized instanceof GeneratedColorProducer);
		Assert.assertEquals(GENERATOR, ((GeneratedColorProducer<?>) optimized).getGenerator());
		Assert.assertTrue(((GeneratedColorProducer<?>) optimized).getProducer() instanceof ProducerWithRankAdapter);
		assertColor(((Producer<PackedCollection>) optimized).evaluateExplicit());
	}

	/**
	 * A color producer reads what its wrapped producer reads, whether or not the wrapped producer
	 * is a collection computation. A wrapped collection computation reads its operands and nothing
	 * unrelated. A wrapped producer that is not a computation exposes no inputs, so the color
	 * producer's own inputs are empty; it must still be presented as a value input, and as it
	 * cannot be inspected it is taken to read any target, rather than to read nothing.
	 */
	@Test(timeout = 60000)
	public void readsWhatTheWrappedProducerReads() {
		Producer<PackedCollection> leftValue = cp(left);
		Producer<PackedCollection> rightValue = cp(right);
		Producer<PackedCollection> unrelated = cp(pack(9.0, 9.0, 9.0));

		GeneratedColorProducer<String> computed = GeneratedColorProducer.fromProducer(GENERATOR,
				c(leftValue).add(rightValue));
		Assert.assertTrue(computed.mayRead(leftValue));
		Assert.assertTrue(computed.mayRead(rightValue));
		Assert.assertFalse(computed.mayRead(unrelated));

		Producer<PackedCollection> opaque = () -> args -> left;
		GeneratedColorProducer<String> wrapped = GeneratedColorProducer.fromProducer(GENERATOR, opaque);
		Assert.assertTrue(wrapped.getInputs().isEmpty());
		Assert.assertTrue(wrapped.valueInputs().anyMatch(in -> in == opaque));
		Assert.assertTrue(wrapped.mayRead(leftValue));
	}
}
