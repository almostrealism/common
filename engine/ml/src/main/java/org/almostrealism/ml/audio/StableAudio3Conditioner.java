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

package org.almostrealism.ml.audio;

import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.t5gemma.T5GemmaEncoder;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.util.HashMap;
import java.util.Map;

/**
 * The conditioner of Stable Audio 3: a prompt encoded by a {@link T5GemmaEncoder}, with every
 * padded position replaced by a learned padding embedding, followed by one duration token from a
 * {@link NumberConditioner}, forms the cross-attention context; the duration embedding alone is
 * the global conditioning.
 *
 * <p>The prompt encoder, the padding substitution and the duration token are one compiled model
 * whose inputs are the token ids and, as graph leaves, the encoder's validity mask and the
 * duration in seconds, which is normalized inside the graph.
 * {@link #runConditioners(long[], double)} loads those and runs it once; the
 * global conditioning is a view of the last context token, so nothing is evaluated on the host.
 * The returned tensors are the model's output buffers and are overwritten by the next call.</p>
 */
public class StableAudio3Conditioner implements AudioAttentionConditioner, CodeFeatures {

	/** Every conditioner handles one prompt at a time. */
	private static final int BATCH = 1;

	/** Classpath location of the conditioner composition asset. */
	private static final String CONDITIONER_ASSET = "/pdsl/stable_audio3_conditioner.pdsl";

	/** The prompt encoder. */
	private final T5GemmaEncoder encoder;

	/** The duration in seconds, shape {@code [1, 1]}; a leaf of the graph, normalized within it. */
	private final PackedCollection durationInput;

	/** Validity of every context token: all ones, since the padding is substituted rather than masked. */
	private final PackedCollection contextMask;

	/** The compiled conditioner. */
	private final CompiledModel compiled;

	/**
	 * Creates the conditioner.
	 *
	 * @param encoder          the prompt encoder
	 * @param paddingEmbedding the learned embedding substituted at padded prompt positions, shape
	 *                         {@code [hiddenSize]}
	 * @param duration         the duration embedder, producing the encoder's hidden width
	 */
	public StableAudio3Conditioner(T5GemmaEncoder encoder, PackedCollection paddingEmbedding,
								   NumberConditioner duration) {
		int hidden = encoder.getConfig().getHiddenSize();
		int length = encoder.getConfig().getMaxLength();

		if (paddingEmbedding.getShape().getTotalSize() != hidden) {
			throw new IllegalArgumentException("The padding embedding must have " + hidden + " values");
		}

		if (duration.getOutputDim() != hidden) {
			throw new IllegalArgumentException("The duration embedding must have " + hidden + " values");
		}

		this.encoder = encoder;
		this.durationInput = new PackedCollection(shape(BATCH, 1));
		this.durationInput.clear();
		this.contextMask = new PackedCollection(shape(BATCH, length + 1)).fill(1.0);

		// The three operands the PDSL structure binds: the per-position validity mask (broadcast
		// across hidden), the padding embedding (broadcast across positions), and the duration token.
		CollectionProducer valid = broadcast(shape(BATCH, length, hidden), 1, cp(encoder.getAttentionMask()));
		CollectionProducer padding = cp(paddingEmbedding).reshape(BATCH, hidden)
				.repeat(1, length).reshape(shape(BATCH, length, hidden));
		CollectionProducer durationToken = duration.embed(duration.normalizeRange(cp(durationInput)))
				.reshape(BATCH, 1, hidden);

		Map<String, Object> args = new HashMap<>();
		args.put("batch", BATCH);
		args.put("length", length);
		args.put("hidden", hidden);
		args.put("prompt_encoder", encoder.block());
		args.put("valid", valid);
		args.put("padding", padding);
		args.put("duration_token", durationToken);

		PdslLoader loader = new PdslLoader();
		Model model = new Model(shape(BATCH, length));
		model.add(loader.buildLayer(loader.parseResource(CONDITIONER_ASSET),
				"stable_audio3_conditioner", shape(BATCH, length), args));
		this.compiled = model.compile(false);
	}

	@Override
	public ConditionerOutput runConditioners(long[] tokenIds, double durationSeconds) {
		PackedCollection ids = encoder.loadPrompt(tokenIds);

		durationInput.fill(durationSeconds);

		PackedCollection context = compiled.forward(ids);
		int hidden = encoder.getConfig().getHiddenSize();
		int length = encoder.getConfig().getMaxLength();
		PackedCollection global = context.range(shape(BATCH, hidden), length * hidden);
		return new ConditionerOutput(context, contextMask, global);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Releases the activation buffers of the compiled conditioner, which embeds the prompt
	 * encoder, and of the encoder's own compiled form if it has one.</p>
	 */
	@Override
	public void releaseWorkingMemory() {
		compiled.releaseActivations();
		encoder.releaseWorkingMemory();
	}

	@Override
	public void destroy() {
		compiled.destroy();
		durationInput.destroy();
		contextMask.destroy();
		encoder.destroy();
	}
}
