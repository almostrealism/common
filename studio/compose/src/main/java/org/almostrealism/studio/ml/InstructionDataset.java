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
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.ml.InstructionCache;
import org.almostrealism.ml.InstructionEvaluation;
import org.almostrealism.ml.InstructionExample;
import org.almostrealism.ml.InstructionTuning;
import org.almostrealism.ml.qwen3.Qwen3OmniCaptioner;
import org.almostrealism.ml.qwen3.Qwen3OmniInstructionTuning;
import org.almostrealism.optimize.TrainingResult;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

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
 * <p>The adapters are on the attention projections of the top layers. The lower layers run once
 * per example and their output is cached; only the top layers run during training. The held-out
 * examples are evaluated before and after training, and the bundle records both, the final
 * training loss, the checkpoint's hash, the layers, the rank and the dataset's and template's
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

	/** The split of the examples trained on. */
	public static final String TRAIN = "train";

	/** The split of the examples evaluated on. */
	public static final String HELD_OUT = "held_out";

	/** The members of the manifest. */
	private static final Set<String> MANIFEST_MEMBERS =
			Set.of("format", "format_version", "dataset_version", "template_version", "examples");

	/** The members of an example. */
	private static final Set<String> EXAMPLE_MEMBERS = Set.of("id", "audio", "question", "answer", "split");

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
	 * Reads and validates a folder of instruction examples; the audio is checked to exist but not
	 * decoded.
	 *
	 * @param directory the folder
	 * @throws IOException if the manifest or the examples file cannot be read
	 * @throws IllegalArgumentException if the folder does not follow the format, naming the file,
	 *                                  the line and what is wrong
	 */
	public InstructionDataset(Path directory) throws IOException {
		this.directory = directory.toAbsolutePath().normalize();
		Path manifestFile = this.directory.resolve(MANIFEST);
		if (!Files.isRegularFile(manifestFile)) {
			throw new IllegalArgumentException("The dataset folder " + this.directory + " has no " + MANIFEST);
		}

		ObjectMapper json = new ObjectMapper();
		JsonNode manifest = parse(json, Files.readString(manifestFile), MANIFEST);
		requireMembers(manifest, MANIFEST_MEMBERS, MANIFEST);
		String format = text(manifest, "format", MANIFEST);
		if (!FORMAT.equals(format)) {
			throw new IllegalArgumentException(MANIFEST + ": format is \"" + format + "\", not \"" + FORMAT + "\"");
		}

		JsonNode version = manifest.get("format_version");
		if (!version.isInt() || version.intValue() != FORMAT_VERSION) {
			throw new IllegalArgumentException(MANIFEST + ": format_version is " + version
					+ "; this reader reads version " + FORMAT_VERSION);
		}

		this.datasetVersion = text(manifest, "dataset_version", MANIFEST);
		this.templateVersion = text(manifest, "template_version", MANIFEST);
		String examplesName = text(manifest, "examples", MANIFEST);
		Path examplesFile = inside(examplesName, MANIFEST + ": examples");
		if (!Files.isRegularFile(examplesFile)) {
			throw new IllegalArgumentException(MANIFEST + ": the examples file " + examplesName + " does not exist");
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
			if (lines.get(i).isBlank()) throw new IllegalArgumentException(where + ": blank line");

			JsonNode example = parse(json, lines.get(i), where);
			requireMembers(example, EXAMPLE_MEMBERS, where);
			String id = text(example, "id", where);
			if (!ids.add(id)) throw new IllegalArgumentException(where + ": the id " + id + " is repeated");

			String split = text(example, "split", where);
			if (!TRAIN.equals(split) && !HELD_OUT.equals(split)) {
				throw new IllegalArgumentException(where + ": split is \"" + split + "\", not \""
						+ TRAIN + "\" or \"" + HELD_OUT + "\"");
			}

			JsonNode audio = example.get("audio");
			if (!audio.isArray() || audio.isEmpty() || audio.size() > SampleQuestion.MAX_SAMPLES) {
				throw new IllegalArgumentException(where + ": audio must be an array of one to "
						+ SampleQuestion.MAX_SAMPLES + " paths");
			}

			List<File> files = new ArrayList<>();
			for (JsonNode path : audio) {
				if (!path.isTextual() || path.textValue().isEmpty()) {
					throw new IllegalArgumentException(where + ": audio holds " + path + ", not a path");
				}

				Path file = inside(path.textValue(), where + ": audio");
				if (!Files.isRegularFile(file)) {
					throw new IllegalArgumentException(where + ": the audio file " + path.textValue() + " does not exist");
				}

				files.add(file.toFile());
			}

			read.add(new Entry(id, new SampleQuestion(text(example, "question", where), files),
					text(example, "answer", where), HELD_OUT.equals(split)));
		}

		for (String split : List.of(TRAIN, HELD_OUT)) {
			if (read.stream().noneMatch(entry -> entry.heldOut() == HELD_OUT.equals(split))) {
				throw new IllegalArgumentException(name + " has no " + split + " examples");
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
		Path given = Path.of(path);
		Path resolved = directory.resolve(given).normalize();
		if (given.isAbsolute() || !resolved.startsWith(directory) || resolved.equals(directory)) {
			throw new IllegalArgumentException(where + ": " + path + " is not a path inside the dataset folder");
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
				throw new IllegalArgumentException(where + ": not a JSON object");
			}

			return node;
		} catch (JsonProcessingException e) {
			throw new IllegalArgumentException(where + ": malformed JSON: " + e.getOriginalMessage(), e);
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
			if (!members.contains(field)) throw new IllegalArgumentException(where + ": unknown member " + field);
		});

		for (String member : members) {
			if (!object.has(member)) throw new IllegalArgumentException(where + ": missing member " + member);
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
			throw new IllegalArgumentException(where + ": " + member + " must be a non-empty string, not " + value);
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
		provenance.put("dataset_format", FORMAT + "/" + FORMAT_VERSION);
		provenance.put("dataset_version", datasetVersion);
		provenance.put("template_version", templateVersion);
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
		List<Entry> split = entries.stream().filter(entry -> entry.heldOut() == heldOut).toList();
		return () -> new Iterator<>() {
			private int next;

			@Override
			public boolean hasNext() { return next < split.size(); }

			@Override
			public InstructionExample next() {
				if (!hasNext()) throw new NoSuchElementException();
				Entry entry = split.get(next++);
				try {
					return entry.question().example(entry.id(), entry.answer(), captioner);
				} catch (IOException e) {
					throw new UncheckedIOException("The audio of example " + entry.id() + " cannot be read", e);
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

		if ((args.length - 3) % 2 != 0) {
			throw new IllegalArgumentException("Option " + args[args.length - 1] + " has no value");
		}

		int layers = 4;
		int rank = 8;
		double alpha = -1;
		int epochs = 3;
		double learningRate = 1e-4;
		double seconds = SampleCaptions.DEFAULT_SECONDS;
		int seqLen = 512;
		for (int i = 3; i + 1 < args.length; i += 2) {
			switch (args[i]) {
				case "--layers" -> layers = Integer.parseInt(args[i + 1]);
				case "--rank" -> rank = Integer.parseInt(args[i + 1]);
				case "--alpha" -> alpha = Double.parseDouble(args[i + 1]);
				case "--epochs" -> epochs = Integer.parseInt(args[i + 1]);
				case "--lr" -> learningRate = Double.parseDouble(args[i + 1]);
				case "--seconds" -> seconds = Double.parseDouble(args[i + 1]);
				case "--seq-len" -> seqLen = Integer.parseInt(args[i + 1]);
				default -> throw new IllegalArgumentException("Unknown option " + args[i]);
			}
		}

		InstructionDataset dataset = new InstructionDataset(Path.of(args[0]));
		AdapterConfig adapters = new AdapterConfig().rank(rank).alpha(alpha > 0 ? alpha : 2.0 * rank)
				.targets(AdapterConfig.TargetLayer.SELF_ATTENTION_QKV, AdapterConfig.TargetLayer.SELF_ATTENTION_OUT);
		try (Qwen3OmniCaptioner captioner = Qwen3OmniCaptioner.load(args[1],
				seconds * SampleQuestion.MAX_SAMPLES, SampleCaptions.DEFAULT_TOKENS)) {
			dataset.tune(new Qwen3OmniInstructionTuning(captioner, seqLen, layers, adapters, learningRate),
					epochs, Path.of(args[2]));
		}

		System.exit(0);
	}

	/**
	 * Caches this folder's examples through a tuning, evaluates the held-out ones, trains, evaluates
	 * them again and saves the adapters with the figures and this folder's provenance. The tuning is
	 * released at the end. The audio is prepared for the
	 * {@link Qwen3OmniInstructionTuning#getCaptioner() captioner the tuning adapts}.
	 *
	 * @param tuning the tuning of a captioner
	 * @param epochs passes over the training examples
	 * @param output the file to write the adapter bundle to
	 * @throws IOException if the bundle cannot be written
	 */
	public void tune(Qwen3OmniInstructionTuning tuning, int epochs, Path output) throws IOException {
		Qwen3OmniCaptioner captioner = tuning.getCaptioner();
		InstructionCache training = null;
		InstructionCache heldOut = null;
		try {
			training = tuning.cache(examples(false, captioner));
			heldOut = tuning.cache(examples(true, captioner));
			InstructionEvaluation before = tuning.score(heldOut, training);
			log("Before training, held out: " + before);

			TrainingResult result = tuning.train(training, epochs);
			InstructionEvaluation after = tuning.score(heldOut, training);
			log("After " + epochs + " epochs, held out: " + after + ", training losses: "
					+ result.getTrainLossHistory());

			Map<String, Double> metrics = new LinkedHashMap<>(before.toMetrics("held_out_before_"));
			metrics.putAll(after.toMetrics("held_out_"));
			metrics.put("final_train_loss", result.getFinalTrainLoss());
			tuning.save(output, provenance(), metrics);
			log("Saved the adapters to " + output);
		} finally {
			if (training != null) training.destroy();
			if (heldOut != null) heldOut.destroy();
			tuning.destroy();
		}
	}
}
