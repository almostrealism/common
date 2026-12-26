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

import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the layer-merge stage of {@link BatchedSignalChainFactory#merged} in both of its
 * forms (with per-layer envelopes, as the SSS chain uses it, and with {@code null} envelopes,
 * as the percussion chain uses it), its refusal of an empty layer list, the filter stage's
 * per-row boundaries, the aligned reduction's input-derived shape, and the batched resample's
 * note-row split for a target length whose reciprocal is inexact.
 *
 * <p>The fixture is two notes with two layers each, {@code sourceLength} 5 and
 * {@code targetLength} 4. Layer A reads both notes at ratio 1; layer B reads both notes at
 * ratio 0.5, so its rows are linearly interpolated at half-frame positions.</p>
 */
public class BatchedSignalChainFactoryTest extends TestSuiteBase implements TemporalFeatures {

	/** Notes per batch in the fixture. */
	private static final int N = 2;

	/** Raw source frames per note row in the fixture. */
	private static final int SOURCE_LENGTH = 5;

	/** Rendered frames per note in the fixture. */
	private static final int TARGET_LENGTH = 4;

	/** Builds the factory under test with the fixture shape and the given filter order. */
	private BatchedSignalChainFactory factory(int filterOrder) {
		return new BatchedSignalChainFactory(N, SOURCE_LENGTH, TARGET_LENGTH,
				OutputLine.sampleRate, filterOrder);
	}

	/** Returns the fixture's two source layers, each shape {@code [N, SOURCE_LENGTH]}. */
	private PackedCollection[] sources() {
		return new PackedCollection[] {
				pack(1, 2, 3, 4, 5,
						10, 20, 30, 40, 50).reshape(shape(N, SOURCE_LENGTH)),
				pack(0, 2, 4, 6, 8,
						100, 200, 300, 400, 500).reshape(shape(N, SOURCE_LENGTH))
		};
	}

	/** Returns the fixture's per-layer per-note ratios: layer A at 1, layer B at 0.5. */
	private PackedCollection[] ratios() {
		return new PackedCollection[] { pack(1.0, 1.0), pack(0.5, 0.5) };
	}

	/**
	 * With {@code null} envelopes the resampled layers are summed unweighted: layer A
	 * contributes rows [1,2,3,4] and [10,20,30,40], layer B (half-frame interpolation)
	 * [0,1,2,3] and [100,150,200,250].
	 */
	@Test(timeout = 120000)
	@TestDepth(1)
	public void mergedWithoutEnvelopesSumsTheResampledLayers() {
		PackedCollection out = factory(2)
				.merged(sources(), ratios(), null, null, null)
				.evaluate();

		assertEquals(pack(1, 3, 5, 7, 110, 170, 230, 290).reshape(shape(N, TARGET_LENGTH)), out);
	}

	/**
	 * With per-layer envelopes each resampled layer is weighted by its own envelope before
	 * the sum, so a zero in layer A's envelope removes only layer A's frame.
	 */
	@Test(timeout = 120000)
	@TestDepth(1)
	public void mergedWeightsEachLayerByItsEnvelope() {
		CollectionProducer[] envelopes = {
				cp(pack(1, 0, 1, 0, 0.5, 0.5, 0.5, 0.5).reshape(shape(N, TARGET_LENGTH))),
				cp(pack(1, 1, 1, 1, 1, 1, 1, 1).reshape(shape(N, TARGET_LENGTH)))
		};

		PackedCollection out = factory(2)
				.merged(sources(), ratios(), envelopes, null, null)
				.evaluate();

		assertEquals(pack(1, 1, 5, 3, 105, 160, 215, 270).reshape(shape(N, TARGET_LENGTH)), out);
	}

	/**
	 * The batched resample assigns every output frame to its own note row for a target length
	 * whose reciprocal is not exact. With 237 frames per note, {@code k * 237 * (1.0 / 237)}
	 * rounds below {@code k} in both float and double, and on a backend with approximate division
	 * {@code floor(k * 237 / 237.0)} does as well, so recovering the note from the flat index with
	 * either form read the first frame of note {@code k} from note {@code k - 1}. Each source row
	 * holds the constant {@code note + 1}, and at ratio 1 every resampled frame of a row must
	 * equal that constant.
	 */
	@Test(timeout = 120000)
	@TestDepth(1)
	public void resampleAssignsEveryFrameToItsOwnNoteForAnInexactReciprocal() {
		int notes = 4;
		int targetLength = 237;
		int sourceLength = targetLength + 2;

		PackedCollection source = gridIndex(shape(notes, sourceLength), 0).add(c(1.0)).evaluate()
				.reshape(shape(notes, sourceLength));
		PackedCollection ratios = pack(1.0, 1.0, 1.0, 1.0);

		BatchedSignalChainFactory chain = new BatchedSignalChainFactory(notes, sourceLength, targetLength,
				OutputLine.sampleRate, 2);
		PackedCollection out = chain.resample(source, cp(ratios), null, null).evaluate();

		for (int note = 0; note < notes; note++) {
			Assert.assertEquals("first frame of note " + note,
					note + 1.0, out.toDouble(note * targetLength), 1e-9);
			Assert.assertEquals("last frame of note " + note,
					note + 1.0, out.toDouble((note + 1) * targetLength - 1), 1e-9);
		}
	}

	/**
	 * The aligned reduction takes its row count and width from its input rather than from the
	 * factory's note count and target length: a {@code [3, 5]} input to a factory built for
	 * {@code [2, 4]} sums all three rows into all five columns, and a single row passes through.
	 */
	@Test(timeout = 120000)
	@TestDepth(1)
	public void reduceAlignedUsesTheShapeOfItsInput() {
		BatchedSignalChainFactory chain = factory(2);

		PackedCollection rows = pack(1, 2, 3, 4, 5,
				10, 20, 30, 40, 50,
				100, 200, 300, 400, 500).reshape(shape(3, 5));
		PackedCollection summed = chain.reduceAligned(cp(rows)).evaluate();
		Assert.assertEquals(5, summed.getShape().getTotalSize());
		assertEquals(pack(111, 222, 333, 444, 555), summed);

		PackedCollection single = pack(7, -3, 0, 2.5, 9, 1).reshape(shape(1, 6));
		PackedCollection passed = chain.reduceAligned(cp(single)).evaluate();
		Assert.assertEquals(6, passed.getShape().getTotalSize());
		assertEquals(pack(7, -3, 0, 2.5, 9, 1), passed);
	}

	/** A merge needs at least one layer; an empty layer list is refused before any graph is built. */
	@Test(timeout = 10000)
	public void mergedRefusesAnEmptyLayerList() {
		try {
			factory(2).merged(new PackedCollection[0], new PackedCollection[0], null, null, null);
			Assert.fail("merging zero layers must be refused");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("source layer"));
		}
	}

	/**
	 * The filter stage filters each note's row as its own signal: a silent note next to a loud
	 * one stays silent, because the FIR window never reads past its own row, and every row equals
	 * the per-note low-pass of that row alone.
	 */
	@Test(timeout = 120000)
	@TestDepth(1)
	public void filterFiltersEachRowIndependently() {
		int notes = 3;
		int targetLength = 64;
		int filterOrder = 8;
		int total = notes * targetLength;

		PackedCollection noise = randn(shape(notes - 1, targetLength)).evaluate();
		PackedCollection audio = concat(zeros(shape(1, targetLength)), cp(noise)).evaluate()
				.reshape(shape(notes, targetLength));
		PackedCollection cutoff = integers(0, total).multiply(20.0).add(2000.0).evaluate();

		BatchedSignalChainFactory chain = new BatchedSignalChainFactory(notes, targetLength, targetLength,
				OutputLine.sampleRate, filterOrder);
		PackedCollection out = chain.filter(cp(audio), cp(cutoff).reshape(shape(notes, targetLength))).evaluate();

		for (int note = 0; note < notes; note++) {
			PackedCollection row = audio.range(shape(targetLength), note * targetLength);
			PackedCollection rowCutoff = cutoff.range(shape(targetLength), note * targetLength);
			PackedCollection expected = lowPass(traverseEach(cp(row)), cp(rowCutoff),
					OutputLine.sampleRate, filterOrder).evaluate();
			for (int i = 0; i < targetLength; i++) {
				Assert.assertEquals("note " + note + " frame " + i,
						expected.toDouble(i), out.toDouble(note * targetLength + i), 1e-5);
			}
		}
	}
}
