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

import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.DefaultCollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.error.Try;
import io.almostrealism.relation.Composition;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.LayerRoutingFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.model.DefaultBlock;
import org.almostrealism.time.TemporalFeatures;

import static org.almostrealism.dsl.PdslPrimitiveContext.toDouble;
import static org.almostrealism.dsl.PdslPrimitiveContext.toInt;
import static org.almostrealism.dsl.PdslPrimitiveContext.toInts;
import static org.almostrealism.dsl.PdslPrimitiveContext.toWeights;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The PDSL language's BUILT-IN FUNCTION LIBRARY: the standard, domain-agnostic
 * layer constructors every PDSL program can call without registering a primitive
 * (dense, conv1d, conv_transpose1d, rmsnorm, layernorm, group_norm, dynamic_tanh, softmax, log_softmax,
 * embedding, the activations including snake, the trigonometric cos and sin, slice, lerp,
 * reshape, permute, identity, scale, modulate, blend, concat_input, prepend, repeat, repeat_each,
 * sum_channels, capture, cache_write,
 * cache_read, scaled_dot_product, sqrt, shape, range, zeros). {@link PdslInterpreter} evaluates a call's
 * arguments and routes the call here via {@link #call(String, List, Set)}; domain
 * libraries register additional primitives through {@link PdslInterpreter#registerPrimitive},
 * as a {@link PdslExtension} (the machine-learning engine's attention and rotary position
 * primitives) or a {@link PdslLoader} registrar (audio DSP), instead of extending this class.
 *
 * <p>The library is an instance type that implements the feature interfaces it needs, so its
 * built-ins call the framework feature default methods directly. Each {@link PdslInterpreter}
 * owns one instance, which it also uses to normalize producer arguments
 * ({@link #normalizeToProducer(Object, TraversalPolicy, String)}) and the along-axis arguments of
 * the primitives it dispatches ({@link #axisValues(String, Object, int)}). The interpreter does not
 * use the instance as a source of feature operations: the language's block constructs it builds itself
 * ({@code accum_blocks}, {@code concat_blocks}) are operations of the
 * {@link org.almostrealism.model.SequentialBlock} it builds into. There is deliberately no shared
 * instance or static accessor:
 * the library holds no state, so one instance per interpreter costs a single small object and
 * needs no global, and an interpreter-owned instance can later be configured per interpreter
 * without changing any call site.</p>
 *
 * <p>The library holds no state: built-ins consume already-evaluated argument
 * values and return a {@link Block} or a block factory
 * ({@code Function<TraversalPolicy, Block>}) for the interpreter to attach. The only per-build
 * state, the set of consumed branch operands, belongs to the interpreter's build and is passed
 * to {@link #call(String, List, Set)} on every call.</p>
 */
final class PdslBuiltins implements LayerRoutingFeatures, TemporalFeatures {

	/**
	 * Creates the library. {@link PdslInterpreter} constructs the instance it owns, and tests in
	 * the same package construct one directly to call {@link #call(String, List, Set)}.
	 */
	PdslBuiltins() { }


	/**
	 * Resolves and executes a built-in function by name.
	 *
	 * @param name                   Name of the function
	 * @param args                   Evaluated arguments
	 * @param consumedBranchOperands the set of branch {@link Block}s already consumed as a
	 *                               {@code scaled_dot_product} operand in the current build, to
	 *                               which {@code scaled_dot_product} adds each branch it composes so
	 *                               that reusing one is rejected rather than silently overwriting the
	 *                               first product's consumer
	 * @return The result of the built-in, or {@code null} if the name is not a built-in
	 */
	Object call(String name, List<Object> args, Set<Block> consumedBranchOperands) {
		switch (name) {
			case "dense": return callDense(args);
			case "conv1d": return callConv1d(args);
			case "conv2d": return callConv2d(args);
			case "conv_transpose1d": return callConvTranspose1d(args);
			case "rmsnorm": return callRmsnorm(args);
			case "layernorm": return callLayernorm(args);
			case "group_norm": return callGroupNorm(args);
			case "dynamic_tanh": return callDynamicTanh(args);
			case "softmax": return callSoftmax(args);
			case "log_softmax": return callLogSoftmax(args);
			case "embedding": return callEmbedding(args);
			case "silu": return callActivation("silu");
			case "relu": return callActivation("relu");
			case "gelu": return callActivation("gelu");
			case "gelu_erf": return callActivation("gelu_erf");
			case "sigmoid": return callActivation("sigmoid");
			case "tanh_act": return callActivation("tanh_act");
			case "snake": return callSnake(args);
			case "cos": return callTrigonometric("cos", args);
			case "sin": return callTrigonometric("sin", args);
			case "slice": return callSlice(args);
			case "lerp": return callLerp(args);
			case "reshape": return callReshape(args);
			case "permute": return callPermute(args);
			case "identity": return callIdentity(args);
			case "scale": return callScale(args);
			case "add": return callAdd(args, consumedBranchOperands);
			case "modulate": return callModulate(args);
			case "blend": return callBlend(args);
			case "concat_input": return callConcatInput(args);
			case "prepend": return callPrepend(args);
			case "repeat": return callRepeat(args);
			case "repeat_each": return callRepeatEach(args);
			case "sum_channels": return callSumChannels(args);
			case "capture": return callCapture(producerArg(args, 0, 1, "capture"));
			case "top_k_router": return callTopKRouter(args);
			case "cache_write": return callCacheRow("cache_write", args, this::cacheWrite);
			case "cache_read": return callCacheRow("cache_read", args, this::cacheRead);
			case "scaled_dot_product": return callScaledDotProduct(args, consumedBranchOperands);
			case "sqrt": return callSqrt(args);
			case "shape": return callShape(args);
			case "range": return callRange(args);
			case "zeros": return callZeros(args);
			case "sinusoids": return callSinusoids(args);
			default: return null;
		}
	}

	/**
	 * Normalises a heterogeneous PDSL argument value into a
	 * {@link CollectionProducer}{@code <PackedCollection>} of the requested shape.
	 * This is the single conversion point shared by parameter binding, primitive
	 * dispatch and the built-ins — {@link PdslPrimitiveContext#toProducer toProducer}
	 * delegates here.
	 *
	 * <p>A size-1 value satisfies any declared shape (scalar broadcast): a per-channel
	 * argument such as {@code producer([channels])} supplied as a single scalar is shared
	 * across every channel, and the per-channel subscript {@code arg[channel]} returns the
	 * scalar as-is for each channel.</p>
	 *
	 * @param value         the raw argument value
	 * @param expectedShape the required shape
	 * @param contextName   prefix used in error messages
	 * @return a {@link CollectionProducer} of the declared shape
	 * @throws PdslParseException if the value is unsupported or the shape mismatches
	 */
	CollectionProducer normalizeToProducer(
			Object value, TraversalPolicy expectedShape, String contextName) {
		CollectionProducer base;
		if (value instanceof Number) {
			base = c(((Number) value).doubleValue());
		} else if (value instanceof PackedCollection) {
			base = cp((PackedCollection) value);
		} else if (value instanceof Producer) {
			base = c((Producer<PackedCollection>) value);
		} else {
			throw new PdslParseException(contextName + " expects Number, PackedCollection, or Producer; got "
					+ (value == null ? "null" : value.getClass().getSimpleName()));
		}

		if (expectedShape == null) {
			return base;
		}

		TraversalPolicy actual = shape(base);
		if (actual.getTotalSize() == expectedShape.getTotalSize()) {
			return actual.equals(expectedShape) ? base : base.reshape(expectedShape);
		}
		if (actual.getTotalSize() == 1) {
			return base;
		}
		throw new PdslParseException(contextName + " expects shape " + expectedShape
				+ " but value has total size " + actual.getTotalSize());
	}

	/**
	 * Normalizes the built-in argument at the given index to a
	 * {@link CollectionProducer}, enforcing the built-in's arity. Builtin
	 * implementations should accept producers rather than {@code List<Object>};
	 * this is the dispatch-side normalization that makes that possible.
	 *
	 * @param args     the raw evaluated arguments
	 * @param index    the argument index to normalize
	 * @param expected the number of arguments the built-in requires
	 * @param name     the built-in name, for error messages
	 * @return the normalized producer
	 * @throws PdslParseException if the arity does not match
	 */
	private CollectionProducer producerArg(List<Object> args, int index,
												  int expected, String name) {
		if (args.size() != expected) {
			throw new PdslParseException(name + "() expects " + expected
					+ " argument" + (expected == 1 ? "" : "s")
					+ ", got " + args.size());
		}
		return normalizeToProducer(args.get(index), null,
				name + "() argument " + index);
	}

	/**
	 * Normalizes an argument that holds one value per batch entry and position of an axis of the
	 * stage input, {@code [batch, length(axis)]}: the single conversion shared by the along-axis
	 * built-ins and by registered primitives, which reach it through
	 * {@link PdslPrimitiveContext#toAxisValues toAxisValues}. The value is normalized by
	 * {@link #normalizeToProducer(Object, TraversalPolicy, String)}, and the stage checks the result
	 * against its input through {@link PdslAxisValues#forInput(TraversalPolicy)}.
	 *
	 * @param contextName identifies the values in error messages, such as {@code "modulate() offsets"}
	 * @param value       the raw evaluated argument
	 * @param axis        the axis of the stage input the values index
	 * @return the values of the argument along {@code axis}
	 * @throws PdslParseException if the argument is not a tensor value
	 */
	PdslAxisValues axisValues(String contextName, Object value, int axis) {
		return new PdslAxisValues(contextName, normalizeToProducer(value, null, contextName), axis);
	}

	/**
	 * Builds a pass-through (identity) block factory.
	 *
	 * @param args must be empty
	 * @return a factory that creates a
	 *         {@link org.almostrealism.layers.LayerFeatures#passThrough(TraversalPolicy)
	 *         pass-through} block for any input shape
	 */
	private Function<TraversalPolicy, Block> callIdentity(List<Object> args) {
		if (!args.isEmpty()) {
			throw new PdslParseException(
					"identity() expects no arguments, got " + args.size());
		}
		return this::passThrough;
	}

	/**
	 * Builds a scaling block factory. With one argument every element of the input is multiplied
	 * by the same factor; the factor is normalised to a shape-{@code [1]} producer so a numeric
	 * literal, a {@link PackedCollection}, or a {@link Producer} are all accepted uniformly. With
	 * two arguments, {@code scale(factors, axis)}, each position along {@code axis} has a factor of
	 * its own (see {@link #callScaleAlongAxis(List)}).
	 *
	 * @param args the multiplicative factor, or the per-position factors and their axis
	 * @return a factory that creates the scale layer for any input shape
	 */
	private Function<TraversalPolicy, Block> callScale(List<Object> args) {
		if (args.size() >= 2) {
			return callScaleAlongAxis(args);
		}
		if (args.size() != 1) {
			throw new PdslParseException(
					"scale() expects 1 argument (factor), 2 (factors, axis) or more "
							+ "(factors, axis, weights...), got " + args.size());
		}

		if (args.get(0) instanceof PdslChannelBank) {
			// Vectorized for-each: one factor per channel, applied to every row of the
			// [channels, signalSize] input in a single computation.
			PdslChannelBank bank = (PdslChannelBank) args.get(0);
			int channels = bank.getChannels();
			CollectionProducer factors = normalizeToProducer(bank.getSource(),
					shape(channels), "scale() factor bank");
			return (inputShape -> {
				long rowSize = inputShape.getTotalSizeLong() / channels;
				return layer("scale", inputShape, inputShape,
						input -> new DefaultTraversableExpressionComputation("scaleBank",
								inputShape,
								(Function<TraversableExpression[], CollectionExpression>)
										exprArgs -> DefaultCollectionExpression.create(
												inputShape, idx ->
														exprArgs[1].getValueAt(idx).multiply(
																exprArgs[2].getValueAt(
																		idx.divide(rowSize)))),
								(Producer) input, (Producer) factors));
			});
		}

		CollectionProducer factor = normalizeToProducer(args.get(0),
				shape(1), "scale() factor");
		return (inputShape ->
				layer("scale", inputShape, inputShape,
						input -> multiply(c(input).each(), factor)));
	}

	/**
	 * Builds a block factory that multiplies the input by one factor per position along an axis,
	 * {@code scale(factors, axis)}: the factors hold one value per batch entry and position,
	 * {@code [batch, length(axis)]}, and each value multiplies every element at that position
	 * across the other non-batch axes. A factor of zero masks its position out, which is how a
	 * padding mask zeroes the values of padded sequence positions.
	 *
	 * <p>Any trailing arguments beyond the axis, {@code scale(factors, axis, w1..wN)}, are the
	 * collections {@code factors} is built from; the non-null ones are registered as the layer's
	 * learnable weights so a backward pass differentiates the factors with respect to them (this
	 * is how the differential-attention lambda re-parameterization trains). A {@code null} weight
	 * is one the caller left out and is skipped, so a call whose weights are all null is the plain
	 * weightless per-position scale, unchanged.</p>
	 *
	 * @param args the factors (a bound tensor or a producer), the integer axis, and optionally the
	 *             weight collections {@code factors} is built from
	 * @return a factory that creates the per-position scale for any input shape with that axis
	 * @see org.almostrealism.layers.LayerFeatures#scale(TraversalPolicy, int, Producer, java.util.List,
	 *      io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, Block> callScaleAlongAxis(List<Object> args) {
		int axis = toInt(args.get(1));
		PdslAxisValues factors = axisValues("scale() factors", args.get(0), axis);
		List<PackedCollection> weights = toWeights("scale()", args.subList(2, args.size()));
		return inputShape -> scale(inputShape, axis, factors.forInput(inputShape), weights);
	}

	/**
	 * Builds a block factory for a feature-wise affine modulation (FiLM) along an axis,
	 * {@code modulate(factors, offsets, axis)}: every element is multiplied by the factor of its batch
	 * entry and position along {@code axis} and then has that position's offset added, the affine
	 * counterpart of {@code scale(factors, axis)}. The factors and the offsets each hold one value per
	 * batch entry and position, {@code [batch, length(axis)]}, applied across the other non-batch
	 * axes.
	 *
	 * <p>Along axis 2 of a {@code [batch, seq_len, dim]} activation this gives every batch entry its
	 * own factor and offset per channel, the way adaptive layer normalization conditions a normalized
	 * activation. The factors and offsets are constants of the graph (bound tensors, or producers the
	 * caller refreshes between forward passes), so the stage passes its output gradient, times the
	 * factors, to its input and delivers none to the factors or the offsets.</p>
	 *
	 * @param args the factors and the offsets (each a bound tensor or a producer) and the integer axis
	 * @return a factory that creates the modulation for any input shape with that axis
	 * @see org.almostrealism.layers.LayerFeatures#modulate(TraversalPolicy, int, Producer, Producer,
	 *      io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, Block> callModulate(List<Object> args) {
		if (args.size() != 3) {
			throw new PdslParseException(
					"modulate() expects 3 arguments (factors, offsets, axis), got " + args.size());
		}
		int axis = toInt(args.get(2));
		PdslAxisValues factors = axisValues("modulate() factors", args.get(0), axis);
		PdslAxisValues offsets = axisValues("modulate() offsets", args.get(1), axis);
		return inputShape -> modulate(inputShape, axis,
				factors.forInput(inputShape), offsets.forInput(inputShape));
	}

	/**
	 * Builds a block factory that linearly blends the input with a second tensor under a mask,
	 * {@code blend(mask, alternate)}: every element becomes {@code input * mask + alternate * (1 - mask)}.
	 * Both {@code mask} and {@code alternate} are operands the same shape as the input (a bound tensor
	 * or a producer the caller refreshes between forward passes), normalized the way every other
	 * operand is; a value of the input's total size is used as given and a size-1 value is broadcast.
	 *
	 * <p>With a hard {@code 0}/{@code 1} mask this is a per-element select between the input (where the
	 * mask is {@code 1}) and the alternate (where it is {@code 0}); with a soft mask in {@code [0, 1]}
	 * it is a linear interpolation. It is the composition primitive for substituting or gating part of
	 * a signal from a separate source — a padding substitution, an attention or dropout mask applied as
	 * a blend, a gated residual — that {@code scale(factors, axis)} and {@code modulate} cannot express,
	 * because those scale by one value per position along a single axis rather than element-wise by a
	 * full-shape operand. The mask and alternate are graph constants, so the stage passes its output
	 * gradient, times the mask, to its input and delivers none to the mask or the alternate.</p>
	 *
	 * @param args the mask and the alternate, each a bound tensor or a producer the size of the input
	 * @return a factory that creates the blend for any input shape
	 */
	private Function<TraversalPolicy, Block> callBlend(List<Object> args) {
		if (args.size() != 2) {
			throw new PdslParseException(
					"blend() expects 2 arguments (mask, alternate), got " + args.size());
		}
		return inputShape -> {
			CollectionProducer mask = normalizeToProducer(args.get(0), inputShape, "blend() mask");
			CollectionProducer alternate = normalizeToProducer(args.get(1), inputShape, "blend() alternate");
			return layer("blend", inputShape, inputShape,
					input -> c(input).multiply(mask)
							.add(alternate.multiply(mask.multiply(-1.0).add(1.0))));
		};
	}

	/**
	 * Builds a block factory that concatenates a second tensor onto the input along an axis,
	 * {@code concat_input(other, axis)}: {@code other} is appended after the input, so an input of
	 * shape {@code [..., length(axis), ...]} and an {@code other} of shape {@code [..., k, ...]}
	 * (identical on every other axis) give {@code [..., length(axis) + k, ...]}. {@code other} is an
	 * operand (a bound tensor or a producer the caller refreshes), normalized the way every other
	 * operand is; its shape is read to size the output, and an operand the input's shape cannot be
	 * joined with along the axis is rejected by
	 * {@link TraversalPolicy#concat(int, TraversalPolicy)} when the stage is placed.
	 *
	 * <p>This is the composition primitive for joining a separately computed tensor onto the signal —
	 * a learned token appended to each sequence segment, a duration or classification token added to a
	 * prompt context, memory or register tokens — that {@code concat_blocks} cannot express, because
	 * that concatenates sub-blocks of the <em>same</em> input and flattens the result rather than
	 * extending one axis with an external operand. The appended operand is a graph constant, so the
	 * stage delivers no gradient to it and passes the input's leading segment of the output gradient
	 * back to its input.</p>
	 *
	 * @param args the operand to append and the integer axis to append it along
	 * @return a factory that creates the concatenation for any input shape whose other axes match
	 * @see org.almostrealism.collect.CollectionFeatures#concat(int, io.almostrealism.relation.Producer[])
	 */
	private Function<TraversalPolicy, Block> callConcatInput(List<Object> args) {
		if (args.size() != 2) {
			throw new PdslParseException(
					"concat_input() expects 2 arguments (other, axis), got " + args.size());
		}
		int axis = toInt(args.get(1));
		CollectionProducer other = normalizeToProducer(args.get(0), null, "concat_input() other");
		TraversalPolicy otherShape = shape(other);
		return inputShape -> {
			TraversalPolicy outputShape = Try.forOperation("concat_input()", () -> inputShape.concat(axis, otherShape));
			return layer("concat_input", inputShape, outputShape,
					input -> (CollectionProducer) concat(outputShape, c(input), other));
		};
	}

	/**
	 * Builds a block factory that places a second tensor ahead of the input along an axis,
	 * {@code prepend(other, axis)}, the counterpart of {@code concat_input}: an input of shape
	 * {@code [..., length(axis), ...]} and an {@code other} of shape {@code [..., k, ...]} (identical on
	 * every other axis) give {@code [..., k + length(axis), ...]}, with {@code other} in the leading
	 * {@code k} positions and the input after it. {@code other} is an operand (a bound tensor or a
	 * producer the caller refreshes), normalized the way every other operand is.
	 *
	 * <p>This is the composition primitive for tokens that go in front of a sequence: a class token,
	 * learned memory or register tokens, a prefix of prompt or conditioning tokens. An operand with
	 * fewer axes than the input is one item shared by every index of the leading axes it lacks, so
	 * one {@code [k, dim]} set of learned tokens goes in front of the sequence of every batch entry of
	 * a {@code [batch, length, dim]} input; the axis must then be one of the operand's own axes. The
	 * operand, so shared, must then agree with the input as {@code concat_input} requires, which
	 * {@link TraversalPolicy#concat(int, TraversalPolicy)} checks when the stage is placed.</p>
	 *
	 * <p>Any arguments after the axis, {@code prepend(other, axis, w1..wN)}, are the collections
	 * {@code other} is built from; the non-null ones are registered as the layer's learnable weights,
	 * as {@code scale(factors, axis, w1..wN)} registers its weights, so a backward pass delivers their
	 * gradient (this is how learned tokens train). Without them the operand is a graph constant and
	 * receives no gradient. The input receives the trailing segment of the output gradient, the part
	 * that belongs to its own positions.</p>
	 *
	 * @param args the operand, the integer axis, and optionally the weight collections the operand is
	 *             built from
	 * @return a factory that creates the concatenation for any input shape whose other axes match
	 * @see org.almostrealism.collect.CollectionFeatures#concat(TraversalPolicy, Producer[])
	 */
	private Function<TraversalPolicy, Block> callPrepend(List<Object> args) {
		if (args.size() < 2) {
			throw new PdslParseException(
					"prepend() expects (other, axis) or (other, axis, w1, ..., wN), got " + args.size() + " arguments");
		}
		int axis = toInt(args.get(1));
		CollectionProducer other = normalizeToProducer(args.get(0), null, "prepend() other");
		TraversalPolicy otherShape = shape(other);
		List<PackedCollection> weights = toWeights("prepend()", args.subList(2, args.size()));
		return inputShape -> {
			int shared = inputShape.getDimensions() - otherShape.getDimensions();
			if (shared < 0 || (axis >= 0 && axis < shared)) {
				throw new PdslParseException("prepend() operand " + otherShape + " has more axes than the input "
						+ inputShape + ", or lacks axis " + axis + " it is prepended along");
			}
			TraversalPolicy item = otherShape;
			for (int i = shared - 1; i >= 0; i--) {
				item = item.prependDimension(inputShape.length(i));
			}
			TraversalPolicy joined = item;
			TraversalPolicy outputShape = Try.forOperation("prepend()", () -> inputShape.concat(axis, joined));
			return layer("prepend", inputShape, outputShape,
					input -> concat(outputShape, other, c(input)), weights);
		};
	}

	/**
	 * Builds a block factory that replicates the input along axis 0.
	 *
	 * <p>Given a {@code [C, S]} input, the result has shape {@code [C * n, S]}.
	 * In the typical multi-channel use ({@code C == 1}) this turns a mono signal
	 * into an {@code n}-channel parallel fan-out. The kernel is a sequence of
	 * {@code n} concat operations on the input — equivalent to
	 * {@link org.almostrealism.collect.CollectionProducer#repeat(int, int)
	 * CollectionProducer.repeat(0, n)} but built explicitly so the resulting
	 * graph matches the existing per-channel layout.</p>
	 *
	 * @param args one argument: the integer repetition count {@code n}
	 * @return a factory that creates the repeat layer for any 2-D input shape
	 */
	private Function<TraversalPolicy, Block> callRepeat(List<Object> args) {
		if (args.size() != 1) {
			throw new PdslParseException(
					"repeat() expects 1 argument (n), got " + args.size());
		}
		int n = toInt(args.get(0));
		return (inputShape -> {
			if (inputShape.getDimensions() != 2) {
				throw new PdslParseException(
						"repeat() expects a 2-D [C, S] input shape, got " + inputShape);
			}
			int channels = inputShape.length(0);
			int signalSize = inputShape.length(1);
			TraversalPolicy singleShape = shape(channels, signalSize);
			TraversalPolicy outputShape = shape(channels * n, signalSize);
			return layer("repeat", inputShape, outputShape, input -> {
				CollectionProducer combined = c(input).reshape(singleShape);
				for (int i = 1; i < n; i++) {
					combined = (CollectionProducer)
							concat(combined, c(input).reshape(singleShape));
				}
				return combined;
			});
		});
	}

	/**
	 * Builds a block factory that collapses a {@code [C, S]} input to {@code [1, S]}
	 * by element-wise summation along axis 0.
	 *
	 * <p>This is the <em>within-tensor</em> channel-axis reduction: it operates on a
	 * single upstream block whose output already has shape {@code [C, S]} and reduces
	 * along axis 0 (the channel axis) to produce a {@code [1, S]} output. No new
	 * branches are introduced — the reduction axis is internal to the single source's
	 * output tensor.</p>
	 *
	 * <p>For summation <em>across multiple {@link org.almostrealism.model.Block} sources</em>
	 * — i.e. running N independent sub-blocks against the same input and summing their
	 * separate outputs — see
	 * {@link org.almostrealism.layers.LayerRoutingFeatures#accumBlocks(io.almostrealism.collect.TraversalPolicy, java.util.List, io.almostrealism.compute.ComputeRequirement...)
	 * accumBlocks}. The two operations both produce element-wise sums but along
	 * different conceptual axes (within a tensor vs. across sibling blocks) and are
	 * not substitutable.</p>
	 *
	 * @param args must be empty
	 * @return a factory that creates the sum-channels layer for any 2-D input shape
	 */
	private Function<TraversalPolicy, Block> callSumChannels(List<Object> args) {
		if (!args.isEmpty()) {
			throw new PdslParseException(
					"sum_channels() expects no arguments, got " + args.size());
		}
		return (inputShape -> {
			if (inputShape.getDimensions() != 2) {
				throw new PdslParseException(
						"sum_channels() expects a 2-D [C, S] input shape, got " + inputShape);
			}
			int channels = inputShape.length(0);
			int signalSize = inputShape.length(1);
			TraversalPolicy singleShape = shape(1, signalSize);
			return layer("sum_channels", inputShape, singleShape, input -> {
				// subset() positions are per-dimension coordinates — (i, 0) selects row i.
				// A flat offset here resolved every term to row 0 (channels * row0).
				CollectionProducer sum = subset(singleShape, c(input), 0, 0);
				for (int i = 1; i < channels; i++) {
					sum = sum.add(subset(singleShape, c(input), i, 0));
				}
				return sum;
			});
		});
	}

	/**
	 * Builds a signal-capture block factory: the incoming signal is copied into the
	 * given slot collection at this stage's position in the ops order, then passed
	 * through unchanged. This is the language's observability primitive — a consumer
	 * outside the compiled model (e.g. a streaming runner exporting bus stems) reads
	 * the slot after each forward pass, and the capture never alters the graph it
	 * sits inside.
	 *
	 * @param slot the destination slot, whose total size must match the input shape
	 * @return a factory that creates the capture block for any input shape
	 */
	private Function<TraversalPolicy, Block> callCapture(CollectionProducer slot) {
		TraversalPolicy slotShape = shape(slot);
		return (inputShape -> {
			if (slotShape.getTotalSize() != inputShape.getTotalSize()) {
				throw new PdslParseException("capture() slot size "
						+ slotShape.getTotalSize()
						+ " does not match the input shape " + inputShape);
			}
			Cell<PackedCollection> forward = Cell.of(
					(BiFunction<Producer<PackedCollection>, Receptor<PackedCollection>,
							Supplier<Runnable>>) (in, next) -> {
						OperationList ops = new OperationList("capture");
						ops.add(into("capture-" + slotShape.getTotalSize(),
								c(in).reshape(slotShape), slot, false));
						ops.add(next.push(in));
						return ops;
					});
			Cell<PackedCollection> backward = Cell.of(
					(BiFunction<Producer<PackedCollection>, Receptor<PackedCollection>,
							Supplier<Runnable>>) (in, next) ->
							new OperationList("capture-backward"));
			return new DefaultBlock(inputShape, inputShape, forward, backward);
		});
	}

	/**
	 * Builds the router of a {@code mixture}: {@code top_k_router(weights, k, renormalize)}, where
	 * {@code weights} is {@code [members, width]}, {@code k} is how many members each input goes to,
	 * and {@code renormalize} says whether the gates are normalized over the chosen members alone.
	 *
	 * @param args the evaluated arguments
	 * @return the router, a build-time value
	 * @throws PdslParseException if the arguments are not a weight tensor, a count and a boolean
	 */
	private PdslRouter callTopKRouter(List<Object> args) {
		if (args.size() != 3 || !(args.get(0) instanceof PackedCollection)
				|| !(args.get(2) instanceof Boolean)) {
			throw new PdslParseException("top_k_router() expects (weights, k, renormalize), got " + args);
		}
		return new PdslRouter((PackedCollection) args.get(0), PdslPrimitiveContext.toInt(args.get(1)),
				(Boolean) args.get(2));
	}

	/**
	 * Builds a dense (fully-connected) layer block from weight and optional bias arguments.
	 *
	 * @param args Evaluated arguments: weight tensor, and optionally bias tensor
	 * @return A dense {@link Block}
	 */
	private Function<TraversalPolicy, CellularLayer> callDense(List<Object> args) {
		if (args.size() == 1 && args.get(0) instanceof Producer) {
			return dense((Producer<PackedCollection>) args.get(0));
		} else if (args.size() == 1) {
			return dense((PackedCollection) args.get(0));
		} else if (args.size() == 2) {
			return dense(
					(PackedCollection) args.get(0),
					(PackedCollection) args.get(1));
		}
		throw new PdslParseException(
				"dense() expects 1 or 2 arguments, got " + args.size());
	}

	/**
	 * Builds a 1-D convolution block factory from a weight tensor, an optional bias, and the
	 * stride and zero-padding of the convolution. The output-channel count and kernel size are
	 * read from the weight's {@code [out_channels, in_channels, kernel]} shape, and the batch,
	 * input-channel count and sequence length are read from the stage's
	 * {@code [batch, in_channels, length]} input shape, so the call names only what the shapes
	 * cannot: how far the kernel steps and how much zero padding the input is given.
	 *
	 * <p>The weight is bound already in whatever form the model uses it — a weight-normalized
	 * codec, for example, resolves its {@code g} and {@code v} parameters into the effective
	 * weight when it binds the argument, exactly as it resolves any other stored weight, so this
	 * primitive is the plain convolution and carries no normalization decision.</p>
	 *
	 * @param args {@code (weight, bias, stride, padding)} or {@code (weight, stride, padding)}
	 *             when the convolution has no bias
	 * @return a factory that creates the convolution for a 3-D {@code [batch, channels, length]}
	 *         input shape
	 * @see org.almostrealism.layers.ConvolutionLayerFeatures#convolution1d
	 */
	private Function<TraversalPolicy, Block> callConv1d(List<Object> args) {
		ConvolutionArguments conv = new ConvolutionArguments("conv1d", 1, args,
				"[out_channels, in_channels, kernel]", "stride", "padding");
		int outChannels = conv.weightLength(0);
		int inChannels = conv.weightLength(1);
		int kernelSize = conv.weightLength(2);
		return inputShape -> {
			conv.checkInput(inputShape, inChannels);
			return convolution1d(inputShape.length(0), inChannels, outChannels,
					inputShape.length(2), kernelSize, conv.setting(0), conv.setting(1),
					conv.weights(), conv.bias());
		};
	}

	/**
	 * Builds a 2-D convolution block factory from a weight tensor, an optional bias, and the
	 * stride and zero-padding of the convolution, both applied to the height and the width alike:
	 * the computation of PyTorch's {@code Conv2d(in, out, kernel, stride, padding)}. The
	 * output-channel count and the square kernel's size are read from the weight's
	 * {@code [out_channels, in_channels, kernel, kernel]} shape, and the batch and spatial extent
	 * from the stage's {@code [batch, in_channels, height, width]} input shape.
	 *
	 * @param args {@code (weight, bias, stride, padding)} or {@code (weight, stride, padding)}
	 *             when the convolution has no bias
	 * @return a factory that creates the convolution for a 4-D
	 *         {@code [batch, channels, height, width]} input shape
	 * @see org.almostrealism.layers.ConvolutionLayerFeatures#convolution2d(TraversalPolicy,
	 *      PackedCollection, PackedCollection, int, int, io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, Block> callConv2d(List<Object> args) {
		ConvolutionArguments conv = new ConvolutionArguments("conv2d", 2, args,
				"[out_channels, in_channels, kernel, kernel]", "stride", "padding");
		int inChannels = conv.weightLength(1);
		return inputShape -> {
			conv.checkInput(inputShape, inChannels);
			return convolution2d(inputShape, conv.weights(), conv.bias(), conv.setting(0), conv.setting(1));
		};
	}

	/**
	 * Builds a 1-D transposed convolution block factory — the upsampling counterpart of
	 * {@code conv1d} — from a weight tensor, an optional bias, and the stride, padding and output
	 * padding of the convolution. Every input sample adds its value times the kernel into a
	 * {@code kernel}-long window of the output, the windows {@code stride} apart; {@code padding}
	 * samples are then trimmed from each end and {@code output_padding} samples added to the
	 * right, so the output is {@code (length - 1) * stride - 2 * padding + kernel + output_padding}
	 * long. The channel counts and kernel size are read from the weight's
	 * {@code [in_channels, out_channels, kernel]} shape (the layout of a PyTorch
	 * {@code ConvTranspose1d} weight) and the batch and length from the stage's
	 * {@code [batch, in_channels, length]} input shape, so the call names only what the shapes
	 * cannot.
	 *
	 * @param args {@code (weight, bias, stride, padding, output_padding)} or
	 *             {@code (weight, stride, padding, output_padding)} when the convolution has no bias
	 * @return a factory that creates the transposed convolution for a 3-D
	 *         {@code [batch, channels, length]} input shape
	 * @see org.almostrealism.layers.ConvolutionLayerFeatures#convTranspose1d
	 */
	private Function<TraversalPolicy, Block> callConvTranspose1d(List<Object> args) {
		ConvolutionArguments conv = new ConvolutionArguments("conv_transpose1d", 1, args,
				"[in_channels, out_channels, kernel]", "stride", "padding", "output_padding");
		int inChannels = conv.weightLength(0);
		int outChannels = conv.weightLength(1);
		int kernelSize = conv.weightLength(2);
		return inputShape -> {
			conv.checkInput(inputShape, inChannels);
			return convTranspose1d(inputShape.length(0), inChannels, outChannels,
					inputShape.length(2), kernelSize, conv.setting(0), conv.setting(1),
					conv.setting(2), conv.weights(), conv.bias());
		};
	}

	/**
	 * The evaluated arguments of a convolution built-in: the weight, with two channel axes and one
	 * axis per spatial axis of the convolution, the bias, which a call may leave out, and the
	 * integer settings that follow them — the stride and padding, and for a transposed convolution
	 * its output padding. A call carries the bias exactly when it has one argument more than the
	 * weight and the settings alone.
	 */
	private static final class ConvolutionArguments {
		/** The built-in name, for error messages. */
		private final String name;

		/** The number of spatial axes the convolution slides along: 1 or 2. */
		private final int spatialAxes;

		/** The weight, whose axes give the channel counts and the kernel size. */
		private final PackedCollection weights;

		/** The bias, or {@code null} for a convolution without one. */
		private final PackedCollection bias;

		/** The integer settings, in call order. */
		private final int[] settings;

		/**
		 * Reads a convolution call's arguments.
		 *
		 * @param name         the built-in name, for error messages
		 * @param spatialAxes  the number of spatial axes the convolution slides along
		 * @param args         the evaluated arguments
		 * @param weightLayout the weight's axes, for error messages
		 * @param settingNames the integer settings that follow the weight and the bias, in order
		 * @throws PdslParseException if the argument count fits neither form, or the weight does
		 *                            not have two axes more than the spatial axes
		 */
		private ConvolutionArguments(String name, int spatialAxes, List<Object> args,
									 String weightLayout, String... settingNames) {
			String settingList = String.join(", ", settingNames);
			if (args.size() != settingNames.length + 1 && args.size() != settingNames.length + 2) {
				throw new PdslParseException(name + "() expects (weight, bias, " + settingList
						+ ") or (weight, " + settingList + "), got " + args.size());
			}

			this.name = name;
			this.spatialAxes = spatialAxes;
			this.weights = (PackedCollection) args.get(0);
			this.bias = args.size() == settingNames.length + 2 ? (PackedCollection) args.get(1) : null;
			this.settings = new int[settingNames.length];
			int first = args.size() - settingNames.length;
			for (int i = 0; i < settings.length; i++) {
				settings[i] = toInt(args.get(first + i));
			}

			if (weights.getShape().getDimensions() != spatialAxes + 2) {
				throw new PdslParseException(name + "() weight must be " + weightLayout
						+ ", got " + weights.getShape());
			}
		}

		/**
		 * Returns the weight, whose axes give the channel counts and the kernel size.
		 *
		 * @return the weight
		 */
		private PackedCollection weights() {
			return weights;
		}

		/**
		 * Returns the bias.
		 *
		 * @return the bias, or {@code null} for a convolution without one
		 */
		private PackedCollection bias() {
			return bias;
		}

		/**
		 * Returns the weight's length along one axis.
		 *
		 * @param axis the axis
		 * @return the weight's length along {@code axis}
		 */
		private int weightLength(int axis) {
			return weights.getShape().length(axis);
		}

		/**
		 * Returns one of the integer settings.
		 *
		 * @param index the setting's position among the settings, in call order
		 * @return the setting
		 */
		private int setting(int index) {
			return settings[index];
		}

		/**
		 * Checks a stage's input shape: {@code [batch, channels, length]} for one spatial axis and
		 * {@code [batch, channels, height, width]} for two, with as many channels as the weight
		 * takes.
		 *
		 * @param inputShape the stage's input shape
		 * @param channels   the number of input channels the weight takes
		 * @throws PdslParseException if the shape does not have two axes more than the spatial
		 *                            axes, or its channel count differs
		 */
		private void checkInput(TraversalPolicy inputShape, int channels) {
			if (inputShape.getDimensions() != spatialAxes + 2) {
				throw new PdslParseException(name + "() expects a "
						+ (spatialAxes == 1 ? "[batch, channels, length]" : "[batch, channels, height, width]")
						+ " input shape, got " + inputShape);
			}
			if (inputShape.length(1) != channels) {
				throw new PdslParseException(name + "() weight expects " + channels
						+ " input channels but the input shape " + inputShape + " has " + inputShape.length(1));
			}
		}
	}

	/**
	 * Builds an RMSNorm layer factory: every run of {@code n} consecutive input features, where
	 * {@code n} is the length of the last axis of the weights, is divided by its root mean square
	 * (with {@code epsilon} added to the mean square), then scaled by the weights and, when biases
	 * are given, shifted by them.
	 *
	 * @param args {@code (weights, epsilon)}, or {@code (weights, biases, epsilon)} where the
	 *             biases may be {@code null} for none
	 * @return A shape-dependent {@link CellularLayer} factory
	 * @see org.almostrealism.layers.NormalizationLayerFeatures#rmsnorm(TraversalPolicy,
	 *      PackedCollection, PackedCollection, double, io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, CellularLayer> callRmsnorm(List<Object> args) {
		if (args.size() != 2 && args.size() != 3) {
			throw new PdslParseException("rmsnorm() expects (weights, epsilon) or "
					+ "(weights, biases, epsilon), got " + args.size() + " arguments");
		}
		PackedCollection weights = (PackedCollection) args.get(0);
		PackedCollection biases = args.size() == 3 ? (PackedCollection) args.get(1) : null;
		double epsilon = toDouble(args.get(args.size() - 1));
		return shape -> rmsnorm(shape, weights, biases, epsilon);
	}

	/**
	 * Builds a LayerNorm layer factory: every run of {@code n} consecutive input features, where
	 * {@code n} is the number of weights, is shifted to zero mean and divided by its standard
	 * deviation (with {@code epsilon} added to the variance), then scaled by the weights and, when
	 * biases are given, shifted by them. Binding {@code head_dim} weights normalizes each head's row
	 * of a {@code [batch, heads, seq_len, head_dim]} query or key tensor on its own.
	 *
	 * @param args {@code (weights, biases, epsilon)}; the biases may be {@code null} for none
	 * @return a factory that creates the normalization for any input made of whole runs of
	 *         {@code n} features
	 * @see org.almostrealism.layers.NormalizationLayerFeatures#norm(PackedCollection,
	 *      PackedCollection, double, io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, CellularLayer> callLayernorm(List<Object> args) {
		if (args.size() != 3) {
			throw new PdslParseException(
					"layernorm() expects 3 arguments (weights, biases, epsilon), got " + args.size());
		}
		PackedCollection weights = (PackedCollection) args.get(0);
		PackedCollection biases = (PackedCollection) args.get(1);
		if (weights == null) {
			throw new PdslParseException("layernorm() weights are required; they set the length of "
					+ "the normalized runs");
		}
		int size = weights.getShape().getTotalSize();
		if (biases != null && biases.getShape().getTotalSize() != size) {
			throw new PdslParseException("layernorm() biases " + biases.getShape()
					+ " do not match the weights " + weights.getShape());
		}
		Function<TraversalPolicy, CellularLayer> norm = norm(weights, biases, toDouble(args.get(2)));
		return shape -> {
			if (shape.getTotalSize() % size != 0) {
				throw new PdslParseException("layernorm() normalizes runs of " + size
						+ " features, which do not tile the input shape " + shape);
			}
			return norm.apply(shape);
		};
	}

	/**
	 * Builds a channel-first GroupNorm layer factory, PyTorch's {@code GroupNorm}: the channels of a
	 * {@code [batch, channels, ...]} input are split into {@code groups} groups, each group is
	 * normalized over its channels and positions, and each channel is then scaled and shifted by its
	 * own weight and bias.
	 *
	 * <p>This is the group normalization of
	 * {@link org.almostrealism.layers.NormalizationLayerFeatures#norm(TraversalPolicy, int, int,
	 * PackedCollection, PackedCollection, double, boolean, io.almostrealism.compute.ComputeRequirement...)
	 * norm} over the features of each batch entry, with per-channel parameters.</p>
	 *
	 * @param args {@code (groups, weights, biases, epsilon)}; the weights and biases hold one value
	 *             per channel and either may be {@code null} for none
	 * @return a factory that creates the normalization for a {@code [batch, channels, ...]} input
	 * @throws IllegalArgumentException when the factory is applied to an input without an axis after
	 *                                  its channels, or with channels the groups do not divide, or
	 *                                  when a parameter does not hold one value per channel
	 */
	private Function<TraversalPolicy, CellularLayer> callGroupNorm(List<Object> args) {
		if (args.size() != 4) {
			throw new PdslParseException(
					"group_norm() expects 4 arguments (groups, weights, biases, epsilon), got " + args.size());
		}
		int groups = toInt(args.get(0));
		PackedCollection weights = (PackedCollection) args.get(1);
		PackedCollection biases = (PackedCollection) args.get(2);
		double epsilon = toDouble(args.get(3));
		return shape -> {
			if (shape.getDimensions() < 3) {
				throw new IllegalArgumentException("group_norm() requires a [batch, channels, ...] input, not " + shape);
			}

			int channels = shape.length(1);
			if (groups < 1 || channels % groups != 0) {
				throw new IllegalArgumentException(groups + " groups do not divide " + channels + " channels");
			}

			for (PackedCollection parameter : new PackedCollection[] { weights, biases }) {
				if (parameter != null && parameter.getShape().getTotalSize() != channels) {
					throw new IllegalArgumentException("group_norm() of " + channels
							+ " channels requires one parameter per channel, not " + parameter.getShape());
				}
			}

			int features = Math.toIntExact(shape.getTotalSizeLong() / shape.length(0));
			return norm(shape, features, groups, weights, biases, epsilon, false);
		};
	}

	/**
	 * Builds a DynamicTanh (DyT) normalization layer factory: every input element becomes
	 * {@code weight * tanh(alpha * x) + bias}, the weights and biases applying to every run of
	 * {@code n} consecutive features, where {@code n} is their length. DyT stands in for a statistical
	 * normalization such as LayerNorm or RMSNorm but computes no statistic over the run, so it is one
	 * element-wise stage. Binding {@code head_dim} weights normalizes every head row of a
	 * {@code [batch, heads, seq_len, head_dim]} query or key tensor; binding {@code dim} weights
	 * normalizes every position of a {@code [batch, seq_len, dim]} sequence.
	 *
	 * <p>The normalization checks its own parameters against the input shape when the stage is
	 * placed: a missing alpha, or weights and biases whose runs do not tile the input, are rejected
	 * there (see {@link org.almostrealism.layers.NormalizationLayerFeatures#dynamicTanhSize}).</p>
	 *
	 * @param args {@code (alpha, weights, biases)}: the scale inside the tanh, either one value
	 *             ({@code [1]}) or one per feature, and the per-feature output scale and shift, either of
	 *             which may be {@code null} for none
	 * @return a factory that creates the normalization for any input made of whole runs of
	 *         {@code n} features
	 * @see org.almostrealism.layers.NormalizationLayerFeatures#dynamicTanh(PackedCollection,
	 *      PackedCollection, PackedCollection, io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, CellularLayer> callDynamicTanh(List<Object> args) {
		if (args.size() != 3) {
			throw new PdslParseException(
					"dynamic_tanh() expects 3 arguments (alpha, weights, biases), got " + args.size());
		}
		return dynamicTanh((PackedCollection) args.get(0),
				(PackedCollection) args.get(1), (PackedCollection) args.get(2));
	}

	/**
	 * Builds a softmax activation block: one distribution per row of a {@code [rows, size]}
	 * input, computed over the last axis with the per-row maximum subtracted first so large
	 * logits (attention scores, vocabulary logits) do not overflow.
	 *
	 * @param args Must be empty
	 * @return A factory that creates the row-wise softmax layer for any input of at least two dimensions
	 */
	private Function<TraversalPolicy, CellularLayer> callSoftmax(List<Object> args) {
		if (!args.isEmpty()) {
			throw new PdslParseException(
					"softmax() expects 0 arguments, got " + args.size());
		}
		return shape -> {
			if (shape.getDimensions() < 2) {
				throw new PdslParseException(
						"softmax() expects a [rows, size] input shape, got " + shape);
			}
			return softmax(shape, true);
		};
	}

	/**
	 * Builds a log-softmax activation block: the log of the softmax of each row of a
	 * {@code [rows, size]} input, {@code (x - m) - log(sum(exp(x - m)))} over the last axis where
	 * {@code m} is the row maximum, so that the exponentials of every output row sum to one. A
	 * classifier or language model ends in this stage when its loss is the negative log-likelihood of
	 * the target class at each row.
	 *
	 * <p>The input must have exactly two axes, because the layer normalizes over everything after the
	 * first axis: a {@code [batch, positions, classes]} tensor is laid out as
	 * {@code [batch * positions, classes]} rows with {@code reshape} first. Subtracting the row maximum
	 * before the exponential keeps every exponent at or below zero, so the log-probabilities stay
	 * finite even when a row's largest logit is beyond the exponential's single-precision range
	 * (about 88).</p>
	 *
	 * @param args must be empty
	 * @return a factory that creates the row-wise log-softmax layer for a {@code [rows, size]} input
	 * @see org.almostrealism.layers.ActivationFeatures#logSoftmax(TraversalPolicy,
	 *      io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, CellularLayer> callLogSoftmax(List<Object> args) {
		if (!args.isEmpty()) {
			throw new PdslParseException(
					"log_softmax() expects 0 arguments, got " + args.size());
		}
		return shape -> {
			if (shape.getDimensions() != 2) {
				throw new PdslParseException(
						"log_softmax() expects a [rows, size] input shape, got " + shape);
			}
			return logSoftmax(shape);
		};
	}

	/**
	 * Builds a token-embedding block factory: every input value is a row index into a
	 * {@code [vocab, dim]} table and is replaced by that row, so an input of shape {@code s} becomes
	 * {@code s} with a trailing {@code dim} axis — {@code [seq_len]} token ids become
	 * {@code [seq_len, dim]} vectors. The table is a registered weight of the layer, so the backward
	 * pass accumulates the output gradient of every position into the row that position selected;
	 * the ids are indices and receive no gradient.
	 *
	 * <p>The table is checked by the layer itself when the stage is placed, as it is for a Java
	 * caller: a table that is not two-dimensional is an {@link IllegalArgumentException}.</p>
	 *
	 * @param args one argument: the {@code [vocab, dim]} table, a bound tensor
	 * @return a factory that creates the embedding for any input shape of token ids
	 * @see org.almostrealism.layers.LayerFeatures#embedding(TraversalPolicy, PackedCollection,
	 *      io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, CellularLayer> callEmbedding(List<Object> args) {
		if (args.size() != 1) {
			throw new PdslParseException(
					"embedding() expects 1 argument (table), got " + args.size());
		}
		if (!(args.get(0) instanceof PackedCollection)) {
			throw new PdslParseException("embedding() table must be a bound tensor, got "
					+ (args.get(0) == null ? "null" : args.get(0).getClass().getSimpleName()));
		}
		PackedCollection table = (PackedCollection) args.get(0);
		return inputShape -> embedding(inputShape, table);
	}

	/**
	 * Builds a block factory that duplicates every row of a {@code [rows, size]} input
	 * {@code n} consecutive times, producing {@code [rows * n, size]}. With {@code n == 1}
	 * the stage is a pass-through and adds no computation.
	 *
	 * @param args one argument: the integer copy count {@code n}
	 * @return a factory that creates the duplication for any 2-D input shape
	 * @see org.almostrealism.layers.LayerFeatures#repeatEach
	 */
	private Function<TraversalPolicy, Block> callRepeatEach(List<Object> args) {
		if (args.size() != 1) {
			throw new PdslParseException(
					"repeat_each() expects 1 argument (n), got " + args.size());
		}
		int n = toInt(args.get(0));
		if (n == 1) {
			return inputShape -> {
				if (inputShape.getDimensions() != 2) {
					throw new PdslParseException(
							"repeat_each() expects a [rows, size] input shape, got " + inputShape);
				}
				return passThrough(inputShape);
			};
		}
		return inputShape -> repeatEach(inputShape, n);
	}

	/**
	 * Builds a block factory for one of the two row operations on a caller-owned
	 * {@code [rows, size]} cache, from their shared arguments: the cache, which is state declared
	 * in a {@code state} block and persists across forward passes, and the row position
	 * (shape {@code [1]}).
	 * <ul>
	 *   <li>{@code cache_write(cache, position)} writes the stage input into row
	 *       {@code position mod rows} and passes the input through unchanged, which is how a
	 *       key/value cache is filled one token at a time.</li>
	 *   <li>{@code cache_read(cache, position)} outputs row {@code position mod rows} as a
	 *       {@code [size]} vector without reading the stage input, which is how a recurrent
	 *       layer reads back the hidden state an earlier forward pass wrote.</li>
	 * </ul>
	 * The rows form a ring, so a key/value cache written at positions past its row count keeps
	 * the most recent {@code rows} entries.
	 *
	 * @param name      the built-in name, for error messages
	 * @param args      two arguments: the cache collection and the row position
	 * @param operation the row operation to build for the stage's input shape
	 * @return a factory that creates the row operation for the stage's input shape
	 * @see org.almostrealism.layers.LayerFeatures#cacheWrite
	 * @see org.almostrealism.layers.LayerFeatures#cacheRead
	 */
	private Function<TraversalPolicy, Block> callCacheRow(String name, List<Object> args,
																 CacheRowOperation operation) {
		if (args.size() != 2) {
			throw new PdslParseException(
					name + "() expects 2 arguments (cache, position), got " + args.size());
		}
		CollectionProducer cache = normalizeToProducer(args.get(0), null,
				name + "() cache");
		CollectionProducer position = normalizeToProducer(args.get(1),
				shape(1), name + "() position");
		return inputShape -> operation.create(inputShape, cache, position);
	}

	/** A block over one row of a caller-owned cache: a cache write or a cache read. */
	@FunctionalInterface
	private interface CacheRowOperation {
		/**
		 * Builds the block.
		 *
		 * @param inputShape the stage's input shape
		 * @param cache      the {@code [rows, size]} cache
		 * @param position   the row position, shape {@code [1]}
		 * @return the block operating on row {@code position} of {@code cache}
		 */
		Block create(TraversalPolicy inputShape, CollectionProducer cache, CollectionProducer position);
	}

	/**
	 * Builds a batched matrix product of the stage's {@code [batch, heads, queries, dim]} input with
	 * a second {@code [batch, heads, keys, dim]} operand, the two multiplications parallel (full-
	 * sequence) attention is built from: the query-key scores {@code Q Kᵀ} (with {@code transpose}
	 * true, contracting the shared {@code dim} axis to give {@code [batch, heads, queries, keys]})
	 * and the context {@code A V} (with {@code transpose} false, the input being the attention
	 * weights {@code [batch, heads, queries, keys]} and the operand the values, contracting the key
	 * axis to give {@code [batch, heads, queries, dim]}).
	 *
	 * <p>The operand is either a tensor (a bound collection or a producer), which enters the product
	 * as a constant, or a branch the calling layer has split off — {@code branch keys { ... }} —
	 * whose output is the product's second operand: the branch runs before the stage that reads it,
	 * and a backward pass carries the product's gradient with respect to the operand back into the
	 * branch. This is how a self-attention layer computes its keys and values from its own input and
	 * still trains them. A branch's output feeds one product: because {@code compose} wires the
	 * branch in by replacing the branch's forward receptor, a second product reading the same branch
	 * would silently displace the first product's consumer, so a branch already consumed as an
	 * operand (tracked in {@code consumedBranchOperands}) is rejected rather than overwritten.</p>
	 *
	 * @param args                   two arguments: the second operand (a bound tensor, a producer or
	 *                               a branch) and the boolean {@code transpose}, true to transpose the
	 *                               operand's last two axes before the product
	 * @param consumedBranchOperands the branches already consumed as an operand in this build; a
	 *                               branch operand is added to it, and reuse of one is rejected
	 * @return a factory that creates the batched-product layer for a 4-D input shape
	 * @throws PdslParseException if the operand is a branch already consumed by another product
	 * @see org.almostrealism.algebra.MatrixFeatures#scaledDotProduct
	 * @see org.almostrealism.layers.LayerRoutingFeatures#compose(String, TraversalPolicy, Block,
	 *      TraversalPolicy, io.almostrealism.relation.Composition, io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, Block> callScaledDotProduct(
			List<Object> args, Set<Block> consumedBranchOperands) {
		if (args.size() != 2) {
			throw new PdslParseException(
					"scaled_dot_product() expects 2 arguments (other, transpose), got " + args.size());
		}
		if (!(args.get(1) instanceof Boolean)) {
			throw new PdslParseException("scaled_dot_product() transpose must be a boolean, got "
					+ (args.get(1) == null ? "null" : args.get(1).getClass().getSimpleName()));
		}
		boolean transpose = (Boolean) args.get(1);
		if (args.get(0) instanceof Block) {
			Block branch = (Block) args.get(0);
			if (!consumedBranchOperands.add(branch)) {
				throw new PdslParseException("scaled_dot_product() operand is a branch already consumed"
						+ " by another product; a branch feeds one product, so split a separate branch"
						+ " for each product that reads it");
			}
			return scaledDotProductLayer(branch.getOutputShape(), transpose, (inputShape, outputShape) ->
					compose("scaledDotProduct", inputShape, branch, outputShape,
							(input, other) -> scaledDotProduct(
									c(input), c(other), transpose)));
		}

		CollectionProducer other =
				normalizeToProducer(args.get(0), null, "scaled_dot_product() other");
		return scaledDotProductLayer(shape(other), transpose, (inputShape, outputShape) ->
				layer("scaledDotProduct", inputShape, outputShape,
						input -> scaledDotProduct(c(input), other, transpose)));
	}

	/**
	 * Builds the factory of a {@code scaled_dot_product} stage once its operand's shape is known,
	 * checking the operand and the stage's input shape against each other before the product layer
	 * is created.
	 *
	 * @param otherShape the operand's shape, {@code [batch, heads, seq, dim]}
	 * @param transpose  true for a {@code Q Kᵀ} product, false for an {@code A V} product
	 * @param product    creates the product layer for the checked input shape and its output shape
	 * @return a factory that creates the product layer for a compatible 4-D input shape
	 * @throws PdslParseException if the operand, or later the input shape, is not 4-D, or the two
	 *                            disagree on the batch, head or contracted axis
	 */
	private Function<TraversalPolicy, Block> scaledDotProductLayer(
			TraversalPolicy otherShape, boolean transpose,
			BiFunction<TraversalPolicy, TraversalPolicy, Block> product) {
		if (otherShape.getDimensions() != 4) {
			throw new PdslParseException(
					"scaled_dot_product() other must be [batch, heads, seq, dim], got " + otherShape);
		}
		int cols = transpose ? otherShape.length(2) : otherShape.length(3);
		// The input's last axis is the extent contracted against other: dim for a Q Kᵀ product
		// (transpose true) and keys for an A V product (transpose false).
		String expectedInput = transpose
				? "[batch, heads, queries, dim]"
				: "[batch, heads, queries, keys]";
		return inputShape -> {
			if (inputShape.getDimensions() != 4) {
				throw new PdslParseException("scaled_dot_product() expects a " + expectedInput
						+ " input shape, got " + inputShape);
			}
			// Batch/head axes and the contracted axis must agree rather than being reinterpreted.
			int contracted = transpose ? otherShape.length(3) : otherShape.length(2);
			if (inputShape.length(0) != otherShape.length(0)
					|| inputShape.length(1) != otherShape.length(1)
					|| inputShape.length(3) != contracted) {
				throw new PdslParseException("scaled_dot_product() input " + inputShape
						+ " is incompatible with other " + otherShape + " for transpose=" + transpose);
			}
			return product.apply(inputShape, shape(inputShape.length(0), inputShape.length(1),
					inputShape.length(2), cols));
		};
	}

	/**
	 * Evaluates a square root in configuration arithmetic, for expressions such as
	 * {@code scale(1 / sqrt(head_size))}.
	 *
	 * @param args one numeric argument
	 * @return the square root as a {@link Double}
	 */
	private Double callSqrt(List<Object> args) {
		if (args.size() != 1) {
			throw new PdslParseException("sqrt() expects 1 argument, got " + args.size());
		}
		return Math.sqrt(toDouble(args.get(0)));
	}

	/**
	 * Builds an activation block for the given activation type name.
	 *
	 * @param type One of {@code "silu"}, {@code "relu"}, {@code "gelu"} (the tanh approximation),
	 *             {@code "gelu_erf"} (the exact form), {@code "sigmoid"} or {@code "tanh_act"}
	 * @return The corresponding activation {@link Block}
	 */
	private Function<TraversalPolicy, CellularLayer> callActivation(String type) {
		switch (type) {
			case "silu": return silu();
			case "relu": return relu();
			case "gelu": return gelu();
			case "gelu_erf": return geluErf();
			case "sigmoid": return sigmoid();
			case "tanh_act": return tanh();
			default:
				throw new PdslParseException("Unknown activation: " + type);
		}
	}

	/**
	 * Builds an element-wise trigonometric block factory ({@code cos} or {@code sin}), applying the
	 * function to every element of the input and preserving its shape. The sine and cosine
	 * computations each define their own producer-level derivative, so a block built from one
	 * differentiates through its activation in a backward pass. These are the building blocks of a
	 * Fourier feature projection, where a frequency-scaled projection is split into its cosine and
	 * sine components.
	 *
	 * @param name the function, {@code "cos"} or {@code "sin"}
	 * @param args the call arguments, which must be empty
	 * @return a factory that creates the trigonometric layer for any input shape
	 */
	private Function<TraversalPolicy, Block> callTrigonometric(String name, List<Object> args) {
		if (!args.isEmpty()) {
			throw new PdslParseException(name + "() expects no arguments, got " + args.size());
		}
		return inputShape -> layer(name, inputShape, inputShape,
				input -> "cos".equals(name) ? cos(c(input)) : sin(c(input)));
	}

	/**
	 * Builds a learnable Snake activation block factory with per-channel parameters:
	 * {@code f(x) = x + (1 / beta) * sin^2(alpha * x)}, applied element-wise with each channel's
	 * own {@code alpha} and {@code beta}. Snake is the periodic activation the neural audio codecs
	 * (Descript, Stable Audio) use in place of a rectifier, so its harmonics track the signal's
	 * pitch. {@code alpha} and {@code beta} are {@code [channels]} vectors indexed by axis 1 of the
	 * {@code [batch, channels, length]} input.
	 *
	 * @param args two arguments: the per-channel {@code alpha} and {@code beta} tensors
	 * @return a factory that creates the Snake activation for any {@code [batch, channels, length]}
	 *         input shape
	 * @see org.almostrealism.layers.ActivationFeatures#snake(PackedCollection, PackedCollection,
	 *      io.almostrealism.compute.ComputeRequirement...)
	 */
	private Function<TraversalPolicy, CellularLayer> callSnake(List<Object> args) {
		if (args.size() != 2) {
			throw new PdslParseException(
					"snake() expects 2 arguments (alpha, beta), got " + args.size());
		}
		return snake((PackedCollection) args.get(0), (PackedCollection) args.get(1));
	}

	/**
	 * Builds a block factory that takes a contiguous part of the input. Two forms:
	 * <ul>
	 *   <li>{@code slice(offset, size)} takes {@code size} consecutive elements of a flat input,
	 *       starting at {@code offset}, as a {@code [size]} vector;</li>
	 *   <li>{@code slice([shape], p0, p1, ...)} takes the sub-tensor of the given shape whose first
	 *       element sits at position {@code (p0, p1, ...)} of an input with as many axes (see
	 *       {@link #callSliceAt}).</li>
	 * </ul>
	 *
	 * @param args {@code (offset, size)}, or a shape followed by one position per axis
	 * @return a factory that creates the slice for the input shape where it is placed
	 */
	private Function<TraversalPolicy, Block> callSlice(List<Object> args) {
		if (!args.isEmpty() && args.get(0) instanceof TraversalPolicy) {
			return callSliceAt((TraversalPolicy) args.get(0), toInts(args.subList(1, args.size())));
		}
		if (args.size() == 2) {
			int offset = toInt(args.get(0));
			int size = toInt(args.get(1));
			return
					(inputShape -> subset(inputShape, shape(size), offset));
		}
		throw new PdslParseException("slice() expects (offset, size) or ([shape], position...), got "
				+ args.size() + " arguments");
	}

	/**
	 * Builds a block factory that takes the sub-tensor of {@code shape} whose first element sits at
	 * {@code position} of the input: {@code slice([batch, seq_len, 1, dim], 0, 0, 1, 0)} takes the
	 * second of the three {@code dim}-wide sections of a {@code [batch, seq_len, 3, dim]} input, the
	 * way a fused query/key/value projection is separated into its keys. The input must have as many
	 * axes as the shape, and the sub-tensor must lie inside it.
	 *
	 * @param shape    the extent of the sub-tensor
	 * @param position the input coordinates of the sub-tensor's first element, one per axis
	 * @return a factory that creates the slice for the input shape where it is placed
	 * @see org.almostrealism.layers.LayerFeatures#subset(TraversalPolicy, TraversalPolicy, int...)
	 */
	private Function<TraversalPolicy, Block> callSliceAt(TraversalPolicy shape, int[] position) {
		if (position.length != shape.getDimensions()) {
			throw new PdslParseException("slice() of " + shape + " expects one position per axis, got "
					+ position.length);
		}
		return inputShape -> {
			if (inputShape.getDimensions() != shape.getDimensions()) {
				throw new PdslParseException("slice() of " + shape + " expects an input with "
						+ shape.getDimensions() + " axes, got " + inputShape);
			}
			for (int axis = 0; axis < position.length; axis++) {
				if (position[axis] < 0 || position[axis] + shape.length(axis) > inputShape.length(axis)) {
					throw new PdslParseException("slice() of " + shape + " at position "
							+ Arrays.toString(position) + " does not lie inside the input shape " + inputShape);
				}
			}
			return subset(inputShape, shape, position);
		};
	}

	/**
	 * Builds a block factory that reorders the axes of the input: output axis {@code i} is input
	 * axis {@code order[i]}. {@code permute(0, 2, 1, 3)} turns a {@code [batch, seq_len, heads,
	 * head_dim]} projection into one row per head, {@code [batch, heads, seq_len, head_dim]}, and the
	 * same call turns it back.
	 *
	 * @param args the axis order: one integer per input axis, naming each axis exactly once
	 * @return a factory that creates the permutation for an input with as many axes as the order names
	 * @see org.almostrealism.layers.LayerFeatures#permute(TraversalPolicy, int...)
	 */
	private Function<TraversalPolicy, Block> callPermute(List<Object> args) {
		if (args.isEmpty()) {
			throw new PdslParseException("permute() expects the axis order, got no arguments");
		}
		int[] order = toInts(args);
		boolean[] named = new boolean[order.length];
		for (int axis : order) {
			if (axis < 0 || axis >= order.length || named[axis]) {
				throw new PdslParseException("permute() expects each of the axes 0 to " + (order.length - 1)
						+ " exactly once, got " + Arrays.toString(order));
			}
			named[axis] = true;
		}
		return inputShape -> {
			if (inputShape.getDimensions() != order.length) {
				throw new PdslParseException("permute() orders " + order.length
						+ " axes but the input shape " + inputShape + " has " + inputShape.getDimensions());
			}
			return permute(inputShape, order);
		};
	}

	/**
	 * Builds a lerp (linear interpolation) layer from a hidden-size argument.
	 *
	 * @param args one integer argument: hidden_size
	 * @return a factory that creates the lerp layer for any (3 * hidden_size) input shape
	 */
	private Function<TraversalPolicy, Block> callLerp(List<Object> args) {
		if (args.size() == 1) {
			int hiddenSize = toInt(args.get(0));
			return 
					(inputShape -> lerpLayer(inputShape, hiddenSize));
		}
		throw new PdslParseException(
				"lerp() expects 1 argument (hidden_size), got " + args.size());
	}

	/**
	 * Builds a reshape block from one or two shape arguments.
	 *
	 * @param args Shape arguments: output shape only, or input shape then output shape
	 * @return A reshape {@link Block}, or a {@link Function} factory of one when only the
	 *         output shape is given and the input shape is supplied later
	 */
	// Returns Object because the two forms genuinely differ: the one-argument form defers to a
	// Function<TraversalPolicy, Block> (the input shape is supplied later) while the two-argument
	// form already has both shapes and returns a Block directly. Both are valid dispatch results.
	private Object callReshape(List<Object> args) {
		if (args.size() == 1 && args.get(0) instanceof TraversalPolicy) {
			TraversalPolicy outputShape = (TraversalPolicy) args.get(0);
			return (Function<TraversalPolicy, Block>)
					(inputShape -> reshape(inputShape, outputShape));
		} else if (args.size() == 2
				&& args.get(0) instanceof TraversalPolicy
				&& args.get(1) instanceof TraversalPolicy) {
			TraversalPolicy inputShape = (TraversalPolicy) args.get(0);
			TraversalPolicy outputShape = (TraversalPolicy) args.get(1);
			return reshape(inputShape, outputShape);
		}
		throw new PdslParseException(
				"reshape() expects 1 or 2 shape arguments, got " + args.size());
	}

	/**
	 * Constructs a {@link TraversalPolicy} from a variable number of integer dimension arguments.
	 *
	 * @param args Evaluated integer dimension values
	 * @return The corresponding traversal policy
	 */
	private TraversalPolicy callShape(List<Object> args) {
		return shape(toInts(args));
	}

	/**
	 * Creates a zero-copy sub-view of a {@link PackedCollection} using
	 * {@link PackedCollection#range(TraversalPolicy, int)}.
	 *
	 * @param args [source: PackedCollection, shape: TraversalPolicy, offset: int]
	 * @return a zero-copy {@link PackedCollection} view of the requested sub-region
	 */
	private PackedCollection callRange(List<Object> args) {
		if (args.size() == 3) {
			PackedCollection source = (PackedCollection) args.get(0);
			TraversalPolicy shape = (TraversalPolicy) args.get(1);
			int offset = toInt(args.get(2));
			return source.range(shape, offset);
		}
		throw new PdslParseException(
				"range() expects 3 arguments (source, shape, offset), got " + args.size());
	}

	/**
	 * Allocates a new collection of the given shape with every element zero: the storage a
	 * stateful layer writes on one forward pass and reads on later ones, such as the key and
	 * value caches of autoregressive attention. Each call allocates a distinct collection, so a
	 * model that calls {@code zeros} once per layer gives every layer its own state.
	 *
	 * @param args [shape: TraversalPolicy]
	 * @return the zero-filled collection
	 */
	private PackedCollection callZeros(List<Object> args) {
		if (args.size() != 1 || !(args.get(0) instanceof TraversalPolicy)) {
			throw new PdslParseException("zeros() expects one shape argument, such as zeros([rows, size])");
		}
		PackedCollection storage = new PackedCollection((TraversalPolicy) args.get(0));
		storage.clear();
		return storage;
	}

	/**
	 * Returns the sinusoidal position table of {@code length} positions, each {@code channels}
	 * wide: sines in the first half of each row and cosines in the second, the table a
	 * Whisper-style audio encoder adds to its features.
	 *
	 * @param args {@code (length, channels)}
	 * @return the producer of the {@code [length, channels]} table
	 * @see org.almostrealism.layers.LayerFeatures#sinusoidalPositions(int, int)
	 */
	private CollectionProducer callSinusoids(List<Object> args) {
		if (args.size() != 2) {
			throw new PdslParseException("sinusoids() expects (length, channels), got " + args.size()
					+ " arguments");
		}

		try {
			return sinusoidalPositions(toInt(args.get(0)), toInt(args.get(1)));
		} catch (IllegalArgumentException e) {
			throw new PdslParseException("sinusoids() " + e.getMessage());
		}
	}

	/**
	 * Builds a layer factory that adds a tensor to its input, repeated across the input's leading
	 * axes: the tensor's shape must be the input's trailing axes. With an axis,
	 * {@code add(offsets, axis)}, the offsets instead hold one value per batch entry and position
	 * along {@code axis}, {@code [batch, length(axis)]}, each added to every element at that
	 * position across the other non-batch axes: the shift-only counterpart of
	 * {@code modulate(factors, offsets, axis)}, as {@code scale(factors, axis)} is its scale-only one.
	 *
	 * <p>The sum is the same for offsets given as a tensor, which enter it as a constant, and as a
	 * branch, the sum's second operand, so a backward pass carries their gradient into the branch, as
	 * for {@link #callScaledDotProduct}; a branch feeds one operand.</p>
	 *
	 * @param args {@code (addend)}: a collection or a producer; or {@code (offsets, axis)}, the
	 *             offsets a collection, a producer or a branch
	 * @param consumedBranchOperands the branches already consumed as an operand in this build; a
	 *                               branch of offsets is added to it, and reuse of one is rejected
	 * @return a factory that creates the addition for an input whose trailing axes are the
	 *         addend's shape, or which has the axis
	 * @see org.almostrealism.layers.LayerFeatures#addBroadcast
	 */
	private Function<TraversalPolicy, CellularLayer> callAdd(List<Object> args, Set<Block> consumedBranchOperands) {
		if (args.size() == 2 && args.get(1) instanceof Number) {
			int axis = toInt(args.get(1));
			Block branch = args.get(0) instanceof Block ? (Block) args.get(0) : null;
			if (branch != null && !consumedBranchOperands.add(branch)) {
				throw new PdslParseException("add() offsets are a branch already consumed by another operand");
			}
			PdslAxisValues tensor = branch == null ? axisValues("add() offsets", args.get(0), axis) : null;
			return inputShape -> {
				Composition<PackedCollection> sum =
						(input, offsets) -> c(input).add(broadcast(inputShape, axis, offsets));
				if (branch != null) {
					PdslAxisValues.requireShape("add() offsets", branch.getOutputShape(), axis, inputShape);
					return compose("addAlongAxis", inputShape, branch, inputShape, sum);
				}
				CollectionProducer values = tensor.forInput(inputShape);
				return layer("addAlongAxis", inputShape, inputShape, input -> sum.compose(input, values));
			};
		}

		if (args.size() != 1) {
			throw new PdslParseException("add() expects one tensor, or offsets and an axis, got "
					+ args.size() + " arguments");
		}

		Function<TraversalPolicy, CellularLayer> factory =
				addBroadcast(normalizeToProducer(args.get(0), null, "add() tensor"));
		return inputShape -> {
			try {
				return factory.apply(inputShape);
			} catch (IllegalArgumentException e) {
				throw new PdslParseException("add() " + e.getMessage());
			}
		};
	}

}
