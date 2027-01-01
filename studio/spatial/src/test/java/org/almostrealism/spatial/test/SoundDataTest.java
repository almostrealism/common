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

package org.almostrealism.spatial.test;

import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.spatial.SoundData;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Behavioral tests for {@link SoundData}: its file/key/stem accessors, the
 * key-versus-file equality contract, and the provider conversion helpers.
 */
public class SoundDataTest extends TestSuiteBase {

	/**
	 * A file-based {@link SoundData} reports its path and leaves the in-memory
	 * fields unset.
	 */
	@Test(timeout = 30000)
	public void fileConstructorAccessors() {
		SoundData sound = new SoundData("/audio/a.wav");
		Assert.assertEquals("/audio/a.wav", sound.getFile());
		Assert.assertNull(sound.getKey());
		Assert.assertNull(sound.getData());
		Assert.assertNull(sound.getStemFiles());

		List<String> stems = List.of("/audio/a-1.wav", "/audio/a-2.wav");
		sound.setStemFiles(stems);
		Assert.assertEquals(stems, sound.getStemFiles());
	}

	/**
	 * When neither operand has a key, {@link SoundData#equals(Object)} compares
	 * file paths, and the hash code follows the file path.
	 */
	@Test(timeout = 30000)
	public void equalityByFile() {
		SoundData a = new SoundData("/audio/a.wav");
		SoundData b = new SoundData("/audio/a.wav");
		SoundData c = new SoundData("/audio/b.wav");

		Assert.assertEquals(a, b);
		Assert.assertEquals(a.hashCode(), b.hashCode());
		Assert.assertNotEquals(a, c);
		Assert.assertNotEquals("a SoundData never equals an unrelated type", a, "/audio/a.wav");
	}

	/**
	 * When both operands carry a key, equality is decided by key and stem files,
	 * not by file path.
	 */
	@Test(timeout = 30000)
	public void equalityByKeyAndStems() {
		SoundData a = SoundData.create(null, "key-1", null);
		a.setFile("/audio/a.wav");
		SoundData b = SoundData.create(null, "key-1", null);
		b.setFile("/audio/different.wav");

		Assert.assertEquals("keys match and stems match -> equal regardless of file", a, b);
		Assert.assertEquals(a.hashCode(), b.hashCode());

		b.setStemFiles(List.of("/audio/stem.wav"));
		Assert.assertNotEquals("differing stems break key equality", a, b);

		SoundData d = SoundData.create(null, "key-2", null);
		Assert.assertNotEquals(a, d);
	}

	/**
	 * A keyed sound never equals an unkeyed one, even when both name the same
	 * file, and across both-keyed, neither-keyed and one-keyed pairs every equal
	 * pair has equal hash codes.
	 */
	@Test(timeout = 30000)
	public void equalityAgreesWithHashCode() {
		SoundData keyed = SoundData.create(null, "key-1", null);
		keyed.setFile("/audio/a.wav");
		SoundData keyedOtherFile = SoundData.create(null, "key-1", null);
		keyedOtherFile.setFile("/audio/b.wav");
		SoundData keyedWithStems = SoundData.create(null, "key-1", null);
		keyedWithStems.setFile("/audio/a.wav");
		keyedWithStems.setStemFiles(List.of("/audio/stem.wav"));
		SoundData unkeyed = new SoundData("/audio/a.wav");
		SoundData unkeyedSame = new SoundData("/audio/a.wav");

		Assert.assertNotEquals("one-keyed pair with the same file", keyed, unkeyed);
		Assert.assertNotEquals("one-keyed pair with the same file", unkeyed, keyed);

		List<SoundData> all = List.of(keyed, keyedOtherFile, keyedWithStems, unkeyed, unkeyedSame);
		for (SoundData a : all) {
			for (SoundData b : all) {
				Assert.assertEquals("equals must be symmetric", a.equals(b), b.equals(a));
				if (a.equals(b)) {
					Assert.assertEquals("equal sounds must have equal hash codes", a.hashCode(), b.hashCode());
				}
			}
		}

		Assert.assertEquals(keyed, keyedOtherFile);
		Assert.assertEquals(unkeyed, unkeyedSame);
	}

	/**
	 * {@link SoundData#create(WaveDataProvider)} returns null for a null provider
	 * and extracts the resource path from a {@link FileWaveDataProvider}.
	 */
	@Test(timeout = 30000)
	public void createFromProvider() {
		Assert.assertNull(SoundData.create((WaveDataProvider) null));

		FileWaveDataProvider provider = new FileWaveDataProvider("/audio/from-provider.wav");
		SoundData sound = SoundData.create(provider);
		Assert.assertNotNull(sound);
		Assert.assertEquals("/audio/from-provider.wav", sound.getFile());
	}

	/**
	 * {@link SoundData#toProvider()} yields a file provider that references the
	 * same path.
	 */
	@Test(timeout = 30000)
	public void toProviderUsesFilePath() {
		SoundData sound = new SoundData("/audio/round-trip.wav");
		WaveDataProvider provider = sound.toProvider();
		Assert.assertTrue(provider instanceof FileWaveDataProvider);
		Assert.assertEquals("/audio/round-trip.wav",
				((FileWaveDataProvider) provider).getResourcePath());
	}

	/**
	 * A sound known only by its key has no file, and {@link SoundData#toProvider()}
	 * says so in the same way as {@link SoundData#getFile()}.
	 */
	@Test(timeout = 30000)
	public void toProviderWithoutFile() {
		SoundData sound = SoundData.create(null, "key-only", null);
		Assert.assertNull(sound.getFile());
		Assert.assertNull(sound.toProvider());
	}
}
