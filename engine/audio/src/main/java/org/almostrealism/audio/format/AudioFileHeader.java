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

/**
 * The stream properties of an audio file, read without decoding its samples:
 * the native sample rate, the native channel count and the number of frames a
 * full decode of the file produces.
 *
 * <p>The frame count is authoritative: for every supported format it equals the
 * number of frames {@link AudioFileDecoder#decode(java.io.File)} returns for the
 * same file, so code that sizes buffers from the header before loading never
 * truncates or over-allocates.</p>
 */
public final class AudioFileHeader {
	/** Native sample rate in Hz. */
	private final int sampleRate;

	/** Native channel count. */
	private final int channels;

	/** Number of frames (samples per channel) a full decode produces. */
	private final long frames;

	/**
	 * Creates a header. Values are recorded as the file declares them; a
	 * non-positive sample rate is not rejected here, so callers apply the
	 * readability rule of {@link org.almostrealism.audio.data.WaveDataProvider#isReadable()}
	 * (a readable file has a positive rate) the same way for every format.
	 *
	 * @param sampleRate native sample rate in Hz
	 * @param channels   native channel count
	 * @param frames     number of frames a full decode produces
	 */
	public AudioFileHeader(int sampleRate, int channels, long frames) {
		this.sampleRate = sampleRate;
		this.channels = channels;
		this.frames = frames;
	}

	/**
	 * Returns the native sample rate.
	 *
	 * @return the sample rate in Hz
	 */
	public int getSampleRate() { return sampleRate; }

	/**
	 * Returns the native channel count.
	 *
	 * @return the number of channels
	 */
	public int getChannelCount() { return channels; }

	/**
	 * Returns the number of frames a full decode of the file produces.
	 *
	 * @return the frame count
	 */
	public long getFrameCount() { return frames; }

	/**
	 * Returns the duration of the decoded audio.
	 *
	 * @return the duration in seconds
	 */
	public double getDuration() { return ((double) frames) / sampleRate; }

	@Override
	public String toString() {
		return "AudioFileHeader[" + sampleRate + " Hz, " + channels + " ch, " + frames + " frames]";
	}
}
