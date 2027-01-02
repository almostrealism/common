/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.studio.ml;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.ml.qwen3.InstructionCache;
import org.almostrealism.ml.qwen3.InstructionEvaluation;
import org.almostrealism.ml.qwen3.InstructionExample;
import org.almostrealism.ml.qwen3.InstructionRefusedException;
import org.almostrealism.ml.qwen3.InstructionTuning;
import org.almostrealism.ml.qwen3.Qwen3OmniCaptioner;
import org.almostrealism.optimize.TrainingResult;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * A folder of instruction examples for fine-tuning an audio-to-text captioner: questions about one
 * or two audio files, each with the answer the captioner is to learn to give. The folder holds a
 * manifest and a JSON Lines file of examples, and the audio files the examples refer to.
 *
 * <h2>The format</h2>
 * <p>{@code manifest.json} is an object with exactly these members:</p>
 * <ul>
 *   <li>{@code format}: the string {@value #FORMAT};</li>
 *   <li>{@code format_version}: the integer {@value #FORMAT_VERSION};</li>
 *   <li>{@code dataset_version}: a non-empty string naming this version of the examples;</li>
 *   <li>{@code template_version}: a non-empty string naming the version of the template the
 *       questions and answers were written to;</li>
 *   <li>{@code examples}: the path, relative to the folder, of the examples file.</li>
 * </ul>
 * <p>Each non-empty line of the examples file is an object with exactly these members:</p>
 * <ul>
 *   <li>{@code id}: a non-empty string, unique in the file;</li>
 *   <li>{@code audio}: an array of one or {@value SampleQuestion#MAX_SAMPLES} paths, relative to
 *       the folder and inside it, of audio files that exist, heard in order;</li>
 *   <li>{@code question}: a non-empty string, asked after the audio;</li>
 *   <li>{@code answer}: a non-empty string, the answer to learn; its first token is the verdict
 *       that evaluation scores;</li>
 *   <li>{@code split}: {@value #TRAIN} or {@value #HELD_OUT}.</li>
 * </ul>
 * <p>There must be at least one example of each split. Anything else, whether a missing, unknown
 * or mistyped member, a blank line, a path that is absolute or leaves the folder, a missing file
 * or a repeated id, is refused with a message naming the file and line. The audio is not decoded
 * until the examples are read for training.</p>
 *
 * <h2>Fine-tuning from the command line</h2>
 * <pre>
 * java -cp ... org.almostrealism.studio.ml.InstructionDataset DATASET CHECKPOINT OUTPUT [options]
 *
 *   DATASET          folder of instruction examples in the format above
 *   CHECKPOINT       directory of a Qwen3-Omni captioner checkpoint
 *   OUTPUT           file to write the adapter bundle to
 *   --layers N       number of top decoder layers to adapt (default: 4)
 *   --rank R         rank of the adapters (default: 8)
 *   --alpha A        scale numerator of the adapters (default: twice the rank)
 *   --epochs E       passes over the training examples (default: 3)
 *   --lr L           learning rate of the adapters' Adam updates (default: 1e-4)
 *   --seconds S      hear at most the first S seconds of each clip (default: 30)
 *   --seq-len T      positions every example is padded to (default: 512)
 * </pre>
 * <p>The options and their defaults are those of {@link InstructionTuningSettings}, which also
 * loads the captioner and makes the tuning, for this command line and any other program that tunes
 * on such a folder. The adapters are on the attention projections of the top layers. The lower layers run once
 * per example and their output is cached; only the top layers run during training. The held-out
 * examples are evaluated before and after training, and the bundle records both, the final
 * training loss, the number of training examples, the checkpoint's hash, the layers, the rank and the dataset's and template's
 * versions. The published checkpoint's decoder needs about 116 GB of memory, so the JVM needs
 * {@code -DAR_HARDWARE_MEMORY_SCALE=10}.</p>
 */
public class InstructionDataset implements ConsoleFeatures {

	/** The value of the manifest's {@code format}. */
	public static final String FORMAT = "instruction-dataset";

	/** The value of the manifest's {@code format_version}. */
	public static final int FORMAT_VERSION = 1;

	/** The name of the manifest in the folder. */
	public static final String MANIFEST = "manifest.json";

	/** The provenance key of the format and its version. */
	public static final String DATASET_FORMAT = "dataset_format";

	/** The manifest member, and provenance key, of the version of the examples. */
	public static final String DATASET_VERSION = "dataset_version";

	/** The manifest member, and provenance key, of the version of the question template. */
	public static final String TEMPLATE_VERSION = "template_version";

	/** The metric of a saved adapter that records how many training examples the folder has. */
	public static final String TRAINING_EXAMPLES = "training_examples";

	/** The manifest member of the format's name. */
	public static final String FORMAT_MEMBER = "format";

	/** The manifest member of the format's version. */
	public static final String FORMAT_VERSION_MEMBER = "format_version";

	/** The manifest member of the examples file's path. */
	public static final String EXAMPLES = "examples";

	/** The example member of the example's id. */
	public static final String ID = "id";

	/** The example member of the paths of the audio files. */
	public static final String AUDIO = "audio";

	/** The example member of the question. */
	public static final String QUESTION = "question";

	/** The example member of the answer. */
	public static final String ANSWER = "answer";

	/** The example member of the split, {@link #TRAIN} or {@link #HELD_OUT}. */
	public static final String SPLIT = "split";

	/** The split of the examples trained on. */
	public static final String TRAIN = "train";

	/** The split of the examples evaluated on. */
	public static final String HELD_OUT = "held_out";

	/** The members of the manifest. */
	private static final Set<String> MANIFEST_MEMBERS =
			Set.of(FORMAT_MEMBER, FORMAT_VERSION_MEMBER, DATASET_VERSION, TEMPLATE_VERSION, EXAMPLES);

	/** The members of an example. */
	private static final Set<String> EXAMPLE_MEMBERS = Set.of(ID, AUDIO, QUESTION, ANSWER, SPLIT);

	/** The folder. */
	private final Path directory;

	/** The version of the examples. */
	private final String datasetVersion;

	/** The version of the template the examples were written to. */
	private final String templateVersion;

	/** The examples, in the order of the file. */
	private final List<Entry> entries;

	/**
	 * One example of the folder.
	 *
	 * @param id       the example's id
	 * @param question the question and the audio it is about
	 * @param answer   the answer to learn
	 * @param heldOut  whether the example is held out for evaluation
	 */
	private record Entry(String id, SampleQuestion question, String answer, boolean heldOut) { }

	/**
	 * Thrown for a folder whose examples all follow the format but are all of one split, so that
	 * there is nothing to train on or nothing to evaluate on. Every other fault is found first, so a
	 * caller that keeps folders of one split can tell that such a folder has no other.
	 */
	public static class MissingSplitException extends InstructionRefusedException {
		/**
		 * Creates the exception.
		 *
		 * @param message the examples file and the split it has no examples of
		 */
		public MissingSplitException(String message) {
			super(message);
		}
	}

	/**
	 * Reads and validates a folder of instruction examples; the audio is checked to exist but not
	 * decoded.
	 *
	 * @param directory the folder
	 * @throws IOException if the manifest or the examples file cannot be read
	 * @throws MissingSplitException if there are no examples of one of the splits and nothing else
	 *                               is wrong
	 * @throws InstructionRefusedException if the folder does not follow the format, naming the file,
	 *                                     the line and what is wrong
	 */
	public InstructionDataset(Path directory) throws IOException {
		this.directory = directory.toAbsolutePath().normalize();
		Path manifestFile = this.directory.resolve(MANIFEST);
		if (!Files.isRegularFile(manifestFile)) {
			throw new InstructionRefusedException("The dataset folder " + this.directory + " has no " + MANIFEST);
		}

		ObjectMapper json = new ObjectMapper();
		JsonNode manifest = parse(json, Files.readString(manifestFile), MANIFEST);
		requireMembers(manifest, MANIFEST_MEMBERS, MANIFEST);
		String format = text(manifest, FORMAT_MEMBER, MANIFEST);
		if (!FORMAT.equals(format)) {
			throw new InstructionRefusedException(MANIFEST + ": format is \"" + format + "\", not \"" + FORMAT + "\"");
		}

		JsonNode version = manifest.get(FORMAT_VERSION_MEMBER);
		if (!version.isInt() || version.intValue() != FORMAT_VERSION) {
			throw new InstructionRefusedException(MANIFEST + ": format_version is " + version
					+ "; this reader reads version " + FORMAT_VERSION);
		}

		this.datasetVersion = text(manifest, DATASET_VERSION, MANIFEST);
		this.templateVersion = text(manifest, TEMPLATE_VERSION, MANIFEST);
		String examplesName = text(manifest, EXAMPLES, MANIFEST);
		Path examplesFile = inside(examplesName, MANIFEST + ": examples");
		if (!Files.isRegularFile(examplesFile)) {
			throw new InstructionRefusedException(MANIFEST + ": the examples file " + examplesName + " does not exist");
		}

		this.entries = read(json, examplesName, Files.readAllLines(examplesFile));
	}

	/**
	 * Parses and validates the lines of the examples file.
	 *
	 * @param json  the parser
	 * @param name  the file's name, for messages
	 * @param lines the file's lines
	 * @return the examples
	 */
	private List<Entry> read(ObjectMapper json, String name, List<String> lines) {
		int last = lines.size();
		while (last > 0 && lines.get(last - 1).isEmpty()) last--;

		List<Entry> read = new ArrayList<>();
		Set<String> ids = new HashSet<>();
		for (int i = 0; i < last; i++) {
			String where = name + ":" + (i + 1);
			if (lines.get(i).isBlank()) throw new InstructionRefusedException(where + ": blank line");

			JsonNode example = parse(json, lines.get(i), where);
			requireMembers(example, EXAMPLE_MEMBERS, where);
			String id = text(example, ID, where);
			if (!ids.add(id)) throw new InstructionRefusedException(where + ": the id " + id + " is repeated");

			String split = text(example, SPLIT, where);
			if (!TRAIN.equals(split) && !HELD_OUT.equals(split)) {
				throw new InstructionRefusedException(where + ": split is \"" + split + "\", not \""
						+ TRAIN + "\" or \"" + HELD_OUT + "\"");
			}

			JsonNode audio = example.get(AUDIO);
			if (!audio.isArray() || audio.isEmpty() || audio.size() > SampleQuestion.MAX_SAMPLES) {
				throw new InstructionRefusedException(where + ": audio must be an array of one to "
						+ SampleQuestion.MAX_SAMPLES + " paths");
			}

			List<File> files = new ArrayList<>();
			for (JsonNode path : audio) {
				if (!path.isTextual() || path.textValue().isEmpty()) {
					throw new InstructionRefusedException(where + ": audio holds " + path + ", not a path");
				}

				Path file = inside(path.textValue(), where + ": audio");
				if (!Files.isRegularFile(file)) {
					throw new InstructionRefusedException(where + ": the audio file " + path.textValue() + " does not exist");
				}

				files.add(file.toFile());
			}

			read.add(new Entry(id, new SampleQuestion(text(example, QUESTION, where), files),
					text(example, ANSWER, where), HELD_OUT.equals(split)));
		}

		for (String split : List.of(TRAIN, HELD_OUT)) {
			if (read.stream().noneMatch(entry -> entry.heldOut() == HELD_OUT.equals(split))) {
				throw new MissingSplitException(name + " has no " + split + " examples");
			}
		}

		return List.copyOf(read);
	}

	/**
	 * Resolves a path the folder's files give, refusing one that is absolute or leaves the folder.
	 *
	 * @param path  the path, relative to the folder
	 * @param where the file, line and member the path is from, for messages
	 * @return the resolved path
	 */
	private Path inside(String path, String where) {
		Path given;
		try {
			given = Path.of(path);
		} catch (InvalidPathException e) {
			throw new InstructionRefusedException(where + ": not a path: " + e.getMessage(), e);
		}

		Path resolved = directory.resolve(given).normalize();
		if (given.isAbsolute() || !resolved.startsWith(directory) || resolved.equals(directory)) {
			throw new InstructionRefusedException(where + ": " + path + " is not a path inside the dataset folder");
		}

		return resolved;
	}

	/**
	 * Parses one JSON object.
	 *
	 * @param json  the parser
	 * @param text  the text
	 * @param where the file and line, for messages
	 * @return the object
	 */
	private static JsonNode parse(ObjectMapper json, String text, String where) {
		try {
			JsonNode node = json.readTree(text);
			if (node == null || !node.isObject()) {
				throw new InstructionRefusedException(where + ": not a JSON object");
			}

			return node;
		} catch (JsonProcessingException e) {
			throw new InstructionRefusedException(where + ": malformed JSON: " + e.getOriginalMessage(), e);
		}
	}

	/**
	 * Requires an object to have exactly the given members.
	 *
	 * @param object  the object
	 * @param members the members it must have, and the only ones it may have
	 * @param where   the file and line, for messages
	 */
	private static void requireMembers(JsonNode object, Set<String> members, String where) {
		object.fieldNames().forEachRemaining(field -> {
			if (!members.contains(field)) throw new InstructionRefusedException(where + ": unknown member " + field);
		});

		for (String member : members) {
			if (!object.has(member)) throw new InstructionRefusedException(where + ": missing member " + member);
		}
	}

	/**
	 * Returns a member that must be a non-empty string.
	 *
	 * @param object the object
	 * @param member the member
	 * @param where  the file and line, for messages
	 * @return the string
	 */
	private static String text(JsonNode object, String member, String where) {
		JsonNode value = object.get(member);
		if (!value.isTextual() || value.textValue().isBlank()) {
			throw new InstructionRefusedException(where + ": " + member + " must be a non-empty string, not " + value);
		}

		return value.textValue();
	}

	/**
	 * Returns the folder.
	 *
	 * @return the absolute, normalized folder
	 */
	public Path getDirectory() { return directory; }

	/**
	 * Returns the version of the examples, from the manifest.
	 *
	 * @return the dataset version
	 */
	public String getDatasetVersion() { return datasetVersion; }

	/**
	 * Returns the version of the template the examples were written to, from the manifest.
	 *
	 * @return the template version
	 */
	public String getTemplateVersion() { return templateVersion; }

	/**
	 * Returns the ids of the examples of a split, in the order of the file.
	 *
	 * @param heldOut whether to return the held-out examples rather than the training ones
	 * @return the ids
	 */
	public List<String> ids(boolean heldOut) {
		return entries.stream().filter(entry -> entry.heldOut() == heldOut).map(Entry::id).toList();
	}

	/**
	 * Returns what an adapter trained on this folder records of it: the format's version and the
	 * dataset's and template's versions.
	 *
	 * @return the provenance entries
	 */
	public Map<String, String> provenance() {
		Map<String, String> provenance = new LinkedHashMap<>();
		provenance.put(DATASET_FORMAT, FORMAT + "/" + FORMAT_VERSION);
		provenance.put(DATASET_VERSION, datasetVersion);
		provenance.put(TEMPLATE_VERSION, templateVersion);
		return provenance;
	}

	/**
	 * Returns the examples of a split prepared for a captioner. Each example's audio is read when
	 * the iteration reaches it, so that only one example's audio is held at a time when the consumer,
	 * as {@link InstructionTuning#cache(Iterable)} does, releases each example once used.
	 *
	 * @param heldOut   whether to return the held-out examples rather than the training ones
	 * @param captioner the captioner the audio is prepared for
	 * @return the examples, read one at a time; an {@link UncheckedIOException} reports audio that
	 *         cannot be read
	 */
	public Iterable<InstructionExample> examples(boolean heldOut, Qwen3OmniCaptioner captioner) {
		return examples(heldOut, captioner, 0, read -> { });
	}

	/**
	 * Returns the examples of a split prepared for a captioner, as {@link #examples(boolean,
	 * Qwen3OmniCaptioner)} does, telling of each example as it is reached.
	 *
	 * @param heldOut   whether to return the held-out examples rather than the training ones
	 * @param captioner the captioner the audio is prepared for
	 * @param before    the count of examples read before the first of this split
	 * @param reached   told, as each example is reached, how many were read before it
	 * @return the examples, read one at a time
	 */
	private Iterable<InstructionExample> examples(boolean heldOut, Qwen3OmniCaptioner captioner,
												  int before, IntConsumer reached) {
		List<Entry> split = entries.stream().filter(entry -> entry.heldOut() == heldOut).toList();
		return () -> new Iterator<>() {
			private int next;

			@Override
			public boolean hasNext() { return next < split.size(); }

			@Override
			public InstructionExample next() {
				if (!hasNext()) throw new NoSuchElementException();
				reached.accept(before + next);
				Entry entry = split.get(next++);
				try {
					return entry.question().example(entry.id(), entry.answer(), captioner);
				} catch (IOException e) {
					throw new UncheckedIOException(new IOException("The audio of example " + entry.id()
							+ " cannot be read", e));
				}
			}
		};
	}

	/**
	 * Fine-tunes the top layers of a captioner on a folder of instruction examples and saves the
	 * adapters; see the class description for the arguments. The folder is validated before the
	 * checkpoint is read. The hardware's worker pools keep threads that do not end with this
	 * method, so once everything is released it ends the process itself.
	 *
	 * @param args the folder, the checkpoint, the output file and options
	 * @throws IOException if the folder, the checkpoint or the audio cannot be read, or the bundle
	 *                     cannot be written
	 */
	public static void main(String[] args) throws IOException {
		if (args.length < 3 || args[0].startsWith("--") || args[1].startsWith("--") || args[2].startsWith("--")) {
			Console.root().println("Usage: InstructionDataset DATASET CHECKPOINT OUTPUT [--layers N] [--rank R]"
					+ " [--alpha A] [--epochs E] [--lr L] [--seconds S] [--seq-len T]");
			return;
		}

		InstructionTuningSettings settings = InstructionTuningSettings.parse(args, 3);
		InstructionDataset dataset = new InstructionDataset(Path.of(args[0]));
		try (Qwen3OmniCaptioner captioner = settings.loadCaptioner(args[1])) {
			dataset.tune(settings.tuning(captioner), settings.epochs(), Path.of(args[2]));
		}

		System.exit(0);
	}

	/**
	 * Caches this folder's examples through a tuning, evaluates the held-out ones, trains, evaluates
	 * them again and saves the adapters with the figures and this folder's provenance. The tuning is
	 * released at the end. The audio is prepared for the {@link InstructionTuning#getCaptioner()
	 * captioner the tuning adapts}.
	 *
	 * @param tuning the tuning of a captioner
	 * @param epochs passes over the training examples
	 * @param output the file to write the adapter bundle to
	 * @throws IOException if the bundle cannot be written
	 * @throws IllegalArgumentException if the training diverged, as
	 *                                  {@link InstructionEvaluation#comparison} finds; nothing is
	 *                                  written then
	 */
	public void tune(InstructionTuning tuning, int epochs, Path output) throws IOException {
		Prepared prepared = prepare(tuning, read -> { });
		try {
			InstructionEvaluation before = prepared.score();
			log("Before training, held out: " + before);

			TrainingResult result = prepared.train(epochs);
			InstructionEvaluation after = prepared.score();
			log("After " + epochs + " epochs, held out: " + after + ", training losses: "
					+ result.getTrainLossHistory());

			prepared.save(output, InstructionEvaluation.comparison(before, after, result));
			log("Saved the adapters to " + output);
		} finally {
			prepared.destroy();
		}
	}

	/**
	 * Caches this folder's examples through a tuning, the first step of {@link #tune}, so that a
	 * program can take the steps that follow one at a time: score, train and save, each on the
	 * {@link Prepared} result, with the tuning's {@link InstructionTuning#setCancellation
	 * cancellation} and {@link InstructionTuning#setProgressCallback progress} as it needs between
	 * them. The training examples are cached first, then the held-out ones; the audio is prepared for
	 * the {@link InstructionTuning#getCaptioner() captioner the tuning adapts}.
	 *
	 * @param tuning  the tuning of a captioner; the result owns it, and it is released here if
	 *                caching fails
	 * @param reached told, as each example is reached, how many were read before it, the training
	 *                examples counting first; the count of each split is {@link #ids}'s size
	 * @return the cached examples with their tuning, owned by the caller
	 * @throws IOException                 if an example's audio, or the checkpoint for its identity,
	 *                                     cannot be read; the examples are read one at a time through
	 *                                     an iterator, which can only report it unchecked, so it is
	 *                                     given back here as what it is
	 * @throws InstructionRefusedException if the tuning refuses an example, as
	 *                                     {@link InstructionTuning#cache} does
	 */
	public Prepared prepare(InstructionTuning tuning, IntConsumer reached) throws IOException {
		Qwen3OmniCaptioner captioner = tuning.getCaptioner();
		InstructionCache training = null;
		Prepared prepared = null;
		try {
			training = tuning.cache(examples(false, captioner, 0, reached));
			InstructionCache heldOut = tuning.cache(examples(true, captioner, ids(false).size(), reached));
			prepared = new Prepared(tuning, training, heldOut);
			return prepared;
		} catch (UncheckedIOException e) {
			throw e.getCause();
		} finally {
			if (prepared == null) {
				if (training != null) training.destroy();
				tuning.destroy();
			}
		}
	}

	/**
	 * This folder's examples cached through a tuning by {@link #prepare}: the steps of
	 * {@link #tune} after caching, each over both splits, and the release of the caches and the
	 * tuning together.
	 */
	public final class Prepared implements Destroyable {
		/** The tuning the examples were cached through, or the last {@link #restart} gave. */
		private InstructionTuning tuning;

		/** The cached training examples. */
		private final InstructionCache training;

		/** The cached held-out examples. */
		private final InstructionCache heldOut;

		/**
		 * Holds cached examples with their tuning.
		 *
		 * @param tuning   the tuning
		 * @param training the cached training examples
		 * @param heldOut  the cached held-out examples
		 */
		private Prepared(InstructionTuning tuning, InstructionCache training, InstructionCache heldOut) {
			this.tuning = tuning;
			this.training = training;
			this.heldOut = heldOut;
		}

		/**
		 * Returns the tuning, for its cancellation, its progress callback and loading adapters.
		 *
		 * @return the tuning
		 */
		public InstructionTuning getTuning() { return tuning; }

		/**
		 * Returns the folder these examples were read from, for its {@link #ids} and
		 * {@link #provenance()}.
		 *
		 * @return the dataset
		 */
		public InstructionDataset getDataset() { return InstructionDataset.this; }

		/**
		 * Puts a new tuning in place of the one the examples were cached through, which is released,
		 * so that training starts again from untrained adapters and a fresh optimizer. The cached
		 * examples are kept: they are the output of the frozen lower layers, which no adapter
		 * changes, so they are exactly what the new tuning would cache.
		 *
		 * @param fresh a new tuning of the same captioner, over the same number of positions and the
		 *              same adapted layers; owned by this from now on
		 * @throws IllegalArgumentException if it is not, or is the tuning already in place (which
		 *                                  would be released as the one replaced), in which case
		 *                                  nothing changes and the caller still owns it
		 */
		public void restart(InstructionTuning fresh) {
			if (fresh == tuning) {
				throw new IllegalArgumentException("A restart needs a new tuning; the one given is the tuning "
						+ "already in place, which the restart would release");
			}

			if (fresh.getCaptioner() != tuning.getCaptioner() || fresh.getSeqLen() != tuning.getSeqLen()
					|| fresh.getLowerModel().getLastLayer() != tuning.getLowerModel().getLastLayer()) {
				throw new IllegalArgumentException("The examples were cached for another captioner, "
						+ "sequence length or split of its layers");
			}

			InstructionTuning previous = tuning;
			tuning = fresh;
			previous.destroy();
		}

		/**
		 * Scores the held-out examples with the adapters as they stand; see
		 * {@link InstructionTuning#score}.
		 *
		 * @return the figures
		 */
		public InstructionEvaluation score() {
			return tuning.score(heldOut, training);
		}

		/**
		 * Trains the adapters over the training examples; see {@link InstructionTuning#train}.
		 *
		 * @param epochs the most passes over the training examples
		 * @return the optimizer's report of the run
		 */
		public TrainingResult train(int epochs) {
			return tuning.train(training, epochs);
		}

		/**
		 * Saves the adapters with this folder's {@link #provenance() provenance} and the number of its
		 * training examples ({@link #TRAINING_EXAMPLES}); see {@link InstructionTuning#save}.
		 *
		 * @param output  the file to write the adapter bundle to
		 * @param metrics the figures to record
		 * @throws IOException if the bundle cannot be written
		 */
		public void save(Path output, Map<String, Double> metrics) throws IOException {
			Map<String, Double> recorded = new LinkedHashMap<>(metrics);
			recorded.put(TRAINING_EXAMPLES, (double) training.size());
			tuning.save(output, provenance(), recorded);
		}

		/**
		 * Saves the adapters between two epochs of a training, with this folder's {@link #provenance()
		 * provenance} and the state the training needs to go on from them; see
		 * {@link InstructionTuning#saveTraining}.
		 *
		 * @param output the file to write the adapter bundle to
		 * @throws IOException if the bundle cannot be written
		 * @throws IllegalStateException if training was stopped part way through an epoch
		 */
		public void saveTraining(Path output) throws IOException {
			tuning.saveTraining(output, provenance());
		}

		/** Releases the caches and the tuning. */
		@Override
		public void destroy() {
			training.destroy();
			heldOut.destroy();
			tuning.destroy();
		}
	}
}
