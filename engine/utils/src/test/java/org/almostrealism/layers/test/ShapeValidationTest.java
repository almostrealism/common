/*
 * Copyright 2025 Michael Murray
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
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Unit tests for shape validation infrastructure in LayerFeatures.
 * These tests validate the behavior of {@link LayerFeatures#isShapeCompatible(TraversalPolicy, TraversalPolicy)}
 * and {@link LayerFeatures#validateFactorShape(String, TraversalPolicy, TraversalPolicy, Factor)}.
 *
 * @author Michael Murray
 */
public class ShapeValidationTest extends TestSuiteBase implements LayerFeatures {

	/**
	 * Test that identical shapes are compatible.
	 */
	@Test(timeout = 10000)
	public void testIdenticalShapesAreCompatible() {
		TraversalPolicy shape1 = shape(2, 3, 4);
		TraversalPolicy shape2 = shape(2, 3, 4);

		Assert.assertTrue("Identical shapes should be compatible",
				isShapeCompatible(shape1, shape2));
	}

	/**
	 * Test that shapes with different dimensions are incompatible.
	 */
	@Test(timeout = 10000)
	public void testDifferentDimensionsAreIncompatible() {
		TraversalPolicy shape1 = shape(2, 3);
		TraversalPolicy shape2 = shape(3, 2);

		// Same total size but different dimensions
		Assert.assertFalse("Transposed shapes should be incompatible",
				isShapeCompatible(shape1, shape2));
	}

	/**
	 * Test that shapes with different total sizes are incompatible.
	 */
	@Test(timeout = 10000)
	public void testDifferentSizesAreIncompatible() {
		TraversalPolicy shape1 = shape(2, 3);
		TraversalPolicy shape2 = shape(2, 4);

		Assert.assertFalse("Shapes with different sizes should be incompatible",
				isShapeCompatible(shape1, shape2));
	}

	/**
	 * Test that shapes with different traversal axes but same dimensions are compatible.
	 */
	@Test(timeout = 10000)
	public void testTraversalAxisIsIgnored() {
		TraversalPolicy shape1 = shape(2, 3, 4).traverse(1);
		TraversalPolicy shape2 = shape(2, 3, 4).traverse(2);

		Assert.assertTrue("Shapes differing only in traversal axis should be compatible",
				isShapeCompatible(shape1, shape2));
	}

	/**
	 * Test that validateFactorShape passes for a correct operator.
	 */
	@Test(timeout = 10000)
	public void testValidateFactorShape_correctShape() {
		TraversalPolicy inputShape = shape(1, 4);
		TraversalPolicy outputShape = shape(1, 4);

		// Identity operator - output shape matches input
		Factor<PackedCollection> identity = input -> input;

		// Should not throw
		validateFactorShape("identity_test", inputShape, outputShape, identity);
	}

	/**
	 * Test that validateFactorShape throws for mismatched shapes.
	 */
	@Test(timeout = 10000)
	public void testValidateFactorShape_mismatchedShape() {
		TraversalPolicy inputShape = shape(1, 4);
		TraversalPolicy outputShape = shape(1, 8);  // Wrong size

		// Identity operator - output shape won't match declared output
		Factor<PackedCollection> identity = input -> input;

		try {
			validateFactorShape("identity_test", inputShape, outputShape, identity);
			Assert.fail("Should have thrown IllegalArgumentException for mismatched shapes");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue("Error message should mention the layer name",
					e.getMessage().contains("identity_test"));
			Assert.assertTrue("Error message should mention the actual shape",
					e.getMessage().contains("(1, 4)"));
			Assert.assertTrue("Error message should mention the expected shape",
					e.getMessage().contains("(1, 8)"));
		}
	}

	/**
	 * Test that validateFactorShape works with reshape operators.
	 */
	@Test(timeout = 10000)
	public void testValidateFactorShape_withReshape() {
		TraversalPolicy inputShape = shape(2, 4);
		TraversalPolicy outputShape = shape(8);  // Flattened

		// Reshape operator
		Factor<PackedCollection> flatten = input -> reshape(outputShape, input);

		// Should not throw - shapes are compatible after reshape
		validateFactorShape("flatten_test", inputShape, outputShape, flatten);
	}

	/**
	 * Test that into() reshapes the source when the source and destination differ in shape but
	 * describe the same total number of elements. The copy must preserve element order, so a
	 * (2, 3) source produces a (3, 2) destination with identical flattened contents.
	 */
	@Test(timeout = 10000)
	public void testInto_equalSizeReshape() {
		PackedCollection in = new PackedCollection(shape(2, 3)).fill(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
		PackedCollection out = new PackedCollection(shape(3, 2)).fill(-1.0);

		// Equal total size, different shape: should reshape rather than throw
		into("test_reshape", cp(in), cp(out), false).get().run();

		double[] expected = in.toArray(0, 6);
		double[] actual = out.toArray(0, 6);
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], actual[i]);
		}
	}

	/**
	 * Test that into() still throws for a genuine total-size mismatch, where the source and
	 * destination describe a different number of elements.
	 */
	@Test(timeout = 10000)
	public void testInto_sizeMismatchThrows() {
		Producer<PackedCollection> in = cp(new PackedCollection(shape(1, 4)));
		Producer<PackedCollection> out = cp(new PackedCollection(shape(1, 8)));  // Twice the size

		try {
			into("test_mismatch", in, out, false);
			Assert.fail("Should have thrown for a genuine total-size mismatch");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue("Error message should identify a size mismatch",
					e.getMessage().contains("Size mismatch"));
			Assert.assertTrue("Error message should mention the operation name",
					e.getMessage().contains("test_mismatch"));
		}
	}

	/**
	 * Test that into() throws for a genuine total-size mismatch on the single-count copy path too
	 * (copy = true), not only on the assignment path. The size check is applied before the copy
	 * mode is selected, so a memory copy cannot silently copy a truncated source length.
	 */
	@Test(timeout = 10000)
	public void testInto_copyPathSizeMismatchThrows() {
		Producer<PackedCollection> in = cp(new PackedCollection(shape(1, 4)));
		Producer<PackedCollection> out = cp(new PackedCollection(shape(1, 8)));  // Twice the size

		try {
			into("test_copy_mismatch", in, out, true);
			Assert.fail("Should have thrown for a genuine total-size mismatch on the copy path");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue("Error message should identify a size mismatch",
					e.getMessage().contains("Size mismatch"));
			Assert.assertTrue("Error message should mention the operation name",
					e.getMessage().contains("test_copy_mismatch"));
		}
	}

	/**
	 * Test into() with matching shapes works in all modes.
	 */
	@Test(timeout = 10000)
	public void testInto_matchingShapes() {
		Producer<PackedCollection> in = cp(new PackedCollection(shape(1, 4)));
		Producer<PackedCollection> out = cp(new PackedCollection(shape(1, 4)));

		// Should never throw for matching shapes
		into("test_match", in, out, false);
	}

	/**
	 * Test isShapeCompatible with 1D shapes.
	 */
	@Test(timeout = 10000)
	public void testIsShapeCompatible_1D() {
		TraversalPolicy shape1 = shape(10);
		TraversalPolicy shape2 = shape(10);

		Assert.assertTrue("Same 1D shapes should be compatible",
				isShapeCompatible(shape1, shape2));
	}

	/**
	 * Test isShapeCompatible with different number of dimensions.
	 */
	@Test(timeout = 10000)
	public void testIsShapeCompatible_differentDimensionCount() {
		TraversalPolicy shape1 = shape(2, 3);
		TraversalPolicy shape2 = shape(6);

		// Same total size, different dimension count
		Assert.assertFalse("Shapes with different dimension counts should be incompatible",
				isShapeCompatible(shape1, shape2));
	}
}
