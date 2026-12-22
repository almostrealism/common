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

/**
 * The checks a caller-supplied {@link MixdownRouting} passes through before it is used,
 * in the order {@link MixdownRoutingResolver} runs them. A failed check is recorded on the
 * {@link MixdownRoutingResolution} that fell back, so an application can say which step
 * rejected the document.
 */
public enum MixdownRoutingCheck {
	/**
	 * The routing-format version is one this build understands. Checked before parsing, so a
	 * document written for a newer format is never parsed under the wrong rules.
	 */
	VERSION,

	/** The document parses as PDSL. */
	PARSE,

	/**
	 * The document declares the mixdown layer being built, with the same parameter names and
	 * types (in the same order) as the bundled document, and imports nothing. This keeps a
	 * custom routing a parameterisation of the bundled topology, so the argument contract of
	 * {@link org.almostrealism.studio.arrange.MixdownManagerPdslAdapter} stays satisfiable.
	 */
	CONTRACT,

	/**
	 * A dry-run build of the mixdown layer at the scene's shape, with the adapter's argument
	 * map, succeeds. The block is built but never compiled or run.
	 */
	BUILD,

	/**
	 * The channel selection is one the mixdown can render
	 * ({@link org.almostrealism.studio.arrange.MixdownManager#supportsPdslMixdown}).
	 */
	CAPABILITY,

	/**
	 * The backstop: a routing that passed validation failed when the runner compiled or first
	 * ran it, so the runner rebuilt the mixdown from the bundled default.
	 */
	RUNTIME
}
