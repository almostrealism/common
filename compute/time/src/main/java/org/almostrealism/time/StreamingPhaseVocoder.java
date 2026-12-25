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
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Setup;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.time.computations.WindowComputation;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * A phase-vocoder time-stretch that consumes a signal in pieces of any size and produces the
 * stretched signal block by block, with a fixed amount of device memory and a fixed set of compiled
 * kernels however long the signal is. Fed a whole signal and {@linkplain #finish() finished}, it
 * produces the same samples as the whole-signal {@link ResynthesisFeatures#phaseVocoder phaseVocoder}
 * followed by {@link ResynthesisFeatures#istft istft} on that signal, up to floating-point rounding,
 * because both run the same per-block stages.
 *
 * <h2>One step is one block</h2>
 * <p>The stream is a recurrent system: a {@link Temporal} whose {@link #tick()} describes one block
 * of {@code blockFrames} frames, stepped by a {@link SimulationRunner}, which owns the loop, the
 * device-resident block counter and the dispatch. The signal is analysed with a Hann window of
 * {@code fftSize} samples, with the analysis frames centred on the samples {@code k * analysisHop},
 * and resynthesised at {@code synthesisHop}, so source time {@code t} is output time
 * {@code t * synthesisHop / analysisHop}. Four pieces of state cross from one block to the next, all
 * on the device: the analysis of the block's last {@link ResynthesisFeatures#PHASE_VOCODER_CONTEXT}
 * frames, in {@linkplain SpectralFeatures#polar polar form}, so each frame is transformed once; the
 * synthesis phase of its last frame, wrapped to the principal interval so it never grows; the
 * overlap-add accumulator of the samples later frames still reach; and the input samples later
 * frames still read. The tick depends only on the frame size, the hops and the block size.</p>
 *
 * <h2>Where the host stops</h2>
 * <p>The host decides only how many blocks the samples it holds complete. At the boundary before
 * each step it hands the samples the previous block completed to the consumer and copies the next
 * samples into the input window. Every operation on a sample, a bin or a frame happens in the
 * tick.</p>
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
public class StreamingPhaseVocoder implements Temporal, Setup, ResynthesisFeatures, Destroyable {
	/** The default number of frames each block processes. */
	public static final int DEFAULT_BLOCK_FRAMES = 32;

	/** The analysis and synthesis frame size. */
	private final int fftSize;

	/** The analysis hop, in samples. */
	private final int analysisHop;

	/** The synthesis hop, in samples. */
	private final int synthesisHop;

	/** The number of frames in each block. */
	private final int blockFrames;

	/** The phase-locking radius, in bins, or zero for none. */
	private final int lockRadius;

	/** Where completed output samples are delivered. */
	private final Consumer<PackedCollection> output;

	/** The samples the frames of the current block span. */
	private final PackedCollection input;

	/** The end of the input window, which the next block's window starts with. */
	private final PackedCollection inputTail;

	/** The polar analysis spectra of the context frames and the frames of the current block. */
	private final PackedCollection analysis;

	/** The polar analysis spectra of the frames just before the next block. */
	private final PackedCollection context;

	/** The synthesis phases, in turns, of the current block. */
	private final PackedCollection synthesisPhase;

	/** The synthesis phase, in turns, of the frame just before the next block. */
	private final PackedCollection carriedPhase;

	/** The overlap-add accumulator after the current block. */
	private final PackedCollection accumulator;

	/** The overlap-add accumulator the next block adds to. */
	private final PackedCollection carriedAccumulator;

	/** The samples the current block completed. */
	private final PackedCollection completed;

	/** The number of frames of the whole signal, unbounded until the signal is finished. */
	private final PackedCollection frameCount;

	/** The index of the current block, advanced by the {@link #runner}. */
	private final PackedCollection block;

	/** Steps this stream, one block per step. */
	private final SimulationRunner runner;

	/** The samples being pushed, or {@code null} when the signal has ended. */
	private PackedCollection source;

	/** The position in {@link #source} of the next sample to copy into the input window. */
	private int sourcePosition;

	/** The number of samples in the input window. */
	private int buffered;

	/** The number of blocks whose completed samples have been handed on. */
	private long deliveredBlocks;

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
		this.lockRadius = lockRadius;
		this.output = output;

		int inputLength = (blockFrames - 1) * analysisHop + fftSize;
		int accumulatorLength = (blockFrames - 1) * synthesisHop + fftSize;
		this.input = new PackedCollection(shape(inputLength));
		this.inputTail = analysisHop == fftSize ? null : new PackedCollection(shape(fftSize - analysisHop));
		this.analysis = new PackedCollection(shape(PHASE_VOCODER_CONTEXT + blockFrames, fftSize, 2));
		this.context = new PackedCollection(shape(PHASE_VOCODER_CONTEXT, fftSize, 2));
		this.synthesisPhase = new PackedCollection(shape(blockFrames, fftSize));
		this.carriedPhase = new PackedCollection(shape(fftSize));
		this.accumulator = new PackedCollection(shape(accumulatorLength, 2));
		this.carriedAccumulator = new PackedCollection(shape(accumulatorLength, 2));
		this.completed = new PackedCollection(shape(blockFrames * synthesisHop));
		this.frameCount = new PackedCollection(shape(1)).fill(Integer.MAX_VALUE);
		this.block = new PackedCollection(1);

		// the first frame is centred on the first sample, so half a frame of silence precedes it
		input.clear();
		this.buffered = fftSize / 2;
		this.skip = fftSize / 2;

		this.runner = new SimulationRunner(this, blockFrames * (double) analysisHop, block);
		runner.addBoundaryListener(1, this::exchange);
	}

	/**
	 * Establishes the state before the signal: the frames, the synthesis phase and the overlap-add
	 * that precede the first block are silent.
	 *
	 * @return the operation that initialises the carried state
	 */
	@Override
	public Supplier<Runnable> setup() {
		OperationList setup = new OperationList("Phase Vocoder Setup");
		for (PackedCollection carried : new PackedCollection[] { context, carriedPhase, carriedAccumulator }) {
			setup.add(a(cp(carried).each(), zeros(carried.getShape()).each()));
		}
		return setup;
	}

	/**
	 * Describes one block. The block's frames are analysed and joined to the carried context; their
	 * {@linkplain #phaseVocoderPhase synthesis phases} follow from that analysis, its
	 * {@linkplain #phaseVocoderSegments segment starts} and the carried phase; the
	 * {@linkplain #phaseVocoderLock phase-locked} synthesis frames are
	 * {@linkplain #overlapAccumulate overlap-added} to the carried accumulator, and the samples no
	 * later frame reaches are {@linkplain #normalizedOverlap normalised}. The state the next block
	 * reads is then copied from the state this block wrote, so no operation writes what it reads.
	 *
	 * @return the operations of one block
	 */
	@Override
	public Supplier<Runnable> tick() {
		int inputLength = input.getMemLength();
		CollectionProducer position = cp(block).multiply(c((double) blockFrames));
		Producer<PackedCollection> frames = cp(analysis);
		Producer<PackedCollection> phase = cp(synthesisPhase);

		OperationList tick = new OperationList("Phase Vocoder Block");
		tick.add(a("Analysis", cp(analysis).each(), concat(0, cp(context),
				polar(stft(fftSize, analysisHop, WindowComputation.Type.HANN, cp(input), blockFrames))).each()));
		tick.add(a("Synthesis Phase", cp(synthesisPhase).each(), phaseVocoderPhase(frames,
				phaseVocoderSegments(frames, position), cp(carriedPhase), analysisHop, synthesisHop).each()));

		Producer<PackedCollection> synthesis = phaseVocoderSpectra(frames, lockRadius == 0 ? phase :
				phaseVocoderLock(frames, phase, lockRadius, PHASE_LOCK_TOLERANCE), position, cp(frameCount));
		tick.add(a("Overlap Add", cp(accumulator).each(), overlapAccumulate(cp(carriedAccumulator), synthesis,
				position, cp(frameCount), WindowComputation.Type.HANN, WindowComputation.Type.HANN,
				synthesisHop).each()));
		tick.add(a("Completed Samples", cp(completed).each(),
				normalizedOverlap(cp(accumulator), blockFrames * synthesisHop).each()));

		tick.add(a("Carry Context", cp(context).each(),
				cp(analysis.range(context.getShape(), blockFrames * fftSize * 2)).each()));
		tick.add(a("Carry Phase", cp(carriedPhase).each(),
				cp(synthesisPhase.range(carriedPhase.getShape(), (blockFrames - 1) * fftSize)).each()));
		tick.add(a("Carry Overlap", cp(carriedAccumulator).each(), cp(accumulator).each()));
		if (inputTail != null) {
			TraversalPolicy tail = inputTail.getShape();
			tick.add(a("Keep Input", cp(inputTail).each(),
					cp(input.range(tail, inputLength - tail.getTotalSize())).each()));
			tick.add(a("Slide Input", cp(input.range(tail)).each(), cp(inputTail).each()));
		}
		return tick;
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

		source = samples;
		sourcePosition = offset;
		int advance = blockFrames * analysisHop;
		long beyond = (long) buffered + count - input.getMemLength();
		advance(beyond < 0 ? 0 : 1 + beyond / advance);

		int remaining = offset + count - sourcePosition;
		if (remaining > 0) {
			input.setFrom(buffered, samples, sourcePosition, remaining);
			buffered += remaining;
		}
		source = null;
		received += count;
	}

	/**
	 * Ends the signal and delivers the rest of the output, so that the output holds
	 * {@code round(received * synthesisHop / analysisHop)} samples (at least one).
	 */
	public void finish() {
		finish(stretchedLength(received, analysisHop, synthesisHop));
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
		int size = completed.getMemLength();
		advance(emitted == limit ? 0 : (skip + limit - emitted + size - 1) / size);
	}

	/**
	 * Returns the length of a signal stretched by a pair of hops: {@code round(length * synthesisHop /
	 * analysisHop)}, at least one.
	 *
	 * @param length       the number of samples of the signal
	 * @param analysisHop  the analysis hop, in samples
	 * @param synthesisHop the synthesis hop, in samples
	 * @return the number of samples of the stretched signal
	 */
	public static long stretchedLength(long length, int analysisHop, int synthesisHop) {
		return Math.max(1, Math.round(length * (double) synthesisHop / analysisHop));
	}

	/**
	 * Steps the stream and delivers the samples of its last block; those of the blocks before it are
	 * delivered at the step boundaries.
	 *
	 * @param blocks the number of blocks to process
	 */
	private void advance(long blocks) {
		runner.run(blocks);
		deliver(runner.getStepCount());
	}

	/**
	 * Exchanges samples with the host at the boundary before a block: delivers what the previous
	 * block completed, then fills the input window from the samples being pushed, or with silence once
	 * the signal has ended.
	 *
	 * @param index the index of the block about to run
	 */
	private void exchange(long index) {
		deliver(index);

		int inputLength = input.getMemLength();
		int needed = inputLength - buffered;
		if (source == null) {
			input.range(shape(needed), buffered).clear();
		} else {
			input.setFrom(buffered, source, sourcePosition, needed);
			sourcePosition += needed;
		}

		// the block slides the window by its own frames once it has read it
		buffered = inputLength - blockFrames * analysisHop;
	}

	/**
	 * Delivers the samples the last block completed, if they have not been delivered yet, after
	 * dropping any that precede the first output sample and any past the output length.
	 *
	 * @param blocks the number of blocks processed so far
	 */
	private void deliver(long blocks) {
		if (blocks == deliveredBlocks) return;

		deliveredBlocks = blocks;
		int size = completed.getMemLength();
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
		runner.destroy();
		for (PackedCollection buffer : new PackedCollection[] { input, inputTail, analysis, context, synthesisPhase,
				carriedPhase, accumulator, carriedAccumulator, completed, frameCount, block }) {
			if (buffer != null) buffer.destroy();
		}
	}
}
