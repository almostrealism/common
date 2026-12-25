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
 * A {@link ProjectionFactory} that wraps the projections an {@link AdapterConfig} targets with a
 * trainable adapter layer, registers each adapter it creates, and delegates every other
 * projection to a fallback factory.
 *
 * <p>Routing untargeted projections through a caller-supplied fallback (composition) lets the
 * caller decide what an untargeted projection is. The factory never freezes the weights it is
 * given: they belong to the caller, and the model that owns the base being adapted
 * {@link org.almostrealism.model.Model#freeze(java.util.Collection) freezes} it. Subclasses
 * decide only which adapter layer a targeted projection becomes.</p>
 *
 * @param <T> the type of the adapter layers this factory creates
 * @see LoRAProjectionFactory
 * @see LoRAVariantProjectionFactory
 */
public abstract class AdapterProjectionFactory<T extends AdapterLinear> implements ProjectionFactory {

	/** Adapter configuration specifying which layers to wrap; {@code null} means never adapt. */
	private final AdapterConfig config;

	/** Receives each adapter layer this factory creates. */
	private final Consumer<T> registry;

	/** Factory used for untargeted projections (and for all projections when {@code config} is null). */
	private final ProjectionFactory fallback;

	/**
	 * Creates the factory.
	 *
	 * @param config Adapter configuration specifying which layers to wrap; may be {@code null} to
	 *               never adapt (every projection goes to the fallback)
	 * @param registry Receives each adapter layer this factory creates; required. To skip
	 *                 registration pass an explicit no-op ({@code layer -> { }}), not {@code null}
	 * @param fallback Factory used for untargeted projections (and for all projections when
	 *                 {@code config} is {@code null}); required
	 * @throws NullPointerException if {@code registry} or {@code fallback} is {@code null}
	 */
	protected AdapterProjectionFactory(AdapterConfig config, Consumer<T> registry, ProjectionFactory fallback) {
		this.config = config;
		this.registry = Objects.requireNonNull(registry, "registry");
		this.fallback = Objects.requireNonNull(fallback, "fallback");
	}

	/**
	 * Returns the adapter configuration, or {@code null} if this factory never adapts.
	 *
	 * @return the configuration
	 */
	protected AdapterConfig getConfig() { return config; }

	/**
	 * Creates a projection layer, wrapping it with an adapter when targeted.
	 *
	 * <p>When the configured {@link AdapterConfig} targets {@code targetLayer}, this builds the
	 * adapter layer with {@link #createAdapter} and registers it through the registration {@link Consumer}
	 * supplied at construction. Otherwise &mdash; including when the config is {@code null} &mdash;
	 * it delegates to the fallback {@link ProjectionFactory}. The weights and bias are passed on
	 * unchanged in either case. The shared parameter contract is documented on
	 * {@link ProjectionFactory#create(TraversalPolicy, PackedCollection, PackedCollection, AdapterConfig.TargetLayer)}.</p>
	 *
	 * @return The adapter layer for a targeted projection, otherwise the fallback factory's layer
	 */
	@Override
	public CellularLayer create(TraversalPolicy inputShape,
								PackedCollection weights,
								PackedCollection bias,
								AdapterConfig.TargetLayer targetLayer) {
		if (config == null || !config.isTargeted(targetLayer)) {
			return fallback.create(inputShape, weights, bias, targetLayer);
		}

		T layer = createAdapter(inputShape, weights, bias);
		registry.accept(layer);
		return layer;
	}

	/**
	 * Creates the adapter layer for a targeted projection, with the rank and alpha of the
	 * configuration. The weights and bias are the caller's and are shared, never copied.
	 *
	 * @param inputShape Shape of the input to the layer
	 * @param weights The frozen base weight matrix, {@code [outputSize, inputSize]}
	 * @param bias The frozen base bias, {@code [outputSize]}, or {@code null}
	 * @return the adapter layer
	 */
	protected abstract T createAdapter(TraversalPolicy inputShape, PackedCollection weights, PackedCollection bias);
}
