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

import io.almostrealism.code.Precision;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.persist.assets.CollectionEncoder;
import org.almostrealism.protobuf.Collections;
import org.almostrealism.protobuf.Model;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * A model bundle that combines a {@link StateDictionary} with metadata.
 *
 * <p>This is a thin wrapper providing:</p>
 * <ul>
 *   <li>Weight storage via {@link StateDictionary}</li>
 *   <li>Metadata (model type, base model ID, timestamps, description)</li>
 *   <li>Training metrics</li>
 *   <li>Adapter configuration for LoRA bundles</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Create and save a LoRA adapter bundle
 * ModelBundle bundle = ModelBundle.forAdapter(weights, adapterConfig, "base-model-v1")
 *     .withMetrics(trainingMetrics)
 *     .withDescription("Fine-tuned on bass loops");
 * bundle.save(Path.of("my_adapter.pb"));
 *
 * // Load a bundle
 * ModelBundle loaded = ModelBundle.load(Path.of("my_adapter.pb"));
 * StateDictionary weights = loaded.getWeights();
 * AdapterConfig config = loaded.toAdapterConfig();
 * }</pre>
 *
 * @see StateDictionary
 * @see AdapterConfig
 * @author Michael Murray
 */
public class ModelBundle implements Destroyable {

	/** Model type identifier for a standalone base model. */
	public static final String TYPE_BASE = "base";

	/** Model type identifier for a LoRA adapter that modifies a base model. */
	public static final String TYPE_LORA_ADAPTER = "lora_adapter";

	/** Model type identifier for a model with LoRA weights merged into the base. */
	public static final String TYPE_MERGED = "merged";

	/** Configuration key of an adapter bundle's rank. */
	private static final String RANK = "rank";

	/** Configuration key of an adapter bundle's scale numerator. */
	private static final String ALPHA = "alpha";

	/** The weight tensors stored in this bundle. */
	private final StateDictionary weights;

	/** Model type string (one of {@link #TYPE_BASE}, {@link #TYPE_LORA_ADAPTER}, or {@link #TYPE_MERGED}). */
	private final String modelType;

	/** Identifier of the base model this bundle is derived from; may be null for base bundles. */
	private final String baseModelId;

	/** Unix epoch timestamp in milliseconds when this bundle was created. */
	private final long createdTimestamp;

	/** Numeric training metrics (e.g., final loss, accuracy) associated with this bundle. */
	private final Map<String, Double> metrics;

	/** Arbitrary string key-value configuration stored alongside the weights. */
	private final Map<String, String> config;

	/** Human-readable description of this bundle; may be null. */
	private final String description;

	/** LoRA adapter configuration; non-null only for adapter bundles. */
	private final AdapterConfig adapterConfig;

	/** What the training that made the weights needs to go on from them; null when it is not stored. */
	private final StateDictionary trainingState;

	/**
	 * Constructs a ModelBundle with all fields explicitly specified.
	 * Use the static factory methods ({@link #forAdapter}, {@link #forBaseModel},
	 * {@link #forMergedModel}) or the {@link Builder} to create instances.
	 *
	 * @param weights          the weight tensors
	 * @param modelType        model type string
	 * @param baseModelId      base model identifier; may be null
	 * @param createdTimestamp creation time as Unix epoch milliseconds
	 * @param metrics          numeric training metrics; may be null
	 * @param config           string configuration entries; may be null
	 * @param description      human-readable description; may be null
	 * @param adapterConfig    LoRA adapter configuration; may be null
	 * @param trainingState    state of the training that made the weights; may be null
	 */
	private ModelBundle(StateDictionary weights, String modelType, String baseModelId,
						long createdTimestamp, Map<String, Double> metrics,
						Map<String, String> config, String description,
						AdapterConfig adapterConfig, StateDictionary trainingState) {
		this.weights = weights;
		this.modelType = modelType;
		this.baseModelId = baseModelId;
		this.createdTimestamp = createdTimestamp;
		this.metrics = metrics != null ? new HashMap<>(metrics) : new HashMap<>();
		this.config = config != null ? new HashMap<>(config) : new HashMap<>();
		this.description = description;
		this.adapterConfig = adapterConfig;
		this.trainingState = trainingState;
	}

	/**
	 * Returns the weight tensors stored in this bundle.
	 *
	 * @return the {@link StateDictionary} holding model parameters
	 */
	public StateDictionary getWeights() {
		return weights;
	}

	/**
	 * Returns the model type string.
	 *
	 * @return one of {@link #TYPE_BASE}, {@link #TYPE_LORA_ADAPTER}, or {@link #TYPE_MERGED}
	 */
	public String getModelType() {
		return modelType;
	}

	/**
	 * Returns the identifier of the base model this bundle was derived from.
	 *
	 * @return the base model identifier, or null for standalone base model bundles
	 */
	public String getBaseModelId() {
		return baseModelId;
	}

	/**
	 * Returns the creation timestamp as Unix epoch milliseconds.
	 *
	 * @return creation time in milliseconds since epoch
	 */
	public long getCreatedTimestamp() {
		return createdTimestamp;
	}

	/**
	 * Returns the numeric training metrics stored with this bundle.
	 *
	 * @return an unmodifiable map of metric names to values
	 */
	public Map<String, Double> getMetrics() {
		return metrics;
	}

	/**
	 * Returns the string configuration entries stored with this bundle.
	 *
	 * @return an unmodifiable map of configuration keys to values
	 */
	public Map<String, String> getConfig() {
		return config;
	}

	/**
	 * Refuses this bundle for a model it was not made for: one whose value of a configuration entry,
	 * such as the rank of its adapters, differs from the bundle's.
	 *
	 * @param key      the configuration entry
	 * @param expected the model's value of the entry
	 * @throws BundleMismatchException if the bundle records another value, or none
	 */
	public void requireConfig(String key, String expected) {
		requireSame(key, config.get(key), expected);
	}

	/**
	 * Refuses this bundle for adapters it was not made for: ones whose rank, scale numerator or
	 * targets differ from those of the bundle's {@link #toAdapterConfig() adapter configuration}.
	 *
	 * @param expected the configuration of the model's adapters
	 * @throws BundleMismatchException if the bundle records another rank, scale or set of targets,
	 *                                  or no adapter configuration
	 */
	public void requireAdapterConfig(AdapterConfig expected) {
		if (adapterConfig == null) {
			throw new BundleMismatchException("The bundle records no adapter configuration, not " + expected);
		}

		requireSame(RANK, adapterConfig.getRank(), expected.getRank());
		requireSame(ALPHA, adapterConfig.getAlpha(), expected.getAlpha());
		requireSame("targets", adapterConfig.getTargets(), expected.getTargets());
	}

	/**
	 * Refuses this bundle when a value it records differs from the model's.
	 *
	 * @param <T>      the type of the value
	 * @param name     what the value is, for the message
	 * @param actual   the bundle's value, or null when it records none
	 * @param expected the model's value
	 * @throws BundleMismatchException if the two differ
	 */
	private static <T> void requireSame(String name, T actual, T expected) {
		if (!expected.equals(actual)) {
			throw new BundleMismatchException("The bundle's " + name + " is " + actual + ", not " + expected);
		}
	}

	/**
	 * Returns the human-readable description of this bundle.
	 *
	 * @return the description, or null if none was set
	 */
	public String getDescription() {
		return description;
	}

	/**
	 * Returns whether this bundle contains a LoRA adapter.
	 *
	 * @return true if the model type is {@link #TYPE_LORA_ADAPTER}
	 */
	public boolean isAdapterBundle() {
		return TYPE_LORA_ADAPTER.equals(modelType);
	}

	/**
	 * Returns the adapter configuration if this is an adapter bundle.
	 *
	 * @return AdapterConfig or null if not an adapter bundle
	 */
	public AdapterConfig toAdapterConfig() {
		return adapterConfig;
	}

	/**
	 * Returns what the training that made the weights needs to go on from them, such as the
	 * optimizer's moments.
	 *
	 * @return the state, or null for a bundle that holds only its weights
	 */
	public StateDictionary getTrainingState() {
		return trainingState;
	}

	/**
	 * Saves this bundle to a protobuf file. The weights are stored at single precision, except in a
	 * bundle with a {@link #getTrainingState() training state}, which is stored, weights included, at
	 * double precision, so that the training goes on from exactly the values it had reached.
	 *
	 * @param outputPath Path to write the bundle
	 * @throws IOException if writing fails
	 */
	public void save(Path outputPath) throws IOException {
		Model.ModelBundle.Builder bundleBuilder = Model.ModelBundle.newBuilder();

		// Build metadata
		Model.ModelMetadata.Builder metadataBuilder = Model.ModelMetadata.newBuilder()
				.setModelType(modelType)
				.setCreatedTimestamp(createdTimestamp);

		if (baseModelId != null) {
			metadataBuilder.setBaseModelId(baseModelId);
		}
		if (description != null) {
			metadataBuilder.setDescription(description);
		}
		if (!metrics.isEmpty()) {
			metadataBuilder.putAllMetrics(metrics);
		}
		if (!config.isEmpty()) {
			metadataBuilder.putAllConfig(config);
		}

		bundleBuilder.setMetadata(metadataBuilder.build());

		// Encode weights using StateDictionary
		if (trainingState == null) {
			bundleBuilder.setWeights(StateDictionary.encode(weights.getAllWeights()));
		} else {
			bundleBuilder.setWeights(StateDictionary.encode(weights.getAllWeights(), Precision.FP64));
			bundleBuilder.setTrainingState(StateDictionary.encode(trainingState.getAllWeights(), Precision.FP64));
		}

		// Add adapter config if present
		if (adapterConfig != null) {
			Model.AdapterConfigData.Builder adapterBuilder = Model.AdapterConfigData.newBuilder()
					.setRank(adapterConfig.getRank())
					.setAlpha(adapterConfig.getAlpha());

			for (AdapterConfig.TargetLayer target : adapterConfig.getTargets()) {
				adapterBuilder.addTargets(target.name());
			}

			bundleBuilder.setAdapterConfig(adapterBuilder.build());
		}

		try (OutputStream out = Files.newOutputStream(outputPath)) {
			bundleBuilder.build().writeTo(out);
		}
	}

	@Override
	public void destroy() {
		if (weights != null) {
			weights.destroy();
		}

		if (trainingState != null) {
			trainingState.destroy();
		}
	}

	/**
	 * Decodes the collections of a bundle file.
	 *
	 * @param library the encoded collections
	 * @return the collections, by name, owned by the result
	 */
	private static StateDictionary decode(Collections.CollectionLibraryData library) {
		Map<String, PackedCollection> decoded = new HashMap<>();
		for (Collections.CollectionLibraryEntry entry : library.getCollectionsList()) {
			PackedCollection collection = CollectionEncoder.decode(entry.getKey(), entry.getCollection(), false);
			if (collection != null) {
				decoded.put(entry.getKey(), collection);
			}
		}

		return new StateDictionary(decoded);
	}

	/**
	 * Loads a model bundle from a protobuf file.
	 *
	 * @param inputPath Path to the bundle file
	 * @return Loaded ModelBundle
	 * @throws IOException if reading fails
	 */
	public static ModelBundle load(Path inputPath) throws IOException {
		Model.ModelBundle bundle;
		try (InputStream in = Files.newInputStream(inputPath)) {
			bundle = Model.ModelBundle.parseFrom(in);
		}

		Model.ModelMetadata metadata = bundle.getMetadata();

		// Parse adapter config if present
		AdapterConfig adapterConfig = null;
		if (bundle.hasAdapterConfig()) {
			Model.AdapterConfigData adapterData = bundle.getAdapterConfig();
			adapterConfig = new AdapterConfig()
					.rank(adapterData.getRank())
					.alpha(adapterData.getAlpha());

			AdapterConfig.TargetLayer[] targets = adapterData.getTargetsList().stream()
					.map(AdapterConfig.TargetLayer::valueOf)
					.toArray(AdapterConfig.TargetLayer[]::new);

			adapterConfig = adapterConfig.targets(targets);
		}

		return new ModelBundle(
				decode(bundle.getWeights()),
				metadata.getModelType(),
				metadata.getBaseModelId(),
				metadata.getCreatedTimestamp(),
				metadata.getMetricsMap(),
				metadata.getConfigMap(),
				metadata.getDescription(),
				adapterConfig,
				bundle.hasTrainingState() ? decode(bundle.getTrainingState()) : null
		);
	}

	/**
	 * Creates a builder for a LoRA adapter bundle.
	 *
	 * @param weights Map of weight names to PackedCollections
	 * @param adapterConfig The adapter configuration
	 * @param baseModelId Identifier of the base model
	 * @return Builder for further configuration
	 */
	public static Builder forAdapter(Map<String, PackedCollection> weights,
									 AdapterConfig adapterConfig,
									 String baseModelId) {
		return new Builder(new StateDictionary(weights), TYPE_LORA_ADAPTER)
				.baseModelId(baseModelId)
				.adapterConfig(adapterConfig)
				.config(RANK, String.valueOf(adapterConfig.getRank()))
				.config(ALPHA, String.valueOf(adapterConfig.getAlpha()))
				.config("lora_count", String.valueOf(weights.size() / 2));
	}

	/**
	 * Creates a builder for a base model bundle.
	 *
	 * @param weights StateDictionary containing weights
	 * @return Builder for further configuration
	 */
	public static Builder forBaseModel(StateDictionary weights) {
		return new Builder(weights, TYPE_BASE);
	}

	/**
	 * Creates a builder for a merged model bundle.
	 *
	 * @param weights StateDictionary containing weights
	 * @return Builder for further configuration
	 */
	public static Builder forMergedModel(StateDictionary weights) {
		return new Builder(weights, TYPE_MERGED);
	}

	/**
	 * Builder for creating ModelBundle instances.
	 */
	public static class Builder {
		/** The weight tensors for the bundle being constructed. */
		private final StateDictionary weights;

		/** The model type for the bundle being constructed. */
		private final String modelType;

		/** Optional base model identifier. */
		private String baseModelId;

		/** Numeric training metrics accumulated by this builder. */
		private final Map<String, Double> metrics = new HashMap<>();

		/** String configuration entries accumulated by this builder. */
		private final Map<String, String> config = new HashMap<>();

		/** Optional human-readable description for the bundle. */
		private String description;

		/** Optional LoRA adapter configuration. */
		private AdapterConfig adapterConfig;

		/** Optional state of the training that made the weights. */
		private StateDictionary trainingState;

		/**
		 * Constructs a builder for the specified weights and model type.
		 *
		 * @param weights   the weight tensors
		 * @param modelType model type string
		 */
		private Builder(StateDictionary weights, String modelType) {
			this.weights = weights;
			this.modelType = modelType;
		}

		/**
		 * Sets the base model identifier.
		 *
		 * @param baseModelId identifier of the base model
		 * @return this builder
		 */
		public Builder baseModelId(String baseModelId) {
			this.baseModelId = baseModelId;
			return this;
		}

		/**
		 * Adds multiple numeric training metrics to this bundle.
		 *
		 * @param metrics map of metric names to values; null is silently ignored
		 * @return this builder
		 */
		public Builder withMetrics(Map<String, Double> metrics) {
			if (metrics != null) {
				this.metrics.putAll(metrics);
			}
			return this;
		}

		/**
		 * Adds a single numeric training metric to this bundle.
		 *
		 * @param key   metric name
		 * @param value metric value
		 * @return this builder
		 */
		public Builder metric(String key, double value) {
			this.metrics.put(key, value);
			return this;
		}

		/**
		 * Adds a string configuration entry to this bundle.
		 *
		 * @param key   configuration key
		 * @param value configuration value
		 * @return this builder
		 */
		public Builder config(String key, String value) {
			this.config.put(key, value);
			return this;
		}

		/**
		 * Sets a human-readable description for the bundle.
		 *
		 * @param description the description text
		 * @return this builder
		 */
		public Builder withDescription(String description) {
			this.description = description;
			return this;
		}

		/**
		 * Sets the LoRA adapter configuration for this bundle.
		 *
		 * @param adapterConfig the adapter configuration
		 * @return this builder
		 */
		Builder adapterConfig(AdapterConfig adapterConfig) {
			this.adapterConfig = adapterConfig;
			return this;
		}

		/**
		 * Sets what the training that made the weights needs to go on from them; see
		 * {@link ModelBundle#getTrainingState()}.
		 *
		 * <p>The built bundle shares the state rather than owning it: the caller (typically the
		 * optimizer whose moments these are) keeps using and releases it, so
		 * {@link ModelBundle#destroy()} of the built bundle leaves it intact. A bundle
		 * {@link ModelBundle#load loaded} from a file owns the state it decoded.</p>
		 *
		 * @param state the state, by name; not copied
		 * @return this builder
		 */
		public Builder trainingState(Map<String, PackedCollection> state) {
			this.trainingState = StateDictionary.sharing(state);
			return this;
		}

		/**
		 * Constructs the {@link ModelBundle} with the current builder state.
		 * The creation timestamp is set to the current time.
		 *
		 * @return a new ModelBundle
		 */
		public ModelBundle build() {
			return new ModelBundle(
					weights,
					modelType,
					baseModelId,
					Instant.now().toEpochMilli(),
					metrics,
					config,
					description,
					adapterConfig,
					trainingState
			);
		}

		/**
		 * Builds and saves the bundle to a file.
		 *
		 * @param outputPath Path to write the bundle
		 * @throws IOException if writing fails
		 */
		public void save(Path outputPath) throws IOException {
			build().save(outputPath);
		}
	}
}
