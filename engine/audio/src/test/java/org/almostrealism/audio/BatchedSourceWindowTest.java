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

package org.almostrealism.audio;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.audio.filter.MultiOrderFilterEnvelopeProcessor;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Verifies that the batched SSS and percussion chains render a note from a source row that
 * holds only the window of the note's raw source the resample reads, starting at a per-layer,
 * per-note raw frame ({@link BatchedPatternRenderer#getSssSourceOffsets()}), exactly as they
 * render it from a row holding the whole source.
 *
 * <p>A note that began in an earlier window is read from raw frame
 * {@code samplingOffset * ratio} onward. Holding its source from frame 0 made the row, and so the
 * renderer shape, grow with how far into the note each window lay: every window of a long note
 * compiled another renderer with its own device buffers. With the row holding only the window,
 * the row length depends only on the window width and the ratio.</p>
 */
public class BatchedSourceWindowTest extends TestSuiteBase {
	/** The notes rendered together. */
	private static final int NOTES = 2;

	/** The source layers per note. */
	private static final int LAYERS = 3;

	/** The raw frames of every source. */
	private static final int SOURCE_LENGTH = 24000;

	/** The frames each window renders. */
	private static final int WINDOW = 1024;

	/** The row length of the windowed renderer: enough for the window at the largest ratio. */
	private static final int WINDOW_ROW = 4096;

	/** The audio sample rate. */
	private static final int SAMPLE_RATE = OutputLine.sampleRate;

	/** The production FIR order. */
	private static final int FILTER_ORDER = MultiOrderFilterEnvelopeProcessor.filterOrder;

	/**
	 * Renders two notes deep into their sources through the SSS chain from full rows and from
	 * windowed rows with their start frames, and asserts the two outputs agree.
	 */
	@Test(timeout = 120_000)
	public void sssWindowedRowsMatchFullRows() {
		List<Destroyable> resources = new ArrayList<>();
		try {
			PackedCollection[] sources = track(resources, sources());
			PackedCollection[] ratios = track(resources, ratios());
			PackedCollection samplingOffsets = track(resources, samplingOffsets());
			PackedCollection[] starts = track(resources, starts(ratios, samplingOffsets));
			PackedCollection[] windowed = track(resources, windowedRows(sources, starts));
			PackedCollection destOffsets = track(resources, pack(0, 100));

			double duration = 2.0;
			PackedCollection[][] layerEnv = new PackedCollection[LAYERS][];
			for (int l = 0; l < LAYERS; l++) {
				layerEnv[l] = track(resources, new PackedCollection[] {
						pack(duration, duration), pack(0.3, 0.3), pack(0.6, 0.6), pack(1.0, 1.0),
						pack(1.0, 1.0), pack(0.8, 0.8), pack(0.6, 0.6), pack(0.4, 0.4) });
			}

			PackedCollection[] adsr = track(resources, new PackedCollection[] {
					pack(0.01, 0.01), pack(0.05, 0.05), pack(0.7, 0.7), pack(0.1, 0.1), pack(duration, duration) });

			BatchedPatternRenderer full = track(resources,
					new BatchedPatternRenderer(NOTES, SOURCE_LENGTH, WINDOW, SAMPLE_RATE, FILTER_ORDER));
			BatchedPatternRenderer win = track(resources,
					new BatchedPatternRenderer(NOTES, WINDOW_ROW, WINDOW, SAMPLE_RATE, FILTER_ORDER));

			PackedCollection expected = track(resources, full.buildBatchedSssChainPlacedFromScalars(sources, ratios,
					layerEnv, adsr, adsr, destOffsets, samplingOffsets, null, WINDOW).get().evaluate());
			PackedCollection actual = track(resources, win.buildBatchedSssChainPlacedFromScalars(windowed, ratios,
					layerEnv, adsr, adsr, destOffsets, samplingOffsets, starts, WINDOW).get().evaluate());

			assertSameAudible(expected, actual);
		} finally {
			release(resources);
		}
	}

	/**
	 * Renders two notes deep into their sources through the wet percussion chain from full rows
	 * and from windowed rows with their start frames, and asserts the two outputs agree.
	 */
	@Test(timeout = 120_000)
	public void percussionWindowedRowsMatchFullRows() {
		List<Destroyable> resources = new ArrayList<>();
		try {
			PackedCollection[] sources = track(resources, sources());
			PackedCollection[] ratios = track(resources, ratios());
			PackedCollection samplingOffsets = track(resources, samplingOffsets());
			PackedCollection[] starts = track(resources, starts(ratios, samplingOffsets));
			PackedCollection[] windowed = track(resources, windowedRows(sources, starts));
			PackedCollection destOffsets = track(resources, pack(0, 100));
			PackedCollection[] adsr = track(resources, new PackedCollection[] {
					pack(0.01, 0.01), pack(0.05, 0.05), pack(0.7, 0.7), pack(0.1, 0.1), pack(2.0, 2.0) });

			BatchedPatternRenderer full = track(resources,
					new BatchedPatternRenderer(NOTES, SOURCE_LENGTH, WINDOW, SAMPLE_RATE, FILTER_ORDER));
			BatchedPatternRenderer win = track(resources,
					new BatchedPatternRenderer(NOTES, WINDOW_ROW, WINDOW, SAMPLE_RATE, FILTER_ORDER));

			PackedCollection expected = track(resources, full.buildBatchedPercussionChainPlaced(sources, ratios,
					adsr, destOffsets, samplingOffsets, null, WINDOW).get().evaluate());
			PackedCollection actual = track(resources, win.buildBatchedPercussionChainPlaced(windowed, ratios,
					adsr, destOffsets, samplingOffsets, starts, WINDOW).get().evaluate());

			assertSameAudible(expected, actual);
		} finally {
			release(resources);
		}
	}

	/**
	 * Records a resource the calling test must destroy when it finishes.
	 *
	 * @param resources the calling test's resources
	 * @param resource  the resource to record
	 * @param <T>       the type of the resource
	 * @return the resource, for assignment
	 */
	private static <T extends Destroyable> T track(List<Destroyable> resources, T resource) {
		resources.add(resource);
		return resource;
	}

	/**
	 * Records every collection in an array as a resource the calling test must destroy.
	 *
	 * @param resources   the calling test's resources
	 * @param collections the collections to record
	 * @return the collections, for assignment
	 */
	private static PackedCollection[] track(List<Destroyable> resources, PackedCollection[] collections) {
		resources.addAll(Arrays.asList(collections));
		return collections;
	}

	/**
	 * Destroys every resource a test recorded, the most recently recorded first, so that the
	 * renderers and their outputs are released before the inputs they read.
	 *
	 * @param resources the resources to destroy
	 */
	private static void release(List<Destroyable> resources) {
		List<Destroyable> reversed = new ArrayList<>(resources);
		Collections.reverse(reversed);
		Destroyable.destroy(reversed);
	}

	/**
	 * Asserts that the reference render is audible and that the windowed render matches it.
	 *
	 * @param expected the render from full rows
	 * @param actual   the render from windowed rows
	 */
	private void assertSameAudible(PackedCollection expected, PackedCollection actual) {
		Assert.assertEquals(WINDOW, actual.getMemLength());

		double energy = 0.0;
		double worst = 0.0;
		for (int i = 0; i < WINDOW; i++) {
			energy += expected.toDouble(i) * expected.toDouble(i);
			worst = Math.max(worst, Math.abs(expected.toDouble(i) - actual.toDouble(i)));
		}

		double rms = Math.sqrt(energy / WINDOW);
		log("referenceRms=" + rms + " worstAbsDiff=" + worst);
		Assert.assertTrue("The reference render is silent (rms=" + rms + ")", rms > 1e-3);
		Assert.assertEquals("Windowed rows render differently from full rows", 0.0, worst, 1e-4);
	}

	/**
	 * Builds one distinct sine source per layer, each {@code [NOTES, SOURCE_LENGTH]}.
	 *
	 * @return the per-layer full sources
	 */
	private PackedCollection[] sources() {
		PackedCollection[] sources = new PackedCollection[LAYERS];
		for (int l = 0; l < LAYERS; l++) {
			sources[l] = sin(integers(0, NOTES * SOURCE_LENGTH).multiply(2.0 * Math.PI * (0.011 + 0.007 * l)))
					.reshape(shape(NOTES, SOURCE_LENGTH)).evaluate();
		}
		return sources;
	}

	/**
	 * Builds the per-layer pitch ratios, each {@code [NOTES]}.
	 *
	 * @return the per-layer ratios
	 */
	private PackedCollection[] ratios() {
		return new PackedCollection[] { pack(1.37, 0.81), pack(0.93, 1.21), pack(1.0, 1.5) };
	}

	/**
	 * Returns the within-note frame each note's window begins at, {@code [NOTES]}: deep enough
	 * into each source that a row holding the source from frame 0 would be several windows long.
	 *
	 * @return the per-note sampling offsets
	 */
	private PackedCollection samplingOffsets() {
		return pack(9000, 4321);
	}

	/**
	 * Builds the per-layer source-row start frames, each {@code [NOTES]}: one frame below the
	 * first raw frame each note's window reads, {@code floor(samplingOffset * ratio) - 1}, as the
	 * batched dispatch places it.
	 *
	 * @param ratios  the per-layer pitch ratios
	 * @param offsets the per-note sampling offsets
	 * @return the per-layer start frames
	 */
	private PackedCollection[] starts(PackedCollection[] ratios, PackedCollection offsets) {
		PackedCollection[] starts = new PackedCollection[LAYERS];
		for (int l = 0; l < LAYERS; l++) {
			starts[l] = max(floor(cp(offsets).multiply(cp(ratios[l]))).subtract(c(1.0)), c(0.0)).evaluate();
		}
		return starts;
	}

	/**
	 * Copies, for every note and layer, the window of the full source beginning at its start
	 * frame into a {@code [NOTES, WINDOW_ROW]} row.
	 *
	 * @param sources the per-layer full sources
	 * @param starts  the per-layer start frames
	 * @return the per-layer windowed rows
	 */
	private PackedCollection[] windowedRows(PackedCollection[] sources, PackedCollection[] starts) {
		PackedCollection[] rows = new PackedCollection[LAYERS];
		for (int l = 0; l < LAYERS; l++) {
			rows[l] = new PackedCollection(NOTES, WINDOW_ROW);
			for (int note = 0; note < NOTES; note++) {
				int start = (int) starts[l].toDouble(note);
				rows[l].setFrom(note * WINDOW_ROW, sources[l], note * SOURCE_LENGTH + start,
						Math.min(WINDOW_ROW, SOURCE_LENGTH - start));
			}
		}
		return rows;
	}
}
