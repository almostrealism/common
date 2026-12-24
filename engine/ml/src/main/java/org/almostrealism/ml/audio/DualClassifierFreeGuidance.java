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

import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * Dual classifier-free guidance for a denoiser conditioned on two independent inputs, its
 * cross-attention conditioning {@code c} and its global conditioning {@code g}, each of which was
 * dropped independently during training and has its own null value. The guided prediction is
 *
 * <pre>
 *   e(g, c) + wGlobal * (e(g, null_c) - e(null_g, null_c))
 *           + wCross  * (e(null_g, c) - e(null_g, null_c))
 * </pre>
 *
 * <p>the dual guidance of the VoiceLDM paper (its equation 2, with the description embedding as
 * {@code g} and the content tokens as {@code c}), which its reference pipeline computes from four
 * predictions in the same way. Both weights at zero leave the fully conditioned prediction
 * unchanged, and each weight strengthens one condition independently of the other. The base term
 * is the fully conditioned prediction, not the unconditional one, so these weights are not the
 * {@code s} of the more common {@code e(null) + s * (e(c) - e(null))} form.</p>
 *
 * <p>The combination is a single computation graph over the four predictions; nothing is computed
 * on the host. {@link DiffusionSampler#setGuidance(DualClassifierFreeGuidance, PackedCollection,
 * PackedCollection)} runs the model four times per step and applies it.</p>
 *
 * @see ClassifierFreeGuidance
 */
public class DualClassifierFreeGuidance implements CodeFeatures {

	/** The guidance weight of the cross-attention conditioning. */
	private final double crossAttnWeight;

	/** The guidance weight of the global conditioning. */
	private final double globalWeight;

	/**
	 * Creates the guidance.
	 *
	 * @param crossAttnWeight the guidance weight of the cross-attention conditioning
	 * @param globalWeight    the guidance weight of the global conditioning
	 */
	public DualClassifierFreeGuidance(double crossAttnWeight, double globalWeight) {
		this.crossAttnWeight = crossAttnWeight;
		this.globalWeight = globalWeight;
	}

	/**
	 * Returns the guidance weight of the cross-attention conditioning.
	 *
	 * @return the weight
	 */
	public double getCrossAttnWeight() { return crossAttnWeight; }

	/**
	 * Returns the guidance weight of the global conditioning.
	 *
	 * @return the weight
	 */
	public double getGlobalWeight() { return globalWeight; }

	/**
	 * Whether guidance changes the prediction at all.
	 *
	 * @return true unless both weights are exactly zero
	 */
	public boolean isActive() { return crossAttnWeight != 0.0 || globalWeight != 0.0; }

	/**
	 * Builds the guided prediction from the four predictions of the same noisy latent.
	 *
	 * @param both       the prediction under both conditions
	 * @param crossOnly  the prediction under the cross-attention conditioning and the null global one
	 * @param globalOnly the prediction under the global conditioning and the null cross-attention one
	 * @param neither    the prediction under both null conditions
	 * @return a producer of the guided prediction, of the predictions' shape
	 */
	public CollectionProducer guide(PackedCollection both, PackedCollection crossOnly,
									PackedCollection globalOnly, PackedCollection neither) {
		return cp(both)
				.add(cp(globalOnly).subtract(cp(neither)).multiply(globalWeight))
				.add(cp(crossOnly).subtract(cp(neither)).multiply(crossAttnWeight));
	}
}
