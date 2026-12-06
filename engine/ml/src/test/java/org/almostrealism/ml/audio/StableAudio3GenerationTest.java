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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.tokenization.SentencePieceBPETokenizer;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.AllocationTestFeatures;
import org.junit.Test;

import java.util.Arrays;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Generation with the released Stable Audio 3 weights, end to end: the conditioner, the diffusion
 * transformer and the autoencoder's decoder, at the dimensions the released model was trained at.
 *
 * <p>This asks only whether the assembled pipeline produces sound — a clip of the requested length,
 * every sample finite and within the clamp, and carrying signal rather than silence. It is not a
 * numerical-parity test: a few ping-pong steps ({@code STEPS}) from a seeded latent do not reproduce another
 * implementation's samples, and the per-block parity tests are where agreement with the reference is
 * established. What this covers is the part those cannot: that the blocks compose, that the real
 * weight layout loads into them, and that the whole graph compiles and runs at released dimensions.</p>
 *
 * <p>One test drives the model with token ids, which carry no meaning and exercise no tokenizer, and
 * one drives it with prompt text through {@link SentencePieceBPETokenizer}. Neither asks what the
 * model made of the prompt; that it makes bounded audio of the right length is the subject.
 * A third generates several clips in a row on one model and checks that native memory returns
 * to the level the first clip left, and to the level construction left plus the weights the
 * generations moved to the device, as a client application generating clip after clip needs. A
 * fourth keeps the working memory allocated between clips, releases it explicitly, and checks
 * both that the memory is returned and that releasing it does not change what is generated. Two
 * more check that a seeded generation and a seeded encode produce bitwise-identical results
 * whether or not the compiled models share memory between layer outputs.</p>
 *
 * <p><b>Requires {@code AR_HARDWARE_MEMORY_SCALE=7}.</b> At the default device-memory ceiling
 * (~4GB) building the transformer's cross-attention throws
 * {@code HardwareException: Memory Max Reached}. The property is read before the environment
 * variable, so the test runner can supply it through its JVM arguments.</p>
 *
 * <p>Gated on all four released weight sets, each a directory of protobuf shards as written by
 * {@code extract_sa3_weights.py} ({@code --target dit|ae|conditioner}) and
 * {@code extract_t5gemma_weights.py}, and — for the text prompt — on the tokenizer exported by
 * {@code export_tokenizer.py}; system property first, then environment variable. The tests log a
 * skip and return when any is absent.</p>
 */
public class StableAudio3GenerationTest extends StableAudio3TestBase implements AllocationTestFeatures {

	/** Duration to generate, in seconds. Short, since the cost is per latent frame. */
	private static final double SECONDS = 2.0;

	/** Sampling steps. Fewer than the released default, to keep a first run affordable. */
	private static final int STEPS = 4;

	/** The prompt used for the text-driven generation. */
	private static final String PROMPT = "a warm analog synth pad with slow filter sweeps";

	/** Generations run after the first when checking that memory does not accumulate. */
	private static final int REPEATED_GENERATIONS = 4;

	/**
	 * How far, in bytes, memory may rise above the first generation's level before a later
	 * generation counts as having accumulated it: far below a single clip's working buffers.
	 */
	private static final long ALLOCATION_MARGIN = 64L * 1024 * 1024;

	/**
	 * How far, in bytes, memory may rise above the level construction left, once the weights a
	 * generation moved to the device are accounted for, before the model counts as holding
	 * working memory between generations. It covers the lookup tables the compiler stores for
	 * the compiled kernels (about 150 MB at {@link #SECONDS}, about 300 MB for a full-length
	 * clip). The activation buffers came to more than 3 GB at {@link #SECONDS} with one buffer
	 * per layer output; layer outputs now share memory, so the working memory a retaining model
	 * holds is checked directly, by what an explicit release returns.
	 */
	private static final long COMPILED_STATE_MARGIN = 256L * 1024 * 1024;

	/** How long a reading may take to settle after a clip is released, in milliseconds. */
	private static final long SETTLE_MILLIS = 5000;

	/**
	 * The released model generates a clip of the requested length, bounded and not silent, from
	 * token ids.
	 *
	 * @throws IOException if a weight directory cannot be read
	 */
	@Test(timeout = 2400000)
	public void generatesAudioFromTheReleasedWeights() throws IOException {
		withModel(model ->
				assertGeneratedAudio(model.generate(7, new long[]{5, 7, 9, 11}, SECONDS).evaluate()));
	}

	/**
	 * The released model generates a clip from prompt text, tokenized as the reference implementation
	 * tokenizes it. This is the path a caller actually uses: the tokenizer, the conditioner, the
	 * transformer and the decoder, driven by a sentence.
	 *
	 * @throws IOException if a weight directory or the exported tokenizer cannot be read
	 */
	@Test(timeout = 2400000)
	public void generatesAudioFromATextPrompt() throws IOException {
		File exported = firstFile(TOKENIZER_PATHS);

		requireLocalResource("exported T5Gemma tokenizer (tried " + Arrays.toString(TOKENIZER_PATHS) + ")",
				"AR_T5GEMMA_TOKENIZER", exported != null);

		SentencePieceBPETokenizer tokenizer = new SentencePieceBPETokenizer(exported.getPath());

		withModel(model -> {
			model.setTokenizer(tokenizer);
			log("generating from " + PROMPT);
			assertGeneratedAudio(model.generateFromText(7, PROMPT, SECONDS).evaluate());
		});
	}

	/**
	 * Several clips generated one after another on the same model, each released by the caller
	 * once evaluated, leave no more native memory allocated than the first did.
	 *
	 * <p>The generations follow what a client application does: a full clip evaluated from the
	 * returned producer, a clip of which only a subset is evaluated, and a clip diffused from a
	 * supplied start latent. Memory is read after each clip has been released, without asking for
	 * a garbage collection, because every buffer a generation allocates for its own use must be
	 * freed deterministically. The first generation is the baseline, since it is where the model
	 * moves its weights to the device and compiles its kernels; every later generation must
	 * return to that level, within {@link #ALLOCATION_MARGIN}. Every generation, the first
	 * included, must also return to the level construction left plus the bytes of weights now
	 * on the device, within {@link #COMPILED_STATE_MARGIN}: the working memory of the
	 * conditioner, the transformer and the decoder is released when each generation completes,
	 * so nothing but parameters and compiled state may remain.</p>
	 *
	 * @throws IOException if a weight directory cannot be read
	 */
	@Test(timeout = 2400000)
	public void repeatedGenerationsDoNotAccumulateDeviceMemory() throws IOException {
		withModel((model, weights) -> {
			long constructed = allocatedMemory();
			log("allocatedAfterConstruction=" + constructed);

			long[] prompt = {5, 7, 9, 11};
			PackedCollection startLatent = new PackedCollection(
					shape(1, model.getLatentDim(), model.getLatentLength()))
					.randnFill(new Random(3));

			try {
				model.generate(7, prompt, SECONDS).evaluate().destroy();
				long baseline = allocatedMemory();
				log("allocatedAfterFirstGeneration=" + baseline);
				assertReturnedToConstructedLevel("the first generation", constructed, weights);

				for (int i = 1; i <= REPEATED_GENERATIONS; i++) {
					PackedCollection audio;
					if (i % 3 == 1) {
						audio = model.generate(7 + i, prompt, SECONDS)
								.subset(shape(2, StableAudio3.SAMPLE_RATE / 2), 0, 0).evaluate();
					} else if (i % 3 == 2) {
						audio = model.generateFrom(7 + i, prompt, SECONDS, 0.5, startLatent).evaluate();
					} else {
						audio = model.generate(7 + i, prompt, SECONDS).evaluate();
					}

					audio.destroy();

					long allocated = settledAllocatedMemory(baseline + ALLOCATION_MARGIN, SETTLE_MILLIS);
					log("generation=" + i + " allocated=" + allocated);
					assertTrue("generation " + i + " left " + (allocated - baseline) +
									" more bytes allocated than the first: " + describeAllocatedMemory(5),
							allocated <= baseline + ALLOCATION_MARGIN);
					assertReturnedToConstructedLevel("generation " + i, constructed, weights);
				}
			} finally {
				startLatent.destroy();
			}
		});
	}

	/**
	 * A model asked to keep its working memory between generations holds it until
	 * {@link StableAudio3#releaseWorkingMemory()} is called, which returns memory to the level
	 * construction left plus the weights on the device, without destroying the model: the clip
	 * generated afterwards, which allocates the working memory again, is identical to the one
	 * generated with it kept.
	 *
	 * @throws IOException if a weight directory cannot be read
	 */
	@Test(timeout = 2400000)
	public void releasingWorkingMemoryKeepsTheModelUsable() throws IOException {
		withModel((model, weights) -> {
			long constructed = allocatedMemory();
			long[] prompt = {5, 7, 9, 11};

			model.setRetainWorkingMemory(true);
			PackedCollection retained = model.generate(7, prompt, SECONDS).evaluate();

			try {
				int retainedLength = retained.getMemLength();
				double[] retainedValues = new double[retainedLength];
				for (int i = 0; i < retainedLength; i++) {
					retainedValues[i] = retained.toDouble(i);
				}

				long held = allocatedMemory();
				long resident = constructed + allocatedMemoryOf(allWeights(weights));
				log("allocatedWithWorkingMemory=" + held + " residentLevel=" + resident);

				model.releaseWorkingMemory();
				long afterRelease = settledAllocatedMemory(held - ALLOCATION_MARGIN, SETTLE_MILLIS);
				log("allocatedAfterRelease=" + afterRelease + " workingMemory=" + (held - afterRelease));
				assertTrue("releasing the working memory a model retained returned only " +
								(held - afterRelease) + " bytes: " + describeAllocatedMemory(5),
						held - afterRelease >= ALLOCATION_MARGIN);
				assertReturnedToConstructedLevel("an explicit release", constructed, weights);

				model.setRetainWorkingMemory(false);
				PackedCollection released = model.generate(7, prompt, SECONDS).evaluate();

				try {
					assertEquals(retainedLength, released.getMemLength());
					for (int i = 0; i < retainedLength; i++) {
						assertEquals("sample " + i, retainedValues[i], released.toDouble(i), 0.0);
					}
				} finally {
					released.destroy();
				}

				assertReturnedToConstructedLevel("a generation after an explicit release", constructed, weights);
			} finally {
				retained.destroy();
			}
		});
	}

	/**
	 * Asserts that memory has returned to the level construction left, plus the bytes of the
	 * weights now on the device, within {@link #COMPILED_STATE_MARGIN}.
	 *
	 * @param when        what the reading follows, for the failure message
	 * @param constructed the reading taken when construction completed
	 * @param weights     the weight sets the model was built from
	 */
	protected void assertReturnedToConstructedLevel(String when, long constructed, List<StateDictionary> weights) {
		long resident = allocatedMemoryOf(allWeights(weights));
		long limit = constructed + resident + COMPILED_STATE_MARGIN;
		long allocated = settledAllocatedMemory(limit, SETTLE_MILLIS);
		log("after=" + when + " allocated=" + allocated + " constructed=" + constructed +
				" residentWeights=" + resident);
		assertTrue(when + " left " + (allocated - constructed - resident) +
						" bytes allocated beyond construction and the resident weights: " +
						describeAllocatedMemory(5),
				allocated <= limit);
	}

	/**
	 * Every weight tensor of the given sets.
	 *
	 * @param weights the weight sets
	 * @return their tensors
	 */
	protected List<PackedCollection> allWeights(List<StateDictionary> weights) {
		return weights.stream().flatMap(w -> w.getAllWeights().values().stream()).toList();
	}

	/**
	 * Builds the released model for {@link #SECONDS}, with {@link #STEPS} sampling steps, and runs
	 * {@code body} against it, logging a skip and returning when any weight set is absent.
	 *
	 * @param body what to do with the model
	 * @throws IOException if a weight directory cannot be read
	 */
	protected void withModel(Consumer<StableAudio3> body) throws IOException {
		withModel((model, weights) -> body.accept(model));
	}

	/**
	 * Builds the released model as {@link #withModel(Consumer)} does and runs {@code body}
	 * against it and every weight set it was built from.
	 *
	 * @param body what to do with the model and its weight sets
	 * @throws IOException if a weight directory cannot be read
	 */
	protected void withModel(BiConsumer<StableAudio3, List<StateDictionary>> body) throws IOException {
		withModelAndWeights(SECONDS, (model, weights) -> body.accept(model.setSteps(STEPS), weights));
	}

	/**
	 * A seeded generation produces exactly the same samples whether or not the compiled models
	 * share memory between layer outputs: the kernels are the same and every output is read
	 * before the layer that shares its memory writes, so the results must be bitwise identical.
	 * Every graph of the generator is involved: the prompt encoder, the transformer and the
	 * decoder.
	 *
	 * @throws IOException if a weight directory cannot be read
	 */
	@Test(timeout = 2400000)
	public void generationIsIdenticalWithLayerBufferReuse() throws IOException {
		double[] off = generateWithLayerBufferReuse(false);
		if (off == null) return;

		double[] on = generateWithLayerBufferReuse(true);
		assertEquals(off.length, on.length);
		for (int i = 0; i < off.length; i++) {
			assertEquals("sample " + i, off[i], on[i], 0.0);
		}
	}

	/**
	 * The autoencoder's encoder, compiled for inference the way a client compiles it for
	 * blending, produces exactly the same latent from a seeded clip whether or not its layer
	 * outputs share memory.
	 *
	 * @throws IOException if a weight directory cannot be read
	 */
	@Test(timeout = 2400000)
	public void encoderIsIdenticalWithLayerBufferReuse() throws IOException {
		withModel(SECONDS, (model, autoencoderWeights) -> {
			PackedCollection clip = null;
			try {
				Block block = SAMEAutoEncoder.small(autoencoderWeights).encoder(1, model.getAudioLength());
				clip = new PackedCollection(block.getInputShape()).randnFill(new Random(13));

				double[] off = encodeWithLayerBufferReuse(block, false, clip);
				double[] on = encodeWithLayerBufferReuse(
						SAMEAutoEncoder.small(autoencoderWeights).encoder(1, model.getAudioLength()), true, clip);

				assertEquals(off.length, on.length);
				for (int i = 0; i < off.length; i++) {
					assertEquals("latent " + i, off[i], on[i], 0.0);
				}
			} finally {
				if (clip != null) clip.destroy();
			}
		});
	}

	/**
	 * Compiles an encoder block for inference with memory sharing on or off, and with the
	 * verification of the assignment on, and encodes the clip.
	 *
	 * @param block the encoder block
	 * @param reuse whether layer outputs share memory
	 * @param clip  the audio to encode
	 * @return the latent
	 */
	private double[] encodeWithLayerBufferReuse(Block block, boolean reuse, PackedCollection clip) {
		boolean enabled = CompiledModel.enableMemorySharing;
		boolean verify = CompiledModel.enableMemorySharingVerification;
		CompiledModel encoder = null;

		try {
			CompiledModel.enableMemorySharing = reuse;
			CompiledModel.enableMemorySharingVerification = true;
			Model model = new Model(block.getInputShape());
			model.add(block);
			encoder = model.compile(false);
			assertEquals(reuse, encoder.getMemorySharingRegime() != null);
			return encoder.forward(clip).toArray();
		} finally {
			CompiledModel.enableMemorySharing = enabled;
			CompiledModel.enableMemorySharingVerification = verify;
			if (encoder != null) encoder.destroy();
		}
	}

	/**
	 * Generates a seeded clip from token ids with memory sharing on or off, and with the
	 * verification of the layer output assignment on.
	 *
	 * @param reuse whether compiled models share memory between layer outputs
	 * @return the samples, or {@code null} if the weights are absent
	 * @throws IOException if a weight directory cannot be read
	 */
	private double[] generateWithLayerBufferReuse(boolean reuse) throws IOException {
		boolean enabled = CompiledModel.enableMemorySharing;
		boolean verify = CompiledModel.enableMemorySharingVerification;
		AtomicReference<double[]> result = new AtomicReference<>();

		try {
			CompiledModel.enableMemorySharing = reuse;
			CompiledModel.enableMemorySharingVerification = true;
			withModel(model -> {
				PackedCollection audio = model.generate(7, new long[]{5, 7, 9, 11}, SECONDS).evaluate();
				try {
					result.set(audio.toArray());
				} finally {
					audio.destroy();
				}
			});
		} finally {
			CompiledModel.enableMemorySharing = enabled;
			CompiledModel.enableMemorySharingVerification = verify;
		}

		return result.get();
	}

	/**
	 * Asserts that generated audio has the requested length, is finite, stays within the clamp and
	 * is not silent, then releases it.
	 *
	 * @param audio the generated audio
	 */
	protected void assertGeneratedAudio(PackedCollection audio) {
		try {
			int samples = (int) (SECONDS * StableAudio3.SAMPLE_RATE);
			assertEquals(2, audio.getShape().getDimensions());
			assertEquals(samples, audio.getShape().length(1));

			double peak = 0;
			double energy = 0;
			int count = audio.getShape().getTotalSize();

			for (int i = 0; i < count; i++) {
				double value = audio.toDouble(i);
				assertTrue("sample " + i + " is " + value, Double.isFinite(value));
				assertTrue("sample " + i + " outside the clamp: " + value, Math.abs(value) <= 1.0);
				peak = Math.max(peak, Math.abs(value));
				energy += value * value;
			}

			double rms = Math.sqrt(energy / count);
			log(String.format("generated %d channels x %d samples, peak=%.6f rms=%.6f",
					audio.getShape().length(0), audio.getShape().length(1), peak, rms));

			assertTrue("the decoder produced silence (peak " + peak + ")", peak > 1e-4);
		} finally {
			audio.destroy();
		}
	}
}
