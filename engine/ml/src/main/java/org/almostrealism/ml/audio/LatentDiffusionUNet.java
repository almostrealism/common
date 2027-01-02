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

import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.UNetFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * The conditional U-Net of a latent diffusion model, assembled for inference from a checkpoint in the
 * layout of the widely used {@code UNet2DConditionModel} module: the denoising network of the Tango
 * text-to-audio models (see {@link LatentDiffusionUNetConfig#tango(int)}) and of other latent
 * diffusion models of the same family.
 *
 * <p>{@link #forward} takes the noisy latent {@code [1, inChannels, height, width]}, the timestep
 * {@code [1, 1]} and the context {@code [1, contextLength, contextWidth]} (the hidden states of the
 * text encoder) and returns the network's prediction, of the latent's shape. The timestep is
 * given as a fraction of the training schedule, the convention of {@link DiffusionSampler} and its
 * strategies; the model embeds it as the step index {@code t * trainTimesteps} the network was trained
 * on. With {@link LatentDiffusionUNetConfig#withContextMask()} the context also holds the validity of
 * every token, which excludes the tokens the encoder padded from cross-attention
 * ({@link #maskedContext}); without it every token is valid. The validity travels with the context, so
 * each pass of a guided step excludes the padding of the prompt it is conditioned on.</p>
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
 * values in the same order, and the shape check of every weight ignores trailing dimensions of size
 * one.</p>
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
 *     after the last block of every level but the full-resolution one: h = upsample(h) to the
 *     resolution of the next skip, which is double or, for an odd encoder size, one less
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
public class LatentDiffusionUNet extends CheckpointDiffusionModel implements UNetFeatures {

	/** The batch the network is built for. Classifier-free guidance runs it once per branch. */
	public static final int BATCH = 1;

	/** The architecture. */
	private final LatentDiffusionUNetConfig config;

	/**
	 * The timestep input: the timestep embedding, joined with the projected global conditioning, if
	 * any. Every residual block projects its shift on a branch of it.
	 *
	 * @see #timeShift(String, int)
	 */
	private SequentialBlock embedding;

	/**
	 * The context input, whose branches the cross-attention keys and values are projected on. It is a
	 * {@link SequentialBlock} so that a parameter update given to the model reaches those projections.
	 */
	private SequentialBlock context;

	/** The validity of every context token, {@code [1, contextLength]}, or {@code null} without a mask. */
	private Block contextMask;

	/**
	 * Creates a U-Net. Nothing is built until the first {@link #compile} or {@link #forward}.
	 *
	 * @param config          the architecture
	 * @param stateDictionary the weights under the module's own names, which this U-Net takes over
	 *                        and destroys with itself, or {@code null} to allocate empty weights
	 */
	public LatentDiffusionUNet(LatentDiffusionUNetConfig config, StateDictionary stateDictionary) {
		super("the U-Net", stateDictionary);
		this.config = config;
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
	 * Returns the shape of the context {@link #forward} takes.
	 *
	 * @return the context shape {@code [1, contextLength, contextWidth]}
	 */
	public TraversalPolicy getContextShape() {
		return shape(BATCH, config.getContextLength(), config.getContextWidth());
	}

	/**
	 * Joins the hidden states of a prompt and the text encoder's attention mask for it into the
	 * context a network {@link LatentDiffusionUNetConfig#withContextMask() conditioned on a context
	 * mask} takes: every token's features followed by its validity.
	 *
	 * <p>{@link #forward} takes the context as data, and a prompt's context is the same at every step
	 * of a sampling run, so the caller evaluates this producer once for each prompt, before sampling,
	 * and gives the result to the {@link DiffusionSampler}.</p>
	 *
	 * @param features the hidden states, {@code [1, contextLength, crossAttentionDim]}
	 * @param mask     one for every token of the prompt and zero for every padding token,
	 *                 {@code [1, contextLength]}
	 * @return a producer of the context, of the shape {@link #getContextShape()} returns
	 * @throws IllegalStateException if the network is not conditioned on a context mask
	 * @throws IllegalArgumentException if the features or the mask have another shape, even one of the
	 *                                  same size
	 */
	public CollectionProducer maskedContext(Producer<PackedCollection> features, Producer<PackedCollection> mask) {
		if (!config.hasContextMask()) {
			throw new IllegalStateException("The U-Net is not conditioned on a context mask");
		}

		int length = config.getContextLength();
		TraversalPolicy featureShape = shape(BATCH, length, config.getCrossAttentionDim());
		Shape.requireShape("context features", features, featureShape);
		Shape.requireShape("context mask", mask, shape(BATCH, length));
		return concat(2, c(features).reshape(featureShape), c(mask).reshape(BATCH, length, 1));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The conditioning is checked before the network is compiled, which the first call does.</p>
	 *
	 * @throws IllegalArgumentException if the context does not have the {@link #getContextShape()
	 *                                  context shape}, or a network with class conditioning is not
	 *                                  given a {@code globalCond} of {@code [1, classEmbedInputDim]}
	 */
	@Override
	public PackedCollection forward(PackedCollection x, PackedCollection t,
									PackedCollection crossAttnCond, PackedCollection globalCond) {
		Shape.requireShape("cross-attention context", crossAttnCond, getContextShape());
		if (config.hasClassEmbedding()) {
			Shape.requireShape("global conditioning", globalCond, shape(BATCH, config.getClassEmbedInputDim()));
		}

		compile(null);
		return config.hasClassEmbedding() ? getCompiled().forward(x, t, crossAttnCond, globalCond)
				: getCompiled().forward(x, t, crossAttnCond);
	}

	/**
	 * Assembles the network: the timestep input, the context input, which every cross-attention
	 * branches, and the global conditioning input, if any; then the encoder half, the middle block,
	 * the decoder half and the output stage. A forward pass runs the inputs last to first, so the
	 * global conditioning input, which the timestep input reads, is added after it.
	 *
	 * @return the network
	 */
	@Override
	protected Model buildModel() {
		TraversalPolicy latent = getLatentShape();
		Model network = new Model(latent);

		int timeDim = config.getTimeEmbedDim();
		int firstChannels = config.getChannels(0);
		Block time = timestepEmbedding(BATCH, timeDim,
				layer("timestepFeatures", shape(BATCH, 1), shape(BATCH, firstChannels),
						timesteps(firstChannels, config.isFlipSinToCos(), config.getFreqShift(),
								config.getTrainTimesteps())),
				createWeight("time_embedding.linear_1.weight", timeDim, firstChannels),
				createWeight("time_embedding.linear_1.bias", timeDim),
				createWeight("time_embedding.linear_2.weight", timeDim, timeDim),
				createWeight("time_embedding.linear_2.bias", timeDim));
		embedding = new SequentialBlock(time.getInputShape());
		embedding.add(time);
		network.addInput(embedding);

		network.addInput(contextInput());

		if (config.hasClassEmbedding()) {
			network.addInput(joinGlobalConditioning());
		}

		SequentialBlock unet = new SequentialBlock(latent);
		unet.add(convolution2d(latent, createWeight("conv_in.weight", firstChannels, config.getInChannels(), 3, 3),
				createWeight("conv_in.bias", firstChannels), 1, 1));

		Deque<Block> skips = new ArrayDeque<>();
		skips.push(unet.branch());
		addEncoder(unet, skips);
		addMiddle(unet);
		addDecoder(unet, skips);

		unet.add(unetOutput(unet.getOutputShape(), config.getNormGroups(), config.getNormEpsilon(),
				createWeight("conv_norm_out.weight", firstChannels), createWeight("conv_norm_out.bias", firstChannels),
				createWeight("conv_out.weight", config.getOutChannels(), firstChannels, 3, 3),
				createWeight("conv_out.bias", config.getOutChannels())));

		network.add(unet);
		return network;
	}

	/**
	 * Builds the context input and the {@link #context} every cross-attention branches: the input
	 * itself, or, when its tokens carry their validity, the features of the tokens on one branch of
	 * it and the {@link #contextMask} on another.
	 *
	 * @return the input, of the shape {@link #getContextShape()} returns
	 */
	private Block contextInput() {
		SequentialBlock input = new SequentialBlock(getContextShape());
		if (!config.hasContextMask()) {
			context = input;
			return input;
		}

		int length = config.getContextLength();
		int features = config.getCrossAttentionDim();
		context = input.branch();
		context.add(subset(getContextShape(), shape(BATCH, length, features), 0, 0, 0));

		SequentialBlock mask = input.branch();
		mask.add(subset(getContextShape(), shape(BATCH, length, 1), 0, 0, features));
		mask.reshape(BATCH, length);
		contextMask = mask;
		return input;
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
				skips.push(unet.branch());
			}

			if (level < config.getLevels() - 1) {
				unet.add(convolution2d(unet.getOutputShape(),
						createWeight(prefix + ".downsamplers.0.conv.weight", channels, channels, 3, 3),
						createWeight(prefix + ".downsamplers.0.conv.bias", channels), 2, 1));
				skips.push(unet.branch());
			}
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
				TraversalPolicy target = skips.getFirst().getOutputShape();
				unet.add(upsample(unet.getOutputShape(), target.length(2), target.length(3),
						createWeight(prefix + ".upsamplers.0.conv.weight", channels, channels, 3, 3),
						createWeight(prefix + ".upsamplers.0.conv.bias", channels)));
			}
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
		TraversalPolicy shape = unet.getOutputShape();
		int inChannels = shape.length(1);
		boolean shortcut = inChannels != outChannels;
		unet.add(unetResnetBlock(shape, config.getNormGroups(), config.getNormEpsilon(),
				createWeight(prefix + ".norm1.weight", inChannels), createWeight(prefix + ".norm1.bias", inChannels),
				createWeight(prefix + ".conv1.weight", outChannels, inChannels, 3, 3),
				createWeight(prefix + ".conv1.bias", outChannels),
				timeShift(prefix, outChannels),
				createWeight(prefix + ".norm2.weight", outChannels), createWeight(prefix + ".norm2.bias", outChannels),
				createWeight(prefix + ".conv2.weight", outChannels, outChannels, 3, 3),
				createWeight(prefix + ".conv2.bias", outChannels),
				shortcut ? createWeight(prefix + ".conv_shortcut.weight", outChannels, inChannels, 1, 1) : null,
				shortcut ? createWeight(prefix + ".conv_shortcut.bias", outChannels) : null));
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
		TraversalPolicy shape = unet.getOutputShape();
		int channels = shape.length(1);
		int positions = shape.length(2) * shape.length(3);
		int contextDim = config.getCrossAttentionDim();
		int contextLength = config.getContextLength();
		int inner = 4 * channels;
		String block = prefix + ".transformer_blocks.0";

		Block transformerBlock = crossAttentionTransformerBlock(BATCH, positions, contextLength,
				heads, config.getLayerNormEpsilon(),
				createWeight(block + ".norm1.weight", channels), createWeight(block + ".norm1.bias", channels),
				createWeight(block + ".attn1.to_q.weight", channels, channels),
				createWeight(block + ".attn1.to_k.weight", channels, channels),
				createWeight(block + ".attn1.to_v.weight", channels, channels),
				createWeight(block + ".attn1.to_out.0.weight", channels, channels),
				createWeight(block + ".attn1.to_out.0.bias", channels),
				createWeight(block + ".norm2.weight", channels), createWeight(block + ".norm2.bias", channels),
				createWeight(block + ".attn2.to_q.weight", channels, channels),
				createWeight(block + ".attn2.to_k.weight", channels, contextDim),
				createWeight(block + ".attn2.to_v.weight", channels, contextDim),
				createWeight(block + ".attn2.to_out.0.weight", channels, channels),
				createWeight(block + ".attn2.to_out.0.bias", channels),
				context, contextMask,
				createWeight(block + ".norm3.weight", channels), createWeight(block + ".norm3.bias", channels),
				createWeight(block + ".ff.net.0.proj.weight", 2 * inner, channels),
				createWeight(block + ".ff.net.0.proj.bias", 2 * inner),
				createWeight(block + ".ff.net.2.weight", channels, inner),
				createWeight(block + ".ff.net.2.bias", channels));

		unet.add(unetSpatialTransformer(shape, config.getNormGroups(), config.getTransformerNormEpsilon(),
				createWeight(prefix + ".norm.weight", channels), createWeight(prefix + ".norm.bias", channels),
				createWeight(prefix + ".proj_in.weight", channels, channels), createWeight(prefix + ".proj_in.bias", channels),
				transformerBlock,
				createWeight(prefix + ".proj_out.weight", channels, channels), createWeight(prefix + ".proj_out.bias", channels)));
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
		global.add(dense(createWeight("class_embedding.weight", timeDim, classDim),
				createWeight("class_embedding.bias", timeDim)));
		embedding.add(config.isClassEmbeddingsConcat()
				? concat(1, global).apply(shape(BATCH, timeDim))
				: accum(shape(BATCH, timeDim), global));
		return global;
	}

	/**
	 * Projects the embedding to a residual block's per-channel shift,
	 * {@code linear(silu(embedding))}, on a branch of the embedding. A backward pass sums the
	 * gradients of every shift before it passes them on to the timestep and class embedding weights.
	 *
	 * @param prefix      the residual block's weight prefix
	 * @param outChannels the residual block's output channels
	 * @return the block producing the shift, {@code [1, outChannels]}
	 */
	private Block timeShift(String prefix, int outChannels) {
		SequentialBlock shift = embedding.branch();
		shift.add(silu());
		shift.add(dense(createWeight(prefix + ".time_emb_proj.weight", outChannels, config.getBlocksTimeEmbedDim()),
				createWeight(prefix + ".time_emb_proj.bias", outChannels)));
		return shift;
	}
}
