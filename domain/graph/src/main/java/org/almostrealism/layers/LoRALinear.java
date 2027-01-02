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

package org.almostrealism.layers;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Factor;
import io.almostrealism.uml.Named;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.RandomProducer;
import org.almostrealism.graph.Cell;
import org.almostrealism.hardware.OperationList;

import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

/**
 * Low-Rank Adaptation (LoRA) layer for parameter-efficient fine-tuning.
 *
 * <p>LoRA adds trainable low-rank matrices A and B to a frozen base layer,
 * allowing efficient fine-tuning without modifying the original weights.
 * The output is computed as:</p>
 *
 * <pre>
 * output = base(x) + (alpha / rank) * x @ A @ B
 * </pre>
 *
 * <p>Where:</p>
 * <ul>
 *   <li>base(x) is the output from the frozen base layer</li>
 *   <li>A has shape [inputSize, rank] - initialized from Gaussian</li>
 *   <li>B has shape [rank, outputSize] - initialized to zeros</li>
 *   <li>alpha is a scaling factor (typically 2 * rank)</li>
 *   <li>rank is the low-rank dimension (e.g., 4, 8, 16)</li>
 * </ul>
 *
 * <p>This layer never trains its base: only A and B are among its {@link #getWeights() weights},
 * so its own backward pass forms no gradient for the base weight or bias. It does not freeze
 * them either, because they belong to the caller and may be shared with other layers; a model
 * that adapts a base it owns, and wants every layer sharing that base to leave it unchanged,
 * {@link org.almostrealism.model.Model#freeze(java.util.Collection) freezes} the base itself.</p>
 *
 * <p>The key benefits of LoRA:</p>
 * <ul>
 *   <li>Only ~0.1-1% of base parameters need to be trained</li>
 *   <li>Base model weights remain frozen, preserving original capabilities</li>
 *   <li>Multiple LoRA adaptations can be stored and swapped efficiently</li>
 *   <li>LoRA weights can be merged into base for deployment (no runtime overhead)</li>
 * </ul>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * // Load pre-trained dense layer
 * PackedCollection baseWeights = stateDict.get("layer.weight");
 * PackedCollection baseBias = stateDict.get("layer.bias");
 *
 * // Wrap with LoRA (rank 8, alpha 16)
 * LoRALinear loraLayer = new LoRALinear(
 *     inputShape, baseWeights, baseBias,
 *     8, 16.0
 * );
 *
 * // Only LoRA weights are trainable
 * List<PackedCollection> trainable = loraLayer.getWeights();  // [loraA, loraB]
 * }</pre>
 *
 * <h2>Lifecycle</h2>
 * <p>The trainable {@code loraA} and {@code loraB} matrices are owned by this layer &mdash;
 * either allocated fresh in the constructor or adopted from the {@code existingLoraWeights}
 * passed to the checkpoint-loading constructor, whose ownership transfers to this layer. They
 * are held by the {@link Owned} delegate as that delegate's weights, so {@link #destroy()}
 * releasing the delegate frees them along with the delegate's forward, backward and setup
 * operations. The frozen base weights and bias are supplied by the caller and are not owned
 * here, so they are left untouched. After {@link #destroy()} the layer is no longer usable.</p>
 *
 * @see LayerFeatures#dense(PackedCollection, PackedCollection, ComputeRequirement...)
 * @author Michael Murray
 */
public class LoRALinear implements CellularLayer, Learning, Named, LayerFeatures {

	/** Random number generator used to initialize the LoRA A matrix with Gaussian values. */
	private static final Random random = new Random(42);

	/** The human-readable name identifying this layer, including rank and dimensions. */
	private final String name;

	/** The shape of data arriving at this layer's forward cell. */
	private final TraversalPolicy inputShape;

	/** The shape produced by this layer's forward cell. */
	private final TraversalPolicy outputShape;

	/** The low-rank dimension used for both LoRA matrices. */
	private final int rank;

	/** The scaling factor applied to the LoRA contribution ({@code alpha / rank = scale}). */
	private final double alpha;

	/** The pre-computed scaling factor ({@code alpha / rank}). */
	private final double scale;

	/** The frozen base weight matrix of shape {@code [outputSize, inputSize]}. */
	private final PackedCollection baseWeights;

	/** The frozen base bias vector of shape {@code [outputSize]}, or {@code null} if there is no bias. */
	private final PackedCollection baseBias;

	/** The trainable LoRA A matrix of shape {@code [inputSize, rank]}, initialized from a Gaussian. */
	private final PackedCollection loraA;

	/** The trainable LoRA B matrix of shape {@code [rank, outputSize]}, initialized to zeros. */
	private final PackedCollection loraB;

	/**
	 * Fully constructed CellularLayer that backs the forward and backward cells for this LoRA
	 * layer. It is built here, holds {@code loraA} and {@code loraB} as its weights, and is
	 * released when this layer is destroyed.
	 */
	@Owned
	private CellularLayer delegate;


	/**
	 * Creates a LoRA-wrapped linear layer.
	 *
	 * @param inputShape Shape of input data (last dimension is input size)
	 * @param baseWeights Pre-trained weight matrix [outputSize, inputSize]
	 * @param baseBias Pre-trained bias vector [outputSize], may be null
	 * @param rank Low-rank dimension for LoRA matrices (e.g., 4, 8, 16)
	 * @param alpha Scaling factor for LoRA output (typically 2 * rank)
	 */
	public LoRALinear(TraversalPolicy inputShape,
					  PackedCollection baseWeights,
					  PackedCollection baseBias,
					  int rank, double alpha) {
		this(inputShape, baseWeights, baseBias, rank, alpha, null);
	}

	/**
	 * Creates a LoRA-wrapped linear layer with optional pre-initialized LoRA weights.
	 *
	 * @param inputShape Shape of input data (last dimension is input size)
	 * @param baseWeights Pre-trained weight matrix [outputSize, inputSize]
	 * @param baseBias Pre-trained bias vector [outputSize], may be null
	 * @param rank Low-rank dimension for LoRA matrices
	 * @param alpha Scaling factor for LoRA output
	 * @param existingLoraWeights Array of [loraA, loraB] if loading from checkpoint, null to initialize fresh.
	 *                            When supplied, these collections become this layer's trainable weights and
	 *                            ownership transfers to the layer: they are returned by {@link #getWeights()},
	 *                            updated during training, and released by {@link #destroy()}. The caller must
	 *                            not retain or free them independently.
	 */
	public LoRALinear(TraversalPolicy inputShape,
					  PackedCollection baseWeights,
					  PackedCollection baseBias,
					  int rank, double alpha,
					  PackedCollection[] existingLoraWeights) {
		if (baseWeights.getShape().getDimensions() != 2) {
			throw new IllegalArgumentException("Base weights must be 2D [outputSize, inputSize]");
		}

		int outputSize = baseWeights.getShape().length(0);
		int inputSize = baseWeights.getShape().length(1);

		this.name = "LoRALinear[" + inputSize + "->" + outputSize + ", r=" + rank + "]";
		this.inputShape = inputShape;
		this.outputShape = inputShape.replaceDimension(inputShape.getDimensions() - 1, outputSize);
		this.rank = rank;
		this.alpha = alpha;
		this.scale = alpha / rank;

		this.baseWeights = baseWeights;
		this.baseBias = baseBias;

		if (existingLoraWeights != null) {
			this.loraA = existingLoraWeights[0];
			this.loraB = existingLoraWeights[1];
		} else {
			this.loraA = initializeLoraA(inputSize, rank);

			// B starts empty, so that LoRA contributes nothing until it is
			// trained and the original model's behaviour is preserved
			this.loraB = new PackedCollection(shape(rank, outputSize));
		}

		// Create forward operator using same pattern as dense layer
		TraversalPolicy flat = padDimensions(inputShape, 2)
				.flatten(true, inputSize)
				.traverse(1);

		Factor<PackedCollection> forwardOp = in -> {
			// Reshape input to flat shape (same pattern as dense layer)
			in = reshape(flat, in);

			// Base dense computation: y = Wx + b
			CollectionProducer baseResult = baseBias != null
					? matmul(p(baseWeights), in).add(cp(baseBias).reshape(outputSize, 1))
					: matmul(p(baseWeights), in);

			// LoRA computation: (alpha/rank) * x @ A @ B
			// x is [batch, inputSize], A is [inputSize, rank], B is [rank, outputSize]
			// x @ A = matmul(A^T, x^T)^T = [batch, rank]
			// (x @ A) @ B = matmul(B^T, (x @ A)^T)^T = [batch, outputSize]
			CollectionProducer xA = matmul(cp(loraA).transpose(), in);  // [rank, batch]
			CollectionProducer loraResult = matmul(cp(loraB).transpose(), xA);  // [outputSize, batch]

			// Combine base + scaled LoRA
			CollectionProducer result = baseResult.add(loraResult.multiply(c(scale)));

			return result.reshape(outputShape);
		};

		// Create the delegate using the layer() helper for proper initialization
		List<PackedCollection> matrices = List.of(loraA, loraB);
		this.delegate = layer(name, inputShape.traverseEach(), outputShape.traverseEach(),
				forwardOp, matrices, matrices, new OperationList());
	}

	/**
	 * Initialize LoRA A matrix with small Gaussian values.
	 * Following the original LoRA paper, A is initialized from N(0, sigma). The generator is
	 * destroyed once its values are in the matrix, so that they do not stay allocated beside it.
	 */
	private PackedCollection initializeLoraA(int inputSize, int rank) {
		PackedCollection a = new PackedCollection(shape(inputSize, rank));
		double std = 1.0 / Math.sqrt(inputSize);
		try (RandomProducer values = randn(shape(inputSize, rank), random)) {
			values.multiply(c(std)).into(a).evaluate();
		}
		return a;
	}

	@Override
	public String getName() {
		return name;
	}

	@Override
	public TraversalPolicy getInputShape() {
		return inputShape.traverseEach();
	}

	@Override
	public TraversalPolicy getOutputShape() {
		return outputShape.traverseEach();
	}

	/**
	 * Returns only the LoRA weights, not the base weights.
	 * This ensures only LoRA parameters are updated during training.
	 *
	 * @return List containing [loraA, loraB]
	 */
	@Override
	public List<PackedCollection> getWeights() {
		return Arrays.asList(loraA, loraB);
	}

	/**
	 * Returns the base (frozen) weights for inspection or merging.
	 *
	 * @return The frozen base weight matrix
	 */
	public PackedCollection getBaseWeights() {
		return baseWeights;
	}

	/**
	 * Returns the base (frozen) bias for inspection or merging.
	 *
	 * @return The frozen base bias, or null if no bias
	 */
	public PackedCollection getBaseBias() {
		return baseBias;
	}

	/**
	 * Returns the LoRA A matrix.
	 *
	 * @return LoRA A matrix [inputSize, rank]
	 */
	public PackedCollection getLoraA() {
		return loraA;
	}

	/**
	 * Returns the LoRA B matrix.
	 *
	 * @return LoRA B matrix [rank, outputSize]
	 */
	public PackedCollection getLoraB() {
		return loraB;
	}

	/**
	 * Returns the rank of this LoRA layer.
	 *
	 * @return The low-rank dimension
	 */
	public int getRank() {
		return rank;
	}

	/**
	 * Returns the alpha scaling factor.
	 *
	 * @return The alpha value
	 */
	public double getAlpha() {
		return alpha;
	}

	@Override
	public Supplier<Runnable> setup() {
		return delegate.setup();
	}

	@Override
	public Cell<PackedCollection> getForward() {
		return delegate.getForward();
	}

	@Override
	public Cell<PackedCollection> getBackward() {
		return delegate.getBackward();
	}

	@Override
	public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
		if (delegate instanceof Learning) {
			((Learning) delegate).setParameterUpdate(update);
		}
	}

	/**
	 * Sets compute requirements to apply to operations in the delegate layer.
	 *
	 * @param requirements the list of {@link ComputeRequirement} constraints, or {@code null}
	 *                     to use the defaults
	 */
	@Override
	public void setComputeRequirements(List<ComputeRequirement> requirements) {
		delegate.setComputeRequirements(requirements);
	}

	/**
	 * Merges LoRA weights into the base weights, producing a single weight matrix
	 * that can be used without LoRA runtime overhead.
	 *
	 * <p>The merged weight is: W_merged = W_base + (alpha/rank) * A @ B</p>
	 *
	 * @return A new PackedCollection containing the merged weights [outputSize, inputSize]
	 */
	public PackedCollection mergeWeights() {
		int outputSize = baseWeights.getShape().length(0);
		int inputSize = baseWeights.getShape().length(1);

		PackedCollection merged = new PackedCollection(shape(outputSize, inputSize));

		// Optimizing ahead of compilation isolates the matrix product into its
		// own kernel; embedding it would unroll the inner-product sums into
		// every element of the generated expression
		Process.optimized(a(cp(merged), lowRankUpdate(cp(baseWeights),
				cp(loraB).transpose(), cp(loraA).transpose(), scale))).get().run();
		return merged;
	}

	/**
	 * Creates a standard dense layer with the merged weights.
	 * This can be used for efficient deployment after fine-tuning. The layer owns the merged
	 * weights, and borrows the base bias as this layer does.
	 *
	 * @return A CellularLayer with merged weights
	 */
	public CellularLayer toMergedLayer() {
		PackedCollection mergedWeights = mergeWeights();
		return dense(inputShape, mergedWeights, baseBias, List.of(mergedWeights), false);
	}

	@Override
	public String describe() {
		return name + " " + inputShape + "->" + outputShape;
	}
}
