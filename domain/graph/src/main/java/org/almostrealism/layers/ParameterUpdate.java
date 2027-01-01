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

import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.Ops;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemoryRegionList;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Strategy interface for applying a gradient update to a set of learnable weights.
 *
 * <p>Implementations subtract a scaled version of the gradient from the weight tensor.
 * Built-in factory methods cover the most common cases:</p>
 * <ul>
 *   <li>{@link #scaled(double)} — plain gradient descent with a fixed learning rate</li>
 *   <li>{@link #scaled(Producer)} — gradient descent with a dynamic learning rate</li>
 *   <li>{@link #of(Factor)} — gradient descent using a custom gradient transform</li>
 *   <li>{@link #disabled()} — no-op update, applied to no data</li>
 * </ul>
 *
 * <p>A weight that must stay unchanged while the rest of a model trains is frozen by the
 * {@link org.almostrealism.model.Model#freeze(Collection) model} that owns it. The model installs
 * its update {@link #excluding(Collection) excluding} the frozen weights, so the update is not
 * {@link #isAppliedTo(MemoryData) applied to} them, and {@link DefaultGradientPropagation} then
 * forms no gradient for them at all.</p>
 *
 * <p>An update that allocates memory for the operations it creates owns that memory, and releases it
 * when it is {@link #destroy() destroyed}, after which those operations must not be run.</p>
 *
 * @param <T> the concrete {@link PackedCollection} subtype used for weights and gradients
 * @see Learning
 * @see DefaultGradientPropagation
 * @author Michael Murray
 */
// TODO  It may be more consistent for this to be a factory that produces a Cell
// TODO  the Cell::push implementation would accept the gradient and apply it
public interface ParameterUpdate<T extends PackedCollection> extends Destroyable {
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
	 * Returns whether this update changes {@code data} when it is applied to a weight whose
	 * memory is {@code data}. A weight none of whose memory this update is applied to is frozen:
	 * {@link DefaultGradientPropagation} forms no gradient for it and never calls
	 * {@link #apply}. The default applies to all data. {@link MemoryData#isReadOnly() Read-only}
	 * memory, as a weight mapped from a checkpoint is, is frozen whatever the update answers.
	 *
	 * @param data a region of memory a weight provides
	 * @return whether this update is applied to that memory
	 */
	default boolean isAppliedTo(MemoryData data) {
		return true;
	}

	/**
	 * Returns whether memory a weight provides is frozen under the given update: it is
	 * {@link MemoryData#isReadOnly() read-only}, whatever the update answers, or the update is
	 * not {@link #isAppliedTo(MemoryData) applied to} it. This is the one definition every trainer
	 * uses to decide that no gradient is formed for a weight and no update is applied to it. It is
	 * static so that no update can override the read-only guard.
	 *
	 * @param update the update installed on the weight, or {@code null} when none is installed,
	 *               in which case only read-only memory is frozen
	 * @param data   a region of memory the weight provides
	 * @return whether the memory is frozen
	 */
	static boolean isFrozen(ParameterUpdate<?> update, MemoryData data) {
		return data.isReadOnly() || (update != null && !update.isAppliedTo(data));
	}

	/**
	 * Returns an update that leaves the memory of the {@code frozen} data unchanged and otherwise
	 * applies this one. What is frozen is the memory, not the object that refers to it: a weight
	 * whose memory lies entirely {@link MemoryData#contains(MemoryData) within} that of an element
	 * of {@code frozen} is one the returned update is not {@link #isAppliedTo(MemoryData) applied to},
	 * whether the weight is a view of that element, a view the element was itself made from, or
	 * another view of the same allocation.
	 *
	 * <p>Freezing a view leaves the rest of the memory it views alone. A weight only part of which
	 * is frozen is updated as a whole by this update, after which the frozen part is given back the
	 * values it had, so it is unchanged whatever this update computes.</p>
	 *
	 * <p>{@code frozen} is read whenever the returned update is asked whether it is applied to data,
	 * and whenever it is {@link #apply applied}, so data added to it later is frozen as well.</p>
	 *
	 * <p>The caller owns the returned update. Destroying it releases the memory that holds the values
	 * given back to partly frozen weights, and does not destroy this update.</p>
	 *
	 * @param frozen the data this update must leave unchanged
	 * @return an update that never changes the frozen data
	 */
	default ParameterUpdate<T> excluding(Collection<? extends MemoryData> frozen) {
		ParameterUpdate<T> update = this;

		return new ParameterUpdate<>() {
			/** Holds the values of the frozen parts of weights while those weights are updated. */
			@Owned private List<PackedCollection> saved = new ArrayList<>();

			@Override
			public Supplier<Runnable> apply(String name, Producer<T> weights, Producer<T> gradient) {
				MemoryRegionList regions = MemoryRegionList.providers(Process.asProcess(weights));
				List<MemoryData> kept = frozen.stream()
						.filter(f -> !f.isReadOnly())
						.filter(f -> !regions.isComplete()
								|| regions.getRegions().stream().anyMatch(f::overlaps))
						.collect(Collectors.toList());

				Supplier<Runnable> apply = update.apply(name, weights, gradient);
				return kept.isEmpty() ? apply : preserving(name, kept, apply);
			}

			@Override
			public boolean isAppliedTo(MemoryData data) {
				return frozen.stream().noneMatch(f -> f.contains(data)) && update.isAppliedTo(data);
			}

			/**
			 * Surrounds an operation with copies that give memory back the values it had before the
			 * operation, which are held in memory this update owns.
			 *
			 * @param name      a label for the copies
			 * @param data      the data whose values are kept
			 * @param operation the operation that may overwrite them
			 * @return an operation with the effect of {@code operation} on everything but {@code data}
			 * @throws UnsupportedOperationException if any of the data is read through an ordering, so
			 *                                       that its elements are not its memory in order
			 */
			private Supplier<Runnable> preserving(String name, List<MemoryData> data,
												  Supplier<Runnable> operation) {
				OperationList save = new OperationList(name + " (keep frozen)");
				OperationList restore = new OperationList(name + " (restore frozen)");

				for (MemoryData d : data) {
					if (!d.isRegularLayout()) {
						throw new UnsupportedOperationException("Cannot freeze part of a weight of " + name
								+ " through a view with a memory ordering");
					}

					Ops o = Ops.o();
					PackedCollection values = PackedCollection.range(d, o.shape(d.getMemLength()), 0);
					PackedCollection kept = new PackedCollection(o.shape(d.getMemLength()));
					saved.add(kept);
					save.add(o.a(name + " (keep frozen)", o.p(kept.each()), o.p(values.each())));
					restore.add(o.a(name + " (restore frozen)", o.p(values.each()), o.p(kept.each())));
				}

				OperationList op = new OperationList(name + " (partly frozen)");
				op.add(save);
				op.add(operation);
				op.add(restore);
				return op;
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
	 * Creates a plain gradient descent update with a fixed learning rate, which is a constant of
	 * the update's computation, so the update holds no memory.
	 *
	 * @param learningRate the scalar learning rate applied to each gradient element
	 * @return a new parameter update equivalent to {@code weights -= learningRate * gradient}
	 */
	static ParameterUpdate<PackedCollection> scaled(double learningRate) {
		return scaled(Ops.o().c(learningRate));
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
	 * Creates a no-op update that leaves weights unchanged. It is not {@link
	 * #isAppliedTo(MemoryData) applied to} any data, so every weight it is installed on is frozen
	 * and no gradient is formed for it.
	 *
	 * <p>Use it for a model that is built but never trained. To keep a weight unchanged while the
	 * rest of a model trains, have the model
	 * {@link org.almostrealism.model.Model#freeze(Collection) freeze} it instead, which survives
	 * the model replacing every layer's update. To observe a gradient without applying it, install
	 * an update whose operation records the gradient.</p>
	 *
	 * @return a parameter update that performs no operation
	 */
	static ParameterUpdate<PackedCollection> disabled() {
		return new ParameterUpdate<>() {
			@Override
			public Supplier<Runnable> apply(String name, Producer<PackedCollection> weights,
											Producer<PackedCollection> gradient) {
				return new OperationList();
			}

			@Override
			public boolean isAppliedTo(MemoryData data) { return false; }
		};
	}
}
