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

package org.almostrealism.studio.ml;

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.Tokenizer;
import org.almostrealism.ml.audio.AudioAttentionConditioner;
import org.almostrealism.ml.audio.AutoEncoder;
import org.almostrealism.ml.diffusion.DiffusionModel;

import java.util.function.UnaryOperator;

/**
 * Lightweight, CPU-only stub implementations of the ML audio collaborators that the
 * {@link org.almostrealism.studio.ml} composition classes depend on. These stubs let the
 * tests exercise the composition logic (shapes, scaling, lifecycle, validation) without
 * loading a trained model, native backend, or audio asset.
 *
 * <p>Each stub records whether its {@code destroy()} was invoked so lifecycle propagation
 * through the classes under test can be asserted.</p>
 */
final class AudioModelStubs {
	/** This class only provides nested stub types and is not instantiable. */
	private AudioModelStubs() { }

	/**
	 * An {@link AutoEncoder} whose {@code encode} and {@code decode} apply caller-supplied
	 * transforms (the identity by default) and whose rates and maximum duration are fixed at
	 * construction. Tracks whether it has been destroyed.
	 */
	static class StubAutoEncoder implements AutoEncoder {
		/** Audio sample rate reported by {@link #getSampleRate()}. */
		private final double sampleRate;

		/** Latent sample rate reported by {@link #getLatentSampleRate()}. */
		private final double latentSampleRate;

		/** Maximum duration reported by {@link #getMaximumDuration()}. */
		private final double maximumDuration;

		/** Transform applied by {@link #encode(Producer)}. */
		private final UnaryOperator<Producer<PackedCollection>> encodeFn;

		/** Transform applied by {@link #decode(Producer)}. */
		private final UnaryOperator<Producer<PackedCollection>> decodeFn;

		/** Whether {@link #destroy()} has been called. */
		private boolean destroyed;

		/**
		 * Creates a stub autoencoder with identity encode and decode transforms.
		 *
		 * @param sampleRate       the audio sample rate to report
		 * @param latentSampleRate the latent sample rate to report
		 * @param maximumDuration  the maximum duration to report
		 */
		StubAutoEncoder(double sampleRate, double latentSampleRate, double maximumDuration) {
			this(sampleRate, latentSampleRate, maximumDuration, UnaryOperator.identity(), UnaryOperator.identity());
		}

		/**
		 * Creates a stub autoencoder with the given rates and transforms.
		 *
		 * @param sampleRate       the audio sample rate to report
		 * @param latentSampleRate the latent sample rate to report
		 * @param maximumDuration  the maximum duration to report
		 * @param encodeFn         the transform applied by {@link #encode(Producer)}
		 * @param decodeFn         the transform applied by {@link #decode(Producer)}
		 */
		StubAutoEncoder(double sampleRate, double latentSampleRate, double maximumDuration,
						UnaryOperator<Producer<PackedCollection>> encodeFn,
						UnaryOperator<Producer<PackedCollection>> decodeFn) {
			this.sampleRate = sampleRate;
			this.latentSampleRate = latentSampleRate;
			this.maximumDuration = maximumDuration;
			this.encodeFn = encodeFn;
			this.decodeFn = decodeFn;
		}

		@Override
		public double getSampleRate() { return sampleRate; }

		@Override
		public double getLatentSampleRate() { return latentSampleRate; }

		@Override
		public double getMaximumDuration() { return maximumDuration; }

		@Override
		public Producer<PackedCollection> encode(Producer<PackedCollection> input) {
			return encodeFn.apply(input);
		}

		@Override
		public Producer<PackedCollection> decode(Producer<PackedCollection> latent) {
			return decodeFn.apply(latent);
		}

		/** Returns whether this stub has been destroyed. */
		boolean isDestroyed() { return destroyed; }

		@Override
		public void destroy() { destroyed = true; }
	}

	/**
	 * A {@link Tokenizer} that encodes text as the UTF-16 code points of its characters and
	 * decodes them back, with no model behind it.
	 */
	static class StubTokenizer implements Tokenizer {
		@Override
		public long[] encodeAsLong(String text) {
			long[] tokens = new long[text.length()];
			for (int i = 0; i < text.length(); i++) {
				tokens[i] = text.charAt(i);
			}
			return tokens;
		}

		@Override
		public String decodeAsLong(long[] tokens) {
			StringBuilder builder = new StringBuilder();
			for (long token : tokens) {
				builder.append((char) token);
			}
			return builder.toString();
		}
	}

	/**
	 * An {@link AudioAttentionConditioner} that is never invoked to run conditioners; it only
	 * records whether it has been destroyed.
	 */
	static class StubConditioner implements AudioAttentionConditioner {
		/** Whether {@link #destroy()} has been called. */
		private boolean destroyed;

		@Override
		public ConditionerOutput runConditioners(long[] tokenIds, double durationSeconds) {
			throw new UnsupportedOperationException();
		}

		/** Returns whether this stub has been destroyed. */
		boolean isDestroyed() { return destroyed; }

		@Override
		public void destroy() { destroyed = true; }
	}

	/**
	 * A {@link DiffusionModel} that is never invoked to run a forward pass; it only records
	 * whether it has been destroyed.
	 */
	static class StubDiffusionModel implements DiffusionModel {
		/** Whether {@link #destroy()} has been called. */
		private boolean destroyed;

		@Override
		public PackedCollection forward(PackedCollection x, PackedCollection t,
										PackedCollection crossAttnCond,
										PackedCollection globalCond) {
			throw new UnsupportedOperationException();
		}

		/** Returns whether this stub has been destroyed. */
		boolean isDestroyed() { return destroyed; }

		@Override
		public void destroy() { destroyed = true; }
	}
}
