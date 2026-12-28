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

package org.almostrealism.studio.routing.test;

import org.almostrealism.studio.routing.MixdownRouting;
import org.almostrealism.studio.routing.MixdownRoutingResolver;

/**
 * Routing documents shared by the routing tests. Each is a {@code .pdsl} test resource
 * under {@code /pdsl/audio/routing/}, so no PDSL is written inside Java strings.
 */
public final class MixdownRoutingFixtures {
	/** A document that does not parse: a layer declaration cut off mid-parameter list. */
	public static final String UNREADABLE_RESOURCE = "/pdsl/audio/routing/unreadable_routing.pdsl";

	/** A single layer the mixdown contract does not name. */
	public static final String EXTRA_LAYER_RESOURCE = "/pdsl/audio/routing/extra_layer.pdsl";

	/** Not instantiable. */
	private MixdownRoutingFixtures() { }

	/**
	 * Returns the text of a routing test resource.
	 *
	 * @param resource the classpath resource path
	 * @return the document text
	 */
	public static String read(String resource) {
		return MixdownRoutingResolver.newLoader().readResource(resource);
	}

	/**
	 * Returns the text of a document that does not parse.
	 *
	 * @return the unreadable document text
	 */
	public static String unreadableText() {
		return read(UNREADABLE_RESOURCE);
	}

	/**
	 * Returns a current-format routing whose document does not parse.
	 *
	 * @return the unreadable routing
	 */
	public static MixdownRouting unreadable() {
		return MixdownRouting.of(MixdownRouting.FORMAT_VERSION, unreadableText());
	}
}
