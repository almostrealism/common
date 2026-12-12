/*
 * Copyright 2025 Michael Murray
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

import io.almostrealism.code.ComputeContext;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DefaultCollectionEvaluable;
import org.almostrealism.collect.computations.SingleConstantComputation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.IntFunction;

/**
 * Test cases demonstrating usage patterns and behavior of {@link DefaultCollectionEvaluable}.
 * These tests show how DefaultCollectionEvaluable handles collection computation evaluation,
 * destination creation, post-processing, and integration with the hardware acceleration framework.
 *
 * @author Michael Murray
 */
public class DefaultCollectionEvaluableTest extends TestSuiteBase {

	/**
	 * Tests basic creation and configuration of a DefaultCollectionEvaluable.
	 * Demonstrates the essential constructor parameters and verifies proper initialization.
	 */
	@Test(timeout = 10000)
	public void basicCreation() {
		// Create a simple shape for testing
		TraversalPolicy shape = new TraversalPolicy(3, 2); // 3x2 matrix

		// Create a simple constant computation for testing
		SingleConstantComputation computation =
				new SingleConstantComputation(shape, 5.0);

		// Get compute context
		ComputeContext<MemoryData> context = Hardware.getLocalHardware()
				.getComputer().getContext(computation);

		// Create destination factory
		IntFunction<PackedCollection> destinationFactory =
				len -> new PackedCollection(shape);

		// Create post-processor
		BiFunction<MemoryData, Integer, PackedCollection> postprocessor =
				(data, offset) -> new PackedCollection(shape, 0, data, offset);

		// Create the evaluable
		DefaultCollectionEvaluable<PackedCollection> evaluable =
				new DefaultCollectionEvaluable<>(context, shape, computation,
						destinationFactory, postprocessor);

		assertNotNull("Evaluable should be created", evaluable);
	}

	/**
	 * Tests destination creation with the destination factory enabled.
	 * Demonstrates how the destination factory function is used when
	 * {@link DefaultCollectionEvaluable#enableDestinationFactory} is true.
	 */
	@Test(timeout = 10000)
	public void destinationCreationWithFactory() {
		// Ensure destination factory is enabled
		boolean originalFlag = DefaultCollectionEvaluable.enableDestinationFactory;
		DefaultCollectionEvaluable.enableDestinationFactory = true;

		try {
			TraversalPolicy shape = new TraversalPolicy(4, 3);
			SingleConstantComputation computation =
					new SingleConstantComputation(shape, 2.5);

			ComputeContext<MemoryData> context = Hardware.getLocalHardware()
					.getComputer().getContext(computation);

			// Create a destination factory that creates collections with specific characteristics
			IntFunction<PackedCollection> destinationFactory = len -> {
				PackedCollection result = new PackedCollection(shape);
				// Mark this as coming from the factory (for testing purposes)
				return result;
			};

			DefaultCollectionEvaluable<PackedCollection> evaluable =
					new DefaultCollectionEvaluable<>(context, shape, computation,
							destinationFactory, null);

			// Test destination creation
			Multiple<PackedCollection> destination = evaluable.createDestination(12);
			assertNotNull("Destination should be created", destination);
			assertEquals("Destination should have correct total size",
					shape.getTotalSize(), destination.get(0).getMemLength());
		} finally {
			// Restore original flag
			DefaultCollectionEvaluable.enableDestinationFactory = originalFlag;
		}
	}

	/**
	 * Tests destination creation with manual shape calculation.
	 * Demonstrates the fallback behavior when destination factory is disabled
	 * or when the factory function is null.
	 */
	@Test(timeout = 10000)
	public void destinationCreationManual() {
		// Disable destination factory for this test
		boolean originalFlag = DefaultCollectionEvaluable.enableDestinationFactory;
		DefaultCollectionEvaluable.enableDestinationFactory = false;

		try {
			TraversalPolicy shape = new TraversalPolicy(2, 5); // 2x5 matrix
			SingleConstantComputation computation =
					new SingleConstantComputation(shape, 1.0);

			ComputeContext<MemoryData> context = Hardware.getLocalHardware()
					.getComputer().getContext(computation);

			DefaultCollectionEvaluable<PackedCollection> evaluable =
					new DefaultCollectionEvaluable<>(context, shape, computation,
							null, null);

			// Test destination creation - should use manual calculation
			Multiple<PackedCollection> destination = evaluable.createDestination(10);
			assertNotNull("Destination should be created", destination);
			assertEquals("Destination should have correct size",
					10, destination.get(0).getMemLength());
		} finally {
			// Restore original flag
			DefaultCollectionEvaluable.enableDestinationFactory = originalFlag;
		}
	}

	/**
	 * Tests post-processing output with a custom post-processor function.
	 * Evaluates the computation and verifies that the result is exactly the
	 * collection the post-processor built over the output memory: the same
	 * instance, carrying the shape the post-processor chose rather than the
	 * evaluable's own shape, and holding the computed values.
	 */
	@Test(timeout = 10000)
	public void postProcessingWithCustomProcessor() {
		TraversalPolicy shape = new TraversalPolicy(3);
		TraversalPolicy processedShape = new TraversalPolicy(1, 3);
		SingleConstantComputation computation =
				new SingleConstantComputation(shape, 3.0);

		ComputeContext<MemoryData> context = Hardware.getLocalHardware()
				.getComputer().getContext(computation);

		AtomicReference<PackedCollection> processed = new AtomicReference<>();
		BiFunction<MemoryData, Integer, PackedCollection> postprocessor =
				(data, offset) -> {
					PackedCollection result = new PackedCollection(processedShape, 0, data, offset);
					processed.set(result);
					return result;
				};

		DefaultCollectionEvaluable<PackedCollection> evaluable =
				new DefaultCollectionEvaluable<>(context, shape, computation,
						null, postprocessor);

		PackedCollection result = evaluable.evaluate();

		assertNotNull("The post-processor must be applied to the output", processed.get());
		Assert.assertSame("The evaluation result must be the post-processor's output",
				processed.get(), result);
		Assert.assertEquals("The result must carry the post-processor's shape",
				processedShape, result.getShape());
		for (int i = 0; i < shape.getTotalSize(); i++) {
			assertEquals("Element " + i + " should hold the computed constant",
					3.0, result.toDouble(i), 0.0);
		}
	}

	/**
	 * Tests post-processing output with default behavior (null post-processor).
	 * Demonstrates the fallback to standard PackedCollection creation when
	 * no custom post-processor is provided.
	 */
	@Test(timeout = 10000)
	public void postProcessingDefault() {
		TraversalPolicy shape = new TraversalPolicy(2, 2);
		SingleConstantComputation computation =
				new SingleConstantComputation(shape, 7.5);

		ComputeContext<MemoryData> context = Hardware.getLocalHardware()
				.getComputer().getContext(computation);

		// No post-processor - should use default behavior
		DefaultCollectionEvaluable<PackedCollection> evaluable =
				new DefaultCollectionEvaluable<>(context, shape, computation,
						null, null);

		assertNotNull("Evaluable should be created with null post-processor", evaluable);
	}

	/**
	 * Tests integration with the computation evaluation pipeline.
	 * Demonstrates a complete evaluation cycle using DefaultCollectionEvaluable
	 * with a simple constant computation.
	 */
	@Test(timeout = 10000)
	public void integrationWithComputationPipeline() {
		TraversalPolicy shape = new TraversalPolicy(5);
		double constantValue = 42.0;

		// Create a computation that can be short-circuited for testing
		SingleConstantComputation computation =
				new SingleConstantComputation(shape, constantValue);

		ComputeContext<MemoryData> context = Hardware.getLocalHardware()
				.getComputer().getContext(computation);

		IntFunction<PackedCollection> destinationFactory =
				len -> new PackedCollection(shape);

		BiFunction<MemoryData, Integer, PackedCollection> postprocessor =
				(data, offset) -> new PackedCollection(shape, 0, data, offset);

		DefaultCollectionEvaluable<PackedCollection> evaluable =
				new DefaultCollectionEvaluable<>(context, shape, computation,
						destinationFactory, postprocessor);

		// Test that the evaluable is properly configured
		assertNotNull("Evaluable should be created", evaluable);
		assertTrue("Evaluable should be constant", evaluable.isConstant());

		// For constant computations, test short-circuit evaluation
		if (computation.getShortCircuit() != null) {
			Evaluable<PackedCollection> shortCircuit = computation.getShortCircuit();
			PackedCollection result = shortCircuit.evaluate();

			assertNotNull("Short-circuit result should not be null", result);
			assertEquals("Result should have correct length",
					shape.getTotalSize(), result.getMemLength());

			// Verify the constant value is preserved
			for (int i = 0; i < result.getMemLength(); i++) {
				assertEquals("Element " + i + " should have constant value",
						constantValue, result.valueAt(i), 0.001);
			}
		}
	}

	/**
	 * Tests shape handling for different collection dimensions.
	 * Demonstrates how DefaultCollectionEvaluable works with various
	 * TraversalPolicy configurations including vectors, matrices, and tensors.
	 */
	@Test(timeout = 10000)
	public void shapeHandling() {
		// Test with different dimensional shapes
		TraversalPolicy[] shapes = {
				new TraversalPolicy(10),           // 1D vector
				new TraversalPolicy(3, 4),         // 2D matrix
				new TraversalPolicy(2, 3, 4),      // 3D tensor
				new TraversalPolicy(2, 2, 2, 2)    // 4D tensor
		};

		for (int i = 0; i < shapes.length; i++) {
			TraversalPolicy shape = shapes[i];
			SingleConstantComputation computation =
					new SingleConstantComputation(shape, i + 1.0);

			ComputeContext<MemoryData> context = Hardware.getLocalHardware()
					.getComputer().getContext(computation);

			DefaultCollectionEvaluable<PackedCollection> evaluable =
					new DefaultCollectionEvaluable<>(context, shape, computation,
							PackedCollection::new, null);

			assertNotNull("Evaluable should be created for " + (i + 1) + "D shape", evaluable);

			// Test destination creation
			int totalSize = shape.getTotalSize();
			Multiple<PackedCollection> destination = evaluable.createDestination(totalSize);
			assertNotNull("Destination should be created for " + (i + 1) + "D shape", destination);
		}
	}

	/**
	 * Tests error handling and edge cases of destination creation.
	 * A negative length is rejected with an {@link IllegalArgumentException}, and an
	 * evaluable built without a destination factory falls back to creating a
	 * collection of its own shape for zero and single-element lengths, rather than
	 * failing on the missing factory.
	 */
	@Test(timeout = 10000)
	public void errorHandling() {
		TraversalPolicy shape = new TraversalPolicy(3);
		SingleConstantComputation computation =
				new SingleConstantComputation(shape, 1.0);

		ComputeContext<MemoryData> context = Hardware.getLocalHardware()
				.getComputer().getContext(computation);

		DefaultCollectionEvaluable<PackedCollection> evaluable =
				new DefaultCollectionEvaluable<>(context, shape, computation,
						null, null);

		IllegalArgumentException rejection =
				expectIllegalArgument(() -> evaluable.createDestination(-1));
		assertTrue("The rejection must name the invalid length",
				rejection.getMessage() != null && rejection.getMessage().contains("-1"));

		Multiple<PackedCollection> dest0 = evaluable.createDestination(0);
		assertNotNull("Zero-length destination should be created", dest0);
		assertEquals("Zero-length destination should have the evaluable's shape",
				shape.getTotalSize(), dest0.get(0).getMemLength());

		Multiple<PackedCollection> dest1 = evaluable.createDestination(1);
		assertNotNull("Single-element destination should be created", dest1);
		assertEquals("Single-element destination should have the evaluable's shape",
				shape.getTotalSize(), dest1.get(0).getMemLength());
	}

	// TODO(review): replace with org.junit.Assert.assertThrows if this module's JUnit is 4.13 or newer
	/**
	 * Runs the given action and returns the {@link IllegalArgumentException} it throws,
	 * failing the test when the action completes without throwing one.
	 *
	 * @param action the action expected to reject its input
	 * @return the exception the action threw
	 */
	private static IllegalArgumentException expectIllegalArgument(Runnable action) {
		try {
			action.run();
		} catch (IllegalArgumentException e) {
			return e;
		}

		throw new AssertionError("Expected an IllegalArgumentException");
	}
}