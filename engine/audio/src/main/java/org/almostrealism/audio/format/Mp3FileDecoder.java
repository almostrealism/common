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

import fr.delthas.javamp3.Sound;
import org.almostrealism.audio.data.WaveData;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reads MP3 files (MPEG-1 audio, layers I to III).
 *
 * <p>{@link MpegFrameScanner} finds the audio frames by walking frame headers,
 * which answers the header without decoding and isolates the frames from tags
 * and junk. Only those frames are passed to the decoder, a small pure-Java
 * MPEG audio decoder used through its direct API (no service-provider
 * discovery), which produces 16-bit samples; they are normalised by
 * {@code 2^15}, the scaling {@link org.almostrealism.audio.WavFile} applies to
 * 16-bit WAV.</p>
 *
 * <p>Decoded length: every frame decodes to a fixed number of samples (1152 for
 * layers II and III, 384 for layer I), so the decoded frame count is exactly
 * what the header reports. Encoder delay and padding are not trimmed, and an
 * encoder's informational frame decodes as one frame of silence, so an MP3
 * carries a few milliseconds of extra silence at its start and end compared
 * with the source it was encoded from. If the decoder stops early on a damaged
 * frame, the remaining frames are silence, so the decoded length still matches
 * the header.</p>
 */
final class Mp3FileDecoder implements AudioFileDecoder {
	/** Number of decoded bytes requested from the decoder per read. */
	private static final int READ_BYTES = 1 << 16;

	@Override
	public AudioFileHeader readHeader(File file) throws IOException {
		MpegFrameScanner.Scan scan = scan(file);
		return new AudioFileHeader(scan.getSampleRate(), scan.getChannels(), scan.getSampleFrames());
	}

	@Override
	public WaveData decode(File file) throws IOException {
		MpegFrameScanner.Scan scan = scan(file);
		int channels = scan.getChannels();
		int frames = Math.toIntExact(scan.getSampleFrames());
		int frameBytes = 2 * channels;
		float[][] samples = new float[channels][frames];

		try (InputStream stream = scan.openFrames(); Sound sound = new Sound(stream)) {
			if (sound.getSamplingFrequency() != scan.getSampleRate()
					|| (sound.isStereo() ? 2 : 1) != channels) {
				throw new IOException("MPEG stream properties changed while decoding " + file.getName());
			}

			byte[] buffer = new byte[READ_BYTES - READ_BYTES % frameBytes];
			int done = 0;

			while (done < frames) {
				int read = sound.readNBytes(buffer, 0, Math.min(buffer.length, (frames - done) * frameBytes));
				int count = read / frameBytes;
				if (count == 0) break;

				PcmEncoding.SIGNED_LITTLE_ENDIAN.deinterleave(buffer, count, 2, samples, done);
				done += count;
			}
		} catch (RuntimeException e) {
			throw new IOException("Malformed MPEG audio in " + file.getName(), e);
		}

		return PcmStaging.stage(samples, scan.getSampleRate());
	}

	/**
	 * Scans the frames of a file, reading it through a bounded window rather than
	 * loading it whole.
	 *
	 * @param file the file
	 * @return the scan
	 * @throws IOException if the file cannot be read or holds no MPEG-1 audio
	 */
	private static MpegFrameScanner.Scan scan(File file) throws IOException {
		return MpegFrameScanner.scan(file.toPath(), file.getName());
	}
}
