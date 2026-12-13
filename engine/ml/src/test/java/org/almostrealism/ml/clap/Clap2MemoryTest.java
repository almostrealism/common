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
	 * How far, in bytes, memory may remain above where it was before the model was built once it
	 * has been destroyed: the state of the compiled kernels the compiler keeps beyond any one
	 * model, such as the lookup tables it stores for them.
	 */
	private static final long COMPILED_STATE_MARGIN = 256L * 1024 * 1024;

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
	 * application does, and releases the scores.
	 *
	 * @param model      the model
	 * @param clip       the clip
	 * @param vocabulary the vocabulary
	 */
	private void score(Clap2 model, PackedCollection clip, TagVocabulary vocabulary) {
		try (PackedCollection scores = model.score(clip, vocabulary).get().evaluate()) {
			assertEquals(vocabulary.size(), scores.getShape().getTotalSize());
		}
	}

	/**
	 * Scores a clip through {@link Clap2#scores}, whose result the model owns and keeps.
	 *
	 * @param model      the model
	 * @param clip       the clip
	 * @param vocabulary the vocabulary
	 */
	private void compiledScores(Clap2 model, PackedCollection clip, TagVocabulary vocabulary) {
		PackedCollection scores = model.scores(clip, vocabulary);
		assertEquals(vocabulary.size(), scores.getShape().getTotalSize());
		assertTrue("the scores are finite", Double.isFinite(scores.toDouble(0)));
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
	 * Clips scored one after another on one model through {@link Clap2#score} leave no more memory
	 * allocated than the first score did, within {@link #ALLOCATION_MARGIN}. Destroying the model
	 * and its weights returns memory to within {@link #COMPILED_STATE_MARGIN} of where it started.
	 *
	 * @throws IOException if a resource cannot be read
	 */
	@Test(timeout = 2400000)
	public void repeatedScoresDoNotAccumulateDeviceMemory() throws IOException {
		assertRepeatedScoresDoNotAccumulate(this::score);
	}

	/**
	 * Clips scored one after another on one model through {@link Clap2#scores}, whose comparison is
	 * compiled once for the vocabulary, leave no more memory allocated than the first score did,
	 * within {@link #ALLOCATION_MARGIN}; destroying the model releases the comparison, its scores
	 * buffer and everything else, to within {@link #COMPILED_STATE_MARGIN} of where it started.
	 *
	 * @throws IOException if a resource cannot be read
	 */
	@Test(timeout = 2400000)
	public void repeatedCompiledScoresDoNotAccumulateDeviceMemory() throws IOException {
		assertRepeatedScoresDoNotAccumulate(this::compiledScores);
	}

	/**
	 * Builds a model, scores {@link #FIRST_SECONDS} and then every length of {@link #CLIP_SECONDS}
	 * against one vocabulary, and asserts that no score after the first leaves more than
	 * {@link #ALLOCATION_MARGIN} more memory allocated than the first did, and that destroying the
	 * model and its weights returns memory to within {@link #COMPILED_STATE_MARGIN} of where it
	 * started.
	 *
	 * @param scoring how a clip is scored against the vocabulary
	 * @throws IOException if a resource cannot be read
	 */
	private void assertRepeatedScoresDoNotAccumulate(ClipScoring scoring) throws IOException {
		prepare();
		TagVocabulary vocabulary = vocabulary();
		PackedCollection noise = noise();
		long start = reading("allocatedBeforeConstruction", 0);

		StateDictionary weights = new StateDictionary(WEIGHTS);
		Clap2 model = model(weights);
		try {
			reading("allocatedAfterConstruction", 0);

			long t0 = System.currentTimeMillis();
			scoring.score(model, clip(noise, FIRST_SECONDS, 1), vocabulary);
			log("firstScoreMillis=" + (System.currentTimeMillis() - t0));
			long baseline = reading("allocatedAfterFirstScore", 0);

			for (int i = 0; i < CLIP_SECONDS.length; i++) {
				long t = System.currentTimeMillis();
				scoring.score(model, clip(noise, CLIP_SECONDS[i], 2 + i), vocabulary);

				long allocated = settledAllocatedMemory(baseline + ALLOCATION_MARGIN, SETTLE_MILLIS);
				log("score=" + (i + 2) + " seconds=" + CLIP_SECONDS[i] + " millis=" +
						(System.currentTimeMillis() - t) + " allocated=" + allocated);
				assertTrue("score " + (i + 2) + " left " + (allocated - baseline) +
								" more bytes allocated than the first: " + describeAllocatedMemory(SITES),
						allocated <= baseline + ALLOCATION_MARGIN);
			}

			reading("allocatedAfterRepeatedScores", baseline);
		} finally {
			model.destroy();
			weights.destroy();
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

	/** One way of scoring a clip against a vocabulary. */
	private interface ClipScoring {
		/**
		 * Scores a clip.
		 *
		 * @param model      the model
		 * @param clip       the clip
		 * @param vocabulary the vocabulary
		 */
		void score(Clap2 model, PackedCollection clip, TagVocabulary vocabulary);
	}
}
