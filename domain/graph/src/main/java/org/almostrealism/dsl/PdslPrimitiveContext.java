/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.dsl;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.Block;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-call interpretation context handed to a {@link PdslPrimitive} dispatcher.
 *
 * <p>Two responsibilities:</p>
 * <ul>
 *   <li><b>Environment access</b>. Multi-channel primitives read {@link #channels()}
 *       and {@link #signalSize()} from the surrounding PDSL environment, and
 *       rectangular routing primitives update the current channel count via
 *       {@link #setChannels(int)} so that downstream {@code for each channel},
 *       {@code sum_channels()}, subscript, etc. operate on the new count.</li>
 *   <li><b>Argument normalisation</b>. {@link #toProducer toProducer} is the single
 *       conversion from the heterogeneous PDSL argument types (numeric literal,
 *       {@code PackedCollection}, {@code Producer}) to a uniform
 *       {@code CollectionProducer}. Primitives must call it once
 *       per shaped argument and never inspect the original type — the
 *       registration boundary is the only place where the dispatch is permitted.
 *       {@link #toAxisValues toAxisValues} is the same conversion for an argument that
 *       holds one value per batch entry and position of an axis of the stage input.</li>
 * </ul>
 */
public interface PdslPrimitiveContext {

	/**
	 * Returns the channel count bound in the current PDSL environment.
	 *
	 * @return the {@code channels} binding from the surrounding PDSL environment;
	 *         throws {@link PdslParseException} if the binding is missing.
	 */
	int channels();

	/**
	 * Returns the per-channel sample count bound in the current PDSL environment.
	 *
	 * @return the {@code signal_size} binding from the surrounding PDSL environment;
	 *         throws {@link PdslParseException} if the binding is missing.
	 */
	int signalSize();

	/**
	 * Updates the {@code channels} binding in the current PDSL environment. Used by
	 * rectangular routing primitives whose output channel count differs from the
	 * input channel count, so downstream multi-channel constructs see the new count.
	 *
	 * @param channels the new channel count; must be positive
	 */
	void setChannels(int channels);

	/**
	 * Single point of conversion from a PDSL argument value to a producer of the
	 * declared shape. Accepts:
	 * <ul>
	 *   <li>{@link Number} — folded into the kernel as a constant (only valid when
	 *       {@code expectedShape} has total size 1).</li>
	 *   <li>{@link PackedCollection} of the right shape — wrapped as a slot-backed
	 *       producer so the slot can be mutated between renders.</li>
	 *   <li>{@link Producer}{@code <PackedCollection>} — returned as-is, with shape
	 *       validation against {@code expectedShape}.</li>
	 * </ul>
	 *
	 * <p>Anything else (including {@code null} or a {@code Producer} of the wrong
	 * shape) is rejected with a {@link PdslParseException}.</p>
	 *
	 * @param value         the raw argument as evaluated by the interpreter
	 * @param expectedShape the required shape (e.g. {@code shape(1)} for scalars), or
	 *                      {@code null} to skip shape validation when the primitive
	 *                      accepts variable-length inputs (e.g. FIR coefficient arrays)
	 * @param contextName   human-readable identifier for error messages
	 * @return a {@link CollectionProducer} of the declared shape
	 */
	CollectionProducer toProducer(Object value,
													TraversalPolicy expectedShape,
													String contextName);

	/**
	 * Converts a PDSL argument that holds one value per batch entry and position of an axis of the
	 * stage input, {@code [batch, length(axis)]}, normalizing it as {@link #toProducer toProducer}
	 * does. The stage obtains the values through {@link PdslAxisValues#forInput}, which checks them
	 * against the input it is placed on.
	 *
	 * <p>Defined as a {@code default} so that this evolution of the interface leaves existing
	 * implementors — which already supply {@link #toProducer toProducer} — source- and
	 * binary-compatible. The interpreter's own context overrides it to route through the single
	 * conversion point its built-ins expose; an external implementor inherits this equivalent form,
	 * which normalizes the argument with its own {@link #toProducer toProducer} and wraps the
	 * result.</p>
	 *
	 * @param contextName human-readable identifier for error messages
	 * @param value       the raw argument as evaluated by the interpreter
	 * @param axis        the axis of the stage input the values index; never the batch axis
	 * @return the values of the argument along {@code axis}
	 * @throws PdslParseException if the argument is not a tensor value
	 */
	default PdslAxisValues toAxisValues(String contextName, Object value, int axis) {
		return new PdslAxisValues(contextName, toProducer(value, null, contextName), axis);
	}

	/**
	 * Claims a branch of the calling layer as the operand of a product this primitive builds. Wiring
	 * a branch into a product replaces the branch's forward receptor, so a branch feeds one product:
	 * a branch that a {@code scaled_dot_product} or another primitive of the same build already reads
	 * is rejected, rather than silently taken away from it.
	 *
	 * @param contextName human-readable identifier of the operand, for the error message
	 * @param branch      the branch, as evaluated by the interpreter
	 * @return the branch
	 * @throws PdslParseException if another product already reads the branch
	 */
	Block claimBranch(String contextName, Block branch);

	/**
	 * Reads an integer from a PDSL argument value, accepting any boxed numeric.
	 * Shared between the PDSL interpreter and registered primitives so the integer
	 * coercion rule (Number → int via {@code intValue}) has a single definition.
	 *
	 * @param value the argument value as evaluated by the interpreter
	 * @return the integer value
	 * @throws PdslParseException if {@code value} is not a {@link Number}
	 */
	static int toInt(Object value) {
		if (value instanceof Integer) return (Integer) value;
		if (value instanceof Number) return ((Number) value).intValue();
		throw new PdslParseException("Expected int but got " + value);
	}

	/**
	 * Reads a list of PDSL argument values as integers, each by {@link #toInt(Object)}, for
	 * primitives that take a variable number of integer arguments (a shape's dimensions, an
	 * axis order, a position).
	 *
	 * @param values the argument values as evaluated by the interpreter
	 * @return the integer values, in order
	 * @throws PdslParseException if any value is not a {@link Number}
	 */
	static int[] toInts(List<Object> values) {
		int[] ints = new int[values.size()];
		for (int i = 0; i < ints.length; i++) {
			ints[i] = toInt(values.get(i));
		}
		return ints;
	}

	/**
	 * Reads a double from a PDSL argument value, accepting any boxed numeric.
	 * Shared between the PDSL interpreter and registered primitives so the
	 * coercion rule (Number → double via {@code doubleValue}) has a single
	 * definition.
	 *
	 * @param value the argument value as evaluated by the interpreter
	 * @return the double value
	 * @throws PdslParseException if {@code value} is not a {@link Number}
	 */
	static double toDouble(Object value) {
		if (value instanceof Number) return ((Number) value).doubleValue();
		throw new PdslParseException("Expected number but got " + value);
	}

	/**
	 * Reads the trailing weight arguments of a primitive whose operand is computed from learnable
	 * collections, such as {@code scale(factors, axis, w1..wN)} or {@code prepend(other, axis, w1..wN)}:
	 * the non-null values, which the primitive registers as its layer's weights so that a backward pass
	 * delivers their gradient. A {@code null} is a weight the caller left out and is skipped. Shared
	 * between the PDSL built-ins and registered primitives so that what counts as a learnable weight
	 * argument has a single definition.
	 *
	 * @param contextName human-readable identifier for error messages, such as {@code "scale()"}
	 * @param values      the weight arguments, in order
	 * @param <T>         the type of the weight arguments as the caller holds them
	 * @return the bound weights, in argument order
	 * @throws PdslParseException if a value is neither {@code null} nor a bound tensor
	 */
	static <T> List<PackedCollection> toWeights(String contextName, List<T> values) {
		List<PackedCollection> weights = new ArrayList<>();
		for (int i = 0; i < values.size(); i++) {
			T weight = values.get(i);
			if (weight == null) {
				continue;
			}
			if (!(weight instanceof PackedCollection)) {
				throw new PdslParseException(contextName + " weight " + (i + 1)
						+ " must be a bound tensor, got " + weight.getClass().getSimpleName());
			}
			weights.add((PackedCollection) weight);
		}
		return weights;
	}
}
