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

package org.almostrealism.ml.qwen3;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.model.WeightGroup;

import java.util.HashMap;
import java.util.Map;

/**
 * Configuration of the audio encoder of a Qwen3-Omni model, computed by
 * {@code /pdsl/qwen3_omni_audio.pdsl}, and the layout of one clip's features for it.
 *
 * <p>The encoder reads log-mel features in chunks of {@link #chunkFrames} frames, downsamples each
 * chunk to {@link #chunkRows} positions, and attends within windows of {@link #windowChunks}
 * chunks. A clip of {@code frames} frames yields {@link #positions(int)} positions, which the
 * text decoder takes in place of as many audio placeholder tokens. The model file is built for one
 * clip length at a time: {@link #toPdslSettings(int)} gives its sizes, the features are
 * zero-padded to {@link #paddedFrames(int)}, and {@link #keyMask(int)} marks the positions the
 * clip's own frames produce.</p>
 */
public class Qwen3OmniAudioConfig implements CollectionFeatures {

	/** Number of mel bands of the features. */
	public final int bands;

	/** Number of frames in each chunk the features are cut into. */
	public final int chunkFrames;

	/** Number of positions a full chunk is downsampled to. */
	public final int chunkRows;

	/** Number of output channels of the downsampling convolutions. */
	public final int channels;

	/** Width of the encoder's layers. */
	public final int width;

	/** Number of attention heads. */
	public final int heads;

	/** Number of chunks in each attention window. */
	public final int windowChunks;

	/** Width of the encoder's output, the decoder's residual stream. */
	public final int output;

	/**
	 * Creates a configuration from explicit sizes.
	 *
	 * @param bands        number of mel bands of the features
	 * @param chunkFrames  number of frames in each chunk
	 * @param channels     number of output channels of the downsampling convolutions
	 * @param width        width of the encoder's layers
	 * @param heads        number of attention heads
	 * @param windowChunks number of chunks in each attention window
	 * @param output       width of the encoder's output
	 * @throws IllegalArgumentException if a size is not positive, or the heads do not divide the
	 *                                  width
	 */
	public Qwen3OmniAudioConfig(int bands, int chunkFrames, int channels, int width, int heads,
								int windowChunks, int output) {
		if (bands <= 0 || chunkFrames <= 0 || channels <= 0 || width <= 0 || heads <= 0
				|| windowChunks <= 0 || output <= 0) {
			throw new IllegalArgumentException("Every size of an audio encoder must be positive");
		} else if (width % heads != 0) {
			throw new IllegalArgumentException(heads + " heads do not divide a width of " + width);
		}

		this.bands = bands;
		this.chunkFrames = chunkFrames;
		this.chunkRows = downsampled(chunkFrames);
		this.channels = channels;
		this.width = width;
		this.heads = heads;
		this.windowChunks = windowChunks;
		this.output = output;
	}

	/**
	 * Reads a configuration's sizes from the audio tower's weights, given what the weights do not
	 * show: the features' band count, the number of heads, and the chunk and window lengths of the
	 * published configuration ({@code n_window} is half a chunk, {@code n_window_infer} a window,
	 * both in frames).
	 *
	 * @param weights      the audio tower's weights ({@code conv2d1}, {@code conv_out},
	 *                     {@code proj2}, ...)
	 * @param bands        number of mel bands of the features
	 * @param heads        number of attention heads
	 * @param nWindow      half the number of frames in a chunk
	 * @param nWindowInfer number of frames in an attention window
	 * @return the configuration
	 * @throws IllegalArgumentException if a weight the sizes are read from is missing, a window
	 *                                  length is not positive, or a window is not a whole number
	 *                                  of chunks
	 */
	public static Qwen3OmniAudioConfig fromCheckpoint(WeightGroup weights, int bands, int heads,
													  int nWindow, int nWindowInfer) {
		if (nWindow <= 0) {
			throw new IllegalArgumentException("A chunk must be at least one frame, not " + nWindow
					+ " half-chunk frames");
		}

		int chunkFrames = 2 * nWindow;
		if (nWindowInfer % chunkFrames != 0) {
			throw new IllegalArgumentException("A window of " + nWindowInfer
					+ " frames is not a whole number of " + chunkFrames + "-frame chunks");
		}

		return new Qwen3OmniAudioConfig(bands, chunkFrames,
				weights.require("conv2d1.weight").getShape().length(0),
				weights.require("conv_out.weight").getShape().length(0), heads,
				nWindowInfer / chunkFrames,
				weights.require("proj2.weight").getShape().length(0));
	}

	/**
	 * Returns how many positions the three stride-2 downsampling convolutions leave of a length:
	 * each halves it, rounding up.
	 *
	 * @param length the number of frames or bands
	 * @return the downsampled length
	 */
	private static int downsampled(int length) {
		for (int i = 0; i < 3; i++) {
			length = (length + 1) / 2;
		}
		return length;
	}

	/**
	 * Returns the number of positions the encoder produces for a clip: {@link #chunkRows} for each
	 * full chunk and the downsampled length of the last, partial chunk. This is the number of audio
	 * placeholder tokens a prompt holds for the clip.
	 *
	 * @param frames the clip's number of feature frames
	 * @return the number of positions
	 */
	public int positions(int frames) {
		int partial = frames % chunkFrames;
		return (frames / chunkFrames) * chunkRows + (partial == 0 ? 0 : downsampled(partial));
	}

	/**
	 * Returns the number of attention windows a clip's chunks fill, the last of them partly.
	 *
	 * @param frames the clip's number of feature frames
	 * @return the number of windows
	 */
	public int windows(int frames) {
		int window = windowChunks * chunkFrames;
		return (frames + window - 1) / window;
	}

	/**
	 * Returns the number of frames a clip's features are zero-padded to: a whole number of
	 * windows.
	 *
	 * @param frames the clip's number of feature frames
	 * @return the padded number of frames
	 */
	public int paddedFrames(int frames) {
		return windows(frames) * windowChunks * chunkFrames;
	}

	/**
	 * Returns the shape of the encoder's input for a clip: its features, padded, band-major.
	 *
	 * @param frames the clip's number of feature frames
	 * @return {@code [bands, paddedFrames(frames)]}
	 */
	public TraversalPolicy inputShape(int frames) {
		return new TraversalPolicy(bands, paddedFrames(frames));
	}

	/**
	 * Returns the key mask of a clip: one for each position its own frames produce, which are the
	 * first {@link #positions(int)} positions, and zero for those of padding.
	 *
	 * @param frames the clip's number of feature frames
	 * @return the producer of the {@code [windows, windowChunks * chunkRows]} mask
	 */
	public CollectionProducer keyMask(int frames) {
		int windows = windows(frames);
		int rows = windowChunks * chunkRows;
		return greaterThan(c((double) positions(frames)), integers(0, windows * rows), c(1.0), c(0.0))
				.reshape(shape(windows, rows));
	}

	/**
	 * Returns the {@code settings} of {@code /pdsl/qwen3_omni_audio.pdsl} for a clip: bands,
	 * chunks, chunk_frames, chunk_rows, downsampled_features, width, heads, windows, window_rows,
	 * positions and output.
	 *
	 * @param frames the clip's number of feature frames
	 * @return a mutable map from entry name to value
	 */
	public Map<String, Object> toPdslSettings(int frames) {
		Map<String, Object> settings = new HashMap<>();
		settings.put("bands", bands);
		settings.put("chunks", paddedFrames(frames) / chunkFrames);
		settings.put("chunk_frames", chunkFrames);
		settings.put("chunk_rows", chunkRows);
		settings.put("downsampled_features", channels * downsampled(bands));
		settings.put("width", width);
		settings.put("heads", heads);
		settings.put("windows", windows(frames));
		settings.put("window_rows", windowChunks * chunkRows);
		settings.put("positions", positions(frames));
		settings.put("output", output);
		return settings;
	}

	@Override
	public String toString() {
		return String.format("Qwen3OmniAudioConfig{bands=%d, chunkFrames=%d, chunkRows=%d, channels=%d,"
						+ " width=%d, heads=%d, windowChunks=%d, output=%d}",
				bands, chunkFrames, chunkRows, channels, width, heads, windowChunks, output);
	}
}
