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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.Random;
import java.util.function.DoubleConsumer;

/**
 * Diffusion sampler that owns the sampling (inference) loop.
 *
 * <p>This class is the single authoritative implementation of the diffusion
 * sampling loop. All diffusion generators should delegate to this class rather
 * than implementing their own loops.
 *
 * <p><b>YOU DO NOT OWN THE SAMPLING LOOP.</b> If you find yourself writing
 * a for-loop that iterates through diffusion timesteps, you are doing it wrong.
 * Use this class instead.
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Create sampler with model
 * DiffusionSampler sampler = new DiffusionSampler(
 *     diffusionModel,
 *     new PingPongSamplingStrategy(),
 *     numSteps,
 *     latentShape
 * );
 *
 * // Sample from noise with conditioning
 * PackedCollection latent = sampler.sample(seed, crossAttnCond, globalCond);
 *
 * // Sample from existing latent (img2img style)
 * PackedCollection latent = sampler.sampleFrom(startLatent, strength, seed, crossAttnCond, globalCond);
 * }</pre>
 *
 * @see SamplingStrategy
 * @see org.almostrealism.ml.audio.PingPongSamplingStrategy
 * @see DDIMSamplingStrategy
 * @see DiffusionModel
 * @author Michael Murray
 */
public class DiffusionSampler implements CodeFeatures {

	/** Diffusion model used to compute noise predictions during the sampling loop. */
	private final DiffusionModel model;

	/** Sampling strategy (e.g., DDIM or ping-pong) that determines each denoising step. */
	private final SamplingStrategy strategy;

	/** Total number of diffusion training timesteps the scheduler was trained with. */
	private final int numSteps;

	/** Shape of the latent tensor that is iteratively denoised. */
	private final TraversalPolicy latentShape;

	/** Total number of elements in the latent tensor; cached for noise generation. */
	private final int latentSize;

	/** Number of inference steps to actually run (may be less than {@link #numSteps}). */
	private int numInferenceSteps;

	/** Optional callback invoked with progress fraction (0.0–1.0) after each step. */
	private DoubleConsumer progressCallback;

	/** Whether to log per-step progress and NaN diagnostics. */
	private boolean verbose = true;

	/** Classifier-free guidance applied to every model prediction; null when disabled. */
	private ClassifierFreeGuidance guidance;

	/** Cross-attention conditioning for the unconditional prediction used by guidance. */
	private PackedCollection negativeCrossAttnCond;

	/** Global conditioning for the unconditional prediction used by guidance. */
	private PackedCollection negativeGlobalCond;

	/**
	 * Creates a diffusion sampler.
	 *
	 * @param model The diffusion model
	 * @param strategy Sampling strategy (DDIM, ping-pong, etc.)
	 * @param numSteps Total number of diffusion steps
	 * @param latentShape Shape of the latent tensor
	 */
	public DiffusionSampler(DiffusionModel model, SamplingStrategy strategy,
							int numSteps, TraversalPolicy latentShape) {
		this.model = model;
		this.strategy = strategy;
		this.numSteps = numSteps;
		this.latentShape = latentShape;
		this.latentSize = latentShape.getTotalSize();
		this.numInferenceSteps = numSteps;
	}

	/**
	 * Sets the number of inference steps.
	 *
	 * @param steps Number of steps (fewer = faster, more = higher quality)
	 * @return This sampler for chaining
	 */
	public DiffusionSampler setNumInferenceSteps(int steps) {
		this.numInferenceSteps = steps;
		return this;
	}

	/**
	 * Sets a progress callback that receives values from 0.0 to 1.0.
	 *
	 * @param callback Progress callback
	 * @return This sampler for chaining
	 */
	public DiffusionSampler setProgressCallback(DoubleConsumer callback) {
		this.progressCallback = callback;
		return this;
	}

	/**
	 * Sets verbose logging.
	 *
	 * @param verbose Whether to log progress
	 * @return This sampler for chaining
	 */
	public DiffusionSampler setVerbose(boolean verbose) {
		this.verbose = verbose;
		return this;
	}

	/**
	 * Enables classifier-free guidance. Every sampling step then runs the model twice, once
	 * with the conditioning passed to {@link #sample} or {@link #sampleFrom} and once with the
	 * negative conditioning given here, and combines the two predictions with the guidance.
	 *
	 * <p>The negative conditioning is whatever the conditioner produces for the negative (or
	 * empty) prompt; it is not a zero tensor. Either negative input may be null when the model
	 * does not take that input.</p>
	 *
	 * @param guidance the guidance to apply, or null to disable guidance
	 * @param negativeCrossAttnCond cross-attention conditioning for the unconditional prediction
	 * @param negativeGlobalCond global conditioning for the unconditional prediction
	 * @return This sampler for chaining
	 */
	public DiffusionSampler setGuidance(ClassifierFreeGuidance guidance,
										PackedCollection negativeCrossAttnCond,
										PackedCollection negativeGlobalCond) {
		this.guidance = guidance;
		this.negativeCrossAttnCond = negativeCrossAttnCond;
		this.negativeGlobalCond = negativeGlobalCond;
		return this;
	}

	/**
	 * Returns the number of inference steps.
	 *
	 * @return Number of inference steps
	 */
	public int getNumInferenceSteps() {
		return numInferenceSteps;
	}

	/**
	 * Samples a latent from pure noise.
	 *
	 * @param seed Random seed
	 * @param crossAttnCond Cross-attention conditioning (e.g., text embeddings)
	 * @param globalCond Global conditioning (e.g., timing, style)
	 * @return Generated latent
	 */
	public PackedCollection sample(long seed, PackedCollection crossAttnCond,
								   PackedCollection globalCond) {
		Random random = new Random(seed);
		int[] shapeArray = latentShape.extent();
		PackedCollection x = strategy.sampleInitialNoise(shapeArray, random);

		return runSamplingLoop(x, new ScalarTimes(), 0, random, crossAttnCond, globalCond);
	}

	/**
	 * Samples a latent from pure noise with a time per chunk of the latent: the chunk-wise
	 * schedule of autoregressive diffusion, in which consecutive chunks of a sequence are
	 * denoised concurrently at different noise levels.
	 *
	 * <p>The latent's sequence axis (its final axis) is cut into {@code chunks} equal chunks.
	 * {@code chunkTimes} has the shape {@code (steps + 1, chunks)}: row {@code s} holds the time
	 * of each chunk at step boundary {@code s}, and step {@code s} takes chunk {@code c} from
	 * {@code chunkTimes[s, c]} to {@code chunkTimes[s + 1, c]}. A chunk whose time does not change
	 * over a step (one that has not yet entered the window, or one already finished) is left
	 * unchanged by a deterministic strategy, so a staggered window of chunks is expressed by the
	 * times alone. The model receives a {@code (batch, chunks)} time tensor holding every chunk's
	 * time, and each step is made through {@link SamplingStrategy#step(PackedCollection,
	 * PackedCollection, CollectionProducer, CollectionProducer, PackedCollection)}, with every
	 * element of the latent given the time of its chunk.</p>
	 *
	 * <p>This generalizes {@link #sample}: a schedule of one chunk whose times are those of the
	 * strategy's scalar schedule follows the same trajectory. The times stay on the device
	 * throughout. Classifier-free guidance takes one time for the whole latent, so it cannot be
	 * combined with a time per chunk.</p>
	 *
	 * @param seed Random seed
	 * @param chunkTimes The time of every chunk at every step boundary, {@code (steps + 1, chunks)}
	 * @param crossAttnCond Cross-attention conditioning (e.g., text embeddings)
	 * @param globalCond Global conditioning (e.g., timing, style)
	 * @return Generated latent
	 * @throws IllegalArgumentException if {@code chunkTimes} is not two-dimensional with at least
	 *         two rows, or its chunk count does not divide the latent's sequence length
	 * @throws IllegalStateException if classifier-free guidance is active
	 */
	public PackedCollection sampleChunked(long seed, PackedCollection chunkTimes,
										  PackedCollection crossAttnCond, PackedCollection globalCond) {
		TraversalPolicy timesShape = chunkTimes.getShape();
		if (timesShape.getDimensions() != 2 || timesShape.length(0) < 2
				|| latentSequenceLength() % timesShape.length(1) != 0) {
			throw new IllegalArgumentException("Chunk times of shape " + timesShape + " need (steps + 1, chunks) "
					+ "with at least one step and a chunk count dividing the latent sequence length "
					+ latentSequenceLength());
		}

		if (guidance != null && guidance.isActive()) {
			throw new IllegalStateException("Classifier-free guidance needs one time for the whole latent");
		}

		Random random = new Random(seed);
		PackedCollection x = strategy.sampleInitialNoise(latentShape.extent(), random);
		return runSamplingLoop(x, new ChunkTimes(chunkTimes), 0, random, crossAttnCond, globalCond);
	}

	/**
	 * Samples starting from an existing latent (img2img style).
	 *
	 * @param startLatent The starting latent
	 * @param strength Strength parameter (0 = keep original, 1 = full generation)
	 * @param seed Random seed
	 * @param crossAttnCond Cross-attention conditioning (e.g., text embeddings)
	 * @param globalCond Global conditioning (e.g., timing, style)
	 * @return Generated latent
	 * @throws IllegalArgumentException if the start latent is not in the sampler's latent shape
	 *         (the model's latent input shape)
	 */
	public PackedCollection sampleFrom(PackedCollection startLatent, double strength,
									   long seed, PackedCollection crossAttnCond,
									   PackedCollection globalCond) {
		if (!(strength >= 0.0 && strength <= 1.0)) {
			throw new IllegalArgumentException("Strength must be between 0.0 and 1.0");
		}

		// Reject a start latent of any other shape rather than silently reshaping it:
		// a mismatch means the caller produced the wrong tensor.
		if (!startLatent.getShape().equalsIgnoreAxis(latentShape)) {
			throw new IllegalArgumentException("Start latent shape " + startLatent.getShape() +
					" does not match the expected latent shape " + latentShape);
		}

		// Special case: strength = 0.0 means no diffusion
		if (strength == 0.0) {
			if (verbose) log("Strength is 0.0 - returning input latent directly");
			return startLatent;
		}

		Random random = new Random(seed);
		double[] timesteps = strategy.getTimesteps(numSteps, numInferenceSteps, latentSequenceLength());

		// Calculate start step based on strength
		int startStep = (int) ((1.0 - strength) * numInferenceSteps);
		if (startStep >= numInferenceSteps) startStep = numInferenceSteps - 1;

		// Add noise to start latent at the target timestep
		double startT = timesteps[startStep];
		PackedCollection noise = sampleNoise(startLatent.getShape().extent(), random);
		// At the top of the schedule (t = 1) the start latent's coefficient is zero and the noise's
		// is one, so the computation can simplify to the noise itself and evaluate to that very
		// collection; it then becomes the loop's latent and must not be released here.
		PackedCollection x = null;
		try {
			x = strategy.addNoise(startLatent, startT, noise).evaluate();
		} finally {
			if (x == null || x.getRootDelegate() != noise.getRootDelegate()) noise.destroy();
		}

		if (verbose) {
			log("Starting diffusion from step " + startStep + "/" + numInferenceSteps +
					" (t=" + String.format("%.4f", startT) + ", strength=" + strength + ")");
		}

		// Advance random state to match what would have happened if we started from beginning
		advanceRandomState(random, startStep);

		return runSamplingLoop(x, new ScalarTimes(), startStep, random, crossAttnCond, globalCond);
	}

	/**
	 * The core sampling loop. This is THE loop - no other class should have one.
	 *
	 * <p>Noise is sampled on CPU (inherently CPU-bound), but all math operations
	 * use the Producer pattern and are evaluated on GPU.</p>
	 *
	 * <p>The timestep is supplied in the model's declared {@code (batchSize, 1)} shape
	 * rather than as a bare 1-D tensor, so the model receives exactly the rank it was
	 * compiled for. The embedding reads one timestep per batch element, and the whole
	 * batch advances through the schedule together, so every element of that tensor
	 * carries the current step — writing only the first would leave the rest of the
	 * batch denoising at a timestep of zero.</p>
	 *
	 * <p>Every step allocates fresh native buffers for the noise sample and the denoised
	 * latent, and {@link #predict} allocates a fresh guided prediction whenever guidance
	 * is active (the unguided model prediction is the model's own reused output buffer
	 * and must not be released here). Each is destroyed once superseded by the next
	 * step's result, and the timestep tensor is destroyed when the loop exits, so a
	 * generator that calls this repeatedly does not accumulate native allocations beyond
	 * the latent it ultimately returns. A step's noise and guided prediction are also
	 * tracked outside the loop body so that an exception from {@link #predict}, the NaN
	 * checks, {@link SamplingStrategy#step}, or the progress callback still releases
	 * them (and the latent then in flight) on the way out, rather than only on the
	 * normal path.</p>
	 *
	 * <p>The times of the run come from {@code times}: one scalar time per step for
	 * {@link #sample} and {@link #sampleFrom}, or a time per chunk for {@link #sampleChunked}.</p>
	 *
	 * @param times the times the run steps through
	 */
	private PackedCollection runSamplingLoop(PackedCollection x, StepTimes times, int startStep,
											 Random random, PackedCollection crossAttnCond,
											 PackedCollection globalCond) {
		int[] shapeArray = latentShape.extent();
		int endStep = times.steps();

		if (verbose) {
			log("Starting sampling with " + (endStep - startStep) + " steps");
		}

		long modelTotal = 0;
		long samplingTotal = 0;

		PackedCollection tTensor = new PackedCollection(times.timeShape(latentShape.length(0)));
		int totalSteps = endStep - startStep;
		boolean guided = guidance != null && guidance.isActive();

		PackedCollection currentNoise = null;
		PackedCollection currentModelOutput = null;
		boolean completed = false;

		try {
			for (int step = startStep; step < endStep; step++) {
				times.writeTime(tTensor, step);

				long start = System.currentTimeMillis();
				PackedCollection modelOutput = predict(x, tTensor, times, step, crossAttnCond, globalCond);
				currentModelOutput = guided ? modelOutput : null;
				modelTotal += System.currentTimeMillis() - start;

				checkNan(x, "input at step " + step);
				checkNan(modelOutput, "output at step " + step);

				PackedCollection noise = times.needsNoise(step) ? sampleNoise(shapeArray, random) : null;
				currentNoise = noise;

				start = System.currentTimeMillis();
				PackedCollection next = times.step(x, modelOutput, step, noise).evaluate();
				samplingTotal += System.currentTimeMillis() - start;

				x.destroy();
				if (noise != null) noise.destroy();
				currentNoise = null;
				if (guided) modelOutput.destroy();
				currentModelOutput = null;
				x = next;

				checkNan(x, "result at step " + step);

				if (progressCallback != null) {
					progressCallback.accept((double) (step - startStep + 1) / totalSteps);
				}

				if (verbose && (step - startStep + 1) % 10 == 0) {
					log(String.format("Step %d/%d", step - startStep + 1, totalSteps));
				}
			}

			completed = true;
		} finally {
			tTensor.destroy();
			times.destroy();
			if (currentNoise != null) currentNoise.destroy();
			if (currentModelOutput != null) currentModelOutput.destroy();
			if (!completed) x.destroy();
		}

		if (verbose) {
			log("Sampling completed - " + samplingTotal + "ms sampling, " + modelTotal + "ms model");
		}

		return x;
	}

	/**
	 * Runs the model for one step, applying classifier-free guidance when it is enabled.
	 *
	 * <p>The model may hand back the same output buffer on every call, so the conditional
	 * prediction is copied before the unconditional pass overwrites it. The guided prediction is
	 * evaluated here because the sampling step consumes it as data.</p>
	 *
	 * @param x the current noisy latent
	 * @param tTensor the timestep tensor supplied to the model
	 * @param times the times of the run, which give guidance the noise level of {@code x}
	 * @param step the index of the step being made
	 * @param crossAttnCond cross-attention conditioning
	 * @param globalCond global conditioning
	 * @return the model prediction for this step
	 */
	private PackedCollection predict(PackedCollection x, PackedCollection tTensor, StepTimes times, int step,
									 PackedCollection crossAttnCond, PackedCollection globalCond) {
		PackedCollection output = model.forward(x, tTensor, crossAttnCond, globalCond);
		if (guidance == null || !guidance.isActive()) {
			return output;
		}

		PackedCollection conditional = output.clone();
		try {
			PackedCollection unconditional = model.forward(x, tTensor, negativeCrossAttnCond, negativeGlobalCond);
			return guidance.guide(x, times.time(step), conditional, unconditional).evaluate();
		} finally {
			conditional.destroy();
		}
	}

	/**
	 * The times a sampling run steps through, and how each step is made from them. A run of
	 * {@link #steps()} steps has {@code steps() + 1} step boundaries; step {@code s} goes from
	 * boundary {@code s} to boundary {@code s + 1}. Each step begins with
	 * {@link #writeTime(PackedCollection, int)}, which makes it the current step, and the times
	 * are {@linkplain #destroy() released} when the run ends.
	 */
	private abstract static class StepTimes implements Destroyable {
		/**
		 * The number of steps in the run.
		 *
		 * @return the step count
		 */
		abstract int steps();

		/**
		 * The shape of the time tensor the model receives.
		 *
		 * @param batch the latent's batch size
		 * @return the time tensor's shape, with {@code batch} as its first axis
		 */
		abstract TraversalPolicy timeShape(int batch);

		/**
		 * Writes the times of step boundary {@code step} into the model's time tensor, and makes
		 * {@code step} the current step.
		 *
		 * @param tTensor the time tensor, of {@link #timeShape(int)}
		 * @param step the step boundary
		 */
		abstract void writeTime(PackedCollection tTensor, int step);

		/**
		 * The single time of the whole latent at a step boundary.
		 *
		 * @param step the step boundary
		 * @return the time
		 * @throws UnsupportedOperationException if the latent has no single time
		 */
		abstract double time(int step);

		/**
		 * Whether step {@code step} needs a fresh noise sample.
		 *
		 * @param step the step
		 * @return true if noise is to be sampled for the step
		 */
		abstract boolean needsNoise(int step);

		/**
		 * Makes step {@code step}, which is the current step, with the sampler's strategy.
		 *
		 * @param x the current latent
		 * @param modelOutput the model's prediction for the step
		 * @param step the step
		 * @param noise the noise sampled for the step, or null
		 * @return the latent after the step
		 */
		abstract CollectionProducer step(PackedCollection x, PackedCollection modelOutput, int step,
										 PackedCollection noise);
	}

	/**
	 * One time for the whole latent at each step, from the strategy's schedule for
	 * {@link #numInferenceSteps}; the times of {@link #sample} and {@link #sampleFrom}.
	 */
	private class ScalarTimes extends StepTimes {
		/** The strategy's schedule, one time per step boundary. */
		private final double[] timesteps =
				strategy.getTimesteps(numSteps, numInferenceSteps, latentSequenceLength());

		@Override
		int steps() { return numInferenceSteps; }

		@Override
		TraversalPolicy timeShape(int batch) { return new TraversalPolicy(batch, 1); }

		@Override
		void writeTime(PackedCollection tTensor, int step) {
			double t = time(step);
			tTensor.fill(t);
		}

		@Override
		double time(int step) { return timesteps[step]; }

		@Override
		boolean needsNoise(int step) { return timesteps[step + 1] > 0 && strategy.usesNoise(); }

		@Override
		CollectionProducer step(PackedCollection x, PackedCollection modelOutput, int step,
								PackedCollection noise) {
			return strategy.step(x, modelOutput, c(timesteps[step]), c(timesteps[step + 1]), noise);
		}
	}

	/**
	 * A time for each chunk of the latent's sequence axis at each step, held on the device as a
	 * {@code (steps + 1, chunks)} collection; the times of {@link #sampleChunked}.
	 *
	 * <p>The row of a step boundary is selected by a position held in a collection that every step
	 * reads, rather than by a view at an offset that differs from step to step, so the operations
	 * that read the times are the same on every step and their compiled kernels are reused.</p>
	 */
	private class ChunkTimes extends StepTimes {
		/** The time of every chunk at every step boundary, as one flat sequence of rows. */
		private final PackedCollection times;

		/** The number of chunks. */
		private final int chunks;

		/** The position in {@link #times} of the row of the current step boundary. */
		private final PackedCollection position;

		/**
		 * Creates the times of a chunk-wise run.
		 *
		 * @param times the time of every chunk at every step boundary, {@code (steps + 1, chunks)}
		 */
		ChunkTimes(PackedCollection times) {
			this.chunks = times.getShape().length(1);
			this.times = times.reshape(shape(times.getShape().getTotalSize()));
			this.position = new PackedCollection(1);
		}

		@Override
		int steps() { return times.getShape().getTotalSize() / chunks - 1; }

		@Override
		TraversalPolicy timeShape(int batch) { return new TraversalPolicy(batch, chunks); }

		@Override
		void writeTime(PackedCollection tTensor, int step) {
			position.fill(step * chunks);
			repeat(tTensor.getShape().length(0), boundary(cp(position))).reshape(tTensor.getShape())
					.into(tTensor).evaluate();
		}

		@Override
		double time(int step) {
			throw new UnsupportedOperationException("The chunks of the latent have no single time");
		}

		@Override
		boolean needsNoise(int step) { return strategy.usesNoise(); }

		@Override
		CollectionProducer step(PackedCollection x, PackedCollection modelOutput, int step,
								PackedCollection noise) {
			return strategy.step(x, modelOutput, elementTimes(cp(position)),
					elementTimes(cp(position).add(c(chunks))), noise);
		}

		/**
		 * Releases the position of the current step boundary; the times are the caller's.
		 */
		@Override
		public void destroy() {
			position.destroy();
		}

		/**
		 * The time of each chunk at the step boundary whose row starts at a position.
		 *
		 * @param row the position in {@link #times} of the first time of the row
		 * @return a producer of the {@code (chunks)} times
		 */
		private CollectionProducer boundary(CollectionProducer row) {
			return subset(shape(chunks), cp(times), row);
		}

		/**
		 * The time of each element of the latent at the step boundary whose row starts at a
		 * position: every element of chunk {@code c} of the sequence axis (the final axis) takes
		 * the time of that chunk.
		 *
		 * @param row the position in {@link #times} of the first time of the row
		 * @return a producer of the latent's shape
		 */
		private CollectionProducer elementTimes(CollectionProducer row) {
			int sequence = latentSequenceLength();
			CollectionProducer perChunk = repeat(sequence / chunks,
					traverse(1, boundary(row).reshape(shape(chunks, 1))));
			return repeat(latentSize / sequence, perChunk.reshape(shape(sequence))).reshape(latentShape);
		}
	}

	/**
	 * The sequence length of the sampler's latent, used to drive length-adaptive schedules.
	 *
	 * <p>The latent is channels-first, so its sequence length is the final axis.</p>
	 *
	 * @return the latent sequence length
	 */
	private int latentSequenceLength() {
		return latentShape.length(latentShape.getDimensions() - 1);
	}

	/**
	 * Samples Gaussian noise. This is inherently CPU-bound due to random number generation.
	 */
	private PackedCollection sampleNoise(int[] shape, Random random) {
		return new PackedCollection(shape).randnFill(random);
	}

	/**
	 * Advances the random state to simulate having run earlier steps.
	 * This ensures reproducibility when starting from a non-zero step.
	 */
	private void advanceRandomState(Random random, int startStep) {
		// Each step uses latentSize random values for noise
		for (int i = 0; i < startStep * latentSize; i++) {
			random.nextGaussian();
		}
	}

	/**
	 * Checks the given collection for NaN values and logs a warning if any are found.
	 * Only active when {@link #verbose} is {@code true}.
	 *
	 * @param x       Collection to check
	 * @param context Human-readable description for the warning message
	 */
	private void checkNan(PackedCollection x, String context) {
		if (verbose) {
			long nanCount = x.count(Double::isNaN);
			if (nanCount > 0) {
				warn(nanCount + " NaN values detected at " + context);
			}
		}
	}
}
