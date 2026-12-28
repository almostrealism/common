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

import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.ml.ModelBundle;
import org.almostrealism.ml.qwen3.InstructionTuning;
import org.almostrealism.ml.qwen3.Qwen3OmniCaptioner;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * How a captioner is fine-tuned on a folder of instruction examples: the options of the
 * {@link InstructionDataset} command line, with its defaults as {@link #DEFAULT}, and the one place
 * that turns them into the captioner to load ({@link #loadCaptioner}) and the tuning of it
 * ({@link #tuning}). Any other program that tunes on such a folder uses these too, so that it and
 * the command line make the same adapter from the same options.
 *
 * @param layers       the number of top decoder layers that carry adapters
 * @param rank         the adapters' rank
 * @param alpha        the adapters' scale numerator
 * @param epochs       the passes over the training examples
 * @param learningRate the learning rate of the adapters' Adam updates
 * @param seconds      the most seconds of each clip that are heard
 * @param seqLen       the positions every example is padded to
 */
public record InstructionTuningSettings(int layers, int rank, double alpha, int epochs, double learningRate,
										double seconds, int seqLen) {

	/** The configuration key of {@link #epochs()} in {@link #configuration()}. */
	public static final String EPOCHS = "epochs";

	/** The default number of adapted layers. */
	public static final int DEFAULT_LAYERS = 4;

	/** The default rank of the adapters. */
	public static final int DEFAULT_RANK = 8;

	/** The default passes over the training examples. */
	public static final int DEFAULT_EPOCHS = 3;

	/** The default learning rate. */
	public static final double DEFAULT_LEARNING_RATE = 1e-4;

	/** The default number of positions every example is padded to. */
	public static final int DEFAULT_SEQ_LEN = 512;

	/** The command line's defaults, the scale numerator being twice the rank. */
	public static final InstructionTuningSettings DEFAULT = new InstructionTuningSettings(DEFAULT_LAYERS,
			DEFAULT_RANK, 2.0 * DEFAULT_RANK, DEFAULT_EPOCHS, DEFAULT_LEARNING_RATE,
			SampleCaptions.DEFAULT_SECONDS, DEFAULT_SEQ_LEN);

	/**
	 * Creates settings.
	 *
	 * @throws IllegalArgumentException if a count, the scale, the learning rate or the seconds is
	 *                                  not positive
	 */
	public InstructionTuningSettings {
		if (layers < 1 || rank < 1 || epochs < 1 || seqLen < 1 || alpha <= 0 || seconds <= 0 || learningRate <= 0) {
			throw new IllegalArgumentException("Invalid tuning settings: " + layers + " layers, rank " + rank
					+ ", alpha " + alpha + ", " + epochs + " epochs, learning rate " + learningRate + ", "
					+ seconds + " seconds, " + seqLen + " positions");
		}
	}

	/**
	 * Reads the command line's options, from {@code args[from]} on, as pairs of an option and its
	 * value; an option that is not given keeps its {@link #DEFAULT}, and the scale numerator, when
	 * not given, is twice the rank.
	 *
	 * @param args the arguments
	 * @param from the index of the first option
	 * @return the settings
	 * @throws IllegalArgumentException if an option is unknown or has no value
	 * @throws NumberFormatException    if a value is not a number
	 */
	public static InstructionTuningSettings parse(String[] args, int from) {
		if ((args.length - from) % 2 != 0) {
			throw new IllegalArgumentException("Option " + args[args.length - 1] + " has no value");
		}

		int layers = DEFAULT.layers();
		int rank = DEFAULT.rank();
		double alpha = -1;
		int epochs = DEFAULT.epochs();
		double learningRate = DEFAULT.learningRate();
		double seconds = DEFAULT.seconds();
		int seqLen = DEFAULT.seqLen();
		for (int i = from; i + 1 < args.length; i += 2) {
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

		return new InstructionTuningSettings(layers, rank, alpha > 0 ? alpha : 2.0 * rank, epochs,
				learningRate, seconds, seqLen);
	}

	/**
	 * Loads the captioner to tune from a checkpoint, prepared for a question's clips each heard for
	 * {@link #seconds()}.
	 *
	 * @param checkpoint the directory of the checkpoint
	 * @return the captioner, owned by the caller
	 * @throws IOException if the checkpoint cannot be read
	 */
	public Qwen3OmniCaptioner loadCaptioner(String checkpoint) throws IOException {
		return Qwen3OmniCaptioner.load(checkpoint, clipSeconds(), SampleCaptions.DEFAULT_TOKENS);
	}

	/**
	 * Returns the captioner to tune over a captioner already loaded from the checkpoint, for clips
	 * of another length, as {@link #loadCaptioner} would load it, without reading the checkpoint
	 * again ({@link Qwen3OmniCaptioner#resized}).
	 *
	 * @param loaded a captioner of the checkpoint, which must outlive the result
	 * @return the captioner, owned by the caller; destroying it leaves the checkpoint to
	 *         {@code loaded}
	 */
	public Qwen3OmniCaptioner captioner(Qwen3OmniCaptioner loaded) {
		return loaded.resized(clipSeconds(), SampleCaptions.DEFAULT_TOKENS);
	}

	/** Returns the longest clip a question has: its {@link SampleQuestion#MAX_SAMPLES} each heard for {@link #seconds()}. */
	private double clipSeconds() {
		return seconds * SampleQuestion.MAX_SAMPLES;
	}

	/**
	 * Returns the tuning of a captioner with these settings: adapters of {@link #rank()} and
	 * {@link #alpha()} on the attention projections of the top {@link #layers()} layers.
	 *
	 * @param captioner the captioner, which must outlive the tuning
	 * @return the tuning, owned by the caller
	 */
	public InstructionTuning tuning(Qwen3OmniCaptioner captioner) {
		AdapterConfig adapters = new AdapterConfig().rank(rank).alpha(alpha)
				.targets(AdapterConfig.TargetLayer.SELF_ATTENTION_QKV, AdapterConfig.TargetLayer.SELF_ATTENTION_OUT);
		return new InstructionTuning(captioner, seqLen, layers, adapters, learningRate);
	}

	/**
	 * Returns these settings as configuration entries, under the keys an adapter bundle records
	 * them by ({@link InstructionTuning#ADAPTED_LAYERS}, {@link ModelBundle#RANK},
	 * {@link ModelBundle#ALPHA}, {@link InstructionTuning#SEQ_LEN}) and {@link #EPOCHS}.
	 *
	 * @return the entries, in a stable order
	 */
	public Map<String, String> configuration() {
		Map<String, String> configuration = new LinkedHashMap<>();
		configuration.put(InstructionTuning.ADAPTED_LAYERS, String.valueOf(layers));
		configuration.put(ModelBundle.RANK, String.valueOf(rank));
		configuration.put(ModelBundle.ALPHA, String.valueOf(alpha));
		configuration.put(EPOCHS, String.valueOf(epochs));
		configuration.put(InstructionTuning.SEQ_LEN, String.valueOf(seqLen));
		return configuration;
	}
}
