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

package org.almostrealism.ml.qwen3;

import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.ml.SequenceDecoderModel;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.TransformerBlockFeatures;
import org.almostrealism.model.Block;

/**
 * The {@link SequenceDecoderModel} of a {@link Qwen3MoeConfig Qwen3 mixture-of-experts} checkpoint.
 * Each layer is the {@link TransformerBlockFeatures#sequenceMixtureDecoderLayer sequence-mode
 * mixture layer}, whose router receives no gradient, since the mixture treats its gates as
 * constants.
 */
public class Qwen3MoeSequenceModel extends SequenceDecoderModel {

	/** The mixture settings of the decoder's layers, along with its dimensions. */
	private final Qwen3MoeConfig config;

	/**
	 * Builds layers {@code [first, last)} of a decoder, with adapters on layers
	 * {@code [adapted, last)}.
	 *
	 * @param config        the decoder's configuration
	 * @param decoder       the decoder's checkpoint, under the names of a Hugging Face Qwen3 MoE
	 *                      decoder; every weight in it is frozen
	 * @param seqLen        the number of positions of the sequence
	 * @param first         the first layer of the run
	 * @param last          the layer after the last of the run; the run ends with the head when this
	 *                      is the decoder's layer count
	 * @param adapted       the first layer that carries adapters, {@code last} for none
	 * @param adapterConfig the rank, scale and targeted projections of the adapters
	 * @throws IllegalArgumentException if {@code seqLen} is not positive, the run is empty or not
	 *                                  within the decoder, {@code adapted} is not within the run, or a
	 *                                  weight a layer needs is missing
	 */
	public Qwen3MoeSequenceModel(Qwen3MoeConfig config, StateDictionary decoder, int seqLen,
								 int first, int last, int adapted, AdapterConfig adapterConfig) {
		super(config, seqLen, first, last, adapted, adapterConfig);
		this.config = config;
		build(decoder, config.epsilon);
	}

	@Override
	protected Block decoderLayer(StateDictionary weights, ProjectionFactory projections) {
		return sequenceMixtureDecoderLayer(getSeqLen(), config.headCount, config.kvHeadCount, config.headSize,
				config.expertsPerToken, config.renormalize, config.epsilon, config.ropeTheta,
				weights, projections);
	}
}
