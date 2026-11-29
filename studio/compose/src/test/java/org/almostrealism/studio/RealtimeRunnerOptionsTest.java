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

package org.almostrealism.studio;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the configuration contract of {@link RealtimeRunnerOptions}: its fluent setters,
 * the window it builds, and how it resolves the render-ahead ring depth.
 */
public class RealtimeRunnerOptionsTest extends TestSuiteBase {

	/** A freshly constructed options object carries the documented no-loop, frame-zero defaults. */
	@Test(timeout = 10000)
	public void defaultsAreNoLoopAtFrameZero() {
		RealtimeRunnerOptions options = new RealtimeRunnerOptions();
		Assert.assertEquals(0, options.getStartFrame());
		Assert.assertEquals(0.0, options.getLoopFrames(), 0.0);

		RealtimePositionWindow window = options.createWindow();
		Assert.assertFalse("default options must not loop", window.isLooping());
		Assert.assertEquals("a non-looping window reproduces the cursor", 4096, window.position(4096));
	}

	/** The fluent setters return the same instance and record each configured value. */
	@Test(timeout = 10000)
	public void fluentSettersChainAndRecordValues() {
		RealtimeRunnerOptions options = new RealtimeRunnerOptions();
		RealtimeRunnerOptions chained = options.startFrame(1000).loopFrames(2048.5).renderAheadSlots(7);

		Assert.assertSame("setters return this for chaining", options, chained);
		Assert.assertEquals(1000, options.getStartFrame());
		Assert.assertEquals(2048.5, options.getLoopFrames(), 0.0);
		Assert.assertEquals(7, options.resolveRenderAheadSlots());
	}

	/** The created window reflects the configured start frame and loop length, wrapping positions. */
	@Test(timeout = 10000)
	public void createWindowReflectsConfiguredStartAndLoop() {
		RealtimeRunnerOptions options = new RealtimeRunnerOptions().startFrame(5000).loopFrames(4096);
		RealtimePositionWindow window = options.createWindow();

		Assert.assertTrue("a positive loop length makes the window loop", window.isLooping());
		Assert.assertEquals("the start frame is wrapped into the loop", 5000 % 4096, window.getStartFrame());
		Assert.assertEquals(4096.0, window.getLoopFrames(), 0.0);
		Assert.assertEquals((5000 % 4096 + 4000) % 4096, window.position(4000));
	}

	/**
	 * With no positive override, the ring depth resolves to the global
	 * {@link AudioSceneRealtimeRunner#renderAheadSlots}; a positive override replaces it.
	 */
	@Test(timeout = 10000)
	public void resolveRenderAheadSlotsFallsBackToGlobalWhenNotOverridden() {
		RealtimeRunnerOptions options = new RealtimeRunnerOptions();
		Assert.assertEquals("no override resolves to the global default",
				AudioSceneRealtimeRunner.renderAheadSlots, options.resolveRenderAheadSlots());

		Assert.assertEquals("a non-positive override still resolves to the global default",
				AudioSceneRealtimeRunner.renderAheadSlots, options.renderAheadSlots(0).resolveRenderAheadSlots());
		Assert.assertEquals("a negative override still resolves to the global default",
				AudioSceneRealtimeRunner.renderAheadSlots, options.renderAheadSlots(-4).resolveRenderAheadSlots());

		Assert.assertEquals("a positive override replaces the global default",
				12, options.renderAheadSlots(12).resolveRenderAheadSlots());
	}
}
