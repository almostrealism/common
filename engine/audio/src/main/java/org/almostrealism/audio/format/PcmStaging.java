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

import io.almostrealism.code.MemoryProvider;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.hardware.mem.DirectMemory;
import org.almostrealism.hardware.mem.RAM;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;

/**
 * Turns decoded samples into a {@link WaveData} through the standard ingest
 * sequence: samples land in a native-buffer staging allocation laid out as
 * {@code [channels, frames]} (channel {@code c}, frame {@code f} at index
 * {@code c * frames + f}), and the framework moves them to a device only when a
 * kernel first requires them. Every decoder stages through this class, so all
 * formats share the same memory and device-upload behaviour.
 */
public final class PcmStaging {
	/** Not instantiable. */
	private PcmStaging() { }

	/**
	 * Writes decoded samples into a staging buffer whose element width is chosen
	 * by the native memory provider.
	 */
	public interface Fill {
		/**
		 * Writes samples into a single-precision staging buffer.
		 *
		 * @param staging the buffer, indexed {@code channel * frames + frame}
		 * @throws IOException if the samples cannot be read
		 */
		void floats(FloatBuffer staging) throws IOException;

		/**
		 * Writes samples into a double-precision staging buffer.
		 *
		 * @param staging the buffer, indexed {@code channel * frames + frame}
		 * @throws IOException if the samples cannot be read
		 */
		void doubles(DoubleBuffer staging) throws IOException;
	}

	/**
	 * Allocates a staging buffer, lets {@code fill} write the samples into it and
	 * wraps it as a {@link WaveData}.
	 *
	 * @param channels   number of channels
	 * @param frames     number of frames per channel
	 * @param sampleRate sample rate in Hz
	 * @param fill       writes the samples
	 * @return the staged audio
	 * @throws IOException if {@code fill} fails
	 */
	public static WaveData stage(int channels, int frames, int sampleRate, Fill fill) throws IOException {
		int total = Math.multiplyExact(channels, frames);

		MemoryProvider<? extends RAM> provider =
				Hardware.getLocalHardware().getNativeBufferMemoryProvider();
		RAM mem = provider.allocate(total);
		ByteBuffer staging = ((DirectMemory) mem).asByteBuffer();

		if (provider.getNumberSize() == 4) {
			fill.floats(staging.asFloatBuffer());
		} else {
			fill.doubles(staging.asDoubleBuffer());
		}

		TraversalPolicy shape = new TraversalPolicy(channels, frames);
		PackedCollection in = new PackedCollection(shape, shape.getTraversalAxis(),
				Bytes.of(mem, total), 0);
		return new WaveData(in, sampleRate);
	}

	/**
	 * Stages planar samples already decoded on the host.
	 *
	 * @param samples    normalised samples indexed {@code [channel][frame]}; every
	 *                   channel has the same length
	 * @param sampleRate sample rate in Hz
	 * @return the staged audio
	 * @throws IOException never in practice; declared because staging is shared
	 *                     with streaming decoders
	 */
	public static WaveData stage(float[][] samples, int sampleRate) throws IOException {
		int frames = samples.length == 0 ? 0 : samples[0].length;

		return stage(samples.length, frames, sampleRate, new Fill() {
			@Override
			public void floats(FloatBuffer staging) {
				for (int c = 0; c < samples.length; c++) {
					staging.put(c * frames, samples[c]);
				}
			}

			@Override
			public void doubles(DoubleBuffer staging) {
				for (int c = 0; c < samples.length; c++) {
					float[] channel = samples[c];
					int offset = c * frames;
					for (int f = 0; f < frames; f++) {
						staging.put(offset + f, channel[f]);
					}
				}
			}
		});
	}
}
