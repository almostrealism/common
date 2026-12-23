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

/**
 * Selectable signal-routing documents for the mixdown of an
 * {@link org.almostrealism.studio.AudioScene}.
 *
 * <p>The mixdown signal path is a PDSL document. By default it is the document bundled
 * on the classpath; a scene may instead carry its own document (stored with the scene
 * settings beside a routing-format version). Before a caller-supplied document reaches
 * the engine it is validated without touching the live audio graph, and any failure
 * falls back to the bundled default rather than throwing into a render.</p>
 *
 * <ul>
 *   <li>{@link org.almostrealism.studio.routing.MixdownRouting} - the routing source:
 *       the bundled default or a caller-supplied document and its format version</li>
 *   <li>{@link org.almostrealism.studio.routing.MixdownRoutingResolver} - validates a
 *       routing (version, parse, layer contract, dry-run layer build, capability) and
 *       caches the outcome so nothing is repeated per buffer or per genome</li>
 *   <li>{@link org.almostrealism.studio.routing.MixdownRoutingResolution} - the outcome:
 *       the program to build from, and which check failed when it fell back</li>
 *   <li>{@link org.almostrealism.studio.routing.MixdownRoutingCheck} - the validation
 *       steps, in the order they run</li>
 *   <li>{@link org.almostrealism.studio.routing.MixdownRoutingState} - a scene's routing
 *       source, its latest resolution, and the listeners told when it changes</li>
 *   <li>{@link org.almostrealism.studio.routing.MixdownTrace} - the structure of the
 *       mixdown a scene uses, traced from its resolved routing without a playback build,
 *       with per-channel effects, reverb and fallback marks for an application that draws
 *       it</li>
 * </ul>
 */
package org.almostrealism.studio.routing;
