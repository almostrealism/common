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
import org.almostrealism.studio.routing.MixdownRouting;
import org.almostrealism.studio.routing.MixdownRoutingCheck;
import org.almostrealism.studio.routing.MixdownRoutingResolution;
import org.almostrealism.studio.routing.MixdownRoutingResolver;
import org.almostrealism.studio.routing.MixdownRoutingState;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Tests {@link MixdownRoutingState}: outcomes are recorded and heard once per change, and a
 * resolution of a routing that is no longer the source is ignored, so a runner that resolved
 * the previous routing cannot report a stale outcome.
 */
public class MixdownRoutingStateTest extends TestSuiteBase {
	/** Leaves no cached outcome behind for other tests. */
	@After
	public void clearCache() {
		MixdownRoutingResolver.clearCache();
	}

	/**
	 * Resolves a routing that never reaches the dry-run build (an unsupported version).
	 *
	 * @param routing the routing
	 * @return the resolution
	 */
	private static MixdownRoutingResolution resolve(MixdownRouting routing) {
		return MixdownRoutingResolver.resolve(routing, "mixdown_master",
				new TraversalPolicy(2, 256), List.of(0, 1), layer -> {
					throw new AssertionError("the dry-run build must not be reached");
				});
	}

	/** A resolution of the current source is recorded and heard once per outcome. */
	@Test(timeout = 60000)
	public void currentResolutionIsRecordedAndHeardOncePerOutcome() {
		MixdownRoutingState state = new MixdownRoutingState();
		List<MixdownRoutingResolution> heard = new ArrayList<>();
		state.addListener(heard::add);

		MixdownRouting routing = MixdownRouting.of("99", "anything");
		state.setSource(routing);
		Assert.assertNull("a new source has not been resolved", state.getStatus());

		MixdownRoutingResolution first = resolve(routing);
		Assert.assertTrue(state.record(first));
		Assert.assertTrue(state.record(resolve(routing)));
		Assert.assertEquals(MixdownRoutingCheck.VERSION, state.getStatus().getFailedCheck());
		Assert.assertEquals("the same outcome is heard once", 1, heard.size());
		Assert.assertFalse(state.record(null));
	}

	/**
	 * A routing that passed its check is adopted with its outcome in one step; one that
	 * failed is never adopted, and nothing changes or is heard.
	 */
	@Test(timeout = 60000)
	public void onlyAPassedRoutingIsAdopted() {
		MixdownRoutingState state = new MixdownRoutingState();
		MixdownRouting custom = MixdownRouting.of("99", "anything");
		state.setSource(custom);
		List<MixdownRoutingResolution> heard = new ArrayList<>();
		state.addListener(heard::add);

		MixdownRoutingResolution failed = resolve(MixdownRouting.of("98", "other"));
		Assert.assertTrue(failed.isFallback());
		Assert.assertFalse("a failed routing must not be adopted", state.adopt(failed));
		Assert.assertFalse(state.adopt(null));
		Assert.assertEquals(custom, state.getSource());
		Assert.assertNull(state.getStatus());
		Assert.assertTrue(heard.isEmpty());

		MixdownRoutingResolution passed = resolve(MixdownRouting.bundledDefault());
		Assert.assertFalse(passed.isFallback());
		Assert.assertTrue(state.adopt(passed));
		Assert.assertTrue(state.getSource().isDefault());
		Assert.assertSame(passed, state.getStatus());
		Assert.assertEquals(List.of(passed), heard);
	}

	/**
	 * A resolution of the previous routing, recorded after the source changed, is ignored:
	 * the status stays unresolved and listeners hear nothing.
	 */
	@Test(timeout = 60000)
	public void staleResolutionAfterSourceChangeIsIgnored() {
		MixdownRoutingState state = new MixdownRoutingState();
		List<MixdownRoutingResolution> heard = new ArrayList<>();
		state.addListener(heard::add);

		MixdownRouting old = MixdownRouting.of("99", "old routing");
		state.setSource(old);
		MixdownRoutingResolution stale = resolve(old);

		MixdownRouting current = MixdownRouting.of("98", "new routing");
		state.setSource(current);
		Assert.assertFalse("a stale resolution must be refused", state.record(stale));
		Assert.assertNull(state.getStatus());
		Assert.assertTrue(heard.isEmpty());

		// The bundled default's resolution is stale too while a custom routing is the source
		Assert.assertFalse(state.record(resolve(MixdownRouting.bundledDefault())));
		Assert.assertNull(state.getStatus());

		MixdownRoutingResolution fresh = resolve(current);
		Assert.assertTrue(state.record(fresh));
		Assert.assertSame(fresh, state.getStatus());
		Assert.assertEquals(List.of(fresh), heard);
	}

	/**
	 * A source change waits for a recording in progress, so the recording finishes against
	 * the source it was made for and the change then clears it, rather than the two
	 * interleaving.
	 *
	 * @throws InterruptedException if interrupted while waiting
	 */
	@Test(timeout = 60000)
	public void sourceChangeIsSerialisedWithRecording() throws InterruptedException {
		MixdownRoutingState state = new MixdownRoutingState();
		MixdownRouting routing = MixdownRouting.of("99", "routing");
		state.setSource(routing);

		CountDownLatch listening = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		state.addListener(r -> {
			listening.countDown();
			try {
				release.await(10, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});

		Thread recorder = new Thread(() -> state.record(resolve(routing)));
		recorder.start();
		Assert.assertTrue(listening.await(10, TimeUnit.SECONDS));

		Thread changer = new Thread(() -> state.setSource(MixdownRouting.bundledDefault()));
		changer.start();
		changer.join(200);
		Assert.assertTrue("the source change must wait for the recording", changer.isAlive());
		Assert.assertSame(routing, state.getSource());

		release.countDown();
		recorder.join(10000);
		changer.join(10000);
		Assert.assertTrue(state.getSource().isDefault());
		Assert.assertNull("the change clears the recording made for the old source", state.getStatus());
	}
}
