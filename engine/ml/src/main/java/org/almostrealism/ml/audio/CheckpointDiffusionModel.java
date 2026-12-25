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
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.util.ArrayList;
import java.util.List;

/**
 * A {@link DiffusionModel} whose network is a {@link Model} assembled from the weights of a
 * checkpoint, read from a {@link StateDictionary} under the checkpoint's own names. A subclass
 * supplies only the network's topology ({@link #buildModel()}), reading each weight through
 * {@link #createWeight(String, TraversalPolicy)}; this class owns everything else every such model
 * shares:
 *
 * <ul>
 *   <li>the network is built on first use ({@link #getModel()}), so that the fields of a subclass
 *       are initialized before {@link #buildModel()} reads them;</li>
 *   <li>{@link #compile(OperationProfile)} builds the network, rejects a checkpoint holding a weight
 *       the network did not read ({@link #validateWeights()}) and compiles it, once;</li>
 *   <li>without a dictionary every weight is allocated empty, in the shape the topology implies,
 *       and released with the model, so the network can be built and measured, or trained from
 *       scratch, without a checkpoint;</li>
 *   <li>{@link #destroy()} releases the compiled network, the network, the weights this model
 *       allocated and the dictionary, which the model takes over.</li>
 * </ul>
 *
 * @see DiffusionTransformer
 * @see LatentDiffusionUNet
 * @see StateDictionary#requireAllRead(String)
 */
public abstract class CheckpointDiffusionModel implements DiffusionModel, CollectionFeatures {

	/** Names this model in the failure of {@link #validateWeights()}, such as {@code "the U-Net"}. */
	private final String readerName;

	/** The weights, which this model takes over, or {@code null} to allocate empty ones. */
	private final StateDictionary stateDictionary;

	/** The weights this model allocated for want of a dictionary, released on {@link #destroy()}. */
	private final List<PackedCollection> allocated;

	/** The network, built on first use. */
	private Model model;

	/** The profile the network was compiled with, if any. */
	private OperationProfile profile;

	/** The compiled network; a subclass may also compile it for training. */
	protected CompiledModel compiled;

	/**
	 * Creates a model reading its weights from {@code stateDictionary}. Nothing is built until the
	 * first {@link #getModel()} or {@link #compile(OperationProfile)}.
	 *
	 * @param readerName      names the model in the failure of {@link #validateWeights()}
	 * @param stateDictionary the weights under the checkpoint's own names, which this model takes
	 *                        over and destroys with itself, or {@code null} to allocate empty weights
	 */
	protected CheckpointDiffusionModel(String readerName, StateDictionary stateDictionary) {
		this.readerName = readerName;
		this.stateDictionary = stateDictionary;
		this.allocated = new ArrayList<>();
	}

	/**
	 * Returns the weights this model reads.
	 *
	 * @return the dictionary, or {@code null} when the weights are allocated empty
	 */
	protected StateDictionary getStateDictionary() { return stateDictionary; }

	/**
	 * Assembles the network, reading every weight through {@link #createWeight(String, TraversalPolicy)}.
	 * Called once, from {@link #getModel()}.
	 *
	 * @return the network
	 */
	protected abstract Model buildModel();

	/**
	 * Returns the network, building it on first use.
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
	 * Builds the network, checks that it read every weight of the dictionary and compiles it, once;
	 * later calls return without doing anything.
	 *
	 * @param profile the profile to compile with, or {@code null}
	 * @return this model
	 * @throws IllegalStateException if the dictionary holds a weight the network does not use
	 */
	public CheckpointDiffusionModel compile(OperationProfile profile) {
		if (compiled == null) {
			Model m = getModel();
			validateWeights();
			this.profile = profile;
			compiled = m.compile(false, profile);
		}

		return this;
	}

	@Override
	public OperationProfile getProfile() { return profile; }

	/**
	 * Returns the weight with the given name in the shape {@code dims}.
	 *
	 * @param key  the weight's name in the checkpoint
	 * @param dims the shape the topology implies
	 * @return the weight
	 * @see #createWeight(String, TraversalPolicy)
	 */
	protected PackedCollection createWeight(String key, int... dims) {
		return createWeight(key, shape(dims));
	}

	/**
	 * Returns the weight with the given name in the shape the topology implies: read from the
	 * dictionary ({@link #readWeight}), which records the read for {@link #validateWeights()}, or,
	 * without a dictionary, allocated empty and released on {@link #destroy()}.
	 *
	 * @param key      the weight's name in the checkpoint
	 * @param expected the shape the topology implies
	 * @return the weight, viewed in {@code expected}
	 * @throws IllegalArgumentException if the dictionary lacks the weight or holds it in a shape
	 *                                  {@link #readWeight} does not accept
	 */
	protected PackedCollection createWeight(String key, TraversalPolicy expected) {
		if (stateDictionary == null) {
			PackedCollection empty = new PackedCollection(expected);
			allocated.add(empty);
			return empty;
		}

		return readWeight(stateDictionary, key, expected);
	}

	/**
	 * Reads a weight from the dictionary, viewed in the shape the topology implies. By default the
	 * stored shape may differ from {@code expected} only in trailing dimensions of size one
	 * ({@link StateDictionary#require(String, TraversalPolicy)}).
	 *
	 * @param weights  the dictionary
	 * @param key      the weight's name in the checkpoint
	 * @param expected the shape the topology implies
	 * @return the weight, viewed in {@code expected}
	 * @throws IllegalArgumentException if the dictionary lacks the weight or holds it in another shape
	 */
	protected PackedCollection readWeight(StateDictionary weights, String key, TraversalPolicy expected) {
		return weights.require(key, expected);
	}

	/**
	 * Declares weights that the configured architecture does not use (those of a disabled
	 * conditioning path, say), so that {@link #validateWeights()} accepts a checkpoint carrying
	 * them. Without a dictionary there is nothing to declare.
	 *
	 * @param keys the names of the weights the model leaves unused
	 * @see StateDictionary#declareUnused(String...)
	 */
	protected void declareUnusedWeights(String... keys) {
		if (stateDictionary != null) {
			stateDictionary.declareUnused(keys);
		}
	}

	/**
	 * Checks that building the network read every weight of the dictionary.
	 *
	 * @throws IllegalStateException naming a weight the network did not use
	 * @see StateDictionary#requireAllRead(String)
	 */
	protected void validateWeights() {
		if (stateDictionary != null) {
			stateDictionary.requireAllRead(readerName);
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
