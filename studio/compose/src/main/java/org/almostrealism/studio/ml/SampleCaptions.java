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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.format.AudioFileType;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.ml.qwen3.Qwen3OmniCaptioner;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Prose descriptions of the samples of a library, written by a {@link Qwen3OmniCaptioner} and
 * kept in a JSON file that maps each sample's path, relative to the library's root, to its
 * caption.
 *
 * <p>{@link #captionLibrary(File, int)} walks the library and captions every audio file of a
 * format {@link WaveData#load(File)} reads (an {@link AudioFileType}) that the file does not
 * already describe, writing the file after each one, so a run over a large library can be
 * stopped and resumed. Each sample is {@link WaveData#mono(int) mixed down and resampled} to
 * the captioner's rate and, when longer than the captioner's
 * {@link Qwen3OmniCaptioner#getMaxSamples() longest clip}, only its beginning is described.</p>
 *
 * <h2>Usage</h2>
 * <pre>
 * java -cp ... org.almostrealism.studio.ml.SampleCaptions CHECKPOINT SAMPLES CAPTIONS [options]
 *
 *   CHECKPOINT       directory of a Qwen3-Omni captioner checkpoint
 *   SAMPLES          root directory of the library
 *   CAPTIONS         the JSON file of captions, created if absent
 *   --count N        caption at most N samples this run (default: all)
 *   --seconds S      describe at most the first S seconds of a sample (default: 30)
 *   --tokens N       the most tokens a caption may have (default: 512)
 * </pre>
 *
 * <p>The captioner's decoder needs about 116 GB of memory and runs one token at a time, so the
 * JVM needs {@code -DAR_HARDWARE_MEMORY_SCALE=10} and a caption takes on the order of a minute.</p>
 */
public class SampleCaptions implements ConsoleFeatures {

	/** Default for the longest stretch of a sample described, in seconds. */
	public static final double DEFAULT_SECONDS = 30.0;

	/** Default for the most tokens a caption may have. */
	public static final int DEFAULT_TOKENS = 512;

	/** Reads and writes the JSON file the captions are kept in. */
	private static final ObjectMapper JSON = new ObjectMapper();

	/** The JSON file the captions are kept in. */
	private final File file;

	/** The captioner that writes new captions. */
	private final Qwen3OmniCaptioner captioner;

	/** The most tokens a new caption may have. */
	private final int tokens;

	/** The captions, keyed by path relative to the library's root. */
	private final Map<String, String> captions;

	/**
	 * Opens the captions kept in a file, which is read if it exists and created when the
	 * captions are first {@link #save() saved} otherwise.
	 *
	 * @param file      the JSON file
	 * @param captioner the captioner that writes new captions
	 * @param tokens    the most tokens a new caption may have
	 * @throws IOException if the file exists but cannot be read
	 */
	public SampleCaptions(File file, Qwen3OmniCaptioner captioner, int tokens) throws IOException {
		this.file = file;
		this.captioner = captioner;
		this.tokens = tokens;
		this.captions = new TreeMap<>();
		if (file.exists()) {
			JsonNode stored = JSON.readTree(file);
			if (stored != null && stored.isObject()) {
				captions.putAll(JSON.convertValue(stored, new TypeReference<Map<String, String>>() { }));
			} else if (stored != null && !stored.isMissingNode() && !stored.isNull()) {
				throw new IOException(file + " does not map sample paths to captions");
			}
		}
	}

	/**
	 * Returns every caption, keyed by path relative to the library's root.
	 *
	 * @return an unmodifiable view of the captions
	 */
	public Map<String, String> getCaptions() {
		return Collections.unmodifiableMap(captions);
	}

	/**
	 * Writes the captions to the file, replacing it only once the new contents are complete. The
	 * complete contents are written to a sibling temporary file first and then renamed over the
	 * file, atomically where the file system supports it; on one that does not (some network or
	 * mounted file systems), the temporary file is moved with an ordinary replacing move, which
	 * still never leaves a partially written caption file behind.
	 *
	 * @throws IOException if the file cannot be written
	 */
	public void save() throws IOException {
		Path target = file.getAbsoluteFile().toPath();
		Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
		Files.writeString(temporary, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(captions),
				StandardCharsets.UTF_8);
		try {
			Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	/**
	 * Describes audio: as much of its beginning as the captioner's
	 * {@link Qwen3OmniCaptioner#getMaxSamples() longest clip}, mixed down to one channel at the
	 * captioner's sample rate. Only that beginning is {@link WaveData#mono(int, int) converted},
	 * so describing a long recording costs no more than describing its first clip.
	 *
	 * @param audio the audio
	 * @return the caption
	 * @throws IllegalArgumentException if the audio is shorter than one hop of the captioner's
	 *                                  features
	 */
	public String caption(WaveData audio) {
		WaveData clip = audio.mono(captioner.getAudioConfig().sampleRate, captioner.getMaxSamples());
		try {
			return captioner.caption(clip.getChannelData(0), tokens);
		} finally {
			if (clip != audio) clip.destroy();
		}
	}

	/**
	 * Captions every audio file of an {@link AudioFileType} under a library's root that has no
	 * caption yet, in path order,
	 * saving after each one. A file that cannot be read, or is too short to describe, is
	 * reported and skipped.
	 *
	 * @param root  the library's root directory
	 * @param count the most samples to caption in this call
	 * @return the number of samples captioned
	 * @throws IllegalArgumentException if {@code count} is negative
	 * @throws IOException if the library cannot be listed or the captions cannot be saved
	 */
	public int captionLibrary(File root, int count) throws IOException {
		requireCount(count);

		List<Path> samples;
		try (Stream<Path> files = Files.walk(root.toPath())) {
			samples = files.filter(Files::isRegularFile)
					.filter(p -> AudioFileType.forFileName(p.getFileName().toString()) != null)
					.sorted().collect(Collectors.toList());
		}

		int captioned = 0;
		for (Path sample : samples) {
			String key = root.toPath().relativize(sample).toString();
			if (captioned >= count) break;
			if (captions.containsKey(key)) continue;

			long start = System.currentTimeMillis();
			try (WaveData audio = WaveData.load(sample.toFile())) {
				captions.put(key, caption(audio));
			} catch (IOException | IllegalArgumentException e) {
				warn("Skipping " + key + ": " + e.getMessage());
				continue;
			}

			save();
			captioned++;
			log(key + " (" + (System.currentTimeMillis() - start) + " ms): " + captions.get(key));
		}

		return captioned;
	}

	/**
	 * Refuses a negative number of samples to caption, which would otherwise caption nothing
	 * without saying why.
	 *
	 * @param count the most samples to caption
	 * @throws IllegalArgumentException if {@code count} is negative
	 */
	private static void requireCount(int count) {
		if (count < 0) {
			throw new IllegalArgumentException("Cannot caption " + count + " samples");
		}
	}

	/**
	 * Captions a library from the command line; see the class description for the arguments.
	 * The hardware's worker pools keep threads that do not end with this method, so once the
	 * captioner is released and the captions are saved it ends the process itself.
	 *
	 * @param args the checkpoint, the library's root, the captions file and options
	 * @throws IOException if the checkpoint or the library cannot be read, or the captions
	 *                     cannot be saved
	 */
	public static void main(String[] args) throws IOException {
		if (args.length < 3) {
			Console.root().println("Usage: SampleCaptions CHECKPOINT SAMPLES CAPTIONS"
					+ " [--count N] [--seconds S] [--tokens N]");
			return;
		}

		if ((args.length - 3) % 2 != 0) {
			throw new IllegalArgumentException("Option " + args[args.length - 1] + " has no value");
		}

		int count = Integer.MAX_VALUE;
		double seconds = DEFAULT_SECONDS;
		int tokens = DEFAULT_TOKENS;
		for (int i = 3; i + 1 < args.length; i += 2) {
			switch (args[i]) {
				case "--count" -> count = Integer.parseInt(args[i + 1]);
				case "--seconds" -> seconds = Double.parseDouble(args[i + 1]);
				case "--tokens" -> tokens = Integer.parseInt(args[i + 1]);
				default -> throw new IllegalArgumentException("Unknown option " + args[i]);
			}
		}

		requireCount(count);
		try (Qwen3OmniCaptioner captioner = Qwen3OmniCaptioner.load(args[0], seconds, tokens)) {
			SampleCaptions captions = new SampleCaptions(new File(args[2]), captioner, tokens);
			int captioned = captions.captionLibrary(new File(args[1]), count);
			captions.log("Captioned " + captioned + " samples; " + captions.getCaptions().size()
					+ " captions in " + args[2]);
		}

		System.exit(0);
	}
}
