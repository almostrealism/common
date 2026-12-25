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

package org.almostrealism.audio.data;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * Where an audio sample came from, recorded exactly as the importer provided it.
 *
 * <p>An origin is recorded, never asserted: it carries no licence terms, and
 * its values are neither validated nor normalised. Every component is optional
 * ({@code null} when not provided) and an empty string is kept as given.
 * {@link #webLink()} is the one reading of the link that is not literal: the
 * link that may be opened, if the recorded one is a web link.</p>
 *
 * @param sourceName the name of the source, such as a store or distributor, or {@code null}
 * @param packName   the name of the sample pack or archive, or {@code null}
 * @param sourceUrl  a URL the sample came from, or {@code null}
 */
public record SampleOrigin(String sourceName, String packName, String sourceUrl) {

	/**
	 * Returns the link of this origin that may be opened: {@link #sourceUrl()} with
	 * surrounding white space removed, when it is an absolute {@code http} or
	 * {@code https} URL (in any letter case) with a host.
	 *
	 * @return the trimmed web link, or {@code null} when there is no link or it is
	 *         malformed, relative, hostless or of another scheme
	 */
	public String webLink() {
		if (sourceUrl == null || sourceUrl.isBlank()) return null;

		String link = sourceUrl.trim();
		URI uri;
		try {
			uri = new URI(link);
		} catch (URISyntaxException e) {
			return null;
		}

		boolean web = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
		boolean hosted = uri.getHost() != null && !uri.getHost().isBlank();
		return web && hosted ? link : null;
	}
}
