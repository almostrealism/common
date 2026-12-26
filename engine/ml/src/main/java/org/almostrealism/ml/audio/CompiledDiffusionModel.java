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
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.profile.OperationProfile;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.util.Set;

/**
 * A {@link DiffusionModel} whose network is a {@link Model} assembled from the weights of a
 * {@link StateDictionary} and compiled once, on first use: the life cycle every such denoiser
 * shares. A subclass describes its network in {@link #buildModel()}, reading each weight it uses
 * through {@link #weight(String, TraversalPolicy)} (or reporting one it read another way with
 * {@link #markWeightUsed(String)}); this class builds the network once, checks before compiling
 * that the network read every weight of the dictionary, compiles it once (for inference, or with
 * its backward pass by {@link #compileForTraining()}), and destroys the compiled network, the
 * network and the dictionary together.
 *
 * @see DiffusionTransformer
 * @see LatentDiffusionUNet
 */
public abstract class CompiledDiffusionModel implements DiffusionModel {

	/** The weights, or {@code null} for a network whose weights are freshly allocated. */
	private final StateDictionary stateDictionary;

	/** The assembled network, built on first use and released after its compiled form. */
	@Owned(order = 1)
	private Model model;

	/** The profile the network was compiled with, if any. */
	private OperationProfile profile;

	/** The compiled network, compiled on first use or by {@link #compileForTraining()}. */
	@Owned
	private CompiledModel compiled;

	/**
	 * Creates a model over the given weights, which it takes over and destroys with itself.
	 *
	 * @param stateDictionary the weights, or {@code null} for freshly allocated weights
	 */
	protected CompiledDiffusionModel(StateDictionary stateDictionary) {
		this.stateDictionary = stateDictionary;
	}

	/**
	 * Returns the weights the network is assembled from.
	 *
	 * @return the weights, or {@code null} when they are freshly allocated
	 */
	protected StateDictionary getStateDictionary() { return stateDictionary; }

	/**
	 * Assembles the network, reading its weights from {@link #getStateDictionary()}. Called once,
	 * on first use, so that a subclass's own fields are initialized before it runs.
	 *
	 * @return the network
	 */
	protected abstract Model buildModel();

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
	 * Builds the network, checks that it read every weight of the dictionary and compiles it for
	 * inference with the given profile, once. Calling it again with the same profile, or with none,
	 * does nothing; the network cannot be compiled a second time with another profile, so a profile
	 * given after the network was compiled without it is refused rather than silently ignored.
	 *
	 * @param profile the profile to compile with, or {@code null}
	 * @throws IllegalArgumentException if the weights hold a tensor the network does not use
	 * @throws IllegalStateException    if the network was already compiled with another profile
	 */
	public void compile(OperationProfile profile) {
		if (compiled != null) {
			if (profile != null && profile != this.profile) {
				throw new IllegalStateException("The network is already compiled "
						+ (this.profile == null ? "without a profile" : "with another profile"));
			}

			return;
		}

		compileNetwork(false, profile);
	}

	/**
	 * Builds the network, checks that it read every weight of the dictionary and compiles it with its
	 * backward pass. {@link #forward} runs this compiled network rather than compiling a second one
	 * for inference, so a model that is trained and sampled in turn holds one compiled network. To
	 * train a network that was compiled for inference, {@link #releaseCompiledModel() release} that
	 * compiled network first.
	 *
	 * @return the compiled network, which this model owns
	 * @throws IllegalArgumentException if the weights hold a tensor the network does not use
	 * @throws IllegalStateException    if the network is already compiled
	 */
	public CompiledModel compileForTraining() {
		if (isCompiled()) {
			throw new IllegalStateException("The network is already compiled; release it before compiling it for training");
		}

		compileNetwork(true, null);
		return compiled;
	}

	/**
	 * Destroys the compiled network and keeps the network itself with its weights, including any that
	 * were trained. The next {@link #forward} compiles it again, for inference only, which takes less
	 * memory than the backward pass of a network compiled for training. Does nothing when the network
	 * is not compiled.
	 */
	public void releaseCompiledModel() {
		if (compiled != null) {
			compiled.destroy();
			compiled = null;
			profile = null;
		}
	}

	/**
	 * Builds the network, checks that it read every weight of the dictionary and compiles it: the one
	 * way the network of this model is compiled.
	 *
	 * @param backprop whether to compile the backward pass
	 * @param profile  the profile to compile with, or {@code null}
	 */
	private void compileNetwork(boolean backprop, OperationProfile profile) {
		Model m = getModel();
		validateWeights();
		compiled = m.compile(backprop, profile);
		this.profile = profile;
	}

	/**
	 * Returns whether the network is compiled.
	 *
	 * @return whether the network is compiled
	 */
	protected boolean isCompiled() { return compiled != null; }

	/**
	 * Returns the compiled network, compiling it without a profile if it has not been compiled.
	 *
	 * @return the compiled network
	 */
	protected CompiledModel getCompiledModel() {
		if (compiled == null) {
			compile(null);
		}

		return compiled;
	}

	@Override
	public OperationProfile getProfile() { return profile; }

	/**
	 * Reads a weight from the dictionary, which checks that it holds the shape the network expects and
	 * records that it was read. Without a dictionary the weight is freshly allocated.
	 *
	 * @param key      the weight's name
	 * @param expected the shape the network expects
	 * @return the weight, viewed in {@code expected}
	 * @throws IllegalArgumentException if the dictionary lacks the weight or holds it in another shape
	 * @see StateDictionary#require(String, TraversalPolicy)
	 */
	protected PackedCollection weight(String key, TraversalPolicy expected) {
		if (stateDictionary == null) {
			return new PackedCollection(expected);
		}

		return stateDictionary.require(key, expected);
	}

	/**
	 * Reads a weight as {@link #weight(String, TraversalPolicy)} does, in the shape of the given
	 * dimensions.
	 *
	 * @param key  the weight's name
	 * @param dims the expected dimensions
	 * @return the weight, viewed in the expected shape
	 * @throws IllegalArgumentException if the dictionary lacks the weight or holds it in another shape
	 */
	protected PackedCollection weight(String key, int... dims) {
		return weight(key, new TraversalPolicy(dims));
	}

	/**
	 * Records in the dictionary that the network accounts for the named weight, one it read other
	 * than through {@link #weight(String, TraversalPolicy)} or one its configuration leaves out.
	 * Without a dictionary there is nothing to account for.
	 *
	 * @param key the weight's name
	 * @see StateDictionary#markRead(String)
	 */
	protected void markWeightUsed(String key) {
		if (stateDictionary != null) {
			stateDictionary.markRead(key);
		}
	}

	/**
	 * Checks that the network read every weight of the dictionary, as the dictionary's
	 * {@link StateDictionary#unreadKeys() unread keys} report.
	 *
	 * @throws IllegalArgumentException naming a weight the network did not use
	 */
	protected void validateWeights() {
		if (stateDictionary == null) return;

		Set<String> unused = stateDictionary.unreadKeys();
		if (!unused.isEmpty()) {
			throw new IllegalArgumentException(unused.size()
					+ " weights were not used by the model, such as " + unused.iterator().next());
		}
	}

	/**
	 * Destroys the compiled network and the network, which this model {@link Owned owns}, and then
	 * the dictionary, which was given to it.
	 */
	@Override
	public void destroy() {
		DiffusionModel.super.destroy();

		if (stateDictionary != null) {
			stateDictionary.destroy();
		}
	}
}
