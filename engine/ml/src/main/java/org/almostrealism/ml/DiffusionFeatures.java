/*
 * Copyright 2025 Michael Murray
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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.relation.Factor;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Provides building blocks for diffusion model architectures.
 *
 * <p>This interface contains methods for constructing components commonly used in
 * diffusion models such as Stable Diffusion, DALL-E, and similar image generation
 * architectures. Key components include:</p>
 *
 * <ul>
 *   <li><strong>Timestep embeddings:</strong> Sinusoidal embeddings to condition on diffusion timestep</li>
 *   <li><strong>Upsampling:</strong> 2x spatial upsampling with convolution</li>
 *   <li><strong>Downsampling:</strong> 2x spatial downsampling with convolution</li>
 * </ul>
 *
 * <h2>Timestep Conditioning</h2>
 * <p>Diffusion models require conditioning on the current noise level (timestep).
 * The {@link #timesteps} method provides sinusoidal embeddings similar to those
 * used in transformers, enabling the model to distinguish between different
 * noise levels during denoising.</p>
 *
 * <h2>U-Net Architecture Support</h2>
 * <p>The {@link #upsample} and {@link #downsample} methods support building U-Net
 * architectures commonly used in diffusion models. These handle spatial resolution
 * changes while maintaining channel information. Their structure is defined by the
 * {@code unet_resampling.pdsl} asset ({@link #UNET_RESAMPLING_ASSET}); the methods create
 * the convolution weights and build the asset's layers.</p>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * // Create timestep embedding layer
 * Block timestepMLP = timestepEmbeddings(inputDim, hiddenDim, outputDim);
 *
 * // Build U-Net encoder block
 * SequentialBlock encoder = new SequentialBlock(inputShape);
 * encoder.add(convBlock(...));
 * encoder.add(downsample(channels).apply(encoder.getOutputShape()));
 *
 * // Build U-Net decoder block
 * SequentialBlock decoder = new SequentialBlock(encoderShape);
 * decoder.add(upsample(channels, outChannels).apply(decoder.getOutputShape()));
 * decoder.add(convBlock(...));
 * }</pre>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see org.almostrealism.layers.LayerFeatures
 */
public interface DiffusionFeatures extends LayerFeatures {

	/**
	 * Classpath location of the asset describing the two-layer SiLU MLP structure. Its
	 * {@code silu_mlp} layer is the single definition of the {@code dense -> silu -> dense}
	 * projection head that {@link #siluMlp(TraversalPolicy, PackedCollection, PackedCollection,
	 * PackedCollection, PackedCollection, ComputeRequirement...)} builds, mirroring the
	 * producer-level {@link #siluMlp(CollectionProducer, PackedCollection, PackedCollection,
	 * PackedCollection, PackedCollection)} in {@link LayerFeatures}.
	 */
	String SILU_MLP_ASSET = "/pdsl/silu_mlp.pdsl";

	/**
	 * Classpath location of the asset describing the U-Net resampling stages. Its
	 * {@code unet_upsample} and {@code unet_downsample} layers are the single definition of the
	 * structure that {@link #upsample(int, int)} and {@link #downsample(int, int)} build: a
	 * rearrangement of the feature map (nearest-neighbour 2x upsampling, or a pixel unshuffle that
	 * folds each 2x2 block of pixels into the channels) followed by a convolution. Its
	 * {@code unet_upsample_to} layer is the upsampling that ends at a given height and width, built by
	 * {@link #upsample(TraversalPolicy, int, int, PackedCollection, PackedCollection)}.
	 */
	String UNET_RESAMPLING_ASSET = "/pdsl/unet_resampling.pdsl";

	/**
	 * Classpath location of the timestep-embedding composition asset. Its {@code timestep_embedding}
	 * layer is the single definition of the {@code features -> silu_mlp} composition that
	 * {@link #timestepEmbedding(int, int, Block, PackedCollection, PackedCollection, PackedCollection,
	 * PackedCollection)} builds: the injected timestep feature block followed by the two-layer SiLU MLP
	 * (imported from {@link #SILU_MLP_ASSET}).
	 */
	String TIMESTEP_EMBEDDING_ASSET = "/pdsl/timestep_embedding.pdsl";

	/**
	 * Builds the two-layer SiLU MLP {@code dense -> silu -> dense} as a {@link Block} from the
	 * {@code silu_mlp} layer of {@link #SILU_MLP_ASSET}.
	 *
	 * <p>The structure is not assembled here: the asset composes the first projection, the SiLU
	 * activation and the second projection. This method only binds the two projections and loads
	 * the asset for the given input shape. It is the block-level counterpart of the producer
	 * {@link #siluMlp(CollectionProducer, PackedCollection, PackedCollection, PackedCollection,
	 * PackedCollection)}, and computes the same {@code w_out . silu(w_in . x + b_in) + b_out}.</p>
	 *
	 * @param inputShape   the shape of the conditioning vector fed to the first projection
	 * @param weightIn     first linear weight, shape {@code [hidden, in]}
	 * @param biasIn       first linear bias, shape {@code [hidden]}
	 * @param weightOut    second linear weight, shape {@code [out, hidden]}
	 * @param biasOut      second linear bias, shape {@code [out]}
	 * @param requirements compute requirements applied to every layer the asset builds
	 * @return the MLP block mapping {@code inputShape} to its output width
	 */
	default Block siluMlp(TraversalPolicy inputShape,
						  PackedCollection weightIn, PackedCollection biasIn,
						  PackedCollection weightOut, PackedCollection biasOut,
						  ComputeRequirement... requirements) {
		Map<String, Object> args = new HashMap<>();
		args.put("w_in", weightIn);
		args.put("b_in", biasIn);
		args.put("w_out", weightOut);
		args.put("b_out", biasOut);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(SILU_MLP_ASSET), "silu_mlp",
				inputShape, args, requirements);
	}

	/**
	 * Creates sinusoidal timestep embeddings with default scale.
	 *
	 * @param inputCount Output embedding dimension (will use inputCount/2 frequencies)
	 * @param flip Whether the cosines come before the sines
	 * @param downscaleFreqShift Shift applied to frequency downscaling
	 * @return Factor that computes timestep embeddings from input timesteps
	 */
	default Factor<PackedCollection> timesteps(int inputCount, boolean flip, double downscaleFreqShift) {
		return timesteps(inputCount, flip, downscaleFreqShift, 1.0);
	}

	/**
	 * Creates sinusoidal timestep embeddings with custom scale.
	 *
	 * @param inputCount Output embedding dimension
	 * @param flip Whether the cosines come before the sines
	 * @param downscaleFreqShift Shift applied to frequency downscaling
	 * @param scale Scaling factor for the embeddings
	 * @return Factor that computes timestep embeddings from input timesteps
	 */
	default Factor<PackedCollection> timesteps(int inputCount, boolean flip, double downscaleFreqShift, double scale) {
		return timesteps(inputCount, flip, downscaleFreqShift, scale, 10000);
	}

	/**
	 * Creates sinusoidal timestep embeddings for diffusion model conditioning.
	 *
	 * <p>Similar to positional embeddings in transformers, these embeddings encode
	 * the diffusion timestep (noise level) as a continuous vector that the model
	 * can use to condition its predictions. The embeddings use exponentially-spaced
	 * frequencies for a smooth representation across all timesteps.</p>
	 *
	 * <p>With {@code h = inputCount / 2} frequencies {@code w_i = exp(-ln(maxPeriod) * i / (h -
	 * downscaleFreqShift))}, the embedding of timestep {@code t} is {@code sin(scale * t * w_i)} in
	 * its first {@code h} entries and {@code cos(scale * t * w_i)} in the next {@code h}, or the
	 * cosines first when {@code flip} is set; an odd {@code inputCount} leaves a final zero. It is
	 * the {@link #sinusoidalPositions(io.almostrealism.relation.Producer, int, boolean, double,
	 * double, double) sinusoidal table} of the timesteps, the one a Transformer's position table is built from.</p>
	 *
	 * @param inputCount Output embedding dimension, at least two (uses inputCount/2 frequencies)
	 * @param flip Whether the cosines come before the sines
	 * @param downscaleFreqShift Shift applied when computing frequency spacing
	 * @param scale Scaling factor applied to the arguments of the sinusoids
	 * @param maxPeriod Maximum period for the sinusoidal functions (default 10000)
	 * @return Factor that maps {@code n} timesteps to their {@code [n, inputCount]} embeddings
	 * @throws IllegalArgumentException if {@code inputCount} is smaller than two, too narrow for a
	 *                                  single sine and cosine
	 */
	default Factor<PackedCollection> timesteps(int inputCount, boolean flip, double downscaleFreqShift, double scale, int maxPeriod) {
		if (inputCount < 2) {
			throw new IllegalArgumentException("Timestep embeddings require a width of at least two, not " + inputCount);
		}

		return input -> sinusoidalPositions(input, inputCount, flip, downscaleFreqShift, scale, maxPeriod);
	}

	/**
	 * Builds the timestep embedding — an injected timestep feature block followed by the two-layer SiLU
	 * MLP — as a {@link Block} from the {@link #TIMESTEP_EMBEDDING_ASSET} asset, mapping a
	 * {@code [batch, 1]} timestep to a {@code [batch, embedDim]} embedding.
	 *
	 * <p>The composition is not assembled here: the asset places the {@code features} block, then the
	 * {@code silu_mlp} layer of {@link #SILU_MLP_ASSET} ({@code dense -> silu -> dense}) over its output.
	 * This method only binds the two MLP projections, injects the feature block and loads the asset. The
	 * features arrive as a block rather than being written out in the asset because the networks build
	 * them in different ways: a latent diffusion U-Net takes the sinusoids of {@link #timesteps}, and a
	 * diffusion transformer learned or fixed Fourier features. The choice belongs to the caller, not to
	 * this composition.</p>
	 *
	 * @param batchSize batch size
	 * @param embedDim  embedding dimension
	 * @param features  the timestep feature block mapping {@code [batch, 1]} to {@code [batch, featureDim]}
	 * @param weight0   first linear weight, shape {@code [embedDim, featureDim]}
	 * @param bias0     first linear bias, shape {@code [embedDim]}
	 * @param weight2   second linear weight, shape {@code [embedDim, embedDim]}
	 * @param bias2     second linear bias, shape {@code [embedDim]}
	 * @return the embedding block
	 */
	default Block timestepEmbedding(int batchSize, int embedDim, Block features,
									PackedCollection weight0, PackedCollection bias0,
									PackedCollection weight2, PackedCollection bias2) {
		Map<String, Object> args = new HashMap<>();
		args.put("features", features);
		args.put("w_in", weight0);
		args.put("b_in", bias0);
		args.put("w_out", weight2);
		args.put("b_out", bias2);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(TIMESTEP_EMBEDDING_ASSET), "timestep_embedding",
				shape(batchSize, 1), args);
	}

	/**
	 * Creates a timestep embedding MLP with matching input and output dimensions.
	 *
	 * @param inputCount Dimension of input timestep features
	 * @param timeLen Hidden layer dimension (and output dimension)
	 * @return MLP block for timestep embedding projection
	 */
	default Block timestepEmbeddings(int inputCount, int timeLen) {
		return timestepEmbeddings(inputCount, timeLen, timeLen);
	}

	/**
	 * Creates a timestep embedding MLP that projects timestep features through a hidden layer.
	 *
	 * <p>This creates a 2-layer MLP with SiLU activation, commonly used to project
	 * raw timestep embeddings into a form suitable for conditioning U-Net blocks:</p>
	 * <pre>
	 * timestep -> Linear(inputCount, timeLen) -> SiLU -> Linear(timeLen, outLen)
	 * </pre>
	 *
	 * <p>The structure is the one {@link #siluMlp(TraversalPolicy, PackedCollection, PackedCollection,
	 * PackedCollection, PackedCollection, ComputeRequirement...)} builds. The weights are drawn during
	 * the block's setup, as those of {@link #dense(int, int)} are: a normal sample divided by the
	 * width of the layer's input, with a bias of zero.</p>
	 *
	 * @param inputCount Dimension of input timestep features
	 * @param timeLen Hidden layer dimension
	 * @param outLen Output dimension (typically matches model hidden dimension)
	 * @return MLP block for timestep embedding projection
	 */
	default Block timestepEmbeddings(int inputCount, int timeLen, int outLen) {
		PackedCollection weightIn = new PackedCollection(shape(timeLen, inputCount));
		PackedCollection biasIn = new PackedCollection(shape(timeLen));
		PackedCollection weightOut = new PackedCollection(shape(outLen, timeLen));
		PackedCollection biasOut = new PackedCollection(shape(outLen));

		OperationList initialization = new OperationList();
		initialization.add(randnInit(weightIn, 1.0 / inputCount));
		initialization.add(randnInit(weightOut, 1.0 / timeLen));

		SequentialBlock embedding = new SequentialBlock(shape(inputCount), initialization);
		embedding.add(siluMlp(shape(inputCount), weightIn, biasIn, weightOut, biasOut));
		return embedding;
	}

	/**
	 * Creates a 2x upsampling function with same input/output channels.
	 *
	 * @param dim Number of input and output channels
	 * @return Function that creates upsampling block for a given input shape
	 */
	default Function<TraversalPolicy, Block> upsample(int dim) {
		return upsample(dim, dim);
	}

	/**
	 * Creates a 2x spatial upsampling function for image tensors.
	 *
	 * <p>The block doubles the spatial dimensions (height and width) using nearest-neighbor
	 * interpolation, then applies a 3x3 convolution with zero padding 1 to refine the upsampled
	 * features. This is the standard upsampling approach used in U-Net decoders.</p>
	 *
	 * <p>The structure is the {@code unet_upsample} layer of {@link #UNET_RESAMPLING_ASSET}. This
	 * method only creates the convolution's randomly initialized weight
	 * {@code [dimOut, dim, 3, 3]} and bias {@code [dimOut]} and builds that layer for the input
	 * shape, which must therefore have {@code dim} channels.</p>
	 *
	 * <p>Shape transformation: (batch, dim, h, w) -> (batch, dimOut, h*2, w*2)</p>
	 *
	 * @param dim Number of input channels
	 * @param dimOut Number of output channels
	 * @return Function that creates upsampling block for a given input shape
	 */
	default Function<TraversalPolicy, Block> upsample(int dim, int dimOut) {
		return shape -> resamplingStage("unet_upsample", shape, dim, dimOut, 3);
	}

	/**
	 * Builds an upsampling stage that ends at the given height and width, from an existing
	 * convolution weight and bias. A U-Net decoder uses it to reach the resolution of the encoder
	 * map it is about to be joined with.
	 *
	 * <p>A strided 3x3 downsampling convolution with padding 1
	 * ({@link #convolution2d(TraversalPolicy, PackedCollection, PackedCollection, int, int,
	 * ComputeRequirement...)} with a stride of 2) rounds an odd size up, so a height of 102 passes
	 * through 51, 26 and 13. Doubling 26 gives 52 rows where the encoder had 51; this stage gives
	 * the 51 that resizing by nearest neighbour to that size gives, which is the convention of the
	 * reference latent diffusion U-Nets. Each target size is therefore twice the input size or one
	 * less than that, and any other is rejected.</p>
	 *
	 * <p>The structure is the {@code unet_upsample_to} layer of {@link #UNET_RESAMPLING_ASSET}.</p>
	 *
	 * @param inputShape the shape of the feature map, {@code [batch, channels, h, w]}
	 * @param height     the output height, {@code 2 * h} or {@code 2 * h - 1}
	 * @param width      the output width, {@code 2 * w} or {@code 2 * w - 1}
	 * @param weight     the convolution weight, {@code [outChannels, channels, 3, 3]}
	 * @param bias       the convolution bias, {@code [outChannels]}, or {@code null}
	 * @return a block mapping {@code inputShape} to {@code [batch, outChannels, height, width]}
	 * @throws IllegalArgumentException if either target size is not one this stage can end at
	 */
	default Block upsample(TraversalPolicy inputShape, int height, int width,
						   PackedCollection weight, PackedCollection bias) {
		if (inputShape.getDimensions() != 4) {
			throw new IllegalArgumentException("upsampling takes a [batch, channels, height, width] map, not "
					+ inputShape);
		}

		int doubledHeight = 2 * inputShape.length(2);
		int doubledWidth = 2 * inputShape.length(3);
		if (height < doubledHeight - 1 || height > doubledHeight
				|| width < doubledWidth - 1 || width > doubledWidth) {
			throw new IllegalArgumentException("a " + inputShape.length(2) + "x" + inputShape.length(3)
					+ " map cannot be upsampled to " + height + "x" + width
					+ "; each size must be double the input's, or one less than that");
		}

		Map<String, Object> args = new HashMap<>();
		args.put("out_height", height);
		args.put("out_width", width);
		return resamplingStage("unet_upsample_to", inputShape, weight, bias, args);
	}

	/**
	 * Creates a 2x downsampling function with same input/output channels.
	 *
	 * @param dim Number of input and output channels
	 * @return Function that creates downsampling block for a given input shape
	 */
	default Function<TraversalPolicy, Block> downsample(int dim) {
		return downsample(dim, dim);
	}

	/**
	 * Creates a 2x spatial downsampling function for image tensors.
	 *
	 * <p>This method halves the spatial dimensions (height and width) using a
	 * pixel-unshuffle operation that rearranges spatial information into channels,
	 * followed by a 1x1 convolution to project back to the desired channel count.
	 * This approach preserves more information than strided convolution or pooling.</p>
	 *
	 * <p>Shape transformation: (batch, dim, h, w) -> (batch, dimOut, h/2, w/2)</p>
	 *
	 * <p>Implementation:</p>
	 * <ol>
	 *   <li>Pixel unshuffle: (batch, c, h, w) -> (batch, c*4, h/2, w/2), input channel {@code c}
	 *       at {@code (2i + p, 2j + q)} becoming channel {@code 4c + 2p + q} at {@code (i, j)}</li>
	 *   <li>1x1 convolution: (batch, c*4, h/2, w/2) -> (batch, dimOut, h/2, w/2)</li>
	 * </ol>
	 *
	 * <p>The structure is the {@code unet_downsample} layer of {@link #UNET_RESAMPLING_ASSET}.
	 * This method only creates the convolution's randomly initialized weight
	 * {@code [dimOut, dim * 4, 1, 1]} and bias {@code [dimOut]} and builds that layer for the
	 * input shape, which must therefore have {@code dim} channels and an even height and width.</p>
	 *
	 * @param dim Number of input channels
	 * @param dimOut Number of output channels
	 * @return Function that creates downsampling block for a given input shape
	 */
	default Function<TraversalPolicy, Block> downsample(int dim, int dimOut) {
		return shape -> resamplingStage("unet_downsample", shape, dim * 4, dimOut, 1);
	}

	/**
	 * Builds a layer of {@link #UNET_RESAMPLING_ASSET} for a {@code [batch, channels, height, width]}
	 * feature map, binding the dimensions of the map and a new convolution weight and bias. They are
	 * initialized as {@link #convolution2d(TraversalPolicy, int, int, int, boolean, ComputeRequirement...)}
	 * initializes an untrained convolution, during the block's setup: normal samples scaled by
	 * {@code 1 / (convChannels * kernel * kernel)}. The asset validates the map against the weight
	 * only while the layer is built, so when it rejects the map (for example because its channels
	 * do not match {@code convChannels}) the weight and bias are destroyed before the exception
	 * propagates; they would otherwise hold native memory that nothing references.
	 *
	 * @param layer        the layer of the asset to build
	 * @param inputShape   the shape of the feature map
	 * @param convChannels the input channels of the convolution, which the asset requires to be the
	 *                     channels of the map its rearrangement produces
	 * @param outChannels  the output channels of the convolution
	 * @param kernel       the height and width of the square convolution kernel
	 * @return the resampling block
	 */
	private Block resamplingStage(String layer, TraversalPolicy inputShape,
								  int convChannels, int outChannels, int kernel) {
		PackedCollection weight = new PackedCollection(shape(outChannels, convChannels, kernel, kernel));
		PackedCollection bias = new PackedCollection(shape(outChannels));
		double scale = 1.0 / (convChannels * kernel * kernel);
		OperationList initialization = new OperationList();
		initialization.add(randnInit(weight, scale));
		initialization.add(randnInit(bias, scale));

		try {
			SequentialBlock stage = new SequentialBlock(inputShape, initialization);
			stage.add(resamplingStage(layer, inputShape, weight, bias, new HashMap<>()));
			return stage;
		} catch (RuntimeException e) {
			weight.destroy();
			bias.destroy();
			throw e;
		}
	}

	/**
	 * Builds a layer of {@link #UNET_RESAMPLING_ASSET} for a {@code [batch, channels, height, width]}
	 * feature map from an existing convolution weight and bias.
	 *
	 * @param layer      the layer of the asset to build
	 * @param inputShape the shape of the feature map
	 * @param weight     the convolution weight, {@code [outChannels, inChannels, kernel, kernel]}
	 * @param bias       the convolution bias, {@code [outChannels]}, or {@code null}
	 * @param extraArgs  arguments the layer takes beyond the map's dimensions and the convolution
	 * @return the resampling block
	 */
	private Block resamplingStage(String layer, TraversalPolicy inputShape,
								  PackedCollection weight, PackedCollection bias,
								  Map<String, Object> extraArgs) {
		Map<String, Object> args = new HashMap<>(extraArgs);
		args.put("batch", inputShape.length(0));
		args.put("channels", inputShape.length(1));
		args.put("height", inputShape.length(2));
		args.put("width", inputShape.length(3));
		args.put("conv_weight", weight);
		args.put("conv_bias", bias);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(UNET_RESAMPLING_ASSET), layer, inputShape, args);
	}
}
