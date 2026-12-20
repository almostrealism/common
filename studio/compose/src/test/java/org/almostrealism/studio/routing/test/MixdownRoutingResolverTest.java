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
import org.almostrealism.audio.tone.DefaultKeyboardTuning;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.AudioSceneRealtimeRunner;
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
		assertFallback(resolveWithoutBuild(MixdownRouting.of(MixdownRouting.FORMAT_VERSION,
				"layer mixdown_master(channels: int {")), MixdownRoutingCheck.PARSE);
	}

	/** A document missing the mixdown layer, or declaring other layers, breaks the contract. */
	@Test(timeout = 60000)
	public void layerContractViolationsFallBack() {
		String renamed = bundledText().replace("layer mixdown_master(", "layer mixdown_main(");
		Assert.assertNotEquals(bundledText(), renamed);
		assertFallback(resolveWithoutBuild(MixdownRouting.of(MixdownRouting.FORMAT_VERSION, renamed)),
				MixdownRoutingCheck.CONTRACT);

		String extraLayer = bundledText() + "\nlayer my_extra_bus(channels: int, signal_size: int)"
				+ " -> [1, signal_size] {\n    sum_channels()\n}\n";
		assertFallback(resolveWithoutBuild(MixdownRouting.of(MixdownRouting.FORMAT_VERSION, extraLayer)),
				MixdownRoutingCheck.CONTRACT);

		String changedParameter = bundledText().replace(
				"layer mixdown_master(channels: int, signal_size: int, fir_taps: int,",
				"layer mixdown_master(channels: int, signal_size: int, taps: int,");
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

	/** A routing is validated once per layer and channel count, however often it is resolved. */
	@Test(timeout = 60000)
	public void validationIsCached() {
		MixdownRouting routing = MixdownRouting.of(MixdownRouting.FORMAT_VERSION, bundledText());
		AtomicInteger calls = new AtomicInteger();
		MixdownRoutingResolution first = MixdownRoutingResolver.resolve(
				routing, LAYER, SHAPE, CHANNELS, countingArgs(calls));
		for (int i = 0; i < 5; i++) {
			MixdownRoutingResolution again = MixdownRoutingResolver.resolve(
					MixdownRouting.of(MixdownRouting.FORMAT_VERSION, bundledText()),
					LAYER, new TraversalPolicy(4, 512), CHANNELS, countingArgs(calls));
			Assert.assertSame(first, again);
		}
		Assert.assertEquals("the dry-run must run once", 1, calls.get());
	}

	/** A runtime failure recorded for an accepted routing replaces its cached outcome. */
	@Test(timeout = 60000)
	public void runtimeFailureIsRemembered() {
		MixdownRouting routing = MixdownRouting.of(MixdownRouting.FORMAT_VERSION, bundledText());
		assertFallback(MixdownRoutingResolver.recordRuntimeFailure(routing, LAYER, CHANNELS.size(),
				new IllegalStateException("compile failed")), MixdownRoutingCheck.RUNTIME);
		assertFallback(resolveWithoutBuild(routing), MixdownRoutingCheck.RUNTIME);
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
		} finally {
			scene.destroy();
		}
	}
}
