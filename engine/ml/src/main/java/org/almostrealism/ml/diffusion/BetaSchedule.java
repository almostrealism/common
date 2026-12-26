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
import org.almostrealism.calculus.GridBoundary;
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
		public CollectionProducer alphas(int steps, double betaStart, double betaEnd) {
			return c(1.0).subtract(linear(requireBeta(betaStart), requireBeta(betaEnd), steps));
		}
	},

	/** Square roots of the betas evenly spaced between the square roots of the start and end values. */
	SCALED_LINEAR {
		@Override
		public CollectionProducer alphas(int steps, double betaStart, double betaEnd) {
			CollectionProducer roots = linear(Math.sqrt(requireBeta(betaStart)),
					Math.sqrt(requireBeta(betaEnd)), steps);
			return c(1.0).subtract(roots.multiply(roots));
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

		/** Divides each cumulative alpha by the one before it, which is one at t = 0. */
		@Override
		public CollectionProducer alphas(int steps, double betaStart, double betaEnd) {
			CollectionProducer alphaBar = alphasCumprod(steps, betaStart, betaEnd);
			return alphaBar.divide(previousAlphasCumprod(alphaBar));
		}
	};

	/**
	 * The per-step {@code alpha} of every training timestep; for a beta schedule
	 * {@code alpha[t] = 1 - beta[t]}.
	 *
	 * @param steps the number of training timesteps
	 * @param betaStart the beta of the first timestep (ignored by {@link #COSINE})
	 * @param betaEnd the beta of the last timestep (ignored by {@link #COSINE})
	 * @return a producer of the {@code steps} alphas
	 * @throws IllegalArgumentException if a beta schedule's start or end is outside {@code (0, 1)}
	 */
	public abstract CollectionProducer alphas(int steps, double betaStart, double betaEnd);

	/**
	 * Checks an endpoint of a beta schedule. A beta of zero is refused because it leaves the first
	 * timestep without noise ({@code alphaBar[0] = 1}), and the posterior of a step from there
	 * divides by {@code 1 - alphaBar[0]}.
	 *
	 * @param beta the start or end beta
	 * @return the beta
	 * @throws IllegalArgumentException if the beta is outside {@code (0, 1)}
	 */
	protected double requireBeta(double beta) {
		if (!(beta > 0.0 && beta < 1.0)) {
			throw new IllegalArgumentException("Beta schedule endpoints must lie in (0, 1), was " + beta);
		}

		return beta;
	}

	/**
	 * The cumulative product {@code alphaBar} of the alphas up to and including every training
	 * timestep.
	 *
	 * @param steps the number of training timesteps
	 * @param betaStart the beta of the first timestep (ignored by {@link #COSINE})
	 * @param betaEnd the beta of the last timestep (ignored by {@link #COSINE})
	 * @return a producer of the {@code steps} cumulative alphas
	 * @throws IllegalArgumentException if a beta schedule's start or end is outside {@code (0, 1)}
	 */
	public CollectionProducer alphasCumprod(int steps, double betaStart, double betaEnd) {
		return cumulativeProduct(alphas(steps, betaStart, betaEnd), false);
	}

	/**
	 * The cumulative alpha of the timestep before every training timestep:
	 * {@code alphaBar[t - 1]}, and one before the first timestep, where no noise has been added.
	 * This holds for every schedule, since {@code alphaBar} is a cumulative product.
	 *
	 * @param alphasCumprod the cumulative alphas of the training timesteps
	 * @return a producer of the preceding cumulative alphas, in the shape of {@code alphasCumprod}
	 */
	public CollectionProducer previousAlphasCumprod(CollectionProducer alphasCumprod) {
		return shift(alphasCumprod, 0, -1, GridBoundary.fixed(1.0));
	}

	/**
	 * The clipped squared cosine of the {@link #COSINE} schedule,
	 * {@code cos((k / N + s) / (1 + s) * pi/2)^2} with {@code s = 0.008}, clipped to
	 * {@code [0.0001, 0.9999]}, at every progress count {@code k}.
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
