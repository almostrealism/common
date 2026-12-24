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

package org.almostrealism.time;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Input;
import org.almostrealism.time.computations.WindowComputation;

import java.util.function.Consumer;

/**
 * A phase-vocoder time-stretch that consumes a signal in pieces of any size and produces the
 * stretched signal block by block, with a fixed amount of device memory and a fixed set of compiled
 * kernels however long the signal is. Fed a whole signal and {@linkplain #finish() finished}, it
 * produces the same samples as the whole-signal {@link ResynthesisFeatures#phaseVocoder phaseVocoder}
 * followed by {@link ResynthesisFeatures#istft istft} on that signal, up to floating-point rounding,
 * because both run the same per-block stages.
 *
 * <h2>Blocks and carried state</h2>
 * <p>The signal is analysed with a Hann window of {@code fftSize} samples, with the analysis frames
 * centred on the samples {@code k * analysisHop}, and resynthesised at {@code synthesisHop}, so
 * source time {@code t} is output time {@code t * synthesisHop / analysisHop}. Frames are processed
 * {@code blockFrames} at a time. Each block is three computations, one per buffer that must outlive
 * it: the synthesis phases ({@link ResynthesisFeatures#phaseVocoderPhase}) of the block, from the
 * STFT of the block and its {@link ResynthesisFeatures#PHASE_VOCODER_CONTEXT} context frames in
 * {@linkplain SpectralFeatures#polar polar form} and its segment starts
 * ({@link ResynthesisFeatures#phaseVocoderSegments}); the overlap-add of the block's synthesis
 * frames, built from the {@linkplain ResynthesisFeatures#phaseVocoderLock phase-locked} synthesis
 * phases, into the running accumulator ({@link ResynthesisFeatures#overlapAccumulate}); and the
 * normalisation of the samples the block completed ({@link ResynthesisFeatures#normalizedOverlap}).
 * Two pieces of state cross from one block to the next, both on the device: the synthesis phase of
 * the block's last frame, wrapped to the principal interval so it never grows, and the overlap-add
 * accumulator of the samples later frames still reach. The computations depend only on the frame
 * size, the hops and the block size, so every block, and every stream with the same configuration,
 * runs the same compiled kernels.</p>
 *
 * <h2>Where the host loop stops</h2>
 * <p>Each block is a step boundary: the host decides only when a block is ready and where its input
 * and output lie. It copies the incoming samples into a fixed-size input window, runs the block's
 * computations when the window is full, slides the window by one block of input and hands the
 * completed output samples to the consumer. Every operation on a sample, a bin or a frame happens
 * in the kernels.</p>
 *
 * <h2>Latency</h2>
 * <p>A block can run only when every frame in it has been received, so the output lags the input.
 * The first output sample is produced once {@link #getInputLatency()} samples have been pushed;
 * after that a block of {@code blockFrames * synthesisHop} output samples is produced for every
 * {@code blockFrames * analysisHop} input samples. With {@code blockFrames} of one this is the
 * phase vocoder's inherent latency, about {@code fftSize} plus one hop; larger blocks trade
 * latency for fewer kernel launches.</p>
 *
 * @author Michael Murray
 */
public class StreamingPhaseVocoder implements ResynthesisFeatures, Destroyable {
	/** The default number of frames each block processes. */
	public static final int DEFAULT_BLOCK_FRAMES = 32;

	/** The analysis and synthesis frame size. */
	private final int fftSize;

	/** The analysis hop, in samples. */
	private final int analysisHop;

	/** The synthesis hop, in samples. */
	private final int synthesisHop;

	/** The number of target frames in each block. */
	private final int blockFrames;

	/** The number of analysis samples one block reads: its context and target frames' span. */
	private final int inputLength;

	/** The number of samples in the overlap-add accumulator. */
	private final int accumulatorLength;

	/** Where completed output samples are delivered. */
	private final Consumer<PackedCollection> output;

	/** The compiled kernels of this configuration. */
	private final Kernels kernels;

	/** The two input windows, alternately filled and slid into each other. */
	private final PackedCollection[] input;

	/** The synthesis phases, in turns, of the current and previous blocks, alternately written. */
	private final PackedCollection[] synthesisPhase;

	/** The overlap-add accumulators of the current and previous blocks, alternately written. */
	private final PackedCollection[] accumulator;

	/** The samples the current block completed. */
	private final PackedCollection completed;

	/** The index, within the whole signal, of the current block's first frame. */
	private final PackedCollection firstFrame;

	/** The number of frames of the whole signal, unbounded until the signal is finished. */
	private final PackedCollection frameCount;

	/** A silent input window, copied in to run past the end of the signal. */
	private final PackedCollection silence;

	/** The input window currently being filled. */
	private int current;

	/** The number of samples in the current input window. */
	private int buffered;

	/** Which of the alternating phase and accumulator buffers the next block writes. */
	private int parity;

	/** The number of blocks processed. */
	private long blocks;

	/** The number of signal samples received. */
	private long received;

	/** The number of leading output samples still to be dropped (the analysis window's half-frame delay). */
	private long skip;

	/** The number of output samples delivered. */
	private long emitted;

	/** The number of output samples to deliver in total, known once the signal is finished. */
	private long limit = Long.MAX_VALUE;

	/**
	 * Creates a stream with the {@link #DEFAULT_BLOCK_FRAMES default block size}.
	 *
	 * @param fftSize      the frame size, a power of two
	 * @param analysisHop  the analysis hop, in samples
	 * @param synthesisHop the synthesis hop, in samples, at most {@code fftSize / 2}
	 * @param output       receives each run of completed output samples; the collection is a view
	 *                     that is only valid during the call
	 */
	public StreamingPhaseVocoder(int fftSize, int analysisHop, int synthesisHop, Consumer<PackedCollection> output) {
		this(fftSize, analysisHop, synthesisHop, DEFAULT_BLOCK_FRAMES, output);
	}

	/**
	 * Creates a stream.
	 *
	 * @param fftSize      the frame size, a power of two
	 * @param analysisHop  the analysis hop, in samples
	 * @param synthesisHop the synthesis hop, in samples, at most {@code fftSize / 2}
	 * @param blockFrames  the number of frames each block processes
	 * @param output       receives each run of completed output samples; the collection is a view
	 *                     that is only valid during the call
	 * @throws IllegalArgumentException if a hop is not positive, the analysis hop exceeds the frame,
	 *                                  the synthesis hop exceeds half the frame, or the block is empty
	 */
	public StreamingPhaseVocoder(int fftSize, int analysisHop, int synthesisHop, int blockFrames,
								 Consumer<PackedCollection> output) {
		this(fftSize, analysisHop, synthesisHop, blockFrames,
				ResynthesisFeatures.defaultPhaseLockRadius(fftSize), output);
	}

	/**
	 * Creates a stream with a given {@linkplain ResynthesisFeatures#phaseVocoderLock phase-locking}
	 * radius.
	 *
	 * @param fftSize      the frame size, a power of two
	 * @param analysisHop  the analysis hop, in samples
	 * @param synthesisHop the synthesis hop, in samples, at most {@code fftSize / 2}
	 * @param blockFrames  the number of frames each block processes
	 * @param lockRadius   the farthest, in bins, a bin's phase is locked to a spectral peak, or zero to
	 *                     propagate every bin's phase independently
	 * @param output       receives each run of completed output samples; the collection is a view
	 *                     that is only valid during the call
	 * @throws IllegalArgumentException if a hop is not positive, the analysis hop exceeds the frame,
	 *                                  the synthesis hop exceeds half the frame, the block is empty or
	 *                                  the radius is negative
	 */
	public StreamingPhaseVocoder(int fftSize, int analysisHop, int synthesisHop, int blockFrames,
								 int lockRadius, Consumer<PackedCollection> output) {
		if (analysisHop <= 0 || synthesisHop <= 0 || analysisHop > fftSize || 2 * synthesisHop > fftSize
				|| blockFrames <= 0 || lockRadius < 0) {
			throw new IllegalArgumentException("Invalid stream: frame " + fftSize + ", analysis hop " + analysisHop
					+ ", synthesis hop " + synthesisHop + ", block " + blockFrames + ", lock radius " + lockRadius);
		}

		this.fftSize = fftSize;
		this.analysisHop = analysisHop;
		this.synthesisHop = synthesisHop;
		this.blockFrames = blockFrames;
		this.inputLength = (PHASE_VOCODER_CONTEXT + blockFrames - 1) * analysisHop + fftSize;
		this.accumulatorLength = (blockFrames - 1) * synthesisHop + fftSize;
		this.output = output;
		this.kernels = new Kernels(fftSize, analysisHop, synthesisHop, blockFrames, lockRadius);

		this.input = new PackedCollection[] {
				new PackedCollection(shape(inputLength)), new PackedCollection(shape(inputLength)) };
		this.synthesisPhase = new PackedCollection[] {
				new PackedCollection(shape(blockFrames, fftSize)), new PackedCollection(shape(blockFrames, fftSize)) };
		this.accumulator = new PackedCollection[] {
				new PackedCollection(shape(accumulatorLength, 2)), new PackedCollection(shape(accumulatorLength, 2)) };
		this.completed = new PackedCollection(shape(blockFrames * synthesisHop));
		this.firstFrame = new PackedCollection(shape(1));
		this.frameCount = new PackedCollection(shape(1)).fill(Integer.MAX_VALUE);
		this.silence = new PackedCollection(shape(inputLength));

		this.buffered = fftSize / 2 + PHASE_VOCODER_CONTEXT * analysisHop;
		this.skip = fftSize / 2;
	}

	/**
	 * Returns the number of samples that must be pushed before the first output sample is produced:
	 * the span of the first block's frames, less the half frame of silence that centres the first
	 * analysis frame on the first sample.
	 *
	 * @return the input latency, in samples
	 */
	public int getInputLatency() {
		return (blockFrames - 1) * analysisHop + fftSize / 2;
	}

	/** Returns the number of signal samples received so far. */
	public long getReceivedCount() {
		return received;
	}

	/** Returns the number of output samples delivered so far. */
	public long getEmittedCount() {
		return emitted;
	}

	/**
	 * Pushes every sample of a collection into the stream.
	 *
	 * @param samples the samples, in order
	 */
	public void push(PackedCollection samples) {
		push(samples, 0, samples.getMemLength());
	}

	/**
	 * Pushes a run of samples into the stream, processing every block that becomes complete and
	 * delivering the output samples it completes.
	 *
	 * @param samples the collection holding the samples
	 * @param offset  the position of the first sample in {@code samples}
	 * @param count   the number of samples
	 * @throws IllegalStateException if the stream has been {@linkplain #finish() finished}
	 */
	public void push(PackedCollection samples, int offset, int count) {
		if (limit != Long.MAX_VALUE) {
			throw new IllegalStateException("The stream has been finished");
		}

		int position = 0;
		while (position < count) {
			int n = Math.min(count - position, inputLength - buffered);
			input[current].setFrom(buffered, samples, offset + position, n);
			buffered += n;
			position += n;
			if (buffered == inputLength) {
				processBlock();
			}
		}
		received += count;
	}

	/**
	 * Ends the signal and delivers the rest of the output, so that the output holds
	 * {@code round(received * synthesisHop / analysisHop)} samples (at least one).
	 */
	public void finish() {
		finish(Math.max(1, Math.round(received * (double) synthesisHop / analysisHop)));
	}

	/**
	 * Ends the signal and delivers the rest of the output, up to {@code outputLength} samples in all.
	 * Frames that start after the last sample are silent, exactly as the whole-signal stretch has no
	 * such frames, and the input past the end of the signal is silent.
	 *
	 * @param outputLength the total number of output samples to deliver
	 * @throws IllegalArgumentException if fewer samples than this have already been delivered
	 */
	public void finish(long outputLength) {
		if (outputLength < emitted) {
			throw new IllegalArgumentException(emitted + " samples were already delivered, more than " + outputLength);
		}

		limit = outputLength;
		frameCount.fill((received + analysisHop - 1) / analysisHop + 1);
		while (emitted < limit) {
			input[current].setFrom(buffered, silence, 0, inputLength - buffered);
			buffered = inputLength;
			processBlock();
		}
	}

	/**
	 * Runs one block over the full input window: updates the two pieces of carried state, then
	 * normalises the samples the block completed, delivers them, and slides the input window forward
	 * by one block.
	 */
	private void processBlock() {
		int previous = 1 - parity;
		firstFrame.fill(blocks * blockFrames);
		kernels.rephase.into(synthesisPhase[parity]).evaluate(input[current], firstFrame,
				synthesisPhase[previous].range(shape(fftSize), (blockFrames - 1) * fftSize));
		kernels.accumulate.into(accumulator[parity]).evaluate(accumulator[previous], input[current],
				synthesisPhase[parity], firstFrame, frameCount);
		kernels.normalize.into(completed).evaluate(accumulator[parity]);
		deliver();

		int advance = blockFrames * analysisHop;
		input[previousWindow()].setFrom(0, input[current], advance, inputLength - advance);
		current = previousWindow();
		buffered = inputLength - advance;
		parity = previous;
		blocks++;
	}

	/** Returns the index of the input window that is not currently being filled. */
	private int previousWindow() {
		return 1 - current;
	}

	/**
	 * Delivers the samples the current block completed, after dropping any that precede the first
	 * output sample and any past the output length.
	 */
	private void deliver() {
		int size = blockFrames * synthesisHop;
		int start = (int) Math.min(skip, size);
		skip -= start;
		long count = Math.min(size - start, limit - emitted);
		if (count > 0) {
			output.accept(completed.range(shape((int) count), start));
			emitted += count;
		}
	}

	@Override
	public void destroy() {
		for (PackedCollection buffer : new PackedCollection[] { input[0], input[1], synthesisPhase[0],
				synthesisPhase[1], accumulator[0], accumulator[1], completed, firstFrame, frameCount, silence }) {
			buffer.destroy();
		}
	}

	/**
	 * The three computations of one stream configuration, built from its frame size, hops and
	 * block size with each operand a kernel argument, so that the same computations serve every
	 * block. Each one produces a buffer the host must hold between them: the synthesis phases and the
	 * accumulator, which the next block reads, and the completed samples, which are delivered. The
	 * analysis of the input window and the segment starts are part of the computations that read
	 * them, and {@link Process#optimize} decides how each is split into kernels. Structurally
	 * identical computations of another stream reuse the compiled kernels through the framework's
	 * instruction cache.
	 */
	private static final class Kernels implements ResynthesisFeatures {
		/** The synthesis phases of one block, from its input window and the carried phase. */
		private final Evaluable<? extends PackedCollection> rephase;

		/** The overlap-add of one block into the shifted previous accumulator. */
		private final Evaluable<? extends PackedCollection> accumulate;

		/** The normalisation of the samples one block completed. */
		private final Evaluable<? extends PackedCollection> normalize;

		/**
		 * Compiles the kernels of one configuration.
		 *
		 * @param fftSize      the frame size
		 * @param analysisHop  the analysis hop, in samples
		 * @param synthesisHop the synthesis hop, in samples
		 * @param blockFrames  the number of target frames in each block
		 * @param lockRadius   the phase-locking radius, or zero for none
		 */
		Kernels(int fftSize, int analysisHop, int synthesisHop, int blockFrames, int lockRadius) {
			TraversalPolicy accumulatorShape = shape((blockFrames - 1) * synthesisHop + fftSize, 2);

			Producer<PackedCollection> analysed = analysis(fftSize, analysisHop, blockFrames, 0);
			rephase = compile(phaseVocoderPhase(analysed,
					phaseVocoderSegments(analysed, Input.value(shape(1), 1)),
					Input.value(shape(fftSize), 2), analysisHop, synthesisHop));

			Producer<PackedCollection> position = Input.value(shape(1), 3);
			Producer<PackedCollection> count = Input.value(shape(1), 4);
			Producer<PackedCollection> polarFrames = analysis(fftSize, analysisHop, blockFrames, 1);
			Producer<PackedCollection> phase = Input.value(shape(blockFrames, fftSize), 2);
			Producer<PackedCollection> synthesis = phaseVocoderSpectra(polarFrames, lockRadius == 0 ? phase
					: phaseVocoderLock(polarFrames, phase, lockRadius, PHASE_LOCK_TOLERANCE), position, count);
			accumulate = compile(overlapAccumulate(Input.value(accumulatorShape, 0), synthesis,
					position, count, WindowComputation.Type.HANN, WindowComputation.Type.HANN, synthesisHop));
			normalize = compile(normalizedOverlap(Input.value(accumulatorShape, 0), blockFrames * synthesisHop));
		}

		/**
		 * Describes the STFT, in polar form, of the context and target frames of the input window
		 * passed as a kernel argument.
		 *
		 * @param fftSize     the frame size
		 * @param analysisHop the analysis hop, in samples
		 * @param blockFrames the number of target frames in each block
		 * @param argument    the index of the kernel argument holding the input window
		 * @return the analysis spectra, shaped {@code [PHASE_VOCODER_CONTEXT + blockFrames, fftSize, 2]}
		 */
		private CollectionProducer analysis(int fftSize, int analysisHop, int blockFrames, int argument) {
			int frames = PHASE_VOCODER_CONTEXT + blockFrames;
			int inputLength = (frames - 1) * analysisHop + fftSize;
			return polar(stft(fftSize, analysisHop, WindowComputation.Type.HANN,
					Input.value(shape(inputLength), argument), frames));
		}

		/**
		 * Optimises and compiles a block computation.
		 *
		 * @param computation the computation
		 * @return its compiled form
		 */
		private Evaluable<? extends PackedCollection> compile(Producer<PackedCollection> computation) {
			return Process.optimized(computation).get();
		}
	}
}
