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
import org.almostrealism.ml.qwen3.InstructionTuning;
import org.almostrealism.ml.qwen3.Qwen3OmniCaptioner;

import java.io.IOException;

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

	/** The default number of adapted layers. */
	public static final int DEFAULT_LAYERS = 4;

	/** The default rank of the adapters, that of a default {@link AdapterConfig}. */
	public static final int DEFAULT_RANK = new AdapterConfig().getRank();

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
	 * @throws IllegalArgumentException if a count is not positive, or the scale, the learning rate or
	 *                                  the seconds is not a positive finite number (NaN and infinity
	 *                                  among them); the message names the first such setting
	 */
	public InstructionTuningSettings {
		requireCount("layers", layers);
		requireCount("rank", rank);
		requirePositive("alpha", alpha);
		requireCount("epochs", epochs);
		requirePositive("learning rate", learningRate);
		requirePositive("seconds", seconds);
		requireCount("sequence length", seqLen);
	}

	/**
	 * Refuses a count that is not positive.
	 *
	 * @param name  the setting, for the message
	 * @param value its value
	 * @throws IllegalArgumentException if it is less than one
	 */
	private static void requireCount(String name, int value) {
		if (value < 1) {
			throw new IllegalArgumentException("Invalid tuning settings: " + name + " must be at least 1, not " + value);
		}
	}

	/**
	 * Refuses a value that is not a positive finite number.
	 *
	 * @param name  the setting, for the message
	 * @param value its value
	 * @throws IllegalArgumentException if it is zero, negative, infinite or NaN
	 */
	private static void requirePositive(String name, double value) {
		if (!(value > 0) || Double.isInfinite(value)) {
			throw new IllegalArgumentException("Invalid tuning settings: " + name
					+ " must be a positive finite number, not " + value);
		}
	}

	/**
	 * Reads the command line's options, from {@code args[from]} on, as pairs of an option and its
	 * value; an option that is not given keeps its {@link #DEFAULT}, and the scale numerator, when
	 * not given, is twice the rank. A value that is given is always the one used, and refused when
	 * it is out of range.
	 *
	 * @param args the arguments
	 * @param from the index of the first option
	 * @return the settings
	 * @throws IllegalArgumentException if an option is unknown or has no value, or its value is out
	 *                                  of range as the {@link InstructionTuningSettings constructor}
	 *                                  finds
	 * @throws NumberFormatException    if a value is not a number
	 */
	public static InstructionTuningSettings parse(String[] args, int from) {
		if ((args.length - from) % 2 != 0) {
			throw new IllegalArgumentException("Option " + args[args.length - 1] + " has no value");
		}

		int layers = DEFAULT.layers();
		int rank = DEFAULT.rank();
		Double alpha = null;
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

		return new InstructionTuningSettings(layers, rank, alpha == null ? 2.0 * rank : alpha, epochs,
				learningRate, seconds, seqLen);
	}

	/**
	 * Loads the captioner to tune from a checkpoint, prepared as
	 * {@link SampleQuestion#loadCaptioner} prepares it for a question's clips each heard for
	 * {@link #seconds()}, with answers of {@link SampleCaptions#DEFAULT_TOKENS} at most.
	 *
	 * @param checkpoint the directory of the checkpoint
	 * @return the captioner, owned by the caller
	 * @throws IOException if the checkpoint cannot be read
	 */
	public Qwen3OmniCaptioner loadCaptioner(String checkpoint) throws IOException {
		return SampleQuestion.loadCaptioner(checkpoint, seconds, SampleCaptions.DEFAULT_TOKENS);
	}

	/**
	 * Returns the tuning of a captioner with these settings: adapters of {@link #rank()} and
	 * {@link #alpha()} on the {@link AdapterConfig#getTargets() default targets} of an
	 * {@link AdapterConfig}, the attention projections, of the top {@link #layers()} layers.
	 *
	 * @param captioner the captioner, which must outlive the tuning
	 * @return the tuning, owned by the caller
	 */
	public InstructionTuning tuning(Qwen3OmniCaptioner captioner) {
		return new InstructionTuning(captioner, seqLen, layers, new AdapterConfig().rank(rank).alpha(alpha),
				learningRate);
	}
}
