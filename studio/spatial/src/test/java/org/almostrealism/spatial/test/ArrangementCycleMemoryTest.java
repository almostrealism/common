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

package org.almostrealism.spatial.test;

import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.spatial.ArrangementGenerationProcess;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.generative.GenerationManager;
import org.almostrealism.studio.optimize.AudioSceneOptimizer;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;

/**
 * Regression gate for the per-cycle device-memory release of
 * {@link ArrangementGenerationProcess}: preparing one run after another must not
 * accumulate the device memory of the runs already prepared.
 *
 * <p>A client that generates arrangements runs one optimization cycle after
 * another, each a fresh {@link ArrangementGenerationProcess#prepare(AudioScene, int)}
 * over the same scene. Each prepared run clones the scene and builds an optimizer
 * (and, once run, the reused realtime runner and its compiled models), whose device
 * buffers are pinned by the compiled operations that refer to them — so the garbage
 * collector cannot reclaim an abandoned run. Preparing the next run must therefore
 * release the previous one explicitly; without that, every cycle leaves a run's
 * worth of device memory behind, and a second cycle run straight after the first
 * accumulates toward the memory provider's cap.</p>
 *
 * <p>This measures the release with a bare synthetic scene, so it runs on any
 * backend without a sample library: the cloned-scene run resources are allocated and
 * then, by the fix, released when the next run is prepared and again at teardown. The
 * full device footprint of a run that has also been {@link ArrangementGenerationProcess#run()}
 * — the realtime runner and its compiled mixdown models — is exercised by the
 * curated-library arrangement tests on a GPU host.</p>
 */
public class ArrangementCycleMemoryTest extends TestSuiteBase implements AllocationTestFeatures {

	/**
	 * Builds a bare two-channel scene with an empty generator set, which is enough for
	 * {@link ArrangementGenerationProcess#prepare(AudioScene, int)} to clone it and build
	 * an optimizer without loading a sample library.
	 *
	 * @return a fresh scene
	 */
	private AudioScene<?> scene() {
		AudioScene<?> scene = new AudioScene<>(120.0, 2, 2, OutputLine.sampleRate);
		scene.getGenerationManager().setSettings(new GenerationManager.Settings());
		return scene;
	}

	/**
	 * Prepares two consecutive runs over the same scene and asserts the second does not
	 * leave the first run's device memory allocated, and that teardown returns to the
	 * starting level.
	 *
	 * <p>The second cycle releases the first before it allocates, so the live memory
	 * after two cycles must not materially exceed the live memory after one; without the
	 * release the first run's clone and optimizer stay allocated, so the total would be
	 * about twice the first cycle's delta. Half that delta is a generous margin.</p>
	 *
	 * @throws Exception if a run cannot be prepared
	 */
	@Test(timeout = 300_000)
	public void consecutiveCyclesDoNotAccumulateDeviceMemory() throws Exception {
		new File("results").mkdirs();
		File networksFile = new File("results/cycle-memory-networks.xml");
		networksFile.delete();
		new File(AudioSceneOptimizer.POPULATION_FILE).delete();

		AudioScene<?> scene = scene();
		ArrangementGenerationProcess process =
				new ArrangementGenerationProcess(networksFile.getPath());

		long baseline = settledAllocatedMemory(0, 2_000);
		log("baselineAllocated=" + baseline);
		long margin = 64 * 1024;

		try {
			process.prepare(scene, 1);
			long afterFirst = allocatedMemory();
			long firstDelta = afterFirst - baseline;
			log("afterCycle1Allocated=" + afterFirst + " cycle1Delta=" + firstDelta);

			process.prepare(scene, 1);
			long afterSecond = allocatedMemory();
			log("afterCycle2Allocated=" + afterSecond + " cycle2Delta=" + (afterSecond - baseline));

			margin = Math.max(firstDelta / 2, margin);
			Assert.assertTrue("Preparing a second cycle leaked the first cycle's device memory"
							+ " (afterCycle1=" + afterFirst + ", afterCycle2=" + afterSecond
							+ ", margin=" + margin + ")",
					afterSecond <= afterFirst + margin);
		} finally {
			process.destroy();
			scene.destroy();
		}

		long afterDestroy = settledAllocatedMemory(baseline + margin, 5_000);
		log("afterDestroyAllocated=" + afterDestroy);
		Assert.assertTrue("Teardown did not return device memory to the starting level"
						+ " (baseline=" + baseline + ", afterDestroy=" + afterDestroy
						+ ", margin=" + margin + ")",
				afterDestroy <= baseline + margin);
	}
}
