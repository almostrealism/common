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
import io.almostrealism.profile.OperationProfile;
import org.almostrealism.ml.CheckpointDecoder;

/**
 * A gpt-oss decoder: {@code /pdsl/gpt_oss.pdsl} built over a {@link GptOssCheckpoint}, compiled,
 * and driven one token at a time by an {@link org.almostrealism.ml.AutoregressiveModel}.
 *
 * <p>The checkpoint's {@link GptOssCheckpoint#setup() setup}, which decodes its MXFP4 experts on
 * the device, is part of the model's setup, so compiling the decoder decodes them. The compiled
 * model reads one token's embedding, {@code [1, dim]}, at the position held by
 * {@link #getPosition()}, and produces that position's scores over the vocabulary,
 * {@code [1, vocab]}. The key and value caches of its layers, whose sliding-window and
 * full-attention layers hold different numbers of rows, are laid out as
 * {@link GptOssConfig#keyValueCacheShape()} says.</p>
 *
 * <p>The checkpoint is not owned: it must outlive the decoder.</p>
 *
 * @see GptOssConfig
 */
public class GptOss extends CheckpointDecoder<GptOssConfig, GptOssCheckpoint> {
	/**
	 * Builds and compiles the decoder of the checkpoint's configuration.
	 *
	 * @param weights      the checkpoint, which must outlive the decoder
	 * @param profile      the profile to record the compiled operations in; may be null
	 * @param requirements the compute requirements of the compiled model
	 */
	public GptOss(GptOssCheckpoint weights, OperationProfile profile,
				  ComputeRequirement... requirements) {
		super(weights.getConfig(), weights, profile, requirements);
	}

	/** Returns {@code gpt_oss}. @return the model's name */
	@Override
	protected String modelName() { return "gpt_oss"; }
}
