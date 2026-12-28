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

import org.almostrealism.audio.data.DynamicWaveDataProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests {@link DynamicWaveDataProvider#forStoredDetails(String, WaveDetails)}, which builds
 * the provider for a stored record that has no backing file.
 *
 * <p>Each case checks which kind of provider is produced (audio-backed, metadata-only, or
 * none) and that the provider is keyed by the identifier the record was looked up under,
 * not by the record's own identifier field.</p>
 */
public class DynamicWaveDataProviderTest extends TestSuiteBase {

	/** Identifier the record is looked up under. */
	private static final String LOOKUP_ID = "lookup-id";

	/** Number of audio frames in the fixture record. */
	private static final int FRAMES = 32;

	/** Sample rate of the fixture record. */
	private static final int SAMPLE_RATE = 22050;

	/** A null record yields no provider. */
	@Test(timeout = 60000)
	public void nullDetailsYieldsNoProvider() {
		Assert.assertNull(DynamicWaveDataProvider.forStoredDetails(LOOKUP_ID, null));
	}

	/** A record holding neither audio nor frequency data yields no provider. */
	@Test(timeout = 60000)
	public void emptyDetailsYieldsNoProvider() {
		WaveDetails details = new WaveDetails(LOOKUP_ID, SAMPLE_RATE);
		Assert.assertNull(DynamicWaveDataProvider.forStoredDetails(LOOKUP_ID, details));
	}

	/**
	 * A record holding audio yields a provider that carries that audio, its sample rate and
	 * frame count, keyed by the lookup identifier.
	 */
	@Test(timeout = 60000)
	public void audioDetailsYieldsAudioProvider() {
		WaveDetails details = new WaveDetails(LOOKUP_ID, SAMPLE_RATE);
		PackedCollection audio = new PackedCollection(1, FRAMES);
		details.setData(audio);

		DynamicWaveDataProvider provider = DynamicWaveDataProvider.forStoredDetails(LOOKUP_ID, details);

		Assert.assertNotNull(provider);
		Assert.assertEquals(LOOKUP_ID, provider.getIdentifier());
		Assert.assertEquals(LOOKUP_ID, provider.getKey());
		Assert.assertEquals(SAMPLE_RATE, provider.getSampleRate());
		Assert.assertEquals(FRAMES, provider.getCountLong());
		Assert.assertSame(audio, provider.get().getData());
	}

	/**
	 * A record holding only frequency data yields a metadata-only provider: it reports the
	 * record's sample rate and no frames.
	 */
	@Test(timeout = 60000)
	public void frequencyOnlyDetailsYieldsMetadataProvider() {
		WaveDetails details = new WaveDetails(LOOKUP_ID, SAMPLE_RATE);
		details.setFreqData(new PackedCollection(4, 8));

		DynamicWaveDataProvider provider = DynamicWaveDataProvider.forStoredDetails(LOOKUP_ID, details);

		Assert.assertNotNull(provider);
		Assert.assertEquals(LOOKUP_ID, provider.getIdentifier());
		Assert.assertEquals(SAMPLE_RATE, provider.getSampleRate());
		Assert.assertEquals(0, provider.getCountLong());
	}

	/**
	 * A record whose own identifier field is missing or differs from the lookup identifier
	 * still yields a provider keyed by the lookup identifier.
	 */
	@Test(timeout = 60000)
	public void providerUsesLookupIdentifierNotRecordField() {
		WaveDetails unnamed = new WaveDetails(null, SAMPLE_RATE);
		unnamed.setData(new PackedCollection(1, FRAMES));
		Assert.assertEquals(LOOKUP_ID,
				DynamicWaveDataProvider.forStoredDetails(LOOKUP_ID, unnamed).getIdentifier());

		WaveDetails stale = new WaveDetails("stale-id", SAMPLE_RATE);
		stale.setFreqData(new PackedCollection(4, 8));
		Assert.assertEquals(LOOKUP_ID,
				DynamicWaveDataProvider.forStoredDetails(LOOKUP_ID, stale).getIdentifier());
	}
}
