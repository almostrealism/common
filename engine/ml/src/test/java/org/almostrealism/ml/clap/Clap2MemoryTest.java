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

package org.almostrealism.ml.clap;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.Console;
import org.almostrealism.io.OutputFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The native memory a CLAP2 tagging model holds as a client application uses it: built once over
 * the extracted weights with a tokenizer, kept, and asked to score clip after clip of varying
 * length against one fixed vocabulary of a few dozen captions.
 *
 * <p>Readings are the bytes the configured memory providers have allocated
 * ({@link AllocationTestFeatures}), taken without requesting a garbage collection, and are logged
 * with their allocation sites (recorded when {@code AR_HARDWARE_ALLOCATION_TRACE_FRAMES} is set)
 * after construction, after the first score, after further scores and after the model is
 * destroyed.</p>
 *
 * <p>The weights and the rank file are the local resources the other real-weight CLAP2 tests read,
 * located through the {@code AR_CLAP2_WEIGHTS} and {@code AR_CLAP2_TOKENIZER} system properties (or
 * environment variables of the same names), and reported by {@link #requireLocalResource} as those
 * tests report them. The readings are written to {@code results/clap2_memory.out}.</p>
 */
public class Clap2MemoryTest extends TestSuiteBase implements AllocationTestFeatures {

	/** The extracted CLAP2 weights. */
	private static final String WEIGHTS = System.getProperty("AR_CLAP2_WEIGHTS", System.getenv("AR_CLAP2_WEIGHTS"));

	/** The exported {@code r50k_base} rank file. */
	private static final String TOKENIZER = System.getProperty("AR_CLAP2_TOKENIZER", System.getenv("AR_CLAP2_TOKENIZER"));

	/** The token positions the text tower is compiled for, as a client application loads it. */
	private static final int TEXT_LENGTH = 64;

	/** The length of the first clip scored, in seconds. */
	private static final double FIRST_SECONDS = 5.0;

	/**
	 * The lengths of the clips scored after the first, in seconds: shorter than the window, equal
	 * to it, and longer than it (embedded as several windows).
	 */
	private static final double[] CLIP_SECONDS = {3.0, 10.0, 0.5, 23.0, 7.25, 1.0, 5.0, 5.0};

	/** The length of the longest clip scored, in seconds. */
	private static final double LONGEST_SECONDS = 23.0;

	/** How many different offsets of the noise clips start at. */
	private static final int SEEDS = 16;

	/** The samples between two consecutive clip offsets. */
	private static final int SEED_STRIDE = 977;

	/**
	 * How far, in bytes, memory may rise above the first score's level before a later score
	 * counts as having accumulated it: below what a single forward pass of the audio tower
	 * allocates for its arguments, so that even one such allocation kept per score is caught
	 * within a few scores.
	 */
	private static final long ALLOCATION_MARGIN = 4L * 1024 * 1024;

	/**
	 * How far, in bytes, memory may rise above the level construction left, once the weights a
	 * score moved to the device and the tag embeddings are accounted for, before the model counts
	 * as holding working memory between scores. It covers the state of the compiled kernels (the
	 * lookup tables the compiler stores for them and the constant arguments they read) and is far
	 * below the activation buffers of the towers.
	 */
	private static final long COMPILED_STATE_MARGIN = 256L * 1024 * 1024;

	/**
	 * The fewest bytes that releasing the working memory of a model that retained it must
	 * return. Layer outputs share memory under a
	 * {@link org.almostrealism.hardware.mem.MemorySharingRegime}, so this is the shared blocks
	 * of both towers (about 20 MB with small-v2) plus the records that keep memory of their own,
	 * about 110 MB in all, rather than one buffer per layer as before sharing (over 1 GB).
	 */
	private static final long WORKING_MEMORY = 64L * 1024 * 1024;

	/** How long a reading may take to settle after a score is released, in milliseconds. */
	private static final long SETTLE_MILLIS = 5000;

	/** How many allocation sites a logged description lists. */
	private static final int SITES = 8;

	/** The results-file listener of the current test, or null. */
	private Consumer<String> results;

	/** Detaches the results-file listener of the test that just ran. */
	@After
	public void detachResults() {
		if (results != null) {
			Console.root().removeListener(results);
			results = null;
		}
	}

	/**
	 * Requires the weights and the rank file, and directs the log to a results file.
	 */
	private void prepare() {
		requireLocalResource("CLAP2 weights", "AR_CLAP2_WEIGHTS", WEIGHTS != null && new File(WEIGHTS).isDirectory());
		requireLocalResource("CLAP2 rank file", "AR_CLAP2_TOKENIZER", TOKENIZER != null && new File(TOKENIZER).isFile());
		new File("results").mkdirs();
		results = OutputFeatures.fileOutput("results/clap2_memory.out");
		Console.root().addListener(results);
	}

	/**
	 * Builds the model a client application builds: over weights it loads itself, with a tokenizer,
	 * the text length it uses and the default window.
	 *
	 * @param weights the weights
	 * @return the model, which the caller destroys
	 * @throws IOException if the rank file cannot be read
	 */
	private Clap2 model(StateDictionary weights) throws IOException {
		return new Clap2(weights, new Clap2Tokenizer(Path.of(TOKENIZER)), TEXT_LENGTH,
				Clap2Config.DEFAULT_WINDOW_SECONDS * Clap2Config.SAMPLE_RATE);
	}

	/**
	 * The fixed vocabulary of a few dozen captions a client application scores every clip against.
	 *
	 * @return the vocabulary
	 */
	private TagVocabulary vocabulary() {
		String[] sounds = {"kick drum", "snare drum", "hi-hat", "cymbal crash", "tom fill", "clap",
				"bass line", "sub bass", "synth pad", "synth lead", "arpeggio", "piano chord",
				"electric piano", "organ", "acoustic guitar", "electric guitar", "string section",
				"brass stab", "flute melody", "vocal chop", "spoken word", "choir", "noise sweep",
				"riser", "impact", "foley", "field recording", "vinyl crackle", "drum loop",
				"percussion loop", "ambient texture", "bell"};
		List<String> tags = new ArrayList<>();
		for (String sound : sounds) tags.add("the sound of a " + sound);
		return TagVocabulary.of(tags);
	}

	/**
	 * Computes the noise every clip is cut from: hash noise in {@code [-0.5, 0.5)}, long enough for
	 * the longest clip at any of {@link #SEEDS} offsets. It is computed once, before the model is
	 * built, so that scoring a clip allocates nothing for the clip itself.
	 *
	 * @return the noise, which the caller destroys
	 */
	private PackedCollection noise() {
		int samples = (int) (LONGEST_SECONDS * Clap2Config.SAMPLE_RATE) + SEEDS * SEED_STRIDE;
		CollectionProducer hash = sin(integers(0, samples).multiply(c(12.9898))).multiply(c(43758.5453));
		return hash.subtract(floor(hash)).subtract(c(0.5)).evaluate();
	}

	/**
	 * A clip of noise of the given length at {@link Clap2Config#SAMPLE_RATE}: a view of
	 * {@link #noise} starting at an offset chosen by the seed, which is not to be destroyed.
	 *
	 * @param noise   the noise
	 * @param seconds the length
	 * @param seed    which of {@link #SEEDS} offsets the clip starts at
	 * @return the clip
	 */
	private PackedCollection clip(PackedCollection noise, double seconds, long seed) {
		return noise.range(shape((int) (seconds * Clap2Config.SAMPLE_RATE)), (int) (seed % SEEDS) * SEED_STRIDE);
	}

	/**
	 * Scores a clip through {@link Clap2#score}, evaluating the producer it returns as a client
	 * application did before {@link Clap2#scores} existed, and releases the scores and the clip.
	 *
	 * @param model      the model
	 * @param noise      the noise the clip is cut from
	 * @param seconds    the clip's length
	 * @param seed       which offset of the noise the clip starts at
	 * @param vocabulary the vocabulary
	 */
	private void scoreThroughProducer(Clap2 model, PackedCollection noise, double seconds, long seed,
									  TagVocabulary vocabulary) {
		try (PackedCollection scores = model.score(clip(noise, seconds, seed), vocabulary).get().evaluate()) {
			assertEquals(vocabulary.size(), scores.getShape().getTotalSize());
		}
	}

	/**
	 * Scores a clip through {@link Clap2#scores} and returns a copy of the scores.
	 *
	 * @param model      the model
	 * @param noise      the noise the clip is cut from
	 * @param seconds    the clip's length
	 * @param seed       which offset of the noise the clip starts at
	 * @param vocabulary the vocabulary
	 * @return the scores
	 */
	private double[] scores(Clap2 model, PackedCollection noise, double seconds, long seed,
							TagVocabulary vocabulary) {
		PackedCollection scores = model.scores(clip(noise, seconds, seed), vocabulary);
		assertEquals(vocabulary.size(), scores.getShape().getTotalSize());
		return scores.toArray(0, vocabulary.size());
	}

	/**
	 * The bytes a model holds that are neither working memory nor compiled state: its weights
	 * that are on the device and the tag embeddings of the vocabulary.
	 *
	 * @param model      the model
	 * @param weights    its weights
	 * @param vocabulary the vocabulary it has embedded
	 * @return the bytes
	 */
	private long resident(Clap2 model, StateDictionary weights, TagVocabulary vocabulary) {
		return allocatedMemoryOf(weights.getAllWeights().values())
				+ allocatedMemoryOf(List.of(model.embed(vocabulary)));
	}

	/**
	 * Logs a settled reading and where it is allocated.
	 *
	 * @param label what the reading follows
	 * @param limit the reading that ends the wait for releases early
	 * @return the reading
	 */
	private long reading(String label, long limit) {
		long allocated = settledAllocatedMemory(limit, SETTLE_MILLIS);
		log(label + "=" + allocated);
		log(describeAllocatedMemory(SITES));
		return allocated;
	}

	/**
	 * Asserts that memory has returned to the level construction left, plus the weights on the
	 * device and the tag embeddings, within {@link #COMPILED_STATE_MARGIN}: no working memory of
	 * either tower is held.
	 *
	 * @param when        what the reading follows, for the failure message
	 * @param constructed the reading taken when construction completed
	 * @param resident    the bytes of weights on the device and tag embeddings
	 */
	private void assertReturnedToConstructedLevel(String when, long constructed, long resident) {
		long limit = constructed + resident + COMPILED_STATE_MARGIN;
		long allocated = settledAllocatedMemory(limit, SETTLE_MILLIS);
		log("after=" + when + " allocated=" + allocated + " constructed=" + constructed + " resident=" + resident);
		assertTrue(when + " left " + (allocated - constructed - resident) +
						" bytes allocated beyond construction, the weights and the tag embeddings: " +
						describeAllocatedMemory(SITES),
				allocated <= limit);
	}

	/**
	 * Clips scored one after another on one model, through both {@link Clap2#scores} and the
	 * producer {@link Clap2#score} returns, leave no more memory allocated than the first score
	 * did, within {@link #ALLOCATION_MARGIN}, and every score returns memory to the level
	 * construction left plus the weights on the device and the tag embeddings, within
	 * {@link #COMPILED_STATE_MARGIN}: the towers' working memory is released as each score
	 * completes. Destroying the model returns memory to within that margin of where it started.
	 *
	 * @throws IOException if a resource cannot be read
	 */
	@Test(timeout = 2400000)
	public void repeatedScoresDoNotAccumulateDeviceMemory() throws IOException {
		prepare();
		TagVocabulary vocabulary = vocabulary();
		PackedCollection noise = noise();
		long start = reading("allocatedBeforeConstruction", 0);

		StateDictionary weights = new StateDictionary(WEIGHTS);
		Clap2 model = model(weights);
		try {
			long constructed = reading("allocatedAfterConstruction", 0);

			long t0 = System.currentTimeMillis();
			scores(model, noise, FIRST_SECONDS, 1, vocabulary);
			log("firstScoreMillis=" + (System.currentTimeMillis() - t0));
			long resident = resident(model, weights, vocabulary);
			long baseline = reading("allocatedAfterFirstScore", constructed + resident);
			log("weightsOnDevice=" + allocatedMemoryOf(weights.getAllWeights().values())
					+ " tagEmbeddings=" + allocatedMemoryOf(List.of(model.embed(vocabulary))));
			assertReturnedToConstructedLevel("the first score", constructed, resident);

			for (int i = 0; i < CLIP_SECONDS.length; i++) {
				long t = System.currentTimeMillis();
				if (i % 2 == 0) {
					scores(model, noise, CLIP_SECONDS[i], 2 + i, vocabulary);
				} else {
					scoreThroughProducer(model, noise, CLIP_SECONDS[i], 2 + i, vocabulary);
				}

				long allocated = settledAllocatedMemory(baseline + ALLOCATION_MARGIN, SETTLE_MILLIS);
				log("score=" + (i + 2) + " seconds=" + CLIP_SECONDS[i] + " millis=" +
						(System.currentTimeMillis() - t) + " allocated=" + allocated);
				assertTrue("score " + (i + 2) + " left " + (allocated - baseline) +
								" more bytes allocated than the first: " + describeAllocatedMemory(SITES),
						allocated <= baseline + ALLOCATION_MARGIN);
			}

			reading("allocatedAfterRepeatedScores", baseline);
			assertReturnedToConstructedLevel("the repeated scores", constructed, resident);
		} finally {
			model.destroy();
		}

		try {
			long destroyed = reading("allocatedAfterDestroy", start);
			assertTrue("destroying the model left " + (destroyed - start) + " bytes allocated: " +
							describeAllocatedMemory(SITES),
					destroyed <= start + COMPILED_STATE_MARGIN);
		} finally {
			noise.destroy();
		}
	}

	/**
	 * A model asked to keep its working memory between scores holds it until
	 * {@link Clap2#releaseWorkingMemory()} is called, which returns memory to the level
	 * construction left plus the weights on the device and the tag embeddings, without destroying
	 * the model: the scores computed afterwards, which allocate the working memory again, are
	 * identical to those computed with it kept.
	 *
	 * @throws IOException if a resource cannot be read
	 */
	@Test(timeout = 2400000)
	public void releasingWorkingMemoryKeepsTheModelUsable() throws IOException {
		prepare();
		TagVocabulary vocabulary = vocabulary();
		PackedCollection noise = noise();

		StateDictionary weights = new StateDictionary(WEIGHTS);
		Clap2 model = model(weights);
		try {
			long constructed = allocatedMemory();

			model.setRetainWorkingMemory(true);
			double[] retained = scores(model, noise, FIRST_SECONDS, 1, vocabulary);
			long resident = resident(model, weights, vocabulary);
			long held = allocatedMemory();
			log("allocatedWithWorkingMemory=" + held + " residentLevel=" + (constructed + resident));

			model.releaseWorkingMemory();
			long afterRelease = settledAllocatedMemory(held - WORKING_MEMORY, SETTLE_MILLIS);
			log("allocatedAfterRelease=" + afterRelease + " workingMemory=" + (held - afterRelease));
			assertTrue("releasing the working memory a model retained returned only " + (held - afterRelease) +
							" bytes: " + describeAllocatedMemory(SITES),
					held - afterRelease >= WORKING_MEMORY);
			assertReturnedToConstructedLevel("an explicit release", constructed, resident);

			model.setRetainWorkingMemory(false);
			double[] released = scores(model, noise, FIRST_SECONDS, 1, vocabulary);
			assertEquals(retained.length, released.length);
			for (int i = 0; i < retained.length; i++) {
				assertEquals("score " + i, retained[i], released[i], 0.0);
			}

			assertReturnedToConstructedLevel("a score after an explicit release", constructed, resident);
		} finally {
			model.destroy();
			noise.destroy();
		}
	}

	/**
	 * Turning retention off on a model that retained its working memory releases that memory at
	 * once, without an explicit {@link Clap2#releaseWorkingMemory()}: memory returns to the level
	 * construction left plus the weights on the device and the tag embeddings, and stays there
	 * across a later score whose vocabulary is already embedded, so the text tower does not run
	 * and would otherwise never release what it retained.
	 *
	 * @throws IOException if a resource cannot be read
	 */
	@Test(timeout = 2400000)
	public void disablingRetentionReleasesRetainedWorkingMemory() throws IOException {
		prepare();
		TagVocabulary vocabulary = vocabulary();
		PackedCollection noise = noise();

		StateDictionary weights = new StateDictionary(WEIGHTS);
		Clap2 model = model(weights);
		try {
			long constructed = allocatedMemory();

			model.setRetainWorkingMemory(true);
			double[] retained = scores(model, noise, FIRST_SECONDS, 1, vocabulary);
			long resident = resident(model, weights, vocabulary);
			long held = allocatedMemory();

			model.setRetainWorkingMemory(false);
			long afterDisable = settledAllocatedMemory(held - WORKING_MEMORY, SETTLE_MILLIS);
			log("allocatedAfterDisablingRetention=" + afterDisable + " workingMemory=" + (held - afterDisable));
			assertTrue("turning retention off returned only " + (held - afterDisable) +
							" bytes: " + describeAllocatedMemory(SITES),
					held - afterDisable >= WORKING_MEMORY);
			assertReturnedToConstructedLevel("turning retention off", constructed, resident);

			double[] released = scores(model, noise, FIRST_SECONDS, 1, vocabulary);
			assertEquals(retained.length, released.length);
			for (int i = 0; i < retained.length; i++) {
				assertEquals("score " + i, retained[i], released[i], 0.0);
			}

			assertReturnedToConstructedLevel("a cached-vocabulary score after turning retention off",
					constructed, resident);
		} finally {
			model.destroy();
			noise.destroy();
		}
	}
}
