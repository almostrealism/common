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
import org.almostrealism.ml.tokenization.SentencePieceBPETokenizer;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestProperties;
import org.junit.Test;

import java.util.Arrays;
import java.io.File;
import java.io.IOException;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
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
 * to the level the first clip left, as a client application generating clip after clip needs,
 * and a fourth checks that destroying the model returns the memory it held. Two more check that a seeded generation and a seeded encode produce bitwise-identical results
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
	 * How far, in bytes, memory may remain above where it was before a model was built once it
	 * has been destroyed: the lookup tables the compiler keeps for the compiled kernels (about
	 * 150 MB at {@link #SECONDS}), which outlive any one model.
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
	 * return to that level, within {@link #ALLOCATION_MARGIN}.</p>
	 *
	 * @throws IOException if a weight directory cannot be read
	 */
	@Test(timeout = 2400000)
	public void repeatedGenerationsDoNotAccumulateDeviceMemory() throws IOException {
		withModel(model -> {
			long[] prompt = {5, 7, 9, 11};
			PackedCollection startLatent = new PackedCollection(
					shape(1, model.getLatentDim(), model.getLatentLength()))
					.randnFill(new Random(3));

			try {
				model.generate(7, prompt, SECONDS).evaluate().destroy();
				long baseline = allocatedMemory();
				log("allocatedAfterFirstGeneration=" + baseline);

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
				}
			} finally {
				startLatent.destroy();
			}
		});
	}

	/**
	 * Building a model, generating a clip with it and destroying it, together with the weights it
	 * was built from, returns native memory to where it was before the model was built, within
	 * {@link #COMPILED_STATE_MARGIN}.
	 *
	 * <p>Known issue: this does not hold yet. On Metal, about 580 MB remains after the model and
	 * its weights are destroyed. About 150 MB of that is the JVM-wide kernel lookup cache, which
	 * the margin allows for. The rest belongs to the transformer's and the decoder's
	 * {@link org.almostrealism.model.Model}s, chiefly the auxiliary input buffers
	 * {@code LayerRoutingFeatures.compose} creates, which no object owns yet. Nothing destroys
	 * those models either: {@link StableAudio3#destroy()} destroys only the compiled models, and it
	 * cannot simply destroy the {@code Model}s too, because {@code DefaultCellularLayer.destroy()}
	 * also destroys the weight collections a layer was built with, which belong to the caller's
	 * {@link org.almostrealism.ml.StateDictionary}. The memory is left behind once per model
	 * instance, not once per generation ({@link #repeatedGenerationsDoNotAccumulateDeviceMemory()}
	 * covers that). Fixing it requires the composed layer to create and own its auxiliary buffer,
	 * and layers to stop destroying weights they do not own.</p>
	 *
	 * @throws IOException if a weight directory cannot be read
	 */
	@Test(timeout = 2400000)
	@TestProperties(knownIssue = true)
	public void destroyingTheModelReturnsItsMemory() throws IOException {
		long before = allocatedMemory();
		log("allocatedBeforeConstruction=" + before);

		withModel(model -> model.generate(7, new long[]{5, 7, 9, 11}, SECONDS).evaluate().destroy());

		long destroyed = settledAllocatedMemory(before + COMPILED_STATE_MARGIN, SETTLE_MILLIS);
		log("allocatedAfterDestroy=" + destroyed);
		assertTrue("destroying the model left " + (destroyed - before) + " bytes allocated: " +
						describeAllocatedMemory(5),
				destroyed <= before + COMPILED_STATE_MARGIN);
	}

	/**
	 * Builds the released model for {@link #SECONDS}, with {@link #STEPS} sampling steps, and runs
	 * {@code body} against it, logging a skip and returning when any weight set is absent.
	 *
	 * @param body what to do with the model
	 * @throws IOException if a weight directory cannot be read
	 */
	protected void withModel(Consumer<StableAudio3> body) throws IOException {
		withModel(SECONDS, (model, autoencoderWeights) -> body.accept(model.setSteps(STEPS)));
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
	 * Continuation with the released weights keeps the source: a latent the model generated is
	 * continued from its middle with the kept half left entirely to the model, as the released
	 * pipeline leaves it, and the kept half of the decoded clip is closer to the decoded source than
	 * the generated half is. With {@link StableAudio3#setPreserveSource(boolean) source preservation}
	 * the kept frames are the source's, so the kept half is closer still.
	 *
	 * <p>Gated like the rest of this class. To run it:</p>
	 * <pre>
	 * AR_SA3_DIT_WEIGHTS=... AR_SA3_AE_WEIGHTS=... AR_SA3_CONDITIONER_WEIGHTS=... AR_T5GEMMA_WEIGHTS=... \
	 * AR_HARDWARE_MEMORY_SCALE=7 \
	 * mvn test -pl engine/ml -Dtest=StableAudio3GenerationTest#continuationKeepsTheSource
	 * </pre>
	 *
	 * @throws IOException if a weight directory cannot be read
	 */
	@Test(timeout = 2400000)
	public void continuationKeepsTheSource() throws IOException {
		withModel(model -> {
			long[] prompt = {5, 7, 9, 11};
			int half = (int) (SECONDS / 2 * StableAudio3.SAMPLE_RATE);
			PackedCollection source = model.sampleLatent(7, prompt, SECONDS, 1.0, null, null, null);
			try (PackedCollection decoded = model.generateFrom(7, prompt, SECONDS, 0.0, source).evaluate();
				 PackedCollection learned = model.setPreserveSource(false)
						 .continuation(11, prompt, SECONDS, source, SECONDS / 2).evaluate();
				 PackedCollection preserved = model.setPreserveSource(true)
						 .continuation(11, prompt, SECONDS, source, SECONDS / 2).evaluate()) {
				double[] reference = decoded.toArray();
				double[] keptLearned = relativeDifference(reference, learned.toArray(), half);
				double[] keptPreserved = relativeDifference(reference, preserved.toArray(), half);
				log(String.format("kept/generated relative difference: learned %.4f/%.4f, preserved %.4f/%.4f",
						keptLearned[0], keptLearned[1], keptPreserved[0], keptPreserved[1]));

				assertTrue("the kept half must be closer to the source than the generated half",
						keptLearned[0] < keptLearned[1]);
				assertTrue("preservation must keep the kept half at least as close",
						keptPreserved[0] <= keptLearned[0]);
			} finally {
				source.destroy();
			}
		});
	}

	/**
	 * The relative difference of two stereo clips over the samples before and from a split point
	 * of each channel: {@code ||a - b|| / ||a||} over each part.
	 *
	 * @param a     the reference clip, row by row
	 * @param b     the compared clip, row by row
	 * @param split the first sample of the second part
	 * @return the relative differences of the first and the second part
	 */
	private double[] relativeDifference(double[] a, double[] b, int split) {
		int length = a.length / 2;
		double[] difference = new double[2];
		double[] reference = new double[2];
		for (int i = 0; i < a.length; i++) {
			int part = i % length < split ? 0 : 1;
			difference[part] += (a[i] - b[i]) * (a[i] - b[i]);
			reference[part] += a[i] * a[i];
		}

		return new double[] {Math.sqrt(difference[0] / reference[0]), Math.sqrt(difference[1] / reference[1])};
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
