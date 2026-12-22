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

package org.almostrealism.studio.routing;

import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;

import java.util.Objects;
import java.util.Set;

/**
 * The source of the PDSL document a scene's mixdown is built from: either the bundled
 * default document on the classpath, or a caller-supplied document together with the
 * routing-format version it was written for.
 *
 * <p>Instances are immutable values. The document is kept as an opaque string — it is
 * parsed only by {@link MixdownRoutingResolver}, never while settings are deserialised —
 * so a malformed document can never prevent the rest of a scene's settings from loading.
 * Two routings are equal when they have the same version and document text, which is what
 * the resolver's cache is keyed by.</p>
 */
public final class MixdownRouting {
	/** Classpath resource holding the bundled default mixdown document. */
	public static final String DEFAULT_RESOURCE = "/pdsl/audio/mixdown_manager.pdsl";

	/**
	 * The routing-format version this build writes and understands. A document stored with
	 * any other version is rejected by the {@link MixdownRoutingCheck#VERSION} check without
	 * being parsed.
	 */
	public static final String FORMAT_VERSION = "1";

	/** Every routing-format version this build can validate. */
	private static final Set<String> SUPPORTED_VERSIONS = Set.of(FORMAT_VERSION);

	/** The single bundled-default instance. */
	private static final MixdownRouting DEFAULT = new MixdownRouting(null, null);

	/** The routing-format version, or {@code null} for the bundled default. */
	private final String version;

	/** The PDSL document text, or {@code null} for the bundled default. */
	private final String document;

	/**
	 * Creates a routing value.
	 *
	 * @param version  the routing-format version, or {@code null}
	 * @param document the PDSL document text, or {@code null} for the bundled default
	 */
	private MixdownRouting(String version, String document) {
		this.version = version;
		this.document = document;
	}

	/**
	 * Returns the bundled default routing.
	 *
	 * @return the default routing
	 */
	public static MixdownRouting bundledDefault() {
		return DEFAULT;
	}

	/**
	 * Returns the routing for a stored document and its format version. A {@code null} or
	 * blank document means no custom routing, so the bundled default is returned. The
	 * version is kept exactly as given (including {@code null}); an unsupported version is
	 * reported by the resolver rather than rejected here, so the stored value survives a
	 * save unchanged.
	 *
	 * @param version  the routing-format version the document was written for
	 * @param document the PDSL document text
	 * @return the routing
	 */
	public static MixdownRouting of(String version, String document) {
		if (document == null || document.isBlank()) return DEFAULT;
		return new MixdownRouting(version, document);
	}

	/**
	 * Returns whether this is the bundled default routing.
	 *
	 * @return true for the bundled default
	 */
	public boolean isDefault() {
		return document == null;
	}

	/**
	 * Returns the routing-format version stored with the document.
	 *
	 * @return the version, or {@code null} for the bundled default
	 */
	public String getVersion() {
		return version;
	}

	/**
	 * Returns the caller-supplied PDSL document text.
	 *
	 * @return the document, or {@code null} for the bundled default
	 */
	public String getDocument() {
		return document;
	}

	/**
	 * Returns whether this routing's format version is one this build understands. The
	 * bundled default is always supported.
	 *
	 * @return true when the version can be validated
	 */
	public boolean isSupportedVersion() {
		return isDefault() || (version != null && SUPPORTED_VERSIONS.contains(version.trim()));
	}

	/**
	 * Returns the PDSL text of the bundled default document, for callers that want to show
	 * it or to start a custom document from it.
	 *
	 * @param loader the loader used to read the classpath resource
	 * @return the bundled document text
	 */
	public static String defaultDocument(PdslLoader loader) {
		return loader.readResource(DEFAULT_RESOURCE);
	}

	/**
	 * Parses this routing's document. The bundled default is read through the loader's
	 * classpath resource cache, so it is parsed at most once per JVM; a caller-supplied
	 * document is parsed from its text.
	 *
	 * @param loader the loader to parse with
	 * @return the parsed program
	 * @throws org.almostrealism.dsl.PdslParseException if a supplied document does not parse
	 */
	PdslNode.Program parse(PdslLoader loader) {
		return isDefault() ? loader.parseResource(DEFAULT_RESOURCE) : loader.parse(document);
	}

	/**
	 * Two routings are equal when both version and document text match.
	 *
	 * @param o the other object
	 * @return true when equal
	 */
	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (!(o instanceof MixdownRouting)) return false;
		MixdownRouting other = (MixdownRouting) o;
		return Objects.equals(version, other.version) && Objects.equals(document, other.document);
	}

	/**
	 * Hash of the version and document text.
	 *
	 * @return the hash code
	 */
	@Override
	public int hashCode() {
		return Objects.hash(version, document);
	}

	/**
	 * Describes the routing without its document text.
	 *
	 * @return a short description
	 */
	@Override
	public String toString() {
		return isDefault() ? "MixdownRouting[default]"
				: "MixdownRouting[version=" + version + ", " + document.length() + " chars]";
	}
}
