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

package org.almostrealism.studio.pattern.test;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.audio.WaveOutput;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.heredity.TemporalCellular;
import org.almostrealism.music.pattern.PatternSystemManager;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.arrange.MixdownManager;
import org.almostrealism.studio.health.MultiChannelAudioOutput;
import org.almostrealism.util.TestDepth;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Audio correctness of a live genome swap on the PDSL real-time runner.
 *
 * <p>{@link AudioScene#assignGenome} updates the parameters a compiled runner reads in place,
 * so one runner is reused across genomes without recompilation (the protocol
 * {@code AudioScenePopulation} drives: {@code reset()}, assign, then {@code setup()} and
 * ticks). These tests prove that a reused runner renders the <em>new</em> genome:</p>
 *
 * <ol>
 *   <li>A scene and runner are built for genome A and rendered.</li>
 *   <li>On the same live runner the scene is assigned genome B (and then C), and the runner is
 *       reset, set up and rendered again — two swaps in a row.</li>
 *   <li>For every swapped-in genome a freshly built scene and runner render that genome from the
 *       same starting state (frame 0, cleared mixdown state). The reused render must match the
 *       fresh one to within {@link #MATCH_TOLERANCE} of the fresh render's peak on both stereo
 *       sides, and must differ from the previous genome's render by more than
 *       {@link #DIFFER_THRESHOLD} of that peak, so a runner that kept the old genome fails.</li>
 * </ol>
 *
 * <p>Both PDSL mixdown layers are covered: {@code mixdown_master} (effects off) and
 * {@code mixdown_master_wet}, whose reverb send carries state between buffers. The scene is the
 * test base's two-channel baseline scene, which falls back to synthetic samples when the curated
 * library is absent, so the test runs in the ordinary lanes without external resources.</p>
 *
 * @see org.almostrealism.studio.AudioSceneRealtimeRunner
 * @see AudioScenePdslCutoverTest
 */
public class AudioSceneGenomeSwapTest extends AudioSceneTestBase {

	/** Source channels in the scene; two is the smallest PDSL multi-channel mixdown. */
	private static final int SOURCE_COUNT = 2;

	/** Genomes rendered in sequence on the reused runner: the first plus two swaps. */
	private static final int GENOME_COUNT = 3;

	/** Seconds of audio rendered per genome. */
	private static final double SWAP_SECONDS = RENDER_SECONDS;

	/** Frames per buffer: the production real-time default. */
	private static final int BUFFER_SIZE = AudioScene.DEFAULT_REALTIME_BUFFER_SIZE;

	/**
	 * Largest permitted per-sample difference between the reused and the fresh render, as a
	 * fraction of the fresh render's peak (-60 dB). Both renders run the same compiled kernels on
	 * the same inputs, so a correct swap differs only by floating-point ordering.
	 */
	private static final double MATCH_TOLERANCE = 1e-3;

	/**
	 * Smallest per-sample difference, as a fraction of the fresh render's peak, that the render
	 * after a swap must show against the render of the genome it replaced (-20 dB). It is far
	 * above {@link #MATCH_TOLERANCE}, so the two assertions cannot both pass by accident.
	 */
	private static final double DIFFER_THRESHOLD = 1e-1;

	/** Directory the rendered WAVs are written to, for listening when a comparison fails. */
	private static final String OUTPUT_DIR = "results/genome-swap";

	/**
	 * Swaps genomes twice on a live runner using the {@code mixdown_master} layer (effects off)
	 * and compares each post-swap render with a freshly built runner's render.
	 *
	 * @throws IOException if a rendered WAV cannot be read back
	 */
	@Test(timeout = 900_000)
	@TestDepth(2)
	public void reusedRunnerMatchesFreshRunnerDry() throws IOException {
		assertSwapMatchesFresh("dry", false);
	}

	/**
	 * Swaps genomes twice on a live runner using the {@code mixdown_master_wet} layer (effects
	 * and reverb send on) and compares each post-swap render with a freshly built runner's
	 * render.
	 *
	 * @throws IOException if a rendered WAV cannot be read back
	 */
	@Test(timeout = 900_000)
	@TestDepth(2)
	public void reusedRunnerMatchesFreshRunnerWet() throws IOException {
		assertSwapMatchesFresh("wet", true);
	}

	/**
	 * Configures the mixdown flags for the requested layer, renders {@link #GENOME_COUNT}
	 * genomes on one reused runner, renders every swapped-in genome on a fresh runner, and
	 * asserts each reused render matches its fresh counterpart and differs from the render it
	 * replaced. The global flags are restored afterwards.
	 *
	 * @param label file-name and message label for the variant
	 * @param wet   whether to render the {@code mixdown_master_wet} layer
	 * @throws IOException if a rendered WAV cannot be read back
	 */
	private void assertSwapMatchesFresh(String label, boolean wet) throws IOException {
		boolean prevPdsl = MixdownManager.enablePdslMixdown;
		boolean prevMainFilterUp = MixdownManager.enableMainFilterUp;
		boolean prevEfx = MixdownManager.enableEfx;
		boolean prevEfxFilters = MixdownManager.enableEfxFilters;
		boolean prevReverb = MixdownManager.enableReverb;
		boolean prevWarnings = PatternSystemManager.enableWarnings;

		List<WaveData> renders = new ArrayList<>();

		try {
			MixdownManager.enablePdslMixdown = true;
			MixdownManager.enableMainFilterUp = true;
			MixdownManager.enableEfx = wet;
			MixdownManager.enableEfxFilters = wet;
			MixdownManager.enableReverb = wet;
			PatternSystemManager.enableWarnings = false;

			File outDir = new File(OUTPUT_DIR);
			outDir.mkdirs();

			File samplesDir = getSamplesDir();
			AudioScene<?> live = createBaselineScene(samplesDir, SOURCE_COUNT);
			long[] seeds = selectGenomeSeeds(live);
			log(label + " seeds=" + Arrays.toString(seeds));

			int frames = (int) (SWAP_SECONDS * SAMPLE_RATE);
			List<File> reusedFiles = renderReused(live, seeds, frames, outDir, label);
			for (File f : reusedFiles) {
				renders.add(WaveData.load(f));
			}

			for (int g = 1; g < GENOME_COUNT; g++) {
				AudioScene<?> freshScene = createBaselineScene(samplesDir, SOURCE_COUNT);
				applyGenome(freshScene, seeds[g]);
				File freshFile = new File(outDir, label + "_fresh_g" + g + ".wav");
				renderFresh(freshScene, frames, freshFile);
				freshScene.destroy();

				WaveData fresh = WaveData.load(freshFile);
				renders.add(fresh);

				WaveData reused = renders.get(g);
				WaveData previous = renders.get(g - 1);

				double peak = largestDeviation(0.0, fresh);
				double mismatch = largestDeviation(fresh, reused);
				double change = largestDeviation(previous, reused);
				log(label + " swap=" + g + " seed=" + seeds[g] + " freshPeak=" + peak
						+ " reusedVsFresh=" + mismatch + " reusedVsPrevious=" + change);

				Assert.assertTrue(label + ": fresh render of genome " + g + " is silent (peak=" + peak + ")",
						peak > SILENCE_THRESHOLD);
				Assert.assertTrue(label + ": reused runner after swap " + g + " does not match a fresh runner"
								+ " (max difference " + mismatch + " > " + MATCH_TOLERANCE + " x peak " + peak + ")",
						mismatch <= MATCH_TOLERANCE * peak);
				Assert.assertTrue(label + ": reused runner after swap " + g + " still renders the previous genome"
								+ " (max difference " + change + " <= " + DIFFER_THRESHOLD + " x peak " + peak + ")",
						change > DIFFER_THRESHOLD * peak);
			}
		} finally {
			renders.forEach(WaveData::destroy);
			MixdownManager.enablePdslMixdown = prevPdsl;
			MixdownManager.enableMainFilterUp = prevMainFilterUp;
			MixdownManager.enableEfx = prevEfx;
			MixdownManager.enableEfxFilters = prevEfxFilters;
			MixdownManager.enableReverb = prevReverb;
			PatternSystemManager.enableWarnings = prevWarnings;
		}
	}

	/**
	 * Selects {@link #GENOME_COUNT} genome seeds from the same deterministic pool
	 * {@link #findWorkingGenomeSeed} draws from, among those for which every channel emits notes
	 * ({@link #countNotes}): the one emitting the most notes, then the fewest, then the median.
	 * Neighbouring seeds of the pool can render almost the same audio, which would let a runner
	 * that kept the old genome pass; alternating between dense and sparse arrangements makes
	 * every swap audible.
	 *
	 * @param scene the scene to probe; its genome is reassigned during the scan
	 * @return the selected seeds, in render order
	 */
	private long[] selectGenomeSeeds(AudioScene<?> scene) {
		List<long[]> viable = new ArrayList<>();
		for (int attempt = 0; attempt < MAX_GENOME_ATTEMPTS; attempt++) {
			long seed = 42 + attempt;
			applyGenome(scene, seed);

			int notes = 0;
			boolean allChannels = true;
			for (int c = 0; c < SOURCE_COUNT; c++) {
				int channelNotes = countNotes(scene, c);
				allChannels &= channelNotes > 0;
				notes += channelNotes;
			}

			if (allChannels) {
				viable.add(new long[] { seed, notes });
			}
		}

		Assert.assertTrue("Not enough genomes emitting notes on every channel", viable.size() >= GENOME_COUNT);
		viable.sort((a, b) -> Long.compare(b[1], a[1]));

		long[][] chosen = { viable.get(0), viable.get(viable.size() - 1), viable.get(viable.size() / 2) };
		long[] seeds = new long[GENOME_COUNT];
		for (int g = 0; g < GENOME_COUNT; g++) {
			seeds[g] = chosen[g][0];
			log("genome=" + g + " seed=" + chosen[g][0] + " notes=" + chosen[g][1]);
		}
		return seeds;
	}

	/**
	 * Builds one runner for the first genome and renders every genome on it in turn. Between
	 * genomes the runner is reset (stopping its render-ahead producer and clearing the mixdown
	 * state), the next genome is assigned to the scene, and the runner is set up again; the
	 * compiled runner itself is never rebuilt.
	 *
	 * @param scene  the live scene
	 * @param seeds  the genome seeds, rendered in order
	 * @param frames frames rendered per genome
	 * @param outDir directory for the WAVs
	 * @param label  file-name label
	 * @return the WAV rendered for each genome, in order
	 */
	private List<File> renderReused(AudioScene<?> scene, long[] seeds, int frames,
									File outDir, String label) {
		File[] target = new File[1];
		WaveOutput out = new WaveOutput(() -> target[0], 24, true);
		TemporalCellular runner = null;
		List<File> files = new ArrayList<>();

		try {
			applyGenome(scene, seeds[0]);
			runner = scene.runnerRealTime(new MultiChannelAudioOutput(out), null, BUFFER_SIZE);
			Runnable setup = runner.setup().get();
			Runnable tick = runner.tick().get();
			Runnable write = out.write().get();

			for (int g = 0; g < seeds.length; g++) {
				if (g > 0) {
					runner.reset();
					applyGenome(scene, seeds[g]);
				}

				target[0] = new File(outDir, label + "_reused_g" + g + ".wav");
				renderBuffers(setup, tick, frames);
				write.run();
				out.reset();
				files.add(target[0]);
			}
		} finally {
			release(out, runner);
		}

		return files;
	}

	/**
	 * Builds a new runner over the scene (genome already assigned), renders {@code frames}
	 * frames from frame 0 and writes them to {@code outFile}, then releases the runner.
	 *
	 * @param scene   the scene to render
	 * @param frames  frames to render
	 * @param outFile destination WAV
	 */
	private void renderFresh(AudioScene<?> scene, int frames, File outFile) {
		WaveOutput out = new WaveOutput(() -> outFile, 24, true);
		TemporalCellular runner = null;

		try {
			runner = scene.runnerRealTime(new MultiChannelAudioOutput(out), null, BUFFER_SIZE);
			renderBuffers(runner.setup().get(), runner.tick().get(), frames);
			out.write().get().run();
		} finally {
			release(out, runner);
		}
	}

	/**
	 * Runs the runner's setup once and then enough ticks to cover {@code frames}.
	 *
	 * @param setup  the compiled setup
	 * @param tick   the compiled tick
	 * @param frames frames to render
	 */
	private void renderBuffers(Runnable setup, Runnable tick, int frames) {
		int bufferCount = (frames + BUFFER_SIZE - 1) / BUFFER_SIZE;
		setup.run();
		for (int b = 0; b < bufferCount; b++) {
			tick.run();
		}
	}

	/**
	 * Resets and destroys the output and, if it was built, the runner, so each render releases
	 * the device memory it allocated.
	 *
	 * @param out    the wave output
	 * @param runner the runner, or {@code null} if building it failed
	 */
	private void release(WaveOutput out, TemporalCellular runner) {
		List<Runnable> releases = new ArrayList<>();
		releases.add(out::reset);
		if (runner != null) {
			releases.add(runner::reset);
			releases.add(runner::destroy);
		}
		releases.add(out::destroy);
		Destroyable.releaseAll(releases);
	}

	/**
	 * The largest per-sample deviation of either stereo side of {@code actual} from a constant,
	 * computed on the device; with {@code 0.0} this is the render's peak amplitude.
	 *
	 * @param expected the constant every sample is compared with
	 * @param actual   the render
	 * @return the largest absolute deviation over both sides
	 */
	private double largestDeviation(double expected, WaveData actual) {
		double result = 0.0;
		for (int c = 0; c < actual.getChannelCount(); c++) {
			result = Math.max(result, largestDeviation(expected, channel(actual, c)));
		}
		return result;
	}

	/**
	 * One stereo side of a render as a single traversal item. {@link WaveData#getChannelData}
	 * returns a {@code traverseEach()} view, over which a {@code max} reduction yields one value
	 * per sample instead of one for the whole side, so the view is re-traversed as a whole.
	 *
	 * @param wave    the render
	 * @param channel the stereo side
	 * @return the side's samples, traversed as one item
	 */
	private PackedCollection channel(WaveData wave, int channel) {
		return wave.getChannelData(channel).traverseAll();
	}

	/**
	 * The largest per-sample difference between two renders over both stereo sides, computed
	 * on the device.
	 *
	 * @param expected the reference render
	 * @param actual   the render under test
	 * @return the largest absolute difference over both sides
	 */
	private double largestDeviation(WaveData expected, WaveData actual) {
		Assert.assertEquals("renders have different channel counts",
				expected.getChannelCount(), actual.getChannelCount());
		double result = 0.0;
		for (int c = 0; c < actual.getChannelCount(); c++) {
			result = Math.max(result,
					largestDeviation(channel(expected, c), channel(actual, c)));
		}
		return result;
	}
}
