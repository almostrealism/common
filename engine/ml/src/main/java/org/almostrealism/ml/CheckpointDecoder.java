/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.ml;

import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationProfile;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.WeightGroup;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A token decoder whose forward pass is a PDSL model over a checkpoint's weights, compiled and
 * driven one token at a time by an {@link AutoregressiveModel}.
 *
 * <p>The PDSL model describes everything from the token's embedding to the vocabulary logits. It
 * reads its weights from the checkpoint by their published names, its sizes from the
 * configuration's {@link TransformerConfig#toPdslSettings() settings}, and the index of the current
 * token from {@link #getPosition()}. A subclass is one family of published models: it names the
 * {@link #modelName() PDSL model} that computes its configuration, and adds what else the family
 * has, such as a tokenizer.</p>
 *
 * <p>The weights are not owned: they must outlive the decoder. {@link #destroy()} releases the
 * autoregressive driver, the compiled model and the position.</p>
 *
 * @param <C> the type of the decoder's configuration
 * @param <W> the type of the checkpoint the decoder reads its weights from
 */
public abstract class CheckpointDecoder<C extends TransformerConfig, W extends WeightGroup>
		implements AttentionFeatures, ConsoleFeatures, Destroyable {
	/** The name of the token embedding table, {@code [vocab, dim]}, in a checkpoint. */
	public static final String EMBEDDINGS = "model.embed_tokens.weight";

	/** The decoder's sizes. */
	protected final C config;

	/** The decoder's weights, under the names the PDSL model reads. */
	protected final W weights;

	/** The autoregressive driver over the compiled decoder. */
	protected final AutoregressiveModel<Integer> model;

	/** The index of the current token in the sequence. */
	private PackedCollection position;

	/** The compiled decoder. */
	private CompiledModel compiledModel;

	/**
	 * Builds and compiles the decoder.
	 *
	 * @param config       the decoder's sizes
	 * @param weights      the checkpoint, which must outlive the decoder
	 * @param profile      the profile to record the compiled operations in; may be null
	 * @param requirements the compute requirements of the compiled model
	 */
	protected CheckpointDecoder(C config, W weights, OperationProfile profile,
								ComputeRequirement... requirements) {
		this.config = config;
		this.weights = weights;
		this.model = model(profile, requirements);
	}

	/**
	 * Returns the name of the PDSL model that computes this decoder, which is also the name of its
	 * resource under {@code /pdsl/}, without the extension. It is read while the decoder is being
	 * constructed, so it may depend only on {@link #config} and {@link #weights}.
	 *
	 * @return the model's name
	 */
	protected abstract String modelName();

	/**
	 * Builds the PDSL model over the weights, the configuration and a new position, compiles it, and
	 * drives it with each token's {@link #embedding(int) embedding} as its input. The setup of the
	 * weights is part of the model's, so weights computed on the device are filled here.
	 *
	 * <p>If building or compiling fails, the position and compiled model are released before the
	 * failure is rethrown, because a constructor that fails leaves no instance for a caller to
	 * destroy; a failure to release them is attached to it as suppressed.</p>
	 *
	 * @param profile      the profile to record the compiled operations in; may be null
	 * @param requirements the compute requirements of the compiled model
	 * @return the autoregressive driver
	 */
	protected AutoregressiveModel<Integer> model(OperationProfile profile, ComputeRequirement... requirements) {
		String name = modelName();
		this.position = new PackedCollection(1);

		try {
			Map<String, Object> args = new HashMap<>();
			args.put("settings", config.toPdslSettings());
			args.put("position", p(position));

			PdslLoader loader = new PdslLoader();
			Model transformer = loader.buildModel(loader.parseResource("/pdsl/" + name + ".pdsl"),
					name, shape(1, config.dim), weights, args, requirements);
			this.compiledModel = transformer.compile(false, profile);
			return AutoregressiveModel.of(compiledModel, position, this::embedding);
		} catch (RuntimeException | Error e) {
			Try.runAfterFailure(e,
					() -> Destroyable.destroy(compiledModel),
					() -> Destroyable.destroy(position));
			compiledModel = null;
			position = null;
			throw e;
		}
	}

	/**
	 * Returns the input the decoder is fed at the current position for a token: a view of the
	 * token's row of {@value #EMBEDDINGS}. A model whose prompts carry other inputs in place of
	 * some tokens, such as encoded audio, overrides this and may advance through those inputs, so
	 * this is called once for each token fed. Only the autoregressive driver calls it: an override
	 * that advances through other inputs is stateful, so no other caller may consume them.
	 *
	 * @param token the token fed at the current position
	 * @return the {@code [1, dim]} input
	 */
	protected PackedCollection embedding(int token) {
		return weights.require(EMBEDDINGS).range(shape(1, config.dim), token * config.dim);
	}

	/** Returns the decoder's sizes. @return the configuration */
	public C getConfig() { return config; }

	/** Returns the checkpoint the decoder reads its weights from. @return the weights */
	public W getWeights() { return weights; }

	/** Returns the compiled decoder, which maps one embedding to one position's logits. @return the compiled decoder */
	public CompiledModel getCompiledModel() { return compiledModel; }

	/** Returns the single-element collection holding the current position. @return the position */
	public PackedCollection getPosition() { return position; }

	/** Returns the autoregressive driver over the compiled decoder. @return the driver */
	public AutoregressiveModel<Integer> getAutoregressiveModel() { return model; }

	/**
	 * Sets the sampling temperature for token selection.
	 *
	 * @param temperature 0.0 for greedy decoding; higher values increase randomness
	 */
	public void setTemperature(double temperature) { model.setTemperature(temperature); }

	/**
	 * Releases the autoregressive driver, together with the compiled decoder and position it was
	 * built with; every release is attempted even when an earlier one fails. The weights are not
	 * released. This instance cannot generate afterwards; a repeated call is harmless.
	 */
	@Override
	public void destroy() {
		Try.runAll(List.<Runnable>of(
				() -> Destroyable.destroy(model),
				() -> Destroyable.destroy(compiledModel),
				() -> Destroyable.destroy(position)));
	}
}
