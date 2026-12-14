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

package org.almostrealism.collect.test;

import io.almostrealism.collect.DefaultCollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.ShapeFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the behavior of the {@link ShapeFeatures} shape-padding and shape-extraction
 * operations as seen from every level of the {@code Features} hierarchy.
 *
 * <p>Each test evaluates the operation twice: through a bare {@link ShapeFeatures}
 * implementation, which reaches the declarations on {@link ShapeFeatures} itself, and
 * through this test class, which reaches them via {@code CollectionFeatures}. Both
 * must produce exactly the same {@link TraversalPolicy}, including its traversal
 * axis, and that policy must have the expected dimensions.</p>
 */
public class ShapeFeaturesPaddingTests extends TestSuiteBase {

	/** A mixin instance that implements nothing but {@link ShapeFeatures}. */
	private static final ShapeFeatures BARE = new ShapeFeatures() { };

	/**
	 * Asserts that the policy produced through the bare mixin and the policy produced
	 * through {@code CollectionFeatures} are identical and have the expected extent.
	 *
	 * @param operation a description of the operation, used in failure messages
	 * @param expected  the expected extent of both policies
	 * @param bare      the policy produced through the bare {@link ShapeFeatures}
	 * @param full      the policy produced through {@code CollectionFeatures}
	 */
	private static void assertPolicy(String operation, int[] expected,
									 TraversalPolicy bare, TraversalPolicy full) {
		Assert.assertArrayEquals(operation + " via ShapeFeatures", expected, bare.extent());
		Assert.assertArrayEquals(operation + " via CollectionFeatures", expected, full.extent());
		Assert.assertEquals(operation + " traversal axis", bare.getTraversalAxis(), full.getTraversalAxis());
		Assert.assertEquals(operation + " must agree across the hierarchy", bare, full);
	}

	/** Padding to a target prepends dimensions of length 1 until the target is reached. */
	@Test(timeout = 10000)
	public void padToTargetPrepends() {
		assertPolicy("padDimensions([5], 3)", new int[] {1, 1, 5},
				BARE.padDimensions(new TraversalPolicy(5), 3),
				padDimensions(new TraversalPolicy(5), 3));
		assertPolicy("padDimensions([3, 4], 4)", new int[] {1, 1, 3, 4},
				BARE.padDimensions(new TraversalPolicy(3, 4), 4),
				padDimensions(new TraversalPolicy(3, 4), 4));
	}

	/** A shape that already has at least the target number of dimensions is returned unchanged. */
	@Test(timeout = 10000)
	public void padLeavesShapeAtOrAboveTargetUnchanged() {
		assertPolicy("padDimensions([2, 3], 2)", new int[] {2, 3},
				BARE.padDimensions(new TraversalPolicy(2, 3), 2),
				padDimensions(new TraversalPolicy(2, 3), 2));
		assertPolicy("padDimensions([2, 3, 4], 2)", new int[] {2, 3, 4},
				BARE.padDimensions(new TraversalPolicy(2, 3, 4), 2),
				padDimensions(new TraversalPolicy(2, 3, 4), 2));
	}

	/** A shape with fewer than {@code min} dimensions is not padded at all. */
	@Test(timeout = 10000)
	public void padRespectsMinimumDimensions() {
		assertPolicy("padDimensions([5], 2, 4)", new int[] {5},
				BARE.padDimensions(new TraversalPolicy(5), 2, 4),
				padDimensions(new TraversalPolicy(5), 2, 4));
		assertPolicy("padDimensions([3, 4], 2, 4)", new int[] {1, 1, 3, 4},
				BARE.padDimensions(new TraversalPolicy(3, 4), 2, 4),
				padDimensions(new TraversalPolicy(3, 4), 2, 4));
	}

	/** The {@code post} flag selects between appending and prepending the new dimensions. */
	@Test(timeout = 10000)
	public void padDirection() {
		assertPolicy("padDimensions([3, 4], 1, 4, true)", new int[] {3, 4, 1, 1},
				BARE.padDimensions(new TraversalPolicy(3, 4), 1, 4, true),
				padDimensions(new TraversalPolicy(3, 4), 1, 4, true));
		assertPolicy("padDimensions([3, 4], 1, 4, false)", new int[] {1, 1, 3, 4},
				BARE.padDimensions(new TraversalPolicy(3, 4), 1, 4, false),
				padDimensions(new TraversalPolicy(3, 4), 1, 4, false));
	}

	/**
	 * Padding keeps the traversal axis on the same original dimension: prepending two
	 * dimensions moves axis 1 to axis 3, while appending leaves it at axis 1.
	 */
	@Test(timeout = 10000)
	public void padPreservesTraversalSemantics() {
		TraversalPolicy traversed = new TraversalPolicy(3, 4).traverse(1);

		TraversalPolicy front = BARE.padDimensions(traversed, 1, 4, false);
		assertPolicy("padDimensions([3, 4] traverse(1), 1, 4, false)", new int[] {1, 1, 3, 4},
				front, padDimensions(traversed, 1, 4, false));
		Assert.assertEquals("prepending shifts the traversal axis", 3, front.getTraversalAxis());

		TraversalPolicy back = BARE.padDimensions(traversed, 1, 4, true);
		assertPolicy("padDimensions([3, 4] traverse(1), 1, 4, true)", new int[] {3, 4, 1, 1},
				back, padDimensions(traversed, 1, 4, true));
		Assert.assertEquals("appending keeps the traversal axis", 1, back.getTraversalAxis());
	}

	/** An expression that carries a shape reports that shape. */
	@Test(timeout = 10000)
	public void shapeOfShapedExpression() {
		TraversableExpression<?> shaped = DefaultCollectionExpression.create(
				new TraversalPolicy(2, 3), index -> index);
		assertPolicy("shape(shaped expression)", new int[] {2, 3},
				BARE.shape(shaped), shape(shaped));
	}

	/** An expression without a shape falls back to a single-element shape. */
	@Test(timeout = 10000)
	public void shapeOfShapelessExpression() {
		TraversableExpression<?> shapeless = index -> null;
		assertPolicy("shape(shapeless expression)", new int[] {1},
				BARE.shape(shapeless), shape(shapeless));
	}
}
