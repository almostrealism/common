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

package org.almostrealism.ml.qwen3;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.ml.InstructionExample;
import org.almostrealism.ml.InstructionTuning;
import org.almostrealism.ml.SequenceDecoderModel;

import java.util.List;

/**
 * The {@link InstructionTuning} of a {@link Qwen3OmniCaptioner}. The inputs of an example are the
 * clips its question is about, at least one: mono samples at the captioner's sample rate, in the
 * order they are heard. They and the question are laid out by the captioner's chat template, and the
 * clips' {@link Qwen3OmniCaptioner#encode encodings} take the place of the audio placeholders in the
 * decoder's input. The captioner owns the checkpoint and must outlive this tuning.
 */
public class Qwen3OmniInstructionTuning extends InstructionTuning {

	/** The captioner whose decoder is tuned, which encodes the clips and lays out the prompts. */
	private final Qwen3OmniCaptioner captioner;

	/** The rank, scale and targeted projections of the adapters. */
	private final AdapterConfig adapters;

	/**
	 * Prepares the tuning of a captioner's decoder.
	 *
	 * @param captioner     the captioner, which must outlive this tuning
	 * @param seqLen        the number of positions every example is padded to; an example whose
	 *                      prompt and answer are longer is refused when it is cached
	 * @param adaptedLayers the number of top decoder layers that carry adapters, at least one
	 *                      and fewer than the decoder's layers
	 * @param adapters      the rank, scale and targeted projections of the adapters
	 * @param learningRate  the learning rate of the adapters' Adam updates
	 * @throws IllegalArgumentException if {@code adaptedLayers} or {@code seqLen} is out of range
	 */
	public Qwen3OmniInstructionTuning(Qwen3OmniCaptioner captioner, int seqLen, int adaptedLayers,
									  AdapterConfig adapters, double learningRate) {
		super(captioner.getConfig(), seqLen, adaptedLayers, learningRate);
		this.captioner = captioner;
		this.adapters = adapters;
	}

	/**
	 * Returns the captioner whose decoder this tuning adapts, for which its examples are prepared.
	 *
	 * @return the captioner
	 */
	public Qwen3OmniCaptioner getCaptioner() { return captioner; }

	/** {@inheritDoc} It is the captioner's {@link Qwen3OmniCaptioner#getCheckpointHash() checkpoint hash}. */
	@Override
	public String getBaseModelId() { return captioner.getCheckpointHash(); }

	@Override
	protected SequenceDecoderModel decoder(int first, int last, int adapted) {
		return new Qwen3MoeSequenceModel(captioner.getConfig(), captioner.getDecoderWeights(), getSeqLen(),
				first, last, adapted, adapters);
	}

	@Override
	protected int[] prompt(InstructionExample example) {
		return captioner.prompt(example.getQuestion(), captioner.rows(example.getInputs()));
	}

	@Override
	protected int[] answer(InstructionExample example) {
		return captioner.answer(example.getAnswer());
	}

	@Override
	protected PackedCollection embed(InstructionExample example, int[] tokens) {
		List<PackedCollection> encodings = captioner.encode(example.getInputs());
		try {
			return captioner.embed(tokens, encodings, getSeqLen());
		} finally {
			Destroyable.destroy(encodings);
		}
	}
}
