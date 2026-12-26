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
 * {@link LowRankAdapter.Type} form other than plain LoRA (DoRA over rows or columns, BoRA, or
 * LoRA-XS), as a {@link LoRAVariantLinear}, and delegates every other projection to a fallback factory.
 * The LoRA-XS adapters it creates have random fixed bases rather than the singular vectors of the
 * base weight.
 *
 * @see ProjectionFactory#loraVariant(AdapterConfig, LowRankAdapter.Type, java.util.List)
 * @see LoRAProjectionFactory
 */
public class LoRAVariantProjectionFactory extends AdapterProjectionFactory<LoRAVariantLinear> {

	/** The form of every adapter this factory creates. */
	private final LowRankAdapter.Type type;

	/**
	 * Creates the factory.
	 *
	 * @param config Adapter configuration specifying which layers to wrap, and the rank and alpha;
	 *               may be {@code null} to never adapt
	 * @param type The form of every adapter created
	 * @param registry Receives each {@link LoRAVariantLinear} this factory creates; required
	 * @param fallback Factory used for untargeted projections; required
	 * @throws NullPointerException if {@code type}, {@code registry} or {@code fallback} is {@code null}
	 * @throws IllegalArgumentException if the form is plain LoRA, which {@link LoRAProjectionFactory} creates
	 */
	public LoRAVariantProjectionFactory(AdapterConfig config, LowRankAdapter.Type type,
										Consumer<LoRAVariantLinear> registry, ProjectionFactory fallback) {
		super(config, registry, fallback);
		this.type = Objects.requireNonNull(type, "type").requireVariant();
	}

	/**
	 * Returns the form of every adapter this factory creates.
	 *
	 * @return the type
	 */
	public LowRankAdapter.Type getType() { return type; }

	@Override
	protected LoRAVariantLinear createAdapter(TraversalPolicy inputShape, PackedCollection weights, PackedCollection bias) {
		return new LoRAVariantLinear(inputShape, weights, bias, type,
				getConfig().getRank(), getConfig().getAlpha());
	}
}
