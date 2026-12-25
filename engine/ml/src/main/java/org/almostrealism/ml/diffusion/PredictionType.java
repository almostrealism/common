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

package org.almostrealism.ml.diffusion;

import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * What a denoising model predicts from a noisy sample {@code x_t = sqrt(alphaBar) * x_0 +
 * sqrt(1 - alphaBar) * eps}.
 *
 * <ul>
 *   <li>{@link #EPSILON}: the noise {@code eps}.</li>
 *   <li>{@link #SAMPLE}: the clean sample {@code x_0}.</li>
 *   <li>{@link #VELOCITY}: the velocity {@code v = sqrt(alphaBar) * eps - sqrt(1 - alphaBar) * x_0}
 *       (Salimans and Ho, progressive distillation), the {@code v_prediction} parametrization.</li>
 * </ul>
 *
 * @see DiffusionNoiseScheduler
 * @see DDIMSamplingStrategy
 */
public enum PredictionType implements CollectionFeatures {
	/** The model predicts the added noise. */
	EPSILON {
		@Override
		public CollectionProducer cleanSample(PackedCollection xt, PackedCollection output,
											  CollectionProducer signal, CollectionProducer noise) {
			return cp(xt).subtract(cp(output).multiply(noise)).divide(signal);
		}

		@Override
		public CollectionProducer noise(PackedCollection xt, PackedCollection output,
										CollectionProducer signal, CollectionProducer noise) {
			return cp(output);
		}
	},

	/** The model predicts the clean sample. */
	SAMPLE {
		@Override
		public CollectionProducer cleanSample(PackedCollection xt, PackedCollection output,
											  CollectionProducer signal, CollectionProducer noise) {
			return cp(output);
		}

		@Override
		public CollectionProducer noise(PackedCollection xt, PackedCollection output,
										CollectionProducer signal, CollectionProducer noise) {
			return cp(xt).subtract(cp(output).multiply(signal)).divide(noise);
		}
	},

	/** The model predicts the velocity {@code sqrt(alphaBar) * eps - sqrt(1 - alphaBar) * x_0}. */
	VELOCITY {
		@Override
		public CollectionProducer cleanSample(PackedCollection xt, PackedCollection output,
											  CollectionProducer signal, CollectionProducer noise) {
			return cp(xt).multiply(signal).subtract(cp(output).multiply(noise));
		}

		@Override
		public CollectionProducer noise(PackedCollection xt, PackedCollection output,
										CollectionProducer signal, CollectionProducer noise) {
			return cp(output).multiply(signal).add(cp(xt).multiply(noise));
		}
	};

	/**
	 * The estimate of the clean sample {@code x_0} that a model output of this type implies.
	 *
	 * @param xt the noisy sample the output was predicted from
	 * @param output the model output, interpreted as this type
	 * @param signal {@code sqrt(alphaBar)} at the timestep of {@code xt}: one value, or one per
	 *               element of {@code xt}
	 * @param noise {@code sqrt(1 - alphaBar)} at the timestep of {@code xt}, in the shape of
	 *              {@code signal}
	 * @return a producer of the clean-sample estimate
	 */
	public abstract CollectionProducer cleanSample(PackedCollection xt, PackedCollection output,
												   CollectionProducer signal, CollectionProducer noise);

	/**
	 * The estimate of the noise {@code eps} that a model output of this type implies.
	 *
	 * @param xt the noisy sample the output was predicted from
	 * @param output the model output, interpreted as this type
	 * @param signal {@code sqrt(alphaBar)} at the timestep of {@code xt}: one value, or one per
	 *               element of {@code xt}
	 * @param noise {@code sqrt(1 - alphaBar)} at the timestep of {@code xt}, in the shape of
	 *              {@code signal}
	 * @return a producer of the noise estimate
	 */
	public abstract CollectionProducer noise(PackedCollection xt, PackedCollection output,
											 CollectionProducer signal, CollectionProducer noise);
}
