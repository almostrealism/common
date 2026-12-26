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
import org.almostrealism.collect.PackedCollection;

import java.util.List;

/**
 * Factory for creating projection layers (dense/linear transformations).
 *
 * <p>This interface allows attention and transformer methods to use different
 * projection implementations without code duplication. The default implementation
 * creates standard dense layers, but it can be customized to create LoRA-wrapped
 * layers or other variants.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Default: regular dense layers
 * ProjectionFactory defaultFactory = ProjectionFactory.dense();
 *
 * // LoRA: create adapters based on config
 * ProjectionFactory loraFactory = ProjectionFactory.lora(config, loraLayers);
 *
 * // Use with attention methods
 * Block attn = sequenceAttention(..., loraFactory);
 * }</pre>
 *
 * <p>These factories are the named implementations {@link DenseProjectionFactory}
 * and {@link LoRAProjectionFactory}; the statics below return instances of them.</p>
 *
 * @see DenseProjectionFactory
 * @see LoRAProjectionFactory
 * @see LoRAVariantProjectionFactory
 * @see LoRALinear
 * @see AdapterConfig
 * @author Michael Murray
 */
@FunctionalInterface
public interface ProjectionFactory extends LayerFeatures {

	/**
	 * Creates a projection layer with the given parameters.
	 *
	 * @param inputShape Shape of the input to this layer
	 * @param weights Weight matrix [outputSize, inputSize]
	 * @param bias Bias vector [outputSize], may be null
	 * @param targetLayer Which layer type this represents (for adapter targeting)
	 * @return A CellularLayer implementing the projection
	 */
	CellularLayer create(TraversalPolicy inputShape,
						 PackedCollection weights,
						 PackedCollection bias,
						 AdapterConfig.TargetLayer targetLayer);

	/**
	 * Creates a projection layer without bias.
	 *
	 * @param inputShape Shape of the input to this layer
	 * @param weights Weight matrix [outputSize, inputSize]
	 * @param targetLayer Which layer type this represents
	 * @return A CellularLayer implementing the projection
	 */
	default CellularLayer create(TraversalPolicy inputShape,
								 PackedCollection weights,
								 AdapterConfig.TargetLayer targetLayer) {
		return create(inputShape, weights, null, targetLayer);
	}

	/**
	 * Returns the default factory that creates standard dense layers.
	 * The targetLayer parameter is ignored.
	 *
	 * @return A factory that creates dense layers
	 */
	static ProjectionFactory dense() {
		return new DenseProjectionFactory();
	}

	/**
	 * Creates a LoRA-enabled projection factory.
	 *
	 * <p>Projections matching the targeted layers in the config will be wrapped
	 * with LoRA adapters. Other projections use standard dense layers.</p>
	 *
	 * @param config Adapter configuration specifying which layers to wrap
	 * @param loraLayers List to accumulate created LoRA layers (for later access to trainable params)
	 * @return A factory that conditionally creates LoRA-wrapped layers
	 */
	static ProjectionFactory lora(AdapterConfig config, List<LoRALinear> loraLayers) {
		return new LoRAProjectionFactory(config,
				loraLayers == null ? layer -> { } : loraLayers::add,
				dense());
	}

	/**
	 * Creates a projection factory that wraps the targeted projections with trainable adapters
	 * of one {@link LowRankAdapter.Type} form other than plain LoRA: DoRA over rows or columns,
	 * BoRA, or LoRA-XS.
	 *
	 * <p>The LoRA-XS forms train between random fixed bases here, not between the leading singular
	 * vectors of each base weight that LoRA-XS is defined with: a factory is not given those. To
	 * train with them, supply them to {@link LoRAVariantLinear} itself.</p>
	 *
	 * @param config Adapter configuration specifying which layers to wrap, and the rank and alpha
	 * @param type The form of the adapters
	 * @param layers List to accumulate the created adapter layers (for their trainable
	 *               parameters), or {@code null}
	 * @return A factory that conditionally creates adapted layers
	 */
	static ProjectionFactory loraVariant(AdapterConfig config, LowRankAdapter.Type type,
										 List<LoRAVariantLinear> layers) {
		return new LoRAVariantProjectionFactory(config, type,
				layers == null ? layer -> { } : layers::add,
				dense());
	}
}
