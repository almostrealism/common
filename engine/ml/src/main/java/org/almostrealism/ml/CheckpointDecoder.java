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
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.profile.OperationProfile;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.WeightGroup;

import java.util.HashMap;
import java.util.Map;

/**
 * A token decoder whose forward pass is a PDSL model over a checkpoint's weights, compiled and
 * driven one token at a time by an {@link AutoregressiveModel}.
 *
 * <p>The PDSL model describes everything from the token's embedding to the vocabulary logits. It
 * reads its weights from the checkpoint by their published names, its sizes from the
 * configuration's {@link TransformerConfig#toPdslSettings() settings}, and the index of the current
 * token from {@link #getPosition()}. It also reads the key and value caches of every layer,
 * {@code key_caches} and {@code value_caches}, which the decoder allocates in the configuration's
 * {@link TransformerConfig#keyValueCacheShape() layout}. A subclass is one
 * family of published models: it names the {@link #modelName() PDSL model} that computes its
 * configuration, and adds what else the family has, such as a tokenizer.</p>
 *
 * <p>The weights are not owned: they must outlive the decoder. What the decoder builds is held in
 * {@link Owned} fields, which {@link #destroy()} releases in order: the autoregressive driver, the
 * compiled model, the model it was compiled from (whose layers hold the buffers the build allocated
 * and borrow the weights), and the key and value caches and position they read. A destroyed decoder
 * cannot generate; destroying it again is harmless.</p>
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

	/** The autoregressive driver over the compiled decoder; null once the decoder is destroyed. */
	@Owned
	protected AutoregressiveModel<Integer> model;

	/** The compiled decoder. */
	@Owned(order = 1)
	private CompiledModel compiledModel;

	/**
	 * The PDSL model {@link #compiledModel} was compiled from. Its layers hold the buffers the
	 * build allocated and borrow the weights.
	 */
	@Owned(order = 2)
	private Model transformer;

	/** The index of the current token in the sequence. */
	@Owned(order = 3)
	private PackedCollection position;

	/** The key caches of every layer, in the configuration's {@link TransformerConfig#keyValueCacheShape() layout}. */
	@Owned(order = 3)
	private PackedCollection keyCaches;

	/** The value caches of every layer, laid out as {@link #keyCaches} are. */
	@Owned(order = 3)
	private PackedCollection valueCaches;

	/**
	 * Builds and compiles the decoder.
	 *
	 * <p>If building or compiling fails, including in a subclass's extension of {@link #model},
	 * what the build created is released before the failure is rethrown, because a constructor
	 * that fails leaves no instance for a caller to destroy; a failure to release it is attached
	 * to the failure as suppressed. The release is {@link #releaseIncomplete()}, not an overriding
	 * {@link #destroy()}, which may read fields of a subclass that is not constructed yet.</p>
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

		try {
			this.model = model(profile, requirements);
		} catch (RuntimeException | Error e) {
			Try.runAfterFailure(e, this::releaseIncomplete);
			throw e;
		}
	}

	/**
	 * Releases what this decoder holds when its construction fails: its {@link Owned} fields, and
	 * not the weights, which the caller still holds. A subclass that owns its weights extends this
	 * to release them too. It may run before the fields of a subclass are initialized, so an
	 * override may read only the fields of this class.
	 */
	protected void releaseIncomplete() { Destroyable.super.destroy(); }

	/**
	 * Returns the name of the PDSL model that computes this decoder, which is also the name of its
	 * resource under {@code /pdsl/}, without the extension. It is read while the decoder is being
	 * constructed, so it may depend only on {@link #config} and {@link #weights}.
	 *
	 * @return the model's name
	 */
	protected abstract String modelName();

	/**
	 * Builds the PDSL model over the weights, the configuration, new key and value caches and a new
	 * position, compiles it, and drives it with each token's {@link #embedding(int) embedding} as
	 * its input. The setup of the weights is part of the model's, so weights computed on the device
	 * are filled here. What is created here belongs to this instance; if this fails, the
	 * constructor releases it.
	 *
	 * @param profile      the profile to record the compiled operations in; may be null
	 * @param requirements the compute requirements of the compiled model
	 * @return the autoregressive driver
	 */
	protected AutoregressiveModel<Integer> model(OperationProfile profile, ComputeRequirement... requirements) {
		String name = modelName();
		this.position = new PackedCollection(1);

		Map<String, Object> args = new HashMap<>();
		args.put("settings", config.toPdslSettings());
		args.put("position", p(position));
		this.keyCaches = keyValueCache(config.keyValueCacheShape());
		this.valueCaches = keyValueCache(config.keyValueCacheShape());
		args.put("key_caches", keyCaches);
		args.put("value_caches", valueCaches);

		PdslLoader loader = new PdslLoader();
		this.transformer = loader.buildModel(loader.parseResource("/pdsl/" + name + ".pdsl"),
				name, shape(1, config.dim), weights, args, requirements);
		this.compiledModel = transformer.compile(false, profile);
		return AutoregressiveModel.of(compiledModel, position, this::embedding);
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
}
