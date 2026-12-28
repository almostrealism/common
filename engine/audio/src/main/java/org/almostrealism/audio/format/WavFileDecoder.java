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

import org.almostrealism.audio.WavFile;
import org.almostrealism.audio.data.WaveData;

import java.io.File;
import java.io.IOException;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;

/**
 * Reads RIFF/WAVE files with {@link WavFile}. The header is the WAVE
 * {@code fmt }/{@code data} header, and decoding reads frames straight into the
 * staging buffer with {@link WavFile}'s own normalisation, which covers integer
 * PCM, IEEE float and extensible headers wrapping either.
 */
final class WavFileDecoder implements AudioFileDecoder {
	@Override
	public AudioFileHeader readHeader(File file) throws IOException {
		try (WavFile w = WavFile.openWavFile(file)) {
			return new AudioFileHeader(Math.toIntExact(w.getSampleRate()),
					w.getNumChannels(), w.getNumFrames());
		} catch (ArithmeticException e) {
			throw new IOException("Unsupported sample rate in " + file.getName(), e);
		}
	}

	@Override
	public WaveData decode(File file) throws IOException {
		try (WavFile w = WavFile.openWavFile(file)) {
			int frames = Math.toIntExact(w.getNumFrames());
			int count = Math.toIntExact(w.getFramesRemaining());

			return PcmStaging.stage(w.getNumChannels(), frames, (int) w.getSampleRate(),
					new PcmStaging.Fill() {
						@Override
						public void floats(FloatBuffer staging) throws IOException {
							w.readFrames(staging, frames, count);
						}

						@Override
						public void doubles(DoubleBuffer staging) throws IOException {
							w.readFrames(staging, frames, count);
						}
					});
		}
	}
}
