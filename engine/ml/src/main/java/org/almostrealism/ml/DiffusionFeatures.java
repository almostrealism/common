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
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.Block;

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
	 * folds each 2x2 block of pixels into the channels) followed by a convolution.
	 */
	String UNET_RESAMPLING_ASSET = "/pdsl/unet_resampling.pdsl";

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
	 * @param flip Whether to flip the frequency order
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
	 * @param flip Whether to flip the frequency order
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
	 * <p>With {@code half = inputCount / 2}, frequency {@code i} is
	 * {@code exp(-ln(maxPeriod) * i / (half - downscaleFreqShift))}, and the argument of
	 * timestep {@code t} at that frequency is {@code scale * t * frequency}. The embedding
	 * holds the sines of the {@code half} arguments followed by their cosines, or the cosines
	 * followed by the sines when {@code flip} is set: the timestep embedding of the latent
	 * diffusion U-Nets of image and audio diffusion models. A {@code scale} other than one lets
	 * a caller that holds the timestep as a fraction of the training schedule embed it as the
	 * step index the model was trained on.</p>
	 *
	 * @param inputCount Output embedding dimension, which must be even (uses inputCount/2 frequencies)
	 * @param flip Whether the cosines come first
	 * @param downscaleFreqShift Shift applied when computing frequency spacing
	 * @param scale Factor applied to the timestep before it multiplies the frequencies
	 * @param maxPeriod Maximum period for the sinusoidal functions (default 10000)
	 * @return Factor mapping a {@code [batch, 1]} timestep input to its {@code [batch, inputCount]} embedding
	 * @throws IllegalArgumentException if {@code inputCount} is odd or smaller than two
	 */
	default Factor<PackedCollection> timesteps(int inputCount, boolean flip, double downscaleFreqShift, double scale, int maxPeriod) {
		if (inputCount < 2 || inputCount % 2 != 0) {
			throw new IllegalArgumentException("Timestep embeddings require an even width, not " + inputCount);
		}

		int hDim = inputCount / 2;
		CollectionProducer frequencies = integers(0, hDim)
				.multiply(-Math.log(maxPeriod) / (hDim - downscaleFreqShift)).exp()
				.multiply(scale / (2.0 * Math.PI)).reshape(hDim, 1);

		return input -> {
			int batch = shape(input).getTotalSize();
			return fourierFeatures(batch, inputCount, c(input).reshape(batch, 1), frequencies, flip);
		};
	}

	/**
	 * Builds the Fourier feature projection over a frequency matrix supplied as a producer, so that
	 * a computed (rather than learned) frequency ladder can drive it without leaving the graph: the
	 * cosines of {@code 2 * pi * input * frequencies^T} followed by their sines.
	 *
	 * @param batchSize   batch dimension
	 * @param outFeatures number of output features; must be even for sin/cos pairs
	 * @param input       the scalar input producer of shape {@code [batchSize, inFeatures]}
	 * @param frequencies the projection matrix producer of shape {@code [outFeatures/2, inFeatures]}
	 * @return a producer of the Fourier feature projection
	 */
	default CollectionProducer fourierFeatures(int batchSize, int outFeatures,
											   Producer<PackedCollection> input,
											   Producer<PackedCollection> frequencies) {
		return fourierFeatures(batchSize, outFeatures, input, frequencies, true);
	}

	/**
	 * Builds the Fourier feature projection over a frequency matrix supplied as a producer: the
	 * arguments {@code 2 * pi * input * frequencies^T}, {@code [batchSize, outFeatures / 2]}, and
	 * then their cosines and sines, in that order or the reverse. This is the one computation behind
	 * every sinusoidal embedding of this interface and its extensions, whether the frequencies are
	 * learned, a geometric ladder or the timestep ladder of {@link #timesteps}.
	 *
	 * @param batchSize    batch dimension
	 * @param outFeatures  number of output features; must be even for sin/cos pairs
	 * @param input        the scalar input producer of shape {@code [batchSize, inFeatures]}
	 * @param frequencies  the projection matrix producer of shape {@code [outFeatures/2, inFeatures]}
	 * @param cosinesFirst whether the cosines precede the sines
	 * @return a producer of the Fourier feature projection, {@code [batchSize, outFeatures]}
	 * @throws IllegalArgumentException if {@code outFeatures} is odd
	 */
	default CollectionProducer fourierFeatures(int batchSize, int outFeatures,
											   Producer<PackedCollection> input,
											   Producer<PackedCollection> frequencies,
											   boolean cosinesFirst) {
		if (outFeatures % 2 != 0) {
			throw new IllegalArgumentException("Output features must be even for Fourier features");
		}

		CollectionProducer f = multiply(c(2.0 * Math.PI), matmul(c(input), c(frequencies).transpose(1)));
		TraversalPolicy shape = shape(batchSize, outFeatures);
		return cosinesFirst ? concat(shape, cos(f), sin(f)) : concat(shape, sin(f), cos(f));
	}

	/**
	 * Builds the sinusoidal timestep features of {@link #timesteps(int, boolean, double, double, int)}
	 * as a layer, mapping {@code [batch, 1]} timesteps to {@code [batch, width]} features with a
	 * maximum period of 10000.
	 *
	 * @param batch              the number of timesteps
	 * @param width              the feature width, which must be even
	 * @param flip               whether the cosines come first
	 * @param downscaleFreqShift shift applied when computing frequency spacing
	 * @param scale              factor applied to the timestep before it multiplies the frequencies
	 * @return the timestep feature layer
	 */
	default Block timestepFeatures(int batch, int width, boolean flip, double downscaleFreqShift, double scale) {
		return layer("timestepFeatures", shape(batch, 1), shape(batch, width),
				timesteps(width, flip, downscaleFreqShift, scale));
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

		// dense(int, int) initializes its weights from a scaled random normal (randn / inputSize)
		// and its bias to zero; create and initialize the weights the same way so this method still
		// builds a randomly-initialized MLP, then let the silu_mlp asset define the structure.
		randnInit(weightIn, 1.0 / inputCount).get().run();
		randnInit(weightOut, 1.0 / timeLen).get().run();

		return siluMlp(shape(inputCount), weightIn, biasIn, weightOut, biasOut);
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
	 * initializes an untrained convolution: normal samples scaled by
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
		randnInit(weight, scale).get().run();
		randnInit(bias, scale).get().run();

		try {
			return resamplingLayer(layer, inputShape, weight, bias);
		} catch (RuntimeException e) {
			weight.destroy();
			bias.destroy();
			throw e;
		}
	}

	/**
	 * Builds the upsampling stage of {@link #UNET_RESAMPLING_ASSET} over a convolution a checkpoint
	 * supplies: nearest-neighbour 2x upsampling followed by a 3x3 convolution with zero padding 1,
	 * {@code (batch, channels, h, w) -> (batch, outChannels, 2h, 2w)}.
	 *
	 * @param inputShape the feature map shape {@code [batch, channels, height, width]}
	 * @param convWeight the convolution weight {@code [outChannels, channels, 3, 3]}
	 * @param convBias   the convolution bias {@code [outChannels]}, or {@code null}
	 * @return the upsampling block
	 */
	default Block upsample(TraversalPolicy inputShape, PackedCollection convWeight, PackedCollection convBias) {
		return resamplingLayer("unet_upsample", inputShape, convWeight, convBias);
	}

	/**
	 * Builds the strided downsampling stage of {@link #UNET_RESAMPLING_ASSET} over a convolution a
	 * checkpoint supplies: a 3x3 convolution with stride 2 and zero padding 1,
	 * {@code (batch, channels, h, w) -> (batch, outChannels, h/2, w/2)} for an even height and
	 * width. This is the downsampler of the latent diffusion U-Nets, whose checkpoints carry its
	 * weight; {@link #downsample(int, int)} builds the pixel-unshuffle stage instead.
	 *
	 * @param inputShape the feature map shape {@code [batch, channels, height, width]}
	 * @param convWeight the convolution weight {@code [outChannels, channels, 3, 3]}
	 * @param convBias   the convolution bias {@code [outChannels]}, or {@code null}
	 * @return the downsampling block
	 */
	default Block stridedDownsample(TraversalPolicy inputShape, PackedCollection convWeight,
									PackedCollection convBias) {
		return resamplingLayer("unet_downsample_strided", inputShape, convWeight, convBias);
	}

	/**
	 * Builds a layer of {@link #UNET_RESAMPLING_ASSET} for a {@code [batch, channels, height, width]}
	 * feature map, binding the dimensions of the map and the convolution weight and bias. A layer
	 * that does not declare the dimensions ignores them.
	 *
	 * @param layer      the layer of the asset to build
	 * @param inputShape the shape of the feature map
	 * @param weight     the convolution weight
	 * @param bias       the convolution bias, or {@code null}
	 * @return the resampling block
	 */
	private Block resamplingLayer(String layer, TraversalPolicy inputShape,
								  PackedCollection weight, PackedCollection bias) {
		Map<String, Object> args = new HashMap<>();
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
