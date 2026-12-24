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
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.time.CosineModulatedFilterBank;
import org.almostrealism.time.SpectralFeatures;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The RAVE audio autoencoder, for inference: a {@link CosineModulatedFilterBank filter bank} splits
 * mono audio into sub-bands, strided convolutions compress them to a latent sequence, and the
 * decoder expands a latent to a waveform, a loudness and filtered noise that together make up the
 * sub-bands of the output.
 *
 * <p>Encoding maps {@code [batch, 1, samples]} to {@code [batch, latentDim, samples / ratio]} and
 * decoding maps back, {@code ratio} being {@link RaveConfig#getDownsamplingRatio()}. The latent is
 * the mean of the encoder's distribution, so encoding is deterministic. Decoding is a function of the
 * latent and of an excitation the caller supplies, white noise in {@code [-1, 1]} of the shape
 * {@link RaveConfig#excitationShape(int, int)}.</p>
 *
 * <p>The structure of every stage is in {@value #ASSET}. This class reads the weights from a
 * {@link StateDictionary} with the keys of a published checkpoint, checks their shapes against the
 * {@link RaveConfig} and chains the stages. The weights that are derived from the dictionary, which
 * are the weight-normalized ones and the arrangements of the filter bank, are computed by the setup
 * of the stage that uses them, so compiling a model computes them and creating this class does not.
 * They belong to this instance and are released by {@link #destroy()}; the dictionary remains the
 * caller's and must be available whenever a model is compiled.</p>
 *
 * @see RaveConfig
 */
public class RaveAutoEncoder implements LayerFeatures, SpectralFeatures, Destroyable {

	/** Classpath location of the asset that defines the stages. */
	private static final String ASSET = "/pdsl/audio/rave.pdsl";

	/** The sizes of the model. */
	private final RaveConfig config;

	/** Every layer's weights, under the names the stages of the asset use. */
	private final StateDictionary weights;

	/** The filter bank, from the filters in the checkpoint. */
	private final CosineModulatedFilterBank filterBank;

	/** The analysis weights of the filter bank. */
	private final PackedCollection analysis;

	/** The synthesis weights of the filter bank. */
	private final PackedCollection synthesis;

	/** The matrices from each band's magnitude response to its impulse response, one per band. */
	private final PackedCollection noiseFilterBasis;

	/** The collections this instance allocated. */
	private final List<PackedCollection> owned;

	/** The operations that compute the allocated collections, by the name of the weight. */
	private final Map<String, Supplier<Runnable>> derivations;

	/** Builds the stages. */
	private final PdslLoader loader;

	/** The parsed asset. */
	private final PdslNode.Program program;

	/**
	 * Creates an autoencoder from the weights of a published checkpoint.
	 *
	 * @param config     the sizes of the model
	 * @param checkpoint the weights, with the keys and shapes of {@link RaveConfig#weightShapes()}; a
	 *                   weight-normalized layer may have a plain {@code weight} instead
	 * @throws IllegalArgumentException if a weight is missing or has another shape
	 */
	public RaveAutoEncoder(RaveConfig config, StateDictionary checkpoint) {
		int bands = config.getBands();
		int noiseFrame = config.getNoiseFrame();
		int noiseBins = config.getNoiseBins();

		this.config = config;
		this.owned = new ArrayList<>();
		this.derivations = new LinkedHashMap<>();
		this.weights = resolveWeights(checkpoint);
		this.filterBank = new CosineModulatedFilterBank(cp(Shape.requireShape(RaveConfig.FILTER_BANK,
				checkpoint.require(RaveConfig.FILTER_BANK), shape(bands, bands * config.getTapsPerBand()))));
		this.analysis = derive("encoder.input.filters", filterBank.analysis());
		this.synthesis = derive("output.filters", filterBank.synthesis());
		this.noiseFilterBasis = derive("synthesis.noise.filter_basis",
				zeroPhaseFilterBasis(noiseBins, noiseFrame)
						.repeat(bands).reshape(shape(bands * noiseFrame, noiseBins, 1)));
		this.loader = new PdslLoader();
		this.program = loader.parseResource(ASSET);
	}

	/**
	 * Reads every layer's weights from a checkpoint and names them as the asset does.
	 *
	 * @param checkpoint the checkpoint
	 * @return the weights, by the name the stages of the asset use
	 */
	private StateDictionary resolveWeights(StateDictionary checkpoint) {
		Map<String, PackedCollection> resolved = new HashMap<>();
		config.getLayers().forEach((role, layer) -> {
			String prefix = layer.getKey() + ".";
			boolean combine = layer.isWeightNormalized() && !checkpoint.containsKey(prefix + "weight");
			layer.parameterShapes().forEach((name, shape) -> {
				String key = prefix + name;
				if (combine && "weight".equals(name)) {
					PackedCollection magnitude = Shape.requireShape(key + "_g",
							checkpoint.require(key + "_g"), shape(shape.length(0), 1, 1));
					PackedCollection direction = Shape.requireShape(key + "_v",
							checkpoint.require(key + "_v"), shape);
					resolved.put(role + "." + name, derive(role + "." + name, shape,
							weight -> weightNorm(weight, magnitude, direction)));
				} else {
					resolved.put(role + "." + name, Shape.requireShape(key, checkpoint.require(key), shape));
				}
			});
		});
		return new StateDictionary(resolved);
	}

	/**
	 * Allocates a weight whose values are those of a producer.
	 *
	 * @param name  the name of the weight, which starts with the group of the stage that uses it
	 * @param value the values
	 * @return the weight, which has its values once the {@link Stage} that uses it is set up
	 */
	private PackedCollection derive(String name, CollectionProducer value) {
		return derive(name, shape(value).extentShape(), weight -> a(cp(weight.each()), value.each()));
	}

	/**
	 * Allocates a weight that the setup of the stage using it computes.
	 *
	 * @param name       the name of the weight, which starts with the group of the stage that uses it
	 * @param shape      the shape of the weight
	 * @param derivation creates the operation that writes the weight
	 * @return the weight, which has its values once the {@link Stage} that uses it is set up
	 */
	private PackedCollection derive(String name, TraversalPolicy shape,
									Function<PackedCollection, Supplier<Runnable>> derivation) {
		PackedCollection weight = new PackedCollection(shape);
		owned.add(weight);
		derivations.put(name, derivation.apply(weight));
		return weight;
	}

	/** Returns the sizes of the model. */
	public RaveConfig getConfig() { return config; }

	/**
	 * Builds the encoder, {@code [batch, 1, samples]} to {@code [batch, latentDim, samples / ratio]}.
	 *
	 * @param batch   the batch size
	 * @param samples the number of samples, a whole number of latent frames
	 * @return the encoder, one block per stage
	 * @throws IllegalArgumentException if {@code samples} is not a positive whole number of latent frames
	 * @see RaveConfig#alignedAudioLength(int)
	 */
	public SequentialBlock encoder(int batch, int samples) {
		if (samples < 1 || config.alignedAudioLength(samples) != samples) {
			throw new IllegalArgumentException("Audio length " + samples + " is not a positive multiple of "
					+ config.getDownsamplingRatio());
		}

		SequentialBlock encoder = new SequentialBlock(shape(batch, 1, samples));
		addStage(encoder, "rave_encoder_input", "encoder.input", Map.of(
				"batch", batch, "frames", samples / config.getBands(), "bands", config.getBands(),
				"filters", analysis, "reach_before", filterBank.getAnalysisPadding(),
				"reach_after", filterBank.getSynthesisPadding(), "input", weights.group("encoder.input")));

		for (int i = 0; i < config.getStages(); i++) {
			String group = "encoder.stage" + i;
			addStage(encoder, "rave_encoder_stage", group, Map.of(
					"stage", weights.group(group), "stride", config.getEncoderRatio(i)));
		}

		addStage(encoder, "rave_encoder_output", "encoder.output",
				Map.of("output", weights.group("encoder.output")));

		int frames = samples / config.getDownsamplingRatio();
		encoder.add(new VAEBottleneck(batch, frames, config.getLatentDim()).getBottleneck());
		return encoder;
	}

	/**
	 * Builds the decoder, {@code [batch, latentDim, frames]} to {@code [batch, 1, frames * ratio]}.
	 *
	 * @param batch      the batch size
	 * @param frames     the number of latent frames
	 * @param excitation white noise in {@code [-1, 1]} of the shape {@link RaveConfig#excitationShape(int, int)};
	 *                   a collection the caller refills gives new noise with every forward pass, and a
	 *                   constant one makes decoding deterministic
	 * @return the decoder, one block per stage
	 * @throws IllegalArgumentException if the excitation has another shape
	 */
	public SequentialBlock decoder(int batch, int frames, Producer<PackedCollection> excitation) {
		TraversalPolicy excitationShape = config.excitationShape(batch, frames);
		Shape.requireShape("excitation", excitation, excitationShape);

		SequentialBlock decoder = new SequentialBlock(shape(batch, config.getLatentDim(), frames));
		addStage(decoder, "rave_decoder_input", "decoder.input",
				Map.of("input", weights.group("decoder.input")));

		for (int i = 0; i < config.getStages(); i++) {
			String group = "decoder.stage" + i;
			addStage(decoder, "rave_decoder_stage", group, Map.of(
					"stage", weights.group(group), "stride", config.getDecoderRatio(i)));
		}

		int length = excitationShape.length(2);
		addStage(decoder, "rave_synthesis", "synthesis", Map.of("batch", batch, "length", length,
				"bands", config.getBands(), "synthesis", weights.group("synthesis"),
				"noise_stride", config.getNoiseStride(), "filter_basis", noiseFilterBasis,
				"excitation", excitation));

		addStage(decoder, "rave_output", "output", Map.of("batch", batch, "frames", length,
				"bands", config.getBands(), "filters", synthesis,
				"reach_before", filterBank.getSynthesisPadding(),
				"reach_after", filterBank.getAnalysisPadding()));
		return decoder;
	}

	/**
	 * Appends one stage of the asset to a chain, built for the shape the chain has reached.
	 *
	 * @param chain the chain
	 * @param layer the name of the stage's layer
	 * @param group the group of the weights the stage uses
	 * @param args  the layer's arguments
	 */
	private void addStage(SequentialBlock chain, String layer, String group, Map<String, Object> args) {
		TraversalPolicy shape = chain.getOutputShape().extentShape();
		OperationList preparation = new OperationList(layer + " weights");
		derivations.forEach((name, derivation) -> {
			if (name.startsWith(group + ".")) preparation.add(derivation);
		});

		Stage stage = new Stage(shape, preparation);
		stage.add(loader.buildLayer(program, layer, shape, args));
		chain.add(stage);
	}

	/**
	 * Releases the weights this instance computed from the checkpoint. The blocks it built must no
	 * longer be used. The checkpoint itself is not affected.
	 */
	@Override
	public void destroy() {
		owned.forEach(PackedCollection::destroy);
		owned.clear();
	}

	/**
	 * A stage of the encoder or decoder whose {@link #setup() setup} computes the weights the stage
	 * derives from the checkpoint, before the setup of its layers.
	 */
	private static class Stage extends SequentialBlock {
		/** Computes the derived weights. */
		private final Supplier<Runnable> preparation;

		/**
		 * Creates an empty stage.
		 *
		 * @param inputShape  the shape of the stage's input
		 * @param preparation computes the derived weights
		 */
		private Stage(TraversalPolicy inputShape, Supplier<Runnable> preparation) {
			super(inputShape);
			this.preparation = preparation;
		}

		@Override
		public Supplier<Runnable> setup() {
			OperationList setup = new OperationList("RaveAutoEncoder Stage Setup");
			setup.add(preparation);
			setup.add(super.setup());
			return setup;
		}
	}
}
