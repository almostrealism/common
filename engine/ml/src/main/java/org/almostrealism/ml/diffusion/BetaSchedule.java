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

import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;

/**
 * The named noise schedules a {@link DiffusionNoiseScheduler} can be built from, with N training
 * timesteps indexed {@code t = 0 .. N - 1}.
 *
 * <ul>
 *   <li>{@link #LINEAR}: {@code beta[t]} rises linearly from {@code betaStart} to {@code betaEnd}
 *       (Ho et al., DDPM).</li>
 *   <li>{@link #SCALED_LINEAR}: {@code sqrt(beta[t])} rises linearly from {@code sqrt(betaStart)}
 *       to {@code sqrt(betaEnd)}, the schedule of the latent diffusion (Stable Diffusion) family.</li>
 *   <li>{@link #COSINE}: {@code alphaBar[t]} follows a squared cosine (Nichol and Dhariwal,
 *       improved DDPM); this schedule has no start or end beta.</li>
 * </ul>
 *
 * <p>For the beta schedules {@code alpha[t] = 1 - beta[t]} and {@code alphaBar[t]} is the
 * cumulative product of {@code alpha} up to and including {@code t}.</p>
 *
 * @see DiffusionNoiseScheduler
 */
public enum BetaSchedule implements CodeFeatures {
	/** Betas evenly spaced between the start and end values. */
	LINEAR {
		@Override
		protected CollectionProducer betas(int steps, double betaStart, double betaEnd) {
			return linear(betaStart, betaEnd, steps);
		}
	},

	/** Square roots of the betas evenly spaced between the square roots of the start and end values. */
	SCALED_LINEAR {
		@Override
		protected CollectionProducer betas(int steps, double betaStart, double betaEnd) {
			CollectionProducer roots = linear(Math.sqrt(betaStart), Math.sqrt(betaEnd), steps);
			return roots.multiply(roots);
		}
	},

	/**
	 * The clipped squared-cosine cumulative alpha schedule: with progress
	 * {@code p(t) = (t + 1) / N} and offset {@code s = 0.008} (avoiding the singularity at
	 * {@code t = 0}), {@code alphaBar[t] = cos((p(t) + s) / (1 + s) * pi/2)^2} clipped to
	 * {@code [0.0001, 0.9999]}, and {@code alpha[t] = alphaBar[t] / alphaBar[t - 1]} with
	 * {@code alpha[0] = alphaBar[0]}. It ignores the start and end betas.
	 */
	COSINE {
		@Override
		public CollectionProducer alphasCumprod(int steps, double betaStart, double betaEnd) {
			return clippedCosine(integers(1, steps + 1), steps);
		}

		/** Divides each cumulative alpha by the closed form one count earlier, or by one at t = 0. */
		@Override
		public CollectionProducer alphas(int steps, double betaStart, double betaEnd) {
			CollectionProducer index = integers(0, steps);
			CollectionProducer previous = greaterThan(index, c(0.5), clippedCosine(index, steps), c(1.0));
			return alphasCumprod(steps, betaStart, betaEnd).divide(previous);
		}

		@Override
		protected CollectionProducer betas(int steps, double betaStart, double betaEnd) {
			return c(1.0).subtract(alphas(steps, betaStart, betaEnd));
		}
	};

	/**
	 * The {@code beta} of every training timestep.
	 *
	 * @param steps the number of training timesteps
	 * @param betaStart the beta of the first timestep
	 * @param betaEnd the beta of the last timestep
	 * @return a producer of the {@code steps} betas
	 */
	protected abstract CollectionProducer betas(int steps, double betaStart, double betaEnd);

	/**
	 * The per-step {@code alpha} of every training timestep; for a beta schedule
	 * {@code alpha[t] = 1 - beta[t]}.
	 *
	 * @param steps the number of training timesteps
	 * @param betaStart the beta of the first timestep (ignored by {@link #COSINE})
	 * @param betaEnd the beta of the last timestep (ignored by {@link #COSINE})
	 * @return a producer of the {@code steps} alphas
	 * @throws IllegalArgumentException if a beta schedule's start or end is outside {@code [0, 1)}
	 */
	public CollectionProducer alphas(int steps, double betaStart, double betaEnd) {
		if (!(betaStart >= 0.0 && betaStart < 1.0 && betaEnd >= 0.0 && betaEnd < 1.0)) {
			throw new IllegalArgumentException("Beta schedule endpoints must lie in [0, 1), was "
					+ betaStart + " to " + betaEnd);
		}

		return c(1.0).subtract(betas(steps, betaStart, betaEnd));
	}

	/**
	 * The cumulative product {@code alphaBar} of the alphas up to and including every training
	 * timestep.
	 *
	 * @param steps the number of training timesteps
	 * @param betaStart the beta of the first timestep (ignored by {@link #COSINE})
	 * @param betaEnd the beta of the last timestep (ignored by {@link #COSINE})
	 * @return a producer of the {@code steps} cumulative alphas
	 * @throws IllegalArgumentException if a beta schedule's start or end is outside {@code [0, 1)}
	 */
	public CollectionProducer alphasCumprod(int steps, double betaStart, double betaEnd) {
		return cumulativeProduct(alphas(steps, betaStart, betaEnd), false);
	}

	/**
	 * The clipped squared cosine of the {@link #COSINE} schedule,
	 * {@code cos((k / N + s) / (1 + s) * pi/2)^2} with {@code s = 0.008}, clipped to
	 * {@code [0.0001, 0.9999]}, at every progress count {@code k}. Because the schedule is this
	 * closed form of the timestep, the cumulative alpha before a timestep is the same form one
	 * count earlier, and no shifted copy of the schedule is needed.
	 *
	 * @param progress the progress counts {@code k}
	 * @param steps the number of training timesteps {@code N}
	 * @return a producer of the clipped values, in the shape of {@code progress}
	 */
	protected CollectionProducer clippedCosine(CollectionProducer progress, int steps) {
		final double s = 0.008;

		CollectionProducer f = cos(progress
				.divide(c((double) steps)).add(c(s)).divide(c(1 + s)).multiply(c(Math.PI / 2)));
		return bound(f.multiply(f), 0.0001, 0.9999);
	}
}
