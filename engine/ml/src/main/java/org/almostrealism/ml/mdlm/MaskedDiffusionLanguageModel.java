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

package org.almostrealism.ml.mdlm;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.audio.DiffusionModel;
import org.almostrealism.ml.audio.DiffusionTransformerFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.util.HashMap;
import java.util.Map;

/**
 * The denoiser of a masked diffusion language model (MDLM): a bidirectional transformer that reads a
 * sequence of token ids, some of them the mask token, and returns logits over the vocabulary at every
 * position at once.
 *
 * <p>The structure is not assembled here. The layers are those of {@link #ASSET}: the token
 * embedding, one adaLN-modulated block per configured block (bidirectional rotary self-attention and
 * a GELU feed-forward), and the modulated output projection. This class binds the
 * {@link MaskedDiffusionConfig configuration}, each block's weights from the {@link StateDictionary}
 * under their published names, and the modulation each layer reads.</p>
 *
 * <p>The modulation is computed from a conditioning vector {@code c = silu(sigma_map(sigma))}, where
 * {@code sigma_map} is the sinusoidal noise-level embedding followed by a two-layer SiLU MLP, and each
 * layer projects {@code c} with its own {@code adaLN_modulation} weight into shift, scale and gate
 * components. The released checkpoint is not time-conditioned: its reference replaces the noise level
 * by zero before the embedding, so {@code c} is the same constant for every input and this model
 * computes it from a noise level of zero. The noise level the sampler passes to
 * {@link #forward(PackedCollection, PackedCollection, PackedCollection, PackedCollection)} is
 * therefore not read, exactly as the reference ignores it.</p>
 *
 * <p>The output is the raw logits {@code (batchSize, seqLen, vocabSize)}, which is what the published
 * backbone returns; the SUBS parameterization that turns them into the denoising distribution is
 * applied by {@link MaskedDiffusionSamplingStrategy}.</p>
 *
 * <p>As a {@link DiffusionModel} the model compiles itself the first time it is run and keeps the
 * compiled form until {@link #destroy()}. Like any {@link Model}, destroying it releases its layers,
 * and the layers release the weights they were built over.</p>
 *
 * @see MaskedDiffusionConfig
 * @see MaskedDiffusionSamplingStrategy
 */
public final class MaskedDiffusionLanguageModel extends Model implements DiffusionModel, DiffusionTransformerFeatures {
	/** Classpath location of the asset that defines the structure of the denoiser. */
	public static final String ASSET = "/pdsl/masked_diffusion_lm.pdsl";

	/** The architecture of this model. */
	private final MaskedDiffusionConfig config;

	/** All weights of the model, under their published names. */
	private final StateDictionary weights;

	/** The conditioning vector every adaLN projection reads, {@code (batchSize, condDim)}. */
	private final CollectionProducer conditioning;

	/** The compiled form of this model, created the first time it is run. */
	private CompiledModel compiled;

	/**
	 * Creates the denoiser over existing weights. Every weight the configuration needs must be present
	 * under its published key with the shape {@link MaskedDiffusionConfig#getWeightShapes()} gives, so
	 * an incompatible checkpoint is rejected here rather than when the model is run.
	 *
	 * @param config  the architecture
	 * @param weights the weights, under their published keys
	 * @throws IllegalArgumentException if the configuration is time-conditioned, if {@code weights} is
	 *                                  null, or if a weight is missing or has the wrong shape
	 */
	public MaskedDiffusionLanguageModel(MaskedDiffusionConfig config, StateDictionary weights) {
		super(config.getInputShape(), ParameterUpdate.disabled());
		if (config.timeConditioning) {
			throw new IllegalArgumentException("A time-conditioned denoiser is not supported yet; "
					+ "the released checkpoint is not time-conditioned");
		}

		config.requireWeights(weights);

		this.config = config;
		this.weights = weights;
		this.conditioning = conditioning(zeros(config.getNoiseLevelShape()));
		addLayers();
	}

	/**
	 * Returns the architecture of this model.
	 *
	 * @return the configuration
	 */
	public MaskedDiffusionConfig getConfig() { return config; }

	/**
	 * Returns the weights of this model.
	 *
	 * @return the state dictionary holding every weight
	 */
	public StateDictionary getWeights() { return weights; }

	/**
	 * Returns the shape of the model's output, {@code (batchSize, seqLen, vocabSize)} logits.
	 *
	 * @return the output shape
	 */
	@Override
	public TraversalPolicy getOutputShape() {
		return config.getOutputShape();
	}

	/**
	 * The conditioning vector of the adaLN modulation for a noise level: the reference's
	 * {@code silu(sigma_map(sigma))}. The noise level is embedded with sinusoids of
	 * {@link MaskedDiffusionConfig#FREQUENCY_EMBEDDING_SIZE} features, {@code [cos(sigma f), sin(sigma f)]}
	 * with {@code f_i = MAX_PERIOD^(-i / half)}, which is the {@link #expoFourierFeatures(int, Producer,
	 * double, double) deterministic Fourier features} over a geometric ladder from {@code 1} down to
	 * {@code MAX_PERIOD^(-(half - 1) / half)} (the features multiply by {@code 2 pi}, so the ladder
	 * bounds are divided by it), and then lifted by the two-layer
	 * SiLU MLP of the {@code sigma_map} weights.
	 *
	 * @param sigma the noise level, {@code (batchSize, 1)}
	 * @return the conditioning vector, {@code (batchSize, condDim)}
	 */
	private CollectionProducer conditioning(Producer<PackedCollection> sigma) {
		int features = MaskedDiffusionConfig.FREQUENCY_EMBEDDING_SIZE;
		int half = features / 2;
		double lowest = Math.pow(MaskedDiffusionConfig.MAX_PERIOD, -(half - 1.0) / half);
		CollectionProducer fourier = expoFourierFeatures(features, sigma, 1.0 / (2 * Math.PI), lowest / (2 * Math.PI));

		String prefix = MaskedDiffusionConfig.SIGMA_MAP_PREFIX;
		CollectionProducer embedded = siluMlp(fourier,
				weights.get(prefix + "0.weight"), weights.get(prefix + "0.bias"),
				weights.get(prefix + "2.weight"), weights.get(prefix + "2.bias"));
		return embedded.multiply(sigmoid(embedded));
	}

	/**
	 * One {@code dim}-wide component of the modulation a layer's {@code adaLN_modulation} projection
	 * makes of the conditioning vector, in the order the reference chunks it.
	 *
	 * @param key        the published key of the projection, without {@code .weight} or {@code .bias}
	 * @param components the number of components the projection produces
	 * @param index      the component
	 * @return the component, {@code (batchSize, dim)}
	 */
	private CollectionProducer modulation(String key, int components, int index) {
		int batch = config.batchSize;
		int dim = config.dim;
		return linear(conditioning, weights.get(key + ".weight"), weights.get(key + ".bias"))
				.reshape(batch, components, dim)
				.subset(shape(batch, 1, dim), 0, index, 0)
				.reshape(batch, dim);
	}

	/**
	 * Adds the layers of this model over its weights, from {@code (batchSize, seqLen)} token ids to
	 * {@code (batchSize, seqLen, vocabSize)} logits: the {@code mdlm_embedding} layer of {@link #ASSET},
	 * its {@code mdlm_block} layer once per block, and its {@code mdlm_output} layer.
	 */
	private void addLayers() {
		int batch = config.batchSize;
		int seqLen = config.seqLen;
		int dim = config.dim;
		TraversalPolicy streamShape = shape(batch, seqLen, dim);

		Map<String, Object> embedding = sizes();
		embedding.put("vocab_embed", weights.get(MaskedDiffusionConfig.EMBEDDING_KEY));
		add(buildLayer("mdlm_embedding", config.getInputShape(), embedding));

		for (int i = 0; i < config.layerCount; i++) {
			add(buildLayer("mdlm_block", streamShape, blockArguments(i)));
		}

		String adaLN = MaskedDiffusionConfig.OUTPUT_PREFIX + "adaLN_modulation";
		int components = MaskedDiffusionConfig.OUTPUT_MODULATION_COMPONENTS;
		Map<String, Object> output = new HashMap<>();
		output.put("batch", batch);
		output.put("dim", dim);
		output.put("norm_final", weights.get(MaskedDiffusionConfig.OUTPUT_PREFIX + "norm_final.weight"));
		output.put("shift", modulation(adaLN, components, 0));
		output.put("scale", residualScale(modulation(adaLN, components, 1)));
		output.put("linear", weights.get(MaskedDiffusionConfig.OUTPUT_PREFIX + "linear.weight"));
		output.put("linear_bias", weights.get(MaskedDiffusionConfig.OUTPUT_PREFIX + "linear.bias"));
		add(buildLayer("mdlm_output", streamShape, output));
	}

	/**
	 * Binds the arguments of one {@code mdlm_block}: its weights, and the six modulation components of
	 * its {@code adaLN_modulation} projection in the reference's order (shift, scale and gate of the
	 * attention, then of the feed-forward), with each scale bound as {@code 1 + scale}. The model
	 * attends to every position, so the padding and key masks are all ones.
	 *
	 * @param block the block index
	 * @return the bindings
	 */
	private Map<String, Object> blockArguments(int block) {
		String adaLN = config.blockKey(block, "adaLN_modulation");
		int components = MaskedDiffusionConfig.BLOCK_MODULATION_COMPONENTS;

		Map<String, Object> args = sizes();
		args.put("heads", config.headCount);
		args.put("norm1", weights.get(config.blockKey(block, "norm1.weight")));
		args.put("attn_qkv", weights.get(config.blockKey(block, "attn_qkv.weight")));
		args.put("attn_out", weights.get(config.blockKey(block, "attn_out.weight")));
		args.put("inv_freq", weights.get(MaskedDiffusionConfig.INV_FREQ_KEY));
		args.put("norm2", weights.get(config.blockKey(block, "norm2.weight")));
		args.put("mlp_in", weights.get(config.blockKey(block, "mlp.0.weight")));
		args.put("mlp_in_bias", weights.get(config.blockKey(block, "mlp.0.bias")));
		args.put("mlp_out", weights.get(config.blockKey(block, "mlp.2.weight")));
		args.put("mlp_out_bias", weights.get(config.blockKey(block, "mlp.2.bias")));
		args.put("attention_shift", modulation(adaLN, components, 0));
		args.put("attention_scale", residualScale(modulation(adaLN, components, 1)));
		args.put("attention_gate", modulation(adaLN, components, 2));
		args.put("mlp_shift", modulation(adaLN, components, 3));
		args.put("mlp_scale", residualScale(modulation(adaLN, components, 4)));
		args.put("mlp_gate", modulation(adaLN, components, 5));
		args.put("padding_mask", everyPositionValid(config.batchSize, config.seqLen));
		args.put("key_mask", everyPositionValid(config.batchSize, config.seqLen));
		return args;
	}

	/**
	 * The sizes the layers of {@link #ASSET} read: {@code batch}, {@code seq_len} and {@code dim}.
	 *
	 * @return a mutable argument map
	 */
	private Map<String, Object> sizes() {
		Map<String, Object> args = new HashMap<>();
		args.put("batch", config.batchSize);
		args.put("seq_len", config.seqLen);
		args.put("dim", config.dim);
		return args;
	}

	/**
	 * Builds a layer of {@link #ASSET}.
	 *
	 * @param layer      the layer name
	 * @param inputShape the input shape the layer is built for
	 * @param args       the layer's arguments
	 * @return the layer
	 */
	private Block buildLayer(String layer, TraversalPolicy inputShape, Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(ASSET), layer, inputShape, args);
	}

	/**
	 * Runs the denoiser over a sequence of token ids and returns its logits. The model compiles itself
	 * on the first call. The noise level is not read, because the released checkpoint is not
	 * time-conditioned (see the class description), and the model takes no conditioning tensors: a
	 * prompt is given as unmasked tokens of the sequence itself.
	 *
	 * @param x             the token ids, {@code (batchSize, seqLen)}, the mask token at masked positions
	 * @param t             the noise level of {@code x}; not read
	 * @param crossAttnCond must be null
	 * @param globalCond    must be null
	 * @return the logits, {@code (batchSize, seqLen, vocabSize)}, owned by this model
	 * @throws IllegalArgumentException if a conditioning tensor is given
	 */
	@Override
	public PackedCollection forward(PackedCollection x, PackedCollection t,
									PackedCollection crossAttnCond, PackedCollection globalCond) {
		if (crossAttnCond != null || globalCond != null) {
			throw new IllegalArgumentException("A masked diffusion language model is conditioned by the "
					+ "unmasked tokens of its input, not by conditioning tensors");
		}

		return compiled().forward(x);
	}

	/**
	 * Compiles this model for inference the first time it is called and returns the same compiled
	 * form on every later call, so a model that is run as a {@link DiffusionModel} is compiled once.
	 * The compiled form belongs to this model and is released by {@link #destroy()}; a caller that
	 * wants a compilation of its own calls {@link #compile(boolean)} instead.
	 *
	 * @return the compiled model, owned by this model
	 */
	private CompiledModel compiled() {
		if (compiled == null) {
			compiled = compile(false);
		}

		return compiled;
	}

	/**
	 * Releases the compiled form of this model, if it was compiled, and then its layers.
	 */
	@Override
	public void destroy() {
		if (compiled != null) {
			compiled.destroy();
			compiled = null;
		}

		super.destroy();
	}
}
