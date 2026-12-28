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
import org.almostrealism.dsl.PdslTrace;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.AudioSceneRealtimeRunner;
import org.almostrealism.studio.arrange.MixdownManager;
import org.almostrealism.studio.arrange.MixdownManagerPdslAdapter;
import org.almostrealism.studio.routing.MixdownRouting;
import org.almostrealism.studio.routing.MixdownRoutingCheck;
import org.almostrealism.studio.routing.MixdownRoutingResolution;
import org.almostrealism.studio.routing.MixdownRoutingResolver;
import org.almostrealism.studio.routing.MixdownTrace;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Tests {@link AudioSceneRealtimeRunner#traceMixdown}: the trace of the mixdown a scene uses is
 * built from the scene's resolved routing through the runner's own layer-building step, carries
 * per-channel annotations that follow the scene's effects and reverb lists, reports "not
 * available" where no routing document is built, and is never a playback build — it records
 * nothing on the scene's routing state, reports no runtime failure to the resolver, and leaves
 * none of the blocks and argument collections it built allocated.
 */
public class MixdownTraceTest extends TestSuiteBase {
	/** The scene's channel count. */
	private static final int CHANNELS = 2;

	/** The buffer size every trace in this test is built at. */
	private static final int FRAMES = AudioSceneRealtimeRunner.ROUTING_VALIDATION_FRAMES;

	/** The scene under test. */
	private AudioScene<?> scene;

	/** The effects switch as it was before the test. */
	private boolean efx;

	/** The PDSL mixdown switch as it was before the test. */
	private boolean pdsl;

	/** Creates a two-channel scene and forgets cached routing outcomes. */
	@Before
	public void createScene() {
		efx = MixdownManager.enableEfx;
		pdsl = MixdownManager.enablePdslMixdown;
		MixdownManager.enablePdslMixdown = true;
		MixdownRoutingResolver.clearCache();
		scene = new AudioScene<>(120.0, CHANNELS, AudioScene.DEFAULT_DELAY_LAYERS, OutputLine.sampleRate);
		scene.setTuning(new DefaultKeyboardTuning());
	}

	/** Releases the scene and restores the switches and the routing cache. */
	@After
	public void destroyScene() {
		MixdownManager.enableEfx = efx;
		MixdownManager.enablePdslMixdown = pdsl;
		MixdownRoutingResolver.clearCache();
		if (scene != null) scene.destroy();
	}

	/**
	 * Traces every channel of the scene.
	 *
	 * @return the trace
	 */
	private MixdownTrace trace() {
		return new AudioSceneRealtimeRunner(scene).traceMixdown(null, FRAMES);
	}

	/**
	 * Returns a valid custom routing: the bundled document with one parameter changed.
	 *
	 * @return the routing
	 */
	private static MixdownRouting customRouting() {
		String bundled = MixdownRouting.defaultDocument(MixdownRoutingResolver.newLoader());
		String custom = bundled.replace("clip(-1.0, 1.0)", "clip(-0.9, 0.9)");
		Assert.assertNotEquals(bundled, custom);
		return MixdownRouting.of(MixdownRouting.FORMAT_VERSION, custom);
	}

	/**
	 * Asserts a trace is available and its build completed.
	 *
	 * @param trace the trace
	 */
	private static void assertBuilt(MixdownTrace trace) {
		Assert.assertTrue("expected a trace, got: " + trace.getUnavailableReason(), trace.isAvailable());
		Assert.assertNull("the traced build must complete", trace.getTrace().getError());
		Assert.assertFalse("the built stage must hold the mixdown", trace.getTrace().getBuilt().isEmpty());
	}

	/** The traced layer is the one a runner builds under the current effects switch. */
	@Test(timeout = 600000)
	public void layerNameFollowsEnableEfx() {
		MixdownManager.enableEfx = true;
		MixdownTrace wet = trace();
		assertBuilt(wet);
		Assert.assertEquals("mixdown_master_wet", wet.getLayerName());
		Assert.assertTrue("the trace records the effects it was built with", wet.isEffects());

		MixdownManager.enableEfx = false;
		MixdownTrace dry = trace();
		assertBuilt(dry);
		Assert.assertEquals("mixdown_master", dry.getLayerName());
		Assert.assertEquals(AudioSceneRealtimeRunner.mixdownLayerName(), dry.getLayerName());
		Assert.assertFalse("the trace records the effects it was built with", dry.isEffects());

		MixdownManager.enableEfx = true;
		Assert.assertFalse("a trace keeps the setting it was built with", dry.isEffects());
	}

	/**
	 * The built stage covers the scene's channels: the traced block reads one side's voicing
	 * rows for every channel. The test records whether the built plane holds one block per
	 * channel or one multi-channel block.
	 */
	@Test(timeout = 600000)
	public void builtStageCoversTheScenesChannels() {
		for (boolean effects : new boolean[] { true, false }) {
			MixdownManager.enableEfx = effects;
			MixdownTrace trace = trace();
			assertBuilt(trace);
			Assert.assertEquals(List.of(0, 1), trace.getChannelAttrs().stream()
					.map(attrs -> attrs.get(MixdownTrace.ATTR_CHANNEL)).toList());

			int rows = effects ? CHANNELS * 2 : CHANNELS;
			List<PdslTrace.BlockRecord> built = trace.getTrace().getBuilt();
			TraversalPolicy input = built.stream().map(PdslTrace.BlockRecord::getInputShape)
					.filter(shape -> shape != null).findFirst().orElse(null);
			Assert.assertNotNull("a built block must record its input shape", input);
			Assert.assertEquals("the built stage must read every channel's rows", rows, input.length(0));
			Assert.assertEquals(FRAMES, input.length(1));

			// One block reading every channel's rows (whose children are the per-channel stages),
			// rather than one top-level block per channel
			long readsEveryChannel = built.stream()
					.filter(r -> r.getInputShape() != null && r.getInputShape().length(0) == rows)
					.count();
			boolean multiChannel = readsEveryChannel == 1;
			log("efx=" + effects + ": the built plane has " + built.size() + " top-level records and "
					+ (multiChannel ? "one multi-channel block" : "one block per channel")
					+ " (input " + input + ")");
			Assert.assertTrue("the built plane must be one multi-channel block", multiChannel);
		}
	}

	/**
	 * The visualiser's payload is rendered from what the trace recorded, not from the blocks it
	 * refers to, so it is complete although the traced build has been released.
	 */
	@Test(timeout = 600000)
	public void payloadRendersAfterRelease() {
		MixdownTrace trace = trace();
		assertBuilt(trace);

		Map<String, Object> built = ((List<Map<String, Object>>) trace.getTrace().toPayload().get("stages"))
				.stream().filter(stage -> "built".equals(stage.get("id"))).findFirst().orElseThrow();
		List<Map<String, Object>> items = (List<Map<String, Object>>) built.get("items");
		Assert.assertEquals(trace.getTrace().getBuilt().size(), items.size());
		Assert.assertEquals(List.of(1, FRAMES), items.get(items.size() - 1).get("outputShape"));
	}

	/**
	 * The trace is detached from the blocks the dry run released: no record, at any depth, hands
	 * out a block, while every record keeps the shapes it recorded.
	 */
	@Test(timeout = 600000)
	public void traceHoldsNoReleasedBlock() {
		MixdownTrace trace = trace();
		assertBuilt(trace);

		List<PdslTrace.BlockRecord> records = trace.getTrace().getBuilt().stream()
				.flatMap(PdslTrace.BlockRecord::all).toList();
		Assert.assertFalse(records.isEmpty());
		for (PdslTrace.BlockRecord record : records) {
			Assert.assertNull("a traced record must not expose a released block", record.getBlock());
		}
		Assert.assertTrue("the records must keep their shapes",
				records.stream().anyMatch(r -> r.getOutputShape() != null));
	}

	/** The per-channel annotations follow the effects and reverb lists as they are toggled. */
	@Test(timeout = 600000)
	public void annotationsFollowEffectsAndReverbLists() {
		MixdownManager.enableEfx = true;

		scene.getEfxManager().setWetChannels(new ArrayList<>(List.of(1)));
		scene.getMixdownManager().setReverbChannels(new ArrayList<>(List.of(0)));
		MixdownTrace first = trace();
		assertBuilt(first);
		assertSends(first, new boolean[] { false, true }, new boolean[] { true, false });

		scene.getEfxManager().setWetChannels(new ArrayList<>(List.of(0)));
		scene.getMixdownManager().setReverbChannels(new ArrayList<>(List.of(0, 1)));
		MixdownTrace second = trace();
		assertBuilt(second);
		assertSends(second, new boolean[] { true, false }, new boolean[] { true, true });

		// With effects off the layer has no reverb bus, so the reverb list marks no channel either
		MixdownManager.enableEfx = false;
		MixdownTrace dry = trace();
		assertBuilt(dry);
		assertSends(dry, new boolean[] { false, false }, new boolean[] { false, false });
	}

	/**
	 * Each annotation carries the scene's own name for its channel, selected by scene channel
	 * index rather than by position in the selection, and no name for a channel without one.
	 */
	@Test(timeout = 600000)
	public void annotationsCarryChannelNames() {
		scene.getChannelNames().add("Kick");
		MixdownTrace partlyNamed = trace();
		assertBuilt(partlyNamed);
		Assert.assertEquals("Kick",
				partlyNamed.getChannelAttrs().get(0).get(MixdownTrace.ATTR_CHANNEL_NAME));
		Assert.assertNull(partlyNamed.getChannelAttrs().get(1).get(MixdownTrace.ATTR_CHANNEL_NAME));

		scene.getChannelNames().add("Bass");
		MixdownTrace single = new AudioSceneRealtimeRunner(scene).traceMixdown(List.of(1), FRAMES);
		assertBuilt(single);
		Assert.assertEquals(1, single.getChannelAttrs().size());
		Map<String, Object> bass = single.getChannelAttrs().get(0);
		Assert.assertEquals(1, bass.get(MixdownTrace.ATTR_CHANNEL));
		Assert.assertEquals("Bass", bass.get(MixdownTrace.ATTR_CHANNEL_NAME));
	}

	/**
	 * Asserts every channel's annotation: its index, the keys of the attrs form, and the sends,
	 * and that the runner describes the channels the same without a trace.
	 *
	 * @param trace   the trace
	 * @param effects the expected effects send per channel
	 * @param reverb  the expected reverb send per channel
	 */
	private void assertSends(MixdownTrace trace, boolean[] effects, boolean[] reverb) {
		List<Map<String, Object>> attrs = trace.getChannelAttrs();
		Assert.assertEquals("the channels are described the same without a trace", attrs,
				new AudioSceneRealtimeRunner(scene).channelAttrs(List.of(0, 1), trace.isEffects()));
		Assert.assertEquals(CHANNELS, attrs.size());
		for (int c = 0; c < CHANNELS; c++) {
			Map<String, Object> a = attrs.get(c);
			Assert.assertEquals(List.of(MixdownTrace.ATTR_CHANNEL, MixdownTrace.ATTR_CHANNEL_NAME,
					MixdownTrace.ATTR_EFFECTS_SEND, MixdownTrace.ATTR_REVERB_SEND),
					new ArrayList<>(a.keySet()));
			Assert.assertEquals(c, a.get(MixdownTrace.ATTR_CHANNEL));
			Assert.assertEquals("effects send of channel " + c, effects[c], a.get(MixdownTrace.ATTR_EFFECTS_SEND));
			Assert.assertEquals("reverb send of channel " + c, reverb[c], a.get(MixdownTrace.ATTR_REVERB_SEND));
		}
		Assert.assertFalse(trace.getResolution().isFallback());
	}

	/**
	 * The reverb annotation is the mixdown adapter's own answer, so it follows the static reverb
	 * trim as the built argument map does: with the trim at zero the layer sends no channel to
	 * the reverb, and no channel in the reverb list is marked as a send.
	 */
	@Test(timeout = 600000)
	public void reverbAnnotationFollowsTheReverbTrim() {
		MixdownManager.enableEfx = true;
		scene.getEfxManager().setWetChannels(new ArrayList<>(List.of(1)));
		scene.getMixdownManager().setReverbChannels(new ArrayList<>(List.of(0, 1)));

		double trim = MixdownManagerPdslAdapter.reverbSend;
		try {
			MixdownManagerPdslAdapter.reverbSend = 0.0;
			MixdownTrace trimmed = trace();
			assertBuilt(trimmed);
			assertSends(trimmed, new boolean[] { false, true }, new boolean[] { false, false });
		} finally {
			MixdownManagerPdslAdapter.reverbSend = trim;
		}
	}

	/**
	 * No trace is available for a multi-channel selection that is not the zero-based prefix,
	 * nor when the PDSL mixdown is switched off; neither records anything on the scene.
	 */
	@Test(timeout = 600000)
	public void notAvailableWhereNoRoutingDocumentIsBuilt() {
		List<MixdownRoutingResolution> heard = new ArrayList<>();
		scene.getMixdownRouting().addListener(heard::add);

		MixdownTrace reordered = new AudioSceneRealtimeRunner(scene).traceMixdown(List.of(1, 0), FRAMES);
		assertNotAvailable(reordered, List.of(1, 0));

		MixdownManager.enablePdslMixdown = false;
		assertNotAvailable(trace(), List.of(0, 1));

		Assert.assertTrue(heard.isEmpty());
		Assert.assertNull(scene.getMixdownRouting().getStatus());
	}

	/**
	 * Asserts a trace is not available and carries nothing but the reason.
	 *
	 * @param trace    the trace
	 * @param channels the channel selection traced
	 */
	private static void assertNotAvailable(MixdownTrace trace, List<Integer> channels) {
		Assert.assertFalse(trace.isAvailable());
		Assert.assertNotNull(trace.getUnavailableReason());
		Assert.assertEquals(MixdownRoutingResolver.capabilityViolation(channels),
				trace.getUnavailableReason());
		Assert.assertNull(trace.getTrace());
		Assert.assertNull(trace.getLayerName());
		Assert.assertTrue(trace.getChannelAttrs().isEmpty());
	}

	/**
	 * A routing that fell back to the bundled default is reported by the trace's resolution, and
	 * the trace is the default's build.
	 */
	@Test(timeout = 600000)
	public void fallenBackRoutingIsReported() {
		scene.getMixdownRouting().setSource(MixdownRoutingFixtures.unreadable());
		MixdownRoutingResolution status = scene.validateMixdownRouting();
		Assert.assertTrue(status.isFallback());
		Assert.assertEquals(MixdownRoutingCheck.PARSE, status.getFailedCheck());

		MixdownTrace trace = trace();
		assertBuilt(trace);
		Assert.assertTrue(trace.getResolution().isFallback());
		Assert.assertFalse("the trace must be the default's build", trace.getResolution().isCustom());
		Assert.assertEquals(CHANNELS, trace.getChannelAttrs().size());
		Assert.assertSame("the trace must not record its own resolution", status,
				scene.getMixdownRouting().getStatus());
	}

	/**
	 * A trace calls none of the scene's routing-state listeners and records no status, for the
	 * bundled default and for a custom routing it validates on the way.
	 */
	@Test(timeout = 600000)
	public void traceCallsNoRoutingStateListener() {
		List<MixdownRoutingResolution> heard = new ArrayList<>();
		Consumer<MixdownRoutingResolution> listener = heard::add;
		scene.getMixdownRouting().addListener(listener);

		assertBuilt(trace());
		Assert.assertTrue("a trace of the default must not be heard", heard.isEmpty());
		Assert.assertNull(scene.getMixdownRouting().getStatus());

		scene.getMixdownRouting().setSource(customRouting());
		MixdownTrace custom = trace();
		assertBuilt(custom);
		Assert.assertTrue("the custom routing must be traced", custom.getResolution().isCustom());
		Assert.assertTrue("a trace of a custom routing must not be heard", heard.isEmpty());
		Assert.assertNull(scene.getMixdownRouting().getStatus());
	}

	/**
	 * A trace whose build fails records the failure in the trace and nowhere else: the
	 * accepted custom routing stays accepted in the resolver's cache, the scene's status is
	 * untouched, and no listener hears of it. The build fails for real: a single channel the
	 * scene does not have is a selection the PDSL mixdown supports, but its argument map cannot
	 * be built from the scene's mixdown.
	 */
	@Test(timeout = 600000)
	public void failedTraceIsNotARuntimeFailure() {
		List<MixdownRoutingResolution> heard = new ArrayList<>();
		scene.getMixdownRouting().addListener(heard::add);
		scene.getMixdownRouting().setSource(customRouting());
		MixdownRoutingResolution accepted = scene.validateMixdownRouting();
		Assert.assertTrue("expected the custom routing to be accepted: " + accepted, accepted.isCustom());
		Assert.assertEquals(1, heard.size());

		List<Integer> missing = List.of(CHANNELS + 3);
		Assert.assertTrue(MixdownManager.supportsPdslMixdown(missing));
		MixdownTrace trace = new AudioSceneRealtimeRunner(scene).traceMixdown(missing, FRAMES);
		Assert.assertTrue(trace.isAvailable());
		Assert.assertNotNull("the failure must be recorded in the trace", trace.getTrace().getError());
		Assert.assertEquals("built", trace.getTrace().getError().getStage());
		Assert.assertEquals(MixdownRoutingCheck.BUILD, trace.getResolution().getFailedCheck());

		Assert.assertEquals("no listener may hear of a trace", 1, heard.size());
		Assert.assertSame(accepted, scene.getMixdownRouting().getStatus());
		Assert.assertSame("the cached outcome must still be the accepted routing", accepted,
				scene.validateMixdownRouting());
		Assert.assertEquals(1, heard.size());
	}

	/**
	 * A trace releases what it built: with the device memory settled before and after, several
	 * traces leave no more device memory allocated than there was before them, even while the
	 * traces themselves (which refer to the blocks they recorded) are still held. A first trace
	 * warms the caches any build fills once per JVM. The settling collection reclaims only what
	 * nothing refers to — such as the temporary results of evaluating the scene's automation
	 * into its argument map — so a block or argument collection a trace failed to release, being
	 * still referred to by the held trace, would remain in the reading.
	 */
	@Test(timeout = 600000)
	public void traceReleasesBuiltBlocks() throws InterruptedException {
		for (boolean effects : new boolean[] { true, false }) {
			MixdownManager.enableEfx = effects;
			assertBuilt(trace());

			long before = settledDeviceBytes();
			List<MixdownTrace> held = new ArrayList<>();
			for (int i = 0; i < 3; i++) {
				MixdownTrace trace = trace();
				assertBuilt(trace);
				held.add(trace);
			}
			long after = settledDeviceBytes();
			log("efx=" + effects + ": device memory before " + before + " bytes, after "
					+ held.size() + " held traces " + after + " bytes");
			Assert.assertTrue("traces (efx=" + effects + ") must leave no device memory allocated: "
					+ before + " bytes before, " + after + " after", after <= before);
		}
	}

	/**
	 * Returns the allocated device bytes once memory released through the collector has been
	 * reclaimed: collects until two readings agree, for at most a few seconds.
	 *
	 * @return the settled allocated bytes
	 * @throws InterruptedException if interrupted while waiting
	 */
	private static long settledDeviceBytes() throws InterruptedException {
		long previous = -1;
		for (int i = 0; i < 30; i++) {
			System.gc();
			Thread.sleep(100);
			long current = allocatedDeviceBytes();
			if (current == previous) return current;
			previous = current;
		}
		return previous;
	}

	/**
	 * Returns the bytes every accounted memory provider of the current backend holds.
	 *
	 * @return the allocated bytes
	 */
	private static long allocatedDeviceBytes() {
		long total = 0;
		boolean accounted = false;
		for (Object provider : Hardware.getLocalHardware().getDataContext().getMemoryProviders()) {
			if (provider instanceof HardwareMemoryProvider) {
				total += ((HardwareMemoryProvider<?>) provider).getAllocatedMemory();
				accounted = true;
			}
		}
		Assert.assertTrue("the backend's memory provider must account for its allocations", accounted);
		return total;
	}
}
