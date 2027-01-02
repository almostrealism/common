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
import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemoryRegionList;
import org.almostrealism.layers.ParameterUpdate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Adam (Adaptive Moment Estimation) optimizer for neural network training.
 * <p>
 * Adam combines the benefits of AdaGrad and RMSprop by maintaining both first moment
 * (mean of gradients) and second moment (uncentered variance) estimates. This provides
 * adaptive learning rates for each parameter.
 * </p>
 *
 * <h2>Algorithm</h2>
 * <p>
 * At each timestep t, Adam computes:
 * </p>
 * <pre>
 * m_t = beta1 * m_{t-1} + (1 - beta1) * g_t        (first moment estimate)
 * v_t = beta2 * v_{t-1} + (1 - beta2) * g_t^2     (second moment estimate)
 * m_hat = m_t / (1 - beta1^t)                     (bias correction)
 * v_hat = v_t / (1 - beta2^t)                     (bias correction)
 * theta_t = theta_{t-1} - lr * m_hat / (sqrt(v_hat) + eps)
 * </pre>
 *
 * <h2>Hyperparameters</h2>
 * <ul>
 *   <li><b>Learning rate (alpha)</b>: Step size for updates, typically 0.001</li>
 *   <li><b>Beta1</b>: Exponential decay rate for first moment, typically 0.9</li>
 *   <li><b>Beta2</b>: Exponential decay rate for second moment, typically 0.999</li>
 *   <li><b>Epsilon</b>: Small constant for numerical stability, 1e-7 (hardcoded)</li>
 * </ul>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * // Create Adam optimizer with default parameters
 * AdamOptimizer adam = new AdamOptimizer(0.001, 0.9, 0.999);
 *
 * // Create update operation for a weight matrix
 * Supplier<Runnable> updateOp = adam.apply(
 *     "layer1.weights",
 *     weightsProducer,
 *     gradientsProducer
 * );
 *
 * // During training, apply the update
 * updateOp.get().run();
 * }</pre>
 *
 * <h2>Implementation Notes</h2>
 * <ul>
 *   <li>Each parameter set maintains its own momentum and velocity accumulators</li>
 *   <li>The gradient is evaluated once per step into its own buffer, which both accumulators
 *       read, so an expensive gradient computation is neither repeated nor held twice</li>
 *   <li>Timestep counter is incremented automatically on each update</li>
 *   <li>Bias correction ensures stable updates in early training</li>
 * </ul>
 *
 * <h2>Ownership</h2>
 * <p>The optimizer allocates the step count, gradient buffer and moments of every set of
 * weights it is {@link #apply applied} to, and owns them: {@link #destroy()} releases all of
 * them. Whoever created the optimizer destroys it, after the operations it produced are no longer
 * run (once the model that uses it has been destroyed, for example). The weights and gradients
 * it updates belong to the caller and are never released by the optimizer.</p>
 *
 * <h2>Resuming</h2>
 * <p>Training that is to go on later exactly as if it had not stopped needs the {@link #getState
 * state} of every set of weights beside the weights themselves: copied out when training stops, and
 * copied into the state of an optimizer applied to the restored weights before it goes on.</p>
 *
 * @see LossProvider
 * @see ModelOptimizer
 * @see ParameterUpdate
 *
 * @author Michael Murray
 */
public class AdamOptimizer implements ParameterUpdate<PackedCollection>, Destroyable, CodeFeatures {
	/** The name in {@link #getState} of the number of steps taken. */
	public static final String STEPS = "steps";

	/** The name in {@link #getState} of the first moment estimates. */
	public static final String MOMENTUM = "momentum";

	/** The name in {@link #getState} of the second moment estimates. */
	public static final String VELOCITY = "velocity";

	/** Producer supplying the learning rate for each update step. */
	private final Producer<PackedCollection> learningRate;

	/** Producer supplying the first moment exponential decay rate. */
	private final Producer<PackedCollection> beta1;

	/** Producer supplying the second moment exponential decay rate. */
	private final Producer<PackedCollection> beta2;

	/**
	 * The step counts, gradient buffers and moments allocated by {@link #apply}, released by
	 * {@link #destroy()}.
	 */
	@Owned
	private List<PackedCollection> state = new ArrayList<>();

	/** The state {@link #getState} gives for each set of weights, one for each call of {@link #apply}. */
	private final List<WeightState> applied = new ArrayList<>();

	/**
	 * What is kept between steps for one set of weights.
	 *
	 * @param weights the memory of the weights
	 * @param values  the collections kept, by name
	 */
	private record WeightState(MemoryRegionList weights, Map<String, PackedCollection> values) { }

	/**
	 * Creates an Adam optimizer with the specified hyperparameters.
	 *
	 * @param learningRate the learning rate (alpha), typically 0.001
	 * @param beta1        exponential decay rate for first moment estimates, typically 0.9
	 * @param beta2        exponential decay rate for second moment estimates, typically 0.999
	 */
	public AdamOptimizer(double learningRate, double beta1, double beta2) {
		this(CollectionFeatures.getInstance().c(learningRate),
				CollectionFeatures.getInstance().c(beta1),
				CollectionFeatures.getInstance().c(beta2));
	}

	/**
	 * Creates an Adam optimizer with dynamic hyperparameters provided as producers.
	 * <p>
	 * This constructor allows learning rate scheduling by providing a producer
	 * that computes the learning rate at each step.
	 * </p>
	 *
	 * @param learningRate producer for the learning rate value
	 * @param beta1        producer for the first moment decay rate
	 * @param beta2        producer for the second moment decay rate
	 */
	public AdamOptimizer(Producer<PackedCollection> learningRate,
						 Producer<PackedCollection> beta1,
						 Producer<PackedCollection> beta2) {
		this.learningRate = learningRate;
		this.beta1 = beta1;
		this.beta2 = beta2;
	}

	/**
	 * Creates an update operation for the given parameters.
	 * <p>
	 * This method returns a supplier that, when invoked, produces a runnable
	 * that applies one Adam update step to the weights using the provided gradient.
	 * </p>
	 * <p>
	 * Internal state (momentum m, velocity v, timestep) is maintained across calls,
	 * enabling proper bias correction throughout training.
	 * </p>
	 *
	 * @param name     a descriptive name for the parameter (used in logging)
	 * @param weights  producer for the weight parameters to update
	 * @param gradient producer for the gradients with respect to weights
	 * @return a supplier that produces runnable update operations
	 */
	@Override
	public Supplier<Runnable> apply(String name,
									Producer<PackedCollection> weights,
									Producer<PackedCollection> gradient) {
		TraversalPolicy shape = shape(weights);

		PackedCollection c = new PackedCollection(1);
		PackedCollection g = new PackedCollection(shape.traverseEach());
		PackedCollection m = new PackedCollection(shape.traverseEach());
		PackedCollection v = new PackedCollection(shape.traverseEach());

		// The timestep and moments are read before they are first written, and not every
		// backend zero-initializes a new allocation; g is fully assigned before it is read
		c.clear();
		m.clear();
		v.clear();
		retain(c, g, m, v);

		Map<String, PackedCollection> values = new LinkedHashMap<>();
		values.put(STEPS, c);
		values.put(MOMENTUM, m);
		values.put(VELOCITY, v);
		applied.add(new WeightState(MemoryRegionList.providers(Process.asProcess(weights)), values));

		double eps = 1e-7; // Hardware.getLocalHardware().epsilon();

		OperationList ops = new OperationList();
		ops.add(a("increment", cp(c), cp(c).add(1)));

		// The gradient is evaluated once per step; momentum and velocity both read the stored value
		ops.add(a(name + " (gradient)", cp(g), c(gradient)));
		ops.add(a(name + " (\u0394 momentum)", cp(m),
				c(beta1).multiply(cp(m)).add(c(1.0).subtract(c(beta1)).multiply(cp(g)))));
		ops.add(a(name + " (\u0394 velocity)", cp(v),
				c(beta2).multiply(cp(v)).add(c(1.0).subtract(c(beta2)).multiply(cp(g).sq()))));

		CollectionProducer mt = cp(m).divide(c(1.0).subtract(c(beta1).pow(cp(c))));
		CollectionProducer vt = cp(v).divide(c(1.0).subtract(c(beta2).pow(cp(c))));
		ops.add(a(name + " (\u0394 weights)", c(weights).each(),
				c(weights).each().subtract(c(learningRate).multiply(mt).divide(vt.sqrt().add(eps)))));
		return ops;
	}

	/**
	 * Returns what this optimizer keeps between steps for a set of weights it was {@link #apply
	 * applied} to: the {@link #STEPS number of steps} taken, and the {@link #MOMENTUM first} and
	 * {@link #VELOCITY second} moment estimates. The collections are the optimizer's own, not copies,
	 * so copying values into them makes the next step continue from those values. Once this optimizer
	 * is {@link #destroy() destroyed} they are released.
	 *
	 * @param weights the weights, or a view of the same memory
	 * @return the collections, by name
	 * @throws IllegalArgumentException if this optimizer was not applied to the weights, or was
	 *                                  applied to them more than once, so that they have no one state
	 */
	public Map<String, PackedCollection> getState(PackedCollection weights) {
		MemoryRegionList memory = MemoryRegionList.providers(Process.asProcess(cp(weights)));
		List<WeightState> found = applied.stream().filter(s -> s.weights().overlaps(memory)).toList();
		if (found.size() != 1) {
			throw new IllegalArgumentException("Adam keeps " + found.size() + " states for weights of shape "
					+ weights.getShape() + ", not one");
		}

		return Collections.unmodifiableMap(found.get(0).values());
	}

	/**
	 * Records collections allocated for an update as state this optimizer owns.
	 *
	 * @param collections the newly allocated collections
	 * @throws IllegalStateException if this optimizer has already been destroyed
	 */
	private synchronized void retain(PackedCollection... collections) {
		if (state == null) {
			for (PackedCollection collection : collections) {
				collection.destroy();
			}

			throw new IllegalStateException("AdamOptimizer has been destroyed");
		}

		state.addAll(List.of(collections));
	}
}
