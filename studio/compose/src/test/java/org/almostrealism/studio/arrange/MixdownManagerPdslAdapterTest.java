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

package org.almostrealism.studio.arrange;

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.audio.filter.AudioPassFilter;
import org.almostrealism.audio.filter.BiquadResponseTable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareOperator;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.heredity.Chromosome;
import org.almostrealism.heredity.ProjectedGenome;
import org.almostrealism.music.data.ChannelInfo;
import org.almostrealism.studio.optimize.FixedFilterChromosome;
import org.almostrealism.time.Frequency;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Verifies that the per-channel coefficient banks {@link MixdownManagerPdslAdapter} builds over
 * all channels at once hold, row for row, the coefficients of each channel's own genes. The
 * banks are computed as one {@code [channels]}-wide graph so they compile once rather than once
 * per channel; these tests fail if that batching misorders channels, mixes their genes, or
 * selects the wrong response-table row.
 */
public class MixdownManagerPdslAdapterTest extends TestSuiteBase implements CellFeatures {

	/** Channels in the fixture; three, so a transposed or rotated bank cannot pass. */
	private static final int CHANNELS = 3;

	/** Sample rate of the fixture. */
	private static final int SAMPLE_RATE = 44100;

	/** FIR order of the fixture (the real-time runner's order). */
	private static final int FILTER_ORDER = 40;

	/** FIR taps per coefficient row. */
	private static final int TAPS = FILTER_ORDER + 1;

	/** Genome parameter count, oversized so any chromosome layout fits. */
	private static final int GENOME_PARAMS = 256;

	/** Rows of the adapter's response tables. */
	private static final int TABLE_BINS = 1024;

	/**
	 * Measure the fixture's clock is placed at before the argument map is built. The main
	 * high-pass automation trend stays at zero until roughly measure 7.4, so at measure 0 every
	 * channel's cutoff bounds to the same lowest bin and a misordered gather would go unnoticed.
	 */
	private static final int AUTOMATION_MEASURE = 8;

	/** Tolerance for float32 kernel output compared with a separately compiled reference. */
	private static final double EPS = 1e-5;

	/** The fixture's mixdown manager. */
	private MixdownManager mixdown;

	/** The fixture's effects manager. */
	private EfxManager efx;

	/** The fixture's adapter. */
	private MixdownManagerPdslAdapter adapter;

	/** The argument map the fixture's adapter built. */
	private Map<String, Object> args;

	/** The genome parameters the fixture assigned, released with the fixture. */
	private PackedCollection genomeParams;

	/** Restores the process-wide {@link MixdownManager} flags {@link #buildFixture(int)} sets. */
	private Runnable restoreFlags;

	/**
	 * Captures the {@link MixdownManager} flags the fixture changes, so {@link #restoreFlags()}
	 * leaves them as this class found them and later tests in the same JVM see no difference.
	 */
	@Before
	public void captureFlags() {
		boolean enableMainFilterUp = MixdownManager.enableMainFilterUp;
		boolean enableEfx = MixdownManager.enableEfx;
		boolean enableEfxFilters = MixdownManager.enableEfxFilters;
		boolean enableReverb = MixdownManager.enableReverb;
		boolean enableAutomationManager = MixdownManager.enableAutomationManager;
		double hpCutoffOverrideHz = MixdownManagerPdslAdapter.hpCutoffOverrideHz;
		restoreFlags = () -> {
			MixdownManagerPdslAdapter.hpCutoffOverrideHz = hpCutoffOverrideHz;
			MixdownManager.enableMainFilterUp = enableMainFilterUp;
			MixdownManager.enableEfx = enableEfx;
			MixdownManager.enableEfxFilters = enableEfxFilters;
			MixdownManager.enableReverb = enableReverb;
			MixdownManager.enableAutomationManager = enableAutomationManager;
		};
	}

	/**
	 * Releases the last fixture's native memory and restores the {@link MixdownManager} flags
	 * captured by {@link #captureFlags()}.
	 */
	@After
	public void restoreFlags() {
		Destroyable.releaseAll(List.of(this::releaseFixture, restoreFlags));
	}

	/**
	 * Releases the native memory the current fixture owns: every {@link PackedCollection} in the
	 * adapter's argument map, the mixdown manager and its dependencies, the effects manager's
	 * consolidated buffers, and the assigned genome parameters. Producer-valued arguments hold no
	 * memory of their own and are left to garbage collection. Does nothing when no fixture is built.
	 */
	private void releaseFixture() {
		if (args == null) return;

		List<Runnable> releases = new ArrayList<>();
		for (Object value : args.values()) {
			if (value instanceof PackedCollection) {
				releases.add(((PackedCollection) value)::destroy);
			}
		}
		releases.add(mixdown::destroy);
		releases.add(efx::destroyConsolidatedBuffers);
		releases.add(genomeParams::destroy);

		args = null;
		mixdown = null;
		efx = null;
		adapter = null;
		genomeParams = null;
		Destroyable.releaseAll(releases);
	}

	/**
	 * Each row of {@code efx_filter_coeffs} is the high-pass or low-pass windowed-sinc bank
	 * that channel's decision gene selects, at that channel's cutoff gene.
	 */
	@Test(timeout = 300_000)
	public void efxFilterBankMatchesPerChannelGenes() {
		buildFixture();
		Chromosome<PackedCollection> levels = efx.getDelayLevels();

		try (PackedCollection bank = evaluateArg("efx_filter_coeffs")) {
			for (int ch = 0; ch < CHANNELS; ch++) {
				Producer<PackedCollection> decision = levels.valueAt(ch, 2).getResultant(c(1.0));
				CollectionProducer sel = floor(multiply(min(decision, c(0.999999)), c(2.0)));
				Producer<PackedCollection> clamped = max(c(20.0), min(
						multiply(levels.valueAt(ch, 3).getResultant(c(1.0)), c(20000.0)),
						c(0.49 * SAMPLE_RATE)));
				try (PackedCollection expected = highPassCoefficients(clamped, SAMPLE_RATE, FILTER_ORDER)
						.multiply(c(1.0).subtract(sel))
						.add(lowPassCoefficients(clamped, SAMPLE_RATE, FILTER_ORDER).multiply(sel))
						.evaluate()) {
					assertRow("efx_filter_coeffs", bank, ch, expected, 0);
				}
			}
		}
	}

	/**
	 * Each row of {@code wet_hp_coeffs} and {@code wet_filter_coeffs} is the response-table row
	 * nearest that channel's wet-filter high-pass or low-pass cutoff gene.
	 */
	@Test(timeout = 300_000)
	public void wetFilterBanksMatchPerChannelGenes() {
		buildFixture();
		FixedFilterChromosome wetFilter = mixdown.getWetFilter();
		for (boolean high : new boolean[] { true, false }) {
			String key = high ? "wet_hp_coeffs" : "wet_filter_coeffs";
			try (PackedCollection bank = evaluateArg(key);
				 PackedCollection table = adapter.biquadResponseTable(high).evaluate()) {
				int[] bins = new int[CHANNELS];
				for (int ch = 0; ch < CHANNELS; ch++) {
					try (PackedCollection bounded = bound(high ? wetFilter.highPassFrequency(ch)
									: wetFilter.lowPassFrequency(ch),
							AudioPassFilter.MIN_FREQUENCY, 20000).evaluate()) {
						bins[ch] = bin(bounded.toDouble(0));
					}
				}
				log(key + " bins=" + Arrays.toString(bins));
				assertDistinctBins(key, bins);

				for (int ch = 0; ch < CHANNELS; ch++) {
					assertRow(key, bank, ch, table, bins[ch] * TAPS);
				}
			}
		}
	}

	/**
	 * Each row of the per-buffer {@code hp_coeffs} slot, as the automation refresh run by
	 * {@link MixdownManagerPdslAdapter#buildArgsMap()} leaves it, is the high-pass response-table
	 * row nearest the cutoff the same refresh wrote to that channel's {@code hp_cutoff} slot.
	 */
	@Test(timeout = 300_000)
	public void refreshedHighPassSlotMatchesCutoffSlot() {
		buildFixture();
		PackedCollection bank = (PackedCollection) args.get("hp_coeffs");
		PackedCollection cutoffs = (PackedCollection) args.get("hp_cutoff");
		int[] bins = new int[CHANNELS];
		for (int ch = 0; ch < CHANNELS; ch++) {
			bins[ch] = bin(cutoffs.toDouble(ch));
		}
		log("hp_cutoff bins=" + Arrays.toString(bins));
		assertDistinctBins("hp_cutoff", bins);

		try (PackedCollection table = adapter.biquadResponseTable(true).evaluate()) {
			for (int ch = 0; ch < CHANNELS; ch++) {
				assertRow("hp_coeffs", bank, ch, table, bins[ch] * TAPS);
			}
		}
	}

	/**
	 * Asserts that no two channels select the same response-table bin, so a row check over them
	 * would detect a gather that misorders or repeats channels.
	 *
	 * @param label names the cutoffs in a failure message
	 * @param bins  the bin each channel selects
	 */
	private static void assertDistinctBins(String label, int[] bins) {
		for (int a = 0; a < bins.length; a++) {
			for (int b = a + 1; b < bins.length; b++) {
				Assert.assertNotEquals(label + ": channels " + a + " and " + b
						+ " select the same bin, so the fixture cannot detect a misordered gather",
						bins[a], bins[b]);
			}
		}
	}

	/**
	 * With {@link MixdownManagerPdslAdapter#hpCutoffOverrideHz} set, every row of the refreshed
	 * {@code hp_coeffs} slot is the response-table row of the override, bounded to the table's
	 * range exactly as a gene cutoff is: {@code 0} selects the lowest bin rather than an
	 * out-of-range row, {@code 30000} the highest, and {@code 2000} the bin nearest 2 kHz.
	 */
	@Test(timeout = 300_000)
	public void highPassOverrideSelectsBoundedTableRow() {
		double[] overrides = { 0.0, 2000.0, 30000.0 };
		int[] expectedBins = { 0, bin(2000.0), TABLE_BINS - 1 };
		for (int i = 0; i < overrides.length; i++) {
			MixdownManagerPdslAdapter.hpCutoffOverrideHz = overrides[i];
			buildFixture();
			PackedCollection bank = (PackedCollection) args.get("hp_coeffs");
			try (PackedCollection table = adapter.biquadResponseTable(true).evaluate()) {
				for (int ch = 0; ch < CHANNELS; ch++) {
					assertRow("hp_coeffs(override=" + overrides[i] + ")", bank, ch, table,
							expectedBins[i] * TAPS);
				}
			}
		}
	}

	/**
	 * Compiling the gene-driven coefficient banks takes no more kernels for {@link #CHANNELS}
	 * channels than for one channel fewer. Built one subgraph per channel, each channel reads its
	 * genes at its own offset and compiles kernels of its own, so the count grows with the
	 * channel count — the cost that dominated building the real-time runner.
	 */
	@Test(timeout = 300_000)
	public void coefficientBanksCompileIndependentlyOfChannelCount() {
		long fewer = coefficientBankCompilations(CHANNELS - 1);
		long more = coefficientBankCompilations(CHANNELS);
		log("coefficient bank kernels: channels=" + (CHANNELS - 1) + " compiles=" + fewer
				+ " channels=" + CHANNELS + " compiles=" + more);
		Assert.assertTrue("Compiling the coefficient banks for " + CHANNELS + " channels took "
						+ more + " kernels, more than the " + fewer + " for " + (CHANNELS - 1),
				more <= fewer);
	}

	/**
	 * The coefficient-bank compilation count is a property of the graph, not of what the JVM
	 * compiled before: measuring the same channel count again, after other channel counts have
	 * been compiled, gives the same number. Without that, the comparison in
	 * {@link #coefficientBanksCompileIndependentlyOfChannelCount()} depends on test order.
	 */
	@Test(timeout = 300_000)
	public void coefficientBankCompilationCountIsIndependentOfPriorCompilations() {
		long first = coefficientBankCompilations(CHANNELS);
		long fewer = coefficientBankCompilations(CHANNELS - 1);
		long again = coefficientBankCompilations(CHANNELS);
		log("coefficient bank kernels: first=" + first + " fewer=" + fewer + " again=" + again);
		Assert.assertTrue("No kernels were counted for the coefficient banks", first > 0);
		Assert.assertEquals("Compilations for " + CHANNELS + " channels changed after earlier compilations",
				first, again);
	}

	/**
	 * Builds a fixture with the given channel count and returns how many kernels evaluating its
	 * producer-valued coefficient banks compiled, on whichever backend is in use.
	 *
	 * <p>Every cached instruction set is evicted before the evaluation, so the count does not
	 * depend on which structurally identical kernels earlier work in the same JVM (another test,
	 * or the other channel count's measurement) had already compiled: a warm cache would hide
	 * kernels from one measurement but not the other. The count is taken under the JVM's
	 * {@link ScopeSettings#enableInstructionSetReuse} setting, which cannot change while it runs,
	 * so it is the number of compilations an evaluation under that setting actually pays for.</p>
	 *
	 * <p>With reuse on (the default), structurally identical per-channel kernels share one
	 * compilation, so this count catches per-channel kernels that differ but not a graph that
	 * repeats an identical subgraph per channel. Covering that case needs either a lane with reuse
	 * off or an oracle that does not depend on the instruction cache, and is tracked as follow-up
	 * work in the project tracker.</p>
	 *
	 * @param channels the fixture's channel count
	 * @return the number of kernel compilations the evaluation caused
	 */
	private long coefficientBankCompilations(int channels) {
		buildFixture(channels);
		Hardware.getLocalHardware().getComputer().evictAllInstructions();
		long before = HardwareOperator.cpuCompileCount + HardwareOperator.gpuCompileCount;
		for (String key : new String[] { "efx_filter_coeffs", "wet_hp_coeffs", "wet_filter_coeffs" }) {
			evaluateArg(key).destroy();
		}
		return HardwareOperator.cpuCompileCount + HardwareOperator.gpuCompileCount - before;
	}

	/**
	 * On the efx-off layer the wet arm has no volume or send stage to carry a channel's pan, so
	 * its pan rides the live {@code wet_pan} slot rather than its FIR coefficients. Two things
	 * follow and are checked here. First, the {@code wet_hp_coeffs} and {@code wet_filter_coeffs}
	 * banks are the <em>unscaled</em> response-table rows for both a centre (no side) and a
	 * stereo-side adapter — the pan is no longer folded into them. Second, the refreshed
	 * {@code wet_pan} slot holds each channel's balance-law gain on its side: unity for centre,
	 * and for LEFT the pans {@code {0.2, 0.55, -0.6}} give {@code {0.8, 0.45, 1.0}} (the last
	 * clamped). A pan set after the argument map was built reaches the slot on the next refresh,
	 * so a gain applied to the wrong channel, left unclamped or frozen at build time fails.
	 */
	@Test(timeout = 300_000)
	public void baseLayerWetArmPansThroughLiveWetPanSlot() {
		double[] pans = { 0.2, 0.55, -0.6 };
		double[] leftGains = { 0.8, 0.45, 1.0 };

		for (ChannelInfo.StereoChannel side : new ChannelInfo.StereoChannel[] {
				null, ChannelInfo.StereoChannel.LEFT }) {
			buildFixture(CHANNELS, false, side);
			for (int ch = 0; ch < CHANNELS; ch++) {
				mixdown.setPan(ch, pans[ch]);
			}
			// The slot refreshed when the map was built still holds the centre pan; re-run the
			// refresh so it reflects the pans set above, as the real-time runner does per buffer.
			adapter.automationRefresh(args).get().run();

			PackedCollection wetPan = (PackedCollection) args.get("wet_pan");
			for (int ch = 0; ch < CHANNELS; ch++) {
				double expected = side == null ? 1.0 : leftGains[ch];
				Assert.assertEquals("wet_pan[" + ch + "](side=" + side + ")",
						expected, wetPan.toDouble(ch), EPS);
			}

			FixedFilterChromosome wetFilter = mixdown.getWetFilter();
			for (boolean high : new boolean[] { true, false }) {
				String key = (high ? "wet_hp_coeffs" : "wet_filter_coeffs") + "(side=" + side + ")";
				try (PackedCollection bank = evaluateArg(high ? "wet_hp_coeffs" : "wet_filter_coeffs");
					 PackedCollection table = adapter.biquadResponseTable(high).evaluate()) {
					for (int ch = 0; ch < CHANNELS; ch++) {
						int bin;
						try (PackedCollection bounded = bound(high ? wetFilter.highPassFrequency(ch)
										: wetFilter.lowPassFrequency(ch),
								AudioPassFilter.MIN_FREQUENCY, 20000).evaluate()) {
							bin = bin(bounded.toDouble(0));
						}
						assertRow(key, bank, ch, table, bin * TAPS);
					}
				}
			}
		}
	}

	/**
	 * The efx-on layer ({@code mixdown_master_wet}) pans through its volume and reverb-send
	 * stages and does not declare {@code wet_pan}, so its argument map must not carry the slot:
	 * a slot there would be refreshed every buffer for nothing, or — if a later layer read it —
	 * apply the pan a second time. The efx-off map must carry it.
	 */
	@Test(timeout = 300_000)
	public void wetPanSlotPresentOnlyForEffectsOffLayer() {
		buildFixture(CHANNELS, true, ChannelInfo.StereoChannel.LEFT);
		Assert.assertFalse("efx-on map must not carry wet_pan", args.containsKey("wet_pan"));

		buildFixture(CHANNELS, false, ChannelInfo.StereoChannel.LEFT);
		Assert.assertTrue("efx-off map must carry wet_pan", args.containsKey("wet_pan"));
		Assert.assertEquals(CHANNELS,
				((PackedCollection) args.get("wet_pan")).getShape().getTotalSize());
	}

	/**
	 * The efx-on map fills its build-time constants through one batched operation list, run
	 * after the automation refresh rather than before it, and skips the base map's own refresh.
	 * This checks every slot that batching fills: {@code volume_prev} holds the current volume
	 * (so the first buffer's volume ramp starts from it, not from zero), the reverb taps and
	 * Householder feedback equal the adapter's standalone evaluations, every channel sends only
	 * into the first bus line, and the bus rings span whole frames with at least the minimum
	 * headroom for every line.
	 */
	@Test(timeout = 300_000)
	public void wetArgsMapFillsBatchedConstants() {
		buildFixture();
		PackedCollection volume = (PackedCollection) args.get("volume");
		PackedCollection volumePrev = (PackedCollection) args.get("volume_prev");
		boolean audible = false;
		for (int ch = 0; ch < CHANNELS; ch++) {
			Assert.assertEquals("volume_prev[" + ch + "]", volume.toDouble(ch),
					volumePrev.toDouble(ch), EPS);
			audible |= Math.abs(volume.toDouble(ch)) > EPS;
		}
		Assert.assertTrue("the fixture's volume is zero, so volume_prev parity is untested", audible);

		PackedCollection reverbDelays = (PackedCollection) args.get("reverb_delays");
		int reverbTaps = reverbDelays.getShape().getTotalSize();
		try (PackedCollection expected = adapter.reverbTapDelays()) {
			assertEquals("reverb_delays", expected, reverbDelays);
		}
		try (PackedCollection expected = adapter.householderMatrix(reverbTaps, 1.0 / reverbTaps)) {
			assertEquals("reverb_feedback", expected,
					(PackedCollection) args.get("reverb_feedback"));
		}

		int layers = (Integer) args.get("delay_layers");
		PackedCollection send = (PackedCollection) args.get("bus_send");
		Assert.assertEquals(CHANNELS * layers, send.getShape().getTotalSize());
		for (int ch = 0; ch < CHANNELS; ch++) {
			for (int j = 0; j < layers; j++) {
				Assert.assertEquals("bus_send[" + ch + ", " + j + "]", j == 0 ? 1.0 : 0.0,
						send.toDouble(ch * layers + j), EPS);
			}
		}

		int signalSize = SAMPLE_RATE / 16;
		int ring = ((PackedCollection) args.get("bus_buffers")).getShape().getTotalSize();
		Assert.assertEquals("bus rings must span whole frames per line", 0,
				ring % (layers * signalSize));
		Assert.assertTrue("each bus ring must hold at least two frames, held " + ring / layers,
				ring / layers >= 2 * signalSize);
		Assert.assertEquals(layers, ((PackedCollection) args.get("bus_heads")).getShape().getTotalSize());
	}

	/**
	 * The adapter holds one {@link BiquadResponseTable} per filter design, so the hp/lp automation
	 * gathers and the wet coefficient bank share a single response-table producer rather than
	 * describing a fresh one each. Each design keeps its own table, and repeated lookups of one
	 * design return the same instance, so its {@link BiquadResponseTable#tabulate()} producer is
	 * built once and reused across every gather.
	 */
	@Test(timeout = 300_000)
	public void responseTablesCached() {
		buildFixture();

		BiquadResponseTable hp = adapter.responseTable(true);
		BiquadResponseTable lp = adapter.responseTable(false);
		Assert.assertSame("the high-pass table must be cached", hp, adapter.responseTable(true));
		Assert.assertSame("the low-pass table must be cached", lp, adapter.responseTable(false));
		Assert.assertNotSame("each design holds its own table", hp, lp);
		Assert.assertSame("repeated tabulation reuses one producer", hp.tabulate(), hp.tabulate());
	}

	/** Builds the wet-layer fixture with {@link #CHANNELS} channels; see {@link #buildFixture(int)}. */
	private void buildFixture() {
		buildFixture(CHANNELS);
	}

	/**
	 * Builds the wet-layer (efx-on), centre fixture with the given channel count; see
	 * {@link #buildFixture(int, boolean, ChannelInfo.StereoChannel)}.
	 *
	 * @param channels the number of channels
	 */
	private void buildFixture(int channels) {
		buildFixture(channels, true, null);
	}

	/**
	 * Builds a mixdown and effects manager over one genome with seeded, varied parameters (so
	 * every channel's genes differ), runs their setup, and builds the adapter's argument map.
	 * Any previous fixture is released first, so a test may build more than one. The effects
	 * manager is always built, so the genome layout is the same either way, but the adapter
	 * receives it only when {@code withEfx} is set; without it the adapter builds the efx-off
	 * {@code mixdown_master} arguments.
	 *
	 * @param channels the number of channels
	 * @param withEfx  whether the adapter builds the efx-on (wet) layer's arguments
	 * @param side     the stereo side the adapter renders, or {@code null} for centre
	 */
	private void buildFixture(int channels, boolean withEfx, ChannelInfo.StereoChannel side) {
		releaseFixture();

		MixdownManager.enableMainFilterUp = true;
		MixdownManager.enableEfx = true;
		MixdownManager.enableEfxFilters = true;
		MixdownManager.enableReverb = false;
		MixdownManager.enableAutomationManager = true;

		double measure = Frequency.forBPM(120).l(4);
		GlobalTimeManager time = new GlobalTimeManager(m -> (int) (m * measure * SAMPLE_RATE));
		ProjectedGenome genome = new ProjectedGenome(GENOME_PARAMS);
		AutomationManager automation = new AutomationManager(
				genome.addChromosome(), time.getClock(), () -> measure, SAMPLE_RATE);
		mixdown = new MixdownManager(genome.addChromosome(), channels, channels,
				automation, time.getClock(), SAMPLE_RATE);
		efx = new EfxManager(genome.addChromosome(), channels, automation,
				() -> measure / 4.0, SAMPLE_RATE);
		genome.consolidateGeneValues();

		genomeParams = rand(shape(GENOME_PARAMS), new Random(58)).evaluate();
		genome.assignTo(genomeParams);

		OperationList setup = new OperationList("adapter fixture setup");
		setup.add(automation.setup());
		setup.add(mixdown.setup());
		setup.add(time.setup());
		setup.get().run();
		time.getClock().setFrame(AUTOMATION_MEASURE * measure * SAMPLE_RATE);

		adapter = new MixdownManagerPdslAdapter(mixdown, withEfx ? efx : null,
				new MixdownManagerPdslAdapter.Config(channels, SAMPLE_RATE / 16, SAMPLE_RATE,
						FILTER_ORDER, 0.5, 2000), side);
		args = adapter.buildArgsMap();
	}

	/**
	 * Evaluates a producer-valued argument of the fixture's map.
	 *
	 * @param key the argument name
	 * @return the evaluated argument
	 */
	private PackedCollection evaluateArg(String key) {
		Producer<PackedCollection> value = (Producer<PackedCollection>) args.get(key);
		return value.evaluate();
	}

	/**
	 * Returns the response-table bin the adapter selects for a cutoff.
	 *
	 * @param cutoff the cutoff in Hz
	 * @return the bin index
	 */
	private static int bin(double cutoff) {
		double scale = (TABLE_BINS - 1) / Math.log(20000.0 / AudioPassFilter.MIN_FREQUENCY);
		return (int) Math.floor(scale * Math.log(cutoff / AudioPassFilter.MIN_FREQUENCY) + 0.5);
	}

	/**
	 * Asserts that one {@link #TAPS}-wide row of a coefficient bank equals {@link #TAPS} values
	 * of a reference starting at an offset.
	 *
	 * @param label     names the bank in a failure message
	 * @param bank      the {@code [channels, taps]} bank
	 * @param row       the channel row to check
	 * @param reference the reference values
	 * @param offset    where the expected row starts in {@code reference}
	 */
	private static void assertRow(String label, PackedCollection bank, int row,
								  PackedCollection reference, int offset) {
		for (int t = 0; t < TAPS; t++) {
			Assert.assertEquals(label + "[" + row + ", " + t + "]",
					reference.toDouble(offset + t), bank.toDouble(row * TAPS + t), EPS);
		}
	}
}
