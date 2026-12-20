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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.studio.arrange.MixdownManager;
import org.almostrealism.studio.dsl.audio.AudioDspPrimitives;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Resolves a {@link MixdownRouting} into the program a mixdown is built from, validating a
 * caller-supplied document first and falling back to the bundled default on any failure.
 *
 * <p><b>Validation</b> runs these checks in order, stopping at the first that fails
 * (see {@link MixdownRoutingCheck}):</p>
 * <ol>
 *   <li>{@link MixdownRoutingCheck#VERSION} — the routing-format version is supported; an
 *       unknown version is rejected without parsing.</li>
 *   <li>{@link MixdownRoutingCheck#PARSE} — the document parses.</li>
 *   <li>{@link MixdownRoutingCheck#CONTRACT} — the document imports nothing, declares only
 *       layer names the bundled document declares, and declares the layer being built with the
 *       bundled layer's parameter names and types, so a custom routing is a parameterisation of
 *       the bundled topology rather than a new one.</li>
 *   <li>{@link MixdownRoutingCheck#BUILD} — a dry-run build of that layer at the scene's shape
 *       with the caller's argument map succeeds. The block is never compiled or run, and
 *       nothing of the caller's live audio graph is touched.</li>
 *   <li>{@link MixdownRoutingCheck#CAPABILITY} — the channel selection is one the mixdown
 *       supports ({@link MixdownManager#supportsPdslMixdown}).</li>
 * </ol>
 *
 * <p><b>Never throws into the render path.</b> Every failure, including an exception from
 * the caller's argument factory, becomes a fallback resolution whose program is the bundled
 * default's. A runner that still fails to compile an accepted routing reports it through
 * {@link #recordRuntimeFailure}, so later builds go straight to the default.</p>
 *
 * <p><b>Parse once, validate once.</b> The outcome of the first four checks is cached for
 * the JVM, keyed by the routing (version and document text), the layer name and the channel
 * count, so rebuilding a runner — per genome, per cycle, or on a cloned scene — repeats
 * none of it. The capability check is a cheap pure function of the channel selection and
 * runs on each call. The bundled default is never validated: it is trusted, parsed through
 * the loader's resource cache, and resolved exactly as it was before routings were
 * selectable.</p>
 */
public final class MixdownRoutingResolver {
	/** Cached validation outcomes for caller-supplied routings. */
	private static final Map<Key, MixdownRoutingResolution> CACHE = new ConcurrentHashMap<>();

	/**
	 * Cache key: the routing, the layer built from it, and the number of channels it is built
	 * for. The signal size is not part of the key — the dry-run validates the layer's structure
	 * at the scene's channel shape, and a size-specific failure is caught by the runtime
	 * backstop.
	 *
	 * @param routing      the routing
	 * @param layerName    the mixdown layer
	 * @param channelCount the channel count
	 */
	private record Key(MixdownRouting routing, String layerName, int channelCount) { }

	/** Not instantiable. */
	private MixdownRoutingResolver() { }

	/**
	 * Creates a loader with the audio primitives registered, as every mixdown build uses.
	 *
	 * @return a new loader
	 */
	public static PdslLoader newLoader() {
		return new PdslLoader(AudioDspPrimitives::registerWith);
	}

	/**
	 * Returns the bundled default document's parsed program (cached per JVM by the loader).
	 *
	 * @return the default program
	 */
	public static PdslNode.Program defaultProgram() {
		return MixdownRouting.bundledDefault().parse(newLoader());
	}

	/**
	 * Resolves a routing for building {@code layerName} over {@code channels}.
	 *
	 * @param routing     the routing to resolve; {@code null} means the bundled default
	 * @param layerName   the mixdown layer that will be built
	 * @param inputShape  the layer's input shape for the dry-run build
	 * @param channels    the channel selection that will be rendered
	 * @param argsFactory produces the argument map for a layer, as the runner will supply it
	 * @return the resolution; never {@code null}, and its program is always buildable
	 *         as far as validation can tell
	 */
	public static MixdownRoutingResolution resolve(MixdownRouting routing, String layerName,
												   TraversalPolicy inputShape, List<Integer> channels,
												   Function<String, Map<String, Object>> argsFactory) {
		MixdownRouting requested = routing == null ? MixdownRouting.bundledDefault() : routing;
		if (requested.isDefault()) {
			return MixdownRoutingResolution.accepted(requested, defaultProgram());
		}

		MixdownRoutingResolution validated = CACHE.computeIfAbsent(
				new Key(requested, layerName, channels.size()),
				key -> validate(requested, layerName, inputShape, argsFactory));
		if (validated.isFallback()) return validated;

		if (!MixdownManager.supportsPdslMixdown(channels)) {
			return MixdownRoutingResolution.fallback(requested, defaultProgram(),
					MixdownRoutingCheck.CAPABILITY,
					"channel selection " + channels + " is not supported by the mixdown");
		}

		return validated;
	}

	/**
	 * Records that an accepted routing failed when a runner compiled or first ran it. The
	 * cached outcome for that routing, layer and channel count becomes a
	 * {@link MixdownRoutingCheck#RUNTIME} fallback, so later builds use the default directly.
	 *
	 * @param routing      the routing that failed
	 * @param layerName    the layer being built
	 * @param channelCount the channel count it was built for
	 * @param failure      what went wrong
	 * @return the fallback resolution to use instead
	 */
	public static MixdownRoutingResolution recordRuntimeFailure(MixdownRouting routing, String layerName,
																int channelCount, Throwable failure) {
		MixdownRoutingResolution fallback = MixdownRoutingResolution.fallback(routing, defaultProgram(),
				MixdownRoutingCheck.RUNTIME, describe(failure));
		CACHE.put(new Key(routing, layerName, channelCount), fallback);
		return fallback;
	}

	/**
	 * Forgets every cached validation outcome. Intended for tests and for callers that change
	 * something a cached outcome depended on.
	 */
	public static void clearCache() {
		CACHE.clear();
	}

	/**
	 * Runs the version, parse, contract and dry-run build checks for a caller-supplied
	 * routing.
	 *
	 * @param routing     the routing to validate
	 * @param layerName   the layer to build
	 * @param inputShape  the dry-run input shape
	 * @param argsFactory produces the layer's argument map
	 * @return the accepted or fallback resolution
	 */
	private static MixdownRoutingResolution validate(MixdownRouting routing, String layerName,
													 TraversalPolicy inputShape,
													 Function<String, Map<String, Object>> argsFactory) {
		if (!routing.isSupportedVersion()) {
			return fail(routing, MixdownRoutingCheck.VERSION,
					"routing-format version " + routing.getVersion() + " is not supported (expected "
							+ MixdownRouting.FORMAT_VERSION + ")");
		}

		PdslLoader loader = newLoader();
		PdslNode.Program program;
		try {
			program = routing.parse(loader);
		} catch (Exception e) {
			return fail(routing, MixdownRoutingCheck.PARSE, describe(e));
		}

		String violation = contractViolation(program, defaultProgram(), layerName);
		if (violation != null) {
			return fail(routing, MixdownRoutingCheck.CONTRACT, violation);
		}

		try {
			Map<String, Object> args = argsFactory.apply(layerName);
			loader.buildLayer(program, layerName, inputShape, args);
		} catch (Exception e) {
			return fail(routing, MixdownRoutingCheck.BUILD, describe(e));
		}

		return MixdownRoutingResolution.accepted(routing, program);
	}

	/**
	 * Returns why a program does not meet the layer contract, or {@code null} when it does.
	 *
	 * @param program   the caller's program
	 * @param bundled   the bundled default program
	 * @param layerName the layer that will be built
	 * @return the violation, or {@code null}
	 */
	static String contractViolation(PdslNode.Program program, PdslNode.Program bundled, String layerName) {
		if (!program.getImports().isEmpty()) {
			return "a routing document must be self-contained and import nothing";
		}

		Set<String> allowed = layerNames(bundled);
		List<String> unknown = layerNames(program).stream()
				.filter(name -> !allowed.contains(name)).sorted().collect(Collectors.toList());
		if (!unknown.isEmpty()) {
			return "layers " + unknown + " are not layers of the bundled routing";
		}

		PdslNode.LayerDef actual = layer(program, layerName);
		if (actual == null) {
			return "the document does not declare layer " + layerName;
		}

		PdslNode.LayerDef expected = layer(bundled, layerName);
		String actualSignature = signature(actual);
		String expectedSignature = expected == null ? "" : signature(expected);
		if (!actualSignature.equals(expectedSignature)) {
			return "layer " + layerName + " declares (" + actualSignature
					+ ") but the mixdown supplies (" + expectedSignature + ")";
		}

		return null;
	}

	/**
	 * Returns the names of the layers a program declares.
	 *
	 * @param program the program
	 * @return the layer names
	 */
	private static Set<String> layerNames(PdslNode.Program program) {
		return program.getDefinitions().stream()
				.filter(d -> d instanceof PdslNode.LayerDef)
				.map(PdslNode.Definition::getName)
				.collect(Collectors.toSet());
	}

	/**
	 * Returns the layer of the given name a program declares.
	 *
	 * @param program the program
	 * @param name    the layer name
	 * @return the layer, or {@code null}
	 */
	private static PdslNode.LayerDef layer(PdslNode.Program program, String name) {
		return program.getDefinitions().stream()
				.filter(d -> d instanceof PdslNode.LayerDef && name.equals(d.getName()))
				.map(d -> (PdslNode.LayerDef) d)
				.findFirst().orElse(null);
	}

	/**
	 * Returns a layer's parameter names and types in declaration order.
	 *
	 * @param layer the layer
	 * @return the signature, e.g. {@code "channels:int, signal_size:int"}
	 */
	private static String signature(PdslNode.LayerDef layer) {
		return layer.getParameters().stream()
				.map(p -> p.getName() + ":" + p.getTypeName())
				.collect(Collectors.joining(", "));
	}

	/**
	 * Returns a fallback to the bundled default for a failed check.
	 *
	 * @param routing the rejected routing
	 * @param check   the failed check
	 * @param detail  why it failed
	 * @return the fallback resolution
	 */
	private static MixdownRoutingResolution fail(MixdownRouting routing, MixdownRoutingCheck check,
												 String detail) {
		return MixdownRoutingResolution.fallback(routing, defaultProgram(), check, detail);
	}

	/**
	 * Describes a failure for logs.
	 *
	 * @param failure the failure
	 * @return its type and message
	 */
	private static String describe(Throwable failure) {
		String message = failure.getMessage();
		return failure.getClass().getSimpleName() + (message == null ? "" : ": " + message);
	}
}
