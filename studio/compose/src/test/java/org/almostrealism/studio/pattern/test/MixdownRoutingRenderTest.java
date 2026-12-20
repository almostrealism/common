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

package org.almostrealism.studio.pattern.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.heredity.Genome;
import org.almostrealism.music.pattern.PatternSystemManager;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.arrange.MixdownManager;
import org.almostrealism.studio.health.StableDurationHealthComputation;
import org.almostrealism.studio.optimize.AudioScenePopulation;
import org.almostrealism.studio.routing.MixdownRouting;
import org.almostrealism.studio.routing.MixdownRoutingCheck;
import org.almostrealism.studio.routing.MixdownRoutingResolution;
import org.almostrealism.studio.routing.MixdownRoutingResolver;
import org.almostrealism.util.TestDepth;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * Renders a scene through its mixdown routing: the bundled default, a custom document (the
 * bundled one with an extra half-gain master stage) and an unreadable document. The custom
 * routing must be audible — the render is measurably half as loud — and must also drive the
 * batched population path that arrangement cycles score genomes through; the unreadable one
 * must still play, through the default, and report the failed check.
 */
public class MixdownRoutingRenderTest extends AudioSceneTestBase {
	/** Synthetic sources in the scene. */
	private static final int SOURCE_COUNT = 2;

	/** Seconds rendered per routing. */
	private static final double SECONDS = 2.0;

	/**
	 * Returns the bundled document with every master gain stage followed by a half-gain stage.
	 *
	 * @return the custom document
	 */
	private static String halfGainDocument() {
		String bundled = MixdownRouting.defaultDocument(MixdownRoutingResolver.newLoader());
		String custom = bundled.replace("    scale(master_gain)\n    clip(-1.0, 1.0)",
				"    scale(master_gain)\n    scale(0.5)\n    clip(-1.0, 1.0)");
		Assert.assertNotEquals(bundled, custom);
		return custom;
	}

	/**
	 * Sets a scene's routing and renders it to a WAV.
	 *
	 * @param scene   the scene
	 * @param routing the routing to render through
	 * @param name    the WAV file name
	 * @return the rendered samples
	 * @throws IOException if the WAV cannot be read back
	 */
	private double[] render(AudioScene<?> scene, MixdownRouting routing, String name) throws IOException {
		File outDir = new File("results/mixdown-routing");
		outDir.mkdirs();
		scene.getMixdownRouting().setSource(routing);
		return renderAndRead(scene, null, (int) (SECONDS * SAMPLE_RATE),
				AudioScene.DEFAULT_REALTIME_BUFFER_SIZE, new File(outDir, name));
	}

	/**
	 * Renders through a routing and returns the wall time of the runner build and render.
	 *
	 * @param scene   the scene
	 * @param routing the routing
	 * @param name    the WAV file name
	 * @return elapsed nanoseconds
	 * @throws IOException if the WAV cannot be read back
	 */
	private long timeRender(AudioScene<?> scene, MixdownRouting routing, String name) throws IOException {
		long start = System.nanoTime();
		assertFiniteNonSilent(name, render(scene, routing, name));
		return System.nanoTime() - start;
	}

	/**
	 * Default, custom and unreadable routings through the real-time path, then the custom
	 * routing through the population path.
	 *
	 * @throws IOException if a rendered WAV cannot be read back
	 */
	@Test(timeout = 900_000)
	@TestDepth(2)
	public void customRoutingDrivesBothRenderPaths() throws IOException {
		boolean prevPdsl = MixdownManager.enablePdslMixdown;
		boolean prevMainFilterUp = MixdownManager.enableMainFilterUp;
		boolean prevEfx = MixdownManager.enableEfx;
		boolean prevEfxFilters = MixdownManager.enableEfxFilters;
		boolean prevReverb = MixdownManager.enableReverb;
		boolean prevWarnings = PatternSystemManager.enableWarnings;
		MixdownRoutingResolver.clearCache();
		try {
			MixdownManager.enablePdslMixdown = true;
			MixdownManager.enableMainFilterUp = true;
			MixdownManager.enableEfx = true;
			MixdownManager.enableEfxFilters = true;
			MixdownManager.enableReverb = false;
			PatternSystemManager.enableWarnings = false;

			File samplesDir = getSamplesDir();
			AudioScene<?> scene = createBaselineScene(samplesDir, SOURCE_COUNT);
			long seed = findWorkingGenomeSeed(scene, samplesDir);
			Assert.assertTrue("No working genome found", seed >= 0);
			applyGenome(scene, seed);

			double[] standard = render(scene, MixdownRouting.bundledDefault(), "routing_default.wav");
			assertFiniteNonSilent("default routing", standard);
			MixdownRoutingResolution status = scene.getMixdownRouting().getStatus();
			Assert.assertFalse(status.isFallback() || status.isCustom());

			MixdownRouting halfGain = MixdownRouting.of(MixdownRouting.FORMAT_VERSION, halfGainDocument());
			double[] custom = render(scene, halfGain, "routing_half_gain.wav");
			assertFiniteNonSilent("custom routing", custom);
			Assert.assertTrue("the custom routing must be in use: " + scene.getMixdownRouting().getStatus(),
					scene.getMixdownRouting().getStatus().isCustom());
			double ratio = windowRms(custom, 0, custom.length) / windowRms(standard, 0, standard.length);
			log("custom/default RMS ratio = " + ratio);
			Assert.assertEquals("the half-gain routing must render at half the level", 0.5, ratio, 0.1);

			// Cost once both are warm: a repeat build reuses the cached validation, so the custom
			// routing should cost what the default does. Logged rather than asserted (wall time).
			// The same-shape variant changes one constant, so it compiles the same graph as the
			// default and isolates the cost of routing selection itself; the half-gain variant
			// adds a stage per side.
			String bundled = MixdownRouting.defaultDocument(MixdownRoutingResolver.newLoader());
			MixdownRouting sameShape = MixdownRouting.of(MixdownRouting.FORMAT_VERSION,
					bundled.replace("clip(-1.0, 1.0)", "clip(-0.95, 0.95)"));
			timeRender(scene, sameShape, "routing_same_shape_warmup.wav");
			for (int round = 0; round < 2; round++) {
				long defaultNanos = timeRender(scene, MixdownRouting.bundledDefault(), "routing_default_repeat.wav");
				long sameShapeNanos = timeRender(scene, sameShape, "routing_same_shape_repeat.wav");
				long halfGainNanos = timeRender(scene, halfGain, "routing_half_gain_repeat.wav");
				log("warm build+render round " + round + ": default " + defaultNanos / 1_000_000
						+ " ms, same-shape custom " + sameShapeNanos / 1_000_000
						+ " ms, half-gain custom " + halfGainNanos / 1_000_000 + " ms");
			}

			double[] broken = render(scene,
					MixdownRouting.of(MixdownRouting.FORMAT_VERSION, "layer mixdown_master_wet(channels: int {"),
					"routing_unreadable.wav");
			assertFiniteNonSilent("unreadable routing (played through the default)", broken);
			Assert.assertEquals(MixdownRoutingCheck.PARSE,
					scene.getMixdownRouting().getStatus().getFailedCheck());
			Assert.assertEquals("an unreadable routing must play exactly as the default", 1.0,
					windowRms(broken, 0, broken.length) / windowRms(standard, 0, standard.length), 0.05);

			// The population path ("Run N Cycles") builds its runner through the same resolution
			scene.getMixdownRouting().setSource(halfGain);
			Assert.assertNull(scene.getMixdownRouting().getStatus());
			Genome<PackedCollection> genome = scene.getGenome();
			AudioScenePopulation population = new AudioScenePopulation(scene, List.of(genome));
			StableDurationHealthComputation health = new StableDurationHealthComputation(scene.getStemCount(), true);
			try {
				population.init(genome, health.getOutput(), null, health.getBatchSize());
				Assert.assertTrue("the population runner must use the custom routing",
						scene.getMixdownRouting().getStatus().isCustom());
			} finally {
				population.destroy();
				health.destroy();
			}
		} finally {
			MixdownManager.enablePdslMixdown = prevPdsl;
			MixdownManager.enableMainFilterUp = prevMainFilterUp;
			MixdownManager.enableEfx = prevEfx;
			MixdownManager.enableEfxFilters = prevEfxFilters;
			MixdownManager.enableReverb = prevReverb;
			PatternSystemManager.enableWarnings = prevWarnings;
			MixdownRoutingResolver.clearCache();
		}
	}
}
