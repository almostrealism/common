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

package org.almostrealism.optimize;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryData;

import java.util.List;
import java.util.function.Function;

/**
 * Represents an input-output pair for supervised learning.
 * <p>
 * A {@code ValueTarget} encapsulates a single training example consisting of
 * an input tensor and its corresponding expected output (target/label).
 * These pairs are the fundamental unit of data for training neural networks.
 * </p>
 *
 * <h2>Components</h2>
 * <ul>
 *   <li><b>Input</b>: The data fed to the model (features, images, sequences, etc.)</li>
 *   <li><b>Expected Output</b>: The target value the model should predict</li>
 *   <li><b>Arguments</b>: Optional additional inputs (for multi-input models)</li>
 * </ul>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * // Create a simple input-output pair
 * PackedCollection input = loadImage();
 * PackedCollection label = oneHotEncode(classIndex);
 * ValueTarget<PackedCollection> sample = ValueTarget.of(input, label);
 *
 * // Access during training
 * PackedCollection x = sample.getInput();
 * PackedCollection y = sample.getExpectedOutput();
 *
 * // With additional arguments for multi-input models
 * ValueTarget<PackedCollection> multiInput = sample.withArguments(mask, positions);
 * }</pre>
 *
 * @param <T> the type of data stored (typically {@link PackedCollection})
 *
 * @see Dataset
 * @see ModelOptimizer
 *
 * @author Michael Murray
 */
public interface ValueTarget<T extends MemoryData> {
	/**
	 * Returns the input data for this training example.
	 *
	 * @return the input tensor
	 */
	PackedCollection getInput();

	/**
	 * Returns additional arguments for multi-input models.
	 * <p>
	 * Override this method to provide additional inputs beyond the main input,
	 * such as attention masks, positional encodings, or context vectors.
	 * </p>
	 *
	 * @return an array of additional input tensors; empty array by default
	 */
	default PackedCollection[] getArguments() {
		return new PackedCollection[0];
	}

	/**
	 * Returns the expected output (target) for this training example.
	 *
	 * @return the target tensor
	 */
	PackedCollection getExpectedOutput();

	/**
	 * Creates a new value target with additional arguments.
	 * <p>
	 * This is useful for models that require multiple inputs, allowing
	 * you to add auxiliary inputs while preserving the original input
	 * and expected output.
	 * </p>
	 *
	 * @param <V>  the type parameter for the new value target
	 * @param args the additional arguments to include
	 * @return a new value target with the specified arguments
	 */
	default <V extends PackedCollection> ValueTarget<V> withArguments(PackedCollection... args) {
		ValueTarget<T> original = this;

		return new ValueTarget<>() {
			@Override
			public PackedCollection getInput() {
				return original.getInput();
			}

			@Override
			public PackedCollection[] getArguments() {
				return args;
			}

			@Override
			public PackedCollection getExpectedOutput() {
				return original.getExpectedOutput();
			}
		};
	}

	/**
	 * Creates a value target from an input and expected output.
	 *
	 * @param <T>            the type of data
	 * @param input          the input tensor
	 * @param expectedOutput the target tensor
	 * @return a new value target wrapping the input-output pair
	 */
	static <T extends MemoryData> ValueTarget<T> of(PackedCollection input, PackedCollection expectedOutput) {
		return new ValueTarget<T>() {
			@Override
			public PackedCollection getInput() {
				return input;
			}

			@Override
			public PackedCollection getExpectedOutput() {
				return expectedOutput;
			}
		};
	}

	/**
	 * Stacks value targets into one batched value target. The input, the expected output and
	 * each {@link #getArguments() argument} of the result have the shape of the corresponding
	 * tensor of the first target with a leading dimension equal to the number of targets, and
	 * hold each target's data in order. Auxiliary arguments, such as masks or timesteps, are
	 * therefore batched alongside the input rather than discarded.
	 *
	 * @param <T>     the type of data in the value targets
	 * @param targets the value targets to stack; must be non-empty and agree in the shapes of
	 *                their tensors and in their number of arguments
	 * @return a value target whose input, expected output and arguments are the stacked tensors
	 * @throws IllegalArgumentException if {@code targets} is empty, or if any target's input,
	 *                                  expected output or arguments differ in number or shape
	 *                                  from those of the first target
	 */
	static <T extends PackedCollection> ValueTarget<PackedCollection> stack(List<ValueTarget<T>> targets) {
		if (targets.isEmpty()) {
			throw new IllegalArgumentException("Cannot stack an empty list of value targets");
		}

		int argumentCount = targets.get(0).getArguments().length;
		for (int i = 0; i < targets.size(); i++) {
			int n = targets.get(i).getArguments().length;
			if (n != argumentCount) {
				throw new IllegalArgumentException("Value target " + i + " has " + n +
						" arguments, but the first has " + argumentCount);
			}
		}

		requireMatchingShapes("input", targets, ValueTarget::getInput);
		requireMatchingShapes("expected output", targets, ValueTarget::getExpectedOutput);
		for (int a = 0; a < argumentCount; a++) {
			int index = a;
			requireMatchingShapes("argument " + a, targets, t -> t.getArguments()[index]);
		}

		PackedCollection input = stack(targets, ValueTarget::getInput);
		PackedCollection expected = stack(targets, ValueTarget::getExpectedOutput);
		PackedCollection[] arguments = new PackedCollection[argumentCount];
		for (int a = 0; a < argumentCount; a++) {
			int index = a;
			arguments[a] = stack(targets, t -> t.getArguments()[index]);
		}

		ValueTarget<PackedCollection> result = of(input, expected);
		return argumentCount == 0 ? result : result.withArguments(arguments);
	}

	/**
	 * Verifies that one tensor of each value target has the shape of the first target's tensor.
	 * This runs before any batched tensor is allocated, so a rejected batch leaves no memory behind.
	 *
	 * @param <T>     the type of data in the value targets
	 * @param name    the name of the tensor, used in the error message
	 * @param targets the value targets, which must be non-empty
	 * @param tensor  selects the tensor of a value target to check
	 * @throws IllegalArgumentException if a target's tensor differs in shape from the first one's;
	 *                                  tensors of equal size but different dimensions are rejected
	 *                                  because the batch would carry the first target's dimensions
	 */
	private static <T extends PackedCollection> void requireMatchingShapes(String name, List<ValueTarget<T>> targets,
																		   Function<ValueTarget<T>, PackedCollection> tensor) {
		TraversalPolicy item = tensor.apply(targets.get(0)).getShape();

		for (int i = 1; i < targets.size(); i++) {
			TraversalPolicy shape = tensor.apply(targets.get(i)).getShape();
			if (!shape.equalsIgnoreAxis(item)) {
				throw new IllegalArgumentException("The " + name + " of value target " + i + " has shape " +
						shape + ", which differs from the first one's shape " + item);
			}
		}
	}

	/**
	 * Stacks one tensor of each value target into a tensor with a leading dimension equal to the
	 * number of targets, holding each target's tensor in order. The shapes must already have been
	 * verified with {@link #requireMatchingShapes(String, List, Function)}.
	 *
	 * @param <T>     the type of data in the value targets
	 * @param targets the value targets, which must be non-empty
	 * @param tensor  selects the tensor of a value target to stack
	 * @return the stacked tensor
	 */
	private static <T extends PackedCollection> PackedCollection stack(List<ValueTarget<T>> targets,
																	   Function<ValueTarget<T>, PackedCollection> tensor) {
		TraversalPolicy item = tensor.apply(targets.get(0)).getShape();
		PackedCollection result = new PackedCollection(item.prependDimension(targets.size()).traverse(1));

		for (int i = 0; i < targets.size(); i++) {
			result.set(i, tensor.apply(targets.get(i)));
		}

		return result;
	}
}
