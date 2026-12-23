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

package org.almostrealism.layers;

import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.Ops;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;

import java.util.Collection;
import java.util.function.Supplier;

/**
 * Strategy interface for applying a gradient update to a set of learnable weights.
 *
 * <p>Implementations subtract a scaled version of the gradient from the weight tensor.
 * Built-in factory methods cover the most common cases:</p>
 * <ul>
 *   <li>{@link #scaled(double)} — plain gradient descent with a fixed learning rate</li>
 *   <li>{@link #scaled(Producer)} — gradient descent with a dynamic learning rate</li>
 *   <li>{@link #of(Factor)} — gradient descent using a custom gradient transform</li>
 *   <li>{@link #disabled()} — no-op update, not {@link #isEnabled() enabled}</li>
 * </ul>
 *
 * <p>A weight that must stay unchanged while the rest of a model trains is frozen by the
 * {@link org.almostrealism.model.Model#freeze(Collection) model} that owns it. The model installs
 * its update {@link #excluding(Collection) excluding} the frozen weights, so the update is not
 * {@link #isAppliedTo(MemoryData) applied to} them, and {@link DefaultGradientPropagation} then
 * forms no gradient for them at all.</p>
 *
 * @param <T> the concrete {@link PackedCollection} subtype used for weights and gradients
 * @see Learning
 * @see DefaultGradientPropagation
 * @author Michael Murray
 */
// TODO  It may be more consistent for this to be a factory that produces a Cell
// TODO  the Cell::push implementation would accept the gradient and apply it
public interface ParameterUpdate<T extends PackedCollection> {
	/**
	 * Produces an operation that updates {@code weights} using {@code gradient}.
	 *
	 * @param name     a human-readable label used in profiling and operation metadata
	 * @param weights  the weight producer whose backing buffer is to be updated in place
	 * @param gradient the gradient of the loss with respect to {@code weights}
	 * @return a supplier of the update operation
	 */
	Supplier<Runnable> apply(String name, Producer<T> weights, Producer<T> gradient);

	/**
	 * Returns whether this update changes the weights at all. A trainer may skip forming the
	 * gradient of a parameter whose update is not enabled, since the gradient would be discarded.
	 * Every update is enabled unless it says otherwise; {@link #disabled()} is not.
	 *
	 * @return true unless this update leaves the weights unchanged by construction
	 */
	default boolean isEnabled() { return true; }

	/**
	 * Returns whether this update changes {@code data} when it is applied to a weight whose
	 * memory is {@code data}. A weight none of whose memory this update is applied to is frozen:
	 * {@link DefaultGradientPropagation} forms no gradient for it and never calls
	 * {@link #apply}. The default applies to all data.
	 *
	 * @param data a region of memory a weight provides
	 * @return whether this update is applied to that memory
	 */
	default boolean isAppliedTo(MemoryData data) {
		return true;
	}

	/**
	 * Returns an update that applies this one to every weight except the frozen ones: data that
	 * is, or is a view at any depth of, an element of {@code frozen}. Freezing data therefore
	 * freezes every view of it, while freezing a view leaves the rest of the memory it views
	 * alone. Elements are compared by identity, and {@code frozen} is read whenever the update
	 * is asked whether it {@link #isAppliedTo(MemoryData) is applied to} data, so data added to
	 * it later is frozen as well.
	 *
	 * @param frozen the data this update must leave unchanged
	 * @return an update that is not applied to the frozen data
	 */
	default ParameterUpdate<T> excluding(Collection<? extends MemoryData> frozen) {
		ParameterUpdate<T> update = this;

		return new ParameterUpdate<>() {
			@Override
			public Supplier<Runnable> apply(String name, Producer<T> weights, Producer<T> gradient) {
				return update.apply(name, weights, gradient);
			}

			@Override
			public boolean isEnabled() {
				return update.isEnabled();
			}

			@Override
			public boolean isAppliedTo(MemoryData data) {
				for (MemoryData m = data; m != null; m = m.getDelegate()) {
					MemoryData view = m;
					if (frozen.stream().anyMatch(f -> f == view)) return false;
				}

				return update.isAppliedTo(data);
			}
		};
	}

	/**
	 * Creates an update that subtracts {@code operator.getResultant(gradient)} from the weights.
	 *
	 * @param operator a factor that transforms the raw gradient before subtraction
	 * @return a new parameter update using the given operator
	 */
	static ParameterUpdate<PackedCollection> of(Factor<PackedCollection> operator) {
		return (name, weights, gradient) ->
				Ops.op(o -> o.a(name + " (\u0394 weights)",
						o.each(weights), o.subtract(o.each(weights), operator.getResultant(gradient))));
	}

	/**
	 * Creates a plain gradient descent update with a fixed learning rate.
	 *
	 * @param learningRate the scalar learning rate applied to each gradient element
	 * @return a new parameter update equivalent to {@code weights -= learningRate * gradient}
	 */
	static ParameterUpdate<PackedCollection> scaled(double learningRate) {
		return scaled(CollectionFeatures.getInstance().cp(PackedCollection.of(learningRate)));
	}

	/**
	 * Creates a gradient descent update whose learning rate is supplied by a producer.
	 *
	 * @param learningRate a producer whose scalar value is multiplied by the gradient
	 * @return a new parameter update equivalent to {@code weights -= learningRate * gradient}
	 */
	static ParameterUpdate<PackedCollection> scaled(Producer<PackedCollection> learningRate) {
		return of(gradient -> Ops.o().multiply(learningRate, gradient));
	}

	/**
	 * Creates a no-op update that leaves weights unchanged.
	 *
	 * <p>The update is not {@link #isEnabled() enabled}, so a trainer that consults that may skip
	 * forming the gradient; {@link DefaultGradientPropagation} still forms it, then discards it.
	 * Use it for
	 * a model that is built but never trained, or to observe gradients without applying them;
	 * to keep a weight unchanged while the rest of a model trains, have the model
	 * {@link org.almostrealism.model.Model#freeze(Collection) freeze} it instead, which also
	 * skips forming its gradient and survives the model replacing every layer's update.</p>
	 *
	 * @return a parameter update that performs no operation
	 */
	static ParameterUpdate<PackedCollection> disabled() {
		return new Disabled();
	}

	/**
	 * The no-op update returned by {@link #disabled()}: it applies an empty operation list and
	 * reports that it is not {@link #isEnabled() enabled}.
	 */
	final class Disabled implements ParameterUpdate<PackedCollection> {
		/** Returns an empty operation list. */
		@Override
		public Supplier<Runnable> apply(String name, Producer<PackedCollection> weights,
										Producer<PackedCollection> gradient) {
			return new OperationList();
		}

		/** Returns false: this update never changes the weights. */
		@Override
		public boolean isEnabled() { return false; }
	}
}
