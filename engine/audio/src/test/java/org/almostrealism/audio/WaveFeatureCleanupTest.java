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

import org.almostrealism.audio.data.TagModelVersion;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDataFeatureProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.audio.data.WaveTags;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Set;

/**
 * Verifies {@link WaveFeatureCleanup} against an in-memory {@link AudioLibrary}:
 * the feature report counts only items carrying another model's features (or the
 * legacy unkeyed slot) and sums exactly those bytes; the tag report counts only
 * tag sets under another key; both delete exactly what they report, keep the
 * current data, and read empty afterwards. Also verifies the default
 * {@link LibraryCleanup#isPresent()} rule.
 */
public class WaveFeatureCleanupTest extends TestSuiteBase {

	/** Sample rate of the items in the library. */
	private static final int SAMPLE_RATE = 44100;

	/** The model whose features the library keeps. */
	private static final String CURRENT_MODEL = "model-a";

	/** The tag key the tag cleanup keeps. */
	private static final TagModelVersion CURRENT_TAGS = new TagModelVersion("tagger", "v2");

	/** A feature provider that only identifies the current model; it is never asked to analyse. */
	private static class CurrentModel implements WaveDataFeatureProvider {
		@Override
		public PackedCollection computeFeatures(WaveData waveData) {
			throw new UnsupportedOperationException("no analysis is expected in this test");
		}

		@Override
		public int getAudioSampleRate() { return SAMPLE_RATE; }

		@Override
		public double getFeatureSampleRate() { return 10.0; }

		@Override
		public String getModelIdentifier() { return CURRENT_MODEL; }
	}

	/**
	 * Creates a library over an empty temporary directory.
	 *
	 * @param withProvider whether to configure the current-model feature provider
	 * @return the library
	 * @throws IOException if the directory cannot be created
	 */
	private AudioLibrary library(boolean withProvider) throws IOException {
		File root = Files.createTempDirectory("wave-feature-cleanup").toFile();
		root.deleteOnExit();
		AudioLibrary library = new AudioLibrary(root, SAMPLE_RATE);
		if (withProvider) library.getWaveDetailsFactory().setFeatureProvider(new CurrentModel());
		return library;
	}

	/**
	 * Creates a feature set of the given model holding the given number of values.
	 *
	 * @param model  the producing model
	 * @param values the number of feature values
	 * @return the feature set
	 */
	private WaveFeatures features(String model, int values) {
		return new WaveFeatures(model, 10.0, 1, values, 1, new PackedCollection(1, values));
	}

	/**
	 * Creates an item that is complete for {@link #CURRENT_MODEL}.
	 *
	 * @param id the item identifier
	 * @return the item
	 */
	private WaveDetails currentItem(String id) {
		WaveDetails d = new WaveDetails(id, SAMPLE_RATE);
		d.setFrameCount(SAMPLE_RATE);
		d.setFreqData(new PackedCollection(1));
		d.putFeatures(features(CURRENT_MODEL, 3));
		return d;
	}

	/**
	 * The feature report covers only items with another model's features or a
	 * legacy slot, sums those bytes, and its removal keeps the current features.
	 */
	@Test(timeout = 60000)
	public void featureReportCountsAndRemovesOtherModelData() throws IOException {
		AudioLibrary library = library(true);

		try {
			WaveDetails mixed = currentItem("mixed");
			WaveFeatures old = features("model-b", 4);
			mixed.putFeatures(old);
			PackedCollection legacy = new PackedCollection(2);
			mixed.setFeatureData(legacy);

			WaveDetails legacyOnly = currentItem("legacy-only");
			legacyOnly.setFeatureData(new PackedCollection(5));

			library.include(mixed);
			library.include(legacyOnly);
			library.include(currentItem("clean"));

			WaveFeatureCleanup report = library.otherModelFeatures();
			Assert.assertSame(library, report.library());
			Assert.assertEquals(2, report.itemCount());
			Assert.assertEquals("model-b bytes plus both legacy slots",
					old.byteLength() + (2L + 5L) * Double.BYTES, report.totalBytes());
			Assert.assertEquals(0, report.staleTagSetCount());
			Assert.assertTrue(report.isPresent());
			Assert.assertTrue(report.description(),
					report.description().startsWith("2 items carry sound analysis from an earlier version"));

			Assert.assertEquals(2, report.remove());

			WaveDetails cleaned = library.get("mixed");
			Assert.assertNull("other model's features are gone", cleaned.getFeatures("model-b"));
			Assert.assertFalse("neither another model nor a legacy slot remains",
					cleaned.hasOtherModelFeatures(CURRENT_MODEL));
			Assert.assertFalse(library.get("legacy-only").hasOtherModelFeatures(CURRENT_MODEL));
			Assert.assertNotNull("current features are kept", cleaned.getFeatures(CURRENT_MODEL));
			Assert.assertEquals("cleaned items stay complete", 3, library.allDetails().count());

			WaveFeatureCleanup after = library.otherModelFeatures();
			Assert.assertEquals(0, after.itemCount());
			Assert.assertEquals(0L, after.totalBytes());
			Assert.assertFalse(after.isPresent());
			Assert.assertEquals("an empty report removes nothing", 0, after.remove());
		} finally {
			library.stop(5);
		}
	}

	/** Without a feature provider there is no current model to keep, so no report. */
	@Test(timeout = 60000)
	public void featureReportRequiresAProvider() throws IOException {
		AudioLibrary library = library(false);

		try {
			library.otherModelFeatures();
			Assert.fail("a library without a feature provider cannot report other-model features");
		} catch (IllegalStateException expected) {
			Assert.assertNull(library.currentModelId());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * The tag report counts the tag sets under other keys, carries no bytes yet is
	 * present, and its removal leaves only the kept key.
	 */
	@Test(timeout = 60000)
	public void tagReportCountsAndRemovesOtherKeys() throws IOException {
		AudioLibrary library = library(true);

		try {
			WaveDetails stale = currentItem("stale");
			stale.putTags(new WaveTags(CURRENT_TAGS));
			stale.putTags(new WaveTags(new TagModelVersion("tagger", "v1")));
			stale.putTags(new WaveTags(new TagModelVersion("other-tagger", "v2")));

			WaveDetails outdated = currentItem("outdated");
			outdated.putTags(new WaveTags(new TagModelVersion("tagger", "v1")));

			WaveDetails clean = currentItem("clean");
			clean.putTags(new WaveTags(CURRENT_TAGS));

			library.include(stale);
			library.include(outdated);
			library.include(clean);

			WaveFeatureCleanup report = WaveFeatureCleanup.report(library, CURRENT_TAGS);
			Assert.assertEquals(2, report.itemCount());
			Assert.assertEquals("two stale sets plus one", 3, report.staleTagSetCount());
			Assert.assertEquals(0L, report.totalBytes());
			Assert.assertTrue("present on its tag count alone", report.isPresent());
			Assert.assertTrue(report.description(),
					report.description().startsWith("2 items carry 3 sets of descriptive tags from"));

			Assert.assertEquals(2, report.remove());
			Assert.assertEquals(Set.of(CURRENT_TAGS), library.get("stale").getTagModelVersions());
			Assert.assertEquals(Set.of(), library.get("outdated").getTagModelVersions());
			Assert.assertEquals(Set.of(CURRENT_TAGS), library.get("clean").getTagModelVersions());

			WaveFeatureCleanup after = WaveFeatureCleanup.report(library, CURRENT_TAGS);
			Assert.assertEquals(0, after.itemCount());
			Assert.assertFalse(after.isPresent());
		} finally {
			library.stop(5);
		}
	}

	/** By default a cleanup is offered exactly when its data occupies space. */
	@Test(timeout = 60000)
	public void defaultPresenceFollowsTheByteCount() {
		Assert.assertFalse(sized(0L).isPresent());
		Assert.assertTrue(sized(1L).isPresent());
	}

	/**
	 * Returns a cleanup that relies on the default presence rule and occupies the
	 * given number of bytes.
	 *
	 * @param bytes the size of the data
	 * @return the cleanup
	 */
	private LibraryCleanup sized(long bytes) {
		return new LibraryCleanup() {
			@Override
			public String description() { return bytes + " bytes"; }

			@Override
			public long totalBytes() { return bytes; }

			@Override
			public int remove() { return 0; }
		};
	}
}
