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
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the layer-merge stage of {@link BatchedSignalChainFactory#merged} in both of its
 * forms (with per-layer envelopes, as the SSS chain uses it, and with {@code null} envelopes,
 * as the percussion chain uses it), its refusal of an empty layer list, and the padded row
 * length the filter stage reads.
 *
 * <p>The fixture is two notes with two layers each, {@code sourceLength} 5 and
 * {@code targetLength} 4. Layer A reads both notes at ratio 1; layer B reads both notes at
 * ratio 0.5, so its rows are linearly interpolated at half-frame positions.</p>
 */
public class BatchedSignalChainFactoryTest extends TestSuiteBase {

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
	 * The padded row is the target length plus {@code filterOrder/2} zeros on each side, so
	 * an odd filter order pads as its even predecessor does and a zero order adds no padding.
	 */
	@Test(timeout = 10000)
	public void paddedRowLengthAddsHalfTheFilterOrderOnEachSide() {
		Assert.assertEquals(TARGET_LENGTH, factory(0).getPaddedRowLength());
		Assert.assertEquals(TARGET_LENGTH + 2, factory(2).getPaddedRowLength());
		Assert.assertEquals(TARGET_LENGTH + 2, factory(3).getPaddedRowLength());
		Assert.assertEquals(TARGET_LENGTH + 40, factory(40).getPaddedRowLength());
	}
}
