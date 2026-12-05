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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the deterministic contract of {@link WaveDetails#releaseData()},
 * {@link WaveDetails#releaseFreqData()}, {@link WaveDetails#releaseFeatureData()}
 * and {@link WaveDetails#releaseAllData()}: each drops the large tensors it names
 * while leaving the identifier, metadata and similarity maps intact. Prototype
 * discovery relies on exactly this — it releases an item's heavy data once the
 * item's neighbors are recorded, keeping only the lightweight graph node.
 */
public class WaveDetailsReleaseTest extends TestSuiteBase {

	/** Sample rate of the synthetic test items. */
	private static final int SAMPLE_RATE = 44100;

	/**
	 * {@link WaveDetails#releaseAllData()} drops the raw, frequency and
	 * model-keyed feature tensors but preserves the identifier and the active
	 * model's similarity map, which the similarity graph reads as a node's edges.
	 */
	@Test(timeout = 60000)
	public void releaseAllDataDropsTensorsKeepsIdentityAndSimilarities() {
		WaveDetails details = new WaveDetails("keep-me", SAMPLE_RATE);
		details.setData(new PackedCollection(1024).randnFill());
		details.setFreqData(new PackedCollection(1, 32, 16).randnFill());
		details.setFreqChannelCount(1);
		details.setFreqFrameCount(32);
		details.setFreqBinCount(16);

		details.putFeatures(new WaveFeatures("model", SAMPLE_RATE, 1, 16, 32,
				new PackedCollection(32, 16).randnFill()));
		details.setActiveModelIdentifier("model");
		details.getSimilarities().put("other", 0.75);

		Assert.assertNotNull(details.getData());
		Assert.assertNotNull(details.getFreqData());
		Assert.assertNotNull(details.getFeatureData());

		details.releaseAllData();

		Assert.assertNull("raw audio is released", details.getData());
		Assert.assertNull("frequency data is released", details.getFreqData());
		Assert.assertTrue("model-keyed feature data is released",
				details.getFeatures("model").getFeatureData().isDestroyed());
		Assert.assertEquals("identifier survives release", "keep-me", details.getIdentifier());
		Assert.assertEquals("frame count metadata survives release", 32, details.getFreqFrameCount());
		Assert.assertEquals("the similarity map survives release",
				0.75, details.getSimilarities().get("other"), 1e-9);
	}

	/**
	 * {@link WaveDetails#releaseFeatureData()} clears the legacy unkeyed feature
	 * slot while leaving the legacy similarity map readable.
	 */
	@Test(timeout = 60000)
	public void releaseFeatureDataClearsLegacySlotKeepsSimilarities() {
		WaveDetails details = new WaveDetails("legacy", SAMPLE_RATE);
		details.setFeatureData(new PackedCollection(32, 16).randnFill());
		details.setFeatureFrameCount(32);
		details.setFeatureBinCount(16);
		details.getLegacySimilarities().put("peer", 0.25);

		Assert.assertNotNull(details.getLegacyFeatureData());

		details.releaseFeatureData();

		Assert.assertNull("legacy feature data is released", details.getLegacyFeatureData());
		Assert.assertEquals("legacy feature frame count metadata survives", 32, details.getLegacyFeatureFrameCount());
		Assert.assertEquals("the legacy similarity map survives release",
				0.25, details.getLegacySimilarities().get("peer"), 1e-9);
	}

	/**
	 * Releasing an item that holds no tensors is a safe no-op, and releasing twice
	 * does not fail, so a streaming consumer can release defensively.
	 */
	@Test(timeout = 60000)
	public void releaseIsNullSafeAndIdempotent() {
		WaveDetails details = new WaveDetails("empty", SAMPLE_RATE);

		details.releaseAllData();
		details.releaseAllData();

		Assert.assertNull(details.getData());
		Assert.assertNull(details.getFreqData());
		Assert.assertNull(details.getLegacyFeatureData());
		Assert.assertEquals("empty", details.getIdentifier());
	}
}
