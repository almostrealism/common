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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.layers.LoRALinear;
import org.almostrealism.layers.LowRankAdapterSupport;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.ml.AttentionFeatures;
import org.almostrealism.ml.ModelBundle;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A DiffusionTransformer with LoRA (Low-Rank Adaptation) support for fine-tuning.
 *
 * <p>This class extends {@link DiffusionTransformer} to add LoRA adapters to the
 * attention projections, enabling parameter-efficient fine-tuning. Only the LoRA
 * weights are trainable; the base model weights remain frozen.</p>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * // Create with default LoRA config for audio diffusion
 * LoRADiffusionTransformer model = new LoRADiffusionTransformer(
 *     64, 768, 24, 12, 1, 768, 768,
 *     "v_prediction", stateDictionary,
 *     AdapterConfig.forAudioDiffusion(), false
 * );
 *
 * // Get trainable parameters for optimizer
 * List<PackedCollection> trainable = model.getTrainableParameters();
 *
 * // Fine-tune with your data...
 *
 * // Save adapters
 * model.saveAdaptersBundle(Path.of("adapters/my_finetuned.pb"), "base-model-id", metrics);
 *
 * // Later, load adapters into a fresh model
 * LoRADiffusionTransformer loaded = new LoRADiffusionTransformer(...);
 * loaded.loadAdaptersBundle(Path.of("adapters/my_finetuned.pb"));
 * }</pre>
 *
 * <h2>Parameter Efficiency</h2>
 * <p>With default settings (rank=8, attention projections only):</p>
 * <ul>
 *   <li>Base model: ~100M parameters (frozen)</li>
 *   <li>LoRA adapters: ~0.5M parameters (trainable)</li>
 *   <li>Parameter reduction: ~99.5%</li>
 * </ul>
 *
 * @see DiffusionTransformer
 * @see AdapterConfig
 * @see LoRALinear
 * @author Michael Murray
 */
public class LoRADiffusionTransformer extends DiffusionTransformer implements AttentionFeatures, LowRankAdapterSupport {

	/** Configuration for the LoRA adapters (rank, alpha, and which projections to adapt). */
	private final AdapterConfig adapterConfig;

	/** All LoRA linear layers registered with this model, in insertion order. */
	private final List<LoRALinear> loraLayers;

	/**
	 * Every weight of the base model {@link #createWeight(String, TraversalPolicy) created} so
	 * far, which the model {@link #buildModel() freezes}; {@code null} until the first is created.
	 */
	private List<PackedCollection> baseWeights;

	/**
	 * Creates a LoRA-enabled DiffusionTransformer.
	 *
	 * @param ioChannels Number of input/output channels
	 * @param embedDim Embedding dimension
	 * @param depth Number of transformer layers
	 * @param numHeads Number of attention heads
	 * @param patchSize Patch size for input processing
	 * @param condTokenDim Conditioning token dimension (0 for no cross-attention)
	 * @param globalCondDim Global conditioning dimension (0 for none)
	 * @param diffusionObjective Diffusion objective ("epsilon", "v_prediction")
	 * @param stateDictionary Pre-trained weights
	 * @param adapterConfig LoRA adapter configuration
	 * @param captureAttentionScores Whether to capture attention scores
	 */
	public LoRADiffusionTransformer(int ioChannels, int embedDim, int depth, int numHeads,
									int patchSize, int condTokenDim, int globalCondDim,
									String diffusionObjective, StateDictionary stateDictionary,
									AdapterConfig adapterConfig, boolean captureAttentionScores) {
		super(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective,
				stateDictionary, captureAttentionScores);
		this.adapterConfig = adapterConfig;
		this.loraLayers = new ArrayList<>();
	}

	/**
	 * Creates a LoRA-enabled DiffusionTransformer with explicit sequence lengths.
	 *
	 * @param ioChannels Number of input/output channels
	 * @param embedDim Embedding dimension
	 * @param depth Number of transformer layers
	 * @param numHeads Number of attention heads
	 * @param patchSize Patch size for input processing
	 * @param condTokenDim Conditioning token dimension (0 for no cross-attention)
	 * @param globalCondDim Global conditioning dimension (0 for none)
	 * @param diffusionObjective Diffusion objective
	 * @param audioSeqLen Audio sequence length
	 * @param condSeqLen Conditioning sequence length
	 * @param stateDictionary Pre-trained weights
	 * @param adapterConfig LoRA adapter configuration
	 * @param captureAttentionScores Whether to capture attention scores
	 */
	public LoRADiffusionTransformer(int ioChannels, int embedDim, int depth, int numHeads,
									int patchSize, int condTokenDim, int globalCondDim,
									String diffusionObjective, int audioSeqLen, int condSeqLen,
									StateDictionary stateDictionary, AdapterConfig adapterConfig,
									boolean captureAttentionScores) {
		super(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective,
				audioSeqLen, condSeqLen, stateDictionary, captureAttentionScores);
		this.adapterConfig = adapterConfig;
		this.loraLayers = new ArrayList<>();
	}

	@Override
	public AdapterConfig getAdapterConfig() {
		return adapterConfig;
	}

	@Override
	public List<LoRALinear> getLoraLayers() {
		return loraLayers;
	}

	@Override
	public void addLoraLayer(LoRALinear layer) {
		loraLayers.add(layer);
	}

	/**
	 * Returns a LoRA-enabled projection factory.
	 *
	 * <p>This override is necessary because {@link DiffusionTransformer} defines a concrete
	 * {@code getProjectionFactory()} method returning {@link ProjectionFactory#dense()}.
	 * Java resolves concrete superclass methods over interface default methods, so without
	 * this override the {@link LowRankAdapterSupport#getProjectionFactory()} default
	 * would never be called and no LoRA layers would be created.</p>
	 *
	 * @return A ProjectionFactory that wraps targeted projections with LoRA adapters
	 */
	@Override
	public ProjectionFactory getProjectionFactory() {
		return LowRankAdapterSupport.super.getProjectionFactory();
	}

	/**
	 * Retrieves a weight of the base model, as {@link DiffusionTransformer} does, and records it
	 * as a base weight, which {@link #buildModel()} freezes. Every weight of the base model,
	 * whether a projection an adapter wraps, an untargeted projection, a normalization or an
	 * embedding, is created here, so training updates only the adapter matrices.
	 *
	 * @param key           Weight key in the state dictionary
	 * @param expectedShape Expected tensor shape
	 * @return The weight tensor
	 */
	@Override
	protected PackedCollection createWeight(String key, TraversalPolicy expectedShape) {
		PackedCollection weight = super.createWeight(key, expectedShape);
		if (baseWeights == null) baseWeights = new ArrayList<>();
		baseWeights.add(weight);
		return weight;
	}

	/**
	 * Builds the model as {@link DiffusionTransformer} does and
	 * {@link Model#freeze(java.util.Collection) freezes} every base weight created while building
	 * it, so whatever {@link ParameterUpdate} the model is given, it is applied to the adapter
	 * matrices alone.
	 *
	 * @return The assembled transformer model, with its base weights frozen
	 */
	@Override
	protected Model buildModel() {
		Model model = super.buildModel();
		if (baseWeights != null) model.freeze(baseWeights);
		return model;
	}

	/**
	 * Saves all LoRA adapter weights to a single protobuf bundle file.
	 *
	 * <p>This is the preferred method for saving adapters. It creates a single
	 * binary file containing all weights and metadata, making it easy to
	 * distribute, verify, and manage fine-tuned models.</p>
	 *
	 * @param outputPath Path to write the bundle file (e.g., "my_adapter.pb")
	 * @param baseModelId Identifier of the base model (for provenance tracking)
	 * @param metrics Optional training metrics (e.g., final loss, epochs)
	 * @throws IOException If saving fails
	 */
	public void saveAdaptersBundle(Path outputPath, String baseModelId, Map<String, Double> metrics) throws IOException {
		saveAdaptersBundle(outputPath, baseModelId, metrics, null);
	}

	/**
	 * Saves all LoRA adapter weights to a single protobuf bundle file with description.
	 *
	 * @param outputPath Path to write the bundle file
	 * @param baseModelId Identifier of the base model
	 * @param metrics Optional training metrics
	 * @param description Optional human-readable description
	 * @throws IOException If saving fails
	 */
	public void saveAdaptersBundle(Path outputPath, String baseModelId,
								   Map<String, Double> metrics, String description) throws IOException {
		Map<String, PackedCollection> weights = new LinkedHashMap<>();

		for (int i = 0; i < loraLayers.size(); i++) {
			LoRALinear lora = loraLayers.get(i);
			weights.put("lora." + i + ".A", lora.getLoraA());
			weights.put("lora." + i + ".B", lora.getLoraB());
		}

		ModelBundle.Builder builder = ModelBundle.forAdapter(weights, adapterConfig, baseModelId)
				.withMetrics(metrics);
		if (description != null) {
			builder.withDescription(description);
		}
		builder.save(outputPath);
		log("Saved " + loraLayers.size() + " LoRA adapters to bundle: " + outputPath);
	}

	/**
	 * Loads LoRA adapter weights from a protobuf bundle file.
	 *
	 * <p>This is the preferred method for loading adapters. The model must have
	 * been created with the same architecture and adapter config.</p>
	 *
	 * @param bundlePath Path to the bundle file
	 * @return The loaded bundle (for accessing metadata)
	 * @throws IOException If loading fails or bundle is incompatible
	 */
	public ModelBundle loadAdaptersBundle(Path bundlePath) throws IOException {
		ModelBundle bundle = ModelBundle.load(bundlePath);

		if (!bundle.isAdapterBundle()) {
			throw new IOException("Bundle is not an adapter bundle: " + bundle.getModelType());
		}

		StateDictionary weights = bundle.getWeights();

		for (int i = 0; i < loraLayers.size(); i++) {
			LoRALinear lora = loraLayers.get(i);

			PackedCollection loraA = weights.get("lora." + i + ".A");
			PackedCollection loraB = weights.get("lora." + i + ".B");

			if (loraA == null || loraB == null) {
				throw new IOException("Missing LoRA weights for layer " + i + " in bundle");
			}

			// Copy weights into existing collections using bulk copy
			lora.getLoraA().setFrom(0, loraA);
			lora.getLoraB().setFrom(0, loraB);
		}

		log("Loaded " + loraLayers.size() + " LoRA adapters from bundle: " + bundlePath);
		return bundle;
	}

	/**
	 * Factory method to create a LoRA-enabled DiffusionTransformer.
	 *
	 * @param ioChannels Number of input/output channels
	 * @param embedDim Embedding dimension
	 * @param depth Number of transformer layers
	 * @param numHeads Number of attention heads
	 * @param patchSize Patch size for input processing
	 * @param condTokenDim Conditioning token dimension (0 for no cross-attention)
	 * @param globalCondDim Global conditioning dimension (0 for none)
	 * @param diffusionObjective Diffusion objective ("epsilon", "v_prediction")
	 * @param stateDictionary Pre-trained weights
	 * @param adapterConfig LoRA adapter configuration
	 * @return A properly initialized LoRADiffusionTransformer
	 */
	public static LoRADiffusionTransformer create(int ioChannels, int embedDim, int depth, int numHeads,
												  int patchSize, int condTokenDim, int globalCondDim,
												  String diffusionObjective, StateDictionary stateDictionary,
												  AdapterConfig adapterConfig) {
		return new LoRADiffusionTransformer(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective,
				stateDictionary, adapterConfig, false);
	}

	/**
	 * Factory method to create a LoRA-enabled DiffusionTransformer with attention capture.
	 *
	 * @param ioChannels Number of input/output channels
	 * @param embedDim Embedding dimension
	 * @param depth Number of transformer layers
	 * @param numHeads Number of attention heads
	 * @param patchSize Patch size for input processing
	 * @param condTokenDim Conditioning token dimension (0 for no cross-attention)
	 * @param globalCondDim Global conditioning dimension (0 for none)
	 * @param diffusionObjective Diffusion objective
	 * @param stateDictionary Pre-trained weights
	 * @param adapterConfig LoRA adapter configuration
	 * @param captureAttentionScores Whether to capture attention scores
	 * @return A properly initialized LoRADiffusionTransformer
	 */
	public static LoRADiffusionTransformer create(int ioChannels, int embedDim, int depth, int numHeads,
												  int patchSize, int condTokenDim, int globalCondDim,
												  String diffusionObjective, StateDictionary stateDictionary,
												  AdapterConfig adapterConfig, boolean captureAttentionScores) {
		return new LoRADiffusionTransformer(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective,
				stateDictionary, adapterConfig, captureAttentionScores);
	}

	/**
	 * Factory method with explicit sequence lengths.
	 *
	 * @param ioChannels Number of input/output channels
	 * @param embedDim Embedding dimension
	 * @param depth Number of transformer layers
	 * @param numHeads Number of attention heads
	 * @param patchSize Patch size for input processing
	 * @param condTokenDim Conditioning token dimension (0 for no cross-attention)
	 * @param globalCondDim Global conditioning dimension (0 for none)
	 * @param diffusionObjective Diffusion objective
	 * @param audioSeqLen Audio sequence length
	 * @param condSeqLen Conditioning sequence length
	 * @param stateDictionary Pre-trained weights
	 * @param adapterConfig LoRA adapter configuration
	 * @param captureAttentionScores Whether to capture attention scores
	 * @return A properly initialized LoRADiffusionTransformer
	 */
	public static LoRADiffusionTransformer create(int ioChannels, int embedDim, int depth, int numHeads,
												  int patchSize, int condTokenDim, int globalCondDim,
												  String diffusionObjective, int audioSeqLen, int condSeqLen,
												  StateDictionary stateDictionary, AdapterConfig adapterConfig,
												  boolean captureAttentionScores) {
		return new LoRADiffusionTransformer(ioChannels, embedDim, depth, numHeads, patchSize,
				condTokenDim, globalCondDim, diffusionObjective,
				audioSeqLen, condSeqLen, stateDictionary, adapterConfig,
				captureAttentionScores);
	}

	/**
	 * Compiles the model for training with backward pass enabled.
	 *
	 * <p>The compiled model is also stored so that {@link #forward} reuses it
	 * rather than compiling a second inference-only copy.  This avoids doubling
	 * the native memory footprint when the same model is used for both training
	 * and sample generation. A model compiled earlier, for training or for inference, is
	 * released.</p>
	 *
	 * @return CompiledModel ready for training, which this transformer owns
	 * @throws IllegalStateException if the pre-trained weights hold one the model does not use
	 */
	public CompiledModel compileForTraining() {
		return compile(true, null);
	}

	/**
	 * Compiles the model for training as {@link #compileForTraining()} does, with the given
	 * update strategy applied to the trainable weights. The base model weights are frozen, so
	 * the update is applied to the adapter matrices alone.
	 *
	 * @param update the parameter update strategy, such as an optimizer step
	 * @return CompiledModel ready for training
	 */
	public CompiledModel compileForTraining(ParameterUpdate<PackedCollection> update) {
		getModel().setParameterUpdate(update);
		return compileForTraining();
	}

	/**
	 * Releases the compiled model, freeing its native memory.
	 *
	 * <p>After calling this method, the next call to {@link #forward} will
	 * recompile the model for inference only (without backward pass support),
	 * which uses significantly less memory. This is useful after training
	 * completes and the backward pass graphs are no longer needed.</p>
	 *
	 * <p>The underlying {@link org.almostrealism.model.Model} and its layers
	 * (including trained LoRA weights) are preserved. Only the compiled
	 * execution plan is released.</p>
	 */
	public void releaseCompiledModel() {
		releaseCompiled();
	}

}
