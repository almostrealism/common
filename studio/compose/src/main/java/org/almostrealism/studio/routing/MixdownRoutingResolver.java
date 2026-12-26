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
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.Console;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.model.Block;
import org.almostrealism.studio.arrange.MixdownManager;
import org.almostrealism.studio.arrange.MixdownManagerPdslAdapter;
import org.almostrealism.studio.dsl.audio.AudioDspPrimitives;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 *   <li>{@link MixdownRoutingCheck#CAPABILITY} — the mixdown is built from a routing
 *       document at all ({@link MixdownManager#enablePdslMixdown}), and the channel selection
 *       is one it supports ({@link MixdownManager#supportsPdslMixdown}).</li>
 * </ol>
 *
 * <p><b>Never throws into the render path.</b> Every failure, including an exception from
 * the caller's argument factory, becomes a fallback resolution whose program is the bundled
 * default's. A runner that still fails to compile an accepted routing reports it through
 * {@link #recordRuntimeFailure}, so later builds go straight to the default.</p>
 *
 * <p><b>Parse once, validate once.</b> The outcome of the first four checks is cached,
 * keyed by the routing (version and document text), the layer name, the dry-run input
 * shape (which carries the channel rows and the buffer size) and the caller's build
 * configuration (everything else the argument map is built from, such as the filter order,
 * delay length and channel selection), so rebuilding a runner — per genome, per cycle, or
 * on a cloned scene — repeats none of it, while an outcome found for one build is never
 * applied to a different one. The cache holds at most
 * {@link #CACHE_CAPACITY} outcomes, evicting the least recently used, so a session that
 * loads or edits many routings does not grow it without bound; an evicted routing is simply
 * validated again. The capability check is a cheap pure function of the channel selection
 * and the mixdown switch, and runs on each call. The bundled default is never validated: it is trusted, parsed
 * through the loader's resource cache, and resolved exactly as it was before routings were
 * selectable.</p>
 *
 * <p><b>The dry-run owns its arguments.</b> The argument map the caller's factory returns
 * is used only for the dry-run build, and every {@link PackedCollection} value in it (the
 * native-backed state and automation buffers) is destroyed once the build has been tried,
 * whether it succeeded or not, as is the built block. A factory must therefore return
 * freshly allocated collections, never storage the live audio graph still uses. Producer
 * values are left alone: they may read state the scene owns (its genes), and hold no
 * storage of their own until evaluated.</p>
 */
public final class MixdownRoutingResolver {
	/** The most validation outcomes kept; the least recently used is evicted beyond this. */
	public static final int CACHE_CAPACITY = 32;

	/** Cached validation outcomes for caller-supplied routings, in access order. */
	private static final Map<Key, MixdownRoutingResolution> CACHE = Collections.synchronizedMap(
			new LinkedHashMap<>(16, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<Key, MixdownRoutingResolution> eldest) {
					return size() > CACHE_CAPACITY;
				}
			});

	/**
	 * Cache key: the routing, the layer built from it, the input shape it is built at, and the
	 * configuration its argument map is built from. The shape carries both the channel rows and
	 * the buffer size, and the configuration everything else a build depends on, so a build or
	 * runtime failure found for one build never forces the default for another.
	 *
	 * @param routing            the routing
	 * @param layerName          the mixdown layer
	 * @param inputShape         the layer's input shape
	 * @param buildConfiguration the argument-map configuration, or {@code null} for none
	 */
	private record Key(MixdownRouting routing, String layerName, TraversalPolicy inputShape,
					   Object buildConfiguration) { }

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
	 * Resolves a routing for building {@code layerName} over {@code channels} with no build
	 * configuration beyond the input shape; see
	 * {@link #resolve(MixdownRouting, String, TraversalPolicy, Object, List, Function)}.
	 *
	 * @param routing     the routing to resolve; {@code null} means the bundled default
	 * @param layerName   the mixdown layer that will be built
	 * @param inputShape  the layer's input shape for the dry-run build
	 * @param channels    the channel selection that will be rendered
	 * @param argsFactory produces the argument map for a layer, as the runner will supply it
	 * @return the resolution; never {@code null}
	 */
	public static MixdownRoutingResolution resolve(MixdownRouting routing, String layerName,
												   TraversalPolicy inputShape, List<Integer> channels,
												   Function<String, Map<String, Object>> argsFactory) {
		return resolve(routing, layerName, inputShape, null, channels, argsFactory);
	}

	/**
	 * Resolves a routing for building {@code layerName} over {@code channels}.
	 *
	 * @param routing            the routing to resolve; {@code null} means the bundled default
	 * @param layerName          the mixdown layer that will be built
	 * @param inputShape         the layer's input shape for the dry-run build
	 * @param buildConfiguration the configuration {@code argsFactory} builds from (must
	 *                           define {@code equals} and {@code hashCode}), or {@code null}
	 * @param channels           the channel selection that will be rendered
	 * @param argsFactory        produces the argument map for a layer, as the runner will
	 *                           supply it
	 * @return the resolution; never {@code null}, and its program is always buildable
	 *         as far as validation can tell
	 */
	public static MixdownRoutingResolution resolve(MixdownRouting routing, String layerName,
												   TraversalPolicy inputShape, Object buildConfiguration,
												   List<Integer> channels,
												   Function<String, Map<String, Object>> argsFactory) {
		MixdownRouting requested = routing == null ? MixdownRouting.bundledDefault() : routing;
		if (requested.isDefault()) {
			return MixdownRoutingResolution.accepted(requested, defaultProgram());
		}

		Key key = new Key(requested, layerName, inputShape, buildConfiguration);
		MixdownRoutingResolution validated = CACHE.get(key);
		if (validated == null) {
			// Validated outside the cache's lock, so one slow dry-run never blocks another
			// routing's lookup; if two threads race, the first outcome stored wins (and a
			// runtime failure recorded meanwhile is never overwritten)
			MixdownRoutingResolution fresh = validate(requested, layerName, inputShape, argsFactory);
			MixdownRoutingResolution stored = CACHE.putIfAbsent(key, fresh);
			validated = stored == null ? fresh : stored;
		}
		if (validated.isFallback()) return validated;

		String unsupported = capabilityViolation(channels);
		if (unsupported != null) {
			return MixdownRoutingResolution.fallback(requested, defaultProgram(),
					MixdownRoutingCheck.CAPABILITY, unsupported);
		}

		return validated;
	}

	/**
	 * Returns why the mixdown cannot render a routing for a channel selection, or
	 * {@code null} when it can: the PDSL mixdown must be switched on (the Java mixdown is
	 * not built from a routing document, so a routing would be silently ignored) and must
	 * support the selection. This is the {@link MixdownRoutingCheck#CAPABILITY} check, and the
	 * one test of whether a mixdown is built from a routing document at all.
	 *
	 * @param channels the channel selection
	 * @return the violation, or {@code null}
	 */
	public static String capabilityViolation(List<Integer> channels) {
		if (!MixdownManager.enablePdslMixdown) {
			return "the PDSL mixdown is disabled (AR_PDSL_MIXDOWN), so no routing document is used";
		}
		if (!MixdownManager.supportsPdslMixdown(channels)) {
			return "channel selection " + channels + " is not supported by the mixdown";
		}
		return null;
	}

	/**
	 * Records a runtime failure for a build with no configuration beyond the input shape; see
	 * {@link #recordRuntimeFailure(MixdownRouting, String, TraversalPolicy, Object, Throwable)}.
	 *
	 * @param routing    the routing that failed
	 * @param layerName  the layer being built
	 * @param inputShape the layer's input shape it was built at
	 * @param failure    what went wrong
	 * @return the fallback resolution to use instead
	 */
	public static MixdownRoutingResolution recordRuntimeFailure(MixdownRouting routing, String layerName,
																TraversalPolicy inputShape, Throwable failure) {
		return recordRuntimeFailure(routing, layerName, inputShape, null, failure);
	}

	/**
	 * Records that an accepted routing failed when a runner compiled or first ran it. The
	 * cached outcome for that routing, layer, input shape and build configuration becomes a
	 * {@link MixdownRoutingCheck#RUNTIME} fallback, so later identical builds use the default
	 * directly; builds at other shapes or configurations are unaffected.
	 *
	 * @param routing            the routing that failed
	 * @param layerName          the layer being built
	 * @param inputShape         the layer's input shape it was built at
	 * @param buildConfiguration the configuration it was built from, or {@code null}
	 * @param failure            what went wrong
	 * @return the fallback resolution to use instead
	 */
	public static MixdownRoutingResolution recordRuntimeFailure(MixdownRouting routing, String layerName,
																TraversalPolicy inputShape,
																Object buildConfiguration, Throwable failure) {
		MixdownRoutingResolution fallback = MixdownRoutingResolution.fallback(routing, defaultProgram(),
				MixdownRoutingCheck.RUNTIME, describe(failure));
		CACHE.put(new Key(routing, layerName, inputShape, buildConfiguration), fallback);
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
			dryRun(loader, program, layerName, inputShape, argsFactory);
		} catch (Exception e) {
			return fail(routing, MixdownRoutingCheck.BUILD, describe(e));
		}

		return MixdownRoutingResolution.accepted(routing, program);
	}

	/**
	 * Builds a mixdown layer without compiling or running it, then releases the built block and
	 * the argument map it was built from. This is the {@link MixdownRoutingCheck#BUILD} check
	 * and, with a loader that records a {@link org.almostrealism.dsl.PdslTrace}, the build a
	 * {@link MixdownTrace} shows.
	 *
	 * @param loader      the loader to build with
	 * @param program     the parsed program that declares the layer
	 * @param layerName   the layer to build
	 * @param inputShape  the layer's input shape
	 * @param argsFactory produces the layer's argument map, freshly allocated for this build
	 * @throws RuntimeException if the argument map or the layer cannot be built
	 */
	public static void dryRun(PdslLoader loader, PdslNode.Program program, String layerName,
							  TraversalPolicy inputShape,
							  Function<String, Map<String, Object>> argsFactory) {
		Map<String, Object> args = null;
		Block block = null;
		try {
			args = argsFactory.apply(layerName);
			block = loader.buildLayer(program, layerName, inputShape, args);
		} finally {
			releaseDryRun(args, block);
		}
	}

	/**
	 * Destroys every {@link PackedCollection} value of a mixdown argument map (as
	 * {@link MixdownManagerPdslAdapter#buildArgsMap()} builds it). Every such collection is
	 * allocated fresh for that map, so a caller that abandons a map (a dry-run, or a runner
	 * build that failed before the map was put to use) can release its native storage at
	 * once. Producer values are left alone: they may read state the scene owns.
	 *
	 * @param args the argument map, or {@code null} for nothing to release
	 */
	public static void releaseArguments(Map<String, Object> args) {
		if (args == null) return;
		args.values().stream()
				.filter(PackedCollection.class::isInstance)
				.map(PackedCollection.class::cast)
				.forEach(PackedCollection::destroy);
	}

	/**
	 * Releases what a dry-run build allocated: the built block (when it holds resources) and
	 * every {@link PackedCollection} value of the argument map the factory produced for it. A
	 * failure to release is logged rather than thrown, since validation never throws into
	 * the render path.
	 *
	 * @param args  the dry-run argument map, or {@code null} when the factory failed
	 * @param block the built block, or {@code null} when the build failed
	 */
	private static void releaseDryRun(Map<String, Object> args, Block block) {
		try {
			Destroyable.destroy(block);
			releaseArguments(args);
		} catch (RuntimeException e) {
			Console.root().warn("Could not release the mixdown routing dry-run", e);
		}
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
