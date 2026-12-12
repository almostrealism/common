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

import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies {@link FileWaveDataProviderNode#isSupported(String)}, the single
 * definition of "an audio file the library reads" shared by the file tree and by
 * sample-pack import.
 */
public class FileWaveDataProviderNodeTest extends TestSuiteBase {

	/**
	 * A {@code .wav} name is supported regardless of case, a name shorter than the
	 * extension is handled without throwing, a staged {@code .part} and a
	 * {@code .zip} are not supported, and a null name is not supported.
	 */
	@Test(timeout = 60000)
	public void supportIsCaseInsensitiveWavExtension() {
		Assert.assertTrue(FileWaveDataProviderNode.isSupported("a.wav"));
		Assert.assertTrue(FileWaveDataProviderNode.isSupported("A.WAV"));
		Assert.assertFalse(FileWaveDataProviderNode.isSupported("x"));
		Assert.assertFalse(FileWaveDataProviderNode.isSupported("a.wav.part"));
		Assert.assertFalse(FileWaveDataProviderNode.isSupported("pack.zip"));
		Assert.assertFalse(FileWaveDataProviderNode.isSupported(null));
	}
}
