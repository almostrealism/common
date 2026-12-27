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

package org.almostrealism.util;

import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.ParameterUpdate;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * A {@link ParameterUpdate} that leaves every weight unchanged and instead records the gradient it
 * receives, which makes the analytic gradient of a model available for comparison against finite
 * differences (see {@link TestFeatures#centralDifferences}).
 *
 * <p>When the model wires each weight's update, one collection of that weight's shape is added to the
 * recorded gradients, in the order the model wires its layers. Each backward pass then copies the
 * weight's gradient into that same collection, overwriting what the previous pass recorded, so the
 * recorder always holds the gradients of the most recent pass rather than a history.</p>
 *
 * <pre>{@code
 * GradientRecorder recorder = new GradientRecorder();
 * Model model = new Model(shape, recorder);
 * model.add(layer);
 * CompiledModel compiled = model.compile(true, true);
 * compiled.forward(input);
 * compiled.backward(outputGradient);
 * double[] gradient = recorder.gradientOfSize(weight.getShape().getTotalSize());
 * }</pre>
 *
 * <p>A trainer that names each weight distinctly, as {@link org.almostrealism.model.TrajectoryModel}
 * does, is asked for a gradient by that name instead (see {@link #gradientOf(String)}).</p>
 *
 * @see ModelTestFeatures#gradientRecorder(List)
 */
public class GradientRecorder implements ParameterUpdate<PackedCollection>, CodeFeatures, Destroyable {

	/** The recorded gradients, one per weight, in the order the model wired their updates. */
	private final List<PackedCollection> gradients;

	/** The name each weight was wired with, in the order of {@link #gradients}. */
	private final List<String> names;

	/** Creates a recorder that holds the gradients it records itself. */
	public GradientRecorder() {
		this(new ArrayList<>());
	}

	/**
	 * Creates a recorder that adds the gradients it records to the given list. This is the recorder
	 * {@link ModelTestFeatures#gradientRecorder(List)} returns, for tests that read the gradients from
	 * that list in the order the model wired the weights; it is not public, so that a new caller holds
	 * no alias to the recorded gradients and asks {@link #gradientOfSize} for them instead.
	 *
	 * @param gradients the list receiving one gradient collection per weight
	 */
	GradientRecorder(List<PackedCollection> gradients) {
		this.gradients = gradients;
		this.names = new ArrayList<>();
	}

	/**
	 * Adds a collection of the weight's shape to the recorded gradients and returns the operation that
	 * copies the weight's gradient into it, leaving the weight unchanged.
	 *
	 * @param name     a human-readable label used in profiling and operation metadata
	 * @param weights  the weight the gradient is of, which is not updated
	 * @param gradient the gradient of the loss with respect to {@code weights}
	 * @return the operation that records the gradient
	 */
	@Override
	public Supplier<Runnable> apply(String name, Producer<PackedCollection> weights,
									Producer<PackedCollection> gradient) {
		PackedCollection buffer = new PackedCollection(shape(weights));
		gradients.add(buffer);
		names.add(name);
		return a(name + " (recorded gradient)", p(buffer.each()),
				c(gradient).reshape(buffer.getShape()).each());
	}

	/**
	 * Returns the gradient most recently recorded for the one weight with the given number of values,
	 * flattened, so that a backward pass can be compared with finite differences weight by weight. A
	 * model whose weights all differ in size identifies each of them this way, whatever order the
	 * model wired them in.
	 *
	 * @param size the number of values of the weight
	 * @return the weight's gradient, flattened
	 * @throws AssertionError unless exactly one recorded gradient has {@code size} values
	 */
	public double[] gradientOfSize(int size) {
		return only("weight of " + size + " values", gradients.stream()
				.filter(gradient -> gradient.getShape().getTotalSize() == size)
				.toList());
	}

	/**
	 * Returns the gradient most recently recorded for the one weight wired with the given name,
	 * flattened. A weight that is frozen is never wired, so it has no gradient to return.
	 *
	 * @param name the name the model gave {@link #apply} for the weight
	 * @return the weight's gradient, flattened
	 * @throws AssertionError unless exactly one weight was wired with {@code name}
	 */
	public double[] gradientOf(String name) {
		return only("weight named " + name, IntStream.range(0, names.size())
				.filter(i -> names.get(i).equals(name))
				.mapToObj(gradients::get)
				.toList());
	}

	/**
	 * Returns the name of every weight whose gradient is recorded, in the order the model wired them.
	 *
	 * @return the names, which a caller cannot modify
	 */
	public List<String> getNames() { return List.copyOf(names); }

	/**
	 * Returns the values of the only gradient that matches a description.
	 *
	 * @param description the weight that was asked for, used in the error message
	 * @param matches     the recorded gradients that match it
	 * @return the gradient, flattened
	 * @throws AssertionError unless there is exactly one match
	 */
	private static double[] only(String description, List<PackedCollection> matches) {
		if (matches.isEmpty()) {
			throw new AssertionError("no gradient was recorded for a " + description);
		} else if (matches.size() > 1) {
			throw new AssertionError(matches.size() + " gradients were recorded for a " + description
					+ ", so it does not identify the weight");
		}

		return matches.get(0).doubleStream().toArray();
	}

	/**
	 * Releases the recorded gradients. The model that was wired with this recorder must not run
	 * another backward pass.
	 */
	@Override
	public void destroy() {
		Try.runAll(gradients.stream().map(gradient -> (Runnable) gradient::destroy).toList());
	}
}
