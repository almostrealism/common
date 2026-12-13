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

import io.almostrealism.collect.Algebraic;
import io.almostrealism.compute.Isolated;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessOptimizationStrategy;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionZerosComputation;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.util.IsolateEveryChildStrategy;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Verifies that a constant leaf (a zeros or a single value) is never isolated by the optimizer:
 * {@link Process#isolationPermitted(java.util.function.Supplier)} refuses it, so bulk isolation
 * through {@link ProcessOptimizationStrategy#generate(Process, Collection, boolean)} leaves it
 * inline while its siblings are isolated, and a direct
 * {@link CollectionZerosComputation#isolate()} still throws.
 *
 * <p>The graph under test has the shape of a ranked-choice selection: a comparison whose
 * default branch is a zeros. Before the constant-leaf rule, bulk isolation asked the zeros to
 * isolate itself, which throws.</p>
 */
public class ConstantLeafIsolationTest extends TestSuiteBase {

	/**
	 * Builds a selection of {@code branch} where {@code selector > 0} and zero elsewhere.
	 *
	 * @param selector the per-element selector
	 * @param branch   the value selected where the selector is positive
	 * @param zeros    the default branch
	 * @return the selection
	 */
	private CollectionProducer selection(PackedCollection selector, CollectionProducer branch,
										 CollectionProducer zeros) {
		return greaterThan(cp(selector), c(0.0), branch, zeros);
	}

	/** Constant leaves are refused by the isolation gate; a computed value is not. */
	@Test(timeout = 30000)
	public void constantLeavesAreNeverPermittedIsolation() {
		CollectionProducer zeros = zeros(shape(3));
		CollectionProducer constant = c(4.0);
		CollectionProducer computed = cp(pack(1.0, 2.0, 3.0)).multiply(2.0);

		Assert.assertTrue(((Process<?, ?>) zeros).isConstantLeaf());
		Assert.assertTrue(((Process<?, ?>) constant).isConstantLeaf());
		Assert.assertFalse(((Process<?, ?>) computed).isConstantLeaf());

		Assert.assertFalse(Process.isolationPermitted(zeros));
		Assert.assertFalse(Process.isolationPermitted(constant));
		Assert.assertTrue(Process.isolationPermitted(computed));
	}

	/**
	 * An explicit isolation target that matches every process still does not permit a
	 * constant leaf to be isolated.
	 */
	@Test(timeout = 30000)
	public void explicitTargetsDoNotPermitConstantLeafIsolation() {
		CollectionProducer zeros = zeros(shape(3));
		CollectionProducer computed = cp(pack(1.0, 2.0, 3.0)).multiply(2.0);

		Process.explicitIsolationTargets.add(p -> true);

		try {
			Assert.assertFalse(Process.isolationPermitted(zeros));
			Assert.assertTrue(Process.isolationPermitted(computed));
		} finally {
			Process.explicitIsolationTargets.clear();
		}
	}

	/**
	 * Bulk isolation of a selection whose default branch is a zeros succeeds, keeps the zeros
	 * inline as the same instance, isolates the computed branch, and leaves the value
	 * unchanged.
	 */
	@Test(timeout = 60000)
	public void bulkIsolationLeavesZerosInline() {
		PackedCollection selector = pack(1.0, -1.0, 1.0);
		PackedCollection values = pack(1.0, 2.0, 3.0);
		CollectionProducer branch = cp(values).multiply(2.0);

		CollectionProducer choice = selection(selector, branch, zeros(shape(3)));
		Process<Process<?, ?>, Evaluable<? extends PackedCollection>> parent =
				(Process<Process<?, ?>, Evaluable<? extends PackedCollection>>) choice;

		List<Process<?, ?>> constants = parent.getChildren().stream()
				.filter(Process::isConstantLeaf).collect(Collectors.toList());
		Assert.assertTrue("The selection must have a zero default branch", constants.stream()
				.anyMatch(c -> c instanceof Algebraic && ((Algebraic) c).isZero()));
		Process<Process<?, ?>, Evaluable<? extends PackedCollection>> generated =
				new IsolateEveryChildStrategy().isolateChildren(parent);

		List<Process<?, ?>> children = new ArrayList<>(generated.getChildren());
		log("Children after bulk isolation: " + children.stream()
				.map(c -> c.getClass().getSimpleName()).collect(Collectors.joining(", ")));

		for (Process<?, ?> constant : constants) {
			Assert.assertTrue("Every constant leaf must stay inline as the same instance",
					children.stream().anyMatch(c -> c == constant));
		}

		Assert.assertTrue("The computed siblings must have been isolated",
				children.stream().anyMatch(c -> c instanceof Isolated));

		PackedCollection expected = selection(selector, cp(values).multiply(2.0), zeros(shape(3))).evaluate();
		PackedCollection actual = ((Producer<PackedCollection>) generated).evaluate();
		assertEquals(2.0, expected.toDouble(0));
		assertEquals(0.0, expected.toDouble(1));
		assertEquals(6.0, expected.toDouble(2));
		for (int i = 0; i < 3; i++) {
			assertEquals(expected.toDouble(i), actual.toDouble(i));
		}
	}

	/**
	 * A {@link ReshapeProducer} that wraps a zeros delegates its isolation to that producer. Because
	 * the delegation is gated by {@link Process#isolationPermitted(java.util.function.Supplier)}, the
	 * zeros stays inline instead of being asked to isolate itself (which throws), so isolating the
	 * reshape succeeds and the reshaped result is still all zeros.
	 */
	@Test(timeout = 30000)
	public void reshapedZerosIsolationDoesNotThrow() {
		CollectionZerosComputation zeros = new CollectionZerosComputation(shape(3));
		ReshapeProducer reshaped = new ReshapeProducer(shape(1, 3), (Producer) zeros);

		Process<Process<?, ?>, Evaluable<? extends PackedCollection>> isolated = reshaped.isolate();
		Assert.assertNotNull(isolated);

		PackedCollection actual = ((Producer<PackedCollection>) reshaped).evaluate();
		for (int i = 0; i < 3; i++) {
			assertEquals(0.0, actual.toDouble(i));
		}
	}

	/** Calling {@code isolate()} directly on a zeros still throws. */
	@Test(timeout = 5000)
	public void directZerosIsolationStillThrows() {
		CollectionZerosComputation zeros = new CollectionZerosComputation(shape(3));

		try {
			zeros.isolate();
			Assert.fail("zeros.isolate() must throw; a zeros must never be isolated");
		} catch (UnsupportedOperationException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}
}
