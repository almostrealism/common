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

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.List;

/**
 * Guidance a {@link DiffusionSampler} applies to every model prediction. A guidance declares
 * which predictions of the same noisy latent it needs, each made with some of the conditioning
 * replaced by its null value ({@link #getConditionings()}), and combines those predictions into
 * one guided prediction ({@link #combine}).
 *
 * <p>The sampler holds one guidance: it runs the model once per declared conditioning, in the
 * declared order, and evaluates the combination. It does not know how many passes a guidance
 * needs; {@link ClassifierFreeGuidance} declares two and {@link DualClassifierFreeGuidance}
 * four.</p>
 *
 * @see DiffusionSampler#setGuidance(DiffusionGuidance, PackedCollection, PackedCollection)
 */
public interface DiffusionGuidance {

	/**
	 * Which of the two conditioning inputs of a model pass keep their intended value and which
	 * are replaced by their null value.
	 */
	enum Conditioning {
		/** Both the cross-attention and the global conditioning keep their intended values. */
		BOTH(false, false),

		/** The cross-attention conditioning is replaced by its null value. */
		NULL_CROSS_ATTN(true, false),

		/** The global conditioning is replaced by its null value. */
		NULL_GLOBAL(false, true),

		/** Both conditioning inputs are replaced by their null values. */
		NEITHER(true, true);

		/** Whether the cross-attention conditioning is replaced by its null value. */
		private final boolean nullCrossAttn;

		/** Whether the global conditioning is replaced by its null value. */
		private final boolean nullGlobal;

		/**
		 * Declares a conditioning.
		 *
		 * @param nullCrossAttn whether the cross-attention conditioning is replaced by its null value
		 * @param nullGlobal    whether the global conditioning is replaced by its null value
		 */
		Conditioning(boolean nullCrossAttn, boolean nullGlobal) {
			this.nullCrossAttn = nullCrossAttn;
			this.nullGlobal = nullGlobal;
		}

		/**
		 * Selects the cross-attention conditioning of a pass under this conditioning.
		 *
		 * @param intended the intended cross-attention conditioning
		 * @param nullValue the null cross-attention conditioning
		 * @return {@code nullValue} when this conditioning replaces it, otherwise {@code intended}
		 */
		public PackedCollection crossAttn(PackedCollection intended, PackedCollection nullValue) {
			return nullCrossAttn ? nullValue : intended;
		}

		/**
		 * Selects the global conditioning of a pass under this conditioning.
		 *
		 * @param intended the intended global conditioning
		 * @param nullValue the null global conditioning
		 * @return {@code nullValue} when this conditioning replaces it, otherwise {@code intended}
		 */
		public PackedCollection global(PackedCollection intended, PackedCollection nullValue) {
			return nullGlobal ? nullValue : intended;
		}
	}

	/**
	 * Whether guidance changes the prediction at all. The sampler uses the model's own
	 * prediction for an inactive guidance and never asks it to {@link #combine}.
	 *
	 * @return whether guidance is active
	 */
	boolean isActive();

	/**
	 * The model passes this guidance combines, in the order {@link #combine} receives their
	 * predictions.
	 *
	 * @return the conditioning of each pass
	 */
	List<Conditioning> getConditionings();

	/**
	 * Builds the guided prediction from the predictions of the passes {@link #getConditionings()}
	 * declares.
	 *
	 * @param x           the noisy latent the predictions were made for
	 * @param sigma       the noise level of {@code x}
	 * @param predictions one prediction per declared conditioning, in the declared order
	 * @return a producer of the guided prediction, of the predictions' shape
	 */
	CollectionProducer combine(PackedCollection x, double sigma, List<PackedCollection> predictions);
}
