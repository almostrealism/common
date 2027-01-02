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

import java.io.File;
import java.io.IOException;

/**
 * Reads one audio container/codec format into the PCM representation every
 * downstream consumer of {@link WaveData} expects.
 *
 * <p>A decoder has three operations. Reading a header and validating are pure
 * host-side reads with no device allocation:</p>
 * <ul>
 *   <li>{@link #readHeader(File)} answers the stream properties (rate, channels,
 *       frame count) without decoding samples. It is cheap enough to run for
 *       every file while scanning a directory.</li>
 *   <li>{@link #decode(File)} decodes the whole file into a {@link WaveData}
 *       holding a {@code [channels, frames]} collection of normalised samples in
 *       {@code [-1.0, 1.0]}, at the file's native sample rate and native channel
 *       count. Nothing is resampled or remixed at load.</li>
 *   <li>{@link #validate(File)} checks that the whole file, payload included,
 *       would decode, without staging its samples on a device, and answers the
 *       same header {@link #readHeader(File)} would.</li>
 * </ul>
 *
 * <p>Any failure to read the file — a file that is not of this format, a truncated file, an
 * unsupported encoding inside a supported container — is reported as an
 * {@link IOException}, never as an unchecked exception, so callers can treat
 * the file as unreadable. A failure to stage the decoded samples, such as running
 * out of device memory, is not a fault of the file: it is thrown as a
 * {@link org.almostrealism.hardware.HardwareException}.</p>
 *
 * @see AudioFileType
 */
public interface AudioFileDecoder {
	/**
	 * Reads the stream properties of a file without decoding its samples.
	 *
	 * @param file the file to read
	 * @return the header; its frame count equals the frame count of
	 *         {@link #decode(File)} for the same file
	 * @throws IOException if the file cannot be read or is not valid for this format
	 */
	AudioFileHeader readHeader(File file) throws IOException;

	/**
	 * Decodes a whole file into normalised, planar PCM.
	 *
	 * @param file the file to decode
	 * @return the decoded audio at the file's native rate and channel count
	 * @throws IOException if the file cannot be read or is not valid for this format
	 */
	WaveData decode(File file) throws IOException;

	/**
	 * Checks that a whole file, payload included, can be decoded, without
	 * staging its samples. A file that validates decodes with {@link #decode(File)}
	 * unless it changes in between.
	 *
	 * <p>The default reads the header only, which is sufficient for a format whose
	 * header read already establishes that the payload is complete and readable
	 * (for example, because it checks the declared sample data against the file
	 * length, or walks every frame). A format whose payload can be damaged in ways
	 * the header read does not notice overrides this to read the payload.</p>
	 *
	 * @param file the file to check
	 * @return the header of the file
	 * @throws IOException if the file cannot be read or would not decode
	 */
	default AudioFileHeader validate(File file) throws IOException {
		return readHeader(file);
	}
}
