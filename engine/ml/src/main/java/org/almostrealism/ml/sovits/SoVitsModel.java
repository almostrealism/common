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

package org.almostrealism.ml.sovits;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.ConvolutionWeights;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.ml.RelativePositionAttentionFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.model.WeightedBlock;
import org.almostrealism.time.HarmonicSourceFeatures;

/**
 * The inference path of the so-vits-svc singing voice conversion synthesizer, from frame-rate
 * content features, pitch, voicing and speaker identity to a waveform, over weights in the
 * published checkpoint layout (see {@link SoVitsConfig#weightShapes()}).
 *
 * <p>The model's main input is the content, {@code [B, contentChannels, T]}; its auxiliary
 * inputs, in {@link org.almostrealism.model.CompiledModel#forward} order, are the excitation
 * noise {@code [B, harmonics, T * hop]}, the pitch in Hz {@code [B, T]} (zero where unvoiced),
 * the voicing flag {@code [B, T]}, the speaker weights {@code [B, speakers]} (one-hot, or a mix),
 * the prior noise {@code [B, latent, T]} and the initial phase of each harmonic in cycles
 * {@code [B, harmonics]}. The excitation input comes first because it reads the captured pitch
 * and phase, and a compiled model runs its auxiliary inputs in reverse order of
 * {@link Model#addInput addition}. The three random inputs are the random draws of the published
 * inference, supplied by the caller so that a seed (or a reference's recorded noise) determines
 * the output. The output is the waveform {@code [B, 1, T * hop]}.</p>
 *
 * <p>Stages, with {@code N = T * hop}:</p>
 * <ol>
 *   <li><b>Speaker</b>: {@code g = speaker . emb_g}, {@code [B, gin, 1]}.</li>
 *   <li><b>Prior</b>: {@code pre(content) + emb_uv[uv] + f0_emb[coarse(f0)]}, the relative-position
 *       encoder layers, and a pointwise projection to mean and log-scale; the sample
 *       {@code m + noise * exp(logs) * noiseScale}.</li>
 *   <li><b>Flow</b>, inverted: for each coupling from last to first, a channel flip and the
 *       inverse mean-only coupling with network {@code post(WN(pre(x0), g))}.</li>
 *   <li><b>Decoder</b> (NSF-HiFi-GAN): {@code conv_pre(z) + cond(g)}; per stage, leaky
 *       rectification, transposed convolution, the merged harmonic excitation brought to the
 *       stage's rate by a strided convolution, and the mean of the residual blocks; then leaky
 *       rectification, {@code conv_post} and {@code tanh}.</li>
 * </ol>
 *
 * <p>Each encoder layer, coupling and decoder stage is its own layer of the model, so each is
 * built over a fresh input: composing all of them into one expression would make every reuse of
 * an intermediate (a residual read twice, a signal read by three residual blocks) multiply
 * through the depth of the graph. The stage methods are public so that each stage can be
 * evaluated alone against reference activations, once {@link #setup()} has computed the filters of
 * the weight-normalised convolutions; compiling the model runs it. Sequence masks are omitted:
 * inference runs on whole, unpadded sequences, for which the published masks are all ones.</p>
 */
public class SoVitsModel extends Model implements RelativePositionAttentionFeatures, HarmonicSourceFeatures {

	/** The name prefix of the prior encoder's layers. */
	private static final String ENCODER = "enc_p.enc_.";

	/** The hyperparameters. */
	private final SoVitsConfig config;

	/** The weights, under the published names. */
	private final StateDictionary weights;

	/** The batch size. */
	private final int batch;

	/** The number of content frames. */
	private final int frames;

	/** The content projection {@code pre}. */
	private final ConvolutionWeights contentProjection;

	/** The prior encoder's layers. */
	private final EncoderLayer[] encoderLayers;

	/** The projection of the prior encoder's output to mean and log-scale. */
	private final ConvolutionWeights priorProjection;

	/** The flow's couplings. */
	private final FlowCoupling[] couplings;

	/** The decoder's first convolution {@code conv_pre}. */
	private final ConvolutionWeights decoderPre;

	/** The decoder's speaker projection {@code cond}. */
	private final ConvolutionWeights speakerProjection;

	/** The decoder's last convolution {@code conv_post}. */
	private final ConvolutionWeights decoderPost;

	/** The decoder's upsampling transposed convolutions, filters {@code [in, out, kernel]}, one per stage. */
	private final ConvolutionWeights[] upsample;

	/**
	 * The model's main chain, which {@link WeightedBlock#own owns} every convolution and transposed
	 * convolution this model read: its setup computes the filters they create from a
	 * weight-normalised form, and destroying this model releases them.
	 */
	private final WeightedBlock parameters;

	/** The decoder's excitation convolutions, one per stage. */
	private final ConvolutionWeights[] excitation;

	/** The decoder's residual blocks: first convolutions, by stage, block and step. */
	private final ConvolutionWeights[][][] residualFirst;

	/** The decoder's residual blocks: second convolutions, by stage, block and step. */
	private final ConvolutionWeights[][][] residualSecond;

	/** Pitch captured from its input, {@code [B, T]}. */
	@Owned
	private PackedCollection pitch;

	/** Voicing captured from its input, {@code [B, T]}. */
	@Owned
	private PackedCollection voicing;

	/** Speaker weights captured from their input, {@code [B, speakers]}. */
	@Owned
	private PackedCollection speaker;

	/** Prior noise captured from its input, {@code [B, latent, T]}. */
	@Owned
	private PackedCollection priorNoise;

	/** Initial harmonic phases captured from their input, {@code [B, harmonics]}. */
	@Owned
	private PackedCollection initialPhase;

	/** The merged excitation computed from the excitation noise input, {@code [B, 1, N]}. */
	@Owned
	private PackedCollection source;

	/**
	 * Binds the weights of the inference path and assembles the model for a batch of sequences of
	 * one length. The effective filters of weight-normalised convolutions belong to the model's
	 * main chain, a {@link WeightedBlock}, and the buffers the auxiliary inputs are captured into
	 * are {@link Owned owned} fields of this model; destroying the model releases both, and
	 * {@link #setup()} computes the filters, reading the weights when it runs. The weights belong to the caller and are not released. When a weight is missing, the
	 * state allocated before it was read is released.
	 *
	 * @param config  the hyperparameters
	 * @param weights the weights under the published names
	 * @param batch   the batch size
	 * @param frames  the number of content frames
	 * @throws IllegalArgumentException if a weight is missing
	 */
	public SoVitsModel(SoVitsConfig config, StateDictionary weights, int batch, int frames) {
		this(config, weights, batch, frames,
				new WeightedBlock(new TraversalPolicy(batch, config.getContentChannels(), frames)));
	}

	/**
	 * Assembles the model over {@code parameters}, its main chain, as
	 * {@link #SoVitsModel(SoVitsConfig, StateDictionary, int, int)} describes.
	 *
	 * @param config     the hyperparameters
	 * @param weights    the weights under the published names
	 * @param batch      the batch size
	 * @param frames     the number of content frames
	 * @param parameters the empty main chain, which owns the convolutions
	 * @throws IllegalArgumentException if a weight is missing
	 */
	private SoVitsModel(SoVitsConfig config, StateDictionary weights, int batch, int frames,
						WeightedBlock parameters) {
		super(parameters, ParameterUpdate.disabled());
		this.parameters = parameters;
		this.config = config;
		this.weights = weights;
		this.batch = batch;
		this.frames = frames;

		try {
			this.contentProjection = convolution("pre");
			this.encoderLayers = new EncoderLayer[config.getEncoderLayers()];
			for (int i = 0; i < encoderLayers.length; i++) {
				encoderLayers[i] = new EncoderLayer(i);
			}

			this.priorProjection = convolution("enc_p.proj");
			this.couplings = new FlowCoupling[config.getFlowCouplings()];
			for (int c = 0; c < couplings.length; c++) {
				couplings[c] = new FlowCoupling("flow.flows." + config.getCouplingIndex(c) + ".");
			}

			this.decoderPre = convolution("dec.conv_pre");
			this.speakerProjection = convolution("dec.cond");
			this.decoderPost = convolution("dec.conv_post");

			int stages = config.getUpsampleStages();
			int blocks = config.getResidualBlocks();
			this.upsample = new ConvolutionWeights[stages];
			this.excitation = new ConvolutionWeights[stages];
			this.residualFirst = new ConvolutionWeights[stages][blocks][];
			this.residualSecond = new ConvolutionWeights[stages][blocks][];
			for (int i = 0; i < stages; i++) {
				upsample[i] = convolution(ConvolutionWeights.transposed(weights, "dec.ups." + i));
				excitation[i] = convolution("dec.noise_convs." + i);
				for (int j = 0; j < blocks; j++) {
					String block = "dec.resblocks." + (i * blocks + j) + ".";
					residualFirst[i][j] = convolutions(block + "convs1.", config.getResidualDilations(j).length);
					residualSecond[i][j] = convolutions(block + "convs2.", config.getResidualDilations(j).length);
				}
			}

			int samples = frames * config.getHopLength();
			int harmonics = config.getHarmonics();
			this.pitch = new PackedCollection(shape(batch, frames));
			this.voicing = new PackedCollection(shape(batch, frames));
			this.speaker = new PackedCollection(shape(batch, config.getSpeakers()));
			this.priorNoise = new PackedCollection(shape(batch, config.getLatentChannels(), frames));
			this.initialPhase = new PackedCollection(shape(batch, harmonics));
			this.source = new PackedCollection(shape(batch, 1, samples));

			// Added before the captures it reads: auxiliary inputs run in reverse order of addition (see Model.addInput).
			SequentialBlock excitationInput = new SequentialBlock(shape(batch, harmonics, samples));
			excitationInput.add(layer("harmonicSource", shape(batch, harmonics, samples), shape(batch, 1, samples),
					noise -> harmonicSource(cp(pitch), cp(initialPhase), noise)));
			excitationInput.andThen(into(source));
			addInput(excitationInput);

			capture("pitch", pitch);
			capture("voicing", voicing);
			capture("speaker", speaker);
			capture("priorNoise", priorNoise);
			capture("initialPhase", initialPhase);

			addLayers();
		} catch (RuntimeException | Error e) {
			Try.runAfterFailure(e, this::destroy);
			throw e;
		}
	}

	/** Returns the hyperparameters. */
	public SoVitsConfig getConfig() { return config; }

	/**
	 * Adds an auxiliary input whose value is copied into a collection the layers read.
	 *
	 * @param name        the input's name
	 * @param destination the collection to hold the input, whose shape is the input's shape
	 */
	private void capture(String name, PackedCollection destination) {
		TraversalPolicy shape = destination.getShape();
		CellularLayer input = layer(name, shape, shape, in -> c(in));
		input.andThen(into(destination));
		addInput(input);
	}

	/** Adds the layers of the main path, one per encoder layer, coupling and decoder stage. */
	private void addLayers() {
		int hidden = config.getHiddenChannels();
		int latent = config.getLatentChannels();
		TraversalPolicy hiddenShape = shape(batch, hidden, frames);
		TraversalPolicy latentShape = shape(batch, latent, frames);

		add(layer("priorInput", shape(batch, config.getContentChannels(), frames), hiddenShape,
				content -> priorInput(content, cp(pitch), cp(voicing))));
		for (int i = 0; i < config.getEncoderLayers(); i++) {
			int index = i;
			add(layer("encoderLayer" + i, hiddenShape, x -> encoderLayer(index, x)));
		}

		add(layer("priorSample", hiddenShape, latentShape,
				x -> priorSample(priorStatistics(x), cp(priorNoise))));
		for (int c = couplings.length - 1; c >= 0; c--) {
			int index = c;
			add(layer("coupling" + c, latentShape,
					x -> couplingInverse(index, x, speakerEmbedding(cp(speaker)))));
		}

		int length = frames;
		TraversalPolicy current = shape(batch, config.getUpsampleInitialChannels(), length);
		add(layer("decoderInput", latentShape, current, z -> decoderInput(z, speakerEmbedding(cp(speaker)))));
		for (int i = 0; i < config.getUpsampleStages(); i++) {
			int index = i;
			length *= config.getUpsampleRate(i);
			TraversalPolicy next = shape(batch, config.getStageChannels(i), length);
			add(layer("decoderStage" + i, current, next, x -> decoderStage(index, x, cp(source))));
			current = next;
		}

		add(layer("decoderOutput", current, shape(batch, 1, length), this::decoderOutput));
	}

	/**
	 * The speaker conditioning vector: the speaker weights applied to the rows of {@code emb_g}.
	 *
	 * @param speakerWeights the speaker weights, {@code [B, speakers]}
	 * @return the conditioning vector, {@code [B, speakerChannels, 1]}
	 */
	public CollectionProducer speakerEmbedding(Producer<PackedCollection> speakerWeights) {
		int b = shape(speakerWeights).length(0);
		int speakers = config.getSpeakers();
		int channels = config.getSpeakerChannels();
		CollectionProducer table = cp(weights.require("emb_g.weight")).traverse(0).repeat(b);
		CollectionProducer mix = c(speakerWeights).reshape(b, speakers).traverse(2).repeat(channels);
		return mix.multiply(table).permute(0, 2, 1).traverse(2).sum().reshape(b, channels, 1);
	}

	/**
	 * The coarse pitch bin of each frame: the mel-scaled pitch mapped linearly so that
	 * {@link SoVitsConfig#PITCH_MIN} falls in bin 1 and {@link SoVitsConfig#PITCH_MAX} in bin
	 * {@code PITCH_BINS - 1}, rounded and clamped to {@code [1, PITCH_BINS - 1]}; unvoiced frames
	 * ({@code f0 = 0}) fall in bin 1.
	 *
	 * @param f0 the pitch in Hz, {@code [B, T]}
	 * @return the bin of each frame, {@code [B, T]}
	 */
	public CollectionProducer coarsePitch(Producer<PackedCollection> f0) {
		double melMin = SoVitsConfig.PITCH_MEL_FACTOR * Math.log1p(SoVitsConfig.PITCH_MIN / 700.0);
		double melMax = SoVitsConfig.PITCH_MEL_FACTOR * Math.log1p(SoVitsConfig.PITCH_MAX / 700.0);
		double scale = (SoVitsConfig.PITCH_BINS - 2) / (melMax - melMin);
		double offset = melMin * scale - 1.0;
		CollectionProducer bins = floor(c(f0).divide(700.0).add(1.0).log()
				.multiply(SoVitsConfig.PITCH_MEL_FACTOR * scale).subtract(offset).add(0.5));
		return bound(bins, 1.0, SoVitsConfig.PITCH_BINS - 1);
	}

	/**
	 * The input of the prior encoder: the projected content plus the voicing and pitch embeddings.
	 *
	 * @param content the content features, {@code [B, contentChannels, T]}
	 * @param f0      the pitch in Hz, {@code [B, T]}
	 * @param uv      the voicing flag, {@code [B, T]}
	 * @return the encoder input, {@code [B, hidden, T]}
	 */
	public CollectionProducer priorInput(Producer<PackedCollection> content, Producer<PackedCollection> f0,
										 Producer<PackedCollection> uv) {
		TraversalPolicy f0Shape = shape(f0);
		TraversalPolicy rowsShape = shape(f0Shape.length(0), f0Shape.length(1), config.getHiddenChannels());
		CollectionProducer voiced = rows(rowsShape, cp(weights.require("emb_uv.weight")), uv);
		CollectionProducer pitched = rows(rowsShape, cp(weights.require("enc_p.f0_emb.weight")), coarsePitch(f0));
		return sameConvolution1d(content, contentProjection, 1)
				.add(voiced.add(pitched).permute(0, 2, 1));
	}

	/**
	 * One layer of the prior encoder.
	 *
	 * @param layer the layer
	 * @param x     its input, {@code [B, hidden, T]}
	 * @return its output, {@code [B, hidden, T]}
	 */
	public CollectionProducer encoderLayer(int layer, Producer<PackedCollection> x) {
		return encoderLayers[layer].apply(x);
	}

	/**
	 * The prior statistics: the projection of the encoder output to mean and log-scale.
	 *
	 * @param x the encoder output, {@code [B, hidden, T]}
	 * @return the mean and log-scale stacked on the channel axis, {@code [B, 2 * latent, T]}
	 */
	public CollectionProducer priorStatistics(Producer<PackedCollection> x) {
		return sameConvolution1d(x, priorProjection, 1);
	}

	/**
	 * A sample of the prior: {@code m + noise * exp(logs) * noiseScale}.
	 *
	 * @param stats the prior statistics, {@code [B, 2 * latent, T]}
	 * @param noise standard normal noise, {@code [B, latent, T]}
	 * @return the sample, {@code [B, latent, T]}
	 */
	public CollectionProducer priorSample(Producer<PackedCollection> stats, Producer<PackedCollection> noise) {
		TraversalPolicy shape = shape(stats);
		int b = shape.length(0);
		int latent = shape.length(1) / 2;
		int length = shape.length(2);
		CollectionProducer mean = c(stats).subset(shape(b, latent, length), 0, 0, 0);
		CollectionProducer logScale = c(stats).subset(shape(b, latent, length), 0, latent, 0);
		return mean.add(c(noise).multiply(logScale.exp()).multiply(config.getNoiseScale()));
	}

	/**
	 * One step of the inverse flow: a channel flip followed by the inverse of one mean-only
	 * coupling conditioned on the speaker. The inverse flow applies this for each coupling from the
	 * last to the first.
	 *
	 * @param coupling the coupling
	 * @param x        the latent, {@code [B, latent, T]}
	 * @param g        the speaker conditioning, {@code [B, speakerChannels, 1]}
	 * @return the latent after this step, {@code [B, latent, T]}
	 */
	public CollectionProducer couplingInverse(int coupling, Producer<PackedCollection> x, CollectionProducer g) {
		FlowCoupling step = couplings[coupling];
		return affineCoupling(flipChannels(x), half -> step.network(half, g), true);
	}

	/**
	 * The merged harmonic excitation: the harmonic excitation of the pitch, combined across
	 * harmonics by the learned linear map {@code dec.m_source.l_linear} and {@code tanh}.
	 *
	 * @param f0              the pitch in Hz, {@code [B, T]}
	 * @param phases          the initial phase of each harmonic in cycles, {@code [B, harmonics]}
	 * @param excitationNoise standard normal noise, {@code [B, harmonics, T * hop]}
	 * @return the excitation, {@code [B, 1, T * hop]}
	 */
	public CollectionProducer harmonicSource(Producer<PackedCollection> f0, Producer<PackedCollection> phases,
											 Producer<PackedCollection> excitationNoise) {
		int harmonics = config.getHarmonics();
		CollectionProducer sines = harmonicExcitation(f0, phases, excitationNoise, config.getHopLength(),
				config.getSampleRate(), harmonics, SoVitsConfig.SINE_AMPLITUDE, SoVitsConfig.NOISE_STD, 0.0);
		PackedCollection merge = weights.require("dec.m_source.l_linear.weight").reshape(1, harmonics, 1);
		ConvolutionWeights linear = new ConvolutionWeights(merge, weights.require("dec.m_source.l_linear.bias"));
		return tanh(sameConvolution1d(sines, linear, 1));
	}

	/**
	 * The decoder's input: {@code conv_pre(z)} plus the speaker projection {@code cond(g)}.
	 *
	 * @param z the latent, {@code [B, latent, T]}
	 * @param g the speaker conditioning, {@code [B, speakerChannels, 1]}
	 * @return the decoder input, {@code [B, upsampleInitialChannels, T]}
	 */
	public CollectionProducer decoderInput(Producer<PackedCollection> z, CollectionProducer g) {
		TraversalPolicy shape = shape(z);
		int channels = config.getUpsampleInitialChannels();
		CollectionProducer condition = sameConvolution1d(g, speakerProjection, 1)
				.reshape(shape.length(0), channels).traverse(2).repeat(shape.length(2));
		return sameConvolution1d(z, decoderPre, 1).add(condition);
	}

	/**
	 * One decoder stage: leaky rectification, transposed convolution, the excitation brought to
	 * the stage's rate, and the mean of the stage's residual blocks.
	 *
	 * @param stage  the stage
	 * @param x      the stage input, {@code [B, channels, length]}
	 * @param merged the merged excitation, {@code [B, 1, T * hop]}
	 * @return the stage output, {@code [B, channels / 2, length * rate]}
	 */
	public CollectionProducer decoderStage(int stage, Producer<PackedCollection> x, Producer<PackedCollection> merged) {
		int rate = config.getUpsampleRate(stage);
		int padding = (config.getUpsampleKernel(stage) - rate) / 2;
		CollectionProducer y = convTranspose1d(leakyRelu(x, SoVitsConfig.DECODER_SLOPE), upsample[stage].getWeight(),
				upsample[stage].getBias(), rate, padding, 0);

		int stride = config.getExcitationStride(stage);
		int excitationPadding = stage == config.getUpsampleStages() - 1 ? 0 : (stride + 1) / 2;
		y = y.add(convolution1d(merged, excitation[stage].getWeight(), excitation[stage].getBias(),
				stride, excitationPadding, 1));

		CollectionProducer blocks = null;
		for (int j = 0; j < config.getResidualBlocks(); j++) {
			CollectionProducer block = dilatedResidualBlock(y, residualFirst[stage][j], residualSecond[stage][j],
					config.getResidualDilations(j), SoVitsConfig.DECODER_SLOPE);
			blocks = blocks == null ? block : blocks.add(block);
		}

		return blocks.multiply(1.0 / config.getResidualBlocks());
	}

	/**
	 * The decoder's output: leaky rectification, {@code conv_post} and {@code tanh}.
	 *
	 * @param x the last stage's output, {@code [B, channels, N]}
	 * @return the waveform, {@code [B, 1, N]}
	 */
	public CollectionProducer decoderOutput(Producer<PackedCollection> x) {
		return tanh(sameConvolution1d(leakyRelu(x, SoVitsConfig.DECODER_FINAL_SLOPE),
				decoderPost, 1));
	}

	/**
	 * Reads the parameters of one convolution, which this model owns, as
	 * {@link #convolution(ConvolutionWeights)} describes.
	 *
	 * @param name the convolution's name in the weights
	 * @return its parameters
	 */
	private ConvolutionWeights convolution(String name) {
		return convolution(new ConvolutionWeights(weights, name));
	}

	/**
	 * Gives the parameters of a convolution this model read to the model's main chain: filters
	 * they computed from a weight-normalised form are computed by its setup and released with
	 * this model.
	 *
	 * @param conv the parameters, which nothing else holds
	 * @return {@code conv}
	 */
	private ConvolutionWeights convolution(ConvolutionWeights conv) {
		return parameters.own(conv);
	}

	/**
	 * The convolutions {@code prefix + k} for {@code k < count}.
	 *
	 * @param prefix the name before the index
	 * @param count  the number of convolutions
	 * @return their parameters
	 */
	private ConvolutionWeights[] convolutions(String prefix, int count) {
		ConvolutionWeights[] result = new ConvolutionWeights[count];
		for (int k = 0; k < count; k++) result[k] = convolution(prefix + k);
		return result;
	}

	/**
	 * The parameters of one layer of the prior encoder: relative-position self-attention and a
	 * convolutional feed-forward network, each followed by a channel layer normalization.
	 */
	private class EncoderLayer {
		/** The layer's index. */
		private final int index;

		/** The attention's query projection. */
		private final ConvolutionWeights query;

		/** The attention's key projection. */
		private final ConvolutionWeights key;

		/** The attention's value projection. */
		private final ConvolutionWeights value;

		/** The attention's output projection. */
		private final ConvolutionWeights output;

		/** The feed-forward network's first convolution. */
		private final ConvolutionWeights feedForward1;

		/** The feed-forward network's second convolution. */
		private final ConvolutionWeights feedForward2;

		/**
		 * Binds the layer's convolutions.
		 *
		 * @param index the layer's index
		 */
		EncoderLayer(int index) {
			this.index = index;
			String attention = ENCODER + "attn_layers." + index + ".";
			String ffn = ENCODER + "ffn_layers." + index + ".";
			this.query = convolution(attention + "conv_q");
			this.key = convolution(attention + "conv_k");
			this.value = convolution(attention + "conv_v");
			this.output = convolution(attention + "conv_o");
			this.feedForward1 = convolution(ffn + "conv_1");
			this.feedForward2 = convolution(ffn + "conv_2");
		}

		/**
		 * The layer applied to its input.
		 *
		 * @param x the input, {@code [B, hidden, T]}
		 * @return the output, {@code [B, hidden, T]}
		 */
		CollectionProducer apply(Producer<PackedCollection> x) {
			String attention = ENCODER + "attn_layers." + index + ".";
			return relativePositionEncoderLayer(x, config.getHeads(), query, key, value, output,
					weights.require(attention + "emb_rel_k"), weights.require(attention + "emb_rel_v"),
					weights.require(ENCODER + "norm_layers_1." + index + ".gamma"),
					weights.require(ENCODER + "norm_layers_1." + index + ".beta"),
					feedForward1, feedForward2,
					weights.require(ENCODER + "norm_layers_2." + index + ".gamma"),
					weights.require(ENCODER + "norm_layers_2." + index + ".beta"),
					SoVitsConfig.NORM_EPSILON);
		}
	}

	/**
	 * The parameters of one mean-only coupling of the flow: a pointwise input projection, a
	 * speaker-conditioned gated residual stack, and a pointwise output projection.
	 */
	private class FlowCoupling {
		/** The input projection. */
		private final ConvolutionWeights input;

		/** The gated convolutions of the stack. */
		private final ConvolutionWeights[] layers;

		/** The residual/skip convolutions of the stack. */
		private final ConvolutionWeights[] resSkip;

		/** The speaker conditioning projection of the stack. */
		private final ConvolutionWeights condition;

		/** The output projection. */
		private final ConvolutionWeights output;

		/**
		 * Binds the coupling's weights.
		 *
		 * @param prefix the coupling's name with a trailing dot
		 */
		FlowCoupling(String prefix) {
			this.input = convolution(prefix + "pre");
			this.layers = convolutions(prefix + "enc.in_layers.", config.getFlowLayers());
			this.resSkip = convolutions(prefix + "enc.res_skip_layers.", config.getFlowLayers());
			this.condition = convolution(prefix + "enc.cond_layer");
			this.output = convolution(prefix + "post");
		}

		/**
		 * The coupling network's shift for the first channel half.
		 *
		 * @param half the first channel half, {@code [B, latent / 2, T]}
		 * @param g    the speaker conditioning
		 * @return the shift, {@code [B, latent / 2, T]}
		 */
		CollectionProducer network(CollectionProducer half, CollectionProducer g) {
			CollectionProducer h = sameConvolution1d(half, input, 1);
			h = gatedResidualStack(h, g, layers, resSkip, condition, 1);
			return sameConvolution1d(h, output, 1);
		}
	}
}
