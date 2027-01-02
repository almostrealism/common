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

package org.almostrealism.audio.format;

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.hardware.HardwareException;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The audio file formats that can be read, each with the file-name extensions
 * that identify it and the {@link AudioFileDecoder} that reads it.
 *
 * <p>This is the single list of supported extensions. The directory scan and
 * sample-pack import gate
 * ({@link org.almostrealism.audio.data.FileWaveDataProviderNode#isSupported(String)}),
 * the decode entry point ({@link WaveData#load(File)}) and the header probe
 * used by {@link org.almostrealism.audio.data.FileWaveDataProvider} all read it,
 * so they cannot disagree about which files are audio.</p>
 *
 * <p>Dispatch is by extension only: the extension decides the decoder, and a
 * file whose content does not match its extension (for example a FLAC stream
 * saved with a {@code .wav} name) fails in that decoder with an
 * {@link IOException} naming the mismatch, which callers treat as an unreadable
 * file. Content is never sniffed to pick a different decoder, so a file behaves
 * the same everywhere its name is used to reason about it.</p>
 */
public enum AudioFileType {
	/** RIFF/WAVE, read by the existing PCM reader. */
	WAV(new WavFileDecoder(), ".wav"),

	/** AIFF and uncompressed AIFF-C. */
	AIFF(new AiffFileDecoder(), ".aif", ".aiff", ".aifc"),

	/** FLAC, lossless. */
	FLAC(new FlacFileDecoder(), ".flac"),

	/** MPEG audio: MPEG-1 layers I to III, and MPEG-2 and MPEG-2.5 layer III. */
	MP3(new Mp3FileDecoder(), ".mp3");

	/** Every supported extension, lowercase with a leading dot, in declaration order. */
	private static final Set<String> EXTENSIONS;

	static {
		Set<String> all = new LinkedHashSet<>();
		for (AudioFileType type : values()) all.addAll(type.extensions);
		EXTENSIONS = Collections.unmodifiableSet(all);
	}

	/** The decoder for this format. */
	private final AudioFileDecoder decoder;

	/** The extensions identifying this format, lowercase with a leading dot. */
	private final List<String> extensions;

	/**
	 * Declares a format.
	 *
	 * @param decoder    the decoder for the format
	 * @param extensions the extensions identifying it, lowercase with a leading dot
	 */
	AudioFileType(AudioFileDecoder decoder, String... extensions) {
		this.decoder = decoder;
		this.extensions = List.of(extensions);
	}

	/**
	 * Returns the decoder for this format.
	 *
	 * @return the decoder
	 */
	public AudioFileDecoder getDecoder() { return decoder; }

	/**
	 * Returns the extensions identifying this format.
	 *
	 * @return the extensions, lowercase with a leading dot
	 */
	public List<String> getExtensions() { return extensions; }

	/**
	 * Returns every supported extension.
	 *
	 * @return an unmodifiable set of extensions, lowercase with a leading dot
	 *         (for example {@code ".flac"})
	 */
	public static Set<String> supportedExtensions() { return EXTENSIONS; }

	/**
	 * Returns the format a file name's extension identifies.
	 *
	 * @param fileName a file name or path; may be null
	 * @return the format, or null if the name has no supported extension
	 */
	public static AudioFileType forFileName(String fileName) {
		String extension = extensionOf(fileName);
		if (extension == null) return null;

		for (AudioFileType type : values()) {
			if (type.extensions.contains(extension)) return type;
		}

		return null;
	}

	/**
	 * Returns the supported extension a file name ends with, preserving the
	 * name's own letter case.
	 *
	 * @param fileName a file name or path; may be null
	 * @return the extension as it appears in the name (for example {@code ".FLAC"}),
	 *         or null if the name has no supported extension
	 */
	public static String supportedExtensionOf(String fileName) {
		String extension = extensionOf(fileName);
		if (extension == null || !EXTENSIONS.contains(extension)) return null;
		return fileName.substring(fileName.length() - extension.length());
	}

	/**
	 * Reads the stream properties of a file with the decoder its extension selects.
	 *
	 * @param file the file to read
	 * @return the header
	 * @throws IOException if the extension is not supported or the file cannot be read
	 */
	public static AudioFileHeader readHeader(File file) throws IOException {
		AudioFileDecoder decoder = require(file).decoder;
		try {
			return decoder.readHeader(file);
		} catch (RuntimeException e) {
			throw malformed(file, e);
		}
	}

	/**
	 * Decodes a file with the decoder its extension selects. The samples are staged in
	 * device memory; a failure to do that, such as reaching the memory limit, says nothing
	 * about the file, so it is thrown as it is rather than reported as a damaged file.
	 *
	 * @param file the file to decode
	 * @return the decoded audio
	 * @throws IOException       if the extension is not supported or the file cannot be read
	 * @throws HardwareException if the decoded samples could not be staged
	 */
	public static WaveData decode(File file) throws IOException {
		AudioFileDecoder decoder = require(file).decoder;
		try {
			return decoder.decode(file);
		} catch (HardwareException e) {
			throw e;
		} catch (RuntimeException e) {
			throw malformed(file, e);
		}
	}

	/**
	 * Checks with this format's decoder that a whole file would decode, without
	 * staging its samples. The file's own name is not consulted, so a file staged
	 * under a temporary name can be checked as this format.
	 *
	 * @param file the file to check
	 * @return the header
	 * @throws IOException if the file would not decode as this format
	 * @see AudioFileDecoder#validate(File)
	 */
	public AudioFileHeader validateAs(File file) throws IOException {
		try {
			return decoder.validate(file);
		} catch (RuntimeException e) {
			throw malformed(file, e);
		}
	}

	/**
	 * Reports an unchecked failure inside a decoder (for example an
	 * out-of-range value in a damaged file) as the {@link IOException} the
	 * {@link AudioFileDecoder} contract promises, so callers that treat
	 * {@link IOException} as "unreadable" handle every damaged file the same way.
	 *
	 * @param file  the file being read
	 * @param cause the failure
	 * @return the exception to throw
	 */
	private static IOException malformed(File file, RuntimeException cause) {
		return new IOException("Malformed audio file " + file.getName(), cause);
	}

	/**
	 * Returns the format of a file, failing for an unsupported extension.
	 *
	 * @param file the file
	 * @return its format
	 * @throws IOException if the extension is not supported
	 */
	private static AudioFileType require(File file) throws IOException {
		AudioFileType type = forFileName(file.getName());
		if (type == null) throw new IOException("Unsupported audio file type: " + file.getName());
		return type;
	}

	/**
	 * Returns the lowercase extension (from the last dot) of the last path
	 * element of a name.
	 *
	 * @param fileName a file name or path; may be null
	 * @return the lowercase extension with its leading dot, or null if there is none
	 */
	private static String extensionOf(String fileName) {
		if (fileName == null) return null;

		int dot = fileName.lastIndexOf('.');
		int separator = Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf(File.separatorChar));
		if (dot < 0 || dot < separator) return null;

		return fileName.substring(dot).toLowerCase(Locale.ROOT);
	}
}
