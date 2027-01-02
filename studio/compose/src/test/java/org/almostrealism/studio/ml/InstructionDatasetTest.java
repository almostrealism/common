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

import org.almostrealism.ml.qwen3.InstructionEvaluation;
import org.almostrealism.ml.qwen3.InstructionRefusedException;
import org.almostrealism.optimize.TrainingResult;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Tests that {@link InstructionDataset} reads a well-formed folder of instruction examples and
 * refuses every kind of malformed one with a message naming the file, the line and the fault,
 * and that the command line refuses malformed options before reading anything.
 */
public class InstructionDatasetTest extends TestSuiteBase {

	/** A well-formed manifest. */
	private static final String MANIFEST = "{\"format\": \"instruction-dataset\", \"format_version\": 1,"
			+ " \"dataset_version\": \"notes-3\", \"template_version\": \"verdict-1\", \"examples\": \"examples.jsonl\"}";

	/** A well-formed training example about one clip. */
	private static final String TRAIN = "{\"id\": \"one\", \"audio\": [\"clips/a.wav\"], \"question\": \"Is it loud?\","
			+ " \"answer\": \"yes, it is loud.\", \"split\": \"train\"}";

	/** A well-formed held-out example about two clips. */
	private static final String HELD_OUT = "{\"id\": \"two\", \"audio\": [\"clips/a.wav\", \"clips/b.wav\"],"
			+ " \"question\": \"Which is louder?\", \"answer\": \"the first.\", \"split\": \"held_out\"}";

	/**
	 * A well-formed folder is read: the versions, the ids of each split in order and the provenance
	 * an adapter records.
	 *
	 * @throws IOException if the folder cannot be written or read
	 */
	@Test(timeout = 60000)
	public void readsWellFormedFolder() throws IOException {
		Path folder = folder(MANIFEST, TRAIN + "\n" + HELD_OUT.replace("two", "three") + "\n"
				+ TRAIN.replace("one", "four") + "\n" + HELD_OUT + "\n\n");
		try {
			InstructionDataset dataset = new InstructionDataset(folder);
			Assert.assertEquals("notes-3", dataset.getDatasetVersion());
			Assert.assertEquals("verdict-1", dataset.getTemplateVersion());
			Assert.assertEquals(List.of("one", "four"), dataset.ids(false));
			Assert.assertEquals(List.of("three", "two"), dataset.ids(true));
			Assert.assertEquals(Map.of("dataset_format", "instruction-dataset/1", "dataset_version", "notes-3",
					"template_version", "verdict-1"), dataset.provenance());
		} finally {
			delete(folder);
		}
	}

	/**
	 * Each fault of the manifest is refused with a message that names it.
	 *
	 * @throws IOException if a folder cannot be written
	 */
	@Test(timeout = 60000)
	public void refusesMalformedManifests() throws IOException {
		assertRefused("manifest.json: malformed JSON", "{\"format\": ", TRAIN + "\n" + HELD_OUT);
		assertRefused("manifest.json: not a JSON object", "[1, 2]", TRAIN + "\n" + HELD_OUT);
		assertRefused("manifest.json: format is \"listening-notes\", not \"instruction-dataset\"",
				MANIFEST.replace("instruction-dataset", "listening-notes"), TRAIN + "\n" + HELD_OUT);
		assertRefused("manifest.json: format_version is 2; this reader reads version 1",
				MANIFEST.replace("\"format_version\": 1", "\"format_version\": 2"), TRAIN + "\n" + HELD_OUT);
		assertRefused("manifest.json: format_version is \"1\"",
				MANIFEST.replace("\"format_version\": 1", "\"format_version\": \"1\""), TRAIN + "\n" + HELD_OUT);
		assertRefused("manifest.json: missing member template_version",
				MANIFEST.replace(", \"template_version\": \"verdict-1\"", ""), TRAIN + "\n" + HELD_OUT);
		assertRefused("manifest.json: unknown member license",
				MANIFEST.replace("{", "{\"license\": \"cc0\", "), TRAIN + "\n" + HELD_OUT);
		assertRefused("manifest.json: dataset_version must be a non-empty string, not \"\"",
				MANIFEST.replace("notes-3", ""), TRAIN + "\n" + HELD_OUT);
		assertRefused("manifest.json: examples: ../examples.jsonl is not a path inside the dataset folder",
				MANIFEST.replace("\"examples.jsonl\"", "\"../examples.jsonl\""), TRAIN + "\n" + HELD_OUT);
		assertRefused("manifest.json: the examples file missing.jsonl does not exist",
				MANIFEST.replace("examples.jsonl", "missing.jsonl"), TRAIN + "\n" + HELD_OUT);
	}

	/**
	 * Each fault of an example is refused with a message that names the examples file, the line and
	 * the fault.
	 *
	 * @throws IOException if a folder cannot be written
	 */
	@Test(timeout = 60000)
	public void refusesMalformedExamples() throws IOException {
		assertRefused("examples.jsonl:2: malformed JSON", MANIFEST, TRAIN + "\n{\"id\": \"two\"\n" + HELD_OUT);
		assertRefused("examples.jsonl:2: blank line", MANIFEST, TRAIN + "\n \n" + HELD_OUT);
		assertRefused("examples.jsonl:2: missing member split", MANIFEST,
				TRAIN + "\n" + HELD_OUT.replace(", \"split\": \"held_out\"", ""));
		assertRefused("examples.jsonl:1: unknown member speaker", MANIFEST,
				TRAIN.replace("{", "{\"speaker\": \"a\", ") + "\n" + HELD_OUT);
		assertRefused("examples.jsonl:2: the id one is repeated", MANIFEST,
				TRAIN + "\n" + HELD_OUT.replace("\"two\"", "\"one\""));
		assertRefused("examples.jsonl:2: split is \"test\", not \"train\" or \"held_out\"", MANIFEST,
				TRAIN + "\n" + HELD_OUT.replace("held_out", "test"));
		assertRefused("examples.jsonl:1: answer must be a non-empty string, not \"\"", MANIFEST,
				TRAIN.replace("yes, it is loud.", "") + "\n" + HELD_OUT);
		assertRefused("examples.jsonl:1: question must be a non-empty string, not 3", MANIFEST,
				TRAIN.replace("\"Is it loud?\"", "3") + "\n" + HELD_OUT);
		assertRefused("examples.jsonl:1: audio must be an array of one to 2 paths", MANIFEST,
				TRAIN.replace("[\"clips/a.wav\"]", "[]") + "\n" + HELD_OUT);
		assertRefused("examples.jsonl:1: audio must be an array of one to 2 paths", MANIFEST,
				TRAIN.replace("[\"clips/a.wav\"]", "\"clips/a.wav\"") + "\n" + HELD_OUT);
		assertRefused("examples.jsonl:1: audio must be an array of one to 2 paths", MANIFEST,
				TRAIN.replace("[\"clips/a.wav\"]", "[\"clips/a.wav\", \"clips/a.wav\", \"clips/b.wav\"]")
						+ "\n" + HELD_OUT);
		assertRefused("examples.jsonl:1: audio holds 4, not a path", MANIFEST,
				TRAIN.replace("[\"clips/a.wav\"]", "[4]") + "\n" + HELD_OUT);
		assertRefused("examples.jsonl:1: audio: /tmp/a.wav is not a path inside the dataset folder", MANIFEST,
				TRAIN.replace("clips/a.wav", "/tmp/a.wav") + "\n" + HELD_OUT);
		assertRefused("examples.jsonl:1: audio: clips/../../a.wav is not a path inside the dataset folder",
				MANIFEST, TRAIN.replace("clips/a.wav", "clips/../../a.wav") + "\n" + HELD_OUT);
		// The doubled backslash leaves the JSON escape of NUL in the examples file, whose JSON
		// reader gives the path a NUL character, which no path may hold
		assertRefused("examples.jsonl:1: audio: not a path", MANIFEST,
				TRAIN.replace("clips/a.wav", "clips/\\u0000.wav") + "\n" + HELD_OUT);
		assertRefused("examples.jsonl:2: the audio file clips/c.wav does not exist", MANIFEST,
				TRAIN + "\n" + HELD_OUT.replace("clips/b.wav", "clips/c.wav"));
		assertRefused("examples.jsonl has no held_out examples", MANIFEST, TRAIN);
		assertRefused("examples.jsonl has no train examples", MANIFEST, HELD_OUT);
	}

	/**
	 * The command line refuses an option without a value, or an unknown option, before reading the
	 * folder or the checkpoint.
	 *
	 * @throws IOException if the command unexpectedly reaches the folder and fails to read it
	 */
	@Test(timeout = 60000)
	public void mainRejectsMalformedOptions() throws IOException {
		assertMainRejects("Option --rank has no value", "dataset", "checkpoint", "adapter.pb", "--rank");
		assertMainRejects("Unknown option --batch", "dataset", "checkpoint", "adapter.pb", "--batch", "3");
	}

	/**
	 * The settings read from the command line keep the defaults of options not given, and take
	 * the scale numerator as twice the rank unless it is given.
	 */
	@Test(timeout = 60000)
	public void settingsParseTheCommandLine() {
		String[] none = {"dataset", "checkpoint", "adapter.pb"};
		Assert.assertEquals(InstructionTuningSettings.DEFAULT, InstructionTuningSettings.parse(none, 3));
		Assert.assertEquals(2.0 * InstructionTuningSettings.DEFAULT.rank(), InstructionTuningSettings.DEFAULT.alpha(), 0);

		InstructionTuningSettings rank4 = InstructionTuningSettings.parse(
				new String[] {"dataset", "checkpoint", "adapter.pb", "--rank", "4", "--epochs", "2"}, 3);
		Assert.assertEquals(4, rank4.rank());
		Assert.assertEquals(8.0, rank4.alpha(), 0);
		Assert.assertEquals(2, rank4.epochs());
		Assert.assertEquals(3.0, InstructionTuningSettings.parse(
				new String[] {"dataset", "checkpoint", "adapter.pb", "--alpha", "3"}, 3).alpha(), 0);
	}

	/**
	 * The settings refuse a count, scale, learning rate or length that is not positive, a
	 * scale, learning rate or length that is not finite, and a value that is not a number,
	 * whether read from the command line or made directly. A scale given on the command line is
	 * refused like any other value, never replaced by the one used when it is not given.
	 */
	@Test(timeout = 60000)
	public void settingsRefuseValuesThatAreNotPositive() {
		String[][] refused = {
				{"--rank", "0"}, {"--epochs", "-1"}, {"--layers", "0"}, {"--lr", "0"},
				{"--seconds", "0"}, {"--seq-len", "0"}, {"--layers", "four"},
				{"--alpha", "0"}, {"--alpha", "-2"}, {"--alpha", "NaN"}, {"--alpha", "Infinity"},
				{"--lr", "NaN"}, {"--lr", "Infinity"}, {"--seconds", "NaN"}, {"--seconds", "Infinity"}
		};
		for (String[] option : refused) {
			String[] args = {"dataset", "checkpoint", "adapter.pb", option[0], option[1]};
			Assert.assertThrows(String.join(" ", option), IllegalArgumentException.class,
					() -> InstructionTuningSettings.parse(args, 3));
		}

		IllegalArgumentException alpha = Assert.assertThrows(IllegalArgumentException.class,
				() -> InstructionTuningSettings.parse(new String[] {"dataset", "checkpoint", "adapter.pb",
						"--alpha", "0"}, 3));
		Assert.assertEquals("Invalid tuning settings: alpha must be a positive finite number, not 0.0",
				alpha.getMessage());
		Assert.assertThrows(IllegalArgumentException.class,
				() -> new InstructionTuningSettings(1, 1, -1.0, 1, 1e-4, 1.0, 1));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> new InstructionTuningSettings(1, 1, 2.0, 1, Double.NaN, 1.0, 1));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> new InstructionTuningSettings(1, 1, 2.0, 1, 1e-4, Double.POSITIVE_INFINITY, 1));
		Assert.assertEquals(new InstructionTuningSettings(1, 1, 0.5, 1, 1e-3, 1.0, 64),
				InstructionTuningSettings.parse(new String[] {"dataset", "checkpoint", "adapter.pb",
						"--layers", "1", "--rank", "1", "--alpha", "0.5", "--epochs", "1", "--lr", "1e-3",
						"--seconds", "1", "--seq-len", "64"}, 3));
	}

	/**
	 * Held-out figures read back from their metrics are the figures written, and the metrics of a
	 * tuning hold the figures before and after it and the last training loss.
	 */
	@Test(timeout = 60000)
	public void evaluationMetricsReadBack() {
		InstructionEvaluation before = new InstructionEvaluation(5, 0.4, 0.6, 2.5);
		InstructionEvaluation after = new InstructionEvaluation(5, 0.8, 0.6, 1.25);
		Assert.assertEquals(Optional.of(before), InstructionEvaluation.fromMetrics(before.toMetrics("x_"), "x_"));

		Map<String, Double> metrics = InstructionEvaluation.comparison(before, after, training(1.5, 0.75));
		Assert.assertEquals(Optional.of(before), InstructionEvaluation.fromMetrics(metrics, InstructionEvaluation.BEFORE_PREFIX));
		Assert.assertEquals(Optional.of(after), InstructionEvaluation.fromMetrics(metrics, InstructionEvaluation.AFTER_PREFIX));
		Assert.assertEquals(0.75, metrics.get(InstructionEvaluation.FINAL_TRAIN_LOSS), 0);
		Assert.assertEquals(11, metrics.size());

		for (String name : before.toMetrics("").keySet()) {
			Map<String, Double> incomplete = before.toMetrics("");
			incomplete.remove(name);
			Assert.assertEquals("Without " + name, !name.equals(InstructionEvaluation.PERPLEXITY),
					InstructionEvaluation.fromMetrics(incomplete, "").isEmpty());
		}
	}

	/**
	 * A tuning whose training is not finite in every epoch, whose training stopped as divergent, or
	 * any of whose held-out figures after it is not finite has no metrics to save an adapter with.
	 * The perplexity is one of those figures, and overflows for a large finite likelihood.
	 */
	@Test(timeout = 60000)
	public void aDivergedTuningHasNoMetrics() {
		InstructionEvaluation before = new InstructionEvaluation(5, 0.4, 0.6, 2.5);
		InstructionEvaluation after = new InstructionEvaluation(5, 0.8, 0.6, 1.25);
		InstructionEvaluation undefined = new InstructionEvaluation(5, 0.0, 0.6, Double.NaN);

		Assert.assertThrows(IllegalArgumentException.class,
				() -> InstructionEvaluation.comparison(before, undefined, training(0.75)));
		Assert.assertTrue(after.isFinite());
		for (InstructionEvaluation figures : List.of(undefined,
				new InstructionEvaluation(5, Double.NaN, 0.6, 1.25),
				new InstructionEvaluation(5, 0.8, Double.POSITIVE_INFINITY, 1.25),
				new InstructionEvaluation(5, 0.8, 0.6, Double.POSITIVE_INFINITY),
				new InstructionEvaluation(5, 0.8, 0.6, 1000.0))) {
			Assert.assertFalse(figures.toString(), figures.isFinite());
			Assert.assertThrows(figures.toString(), IllegalArgumentException.class,
					() -> InstructionEvaluation.comparison(before, figures, training(0.75)));
		}

		Assert.assertThrows(IllegalArgumentException.class,
				() -> InstructionEvaluation.comparison(before, after, training(Double.POSITIVE_INFINITY)));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> InstructionEvaluation.comparison(before, after, training(Double.NaN, 0.75)));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> InstructionEvaluation.comparison(before, after, new TrainingResult(List.of(0.75, 1.5),
						List.of(), 2, 0, Double.MAX_VALUE, Duration.ZERO, true, true)));
	}

	/**
	 * Returns the report of a training that ran every epoch it was asked for, with the given
	 * epoch-average losses.
	 *
	 * @param losses the loss of each epoch, in order
	 * @return the report
	 */
	private static TrainingResult training(Double... losses) {
		return new TrainingResult(List.of(losses), List.of(), losses.length, 0, Double.MAX_VALUE,
				Duration.ZERO, false);
	}

	/**
	 * A folder with examples of one split is refused as such only when nothing else is wrong with it.
	 *
	 * @throws IOException if a folder cannot be written
	 */
	@Test(timeout = 60000)
	public void aMissingSplitIsFoundLast() throws IOException {
		for (Map.Entry<String, Boolean> examples : Map.of(TRAIN, true, HELD_OUT, true,
				TRAIN.replace("a.wav", "c.wav"), false).entrySet()) {
			Path folder = folder(MANIFEST, examples.getKey());
			try {
				InstructionRefusedException refusal = Assert.assertThrows(InstructionRefusedException.class,
						() -> new InstructionDataset(folder));
				Assert.assertEquals(refusal.getMessage(), examples.getValue(),
						refusal instanceof InstructionDataset.MissingSplitException);
			} finally {
				delete(folder);
			}
		}
	}

	/**
	 * Asserts that a folder with the given manifest and examples is refused with a message that
	 * begins with the given text.
	 *
	 * @param message  the start of the message expected
	 * @param manifest the manifest's text
	 * @param examples the examples file's text
	 * @throws IOException if the folder cannot be written
	 */
	private static void assertRefused(String message, String manifest, String examples) throws IOException {
		Path folder = folder(manifest, examples);
		try {
			InstructionRefusedException expected = Assert.assertThrows(
					"A folder was accepted that should be refused with: " + message,
					InstructionRefusedException.class, () -> new InstructionDataset(folder));
			Assert.assertTrue("\"" + expected.getMessage() + "\" does not begin with \"" + message + "\"",
					expected.getMessage().startsWith(message));
		} finally {
			delete(folder);
		}
	}

	/**
	 * Asserts that {@link InstructionDataset#main(String[])} rejects its arguments with an
	 * {@link IllegalArgumentException} of the given message.
	 *
	 * @param message the message expected
	 * @param args    the command line
	 * @throws IOException if the command unexpectedly reaches the folder and fails to read it
	 */
	private static void assertMainRejects(String message, String... args) throws IOException {
		try {
			InstructionDataset.main(args);
		} catch (IllegalArgumentException e) {
			Assert.assertEquals(message, e.getMessage());
			return;
		}

		Assert.fail("InstructionDataset accepted " + String.join(" ", args));
	}

	/**
	 * Writes a dataset folder: the manifest, the examples file and two placeholder audio files,
	 * {@code clips/a.wav} and {@code clips/b.wav}, which reading the folder only checks exist.
	 *
	 * @param manifest the manifest's text
	 * @param examples the examples file's text
	 * @return the folder
	 * @throws IOException if the folder cannot be written
	 */
	private static Path folder(String manifest, String examples) throws IOException {
		Path folder = Files.createTempDirectory("instruction-dataset");
		Files.createDirectories(folder.resolve("clips"));
		Files.writeString(folder.resolve("clips/a.wav"), "a");
		Files.writeString(folder.resolve("clips/b.wav"), "b");
		Files.writeString(folder.resolve(InstructionDataset.MANIFEST), manifest);
		Files.writeString(folder.resolve("examples.jsonl"), examples);
		return folder;
	}

	/**
	 * Deletes a folder written by {@link #folder(String, String)}.
	 *
	 * @param folder the folder
	 * @throws IOException if it cannot be deleted
	 */
	private static void delete(Path folder) throws IOException {
		try (Stream<Path> paths = Files.walk(folder)) {
			for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
		}
	}
}
