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

import org.almostrealism.audio.data.FileWaveDataProviderFilter;
import org.almostrealism.audio.data.FileWaveDataProviderFilter.FilterOn;
import org.almostrealism.audio.data.FileWaveDataProviderFilter.FilterType;
import org.junit.Assert;
import org.junit.Test;

import java.nio.file.Path;

/**
 * Tests that a folder ({@link FilterOn#PATH}) filter saved with a leading separator, such
 * as {@code /drums/kicks}, behaves like the same filter without one: it matches the
 * folder relative to the library root, and coercing a path to match it gives a path
 * relative to the root rather than an absolute one.
 */
public class FileWaveDataProviderFilterTest {
	/** A folder filter with a leading separator matches the folder as it is selected, without one. */
	@Test(timeout = 10000)
	public void leadingSeparatorPathFilterMatchesTheFolder() {
		Assert.assertTrue(new FileWaveDataProviderFilter(FilterOn.PATH, FilterType.EQUALS, "/drums/kicks")
				.matches("drums/kicks"));
		Assert.assertTrue(new FileWaveDataProviderFilter(FilterOn.PATH, FilterType.STARTS_WITH, "/drums")
				.matches("drums/kicks"));
		Assert.assertFalse(new FileWaveDataProviderFilter(FilterOn.PATH, FilterType.EQUALS, "/drums/kicks")
				.matches("drums/snares"));
		Assert.assertTrue(new FileWaveDataProviderFilter(FilterOn.PATH, FilterType.EQUALS, "drums/kicks")
				.matches("drums/kicks"));
	}

	/** Coercing a path to a legacy folder filter gives a path relative to the library root. */
	@Test(timeout = 10000)
	public void leadingSeparatorPathFilterCoercesToARelativePath() {
		FileWaveDataProviderFilter filter =
				new FileWaveDataProviderFilter(FilterOn.PATH, FilterType.EQUALS, "/drums/kicks");

		Path coerced = filter.coerceToMatch(Path.of("other", "x.wav"));
		Assert.assertFalse("not an absolute path: " + coerced, coerced.isAbsolute());
		Assert.assertEquals(Path.of("drums", "kicks", "x.wav"), coerced);
		Assert.assertEquals("the stored value is left as saved", "/drums/kicks", filter.getFilter());
	}

	/** A name filter is compared exactly as saved; only folder filters drop the separator. */
	@Test(timeout = 10000)
	public void nameFilterIsComparedAsSaved() {
		FileWaveDataProviderFilter filter =
				new FileWaveDataProviderFilter(FilterOn.NAME, FilterType.STARTS_WITH, "/kick");
		Assert.assertFalse(filter.matches("kick.wav"));
		Assert.assertTrue(filter.matches("/kick.wav"));
	}
}
