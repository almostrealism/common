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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.profile.OperationProfile;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.UNetFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.model.BranchBlock;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

/**
 * The conditional U-Net of a latent diffusion model, assembled for inference from a checkpoint in the
 * layout of the widely used {@code UNet2DConditionModel} module: the denoising network of the Tango
 * text-to-audio models (see {@link LatentDiffusionUNetConfig#tango(int)}) and of other latent
 * diffusion models of the same family.
 *
 * <p>{@link #forward} takes the noisy latent {@code [1, inChannels, height, width]}, the timestep
 * {@code [1, 1]} and the context {@code [1, contextLength, crossAttentionDim]} (the hidden states of
 * the text encoder) and returns the network's prediction, of the latent's shape. The timestep is
 * given as a fraction of the training schedule, the convention of {@link DiffusionSampler} and its
 * strategies; the model embeds it as the step index {@code t * trainTimesteps} the network was trained
 * on. The context tokens the encoder padded are excluded from cross-attention by a context mask the
 * caller owns and refreshes before each call; without one every token is valid.</p>
 *
 * <p>A configuration with class conditioning ({@link LatentDiffusionUNetConfig#withClassEmbedding})
 * also takes a global conditioning vector {@code [1, classEmbedInputDim]} as the {@code globalCond}
 * of {@link #forward}: {@code class_embedding}, a linear projection, maps it to the width of the
 * timestep embedding, and every residual block receives the two concatenated or summed. The
 * VoiceLDM U-Net ({@link LatentDiffusionUNetConfig#voiceLdm(int, int)}) is conditioned this way on
 * its description embedding, and through cross-attention on its content tokens.</p>
 *
 * <p>The spatial transformers' input and output projections are read as matrices whether the
 * checkpoint stores them as matrices or as 1x1 convolution kernels: the two layouts hold the same
 * values in the same order, and every weight is checked by size.</p>
 *
 * <p>The network:</p>
 * <pre>
 * temb   = linear_2(silu(linear_1(sinusoidal(t))))                   time_embedding
 * temb   = concat(temb, class_embedding(g)) or temb + class_embedding(g)   with class conditioning
 * h      = conv_in(x)                                                skip 0
 * for each level i, for each of layersPerBlock blocks j:
 *     h  = resnet(h, temb); h = transformer(h, context) if level i has cross-attention    skip
 *     after the last block of every level but the last: h = downsample(h)                 skip
 * h      = resnet(transformer(resnet(h, temb), context), temb)       mid_block
 * for each level, deepest first, for each of layersPerBlock + 1 blocks:
 *     h  = resnet(concat(h, skip), temb); h = transformer(h, context) if cross-attention
 *     after the last block of every level but the full-resolution one: h = upsample(h)
 * out    = conv_out(silu(group_norm(h)))
 * </pre>
 *
 * <p>Weights are read from the {@link StateDictionary} under the module's own names
 * ({@code conv_in.weight}, {@code down_blocks.0.resnets.0.norm1.weight},
 * {@code down_blocks.0.attentions.0.transformer_blocks.0.attn2.to_k.weight}, ...); a checkpoint that
 * stores the U-Net under a prefix is passed as its {@link StateDictionary#group(String) group}. Every
 * weight is checked against the shape the configuration implies, and {@link #compile} rejects a
 * dictionary holding a weight the network does not use. Without a dictionary the weights are
 * allocated empty, for measurement.</p>
 *
 * <p>Each skip connection is a {@link SequentialBlock#branch() branch} of the encoder half that the
 * decoder half {@link #concat(int, Block, io.almostrealism.compute.ComputeRequirement...) joins}
 * along the channels, an edge of the graph. The context is an input of the same model, and every
 * cross-attention projects its keys and values on a branch of it; the timestep embedding is an input
 * as well, which every residual block projects its shift from. Those projections are therefore graph
 * edges too, and gradients reach the embedding and projection weights through them.</p>
 */
public class LatentDiffusionUNet implements DiffusionModel, UNetFeatures, DiffusionTransformerFeatures {

	/** The batch the network is built for. Classifier-free guidance runs it once per branch. */
	public static final int BATCH = 1;

	/** The architecture. */
	private final LatentDiffusionUNetConfig config;

	/** The weights, or {@code null} to allocate empty ones. */
	private final StateDictionary stateDictionary;

	/** The collections this model allocated and releases on {@link #destroy()}. */
	private final List<PackedCollection> allocated;

	/** The shape of every skip connection, in the order the encoder half saves them. */
	private final List<TraversalPolicy> skipShapes;

	/** The shape of the map after every encoder level, the middle block and every decoder level. */
	private final List<TraversalPolicy> levelShapes;

	/** The caller's validity of every context token, {@code [1, contextLength]}, or {@code null}. */
	private final PackedCollection contextMask;

	/**
	 * The timestep input: the timestep embedding, joined with the projected global conditioning, if
	 * any, and then the first residual block's shift.
	 *
	 * @see #timeShift(String, int)
	 */
	private SequentialBlock embedding;

	/**
	 * The point of {@link #embedding} every residual block after the first branches its shift from,
	 * or {@code null} until the first one is added.
	 */
	private BranchBlock embeddingSplit;

	/** The context input, whose branches the cross-attention keys and values are projected on. */
	private Block context;

	/** The assembled network, built on first use. */
	private Model model;

	/** The compiled network, compiled on first use. */
	private CompiledModel compiled;

	/** The profile the network was compiled with, if any. */
	private OperationProfile profile;

	/**
	 * Creates a U-Net whose cross-attention reads every context token. Nothing is built until the
	 * first {@link #compile} or {@link #forward}.
	 *
	 * @param config          the architecture
	 * @param stateDictionary the weights under the module's own names, which this U-Net takes over
	 *                        and destroys with itself, or {@code null} to allocate empty weights
	 */
	public LatentDiffusionUNet(LatentDiffusionUNetConfig config, StateDictionary stateDictionary) {
		this(config, stateDictionary, null);
	}

	/**
	 * Creates a U-Net whose cross-attention reads the context tokens {@code contextMask} marks valid.
	 * The mask stays the caller's: the network reads its current values on every call, so the caller
	 * writes the mask of each prompt into it before running the network. Nothing is built until the
	 * first {@link #compile} or {@link #forward}.
	 *
	 * @param config          the architecture
	 * @param stateDictionary the weights under the module's own names, which this U-Net takes over
	 *                        and destroys with itself, or {@code null} to allocate empty weights
	 * @param contextMask     one for every token the text encoder produced and zero for every padding
	 *                        token, {@code [1, contextLength]}, or {@code null} when every token is valid
	 * @throws IllegalArgumentException if the mask does not hold one value per context token
	 */
	public LatentDiffusionUNet(LatentDiffusionUNetConfig config, StateDictionary stateDictionary,
							   PackedCollection contextMask) {
		if (contextMask != null && contextMask.getShape().getTotalSize() != config.getContextLength()) {
			throw new IllegalArgumentException("The context mask must hold " + config.getContextLength()
					+ " values, not " + contextMask.getShape().getTotalSize());
		}

		this.config = config;
		this.contextMask = contextMask;
		this.stateDictionary = stateDictionary;
		this.allocated = new ArrayList<>();
		this.skipShapes = new ArrayList<>();
		this.levelShapes = new ArrayList<>();
	}

	/**
	 * Returns the architecture.
	 *
	 * @return the architecture
	 */
	public LatentDiffusionUNetConfig getConfig() { return config; }

	/**
	 * Returns the shape of the latent the network denoises.
	 *
	 * @return the latent shape {@code [1, inChannels, height, width]}
	 */
	public TraversalPolicy getLatentShape() {
		return shape(BATCH, config.getInChannels(), config.getLatentHeight(), config.getLatentWidth());
	}

	/**
	 * Returns the shape of every skip connection, in the order the encoder half saves them (the
	 * decoder half reads them in the reverse order). Empty until the network is built.
	 *
	 * @return the skip connection shapes
	 */
	public List<TraversalPolicy> getSkipShapes() { return Collections.unmodifiableList(skipShapes); }

	/**
	 * Returns the shape of the map after every resolution level of the encoder half, then after the
	 * middle block, then after every level of the decoder half. Empty until the network is built.
	 *
	 * @return the level shapes
	 */
	public List<TraversalPolicy> getLevelShapes() { return Collections.unmodifiableList(levelShapes); }

	/**
	 * Builds and compiles the network, once; later calls return without doing anything.
	 *
	 * @param profile the profile to compile with, or {@code null}
	 * @return this U-Net
	 * @throws IllegalStateException if the weights hold a tensor the network does not use
	 */
	public LatentDiffusionUNet compile(OperationProfile profile) {
		if (compiled == null) {
			Model m = getModel();
			validateWeights();
			this.profile = profile;
			compiled = m.compile(false, profile);
		}

		return this;
	}

	@Override
	public PackedCollection forward(PackedCollection x, PackedCollection t,
									PackedCollection crossAttnCond, PackedCollection globalCond) {
		if (crossAttnCond == null) {
			throw new IllegalArgumentException("The U-Net requires the cross-attention context");
		}

		compile(null);
		if (!config.hasClassEmbedding()) {
			return compiled.forward(x, t, crossAttnCond);
		}

		if (globalCond == null) {
			throw new IllegalArgumentException("The U-Net requires the global conditioning vector of "
					+ config.getClassEmbedInputDim() + " features");
		}

		return compiled.forward(x, t, crossAttnCond, globalCond);
	}

	@Override
	public OperationProfile getProfile() { return profile; }

	/**
	 * Returns the assembled network, building it on first use.
	 *
	 * @return the network
	 */
	protected Model getModel() {
		if (model == null) {
			model = buildModel();
		}

		return model;
	}

	/**
	 * Assembles the network: the timestep input, the context input, which every cross-attention
	 * branches, and the global conditioning input, if any; then the encoder half, the middle block,
	 * the decoder half and the output stage. A forward pass runs the inputs last to first, so the
	 * global conditioning input, which the timestep input reads, is added after it.
	 *
	 * @return the network
	 */
	protected Model buildModel() {
		TraversalPolicy latent = getLatentShape();
		Model network = new Model(latent);

		int timeDim = config.getTimeEmbedDim();
		int firstChannels = config.getChannels(0);
		Block time = timestepEmbedding(BATCH, timeDim,
				timestepFeatures(BATCH, firstChannels, config.isFlipSinToCos(), config.getFreqShift(),
						config.getTrainTimesteps()),
				weight("time_embedding.linear_1.weight", timeDim, firstChannels),
				weight("time_embedding.linear_1.bias", timeDim),
				weight("time_embedding.linear_2.weight", timeDim, timeDim),
				weight("time_embedding.linear_2.bias", timeDim));
		embedding = new SequentialBlock(time.getInputShape());
		embedding.add(time);
		network.addInput(embedding);

		context = passThrough(shape(BATCH, config.getContextLength(), config.getCrossAttentionDim()));
		network.addInput(context);

		if (config.hasClassEmbedding()) {
			network.addInput(joinGlobalConditioning());
		}

		SequentialBlock unet = new SequentialBlock(latent);
		unet.add(convolution2d(latent, weight("conv_in.weight", firstChannels, config.getInChannels(), 3, 3),
				weight("conv_in.bias", firstChannels), 1, 1));

		Deque<Block> skips = new ArrayDeque<>();
		saveSkip(unet, skips);
		addEncoder(unet, skips);
		addMiddle(unet);
		addDecoder(unet, skips);

		unet.add(unetOutput(current(unet), config.getNormGroups(), config.getNormEpsilon(),
				weight("conv_norm_out.weight", firstChannels), weight("conv_norm_out.bias", firstChannels),
				weight("conv_out.weight", config.getOutChannels(), firstChannels, 3, 3),
				weight("conv_out.bias", config.getOutChannels())));

		network.add(unet);
		return network;
	}

	/**
	 * Adds the encoder half: per level, the residual blocks (each followed by a spatial transformer
	 * on a level with cross-attention) and, on every level but the last, the downsampler, saving a
	 * skip connection after each of them.
	 *
	 * @param unet  the network's main path
	 * @param skips the skip connections saved so far
	 */
	private void addEncoder(SequentialBlock unet, Deque<Block> skips) {
		for (int level = 0; level < config.getLevels(); level++) {
			String prefix = "down_blocks." + level;
			int channels = config.getChannels(level);
			for (int j = 0; j < config.getLayersPerBlock(); j++) {
				addResnet(unet, prefix + ".resnets." + j, channels);
				if (config.hasCrossAttention(level)) {
					addTransformer(unet, prefix + ".attentions." + j, config.getAttentionHeads(level));
				}
				saveSkip(unet, skips);
			}

			if (level < config.getLevels() - 1) {
				unet.add(convolution2d(current(unet),
						weight(prefix + ".downsamplers.0.conv.weight", channels, channels, 3, 3),
						weight(prefix + ".downsamplers.0.conv.bias", channels), 2, 1));
				saveSkip(unet, skips);
			}

			levelShapes.add(current(unet));
		}
	}

	/**
	 * Adds the middle block at the deepest level: a residual block, a spatial transformer and a
	 * second residual block.
	 *
	 * @param unet the network's main path
	 */
	private void addMiddle(SequentialBlock unet) {
		int deepest = config.getLevels() - 1;
		int channels = config.getChannels(deepest);
		addResnet(unet, "mid_block.resnets.0", channels);
		addTransformer(unet, "mid_block.attentions.0", config.getAttentionHeads(deepest));
		addResnet(unet, "mid_block.resnets.1", channels);
		levelShapes.add(current(unet));
	}

	/**
	 * Adds the decoder half: per level, deepest first, one more residual block than the encoder
	 * level has, each taking the most recently saved skip connection appended to its input and each
	 * followed by a spatial transformer on a level with cross-attention, and, on every level but the
	 * full-resolution one, the upsampler.
	 *
	 * @param unet  the network's main path
	 * @param skips the skip connections the encoder half saved
	 */
	private void addDecoder(SequentialBlock unet, Deque<Block> skips) {
		for (int i = 0; i < config.getLevels(); i++) {
			int level = config.getLevels() - 1 - i;
			String prefix = "up_blocks." + i;
			int channels = config.getChannels(level);
			for (int j = 0; j <= config.getLayersPerBlock(); j++) {
				unet.add(concat(1, skips.pop()));
				addResnet(unet, prefix + ".resnets." + j, channels);
				if (config.hasCrossAttention(level)) {
					addTransformer(unet, prefix + ".attentions." + j, config.getAttentionHeads(level));
				}
			}

			if (level > 0) {
				unet.add(upsample(current(unet),
						weight(prefix + ".upsamplers.0.conv.weight", channels, channels, 3, 3),
						weight(prefix + ".upsamplers.0.conv.bias", channels)));
			}

			levelShapes.add(current(unet));
		}

		if (!skips.isEmpty()) {
			throw new IllegalStateException(skips.size() + " skip connections were saved but not joined");
		}
	}

	/**
	 * Adds a residual block with the timestep shift, reading its weights under {@code prefix}. The
	 * block has a skip-path convolution exactly when it changes the channels.
	 *
	 * @param unet        the network's main path
	 * @param prefix      the block's weight prefix, such as {@code down_blocks.0.resnets.1}
	 * @param outChannels the block's output channels
	 */
	private void addResnet(SequentialBlock unet, String prefix, int outChannels) {
		TraversalPolicy shape = current(unet);
		int inChannels = shape.length(1);
		boolean shortcut = inChannels != outChannels;
		unet.add(unetResnetBlock(shape, config.getNormGroups(), config.getNormEpsilon(),
				weight(prefix + ".norm1.weight", inChannels), weight(prefix + ".norm1.bias", inChannels),
				weight(prefix + ".conv1.weight", outChannels, inChannels, 3, 3),
				weight(prefix + ".conv1.bias", outChannels),
				timeShift(prefix, outChannels),
				weight(prefix + ".norm2.weight", outChannels), weight(prefix + ".norm2.bias", outChannels),
				weight(prefix + ".conv2.weight", outChannels, outChannels, 3, 3),
				weight(prefix + ".conv2.bias", outChannels),
				shortcut ? weight(prefix + ".conv_shortcut.weight", outChannels, inChannels, 1, 1) : null,
				shortcut ? weight(prefix + ".conv_shortcut.bias", outChannels) : null));
	}

	/**
	 * Adds a spatial transformer with one cross-attention transformer block, reading its weights
	 * under {@code prefix}.
	 *
	 * @param unet   the network's main path
	 * @param prefix the transformer's weight prefix, such as {@code down_blocks.0.attentions.1}
	 * @param heads  the attention heads
	 */
	private void addTransformer(SequentialBlock unet, String prefix, int heads) {
		TraversalPolicy shape = current(unet);
		int channels = shape.length(1);
		int positions = shape.length(2) * shape.length(3);
		int contextDim = config.getCrossAttentionDim();
		int contextLength = config.getContextLength();
		int inner = 4 * channels;
		String block = prefix + ".transformer_blocks.0";

		Block transformerBlock = crossAttentionTransformerBlock(BATCH, positions, contextLength,
				heads, config.getLayerNormEpsilon(),
				weight(block + ".norm1.weight", channels), weight(block + ".norm1.bias", channels),
				weight(block + ".attn1.to_q.weight", channels, channels),
				weight(block + ".attn1.to_k.weight", channels, channels),
				weight(block + ".attn1.to_v.weight", channels, channels),
				weight(block + ".attn1.to_out.0.weight", channels, channels),
				weight(block + ".attn1.to_out.0.bias", channels),
				weight(block + ".norm2.weight", channels), weight(block + ".norm2.bias", channels),
				weight(block + ".attn2.to_q.weight", channels, channels),
				weight(block + ".attn2.to_k.weight", channels, contextDim),
				weight(block + ".attn2.to_v.weight", channels, contextDim),
				weight(block + ".attn2.to_out.0.weight", channels, channels),
				weight(block + ".attn2.to_out.0.bias", channels),
				context, contextMask == null ? null : cp(contextMask).reshape(BATCH, contextLength),
				weight(block + ".norm3.weight", channels), weight(block + ".norm3.bias", channels),
				weight(block + ".ff.net.0.proj.weight", 2 * inner, channels),
				weight(block + ".ff.net.0.proj.bias", 2 * inner),
				weight(block + ".ff.net.2.weight", channels, inner),
				weight(block + ".ff.net.2.bias", channels));

		unet.add(unetSpatialTransformer(shape, config.getNormGroups(), config.getTransformerNormEpsilon(),
				weight(prefix + ".norm.weight", channels), weight(prefix + ".norm.bias", channels),
				weight(prefix + ".proj_in.weight", channels, channels), weight(prefix + ".proj_in.bias", channels),
				transformerBlock,
				weight(prefix + ".proj_out.weight", channels, channels), weight(prefix + ".proj_out.bias", channels)));
	}

	/**
	 * Builds the global conditioning input, the projection of the conditioning vector to the width
	 * of the timestep embedding, and joins its output to the {@link #embedding}: appended along the
	 * features or added.
	 *
	 * @return the input, {@code [1, classEmbedInputDim]} to {@code [1, timeEmbedDim]}
	 */
	private Block joinGlobalConditioning() {
		int timeDim = config.getTimeEmbedDim();
		int classDim = config.getClassEmbedInputDim();

		SequentialBlock global = new SequentialBlock(shape(BATCH, classDim));
		global.add(dense(weight("class_embedding.weight", timeDim, classDim),
				weight("class_embedding.bias", timeDim)));
		embedding.add(config.isClassEmbeddingsConcat()
				? concat(1, global).apply(shape(BATCH, timeDim))
				: accum(shape(BATCH, timeDim), global));
		return global;
	}

	/**
	 * Projects the embedding to a residual block's per-channel shift,
	 * {@code linear(silu(embedding))}.
	 *
	 * <p>The shift of the first residual block stays on the embedding's own chain and every later one
	 * is projected on a branch of it. The backward pass reaches the first residual block last, so the
	 * gradient of its shift is the one that carries the sum of all of them on to the timestep and
	 * class embedding weights. The residual blocks must therefore be added in the order they run.</p>
	 *
	 * @param prefix      the residual block's weight prefix
	 * @param outChannels the residual block's output channels
	 * @return the block producing the shift, {@code [1, outChannels]}
	 */
	private Block timeShift(String prefix, int outChannels) {
		SequentialBlock shift;
		if (embeddingSplit == null) {
			embeddingSplit = embedding.add(new BranchBlock(embedding.getOutputShape()));
			shift = embedding;
		} else {
			shift = embeddingSplit.append(new SequentialBlock(embeddingSplit.getOutputShape()));
		}

		shift.add(silu());
		shift.add(dense(weight(prefix + ".time_emb_proj.weight", outChannels, config.getBlocksTimeEmbedDim()),
				weight(prefix + ".time_emb_proj.bias", outChannels)));
		return shift;
	}

	/**
	 * Branches the current map off the main path as a skip connection, which the decoder half
	 * appends to its input along the channels.
	 *
	 * @param unet  the network's main path
	 * @param skips the skip connections saved so far, to which the new one is pushed
	 */
	private void saveSkip(SequentialBlock unet, Deque<Block> skips) {
		skipShapes.add(current(unet));
		skips.push(unet.branch());
	}

	/**
	 * The shape of the map at the end of the main path so far, without a traversal axis.
	 *
	 * @param unet the network's main path
	 * @return the current shape
	 */
	private TraversalPolicy current(SequentialBlock unet) {
		return unet.getOutputShape().traverse(0);
	}

	/**
	 * Reads a weight from the dictionary under its published name, checking that it holds the
	 * shape the configuration implies, or allocates an empty one, which this model releases on
	 * {@link #destroy()}, when there is no dictionary.
	 *
	 * @param key  the weight's name
	 * @param dims the expected shape
	 * @return the weight, viewed in the expected shape
	 * @throws IllegalArgumentException if the dictionary lacks the weight or holds it in another shape
	 *                                  (trailing unit dimensions aside)
	 * @see StateDictionary#require(String, TraversalPolicy)
	 */
	private PackedCollection weight(String key, int... dims) {
		TraversalPolicy expected = shape(dims);
		if (stateDictionary == null) {
			PackedCollection empty = new PackedCollection(expected);
			allocated.add(empty);
			return empty;
		}

		return stateDictionary.require(key, expected);
	}

	/**
	 * Checks that the network read every weight of the dictionary.
	 *
	 * @throws IllegalStateException naming a weight the network did not use
	 * @see StateDictionary#requireAllRead(String)
	 */
	protected void validateWeights() {
		if (stateDictionary != null) {
			stateDictionary.requireAllRead("the U-Net");
		}
	}

	@Override
	public void destroy() {
		if (compiled != null) {
			compiled.destroy();
			compiled = null;
		}

		if (model != null) {
			model.destroy();
			model = null;
		}

		allocated.forEach(PackedCollection::destroy);
		allocated.clear();

		if (stateDictionary != null) {
			stateDictionary.destroy();
		}
	}
}
