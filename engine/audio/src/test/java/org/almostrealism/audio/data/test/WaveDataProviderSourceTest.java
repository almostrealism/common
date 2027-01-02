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

import org.almostrealism.audio.data.DelegateWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.PathResource;
import org.almostrealism.audio.data.SupplierWaveDataProvider;
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Checks what a {@link WaveDataProvider} reports about where its audio comes
 * from ({@link WaveDataProvider#getResourcePath()},
 * {@link WaveDataProvider#getDelegate()} and
 * {@link WaveDataProvider#getDelegateOffset()}), and the name a
 * {@link PathResource} derives from its path. None of these read the audio, so
 * the files named here need not exist.
 */
public class WaveDataProviderSourceTest extends TestSuiteBase {

	/** A file provider supplies the whole of its file and is no slice. */
	@Test(timeout = 60000)
	public void fileProviderSuppliesItsWholeFile() {
		WaveDataProvider file = new FileWaveDataProvider("/samples/drums/kick.wav");

		Assert.assertEquals("/samples/drums/kick.wav", file.getResourcePath());
		Assert.assertNull(file.getDelegate());
		Assert.assertEquals(0, file.getDelegateOffset());
	}

	/** A delegate is a slice of its delegate at its offset, and supplies no whole file. */
	@Test(timeout = 60000)
	public void delegateIsASliceOfItsDelegate() {
		FileWaveDataProvider file = new FileWaveDataProvider("/samples/drums/kick.wav");
		WaveDataProvider slice = new DelegateWaveDataProvider(file, 1200, 400);

		Assert.assertNull(slice.getResourcePath());
		Assert.assertSame(file, slice.getDelegate());
		Assert.assertEquals(1200, slice.getDelegateOffset());
		Assert.assertEquals("/samples/drums/kick.wav", slice.getDelegate().getResourcePath());
	}

	/** Generated audio supplies no file and is no slice. */
	@Test(timeout = 60000)
	public void generatedAudioHasNoSource() {
		PackedCollection wave = new PackedCollection(8);
		WaveDataProvider generated = new SupplierWaveDataProvider("generated", () -> wave, 44100);

		Assert.assertNull(generated.getResourcePath());
		Assert.assertNull(generated.getDelegate());
		Assert.assertEquals(0, generated.getDelegateOffset());
	}

	/** A resource's name is the last segment of its path, or the whole path without separators. */
	@Test(timeout = 60000)
	public void resourceNameIsTheLastPathSegment() {
		Assert.assertEquals("kick.wav", resource("/samples/drums/kick.wav").getResourceName());
		Assert.assertEquals("kick.wav", resource("kick.wav").getResourceName());
		Assert.assertEquals("", resource("/samples/drums/").getResourceName());
		Assert.assertNull(resource(null).getResourceName());
		Assert.assertEquals("kick.wav", new FileWaveDataProvider("/samples/kick.wav").getResourceName());
	}

	/**
	 * Returns a resource with the given path.
	 *
	 * @param path the path
	 * @return the resource
	 */
	private static PathResource resource(String path) {
		return () -> path;
	}
}
