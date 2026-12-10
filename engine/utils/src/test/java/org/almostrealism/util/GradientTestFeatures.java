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

package org.almostrealism.util;

import io.almostrealism.compute.Process;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.IntFunction;

/**
 * Test features for gradient computation testing.
 */
public interface GradientTestFeatures extends CodeFeatures {

	/**
	 * Runs a gradient test with the given parameters.
	 *
	 * @param name the test name
	 * @param dim the dimension
	 * @param inputGenerator generates input collections
	 * @param operation the operation to test
	 * @param validate validation consumer
	 */
	default void runTest(String name, int dim,
						 IntFunction<PackedCollection> inputGenerator,
						 Factor<PackedCollection> operation,
						 BiConsumer<PackedCollection, PackedCollection> validate) {
		runTest(name, dim, inputGenerator, operation, validate, true, true);
	}

	/**
	 * Runs a gradient test with configurable fixed/variable input testing.
	 *
	 * @param name the test name
	 * @param dim the dimension
	 * @param inputGenerator generates input collections
	 * @param operation the operation to test
	 * @param validate validation consumer
	 * @param fixed whether to test with fixed input
	 * @param variable whether to test with variable input
	 */
	default void runTest(String name, int dim,
						 IntFunction<PackedCollection> inputGenerator,
						 Factor<PackedCollection> operation,
						 BiConsumer<PackedCollection, PackedCollection> validate,
						 boolean fixed, boolean variable) {
		if (fixed) {
			// TODO  Should use kernelTest
			log("Validating fixed input...");
			PackedCollection fixedInput = inputGenerator.apply(1);
			fixedInput = fixedInput.reshape(fixedInput.getShape().item());

			CollectionProducer p = cp(fixedInput);

			Producer<PackedCollection> c = operation.getResultant(p);
			PackedCollection out = c.get().evaluate();
			validate.accept(
					fixedInput.reshape(fixedInput.getShape().prependDimension(1)),
					out.reshape(out.getShape().prependDimension(1)));
		}

		if (variable) {
			log("Validating variable input...");
			PackedCollection variableInput = inputGenerator.apply(4);
			CollectionProducer x = x(-1, dim);

			Producer<PackedCollection> c = operation.getResultant(x);
			PackedCollection out = c.get().evaluate(variableInput);
			validate.accept(variableInput, out);
		}
	}

	/**
	 * Applies gradient transformation to delta and gradient collections.
	 *
	 * @param delta the delta collection
	 * @param gradient the gradient collection
	 * @return the resulting producer
	 */
	default Producer<PackedCollection> applyGradient(CollectionProducer delta,
													CollectionProducer gradient) {
		CollectionFeatures cf = CollectionFeatures.getInstance();
		int outSize = cf.shape(gradient).getTotalSize();
		int inSize = cf.shape(delta).getTotalSize() / outSize;
		return delta.reshape(outSize, inSize)
				.traverse(1)
				.multiply(gradient.reshape(outSize).traverse(1).repeat(inSize))
				.traverse(0)
				.enumerate(1, 1)
				.sum(1)
				.reshape(cf.shape(inSize))
				.each();
	}

	/**
	 * Computes the backwards pass for normalization with weights and bias.
	 *
	 * @param xGroup the input group
	 * @param gradient the gradient
	 * @param weights the weights, or null if none
	 * @param bias the bias, or null if none
	 * @return the result collection
	 */
	default PackedCollection normBackwards(PackedCollection xGroup,
										  PackedCollection gradient,
										  PackedCollection weights,
										  PackedCollection bias) {
		return normBackwards(xGroup, gradient, weights, bias, null);
	}

	/**
	 * Computes the expected input gradient of a group normalization, as
	 * {@link #normBackwards(PackedCollection, PackedCollection, PackedCollection, PackedCollection)}
	 * does, and also writes into {@code magnitudes}, when it is not {@code null}, the
	 * magnitude of the terms each element of that gradient is the difference of (see
	 * {@link #dlDxGroupMagnitude}). Comparisons of the gradient should allow for the
	 * rounding error of those terms.
	 *
	 * @param xGroup     the input values of the group
	 * @param gradient   the gradient of the loss with respect to the output
	 * @param weights    the scale applied after normalization, or {@code null}
	 * @param bias       the bias applied after normalization (does not affect the result)
	 * @param magnitudes receives the term magnitude of each element, or {@code null}
	 * @return the expected gradient of the loss with respect to the input
	 */
	default PackedCollection normBackwards(PackedCollection xGroup,
										  PackedCollection gradient,
										  PackedCollection weights,
										  PackedCollection bias,
										  PackedCollection magnitudes) {
		double eps = Hardware.getLocalHardware().epsilon();
		int groupSize = xGroup.getShape().getTotalSize();

		double muG = xGroup.doubleStream().sum() / groupSize;
		double varG = variance(cp(xGroup)).evaluate().toDouble();
		double stdG = Math.sqrt(varG + eps);

		PackedCollection xHatGroup = cp(xGroup).subtract(c(muG)).divide(c(stdG)).evaluate();

		cp(gradient).multiply(cp(xHatGroup)).evaluate();

		PackedCollection dLdHatXGroup;

		if (weights == null) {
			dLdHatXGroup = gradient;
		} else {
			dLdHatXGroup = cp(gradient).multiply(cp(weights)).evaluate();
		}

		double dLdHatXGroupMean = dLdHatXGroup.doubleStream().sum() / groupSize;
		PackedCollection dLdHatXGroupXHatGroup = cp(dLdHatXGroup).multiply(cp(xHatGroup)).evaluate();

		double dLdHatXGroupXHatGroupMean = dLdHatXGroupXHatGroup.doubleStream().sum() / groupSize;

		if (magnitudes != null) {
			dlDxGroupMagnitude(dLdHatXGroup, dLdHatXGroupMean, xHatGroup, dLdHatXGroupXHatGroupMean)
					.divide(c(stdG)).into(magnitudes.traverseEach()).evaluate();
		}

		return dlDxGroup(
					dLdHatXGroup, dLdHatXGroupMean,
					xHatGroup, dLdHatXGroupXHatGroupMean)
				.replace(v -> v / stdG);
	}

	/**
	 * Computes the gradient for a group with given count, output, and gradient.
	 *
	 * @param c the count
	 * @param o the output collection
	 * @param g the gradient collection
	 * @return the result collection
	 */
	default PackedCollection dlDxGroup(int c, PackedCollection o, PackedCollection g) {
		double eps = 1e-5;
		double muG = o.doubleStream().sum() / c;
		double varG = variance(cp(o)).evaluate().toDouble();
		double stdG = Math.sqrt(varG + eps);

		PackedCollection normalized =
				cp(o).subtract(c(muG))
						.divide(c(stdG))
						.evaluate();

		double gradientMean = g.doubleStream().sum() / c;
		PackedCollection gradientByInput = cp(g).multiply(cp(normalized)).evaluate();

		double gradientByInputMean = gradientByInput.doubleStream().sum() / c;
		return dlDxGroup(
				g, gradientMean, normalized, gradientByInputMean);
	}

	/**
	 * Computes the gradient for a group with normalized values.
	 *
	 * @param dLdHatXGroup the gradient of loss with respect to normalized input
	 * @param dLdHatXGroupMean the mean of dLdHatXGroup
	 * @param xHatGroup the normalized input
	 * @param dLdHatXGroupXHatGroupMean the mean of dLdHatXGroup * xHatGroup
	 * @return the result collection
	 */
	// TODO  Make private
	default PackedCollection dlDxGroup(PackedCollection dLdHatXGroup,
									  double dLdHatXGroupMean,
									  PackedCollection xHatGroup,
									  double dLdHatXGroupXHatGroupMean) {
		return cp(dLdHatXGroup)
				.subtract(c(dLdHatXGroupMean))
				.subtract(cp(xHatGroup).multiply(c(dLdHatXGroupXHatGroupMean)))
				.evaluate();
	}

	/**
	 * Returns, for each element of the gradient
	 * {@link #dlDxGroup(PackedCollection, double, PackedCollection, double)} computes from
	 * the same arguments, the sum of the magnitudes of the three terms that element is the
	 * difference of. Where those terms nearly cancel, the gradient is much smaller than
	 * the terms, and its rounding error is proportional to this sum rather than to the
	 * gradient itself.
	 *
	 * @param dLdHatXGroup the gradient of loss with respect to normalized input
	 * @param dLdHatXGroupMean the mean of dLdHatXGroup
	 * @param xHatGroup the normalized input
	 * @param dLdHatXGroupXHatGroupMean the mean of dLdHatXGroup * xHatGroup
	 * @return a producer of the term magnitude of each element
	 */
	default CollectionProducer dlDxGroupMagnitude(PackedCollection dLdHatXGroup,
												 double dLdHatXGroupMean,
												 PackedCollection xHatGroup,
												 double dLdHatXGroupXHatGroupMean) {
		return abs(cp(dLdHatXGroup))
				.add(c(Math.abs(dLdHatXGroupMean)))
				.add(abs(cp(xHatGroup)).multiply(c(Math.abs(dLdHatXGroupXHatGroupMean))));
	}

	/**
	 * Returns the largest output of any computation in the graph of a producer, other than a
	 * provider of existing memory. A reduced delta whose graph holds a computation larger
	 * than the forward function formed a Jacobian (or some other quadratic intermediate)
	 * where the derivative rules should have passed a weight or a tangent through instead.
	 *
	 * @param node the producer or process to start from
	 * @return the largest total size of any computed collection in the graph
	 */
	default long largestComputation(Object node) {
		return largestComputation(node, Collections.newSetFromMap(new IdentityHashMap<>()));
	}

	/**
	 * Returns the largest output of any computation in the graph of a node that has not been
	 * visited, visiting each node of a shared subgraph once. Every node reached is added to
	 * {@code visited}, so a caller can also inspect which computations the graph contains.
	 *
	 * @param node    the producer or process to start from
	 * @param visited the nodes already visited, compared by identity, to which each node reached
	 *                is added
	 * @return the largest total size of any computed collection in the unvisited graph
	 */
	default long largestComputation(Object node, Set<Object> visited) {
		if (node == null || !visited.add(node)) return 0;

		long largest = node instanceof CollectionProducer && !((CollectionProducer) node).isProvider() ?
				((CollectionProducer) node).getShape().getTotalSizeLong() : 0;

		if (node instanceof Process) {
			for (Object child : ((Process<?, ?>) node).getChildren()) {
				largest = Math.max(largest, largestComputation(child, visited));
			}
		}

		return largest;
	}
}
