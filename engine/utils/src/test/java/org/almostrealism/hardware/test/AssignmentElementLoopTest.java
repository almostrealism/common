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

package org.almostrealism.hardware.test;

import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.expression.Sum;
import io.almostrealism.kernel.DefaultKernelStructureContext;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests the form of the statements an {@link Assignment} generates when one kernel thread writes
 * several elements, as every thread of a single-threaded kernel does. Elements whose values are
 * small, or that are few, are unrolled into one statement each; many elements with large values
 * (see {@link ScopeSettings#isUnrolled}) are written by a single statement inside a loop over the
 * elements, so that the value expression is generated once rather than once per element. The
 * values written are the same either way.
 */
public class AssignmentElementLoopTest extends TestSuiteBase {

	/**
	 * Generates the scope of an assignment for a kernel with a single thread, which writes every
	 * element of the destination.
	 *
	 * @param assignment the assignment to generate the scope of
	 * @return the generated scope
	 */
	private Scope<Void> singleThreadScope(Assignment<PackedCollection> assignment) {
		MemoryDataArgumentMap arguments = MemoryDataArgumentMap.create(
				Hardware.getLocalHardware().getComputeContext(), null);
		KernelStructureContext context = new DefaultKernelStructureContext(1);
		assignment.prepareScope(arguments, context);
		return assignment.getScope(context);
	}

	/**
	 * Returns an assignment of the product of an {@code n x n} matrix and an {@code n}-element
	 * vector to an {@code n}-element destination, the shape of the feedback step of a delay
	 * network: each element's value is a sum of {@code n} terms.
	 *
	 * @param n the number of elements of the destination
	 * @return the assignment
	 */
	private Assignment<PackedCollection> matrixVectorAssignment(int n) {
		PackedCollection matrix = tensor(shape(n, n)).pack();
		PackedCollection vector = tensor(shape(n)).pack();
		PackedCollection destination = new PackedCollection(shape(n));
		return a(p(destination), matmul(p(matrix), p(vector)).reshape(shape(n)));
	}

	/**
	 * Many elements whose values are large, here the 64 rows of a 64 x 64 matrix-vector product,
	 * are written by one statement in a loop, rather than by one statement per element.
	 */
	@Test(timeout = 60000)
	public void manyLargeElementsAreWrittenInALoop() {
		int n = 64;
		assertTrue("Test assumes more elements than are always unrolled",
				n > ScopeSettings.maxUnrolledStatements);

		Scope<Void> scope = singleThreadScope(matrixVectorAssignment(n));

		assertTrue("No statement should be unrolled", scope.getStatements().isEmpty());
		assertEquals("The elements should be written by one loop", 1, scope.getChildren().size());

		Scope<Void> loop = scope.getChildren().get(0);
		assertTrue("The loop should only repeat its body", loop.getStatements().isEmpty());
		assertEquals(1, loop.getChildren().size());
		assertEquals("All " + n + " elements should be written by a single statement",
				1, loop.getChildren().get(0).getStatements().size());
		assertTrue("A loop is not a flat list of assignments", scope.collectAssignments() == null);
	}

	/**
	 * Up to {@link ScopeSettings#maxUnrolledStatements} elements are each written by a statement
	 * of their own, however large their values.
	 */
	@Test(timeout = 60000)
	public void fewElementsAreUnrolled() {
		int n = ScopeSettings.maxUnrolledStatements;

		Scope<Void> scope = singleThreadScope(matrixVectorAssignment(n));

		assertEquals(n, scope.getStatements().size());
		assertTrue("Unrolled elements need no loop", scope.getChildren().isEmpty());
		assertEquals(n, scope.collectAssignments().size());
	}

	/**
	 * Many elements whose values are small, here a copy of 128 elements, are each written by a
	 * statement of their own: unrolling them keeps the kernel small, and each index folds to a
	 * constant.
	 */
	@Test(timeout = 60000)
	public void manySmallElementsAreUnrolled() {
		int n = 128;
		PackedCollection source = tensor(shape(n)).pack();
		PackedCollection destination = new PackedCollection(shape(n));

		Scope<Void> scope = singleThreadScope(a(p(destination), p(source)));

		assertEquals(n, scope.getStatements().size());
		assertTrue("Unrolled elements need no loop", scope.getChildren().isEmpty());
	}

	/**
	 * When a kernel has several threads but fewer than the assignment has elements, each thread
	 * writes its share of the elements, and many large ones are still written in a loop: the 128
	 * rows of a 128 x 128 matrix-vector product split over two threads are 64 per thread.
	 */
	@Test(timeout = 60000)
	public void multiThreadLargeElementsAreWrittenInALoop() {
		int n = 128;
		PackedCollection matrix = tensor(shape(n, n)).pack();
		PackedCollection vector = tensor(shape(n)).pack();
		PackedCollection destination = new PackedCollection(shape(n));
		Assignment<PackedCollection> assignment = new Assignment<>(1,
				p(destination.traverseEach()),
				matmul(p(matrix), p(vector)).reshape(shape(n).traverseEach()));
		assertEquals("Test assumes one element per kernel index", n, assignment.getCountLong());

		MemoryDataArgumentMap arguments = MemoryDataArgumentMap.create(
				Hardware.getLocalHardware().getComputeContext(), null);
		KernelStructureContext context = new DefaultKernelStructureContext(2);
		assignment.prepareScope(arguments, context);
		Scope<Void> scope = assignment.getScope(context);

		assertTrue("No statement should be unrolled", scope.getStatements().isEmpty());
		assertEquals("The elements should be written by one loop", 1, scope.getChildren().size());
		assertEquals(1, scope.getChildren().get(0).getChildren().get(0).getStatements().size());
	}

	/**
	 * Up to {@link ScopeSettings#maxUnrolledStatements} elements are unrolled whatever their size,
	 * and beyond that only while the elements' values total at most
	 * {@link ScopeSettings#maxUnrolledNodes} nodes.
	 */
	@Test(timeout = 10000)
	public void unrolledBoundaries() {
		Expression<?> leaf = new IntegerConstant(1);
		assertEquals("Test assumes a constant is a single node", 1, leaf.countNodes());

		Expression<?>[] terms = new Expression<?>[ScopeSettings.maxUnrolledNodes];
		for (int i = 0; i < terms.length; i++) {
			terms[i] = new StaticReference<>(Double.class, "x" + i);
		}

		Expression<?> large = Sum.of(terms);
		assertTrue("Test assumes the sum exceeds the node budget",
				large.countNodes() > ScopeSettings.maxUnrolledNodes);

		assertTrue(ScopeSettings.isUnrolled(1, large));
		assertTrue(ScopeSettings.isUnrolled(ScopeSettings.maxUnrolledStatements, large));
		assertFalse(ScopeSettings.isUnrolled(ScopeSettings.maxUnrolledStatements + 1, large));

		assertTrue(ScopeSettings.isUnrolled(ScopeSettings.maxUnrolledNodes, leaf));
		assertFalse(ScopeSettings.isUnrolled(ScopeSettings.maxUnrolledNodes + 1, leaf));
		assertFalse("The product of count and size must not overflow",
				ScopeSettings.isUnrolled(Integer.MAX_VALUE, large));
	}

	/**
	 * An assignment written in a loop inside a compiled loop produces the values computed on the
	 * host: accumulating the rows of a 64 x 64 matrix-vector product, which are large enough to be
	 * written in a loop, a few times over gives that many multiples of the product.
	 */
	@Test(timeout = 120000)
	public void loopedElementsMatchHost() {
		int n = 64;
		int iterations = 3;

		PackedCollection matrix = tensor(shape(n, n)).pack();
		PackedCollection vector = tensor(shape(n)).pack();
		PackedCollection accumulator = new PackedCollection(shape(n));

		Assignment<PackedCollection> step = a(p(accumulator),
				cp(accumulator).add(matmul(p(matrix), p(vector)).reshape(shape(n))));
		lp(step, iterations).get().run();

		for (int i = 0; i < n; i++) {
			double product = 0.0;
			for (int j = 0; j < n; j++) {
				product += matrix.toDouble(i * n + j) * vector.toDouble(j);
			}

			assertEquals("element " + i, iterations * product, accumulator.toDouble(i),
					1e-4 * Math.max(1.0, Math.abs(iterations * product)));
		}
	}
}
