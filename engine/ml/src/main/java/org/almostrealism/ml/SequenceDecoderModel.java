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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.layers.LoRALinear;
import org.almostrealism.layers.LowRankAdapterSupport;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.model.Block;
import org.almostrealism.model.Model;
import org.almostrealism.model.WeightGroup;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A contiguous run of the layers of a decoder, computed for a whole {@code [1, seqLen, dim]}
 * sequence at once under a causal mask, which is the form a decoder is trained in. A run that
 * reaches the top of the decoder ends with its head, the final RMSNorm and {@code lm_head}, so its
 * output is one row of vocabulary logits per position, {@code [seqLen, vocabSize]}. A run that stops
 * below the top outputs the hidden state, {@code [1, seqLen, dim]}, which is the input of the run
 * that continues from there: running layers {@code [0, k)} and then {@code [k, layers)} computes
 * exactly what the whole decoder computes.
 *
 * <p>A subclass is the decoder of one architecture. It supplies only what one of its layers computes,
 * {@link #decoderLayer}, and calls {@link #build} at the end of its constructor, once it holds
 * everything that method reads.</p>
 *
 * <p>The layers from {@code adapted} up carry low-rank adapters on the projections the
 * {@link AdapterConfig} targets; the layers below it are plain. Every weight of the checkpoint is
 * {@link Model#freeze(java.util.Collection) frozen}, whatever is installed as the parameter update
 * and whenever it is installed, so training this model changes the adapter matrices and nothing
 * else.</p>
 *
 * <p>The checkpoint uses the names of a Hugging Face decoder ({@code model.layers},
 * {@code model.norm.weight}, {@code lm_head.weight}), and the adapters are named after the
 * projection they wrap: the adapter of {@code model.layers.<i>.self_attn.q_proj.weight} has its
 * matrices under {@code model.layers.<i>.self_attn.q_proj.lora_A} and {@code ...lora_B}, which is how
 * {@link #getAdapterWeights()} lists them and {@link #loadAdapterWeights(WeightGroup)} reads them,
 * and {@link #mergedProjections()} gives the merged projection under the projection's own name, ready
 * to {@link StateDictionary#overlay overlay} on the checkpoint.</p>
 *
 * <p>The checkpoint's weights are owned by the checkpoint, and every layer of this model borrows
 * them. {@link #destroy()} releases the layers and the adapters, with the matrices the adapters
 * own, and leaves the checkpoint alone.</p>
 *
 * @see InstructionTuning
 */
public abstract class SequenceDecoderModel extends Model
		implements TransformerBlockFeatures, LowRankAdapterSupport {

	/** Suffix of the name of an adapter's first matrix, appended to its projection's name. */
	public static final String LORA_A = ".lora_A";

	/** Suffix of the name of an adapter's second matrix, appended to its projection's name. */
	public static final String LORA_B = ".lora_B";

	/** The name of the group of decoder layers in the checkpoint. */
	private static final String LAYERS = "model.layers";

	/** The suffix of a projection's name that an adapter's matrix names replace. */
	private static final String WEIGHT = ".weight";

	/** The decoder's configuration. */
	private final TransformerConfig config;

	/** The number of positions of the sequence. */
	private final int seqLen;

	/** The index of the first decoder layer of this run. */
	private final int first;

	/** The index after the last decoder layer of this run. */
	private final int last;

	/** The index of the first layer that carries adapters. */
	private final int adapted;

	/** The adapter configuration of the adapted layers. */
	private final AdapterConfig adapterConfig;

	/** The adapters, by the checkpoint name of the projection each wraps, in layer order. */
	private final Map<String, LoRALinear> adapters;

	/** The checkpoint this model was {@link #build built} over, which names its projections. */
	private StateDictionary decoder;

	/**
	 * Prepares a run of layers {@code [first, last)} of a decoder, with adapters on layers
	 * {@code [adapted, last)}, for the subclass to {@link #build build}.
	 *
	 * @param config        the decoder's configuration
	 * @param seqLen        the number of positions of the sequence
	 * @param first         the first layer of the run
	 * @param last          the layer after the last of the run; the run ends with the head when this
	 *                      is the decoder's layer count
	 * @param adapted       the first layer that carries adapters, {@code last} for none
	 * @param adapterConfig the rank, scale and targeted projections of the adapters
	 * @throws IllegalArgumentException if {@code seqLen} is not positive, the run is empty or not
	 *                                  within the decoder, or {@code adapted} is not within the run
	 */
	protected SequenceDecoderModel(TransformerConfig config, int seqLen,
								   int first, int last, int adapted, AdapterConfig adapterConfig) {
		super(new TraversalPolicy(1, seqLen, config.dim));
		if (seqLen <= 0) {
			throw new IllegalArgumentException("A sequence needs at least one position, not " + seqLen);
		} else if (first < 0 || first >= last || last > config.layerCount) {
			throw new IllegalArgumentException("Layers [" + first + ", " + last + ") are not a run of the "
					+ config.layerCount + " layers of the decoder");
		} else if (adapted < first || adapted > last) {
			throw new IllegalArgumentException("The first adapted layer " + adapted + " is not within layers ["
					+ first + ", " + last + ")");
		}

		this.config = config;
		this.seqLen = seqLen;
		this.first = first;
		this.last = last;
		this.adapted = adapted;
		this.adapterConfig = adapterConfig;
		this.adapters = new LinkedHashMap<>();
	}

	/**
	 * Freezes the checkpoint's weights and adds the layers of this run, and the head when the run
	 * reaches the top of the decoder.
	 *
	 * @param decoder the decoder's checkpoint, under the names given in the class documentation
	 * @param epsilon the epsilon of the head's RMSNorm
	 * @throws IllegalArgumentException if a weight a layer or the head needs is missing
	 */
	protected void build(StateDictionary decoder, double epsilon) {
		this.decoder = decoder;
		freeze(decoder.getAllWeights().values());

		StateDictionary layers = decoder.group(LAYERS);
		for (int i = first; i < last; i++) {
			add(decoderLayer(layers.group(String.valueOf(i)),
					i < adapted ? ProjectionFactory.dense() : getProjectionFactory()));
		}

		if (last == config.layerCount) {
			Map<String, Object> args = new HashMap<>();
			args.put("seq_len", seqLen);
			args.put("vocab_size", config.vocabSize);
			args.put("norm", decoder.require("model.norm.weight"));
			args.put("output", decoder.require("lm_head.weight"));
			args.put("epsilon", epsilon);
			PdslLoader loader = new PdslLoader();
			add(loader.buildLayer(loader.parseResource(SEQUENCE_TRANSFORMER_ASSET), "sequence_decoder_head",
					getOutputShape(), args));
		}
	}

	/**
	 * Builds one layer of this architecture. {@link #build} calls this for each layer of the run, in
	 * order.
	 *
	 * @param weights     the layer's weights, under their names within the layer
	 * @param projections makes the layer's projections, and decides whether they are adapted
	 * @return the layer, over a whole {@code [1, seqLen, dim]} sequence
	 * @throws IllegalArgumentException if a weight the layer needs is missing
	 */
	protected abstract Block decoderLayer(StateDictionary weights, ProjectionFactory projections);

	/**
	 * Returns the decoder's configuration.
	 *
	 * @return the configuration
	 */
	public TransformerConfig getConfig() { return config; }

	/**
	 * Returns the number of positions of the sequence this model computes.
	 *
	 * @return the sequence length
	 */
	public int getSeqLen() { return seqLen; }

	/**
	 * Returns the first decoder layer of this run.
	 *
	 * @return the layer index
	 */
	public int getFirstLayer() { return first; }

	/**
	 * Returns the layer after the last decoder layer of this run.
	 *
	 * @return the layer index
	 */
	public int getLastLayer() { return last; }

	/**
	 * Returns the first layer that carries adapters; {@link #getLastLayer()} when none does.
	 *
	 * @return the layer index
	 */
	public int getFirstAdaptedLayer() { return adapted; }

	/**
	 * Returns the configuration of the adapters.
	 *
	 * @return the adapter configuration
	 */
	@Override
	public AdapterConfig getAdapterConfig() { return adapterConfig; }

	/**
	 * {@inheritDoc}
	 *
	 * @return an unmodifiable list of the adapters, in layer order
	 */
	@Override
	public List<LoRALinear> getLoraLayers() { return List.copyOf(adapters.values()); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>The adapter is registered under the checkpoint name of the projection it wraps.</p>
	 *
	 * @throws IllegalArgumentException if the adapter wraps a tensor that is not the checkpoint's
	 */
	@Override
	public void addLoraLayer(LoRALinear layer) {
		adapters.put(decoder.keyOf(layer.getBaseWeights()), layer);
	}

	/**
	 * Returns the adapters, by the checkpoint name of the projection each wraps, in layer order.
	 *
	 * @return an unmodifiable map of the adapters
	 */
	public Map<String, LoRALinear> getAdapters() {
		return Collections.unmodifiableMap(adapters);
	}

	/**
	 * Returns the adapters' matrices, the only weights training changes, under the names described
	 * in the class documentation. The collections are the adapters' own, not copies.
	 *
	 * @return the matrices, by name, in layer order
	 */
	public Map<String, PackedCollection> getAdapterWeights() {
		Map<String, PackedCollection> weights = new LinkedHashMap<>();
		adapters.forEach((projection, adapter) -> {
			String stem = projection.substring(0, projection.length() - WEIGHT.length());
			weights.put(stem + LORA_A, adapter.getLoraA());
			weights.put(stem + LORA_B, adapter.getLoraB());
		});
		return weights;
	}

	/**
	 * Copies adapter matrices into this model's adapters, such as those {@link #getAdapterWeights()}
	 * listed for a model of the same layers, adapters and checkpoint shape. Every matrix is checked
	 * before any is copied.
	 *
	 * @param weights the matrices, by the names {@link #getAdapterWeights()} uses
	 * @throws IllegalArgumentException if a matrix of this model's adapters is missing or has another
	 *                                  shape, or {@code weights} holds a matrix no adapter of this model
	 *                                  has
	 */
	public void loadAdapterWeights(WeightGroup weights) {
		Map<String, PackedCollection> destinations = getAdapterWeights();
		if (weights.size() != destinations.size()) {
			throw new IllegalArgumentException("Expected " + destinations.size() + " adapter matrices, not "
					+ weights.size());
		}

		destinations.forEach((name, destination) -> {
			PackedCollection source = weights.require(name);
			if (!source.getShape().equalsIgnoreAxis(destination.getShape())) {
				throw new IllegalArgumentException("Adapter matrix " + name + " has shape " + source.getShape()
						+ " rather than " + destination.getShape());
			}
		});

		destinations.forEach((name, destination) -> destination.setFrom(0, weights.require(name)));
	}

	/**
	 * Returns each adapted projection with its adapter merged into it, {@code W + (alpha / rank) * (A B)^T},
	 * under the projection's checkpoint name, so that a plain decoder built over
	 * {@code decoder.overlay(mergedProjections())} computes what this model computes. The merged
	 * projections are those {@link #mergeAllLoraWeights()} computes, in the order of
	 * {@link #getLoraLayers()}, and are new collections, owned by the returned dictionary.
	 *
	 * @return the merged projections
	 */
	public StateDictionary mergedProjections() {
		List<String> projections = List.copyOf(adapters.keySet());
		List<PackedCollection> weights = mergeAllLoraWeights();
		Map<String, PackedCollection> merged = new LinkedHashMap<>();
		for (int i = 0; i < projections.size(); i++) {
			merged.put(projections.get(i), weights.get(i));
		}

		return new StateDictionary(merged);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The adapters are layers of this model, so their matrices are released with it; the
	 * checkpoint's weights are left alone.</p>
	 */
	@Override
	public void destroy() {
		super.destroy();
		adapters.clear();
	}
}
