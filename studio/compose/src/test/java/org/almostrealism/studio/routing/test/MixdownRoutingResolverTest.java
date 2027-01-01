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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.music.data.ChannelInfo;
import org.almostrealism.audio.tone.DefaultKeyboardTuning;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.AudioSceneRealtimeRunner;
import org.almostrealism.studio.arrange.MixdownManager;
import org.almostrealism.studio.arrange.MixdownManagerPdslAdapter;
import org.almostrealism.studio.routing.MixdownRouting;
import org.almostrealism.studio.routing.MixdownRoutingCheck;
import org.almostrealism.studio.routing.MixdownRoutingResolution;
import org.almostrealism.studio.routing.MixdownRoutingResolver;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Tests resolving, validating and falling back for {@link MixdownRouting}: each
 * {@link MixdownRoutingCheck} rejects what it should and the result is always the bundled
 * default's program, a valid custom document is accepted, validation is cached, and a
 * scene records the outcome for its listeners.
 */
public class MixdownRoutingResolverTest extends TestSuiteBase {
	/** The layer the dry-run checks build in the stubbed tests. */
	private static final String LAYER = "mixdown_master";

	/** A two-channel selection, the zero-based prefix the mixdown supports. */
	private static final List<Integer> CHANNELS = List.of(0, 1);

	/** A dry-run input shape for the stubbed tests. */
	private static final TraversalPolicy SHAPE = new TraversalPolicy(2, 256);

	/** Forgets cached outcomes so each test validates afresh. */
	@Before
	public void clearCache() {
		MixdownRoutingResolver.clearCache();
	}

	/** Leaves no cached outcome behind for other tests. */
	@After
	public void clearCacheAfter() {
		MixdownRoutingResolver.clearCache();
	}

	/**
	 * Returns the bundled document text.
	 *
	 * @return the default PDSL document
	 */
	private static String bundledText() {
		return MixdownRouting.defaultDocument(MixdownRoutingResolver.newLoader());
	}

	/**
	 * Returns an argument factory that counts its calls and supplies an empty map (enough to
	 * reach the dry-run build, which then fails because the arguments are missing).
	 *
	 * @param calls the call counter
	 * @return the factory
	 */
	private static Function<String, Map<String, Object>> countingArgs(AtomicInteger calls) {
		return layer -> {
			calls.incrementAndGet();
			return new HashMap<>();
		};
	}

	/**
	 * Resolves a routing over the stub shape with an argument factory that must not be
	 * reached.
	 *
	 * @param routing the routing
	 * @return the resolution
	 */
	private static MixdownRoutingResolution resolveWithoutBuild(MixdownRouting routing) {
		return MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, CHANNELS, layer -> {
			throw new AssertionError("the dry-run build must not be reached");
		});
	}

	/**
	 * Asserts a resolution fell back to the bundled default because of the given check.
	 *
	 * @param resolution the resolution
	 * @param check      the expected failed check
	 */
	private static void assertFallback(MixdownRoutingResolution resolution, MixdownRoutingCheck check) {
		Assert.assertTrue("expected a fallback, got " + resolution, resolution.isFallback());
		Assert.assertEquals(check, resolution.getFailedCheck());
		Assert.assertFalse(resolution.isCustom());
		Assert.assertNotNull(resolution.getDetail());
		Assert.assertSame("a fallback must build from the bundled default",
				MixdownRoutingResolver.defaultProgram(), resolution.getProgram());
	}

	/** No custom routing resolves to the bundled program with no validation at all. */
	@Test(timeout = 60000)
	public void defaultRoutingIsUsedWithoutValidation() {
		for (MixdownRouting routing : new MixdownRouting[] {
				null, MixdownRouting.bundledDefault(), MixdownRouting.of("1", null),
				MixdownRouting.of("1", "  ") }) {
			MixdownRoutingResolution resolution = resolveWithoutBuild(routing);
			Assert.assertFalse(resolution.isFallback());
			Assert.assertFalse(resolution.isCustom());
			Assert.assertTrue(resolution.getRequested().isDefault());
			Assert.assertSame(MixdownRoutingResolver.defaultProgram(), resolution.getProgram());
		}
	}

	/** An unknown routing-format version falls back without the document being parsed. */
	@Test(timeout = 60000)
	public void unknownVersionFallsBackWithoutParsing() {
		// Not PDSL at all: a PARSE failure here would mean the document was parsed
		assertFallback(resolveWithoutBuild(MixdownRouting.of("99", "this is not a routing {")),
				MixdownRoutingCheck.VERSION);
		assertFallback(resolveWithoutBuild(MixdownRouting.of(null, bundledText())),
				MixdownRoutingCheck.VERSION);
	}

	/** A document that does not parse falls back, and the resolver does not throw. */
	@Test(timeout = 60000)
	public void parseErrorFallsBack() {
		assertFallback(resolveWithoutBuild(MixdownRoutingFixtures.unreadable()), MixdownRoutingCheck.PARSE);
	}

	/** A document missing the mixdown layer, or declaring other layers, breaks the contract. */
	@Test(timeout = 60000)
	public void layerContractViolationsFallBack() {
		String renamed = bundledText().replace("layer mixdown_master(", "layer mixdown_main(");
		Assert.assertNotEquals(bundledText(), renamed);
		assertFallback(resolveWithoutBuild(MixdownRouting.of(MixdownRouting.FORMAT_VERSION, renamed)),
				MixdownRoutingCheck.CONTRACT);

		String extraLayer = bundledText() + "\n"
				+ MixdownRoutingFixtures.read(MixdownRoutingFixtures.EXTRA_LAYER_RESOURCE);
		assertFallback(resolveWithoutBuild(MixdownRouting.of(MixdownRouting.FORMAT_VERSION, extraLayer)),
				MixdownRoutingCheck.CONTRACT);

		String changedParameter = bundledText().replace(
				"mixdown_master(channels: int, signal_size: int, fir_taps",
				"mixdown_master(channels: int, signal_size: int, taps");
		Assert.assertNotEquals(bundledText(), changedParameter);
		assertFallback(resolveWithoutBuild(MixdownRouting.of(MixdownRouting.FORMAT_VERSION, changedParameter)),
				MixdownRoutingCheck.CONTRACT);
	}

	/**
	 * A dry-run build failure — here an argument map missing every argument, and an argument
	 * factory that throws — falls back instead of throwing.
	 */
	@Test(timeout = 60000)
	public void dryRunBuildFailureFallsBack() {
		MixdownRouting routing = MixdownRouting.of(MixdownRouting.FORMAT_VERSION, bundledText());
		AtomicInteger calls = new AtomicInteger();
		assertFallback(MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, CHANNELS, countingArgs(calls)),
				MixdownRoutingCheck.BUILD);
		Assert.assertEquals(1, calls.get());

		MixdownRoutingResolver.clearCache();
		assertFallback(MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, CHANNELS, layer -> {
			throw new IllegalStateException("no arguments");
		}), MixdownRoutingCheck.BUILD);
	}

	/**
	 * A routing is validated once per layer and input shape, however often it is resolved;
	 * another buffer size is validated afresh rather than handed the first size's outcome.
	 */
	@Test(timeout = 60000)
	public void validationIsCachedPerShape() {
		MixdownRouting routing = MixdownRouting.of(MixdownRouting.FORMAT_VERSION, bundledText());
		AtomicInteger calls = new AtomicInteger();
		MixdownRoutingResolution first = MixdownRoutingResolver.resolve(
				routing, LAYER, SHAPE, CHANNELS, countingArgs(calls));
		for (int i = 0; i < 5; i++) {
			MixdownRoutingResolution again = MixdownRoutingResolver.resolve(
					MixdownRouting.of(MixdownRouting.FORMAT_VERSION, bundledText()),
					LAYER, new TraversalPolicy(2, 256), CHANNELS, countingArgs(calls));
			Assert.assertSame(first, again);
		}
		Assert.assertEquals("the dry-run must run once for one shape", 1, calls.get());

		TraversalPolicy otherSize = new TraversalPolicy(2, 512);
		MixdownRoutingResolution resized = MixdownRoutingResolver.resolve(
				routing, LAYER, otherSize, CHANNELS, countingArgs(calls));
		Assert.assertNotSame(first, resized);
		Assert.assertEquals("another buffer size must be validated", 2, calls.get());
		Assert.assertSame(resized, MixdownRoutingResolver.resolve(
				routing, LAYER, otherSize, CHANNELS, countingArgs(calls)));
		Assert.assertEquals(2, calls.get());
	}

	/**
	 * A runtime failure recorded for an accepted routing replaces its cached outcome at that
	 * shape only: a build at another buffer size still validates the routing itself.
	 */
	@Test(timeout = 60000)
	public void runtimeFailureIsRememberedForItsShape() {
		MixdownRouting routing = MixdownRouting.of(MixdownRouting.FORMAT_VERSION, bundledText());
		assertFallback(MixdownRoutingResolver.recordRuntimeFailure(routing, LAYER, SHAPE,
				new IllegalStateException("compile failed")), MixdownRoutingCheck.RUNTIME);
		assertFallback(resolveWithoutBuild(routing), MixdownRoutingCheck.RUNTIME);

		AtomicInteger calls = new AtomicInteger();
		MixdownRoutingResolution otherSize = MixdownRoutingResolver.resolve(routing, LAYER,
				new TraversalPolicy(2, 512), CHANNELS, countingArgs(calls));
		Assert.assertEquals("another size must reach its own dry-run", 1, calls.get());
		// The counting factory's empty map fails the build, not the recorded runtime check
		assertFallback(otherSize, MixdownRoutingCheck.BUILD);
	}

	/**
	 * Returns an adapter configuration for the stub shape with the given filter order.
	 *
	 * @param filterOrder the FIR filter order
	 * @return the configuration
	 */
	private static MixdownManagerPdslAdapter.Config stubConfig(int filterOrder) {
		return new MixdownManagerPdslAdapter.Config(new int[] { 0, 1 }, 256, OutputLine.sampleRate,
				filterOrder, AudioSceneRealtimeRunner.pdslWetLevel, AudioSceneRealtimeRunner.pdslDelaySamples);
	}

	/**
	 * Outcomes are kept per build configuration as well as per shape: an equal configuration
	 * is a cache hit, a different one (here the filter order) is validated afresh, and a
	 * runtime failure recorded for one configuration does not force the default for another.
	 */
	@Test(timeout = 60000)
	public void validationIsCachedPerBuildConfiguration() {
		MixdownRouting routing = MixdownRouting.of(MixdownRouting.FORMAT_VERSION, bundledText());
		AtomicInteger calls = new AtomicInteger();
		MixdownRoutingResolution first = MixdownRoutingResolver.resolve(
				routing, LAYER, SHAPE, stubConfig(40), CHANNELS, countingArgs(calls));
		Assert.assertSame("an equal configuration must hit the cache", first,
				MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, stubConfig(40), CHANNELS,
						countingArgs(calls)));
		Assert.assertEquals(1, calls.get());

		MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, stubConfig(20), CHANNELS, countingArgs(calls));
		Assert.assertEquals("another configuration must be validated", 2, calls.get());

		assertFallback(MixdownRoutingResolver.recordRuntimeFailure(routing, LAYER, SHAPE, stubConfig(40),
				new IllegalStateException("compile failed")), MixdownRoutingCheck.RUNTIME);
		assertFallback(MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, stubConfig(40), CHANNELS,
				countingArgs(calls)), MixdownRoutingCheck.RUNTIME);
		// The other configuration keeps its own (BUILD, from the empty stub map) outcome
		assertFallback(MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, stubConfig(20), CHANNELS,
				countingArgs(calls)), MixdownRoutingCheck.BUILD);
		Assert.assertEquals(2, calls.get());
	}

	/**
	 * A routing whose version check fails, distinct per index, so each fills one cache slot
	 * without a dry-run.
	 *
	 * @param index distinguishes the documents
	 * @return the routing
	 */
	private static MixdownRouting filler(int index) {
		return MixdownRouting.of("99", "filler " + index);
	}

	/**
	 * The cache keeps at most {@link MixdownRoutingResolver#CACHE_CAPACITY} outcomes and evicts
	 * the least recently used: a routing resolved again stays, one left untouched while the
	 * cache fills is validated afresh.
	 */
	@Test(timeout = 60000)
	public void cacheIsBoundedAndEvictsLeastRecentlyUsed() {
		MixdownRouting routing = MixdownRouting.of(MixdownRouting.FORMAT_VERSION, bundledText());
		AtomicInteger calls = new AtomicInteger();
		MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, CHANNELS, countingArgs(calls));
		Assert.assertEquals(1, calls.get());

		int capacity = MixdownRoutingResolver.CACHE_CAPACITY;
		for (int i = 0; i < capacity - 1; i++) {
			assertFallback(resolveWithoutBuild(filler(i)), MixdownRoutingCheck.VERSION);
		}

		// Full but not over: the routing is still cached, and this lookup makes it the most recent
		MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, CHANNELS, countingArgs(calls));
		Assert.assertEquals("a cached routing must not be validated again", 1, calls.get());

		// One more entry evicts the least recently used filler, not the routing just read
		assertFallback(resolveWithoutBuild(filler(capacity)), MixdownRoutingCheck.VERSION);
		MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, CHANNELS, countingArgs(calls));
		Assert.assertEquals("a recently used routing must survive eviction", 1, calls.get());

		// A cache's worth of other routings pushes it out, so it is validated again
		for (int i = 0; i < capacity; i++) {
			resolveWithoutBuild(filler(capacity + 1 + i));
		}
		MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, CHANNELS, countingArgs(calls));
		Assert.assertEquals("an evicted routing must be validated again", 2, calls.get());
	}

	/**
	 * The collections in a failed dry-run's argument map are released; values that are not
	 * collections are left untouched.
	 */
	@Test(timeout = 60000)
	public void failedDryRunReleasesItsArguments() {
		MixdownRouting routing = MixdownRouting.of(MixdownRouting.FORMAT_VERSION, bundledText());
		PackedCollection probe = new PackedCollection(4);
		assertFallback(MixdownRoutingResolver.resolve(routing, LAYER, SHAPE, CHANNELS, layer -> {
			Map<String, Object> args = new HashMap<>();
			args.put("probe", probe);
			args.put("channels", 2);
			return args;
		}), MixdownRoutingCheck.BUILD);
		Assert.assertTrue("the dry-run's collection must be released", probe.isDestroyed());
	}

	/**
	 * A successful dry-run with the real adapter argument map releases every collection in
	 * it, and the routing is accepted.
	 */
	@Test(timeout = 600000)
	public void successfulDryRunReleasesItsArguments() {
		String custom = bundledText().replace("clip(-1.0, 1.0)", "clip(-0.9, 0.9)");
		AudioScene<?> scene = new AudioScene<>(120.0, 2,
				AudioScene.DEFAULT_DELAY_LAYERS, OutputLine.sampleRate);
		try {
			scene.setTuning(new DefaultKeyboardTuning());
			boolean wet = MixdownManager.enableEfx;
			MixdownManagerPdslAdapter.Config config = new MixdownManagerPdslAdapter.Config(
					2, AudioSceneRealtimeRunner.ROUTING_VALIDATION_FRAMES, scene.getSampleRate(),
					AudioSceneRealtimeRunner.pdslFilterOrder, AudioSceneRealtimeRunner.pdslWetLevel,
					AudioSceneRealtimeRunner.pdslDelaySamples);
			List<PackedCollection> allocated = new ArrayList<>();

			MixdownRoutingResolution resolution = MixdownRoutingResolver.resolve(
					MixdownRouting.of(MixdownRouting.FORMAT_VERSION, custom),
					AudioSceneRealtimeRunner.mixdownLayerName(),
					new TraversalPolicy(wet ? 4 : 2, AudioSceneRealtimeRunner.ROUTING_VALIDATION_FRAMES),
					CHANNELS, layer -> {
						Map<String, Object> args = new MixdownManagerPdslAdapter(scene.getMixdownManager(),
								wet ? scene.getEfxManager() : null, config,
								ChannelInfo.StereoChannel.LEFT).buildArgsMap();
						args.values().stream().filter(PackedCollection.class::isInstance)
								.map(PackedCollection.class::cast).forEach(allocated::add);
						return args;
					});

			Assert.assertTrue("expected the custom routing to be accepted: " + resolution,
					resolution.isCustom());
			Assert.assertFalse("the argument map must hold collections", allocated.isEmpty());
			allocated.forEach(c -> Assert.assertTrue("every dry-run collection must be released",
					c.isDestroyed()));
		} finally {
			scene.destroy();
		}
	}

	/**
	 * A valid custom routing (the bundled document with one parameter changed) passes every
	 * check through a scene's own validation — the real adapter argument map and a dry-run
	 * build at the scene shape — and the scene records it as in use. An unsupported channel
	 * selection then falls back on the capability check.
	 */
	@Test(timeout = 600000)
	public void sceneAcceptsValidCustomRoutingAndReportsCapabilityFallback() {
		String custom = bundledText().replace("clip(-1.0, 1.0)", "clip(-0.9, 0.9)");
		Assert.assertNotEquals(bundledText(), custom);

		AudioScene<?> scene = new AudioScene<>(120.0, 2,
				AudioScene.DEFAULT_DELAY_LAYERS, OutputLine.sampleRate);
		try {
			scene.setTuning(new DefaultKeyboardTuning());
			List<MixdownRoutingResolution> heard = new ArrayList<>();
			scene.getMixdownRouting().addListener(heard::add);
			scene.getMixdownRouting().setSource(MixdownRouting.of(MixdownRouting.FORMAT_VERSION, custom));

			MixdownRoutingResolution resolution = scene.validateMixdownRouting();
			Assert.assertFalse("expected the custom routing to be accepted: " + resolution,
					resolution.isFallback());
			Assert.assertTrue(resolution.isCustom());
			Assert.assertNotSame(MixdownRoutingResolver.defaultProgram(), resolution.getProgram());
			Assert.assertSame(resolution, scene.getMixdownRouting().getStatus());
			Assert.assertEquals(1, heard.size());

			// Validating again is a cache hit with the same outcome, so listeners hear nothing new
			Assert.assertSame(resolution, scene.validateMixdownRouting());
			Assert.assertEquals(1, heard.size());

			MixdownRoutingResolution unsupported = new AudioSceneRealtimeRunner(scene)
					.resolveRouting(List.of(1, 0), AudioSceneRealtimeRunner.ROUTING_VALIDATION_FRAMES);
			assertFallback(unsupported, MixdownRoutingCheck.CAPABILITY);
			Assert.assertSame(unsupported, scene.getMixdownRouting().getStatus());
			Assert.assertEquals(2, heard.size());

			// With the PDSL mixdown switched off no routing document is built, so the valid
			// routing is reported as not in use rather than as accepted
			boolean pdsl = MixdownManager.enablePdslMixdown;
			MixdownManager.enablePdslMixdown = false;
			try {
				assertFallback(scene.validateMixdownRouting(), MixdownRoutingCheck.CAPABILITY);
			} finally {
				MixdownManager.enablePdslMixdown = pdsl;
			}
			Assert.assertSame(resolution, scene.validateMixdownRouting());
		} finally {
			scene.destroy();
		}
	}

	/**
	 * Checking a routing the scene does not use, through the runner, runs the same checks as
	 * the scene's own validation, but leaves the scene's routing, its recorded outcome and its
	 * listeners alone.
	 */
	@Test(timeout = 600000)
	public void checkingAnotherRoutingChangesNothing() {
		String custom = bundledText().replace("clip(-1.0, 1.0)", "clip(-0.9, 0.9)");

		AudioScene<?> scene = new AudioScene<>(120.0, 2,
				AudioScene.DEFAULT_DELAY_LAYERS, OutputLine.sampleRate);
		try {
			scene.setTuning(new DefaultKeyboardTuning());
			List<MixdownRoutingResolution> heard = new ArrayList<>();
			scene.getMixdownRouting().addListener(heard::add);
			MixdownRoutingResolution current = scene.validateMixdownRouting();
			int heardBefore = heard.size();

			AudioSceneRealtimeRunner runner = new AudioSceneRealtimeRunner(scene);
			Function<MixdownRouting, MixdownRoutingResolution> check = routing ->
					runner.resolveRouting(routing, CHANNELS, AudioSceneRealtimeRunner.ROUTING_VALIDATION_FRAMES);

			MixdownRouting valid = MixdownRouting.of(MixdownRouting.FORMAT_VERSION, custom);
			MixdownRoutingResolution checked = check.apply(valid);
			Assert.assertTrue("expected the custom routing to pass: " + checked, checked.isCustom());
			Assert.assertEquals(valid, checked.getRequested());

			assertFallback(check.apply(MixdownRoutingFixtures.unreadable()), MixdownRoutingCheck.PARSE);
			assertFallback(check.apply(MixdownRouting.of("7", custom)), MixdownRoutingCheck.VERSION);

			Assert.assertTrue(scene.getMixdownRouting().getSource().isDefault());
			Assert.assertSame(current, scene.getMixdownRouting().getStatus());
			Assert.assertEquals(heardBefore, heard.size());
		} finally {
			scene.destroy();
		}
	}
}
