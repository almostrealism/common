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

import org.almostrealism.audio.data.SupplierWaveDataProvider;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the resampling guard on the {@link WaveDataProvider#get(int)} default
 * method directly, independent of any particular file-backed provider.
 *
 * <p>A source with no usable sample rate (a provider that reports
 * {@link WaveDataProvider#getSampleRate() getSampleRate()} {@code <= 0}, such as
 * a file already marked corrupt) has nothing to resample. The frame-count
 * arithmetic for resampling divides by the source rate, so entering it with a
 * zero source rate would raise {@link ArithmeticException}. The guard must
 * short-circuit to the native {@link WaveDataProvider#get() get()} data
 * instead.</p>
 */
public class WaveDataProviderTest extends TestSuiteBase {

	/** Number of frames in the fixture audio. */
	private static final int FRAMES = 16;

	/** A target sample rate that differs from the provider's zero native rate. */
	private static final int TARGET_SAMPLE_RATE = 44100;

	/**
	 * Requesting {@link WaveDataProvider#get(int)} at a target rate from a
	 * provider whose native sample rate is zero returns the native data rather
	 * than dividing by the zero source rate. The frame-count arithmetic on the
	 * resampling path divides by {@code getSampleRate()}, so a zero source rate
	 * reaching it would throw {@link ArithmeticException}; this verifies the
	 * guard returns {@code get()} unchanged instead.
	 */
	@Test(timeout = 60000)
	public void getAtTargetRateSkipsResamplingWhenSourceRateIsZero() {
		PackedCollection wave = new PackedCollection(FRAMES);
		WaveDataProvider provider =
				new SupplierWaveDataProvider("zero-rate", () -> wave, 0);

		Assert.assertEquals("the provider reports a zero native sample rate",
				0, provider.getSampleRate());
		Assert.assertFalse("a zero-rate provider is not readable",
				provider.isReadable());

		WaveData native_ = provider.get();
		WaveData resampled = provider.get(TARGET_SAMPLE_RATE);

		Assert.assertNotNull("the zero-rate guard returns native data, not null",
				resampled);
		Assert.assertEquals("the native (zero) sample rate is preserved, not the target",
				0, resampled.getSampleRate());
		Assert.assertEquals("the native frame count is preserved — no resampling occurred",
				native_.getFrameCount(), resampled.getFrameCount());
		Assert.assertEquals("the native frame count equals the fixture length",
				FRAMES, resampled.getFrameCount());
	}

	/**
	 * Builds a provider with a fixed content identifier and location key, so the
	 * ordering of {@link WaveDataProvider#compareTo(WaveDataProvider)} can be
	 * exercised without touching the filesystem.
	 *
	 * @param identifier the content identifier to report, which may be {@code null}
	 * @param key        the location key to report
	 * @return a provider reporting the given identifier and key
	 */
	private WaveDataProvider provider(String identifier, String key) {
		return new SupplierWaveDataProvider(key, () -> new PackedCollection(FRAMES), TARGET_SAMPLE_RATE) {
			@Override
			public String getIdentifier() { return identifier; }

			@Override
			public String getKey() { return key; }
		};
	}

	/**
	 * Providers with different content identifiers are ordered by identifier,
	 * regardless of how their location keys compare. The provider whose
	 * identifier sorts first orders first even though its key sorts last.
	 */
	@Test(timeout = 60000)
	public void compareToOrdersByIdentifierFirst() {
		WaveDataProvider a = provider("aaa", "zzz");
		WaveDataProvider b = provider("bbb", "aaa");

		Assert.assertTrue("the lower identifier orders first", a.compareTo(b) < 0);
		Assert.assertTrue("the higher identifier orders last", b.compareTo(a) > 0);
	}

	/**
	 * Providers with equal content identifiers but different locations are
	 * ordered deterministically by their location key rather than comparing as
	 * equal, which is the tie-break the sort contract relies on.
	 */
	@Test(timeout = 60000)
	public void compareToBreaksEqualIdentifiersByLocation() {
		WaveDataProvider a = provider("same", "alpha");
		WaveDataProvider b = provider("same", "beta");

		Assert.assertTrue("the lower location orders first", a.compareTo(b) < 0);
		Assert.assertTrue("the higher location orders last", b.compareTo(a) > 0);
	}

	/**
	 * Providers with equal identifiers and equal locations compare as equal, and
	 * an absent (null) identifier is treated as the empty string so it orders
	 * before any present identifier rather than raising.
	 */
	@Test(timeout = 60000)
	public void compareToTreatsNullIdentifierAsEmptyAndEqualKeysAsEqual() {
		WaveDataProvider a = provider("same", "key");
		WaveDataProvider b = provider("same", "key");
		Assert.assertEquals("equal identifier and location compare as equal",
				0, a.compareTo(b));

		WaveDataProvider absent = provider(null, "key");
		WaveDataProvider present = provider("aaa", "key");
		Assert.assertTrue("an absent identifier orders before a present one",
				absent.compareTo(present) < 0);
		Assert.assertTrue("a present identifier orders after an absent one",
				present.compareTo(absent) > 0);
	}
}
