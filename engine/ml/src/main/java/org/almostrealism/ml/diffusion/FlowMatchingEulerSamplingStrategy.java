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
import org.almostrealism.collect.PackedCollection;

/**
 * Deterministic Euler integration of a flow-matching (rectified flow) velocity field:
 * {@code x(tPrev) = x(t) + v * (tPrev - t)}, where {@code v} is the model's velocity prediction.
 *
 * <p>The strategy works in either time convention. It is constructed with the time at which the
 * latent is pure noise and the time at which it is clean ({@code 1} and {@code 0} when a larger
 * time is noisier, {@code 0} and {@code 1} when a larger time is cleaner), and its schedule is the
 * uniform grid between them. The model's velocity must be the derivative of the latent with
 * respect to that time.</p>
 *
 * <p>Because the update is an element-wise function of the time, the strategy also makes the
 * per-element step of chunk-wise sampling ({@link DiffusionSampler#sampleChunked}), integrating
 * each chunk by its own time increment; a chunk whose time does not change is left as it is.</p>
 *
 * @see SamplingStrategy
 * @see DiffusionSampler
 */
public class FlowMatchingEulerSamplingStrategy implements SamplingStrategy, CodeFeatures {

	/** The time at which the latent is pure noise. */
	private final double noiseTime;

	/** The time at which the latent is clean. */
	private final double cleanTime;

	/**
	 * Creates the strategy for the convention in which time runs from one (noise) to zero (clean).
	 */
	public FlowMatchingEulerSamplingStrategy() {
		this(1.0, 0.0);
	}

	/**
	 * Creates the strategy for the given time convention.
	 *
	 * @param noiseTime the time at which the latent is pure noise
	 * @param cleanTime the time at which the latent is clean
	 * @throws IllegalArgumentException if the two times are equal
	 */
	public FlowMatchingEulerSamplingStrategy(double noiseTime, double cleanTime) {
		if (noiseTime == cleanTime) {
			throw new IllegalArgumentException("The noise and clean times must differ");
		}

		this.noiseTime = noiseTime;
		this.cleanTime = cleanTime;
	}

	/**
	 * Returns the uniform grid of {@code numInferenceSteps + 1} times from the noise time to the
	 * clean time: the {@link DistributionShift#identity() unwarped} rectified-flow schedule, which
	 * runs from one to zero, mapped onto this strategy's time convention.
	 */
	@Override
	public double[] getTimesteps(int numSteps, int numInferenceSteps) {
		double[] timesteps = DistributionShift.identity().schedule(numInferenceSteps, 1.0, 0);
		for (int i = 0; i < timesteps.length; i++) {
			timesteps[i] = cleanTime + (noiseTime - cleanTime) * timesteps[i];
		}
		return timesteps;
	}

	/** The Euler step {@code x + v * (tPrev - t)}; the noise is not used. */
	@Override
	public CollectionProducer step(CollectionProducer x, CollectionProducer modelOutput,
								   CollectionProducer t, CollectionProducer tPrev, CollectionProducer noise) {
		return euler(x, modelOutput, t, tPrev);
	}

	/** The sample reached by following the velocity all the way to the clean time. */
	@Override
	public CollectionProducer cleanSample(CollectionProducer x, CollectionProducer modelOutput, CollectionProducer t) {
		return euler(x, modelOutput, t, c(cleanTime));
	}

	/**
	 * Follows the velocity from time {@code t} to time {@code target}: {@code x + v * (target - t)}.
	 * Both {@link #step} and {@link #cleanSample} are this move, so a subclass that redefines the
	 * step in terms of the clean sample does not route the clean sample back through its own step.
	 *
	 * @param x the latent at time {@code t}
	 * @param modelOutput the predicted velocity
	 * @param t the current time
	 * @param target the time to move to
	 * @return the latent at the target time
	 */
	private CollectionProducer euler(CollectionProducer x, CollectionProducer modelOutput,
									 CollectionProducer t, CollectionProducer target) {
		return x.add(modelOutput.multiply(target.subtract(t)));
	}

	/** Euler integration is deterministic. */
	@Override
	public boolean usesNoise() {
		return false;
	}

	/**
	 * Interpolates linearly between the clean sample (at the clean time) and the noise (at the
	 * noise time).
	 */
	@Override
	public CollectionProducer addNoise(CollectionProducer cleanSample, CollectionProducer t, CollectionProducer noise) {
		CollectionProducer noiseFraction = t.subtract(c(cleanTime)).divide(c(noiseTime - cleanTime));
		return cleanSample.multiply(c(1.0).subtract(noiseFraction)).add(noise.multiply(noiseFraction));
	}
}
