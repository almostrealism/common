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
 * Reads MP3 files: MPEG-1 audio, layers I to III (32, 44.1 and 48 kHz), and
 * MPEG-2 and MPEG-2.5 layer III (8 to 24 kHz).
 *
 * <p>{@link MpegFrameScanner} finds the audio frames by walking frame headers,
 * which answers the header without decoding and isolates the frames from tags
 * and junk. Only those frames are passed to a decoder: layer III streams to
 * {@link Layer3InputStream}, and the MPEG-1 layer I and II streams that
 * {@code .mp3} files occasionally hold to a small pure-Java MPEG audio decoder used
 * through its direct API (no service-provider discovery). Both produce 16-bit samples; they are
 * normalised by {@code 2^15}, the scaling {@link org.almostrealism.audio.WavFile}
 * applies to 16-bit WAV.</p>
 *
 * <p>Decoded length: every frame decodes to a fixed number of samples (1152 for
 * MPEG-1 layers II and III, 576 for MPEG-2 and MPEG-2.5 layer III, 384 for
 * layer I), so the decoded frame count is exactly what the header reports.
 * Encoder delay and padding are not trimmed, and an
 * encoder's informational frame decodes as one frame of silence, so an MP3
 * carries a few milliseconds of extra silence at its start and end compared
 * with the source it was encoded from. If the decoder stops early on a damaged
 * frame, the remaining frames are silence, so the decoded length still matches
 * the header; {@link #validate(File)} decodes the payload and rejects such a
 * file instead.</p>
 *
 * <p>A file whose frame structure is damaged mid-stream is rejected by every
 * operation rather than read up to the damage, and an ID3v2 tag between runs
 * of frames is skipped, so the frames on both sides of it are decoded (see
 * {@link MpegFrameScanner}).</p>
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
		float[][] samples = new float[scan.getChannels()][Math.toIntExact(scan.getSampleFrames())];
		read(file, scan, samples);
		return PcmStaging.stage(samples, scan.getSampleRate());
	}

	/**
	 * Decodes every frame the scan found, discarding the samples, and fails if
	 * the decoder stops before producing the frame count the header reports,
	 * where {@link #decode(File)} would fill the rest with silence.
	 *
	 * @param file the file to check
	 * @return the header of the file
	 * @throws IOException if the file cannot be read, its frame structure is
	 *                     damaged, or its frames do not all decode
	 */
	@Override
	public AudioFileHeader validate(File file) throws IOException {
		MpegFrameScanner.Scan scan = scan(file);
		long decoded = read(file, scan, null);
		if (decoded < scan.getSampleFrames()) {
			throw new IOException("MPEG audio in " + file.getName() + " stopped decoding after "
					+ decoded + " of " + scan.getSampleFrames() + " frames");
		}

		return new AudioFileHeader(scan.getSampleRate(), scan.getChannels(), scan.getSampleFrames());
	}

	/**
	 * Decodes the frames a scan found.
	 *
	 * @param file    the file, for messages
	 * @param scan    the scan of the file
	 * @param samples planar destination of the scan's channels and frame count,
	 *                or null to decode without keeping the samples
	 * @return the number of frames the decoder produced, at most the scan's
	 * @throws IOException if the file cannot be read or the audio is malformed
	 */
	private static long read(File file, MpegFrameScanner.Scan scan, float[][] samples) throws IOException {
		int channels = scan.getChannels();
		int frames = Math.toIntExact(scan.getSampleFrames());
		int frameBytes = 2 * channels;

		try (InputStream stream = scan.openFrames(); InputStream sound = open(stream, scan, file)) {
			byte[] buffer = new byte[READ_BYTES - READ_BYTES % frameBytes];
			int done = 0;

			while (done < frames) {
				int read = sound.readNBytes(buffer, 0, Math.min(buffer.length, (frames - done) * frameBytes));
				int count = read / frameBytes;
				if (count == 0) break;

				if (samples != null) {
					PcmEncoding.SIGNED_LITTLE_ENDIAN.deinterleave(buffer, count, 2, samples, done);
				}

				done += count;
			}

			return done;
		} catch (RuntimeException e) {
			throw new IOException("Malformed MPEG audio in " + file.getName(), e);
		}
	}

	/**
	 * Opens the decoder for a scanned stream.
	 *
	 * @param frames the stream's frames
	 * @param scan   the scan of the file
	 * @param file   the file, for messages
	 * @return a stream of interleaved signed 16-bit little-endian samples
	 * @throws IOException if the stream cannot be read, or the decoder reports
	 *                     properties other than the scan's
	 */
	private static InputStream open(InputStream frames, MpegFrameScanner.Scan scan, File file) throws IOException {
		if (scan.isLayer3()) return new Layer3InputStream(frames);

		Sound sound = new Sound(frames);
		if (sound.getSamplingFrequency() != scan.getSampleRate()
				|| (sound.isStereo() ? 2 : 1) != scan.getChannels()) {
			sound.close();
			throw new IOException("MPEG stream properties changed while decoding " + file.getName());
		}

		return sound;
	}

	/**
	 * Scans the frames of a file, reading it through a bounded window rather than
	 * loading it whole.
	 *
	 * @param file the file
	 * @return the scan
	 * @throws IOException if the file cannot be read or holds no readable MPEG audio
	 */
	private static MpegFrameScanner.Scan scan(File file) throws IOException {
		return MpegFrameScanner.scan(file.toPath(), file.getName());
	}
}
