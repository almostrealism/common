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

import java.util.Objects;
import java.util.function.Consumer;

/**
 * A {@link ProjectionFactory} that wraps targeted projections with a trainable adapter of one
 * {@link LoRAVariant} form (DoRA over rows or columns, BoRA, or LoRA-XS), as a
 * {@link LoRAVariantLinear}, and delegates every other projection to a fallback factory.
 *
 * @see ProjectionFactory#loraVariant(AdapterConfig, LoRAVariant, java.util.List)
 * @see LoRAProjectionFactory
 */
public class LoRAVariantProjectionFactory extends AdapterProjectionFactory<LoRAVariantLinear> {

	/** The form of every adapter this factory creates. */
	private final LoRAVariant variant;

	/**
	 * Creates the factory.
	 *
	 * @param config Adapter configuration specifying which layers to wrap, and the rank and alpha;
	 *               may be {@code null} to never adapt
	 * @param variant The form of every adapter created
	 * @param registry Receives each {@link LoRAVariantLinear} this factory creates; required
	 * @param fallback Factory used for untargeted projections; required
	 * @throws NullPointerException if {@code variant}, {@code registry} or {@code fallback} is {@code null}
	 */
	public LoRAVariantProjectionFactory(AdapterConfig config, LoRAVariant variant,
										Consumer<LoRAVariantLinear> registry, ProjectionFactory fallback) {
		super(config, registry, fallback);
		this.variant = Objects.requireNonNull(variant, "variant");
	}

	/**
	 * Returns the form of every adapter this factory creates.
	 *
	 * @return the variant
	 */
	public LoRAVariant getVariant() { return variant; }

	@Override
	protected LoRAVariantLinear adapt(TraversalPolicy inputShape, PackedCollection weights, PackedCollection bias) {
		return new LoRAVariantLinear(inputShape, weights, bias, variant,
				getConfig().getRank(), getConfig().getAlpha());
	}
}
