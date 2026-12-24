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

package org.almostrealism.ml.gptoss;

import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationProfile;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.ml.AttentionFeatures;
import org.almostrealism.ml.AutoregressiveModel;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A gpt-oss decoder: {@code /pdsl/gpt_oss.pdsl} built over a {@link GptOssCheckpoint}, compiled,
 * and driven one token at a time by an {@link AutoregressiveModel}.
 *
 * <p>The checkpoint's {@link GptOssCheckpoint#setup() setup}, which decodes its MXFP4 experts on
 * the device, is part of the model's setup, so compiling the decoder decodes them. The compiled
 * model reads one token's embedding,
 * {@code [1, dim]}, at the position held by {@link #getPosition()}, and produces that position's
 * scores over the vocabulary, {@code [1, vocab]}.</p>
 *
 * <p>The checkpoint is not owned: it must outlive the decoder. {@link #destroy()} releases the
 * autoregressive driver, the compiled model and the position.</p>
 *
 * @see GptOssConfig
 */
public class GptOss implements AttentionFeatures, ConsoleFeatures, Destroyable {
	/** The name of the PDSL model, and of its resource under {@code /pdsl/}. */
	public static final String MODEL = "gpt_oss";

	/** The decoder's sizes. */
	private final GptOssConfig config;

	/** The decoder's weights, in the layout the PDSL model reads. */
	private final GptOssCheckpoint weights;

	/** The index of the current token in the sequence. */
	private PackedCollection position;

	/** The compiled decoder. */
	private CompiledModel compiledModel;

	/** The autoregressive driver over the compiled decoder, which this decoder owns. */
	private AutoregressiveModel<Integer> model;

	/**
	 * Builds and compiles the decoder of the checkpoint's configuration.
	 *
	 * @param weights      the checkpoint, which must outlive the decoder
	 * @param profile      the profile to record the compiled operations in; may be null
	 * @param requirements the compute requirements of the compiled model
	 */
	public GptOss(GptOssCheckpoint weights, OperationProfile profile,
				  ComputeRequirement... requirements) {
		this.config = weights.getConfig();
		this.weights = weights;
		this.position = new PackedCollection(1);

		try {
			Map<String, Object> args = new HashMap<>();
			args.put("settings", config.toPdslSettings());
			args.put("position", p(position));

			PdslLoader loader = new PdslLoader();
			Model transformer = loader.buildModel(loader.parseResource("/pdsl/" + MODEL + ".pdsl"),
					MODEL, shape(1, config.dim), weights, args, requirements);
			this.compiledModel = transformer.compile(false, profile);
			this.model = AutoregressiveModel.of(compiledModel, position, this::embedding);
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
	 * Returns one token's embedding, a view of its row of {@code model.embed_tokens.weight}.
	 *
	 * @param token the token id
	 * @return its embedding, {@code [1, dim]}
	 */
	protected PackedCollection embedding(int token) {
		return weights.require("model.embed_tokens.weight").range(shape(1, config.dim),
				token * config.dim);
	}

	/** Returns the decoder's sizes. @return the sizes */
	public GptOssConfig getConfig() { return config; }

	/** Returns the compiled decoder, which maps one embedding to one position's scores. @return the compiled decoder */
	public CompiledModel getCompiledModel() { return compiledModel; }

	/** Returns the single-element collection holding the current position. @return the position */
	public PackedCollection getPosition() { return position; }

	/** Returns the autoregressive driver over the compiled decoder. @return the driver */
	public AutoregressiveModel<Integer> getAutoregressiveModel() { return model; }

	/**
	 * Releases the autoregressive driver, the compiled decoder and its position; every release is
	 * attempted even when an earlier one fails. The checkpoint is left intact.
	 */
	@Override
	public void destroy() {
		Try.runAll(List.<Runnable>of(
				() -> Destroyable.destroy(model),
				() -> Destroyable.destroy(compiledModel),
				() -> Destroyable.destroy(position)));
		model = null;
		compiledModel = null;
		position = null;
	}
}
