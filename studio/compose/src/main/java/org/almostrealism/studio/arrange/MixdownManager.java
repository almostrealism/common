/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.studio.arrange;

import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Setup;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.audio.CellList;
import org.almostrealism.music.data.ChannelInfo;
import org.almostrealism.audio.filter.DelayNetwork;
import org.almostrealism.studio.health.MultiChannelAudioOutput;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.studio.optimize.FixedFilterChromosome;
import org.almostrealism.studio.optimize.OptimizeFactorFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.AdjustableDelayCell;
import org.almostrealism.time.AcceleratedTimeSeries;
import org.almostrealism.graph.PassThroughCell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.graph.ReceptorCell;
import org.almostrealism.graph.TimeCell;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.heredity.Chromosome;
import org.almostrealism.heredity.Gene;
import org.almostrealism.heredity.ProjectedChromosome;
import org.almostrealism.heredity.ProjectedGene;
import org.almostrealism.heredity.TemporalFactor;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import java.util.function.IntToDoubleFunction;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Manages the effects chain and mixdown processing for audio scenes.
 *
 * <p>{@code MixdownManager} creates and controls the signal processing chain that
 * transforms raw pattern audio into the final mixed output. It handles:</p>
 *
 * <h2>Signal Flow</h2>
 * <pre>
 * Pattern Sources (main) --+--> Volume Adjustment --> Main Filter Up --+--> Master Output
 *                          |                                           |
 * Pattern Sources (wet) ---+--> Wet Processing --> Delay Network ------+
 *                                      |
 *                                      +--> Reverb --> Reverb Output
 * </pre>
 *
 * <h2>Key Components</h2>
 * <ul>
 *   <li><strong>Volume Adjustment</strong>: Per-channel volume with automation</li>
 *   <li><strong>Main Filters</strong>: High-pass and low-pass filtering with automation</li>
 *   <li><strong>Delay Network</strong>: Multi-tap delay with feedback and transmission</li>
 *   <li><strong>Reverb</strong>: Reverb processing via {@link DelayNetwork}</li>
 *   <li><strong>Transmission</strong>: Cross-channel routing between delays</li>
 * </ul>
 *
 * <h2>Chromosome Integration</h2>
 *
 * <p>Most parameters are controlled by {@link Chromosome} instances, enabling
 * genetic algorithm optimization of the mix settings.</p>
 *
 * <h2>Configuration Flags</h2>
 * <ul>
 *   <li>{@code enableMixdown}: Master enable for all processing (default: false)</li>
 *   <li>{@code enableReverb}: Enable reverb processing (default: true)</li>
 *   <li>{@code enableTransmission}: Enable cross-channel delay routing (default: true)</li>
 *   <li>{@code enableRiser}: Enable rise/swell effects (default: false)</li>
 * </ul>
 *
 * <h2>CellList Creation</h2>
 *
 * <p>The {@link #cells} method creates a {@link CellList} containing the full
 * signal processing chain. This CellList supports buffering for both real-time
 * and non-real-time rendering via its {@code buffer()} methods.</p>
 *
 * <h2>Real-Time Considerations</h2>
 *
 * <p>The effects chain created by MixdownManager operates on a per-frame basis
 * and is already compatible with real-time rendering. The buffering happens
 * in the CellList, which works with both {@link BufferedOutputScheduler} and
 * {@link TemporalRunner}.</p>
 *
 * @see CellList
 * @see DelayNetwork
 * @see AutomationManager
 * @see AudioScene
 *
 * @author Michael Murray
 */
public class MixdownManager implements Setup, Destroyable, CellFeatures, OptimizeFactorFeatures {
	/** Default mixdown duration in seconds. */
	public static final int mixdownDuration = 140;

	/** When {@code true}, mixdown processing is enabled. */
	public static boolean enableMixdown = false;

	/** When {@code true}, only source cells (no effects chain) are produced. */
	public static boolean enableSourcesOnly = false;

	/** When {@code true}, the cleanup pass is disabled. */
	public static boolean disableClean = false;

	/** When {@code true}, the main high-pass filter boost is applied. */
	public static boolean enableMainFilterUp = true;

	/** When {@code true}, the automation manager drives volume and effects. */
	public static boolean enableAutomationManager = true;

	/** When {@code true}, per-channel EFX filters are applied. */
	public static boolean enableEfxFilters = true;

	/** When {@code true}, EFX delay processing is applied. */
	public static boolean enableEfx = true;

	/** When {@code true}, reverb is applied to configured channels. */
	public static boolean enableReverb = true;

	/** When {@code true}, channel transmission (send/return) is active. */
	public static boolean enableTransmission = true;

	/** When {@code true}, wet-in level adjustment is applied. */
	public static boolean enableWetInAdjustment = true;

	/** When {@code true}, the master low-pass filter rolloff is applied. */
	public static boolean enableMasterFilterDown = true;

	/** When {@code true}, the riser audio element is rendered during setup. */
	public static boolean enableRiser = false;

	/** When {@code true}, wet (effects-processed) sources are mixed into the output. */
	public static boolean enableWetSources = true;

	/**
	 * When {@code true}, the mixdown signal path is produced by the PDSL
	 * {@code mixdown_master} layer (via {@link MixdownManagerPdslAdapter}) instead of
	 * the hand-wired Java {@link #createCells} path. On by default (set
	 * {@code AR_PDSL_MIXDOWN=disabled} for the legacy Java path); engages for any single
	 * channel and the zero-based contiguous multi-channel prefix, falling back to the Java
	 * path for non-contiguous channel subsets. The PDSL and Java paths are parity-validated
	 * with documented accepted differences (reverb texture, efx feedback character).
	 */
	public static boolean enablePdslMixdown =
			SystemUtils.isEnabled("AR_PDSL_MIXDOWN").orElse(true);

	/**
	 * Returns whether the PDSL mixdown path can faithfully render the given channel
	 * selection. This is the capability contract behind {@link #enablePdslMixdown}: a
	 * build only routes through {@link MixdownManagerPdslAdapter} when both the flag is
	 * set and the selection is supported here; otherwise it falls back to the Java
	 * {@link #createCells} path.
	 *
	 * <p>Two selection shapes are supported:</p>
	 * <ul>
	 *   <li><b>Any single channel</b> {@code [c]} — including a non-zero selection. The
	 *       adapter maps bank position 0 to channel {@code c}'s genome (via
	 *       {@link MixdownManagerPdslAdapter.Config#channel(int)}), so the PDSL render
	 *       reads the same genes the Java path reads for that channel.</li>
	 *   <li><b>The zero-based contiguous multi-channel prefix</b> {@code [0, 1, ..., n-1]}
	 *       — the full-scene render. Here the channel mapping is the identity, so the
	 *       per-channel genome reads land on the matching pattern channels.</li>
	 * </ul>
	 *
	 * <p>A non-contiguous multi-channel selection (e.g. {@code [0, 2]}) is not yet
	 * validated and must render through the Java path instead: the cross-channel
	 * transmission feedback grid is indexed by bank position rather than scene channel,
	 * so an arbitrary multi-channel subset would not faithfully reproduce the routing.</p>
	 *
	 * @param channels the resolved channel indices
	 * @return true when the PDSL path can faithfully render this selection
	 */
	public static boolean supportsPdslMixdown(List<Integer> channels) {
		if (channels.isEmpty() || channels.stream().anyMatch(c -> c == null)) return false;

		// Any single channel is supported — the adapter maps its genome reads to the
		// selected channel index, so a non-zero [c] renders channel c's genes.
		if (channels.size() == 1) return true;

		// Multi-channel: still require the zero-based contiguous prefix [0, 1, ..., n-1].
		return IntStream.range(0, channels.size())
				.allMatch(i -> channels.get(i) == i);
	}

	/** Global reverb wet-level multiplier applied during reverb processing. */
	protected static double reverbLevel = 2.0;

	/** The automation manager providing time-varying parameter curves. */
	private final AutomationManager automation;

	/** The time cell used for clock-driven effects. */
	private final TimeCell clock;

	/** Audio sample rate for this mixdown. */
	private final int sampleRate;

	/**
	 * Master gain applied to the summed main bus, after per-channel volume
	 * scaling and before EFX/reverb routing. The realtime path has no
	 * look-ahead normalisation, so when the per-channel
	 * {@link #adjustment} envelopes saturate (and they're bounded to
	 * {@code [0, 1]}), summing across channels routinely exceeds 1.0 and
	 * clips at the WAV writer. The default sits below unity to give the
	 * sum the headroom that the offline auto-volume step used to provide.
	 */
	public static double masterBusGain = 0.5;

	/** Scale factor collection for per-frame volume adjustment, created and owned by this manager. */
	@Owned
	private PackedCollection volumeAdjustmentScale;

	/** Scale factor collection for the main high-pass filter adjustment, created and owned by this manager. */
	@Owned
	private PackedCollection mainFilterUpAdjustmentScale;

	/** Scale factor collection for the master low-pass filter adjustment, created and owned by this manager. */
	@Owned
	private PackedCollection mainFilterDownAdjustmentScale;

	/** Scale factor collection for the reverb level adjustment, created and owned by this manager. */
	@Owned
	private PackedCollection reverbAdjustmentScale;

	/** Chromosome providing simple (non-automated) per-channel volume genes. */
	private final Chromosome<PackedCollection> volumeSimple;

	/** Chromosome providing simple per-channel main-filter-up genes. */
	private final Chromosome<PackedCollection> mainFilterUpSimple;

	/** Chromosome providing simple per-channel wet-in level genes. */
	private final Chromosome<PackedCollection> wetInSimple;

	/** Chromosome controlling the channel-to-channel transmission matrix. */
	private final Chromosome<PackedCollection> transmission;

	/** Chromosome controlling the wet-out levels for each channel. */
	private final Chromosome<PackedCollection> wetOut;

	/** Chromosome controlling the delay network parameters. */
	private final Chromosome<PackedCollection> delay;

	/** Chromosome providing simple (non-automated) delay dynamics genes. */
	private final Chromosome<PackedCollection> delayDynamicsSimple;

	/**
	 * Maximum delay time in seconds the delay network can produce, captured from the
	 * {@link Configuration#maxDelay} that {@link #initRanges} uses to bound the delay gene.
	 * The delay gene transform is the exact inverse of its range encoding, so a resultant
	 * delay never exceeds this value; {@link #createEfx} uses it to right-size each delay
	 * line's ring buffer instead of allocating {@link AcceleratedTimeSeries#defaultSize}.
	 */
	private double maxDelaySeconds;

	/** Chromosome controlling reverb parameters. */
	private final Chromosome<PackedCollection> reverb;

	/** Chromosome providing automation curves for the reverb parameters. */
	private final Chromosome<PackedCollection> reverbAutomation;

	/** Fixed filter chromosome applied to the wet signal path. */
	private final FixedFilterChromosome wetFilter;

	/** Chromosome providing simple per-channel master-filter-down genes. */
	private final Chromosome<PackedCollection> mainFilterDownSimple;

	/** Channel indices to which reverb is applied. */
	private List<Integer> reverbChannels;

	/** The number of audio channels this manager mixes. */
	private final int channels;

	/**
	 * Per-channel stereo placement in {@code [-1, 1]} (0 = centre), one entry per
	 * channel. Held in a {@link PackedCollection} slot so a realtime client can change
	 * a channel's pan between buffers; the {@link MixdownManagerPdslAdapter} reads it
	 * live, folding each side's balance-law gain into that channel's dry volume and its
	 * sends. Default centre, so a scene with no pan setting mixes exactly as before.
	 */
	private final PackedCollection pan;

	/** Resources held by this manager that must be destroyed with it. */
	private final List<Destroyable> dependencies;

	/**
	 * Creates a mixdown manager with the given chromosome, channel count, delay layers,
	 * automation manager, clock, and sample rate.
	 *
	 * @param chromosome   the projected chromosome providing gene values for all parameters
	 * @param channels     the number of audio channels to mix
	 * @param delayLayers  the number of delay network layers
	 * @param automation   the automation manager providing time-varying parameter curves
	 * @param clock        the time cell used for clock-driven effects
	 * @param sampleRate   the audio sample rate
	 */
	public MixdownManager(ProjectedChromosome chromosome,
						  int channels, int delayLayers,
						  AutomationManager automation,
						  TimeCell clock, int sampleRate) {
		this.automation = automation;
		this.clock = clock;
		this.sampleRate = sampleRate;

		this.volumeAdjustmentScale = new PackedCollection(1).fill(1.0);
		this.mainFilterUpAdjustmentScale = new PackedCollection(1).fill(1.0);
		this.mainFilterDownAdjustmentScale = new PackedCollection(1).fill(1.0);
		this.reverbAdjustmentScale = new PackedCollection(1).fill(1.0);

		this.volumeSimple = chromosome(initializeAdjustment(channels, chromosome));
		this.mainFilterUpSimple = chromosome(IntStream.range(0, channels)
				.mapToObj(i -> chromosome.addGene(AutomationManager.GENE_LENGTH))
				.collect(Collectors.toList()));

		this.wetInSimple = chromosome(initializeAdjustment(channels, chromosome));

		this.transmission = chromosome(IntStream.range(0, delayLayers)
				.mapToObj(i -> chromosome.addGene(delayLayers))
				.collect(Collectors.toList()));

		this.wetOut = chromosome(List.of(chromosome.addGene(delayLayers)));

		this.delay = chromosome(IntStream.range(0, delayLayers).mapToObj(i -> {
			ProjectedGene g = chromosome.addGene(1);
			g.setTransform(p -> oneToInfinity(p, 3.0).multiply(c(60.0)));
			return g;
		}).collect(Collectors.toList()));

		this.delayDynamicsSimple = chromosome(initializePolycyclic(delayLayers, chromosome));

		this.reverb = chromosome(IntStream.range(0, channels)
				.mapToObj(i -> chromosome.addGene(1))
				.collect(Collectors.toList()));

		this.reverbAutomation = chromosome(IntStream.range(0, channels)
				.mapToObj(i -> chromosome.addGene(AutomationManager.GENE_LENGTH))
				.collect(Collectors.toList()));

		Chromosome<PackedCollection> wf = chromosome(IntStream.range(0, channels)
				.mapToObj(i -> chromosome.addGene(FixedFilterChromosome.SIZE))
				.collect(Collectors.toList()));
		this.wetFilter = new FixedFilterChromosome(wf, sampleRate);

		this.mainFilterDownSimple = chromosome(initializeAdjustment(channels, chromosome));

		initRanges(new Configuration(channels), delayLayers);

		this.reverbChannels = new ArrayList<>();
		this.channels = channels;
		this.pan = new PackedCollection(channels);
		this.dependencies = new ArrayList<>();
		this.dependencies.add(pan);
	}

	/** Returns the automation manager that drives time-varying parameter curves. */
	public AutomationManager getAutomationManager() { return automation; }

	/** Returns the time cell used for clock-driven effects (package-private — exposed for the PDSL adapter). */
	TimeCell getClock() { return clock; }

	/** Returns the configured audio sample rate (package-private — exposed for the PDSL adapter). */
	int getSampleRate() { return sampleRate; }

	/** Returns the per-channel volume chromosome (read by the PDSL adapter and gene diagnostics). */
	public Chromosome<PackedCollection> getVolumeSimple() { return volumeSimple; }

	/** Returns the per-channel main-filter-up (HP) chromosome (read by the PDSL adapter and gene diagnostics). */
	public Chromosome<PackedCollection> getMainFilterUpSimple() { return mainFilterUpSimple; }

	/** Returns the per-channel master-filter-down (LP) chromosome (package-private — exposed for the PDSL adapter). */
	Chromosome<PackedCollection> getMainFilterDownSimple() { return mainFilterDownSimple; }

	/** Returns the cross-channel transmission chromosome (read by the PDSL adapter and gene diagnostics). */
	public Chromosome<PackedCollection> getTransmission() { return transmission; }

	/** Returns the wet-bus FixedFilterChromosome (package-private — exposed for the PDSL adapter). */
	FixedFilterChromosome getWetFilter() { return wetFilter; }

	/** Returns the wet-out chromosome (package-private — exposed for the PDSL adapter). */
	Chromosome<PackedCollection> getWetOut() { return wetOut; }

	/** Returns the delay chromosome (package-private — exposed for the PDSL adapter). */
	Chromosome<PackedCollection> getDelay() { return delay; }

	/** Returns the delay-dynamics chromosome (package-private — exposed for the PDSL adapter). */
	Chromosome<PackedCollection> getDelayDynamicsSimple() { return delayDynamicsSimple; }

	/** Returns the per-channel wet-in chromosome (package-private — exposed for the PDSL adapter). */
	Chromosome<PackedCollection> getWetInSimple() { return wetInSimple; }

	/** Returns the volume adjustment scale slot (package-private — exposed for the PDSL adapter). */
	PackedCollection getVolumeAdjustmentScale() { return volumeAdjustmentScale; }

	/** Returns the main-filter-up adjustment scale slot (package-private — exposed for the PDSL adapter). */
	PackedCollection getMainFilterUpAdjustmentScale() { return mainFilterUpAdjustmentScale; }

	/** Returns the main-filter-down adjustment scale slot (package-private — exposed for the PDSL adapter). */
	PackedCollection getMainFilterDownAdjustmentScale() { return mainFilterDownAdjustmentScale; }

	/**
	 * Sets the global volume adjustment scale factor.
	 *
	 * @param scale the scale factor to apply to all volume adjustments
	 */
	public void setVolumeAdjustmentScale(double scale) {
		volumeAdjustmentScale.set(0, scale);
	}

	/**
	 * Sets the main high-pass filter adjustment scale factor.
	 *
	 * @param scale the scale factor to apply to main filter-up adjustments
	 */
	public void setMainFilterUpAdjustmentScale(double scale) {
		mainFilterUpAdjustmentScale.set(0, scale);
	}

	/**
	 * Sets the master low-pass filter adjustment scale factor.
	 *
	 * @param scale the scale factor to apply to master filter-down adjustments
	 */
	public void setMainFilterDownAdjustmentScale(double scale) {
		mainFilterDownAdjustmentScale.set(0, scale);
	}

	/**
	 * Sets the reverb level adjustment scale factor.
	 *
	 * @param scale the scale factor to apply to reverb level adjustments
	 */
	public void setReverbAdjustmentScale(double scale) {
		reverbAdjustmentScale.set(0, scale);
	}

	/**
	 * Sets how far the automated mix may vary: the volume, main high-pass filter,
	 * master low-pass filter and reverb level adjustment scales all take the same
	 * factor. A factor of 0 holds every automated level still and 1 (the initial
	 * value) applies the automation in full.
	 *
	 * @param scale the scale factor to apply to every automated adjustment
	 */
	public void setAutomationVariationScale(double scale) {
		setVolumeAdjustmentScale(scale);
		setMainFilterUpAdjustmentScale(scale);
		setMainFilterDownAdjustmentScale(scale);
		setReverbAdjustmentScale(scale);
	}

	/** Returns the list of channel indices to which reverb is applied. */
	public List<Integer> getReverbChannels() {
		return reverbChannels;
	}

	/**
	 * Returns the per-channel reverb genes. Exposed for {@link MixdownManagerPdslAdapter} to
	 * source the PDSL reverb send level.
	 *
	 * @return the reverb chromosome
	 */
	Chromosome<PackedCollection> getReverb() { return reverb; }

	/**
	 * Returns the per-channel reverb automation genes. Exposed for
	 * {@link MixdownManagerPdslAdapter} to drive the time-varying reverb send.
	 *
	 * @return the reverb automation chromosome
	 */
	Chromosome<PackedCollection> getReverbAutomation() { return reverbAutomation; }

	/**
	 * Returns the reverb-level adjustment scale collection. Exposed for
	 * {@link MixdownManagerPdslAdapter}.
	 *
	 * @return the reverb adjustment scale
	 */
	PackedCollection getReverbAdjustmentScale() { return reverbAdjustmentScale; }

	/**
	 * Sets the list of channel indices to which reverb is applied.
	 *
	 * @param reverbChannels the channel indices
	 */
	public void setReverbChannels(List<Integer> reverbChannels) {
		this.reverbChannels = reverbChannels;
	}

	/** Returns the number of audio channels this manager mixes. */
	public int getChannelCount() { return channels; }

	/**
	 * Returns the stereo placement of a channel, in {@code [-1, 1]} with {@code 0} the
	 * centre, {@code -1} hard left and {@code +1} hard right.
	 *
	 * @param channel the channel index
	 * @return the channel's pan position
	 */
	public double getPan(int channel) {
		return pan.toArray(channel, 1)[0];
	}

	/**
	 * Sets the stereo placement of a channel. The value is clamped to {@code [-1, 1]}
	 * ({@code 0} centre, {@code -1} hard left, {@code +1} hard right). The change takes
	 * effect on the next buffer the PDSL mixdown renders, so a realtime client may call
	 * this between buffers.
	 *
	 * @param channel the channel index
	 * @param value   the pan position (clamped to {@code [-1, 1]})
	 */
	public void setPan(int channel, double value) {
		double clamped = Math.max(-1.0, Math.min(1.0, value));
		a(1, cp(pan.range(shape(1), channel)), c(clamped)).get().run();
	}

	/**
	 * Returns the live per-channel pan slot, shape {@code [channels]}. Exposed for
	 * {@link MixdownManagerPdslAdapter} to read each channel's placement when folding the
	 * stereo balance-law gain into that channel's volume and sends.
	 *
	 * @return the pan slot
	 */
	PackedCollection getPan() { return pan; }

	/** Initializes the gene ranges for volume, pan, delay, and filter based on the given configuration. */
	public void initRanges(Configuration config, int delayLayers) {
		volumeSimple.forEach(gene -> {
			((ProjectedGene) gene).setRange(0,
					factorForPeriodicAdjustmentDuration(config.periodicVolumeDurationMin),
					factorForPeriodicAdjustmentDuration(config.periodicVolumeDurationMax));
			((ProjectedGene) gene).setRange(1,
					factorForPolyAdjustmentDuration(config.overallVolumeDurationMin),
					factorForPolyAdjustmentDuration(config.overallVolumeDurationMax));
			((ProjectedGene) gene).setRange(2,
					factorForPolyAdjustmentExponent(config.overallVolumeExponentMin),
					factorForPolyAdjustmentExponent(config.overallVolumeExponentMax));
			((ProjectedGene) gene).setRange(3,
					factorForAdjustmentInitial(config.minVolumeValue),
					factorForAdjustmentInitial(config.maxVolumeValue));
			((ProjectedGene) gene).setRange(4, -1.0, -1.0);
			((ProjectedGene) gene).setRange(5,
					factorForAdjustmentOffset(config.overallVolumeOffsetMin),
					factorForAdjustmentOffset(config.overallVolumeOffsetMax));
		});

		wetInSimple.forEach(gene -> {
			((ProjectedGene) gene).setRange(0,
					factorForPeriodicAdjustmentDuration(config.periodicWetInDurationMin),
					factorForPeriodicAdjustmentDuration(config.periodicWetInDurationMax));
			((ProjectedGene) gene).setRange(1,
					factorForPolyAdjustmentDuration(config.overallWetInDurationMin),
					factorForPolyAdjustmentDuration(config.overallWetInDurationMax));
			((ProjectedGene) gene).setRange(2,
					factorForPolyAdjustmentExponent(config.overallWetInExponentMin),
					factorForPolyAdjustmentExponent(config.overallWetInExponentMax));
			((ProjectedGene) gene).setRange(3,
					factorForAdjustmentInitial(0),
					factorForAdjustmentInitial(0));
			((ProjectedGene) gene).setRange(4, 1.0, 1.0);
			((ProjectedGene) gene).setRange(5,
					factorForAdjustmentOffset(config.overallWetInOffsetMin),
					factorForAdjustmentOffset(config.overallWetInOffsetMax));
		});

		transmission.forEach(gene -> {
			ProjectedGene pg = (ProjectedGene) gene;
			IntStream.range(0, delayLayers).forEach(i -> pg.setRange(i,
					config.minTransmission, config.maxTransmission));
		});

		wetOut.forEach(gene -> {
			ProjectedGene pg = (ProjectedGene) gene;
			IntStream.range(0, delayLayers).forEach(i ->
					pg.setRange(i, config.minWetOut, config.maxWetOut));
		});

		this.maxDelaySeconds = config.maxDelay;
		delay.forEach(gene -> {
			ProjectedGene pg = (ProjectedGene) gene;
			pg.setRange(0,
					factorForDelay(config.minDelay),
					factorForDelay(config.maxDelay));
		});

		delayDynamicsSimple.forEach(gene -> {
			ProjectedGene pg = (ProjectedGene) gene;
			pg.setRange(0,
					factorForSpeedUpDuration(config.periodicSpeedUpDurationMin),
					factorForSpeedUpDuration(config.periodicSpeedUpDurationMax));
			pg.setRange(1,
					factorForSpeedUpPercentage(config.periodicSpeedUpPercentageMin),
					factorForSpeedUpPercentage(config.periodicSpeedUpPercentageMax));
			pg.setRange(2,
					factorForSlowDownDuration(config.periodicSlowDownDurationMin),
					factorForSlowDownDuration(config.periodicSlowDownDurationMax));
			pg.setRange(3,
					factorForSlowDownPercentage(config.periodicSlowDownPercentageMin),
					factorForSlowDownPercentage(config.periodicSlowDownPercentageMax));
			pg.setRange(4,
					factorForPolySpeedUpDuration(config.overallSpeedUpDurationMin),
					factorForPolySpeedUpDuration(config.overallSpeedUpDurationMax));
			pg.setRange(5,
					factorForPolySpeedUpExponent(config.overallSpeedUpExponentMin),
					factorForPolySpeedUpExponent(config.overallSpeedUpExponentMax));
		});

		reverb.forEach(gene -> {
			((ProjectedGene) gene).setRange(0, 0.0, 1.0);
		});

		wetFilter.setHighPassRange(config.minHighPass, config.maxHighPass);
		wetFilter.setLowPassRange(config.minLowPass, config.maxLowPass);

		mainFilterDownSimple.forEach(gene -> {
			((ProjectedGene) gene).setRange(0,
					factorForPeriodicAdjustmentDuration(config.periodicMasterFilterDownDurationMin),
					factorForPeriodicAdjustmentDuration(config.periodicMasterFilterDownDurationMax));
			((ProjectedGene) gene).setRange(1,
					factorForPolyAdjustmentDuration(config.overallMasterFilterDownDurationMin),
					factorForPolyAdjustmentDuration(config.overallMasterFilterDownDurationMax));
			((ProjectedGene) gene).setRange(2,
					factorForPolyAdjustmentExponent(config.overallMasterFilterDownExponentMin),
					factorForPolyAdjustmentExponent(config.overallMasterFilterDownExponentMax));
			((ProjectedGene) gene).setRange(3,
					factorForAdjustmentInitial(1.0),
					factorForAdjustmentInitial(1.0));
			((ProjectedGene) gene).setRange(4, -1.0, -1.0);
			((ProjectedGene) gene).setRange(5,
					factorForAdjustmentOffset(config.overallMasterFilterDownOffsetMin),
					factorForAdjustmentOffset(config.overallMasterFilterDownOffsetMax));
		});
	}

	@Override
	public Supplier<Runnable> setup() {
		return new OperationList("Mixdown Manager Setup");
	}

	/**
	 * Builds the full mixdown cell graph for the given sources, delivering output
	 * to all channels of the provided output using an identity channel mapping.
	 *
	 * @param sources      the source cell list to process
	 * @param output       the multi-channel audio output receptor
	 * @param audioChannel the stereo channel to route output to
	 * @return the assembled cell graph
	 */
	public CellList cells(CellList sources,
						  MultiChannelAudioOutput output,
						  ChannelInfo.StereoChannel audioChannel) {
		return cells(sources, null, null, output, audioChannel, i -> i);
	}

	/**
	 * Builds the full mixdown cell graph for the given sources, wet sources, and riser,
	 * delivering output to the provided output via the given channel index mapping.
	 * Tracks all assembled cells as dependencies for cleanup.
	 *
	 * @param sources       the dry source cell list
	 * @param wetSources    the pre-filtered wet source cell list, or {@code null}
	 * @param riser         the riser cell list to mix in at the end, or {@code null}
	 * @param output        the multi-channel audio output receptor
	 * @param audioChannel  the stereo channel to route output to
	 * @param channelIndex  mapping from cell index to pattern channel index
	 * @return the assembled cell graph
	 */
	public CellList cells(CellList sources, CellList wetSources, CellList riser,
						  MultiChannelAudioOutput output,
						  ChannelInfo.StereoChannel audioChannel,
						  IntUnaryOperator channelIndex) {
		CellList cells = createCells(sources, wetSources, riser,
							output, audioChannel, channelIndex);
		dependencies.add(cells);
		return cells;
	}

	/**
	 * Assembles the full effects chain cell graph for the given sources, wet sources, and riser.
	 * Called by {@link #cells(CellList, CellList, CellList, MultiChannelAudioOutput, ChannelInfo.StereoChannel, IntUnaryOperator)}.
	 *
	 * @param sources       the dry source cell list
	 * @param wetSources    the pre-filtered wet source cell list, or {@code null}
	 * @param riser         the riser cell list to mix in, or {@code null}
	 * @param output        the multi-channel audio output receptor
	 * @param audioChannel  the stereo channel to route output to
	 * @param channelIndex  mapping from cell index to pattern channel index
	 * @return the assembled cell graph
	 */
	protected CellList createCells(CellList sources, CellList wetSources, CellList riser,
								   MultiChannelAudioOutput output,
								   ChannelInfo.StereoChannel audioChannel,
								   IntUnaryOperator channelIndex) {
		CellList cells = sources;

		if (enableMainFilterUp) {
			// Apply dynamic high pass filters
			if (enableAutomationManager) {
				cells = cells.map(fc(i -> {
					Producer<PackedCollection> v =
							automation.getAggregatedValue(
									mainFilterUpSimple.valueAt(channelIndex.applyAsInt(i)),
									p(mainFilterUpAdjustmentScale), -40.0);
					return hp(scalar(20000).multiply(v), scalar(FixedFilterChromosome.defaultResonance));
				}));
			} else {
				cells = cells.map(fc(i -> {
					Factor<PackedCollection> f = toAdjustmentGene(clock, sampleRate,
							p(mainFilterUpAdjustmentScale), mainFilterUpSimple,
							channelIndex.applyAsInt(i)).valueAt(0);
					return hp(scalar(20000).multiply(f.getResultant(c(1.0))), scalar(FixedFilterChromosome.defaultResonance));
				}));
			}
		}

		IntFunction<Factor<PackedCollection>> v = i -> factor(toAdjustmentGene(clock, sampleRate,
														p(volumeAdjustmentScale), volumeSimple,
														channelIndex.applyAsInt(i)).valueAt(0));

		if (enableSourcesOnly) {
			List<Receptor<PackedCollection>> r = new ArrayList<>();
			Receptor<PackedCollection> master = output.getMaster(audioChannel);
			if (master != null) r.add(master);
			r.addAll(output.getMeasures(audioChannel));

			return cells
					.map(fc(v))
					.sum().map(fc(i -> sf(0.8))).map(i -> new ReceptorCell<>(Receptor.to(r.stream())));
		}

		if (enableMixdown)
			cells = cells.mixdown(mixdownDuration);

		boolean reverbActive = enableReverb && !getReverbChannels().isEmpty() &&
			IntStream.range(0, sources.size())
					.map(i -> channelIndex.applyAsInt(i))
					.anyMatch(getReverbChannels()::contains);

		IntFunction<Factor<PackedCollection>> reverbFactor;

		if (!reverbActive) {
			reverbFactor = i -> sf(0.0);
		} else if (enableAutomationManager) {
			reverbFactor = i -> getReverbChannels().contains(channelIndex.applyAsInt(i)) ?
					in -> multiply(in, automation.getAggregatedValue(
								reverbAutomation.valueAt(channelIndex.applyAsInt(i)),
								p(reverbAdjustmentScale), 0.0))
							.multiply(c(reverbLevel)) :
						sf(0.0);
		} else {
			reverbFactor = i -> getReverbChannels().contains(channelIndex.applyAsInt(i)) ?
					factor(reverb.valueAt(channelIndex.applyAsInt(i), 0)) :
						sf(0.0);
		}

		CellList main;
		CellList efx;
		CellList reverb;

		if (enableWetSources && wetSources != null) {
			// Apply volume to main
			main = cells.map(fc(v));

			// Branch from wet sources for efx and reverb
			CellList[] branch = wetSources.branch(
					enableEfxFilters ?
							fc(i -> v.apply(i).andThen(wetFilter.valueAt(channelIndex.applyAsInt(i), 0))) :
							fc(v),
					fc(reverbFactor));

			efx = branch[0];
			reverb = branch[1];
		} else if (!enableEfx) {
			// Fast path: effects disabled -- skip efx and reverb branching.
			// Both efx and reverb are only consumed by createEfx(), which
			// is guarded by enableEfx.  branch() sets source receptors that
			// push to ALL branch destinations every tick, so avoiding
			// unnecessary branches eliminates wasted per-tick operations
			// and reduces the compiled kernel argument count.
			main = cells.map(fc(v));
			efx = null;
			reverb = null;
		} else {
			// Branch from main
			CellList[] branch = cells.branch(
					fc(v),
					enableEfxFilters ?
							fc(i -> v.apply(i).andThen(wetFilter.valueAt(channelIndex.applyAsInt(i), 0))) :
							fc(v),
					fc(reverbFactor));

			main = branch[0];
			efx = branch[1];
			reverb = branch[2];
		}

		if (output.isStemsActive()) {
			main = main.branch(i -> new ReceptorCell<>(Receptor.toPresent(output.getStem(i, audioChannel))),
								i -> new PassThroughCell<>())[1];
		}

		// Sum the main layer
		main = main.sum();

		if (enableEfx) {
			main = createEfx(main, efx, reverbActive ? reverb : null, riser,
					sources.size(), output, audioChannel, channelIndex);
		} else {
			// Deliver main to the output and, when active, the MAIN and WET measures.
			// A destination without a receptor for this stereo channel (a mono master)
			// contributes nothing to the list, so the signal is delivered to the rest.
			main = main.map(i -> new ReceptorCell<>(Receptor.toPresent(
					output.getMaster(audioChannel),
					output.isMeasuresActive() ? output.getMeasure(ChannelInfo.Voicing.MAIN, audioChannel) : null,
					output.isMeasuresActive() ? output.getMeasure(ChannelInfo.Voicing.WET, audioChannel) : null)));
		}

		return main;
	}

	/**
	 * Returns the ring-buffer capacity, in entries, for each delay line built by
	 * {@link #createEfx}.
	 *
	 * <p>The delay gene is bounded to {@link #maxDelaySeconds} (its transform is the exact
	 * inverse of the range encoding set in {@link #initRanges}), and the delay-dynamics scale
	 * advances both buffer cursors together, so the number of live entries stays at
	 * {@code sampleRate * delay} regardless of playback speed. The capacity is therefore the
	 * {@link AdjustableDelayCell} documented floor — twice the maximum delay window — rather than
	 * {@link AcceleratedTimeSeries#defaultSize}, whose ~10M-entry default reserves ~160MB of direct
	 * memory per line and exhausted the direct-buffer budget across sequential scene renders. The
	 * result is clamped to the default so a very long configured delay can never increase it.</p>
	 *
	 * @return the delay-line buffer capacity in entries
	 */
	private int delayBufferSize() {
		long window = (long) Math.ceil(OutputLine.sampleRate * Math.max(0.0, maxDelaySeconds));
		long size = window * 2 + 2;
		return (int) Math.min(AcceleratedTimeSeries.defaultSize, Math.max(1, size));
	}

	/**
	 * Creates the EFX (effects) cell graph that combines main, EFX delay, reverb, and riser cells,
	 * routing the final mix to the output receptors.
	 *
	 * @param main          the summed main cell
	 * @param efx           the wet EFX cell list, or {@code null} if disabled
	 * @param reverb        the reverb cell list, or {@code null} if disabled
	 * @param riser         the riser cell list, or {@code null} if disabled
	 * @param sourceCount   number of original source cells (used for stem routing)
	 * @param output        the multi-channel audio output receptor
	 * @param audioChannel  the stereo channel to route output to
	 * @param channelIndex  mapping from cell index to pattern channel index
	 * @return the fully connected EFX cell graph
	 */
	public CellList createEfx(CellList main, CellList efx, CellList reverb,
							  CellList riser, int sourceCount,
							  MultiChannelAudioOutput output,
							  ChannelInfo.StereoChannel audioChannel,
							  IntUnaryOperator channelIndex) {
		if (enableTransmission) {
			int delayLayers = delay.length();

			IntFunction<Factor<PackedCollection>> df =
					i -> toPolycyclicGene(clock, sampleRate, delayDynamicsSimple, i).valueAt(0);

			int delayBufferSize = delayBufferSize();

			CellList delays = IntStream.range(0, delayLayers)
					.mapToObj(i -> new AdjustableDelayCell(OutputLine.sampleRate,
							delay.valueAt(i, 0).getResultant(c(1.0)),
							df.apply(i).getResultant(c(1.0)),
							delayBufferSize))
					.collect(CellList.collector());

			IntFunction<Gene<PackedCollection>> tg =
					i -> delayGene(delayLayers, toAdjustmentGene(clock, sampleRate, null, wetInSimple, channelIndex.applyAsInt(i)));

			// Route each line to each delay layer
			efx = efx.m(fi(), delays, tg)
					// Feedback grid
					.mself(fi(), transmission, fc(wetOut.valueAt(0)))
					.sum();
		} else {
			efx = efx.sum();
		}


		if (reverb != null) {
			// Combine inputs and apply reverb
			reverb = reverb.sum().map(fc(i -> new DelayNetwork(sampleRate, false)));

			if (enableTransmission) {
				// Combine reverb with efx
				efx = cells(efx, reverb).sum();
			} else {
				// There are no other fx
				efx = reverb;
			}
		}

		if (disableClean) {
			List<Receptor<PackedCollection>> measures = output.getMeasures(audioChannel);

			List<Receptor<PackedCollection>> r = new ArrayList<>(measures.size() + 1);
			r.add(output.getMaster(audioChannel));
			r.addAll(measures);

			efx.get(0).setReceptor(Receptor.toPresent(r.stream()));
			return efx;
		}

		List<Receptor<PackedCollection>> efxReceptors = new ArrayList<>();
		efxReceptors.add(main.get(0));
		if (output.isMeasuresActive()) {
			efxReceptors.add(output.getMeasure(ChannelInfo.Voicing.WET, audioChannel));
		}
		if (output.isStemsActive()) {
			efxReceptors.add(output.getStem(sourceCount, audioChannel));
		}

		efx.get(0).setReceptor(Receptor.toPresent(efxReceptors.stream()));

		if (enableMasterFilterDown) {
			// Apply dynamic low pass filter
			main = main.map(fc(i -> {
				Factor<PackedCollection> f = toAdjustmentGene(clock, sampleRate,
						p(mainFilterDownAdjustmentScale), mainFilterDownSimple,
						channelIndex.applyAsInt(i)).valueAt(0);
				return lp(scalar(20000).multiply(f.getResultant(c(1.0))), scalar(FixedFilterChromosome.defaultResonance));
			}));
		}

		// TODO  Riser should actually feed into effects, if they are active
		if (enableRiser) {
			main = cells(main, riser).sum();
		}

		if (masterBusGain != 1.0) {
			// Apply master headroom and a hard limiter right before main is
			// wrapped in its receptor cell. The pre-gain signal can spike to
			// extreme values (EFX feedback runaway can push peaks well past
			// 1e5 in normalised units), so a pure ScaleFactor can't make the
			// audio fit in [-1, 1] without making the body inaudibly quiet.
			// We scale by masterBusGain for typical content level, then clip
			// transients into [-1, 1] before they reach the int16 WAV writer.
			final double gain = masterBusGain;
			main = main.map(fc(i ->
					(Factor<PackedCollection>) in ->
							bound(multiply(in, c(gain)), -1.0, 1.0)));
		}

		// Deliver main to the output and, when active, measure #1
		main = main.map(i -> new ReceptorCell<>(Receptor.toPresent(
				output.getMaster(audioChannel),
				output.isMeasuresActive() ? output.getMeasure(ChannelInfo.Voicing.MAIN, audioChannel) : null)));

		return cells(main, efx);
	}

	/**
	 * Destroys the assembled cell graphs and the pan collection tracked as dependencies, then
	 * releases the {@link Owned} adjustment scale collections. The cells read the scales, so
	 * they are destroyed first. The dependency list is emptied rather than discarded.
	 *
	 * <p>Each release is independent, so they are aggregated with
	 * {@link Try#runAll(Iterable, Runnable...)}: a dependency that fails to destroy does not
	 * skip the remaining dependencies or the owned scales, and the first failure is rethrown
	 * once everything has been attempted.</p>
	 */
	@Override
	public void destroy() {
		List<Runnable> releases = new ArrayList<>();
		for (Destroyable dependency : dependencies) {
			releases.add(dependency::destroy);
		}

		Try.runAll(releases, dependencies::clear, Destroyable.super::destroy);
	}

	/**
	 * This method wraps the specified {@link Factor} to prevent it from
	 * being detected as Temporal by {@link org.almostrealism.graph.FilteredCell}s
	 * that would proceed to invoke the {@link org.almostrealism.time.Temporal#tick()} operation.
	 * This is not a good solution, and this process needs to be reworked, so
	 * it is clear who bears the responsibility for invoking {@link org.almostrealism.time.Temporal#tick()}
	 * and it doesn't get invoked multiple times.
	 */
	private TemporalFactor<PackedCollection> factor(Factor<PackedCollection> f) {
		return v -> f.getResultant(v);
	}

	/**
	 * Create a {@link Gene} for routing delays.
	 * The current implementation delivers audio to
	 * the first delay based on the wet level, and
	 * delivers nothing to the others.
	 */
	private Gene<PackedCollection> delayGene(int delays, Gene<PackedCollection> wet) {
		Factor<PackedCollection>[] gene = new Factor[delays];

		if (enableWetInAdjustment) {
			gene[0] = factor(wet.valueAt(0));
		} else {
			gene[0] = p -> c(0.2).multiply(p);
		}

		IntStream.range(1, delays).forEach(i -> gene[i] = (p -> c(0.0)));
		return g(gene);
	}

	/**
	 * Mixdown configuration holding the gene range bounds for all parameter chromosomes,
	 * including volume, filters, delay, reverb, and wet-in settings.
	 */
	public static class Configuration implements OptimizeFactorFeatures {
		/** Functions providing the minimum and maximum choice factor for each channel. */
		public IntToDoubleFunction minChoice, maxChoice;

		/** Scalar minimum and maximum bounds for the choice factor. */
		public double minChoiceValue, maxChoiceValue;

		/** Minimum and maximum duration (in seconds) of the repeat speed-up ramp. */
		public double repeatSpeedUpDurationMin, repeatSpeedUpDurationMax;

		/** Per-channel minimum and maximum functions for the X automation axis. */
		public IntToDoubleFunction minX, maxX;

		/** Per-channel minimum and maximum functions for the Y automation axis. */
		public IntToDoubleFunction minY, maxY;

		/** Per-channel minimum and maximum functions for the Z automation axis. */
		public IntToDoubleFunction minZ, maxZ;

		/** Scalar minimum and maximum bounds for the X automation axis. */
		public double minXValue, maxXValue;

		/** Scalar minimum and maximum bounds for the Y automation axis. */
		public double minYValue, maxYValue;

		/** Scalar minimum and maximum bounds for the Z automation axis. */
		public double minZValue, maxZValue;

		/** Per-channel minimum and maximum volume functions. */
		public IntToDoubleFunction minVolume, maxVolume;

		/** Scalar minimum and maximum bounds for the volume initial value. */
		public double minVolumeValue, maxVolumeValue;

		/** Minimum and maximum period durations for the periodic volume envelope. */
		public double periodicVolumeDurationMin, periodicVolumeDurationMax;

		/** Minimum and maximum durations for the overall volume polynomial envelope. */
		public double overallVolumeDurationMin, overallVolumeDurationMax;

		/** Minimum and maximum exponents for the overall volume polynomial envelope. */
		public double overallVolumeExponentMin, overallVolumeExponentMax;

		/** Minimum and maximum time offsets for the overall volume envelope. */
		public double overallVolumeOffsetMin, overallVolumeOffsetMax;

		/** Minimum and maximum period durations for the periodic main filter-up envelope. */
		public double periodicFilterUpDurationMin, periodicFilterUpDurationMax;

		/** Minimum and maximum durations for the overall main filter-up polynomial envelope. */
		public double overallFilterUpDurationMin, overallFilterUpDurationMax;

		/** Minimum and maximum exponents for the overall main filter-up polynomial envelope. */
		public double overallFilterUpExponentMin, overallFilterUpExponentMax;

		/** Minimum and maximum time offsets for the overall main filter-up envelope. */
		public double overallFilterUpOffsetMin, overallFilterUpOffsetMax;

		/** Minimum and maximum transmission (send) levels in the delay network. */
		public double minTransmission, maxTransmission;

		/** Minimum and maximum delay times in seconds. */
		public double minDelay, maxDelay;

		/** Minimum and maximum durations of the periodic speed-up envelope. */
		public double periodicSpeedUpDurationMin, periodicSpeedUpDurationMax;

		/** Minimum and maximum speed-up percentage for the periodic speed-up envelope. */
		public double periodicSpeedUpPercentageMin, periodicSpeedUpPercentageMax;

		/** Minimum and maximum durations of the periodic slow-down envelope. */
		public double periodicSlowDownDurationMin, periodicSlowDownDurationMax;

		/** Minimum and maximum slow-down percentage for the periodic slow-down envelope. */
		public double periodicSlowDownPercentageMin, periodicSlowDownPercentageMax;

		/** Minimum and maximum durations for the overall polynomial speed-up envelope. */
		public double overallSpeedUpDurationMin, overallSpeedUpDurationMax;

		/** Minimum and maximum exponents for the overall polynomial speed-up envelope. */
		public double overallSpeedUpExponentMin, overallSpeedUpExponentMax;

		/** Minimum and maximum period durations for the periodic wet-in envelope. */
		public double periodicWetInDurationMin, periodicWetInDurationMax;

		/** Minimum and maximum durations for the overall wet-in polynomial envelope. */
		public double overallWetInDurationMin, overallWetInDurationMax;

		/** Minimum and maximum exponents for the overall wet-in polynomial envelope. */
		public double overallWetInExponentMin, overallWetInExponentMax;

		/** Minimum and maximum time offsets for the overall wet-in envelope. */
		public double overallWetInOffsetMin, overallWetInOffsetMax;

		/** Minimum and maximum wet-out send levels per delay layer. */
		public double minWetOut, maxWetOut;

		/** Minimum and maximum high-pass filter cutoff frequency (Hz). */
		public double minHighPass, maxHighPass;

		/** Minimum and maximum low-pass filter cutoff frequency (Hz). */
		public double minLowPass, maxLowPass;

		/** Minimum and maximum period durations for the periodic master filter-down envelope. */
		public double periodicMasterFilterDownDurationMin, periodicMasterFilterDownDurationMax;

		/** Minimum and maximum durations for the overall master filter-down polynomial envelope. */
		public double overallMasterFilterDownDurationMin, overallMasterFilterDownDurationMax;

		/** Minimum and maximum exponents for the overall master filter-down polynomial envelope. */
		public double overallMasterFilterDownExponentMin, overallMasterFilterDownExponentMax;

		/** Minimum and maximum time offsets for the overall master filter-down envelope. */
		public double overallMasterFilterDownOffsetMin, overallMasterFilterDownOffsetMax;

		/** Available offset values (in seconds) for time-offset gene choices. */
		public double[] offsetChoices;

		/** Available repeat count values for repeat-count gene choices. */
		public double[] repeatChoices;

		/** Creates a configuration with default scale factor of 1. */
		public Configuration() { this(1); }

		/**
		 * Creates a configuration with all parameter bounds scaled by the given factor.
		 *
		 * @param scale the scale factor applied to volume bounds
		 */
		public Configuration(int scale) {
			double offset = 30;
			double duration = 0;

			minChoiceValue = 0.0;
			maxChoiceValue = 1.0;
			repeatSpeedUpDurationMin = 5.0;
			repeatSpeedUpDurationMax = 60.0;

			minVolumeValue = 2.0 / scale;
			maxVolumeValue = 2.0 / scale;
			periodicVolumeDurationMin = 0.5;
			periodicVolumeDurationMax = 180;
//			overallVolumeDurationMin = 60;
//			overallVolumeDurationMax = 240;
			overallVolumeDurationMin = duration + 5.0;
			overallVolumeDurationMax = duration + 30.0;
			overallVolumeExponentMin = 1;
			overallVolumeExponentMax = 1;
			overallVolumeOffsetMin = offset + 25.0;
			overallVolumeOffsetMax = offset + 45.0;

			periodicFilterUpDurationMin = 0.5;
			periodicFilterUpDurationMax = 180;
			overallFilterUpDurationMin = duration + 90.0;
			overallFilterUpDurationMax = duration + 360.0;
			overallFilterUpExponentMin = 0.5;
			overallFilterUpExponentMax = 3.5;
			overallFilterUpOffsetMin = offset + 15.0;
			overallFilterUpOffsetMax = offset + 45.0;

			minTransmission = 0.3;
			maxTransmission = 0.6;
			minDelay = 4.0;
			maxDelay = 20.0;

			periodicSpeedUpDurationMin = 20.0;
			periodicSpeedUpDurationMax = 180.0;
			periodicSpeedUpPercentageMin = 0.0;
			periodicSpeedUpPercentageMax = 2.0;

			periodicSlowDownDurationMin = 20.0;
			periodicSlowDownDurationMax = 180.0;
			periodicSlowDownPercentageMin = 0.0;
			periodicSlowDownPercentageMax = 0.9;

			overallSpeedUpDurationMin = 10.0;
			overallSpeedUpDurationMax = 60.0;
			overallSpeedUpExponentMin = 1;
			overallSpeedUpExponentMax = 1;

			periodicWetInDurationMin = 0.5;
			periodicWetInDurationMax = 180;
			overallWetInDurationMin = duration + 5.0;
			overallWetInDurationMax = duration + 50.0;
			overallWetInExponentMin = 0.5;
			overallWetInExponentMax = 2.5;
			overallWetInOffsetMin = offset;
			overallWetInOffsetMax = offset + 40;

			minWetOut = 0.5;
			maxWetOut = 1.4;
			minHighPass = 0.0;
			maxHighPass = 5000.0;
			minLowPass = 15000.0;
			maxLowPass = 20000.0;

			periodicMasterFilterDownDurationMin = 0.5;
			periodicMasterFilterDownDurationMax = 90;
			overallMasterFilterDownDurationMin = duration + 30;
			overallMasterFilterDownDurationMax = duration + 120;
			overallMasterFilterDownExponentMin = 0.5;
			overallMasterFilterDownExponentMax = 3.5;
			overallMasterFilterDownOffsetMin = offset;
			overallMasterFilterDownOffsetMax = offset + 30;

			offsetChoices = IntStream.range(0, 7)
					.mapToDouble(i -> Math.pow(2, -i))
					.toArray();
			offsetChoices[0] = 0.0;

			repeatChoices = IntStream.range(0, 9)
					.map(i -> i - 2)
					.mapToDouble(i -> Math.pow(2, i))
					.toArray();

			repeatChoices = new double[] { 16 };


			minChoice = i -> minChoiceValue;
			maxChoice = i -> maxChoiceValue;
			minX = i -> minXValue;
			maxX = i -> maxXValue;
			minY = i -> minYValue;
			maxY = i -> maxYValue;
			minZ = i -> minZValue;
			maxZ = i -> maxZValue;
			minVolume = i -> minVolumeValue;
			maxVolume = i -> maxVolumeValue;
		}
	}
}
