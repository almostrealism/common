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

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.ml.qwen3.InstructionExample;
import org.almostrealism.ml.qwen3.Qwen3OmniCaptioner;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A text question about one or two samples, answered by a {@link Qwen3OmniCaptioner} that hears
 * the samples, in order, followed by the question in one user message. Where
 * {@link SampleCaptions} describes every sample of a library, this asks one thing about a few.
 *
 * <p>Each sample is {@link WaveData#mono(int, int) mixed down and resampled} to the captioner's
 * rate and, when longer than one of the {@link #MAX_SAMPLES} equal shares of the captioner's
 * {@link Qwen3OmniCaptioner#getMaxSamples() longest clip}, only its beginning is heard. The share
 * does not depend on how many samples the question is about, so a sample is heard for the same
 * length alone as beside another; a captioner that is to hear {@code S} seconds of each is loaded
 * for {@code S * MAX_SAMPLES}, as {@link #loadCaptioner} does.</p>
 *
 * <h2>Usage</h2>
 * <pre>
 * java -cp ... org.almostrealism.studio.ml.SampleQuestion CHECKPOINT QUESTION SAMPLE [SAMPLE] [options]
 *
 *   CHECKPOINT       directory of a Qwen3-Omni captioner checkpoint
 *   QUESTION         the question, asked after the samples
 *   SAMPLE           one or two audio files
 *   --seconds S      hear at most the first S seconds of each sample (default: 30)
 *   --tokens N       the most tokens the answer may have (default: 512)
 * </pre>
 *
 * <p>The published captioner checkpoint's model card describes it as taking one clip and no text;
 * its chat template accepts two clips and a question, but how well it answers is a property of
 * the checkpoint. The decoder needs about 116 GB of memory, so the JVM needs
 * {@code -DAR_HARDWARE_MEMORY_SCALE=10}.</p>
 */
public class SampleQuestion implements ConsoleFeatures {

	/** The most samples a question may be about. */
	public static final int MAX_SAMPLES = 2;

	/** The question's text. */
	private final String question;

	/** The audio files the question is about, in the order they are heard. */
	private final List<File> samples;

	/**
	 * Creates a question about samples.
	 *
	 * @param question the question's text, or null to have the samples described
	 * @param samples  the audio files, one or {@link #MAX_SAMPLES}, in the order they are heard
	 * @throws IllegalArgumentException if there are no samples or more than {@link #MAX_SAMPLES}
	 */
	public SampleQuestion(String question, List<File> samples) {
		if (samples.isEmpty() || samples.size() > MAX_SAMPLES) {
			throw new IllegalArgumentException("A question is about one to " + MAX_SAMPLES
					+ " samples, not " + samples.size());
		}

		this.question = question;
		this.samples = List.copyOf(samples);
	}

	/**
	 * Loads a captioner from a checkpoint that hears up to {@code seconds} of each sample of a
	 * question: its longest clip is {@code seconds * }{@link #MAX_SAMPLES}, so that each of the
	 * {@link #MAX_SAMPLES} equal shares of it is {@code seconds} long.
	 *
	 * @param checkpoint the directory of the checkpoint
	 * @param seconds    the most seconds of each sample that are heard
	 * @param tokens     the most tokens an answer may have
	 * @return the captioner, owned by the caller
	 * @throws IOException if the checkpoint cannot be read
	 */
	public static Qwen3OmniCaptioner loadCaptioner(String checkpoint, double seconds, int tokens)
			throws IOException {
		return Qwen3OmniCaptioner.load(checkpoint, seconds * MAX_SAMPLES, tokens);
	}

	/**
	 * Returns the question's text.
	 *
	 * @return the question, or null when the samples are to be described
	 */
	public String getQuestion() {
		return question;
	}

	/**
	 * Returns the audio files the question is about, in the order they are heard.
	 *
	 * @return an unmodifiable list of the samples
	 */
	public List<File> getSamples() {
		return samples;
	}

	/**
	 * Answers the question: each sample is read, and as much of its beginning as one of the
	 * {@link #MAX_SAMPLES} equal shares of the captioner's
	 * {@link Qwen3OmniCaptioner#getMaxSamples() longest clip} is mixed down to one channel at the
	 * captioner's sample rate, and the captioner answers with as many tokens as fit.
	 *
	 * @param captioner the captioner that hears the samples
	 * @return the answer
	 * @throws IOException if a sample cannot be read
	 * @throws org.almostrealism.time.SignalTooShortException if a sample is too short for the
	 *                                                        captioner's features
	 * @throws IllegalArgumentException if the question leaves no position for an answer
	 */
	public String answer(Qwen3OmniCaptioner captioner) throws IOException {
		List<WaveData> loaded = new ArrayList<>();
		try {
			return captioner.describe(clips(captioner.getAudioConfig().sampleRate, captioner.getMaxSamples(), loaded),
					question);
		} finally {
			Destroyable.destroy(loaded);
		}
	}

	/**
	 * Returns this question, with its answer, as an example to fine-tune the captioner on: the
	 * samples are prepared as {@link #answer(Qwen3OmniCaptioner)} prepares them, and the example
	 * owns copies of the prepared clips.
	 *
	 * @param name      the example's name, used in messages
	 * @param answer    the answer the captioner is to learn to give
	 * @param captioner the captioner whose rate and longest clip the samples are prepared for
	 * @return the example
	 * @throws IOException if a sample cannot be read
	 */
	public InstructionExample example(String name, String answer, Qwen3OmniCaptioner captioner)
			throws IOException {
		List<WaveData> loaded = new ArrayList<>();
		try {
			List<PackedCollection> copies = new ArrayList<>();
			for (PackedCollection clip : clips(captioner.getAudioConfig().sampleRate, captioner.getMaxSamples(), loaded)) {
				PackedCollection copy = new PackedCollection(clip.getShape());
				copy.setFrom(0, clip);
				copies.add(copy);
			}

			return new InstructionExample(name, copies, question, answer);
		} finally {
			Destroyable.destroy(loaded);
		}
	}

	/**
	 * Reads each sample and mixes as much of its beginning as one of the {@link #MAX_SAMPLES} equal
	 * shares of a captioner's longest clip down to one channel at the captioner's sample rate.
	 *
	 * @param sampleRate the captioner's sample rate
	 * @param longest    the captioner's {@link Qwen3OmniCaptioner#getMaxSamples() longest clip}
	 * @param loaded     receives every {@link WaveData} read or created, which the caller releases
	 * @return one clip per sample, views of audio in {@code loaded}
	 * @throws IOException if a sample cannot be read
	 */
	List<PackedCollection> clips(int sampleRate, int longest, List<WaveData> loaded) throws IOException {
		int share = longest / MAX_SAMPLES;
		List<PackedCollection> clips = new ArrayList<>();
		for (File sample : samples) {
			WaveData audio = WaveData.load(sample);
			loaded.add(audio);
			WaveData clip = audio.mono(sampleRate, share);
			if (clip != audio) loaded.add(clip);
			clips.add(clip.getChannelData(0));
		}

		return clips;
	}

	/**
	 * Answers a question about one or two samples from the command line and prints the answer;
	 * see the class description for the arguments. The hardware's worker pools keep threads that
	 * do not end with this method, so once the captioner is released it ends the process itself.
	 *
	 * @param args the checkpoint, the question, the samples and options
	 * @throws IOException if the checkpoint or a sample cannot be read
	 */
	public static void main(String[] args) throws IOException {
		int positional = 0;
		while (positional < args.length && !args[positional].startsWith("--")) positional++;
		if (positional < 3) {
			Console.root().println("Usage: SampleQuestion CHECKPOINT QUESTION SAMPLE [SAMPLE]"
					+ " [--seconds S] [--tokens N]");
			return;
		}

		if ((args.length - positional) % 2 != 0) {
			throw new IllegalArgumentException("Option " + args[args.length - 1] + " has no value");
		}

		double seconds = SampleCaptions.DEFAULT_SECONDS;
		int tokens = SampleCaptions.DEFAULT_TOKENS;
		for (int i = positional; i + 1 < args.length; i += 2) {
			switch (args[i]) {
				case "--seconds" -> seconds = Double.parseDouble(args[i + 1]);
				case "--tokens" -> tokens = Integer.parseInt(args[i + 1]);
				default -> throw new IllegalArgumentException("Unknown option " + args[i]);
			}
		}

		SampleQuestion question = new SampleQuestion(args[1],
				Arrays.stream(args, 2, positional).map(File::new).toList());
		try (Qwen3OmniCaptioner captioner = loadCaptioner(args[0], seconds, tokens)) {
			Console.root().println(question.answer(captioner));
		}

		System.exit(0);
	}
}
