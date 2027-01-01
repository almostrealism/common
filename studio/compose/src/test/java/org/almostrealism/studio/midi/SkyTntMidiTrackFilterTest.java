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

package org.almostrealism.studio.midi;

import org.almostrealism.ml.StateDictionary;
import org.almostrealism.studio.midi.test.SkyTntMidiTest;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;

/**
 * Tests the package-private track-filter helpers of {@link SkyTntMidi}
 * ({@link SkyTntMidi#validateAndExpandTrackFilter(int[])},
 * {@link SkyTntMidi#intersectWithTokenSet(int[], Set)} and
 * {@link SkyTntMidi#removeToken(int[], int)}), the accessors of a model built
 * from small synthetic weights, and the public {@code generate} entry point's
 * validation of a caller-supplied track filter.
 *
 * <p>These helpers run entirely on the host — they manipulate {@code int[]}
 * vocabulary positions and never touch a compiled model — so they are covered
 * here without real SkyTNT weights. They guard the per-event track constraint
 * applied at step 3 of the inner token loop, so a defect here would silently
 * admit or reject the wrong track tokens during generation.</p>
 */
public class SkyTntMidiTrackFilterTest extends TestSuiteBase {

	/** The weights of the model a test built, or null. */
	private StateDictionary weights;

	/** The model a test built, or null. */
	private SkyTntMidi model;

	/** Releases the model a test built and then its weights. */
	@After
	public void release() {
		if (model != null) model.destroy();
		if (weights != null) weights.destroy();
		model = null;
		weights = null;
	}

	/**
	 * Builds a model from small synthetic weights, which {@link #release()} destroys after
	 * the test.
	 *
	 * @param config the reduced configuration of the weights
	 * @return the model
	 */
	private SkyTntMidi syntheticModel(SkyTntConfig config) {
		weights = SkyTntMidiTest.createSyntheticWeights(config, new Random(0));
		model = new SkyTntMidi(config, weights, new Random(0));
		return model;
	}

	/** A null filter means "no filter" and expands to null, not an empty set. */
	@Test(timeout = 10000)
	public void nullFilterExpandsToNull() {
		Assert.assertNull(SkyTntMidi.validateAndExpandTrackFilter(null));
	}

	/** An empty filter is rejected because it would block every generated event. */
	@Test(timeout = 10000, expected = IllegalArgumentException.class)
	public void emptyFilterRejected() {
		SkyTntMidi.validateAndExpandTrackFilter(new int[0]);
	}

	/** A negative track id is outside [0, TRACK_RANGE) and is rejected. */
	@Test(timeout = 10000, expected = IllegalArgumentException.class)
	public void negativeTrackIdRejected() {
		SkyTntMidi.validateAndExpandTrackFilter(new int[] { -1 });
	}

	/** A track id equal to TRACK_RANGE is one past the last valid id and is rejected. */
	@Test(timeout = 10000, expected = IllegalArgumentException.class)
	public void tooLargeTrackIdRejected() {
		SkyTntMidi.validateAndExpandTrackFilter(new int[] { SkyTntTokenizerV2.TRACK_RANGE });
	}

	/**
	 * A valid filter expands each track id to its vocabulary position
	 * {@code TRACK_OFFSET + id}, including both range boundaries.
	 */
	@Test(timeout = 10000)
	public void validFilterExpandsToTrackTokenPositions() {
		Set<Integer> tokens = SkyTntMidi.validateAndExpandTrackFilter(
				new int[] { 0, 5, SkyTntTokenizerV2.TRACK_RANGE - 1 });

		Assert.assertEquals("expanded filter size", 3, tokens.size());
		Assert.assertTrue("track 0 -> TRACK_OFFSET",
				tokens.contains(SkyTntTokenizerV2.TRACK_OFFSET));
		Assert.assertTrue("track 5 -> TRACK_OFFSET + 5",
				tokens.contains(SkyTntTokenizerV2.TRACK_OFFSET + 5));
		Assert.assertTrue("last track -> TRACK_OFFSET + 127",
				tokens.contains(SkyTntTokenizerV2.TRACK_OFFSET
						+ SkyTntTokenizerV2.TRACK_RANGE - 1));
		Assert.assertFalse("a non-selected track is absent",
				tokens.contains(SkyTntTokenizerV2.TRACK_OFFSET + 1));
	}

	/**
	 * Intersecting a validity mask with a filter keeps only the shared ids and
	 * preserves the order of the mask, so the per-step distribution shape stays
	 * predictable.
	 */
	@Test(timeout = 10000)
	public void intersectKeepsSharedIdsInMaskOrder() {
		int[] validIds = { 2201, 2202, 2203, 2204 };
		Set<Integer> filter = new HashSet<>();
		filter.add(2204);
		filter.add(2202);

		int[] result = SkyTntMidi.intersectWithTokenSet(validIds, filter);

		Assert.assertArrayEquals("intersection in mask order",
				new int[] { 2202, 2204 }, result);
	}

	/** An intersection with no shared ids is empty, not null. */
	@Test(timeout = 10000)
	public void intersectWithDisjointFilterIsEmpty() {
		int[] validIds = { 10, 20, 30 };
		Set<Integer> filter = new HashSet<>();
		filter.add(99);

		int[] result = SkyTntMidi.intersectWithTokenSet(validIds, filter);

		Assert.assertEquals("disjoint intersection length", 0, result.length);
	}

	/** Removing a present token drops it and keeps the remaining ids in order. */
	@Test(timeout = 10000)
	public void removeTokenDropsTheExcludedId() {
		int[] result = SkyTntMidi.removeToken(new int[] { 3, 4, 5, 6 }, 4);
		Assert.assertArrayEquals("4 removed", new int[] { 3, 5, 6 }, result);
	}

	/** Removing an absent token returns an equivalent copy with every id retained. */
	@Test(timeout = 10000)
	public void removeAbsentTokenKeepsEverything() {
		int[] result = SkyTntMidi.removeToken(new int[] { 3, 5, 6 }, 4);
		Assert.assertArrayEquals("nothing removed", new int[] { 3, 5, 6 }, result);
	}

	/** Every occurrence of the excluded id is removed, not just the first. */
	@Test(timeout = 10000)
	public void removeTokenDropsAllOccurrences() {
		int[] result = SkyTntMidi.removeToken(new int[] { 4, 7, 4, 9, 4 }, 4);
		Assert.assertArrayEquals("all 4s removed", new int[] { 7, 9 }, result);
	}

	/**
	 * The ids the tokenizer permits at every step of every event type are one contiguous ascending
	 * range, which is how the logits filter describes them.
	 */
	@Test(timeout = 10000)
	public void validTokenIdsAreContiguous() {
		SkyTntTokenizerV2 tokenizer = new SkyTntTokenizerV2();

		for (int type = SkyTntTokenizerV2.EVENT_NOTE; type <= SkyTntTokenizerV2.EVENT_KEY_SIGNATURE; type++) {
			for (int step = 0; step < SkyTntTokenizerV2.MAX_TOKEN_SEQ; step++) {
				int[] ids = tokenizer.getValidTokenIds(step, type);
				for (int i = 0; i < ids.length; i++) {
					Assert.assertEquals("type " + type + " step " + step, ids[0] + i, ids[i]);
				}
			}
		}
	}

	/**
	 * The tokenizer permits the same track ids for every event type, and permits none of them, nor
	 * the {@code patch_change} event id, at any other step. The logits filter relies on both: it
	 * excludes the tracks a filter leaves out of a note, and a forbidden event type, at every step
	 * of every event.
	 */
	@Test(timeout = 10000)
	public void filteredTokenIdsBelongToOneStepOfEveryEventType() {
		SkyTntTokenizerV2 tokenizer = new SkyTntTokenizerV2();
		int[] tracks = tokenizer.getValidTokenIds(3, SkyTntTokenizerV2.EVENT_NOTE);
		Assert.assertEquals(SkyTntTokenizerV2.TRACK_RANGE, tracks.length);

		for (int type = SkyTntTokenizerV2.EVENT_NOTE; type <= SkyTntTokenizerV2.EVENT_KEY_SIGNATURE; type++) {
			Assert.assertArrayEquals("tracks of type " + type, tracks, tokenizer.getValidTokenIds(3, type));

			for (int step = 0; step < SkyTntTokenizerV2.MAX_TOKEN_SEQ; step++) {
				for (int id : tokenizer.getValidTokenIds(step, type)) {
					String position = "id " + id + " at step " + step + " of type " + type;
					Assert.assertEquals(position, step == 3,
							id >= tracks[0] && id <= tracks[tracks.length - 1]);
					if (step > 0) Assert.assertNotEquals(position, SkyTntTokenizerV2.EVENT_PATCH_CHANGE, id);
				}
			}
		}
	}

	/**
	 * The constructor stores the supplied config and builds a tokenizer, both
	 * reachable through the public accessors without loading real weights.
	 */
	@Test(timeout = 10000)
	public void testConstructorExposesConfigAndTokenizer() {
		SkyTntConfig config = SkyTntMidiTest.syntheticConfig();
		SkyTntMidi model = syntheticModel(config);

		Assert.assertSame("getConfig returns the supplied config",
				config, model.getConfig());
		Assert.assertNotNull("tokenizer is constructed", model.getTokenizer());
		Assert.assertEquals("tokenizer vocab size",
				SkyTntTokenizerV2.VOCAB_SIZE, model.getConfig().vocabSize);
	}

	/**
	 * The public {@code generate} entry point validates the track filter before
	 * running the model, so an empty filter is rejected before any computation runs.
	 */
	@Test(timeout = 10000, expected = IllegalArgumentException.class)
	public void generateRejectsEmptyTrackFilter() {
		SkyTntMidi model = syntheticModel(SkyTntMidiTest.syntheticConfig());

		model.generate(new int[][] { { SkyTntTokenizerV2.BOS_ID, 0, 0, 0, 0, 0, 0, 0 } },
				1, 1.0, 1.0, 0, new int[0]);
	}

	/**
	 * The public {@code generate} entry point rejects a track id outside the valid
	 * range before any model computation runs.
	 */
	@Test(timeout = 10000, expected = IllegalArgumentException.class)
	public void generateRejectsOutOfRangeTrackFilter() {
		SkyTntMidi model = syntheticModel(SkyTntMidiTest.syntheticConfig());

		model.generate(new int[][] { { SkyTntTokenizerV2.BOS_ID, 0, 0, 0, 0, 0, 0, 0 } },
				1, 1.0, 1.0, 0, new int[] { SkyTntTokenizerV2.TRACK_RANGE });
	}
}
