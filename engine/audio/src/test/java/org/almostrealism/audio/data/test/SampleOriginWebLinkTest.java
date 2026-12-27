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

import org.almostrealism.audio.data.SampleOrigin;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies {@link SampleOrigin#webLink()}: only an absolute {@code http} or {@code https}
 * link with a host is a web link, returned without surrounding white space.
 */
public class SampleOriginWebLinkTest extends TestSuiteBase {

	/** An http or https link with a host is the web link, trimmed, in any scheme case. */
	@Test(timeout = 10000)
	public void webLinksAreTrimmed() {
		Assert.assertEquals("https://alpha.example/night", linkOf("https://alpha.example/night"));
		Assert.assertEquals("http://alpha.example/a?b=c", linkOf("  http://alpha.example/a?b=c \n"));
		Assert.assertEquals("HTTPS://alpha.example", linkOf("HTTPS://alpha.example"));
	}

	/** No link, a blank, malformed, relative or hostless link, or another scheme is no web link. */
	@Test(timeout = 10000)
	public void otherLinksAreNotWebLinks() {
		Assert.assertNull(linkOf(null));
		Assert.assertNull(linkOf(""));
		Assert.assertNull(linkOf("   "));
		Assert.assertNull(linkOf("http://exa mple.com/"));
		Assert.assertNull(linkOf("alpha.example/night"));
		Assert.assertNull(linkOf("https:///night"));
		Assert.assertNull(linkOf("file:///Users/someone/kick.wav"));
		Assert.assertNull(linkOf("ftp://alpha.example/kick.wav"));
		Assert.assertNull(linkOf("javascript:alert(1)"));
	}

	/** The web link reads only the link: the store and pack do not change it, and are kept as given. */
	@Test(timeout = 10000)
	public void storeAndPackAreKept() {
		SampleOrigin origin = new SampleOrigin("alpha.example", "Night Drums", " https://alpha.example/night ");
		Assert.assertEquals("https://alpha.example/night", origin.webLink());
		Assert.assertEquals(" https://alpha.example/night ", origin.sourceUrl());
		Assert.assertEquals("alpha.example", origin.sourceName());
	}

	/** Returns the web link of an origin carrying only the given link. */
	private static String linkOf(String link) {
		return new SampleOrigin(null, null, link).webLink();
	}
}
