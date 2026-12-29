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

import com.fasterxml.jackson.databind.JsonNode;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.WeightGroup;
import org.almostrealism.time.SpectrogramFeatures;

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
public class Qwen3OmniAudioConfig implements SpectrogramFeatures {

	/** Sample rate of the waveform the features are computed from, Whisper's 16 kHz. */
	public static final int WHISPER_SAMPLE_RATE = 16000;

	/** Window and FFT length of Whisper's features. */
	public static final int WHISPER_FFT_SIZE = 400;

	/** Number of samples between the centers of Whisper's feature frames. */
	public static final int WHISPER_HOP_SIZE = 160;

	/** Number of mel bands of the features. */
	public final int bands;

	/** Sample rate of the waveform the features are computed from, in Hz. */
	public final int sampleRate;

	/** Window and FFT length of the features, in samples. */
	public final int fftSize;

	/** Number of samples between the centers of feature frames. */
	public final int hopSize;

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
	 * Creates a configuration from explicit sizes, for features computed as Whisper computes them:
	 * from a {@link #WHISPER_SAMPLE_RATE 16 kHz} waveform, {@link #WHISPER_FFT_SIZE 400}-sample
	 * windows every {@link #WHISPER_HOP_SIZE 160} samples.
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
		this(WHISPER_SAMPLE_RATE, WHISPER_FFT_SIZE, WHISPER_HOP_SIZE,
				bands, chunkFrames, channels, width, heads, windowChunks, output);
	}

	/**
	 * Creates a configuration from explicit sizes and feature parameters.
	 *
	 * @param sampleRate   sample rate of the waveform, in Hz
	 * @param fftSize      window and FFT length of the features
	 * @param hopSize      number of samples between feature frames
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
	public Qwen3OmniAudioConfig(int sampleRate, int fftSize, int hopSize, int bands, int chunkFrames,
								int channels, int width, int heads, int windowChunks, int output) {
		if (sampleRate <= 0 || fftSize <= 0 || hopSize <= 0 || bands <= 0 || chunkFrames <= 0
				|| channels <= 0 || width <= 0 || heads <= 0 || windowChunks <= 0 || output <= 0) {
			throw new IllegalArgumentException("Every size of an audio encoder must be positive");
		} else if (width % heads != 0) {
			throw new IllegalArgumentException(heads + " heads do not divide a width of " + width);
		}

		this.sampleRate = sampleRate;
		this.fftSize = fftSize;
		this.hopSize = hopSize;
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
	 * Reads a configuration from the audio tower's weights, as
	 * {@link #fromCheckpoint(WeightGroup, int, int, int, int)} does, taking what the weights do not
	 * show from the encoder's section of the checkpoint's {@code config.json} (the
	 * {@code audio_config} of a Qwen3-Omni {@code thinker_config}): {@code num_mel_bins},
	 * {@code encoder_attention_heads}, {@code n_window} and {@code n_window_infer}.
	 *
	 * @param weights the audio tower's weights
	 * @param encoder the encoder's section of {@code config.json}
	 * @return the configuration
	 * @throws IllegalArgumentException if a field is absent or is not an integer
	 */
	public static Qwen3OmniAudioConfig fromCheckpoint(WeightGroup weights, JsonNode encoder) {
		return fromCheckpoint(weights, CheckpointJson.integer(encoder, "num_mel_bins"),
				CheckpointJson.integer(encoder, "encoder_attention_heads"),
				CheckpointJson.integer(encoder, "n_window"), CheckpointJson.integer(encoder, "n_window_infer"));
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
	 * Returns the number of feature frames a waveform of the given length yields: one for every
	 * {@link #hopSize} samples, the partial hop at the end dropped.
	 *
	 * @param samples the number of samples of the waveform, at {@link #sampleRate}
	 * @return the number of feature frames
	 */
	public int frames(int samples) {
		return samples / hopSize;
	}

	/**
	 * Returns the fewest samples a waveform must have for its {@link #features features}: one hop,
	 * and one more than the {@code fftSize / 2} samples it is reflect-padded by. A caller that takes
	 * clips of any length can tell from it that a clip is too short before asking about it.
	 *
	 * @return the fewest samples, at {@link #sampleRate}
	 */
	public int minSamples() {
		return Math.max(hopSize, fftSize / 2 + 1);
	}

	/**
	 * Returns the encoder's input for a waveform: its
	 * {@link #whisperLogMelSpectrogram Whisper features}, {@code [bands, frames(samples)]},
	 * zero-padded to {@link #inputShape(int)}.
	 *
	 * @param waveform the mono waveform at {@link #sampleRate}, of at least {@link #minSamples()}
	 *                 samples
	 * @return the producer of the encoder's input
	 * @throws IllegalArgumentException if the waveform is shorter than that
	 */
	public CollectionProducer features(Producer<PackedCollection> waveform) {
		int frames = frames(shape(waveform).getTotalSize());
		return pad(inputShape(frames),
				whisperLogMelSpectrogram(fftSize, hopSize, sampleRate, bands, waveform), 0, 0);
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
		return String.format("Qwen3OmniAudioConfig{sampleRate=%d, fftSize=%d, hopSize=%d, bands=%d,"
						+ " chunkFrames=%d, chunkRows=%d, channels=%d, width=%d, heads=%d, windowChunks=%d,"
						+ " output=%d}",
				sampleRate, fftSize, hopSize, bands, chunkFrames, chunkRows, channels, width, heads,
				windowChunks, output);
	}
}
