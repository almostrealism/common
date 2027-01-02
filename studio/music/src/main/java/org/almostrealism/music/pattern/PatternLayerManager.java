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

package org.almostrealism.music.pattern;

import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.profile.OperationWithInfo;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.music.arrange.AudioSceneContext;
import org.almostrealism.music.arrange.ChannelSection;
import org.almostrealism.music.data.ChannelInfo;
import org.almostrealism.music.data.ParameterFunction;
import org.almostrealism.music.data.ParameterSet;
import org.almostrealism.music.midi.MidiNoteEvent;
import org.almostrealism.music.notes.NoteAudioChoice;
import org.almostrealism.music.notes.NoteAudioContext;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.heredity.Chromosome;
import org.almostrealism.heredity.Gene;
import org.almostrealism.heredity.HeredityFeatures;
import org.almostrealism.heredity.ProjectedChromosome;
import org.almostrealism.audio.filter.MultiOrderFilterEnvelopeProcessor;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.io.SystemUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleUnaryOperator;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Manages a single pattern with hierarchical layer structure.
 *
 * <p>{@code PatternLayerManager} handles the creation and rendering of a multi-layer
 * musical pattern. Each pattern can have up to 32 layers that build upon each other,
 * with each successive layer operating at half the granularity of the previous.</p>
 *
 * <h2>Layer Hierarchy</h2>
 *
 * <p>Patterns are built as a tree of layers:</p>
 * <pre>
 * Layer 0 (Root)  - scale = 1.0 (whole measures)
 *     |
 *     +-- Layer 1 - scale = 0.5 (half measures)
 *         |
 *         +-- Layer 2 - scale = 0.25 (quarter measures)
 *             |
 *             +-- Layer 3 - scale = 0.125 (eighth measures)
 *                 ...
 * </pre>
 *
 * <p>Each layer contains {@link PatternElement}s that define musical events at
 * specific positions within the pattern duration.</p>
 *
 * <h2>Melodic vs. Percussive Modes</h2>
 *
 * <p>Patterns operate in one of two modes:</p>
 * <ul>
 *   <li><strong>Percussive:</strong> Uses percussive note choices, no scale traversal</li>
 *   <li><strong>Melodic:</strong> Uses melodic note choices with scale traversal</li>
 * </ul>
 *
 * <h2>Scale Traversal</h2>
 *
 * <p>Melodic patterns use a {@link ScaleTraversalStrategy} to navigate through scales:</p>
 * <ul>
 *   <li>{@code CHORD} - Stays on chord tones</li>
 *   <li>{@code SEQUENCE} - Follows sequential scale patterns</li>
 * </ul>
 *
 * <h2>Pattern Rendering</h2>
 *
 * <p>The {@link #sum} method renders all pattern elements to the destination buffer.
 * For each pattern repetition within the arrangement:</p>
 * <ol>
 *   <li>Check section activity (skip if section inactive)</li>
 *   <li>Get all elements by note choice</li>
 *   <li>Render each element's audio to the destination</li>
 * </ol>
 *
 * <h2>Genetic Algorithm Integration</h2>
 *
 * <p>Pattern parameters are controlled by chromosomes:</p>
 * <ul>
 *   <li>{@code layerChoiceChromosome} - Controls note selection per layer</li>
 *   <li>{@code envelopeAutomationChromosome} - Controls automation per layer</li>
 * </ul>
 *
 * <h2>Real-Time Considerations</h2>
 *
 * <p>The {@link #sum} method accepts {@code startFrame} and {@code frameCount}
 * parameters and renders only the pattern repetitions that overlap the requested
 * frame window, so it serves both offline and real-time (per-buffer) rendering.</p>
 *
 * @see PatternSystemManager
 * @see PatternLayer
 * @see PatternElement
 * @see PatternFeatures
 *
 * @author Michael Murray
 */
public class PatternLayerManager implements PatternFeatures, HeredityFeatures, Destroyable {
	/** Number of genes in the envelope automation chromosome per layer. */
	public static int AUTOMATION_GENE_LENGTH = 6;
	/** Maximum number of layers supported per pattern. */
	public static int MAX_LAYERS = 32;

	/** Whether warning log messages are enabled. */
	public static boolean enableWarnings = SystemUtils.isEnabled("AR_PATTERN_WARNINGS").orElse(false);
	/** Whether verbose log messages are enabled. */
	public static boolean enableLogging = SystemUtils.isEnabled("AR_PATTERN_LOGGING").orElse(false);

	/**
	 * Batched pattern rendering feature flag (on by default; set
	 * {@code AR_PATTERN_BATCHED=disabled} to force the per-note path). When enabled,
	 * {@link PatternFeatures#render} dispatches batchable (melodic-SSS) notes through the
	 * {@link BatchedPatternLayerRenderer} bucket cache instead of the legacy per-note path;
	 * non-batchable note shapes fall back to per-note automatically. See
	 * {@link BatchedPatternLayerRenderer} javadoc for the dispatch model.
	 */
	public static boolean enableBatched = SystemUtils.isEnabled("AR_PATTERN_BATCHED").orElse(true);

	/** The audio channel index for this pattern. */
	private int channel;
	/** The duration of this pattern in measures. */
	private double duration;
	/** The current layer scale (updated during layer generation). */
	private double scale;

	/** Whether this pattern is melodic (true) or percussive (false). */
	private boolean melodic;
	/** The depth of scale traversal for melodic patterns. */
	private int scaleTraversalDepth;
	/** The minimum layer scale in measures. */
	private double minLayerScale;
	/** The scale traversal strategy (CHORD or SEQUENCE). */
	private ScaleTraversalStrategy scaleTraversalStrategy;

	/** Adjustment factor applied to seed bias based on active layer count. */
	private double seedBiasAdjustment;

	/** Supplier of percussive note audio choices. */
	private final Supplier<List<NoteAudioChoice>> percChoices;
	/** Supplier of melodic note audio choices. */
	private final Supplier<List<NoteAudioChoice>> melodicChoices;
	/** Chromosome controlling note selection per layer. */
	private Chromosome<PackedCollection> layerChoiceChromosome;
	/** Chromosome controlling envelope automation per layer. */
	private Chromosome<PackedCollection> envelopeAutomationChromosome;

	/**
	 * Compiled evaluables that gather the automation gene values for each layer
	 * depth. The gather is a concat over gene factor producers, which do not
	 * support signature-based instruction reuse, so without this cache every
	 * {@link #layer(ParameterSet)} call would compile a fresh kernel.
	 */
	private final Map<Integer, Evaluable<PackedCollection>> automationParamEvaluables = new HashMap<>();

	/** Parameter function used to select which note choice to use. */
	private ParameterFunction noteSelection;
	/** Position function used to determine section activity. */
	private ParameterizedPositionFunction activeSelection;
	/** Factory used to generate pattern elements. */
	private PatternElementFactory elementFactory;

	/** The root pattern layers forming the first level of the hierarchy. */
	private final List<PatternLayer> roots;
	/** The parameter sets for each active layer. */
	private final List<ParameterSet> layerParams;
	/** The current number of active layers. */
	private int layerCount;

	/** Map from channel info to destination buffer for each channel. */
	private Map<ChannelInfo, PackedCollection> destination;
	/** Cache for note audio across buffer ticks. */
	private final NoteAudioCache noteAudioCache = new NoteAudioCache();

	/**
	 * Manager-owned automation parameter collections, one allocated per {@link #layer}
	 * call and shared by that layer's elements. They back native memory, so each is
	 * released on every path that detaches the layer that referenced it:
	 * {@link #removeLayer()} frees the layer's own collection, {@link #clear()} frees the
	 * whole generation (so a {@link #refresh()} does not leak the prior one),
	 * {@link #setExplicitElements} frees any genome-generated collections before
	 * installing external content, and {@link #destroy()} frees whatever remains.
	 * Externally supplied elements installed by {@link #setExplicitElements} never carry
	 * a manager-allocated collection, so they are not tracked here and are left untouched.
	 */
	private final List<PackedCollection> automationParameterData = new ArrayList<>();

	/**
	 * Serializes rendering against structural mutation and cache release.
	 *
	 * <p>{@link #sum} operations may run on render-ahead producer threads while the
	 * owning thread assigns a new genome (which {@link #refresh() refreshes} the layer
	 * hierarchy), detaches layers, or tears the manager down. Those paths release the
	 * {@link #noteAudioCache}, the automation parameter collections and the batched
	 * renderer's gather cache, which are plain (non-thread-safe) structures whose entries
	 * a concurrent render may be reading. Holding this lock around the render body and
	 * around every release/mutation path means a release waits for an in-flight render to
	 * finish, and a render never observes a half-cleared cache, destroyed note audio, or a
	 * partially rebuilt hierarchy.</p>
	 */
	private final Object renderLock = new Object();

	/**
	 * Set by {@link #destroy()} once the manager's caches, automation data and batched
	 * renderer have been released, and read by {@link #sum} before it renders. Both
	 * guard it with {@link #renderLock}, so a render that acquires the lock after a
	 * teardown observes it and refuses to run against released memory rather than
	 * dereferencing it.
	 *
	 * <p>This closes the one window the {@link PatternSystemManager#sum} generation
	 * guard leaves open: a render-ahead tick can pass that guard and only then have the
	 * owning thread call {@link PatternSystemManager#clear()}, which destroys this
	 * manager before the tick reaches {@link #sum}. The flag makes {@link #sum} throw
	 * {@link IllegalStateException} in that case, matching the stale-operation contract
	 * of {@link PatternSystemManager#sum}.</p>
	 */
	private boolean destroyed;

	/**
	 * Returns this manager's note-audio cache. Package-private: it exposes the cache
	 * so tests in this package can verify that {@link #destroy()} releases it, without
	 * widening the public surface.
	 *
	 * @return the note-audio cache
	 */
	NoteAudioCache getNoteAudioCache() {
		return noteAudioCache;
	}

	/**
	 * Returns the manager-owned automation parameter collections tracked for release.
	 * Package-private: it exposes the tracking list so tests in this package can verify
	 * that {@link #clear()} and {@link #destroy()} release the collections, without
	 * widening the public surface.
	 *
	 * @return the tracked automation parameter collections
	 */
	List<PackedCollection> getAutomationParameterData() {
		return automationParameterData;
	}

	/**
	 * The initial value of {@link #cachePersistent} for every new manager, taken from the
	 * {@code AR_PATTERN_CACHE_PERSIST} system property at class load. Owners that know
	 * their render loops a fixed arrangement enable persistence on their own managers
	 * through {@link #setCachePersistent(boolean)} (normally via
	 * {@link PatternSystemManager#setNoteCachePersistent(boolean)}) rather than relying
	 * on this process-wide default.
	 */
	private static final boolean defaultCachePersistent =
			Boolean.getBoolean("AR_PATTERN_CACHE_PERSIST");

	/**
	 * When {@code true}, {@link #noteAudioCache} is never cleared or evicted in
	 * {@link #sum}, so a continuously looped arrangement reuses the same rendered
	 * note audio across passes instead of re-evaluating it on every pass. Memory is
	 * then bounded by the arrangement length rather than the
	 * current playback window. An arrangement switch must still be announced with
	 * {@link #invalidateCaches()}, which discards persisted audio on the next render.
	 */
	private volatile boolean cachePersistent = defaultCachePersistent;

	/**
	 * Global cache-invalidation epoch. {@link #invalidateCaches()} increments it to
	 * force every {@link PatternLayerManager} to discard its {@link #noteAudioCache}
	 * on the next {@link #sum} — required when the arrangement changes (a new genome
	 * is assigned) so persistent caches do not serve audio rendered for the previous
	 * arrangement.
	 */
	private static final AtomicInteger cacheEpoch = new AtomicInteger();

	/** The {@link #cacheEpoch} value this instance last reconciled with. */
	private int observedCacheEpoch = cacheEpoch.get();

	/**
	 * Invalidates all pattern note-audio caches at the next render. Call this after
	 * assigning a new genome / switching arrangements so that cached note audio from
	 * the previous arrangement is discarded rather than reused. The choices' own source
	 * edits ({@link org.almostrealism.music.notes.NoteAudioChoice#addSource},
	 * {@link org.almostrealism.music.notes.NoteAudioChoice#replaceSource},
	 * {@link org.almostrealism.music.notes.NoteAudioChoice#removeSources},
	 * {@link org.almostrealism.music.notes.FileNoteSource#setRoot},
	 * {@link org.almostrealism.music.notes.FileNoteSource#setSource},
	 * {@link org.almostrealism.music.notes.TreeNoteSource#refresh} and that source's tree,
	 * root, tempo, split, playback direction and synthesizer settings,
	 * {@link PatternSystemManager#addChoice} and
	 * {@link PatternSystemManager#removeChoice}) call it themselves, since the cache is
	 * keyed by pattern elements, which do not change when the sources they resolve to do.
	 */
	public static void invalidateCaches() {
		cacheEpoch.incrementAndGet();
	}

	/**
	 * Returns whether this manager keeps its rendered note audio across render passes
	 * (see {@link #setCachePersistent(boolean)}).
	 *
	 * @return {@code true} if the note-audio cache persists across passes
	 */
	public boolean isCachePersistent() {
		return cachePersistent;
	}

	/**
	 * Sets whether this manager keeps its rendered note audio across render passes.
	 *
	 * <p>When enabled, {@link #sum} neither clears the note-audio cache at frame 0 nor
	 * evicts entries behind the playback position, and does not release it when a pass
	 * reaches the arrangement end: a render that loops one arrangement evaluates each
	 * note once and reuses the audio on every later pass. This is an optional optimization
	 * for a sustained render of a fixed arrangement; without it every pass re-evaluates
	 * the note audio, which costs time but renders the same result.
	 * A caller that changes the arrangement must call {@link #invalidateCaches()}; the
	 * next render then discards the persisted audio regardless of this setting.</p>
	 *
	 * <p>When disabled (the default unless {@code AR_PATTERN_CACHE_PERSIST} is set), the
	 * cache only holds the current playback window.</p>
	 *
	 * @param cachePersistent {@code true} to keep note audio across render passes
	 */
	public void setCachePersistent(boolean cachePersistent) {
		this.cachePersistent = cachePersistent;
	}

	/**
	 * Returns the current note-audio cache epoch, bumped by {@link #invalidateCaches()} on
	 * genome/arrangement swap. Consumers that memoize genome-dependent derived data (the
	 * batched renderer's melodic gathered note destinations) include it so a swap discards
	 * stale entries.
	 *
	 * @return the current cache epoch
	 */
	static int currentCacheEpoch() {
		return cacheEpoch.get();
	}

	/**
	 * Releases the native memory held by this manager's {@link #noteAudioCache}.
	 *
	 * <p>Each cached entry is a standalone copy owned by the cache (see
	 * {@link NoteAudioCache}), so without an explicit release they are reclaimed
	 * only once the manager becomes unreachable and the reference queue runs. When
	 * many scenes are built and discarded in sequence (for example the repeated
	 * render attempts a render-until-audible search performs), deferring that
	 * reclamation lets the retained note audio accumulate across attempts. Clearing
	 * the cache on teardown frees it deterministically instead.</p>
	 *
	 * <p>The note-audio cache, the automation parameter collections, and the batched
	 * renderer are independent resources, so they are released through
	 * {@link Try#runAll(Iterable)}: a failure freeing one (for example a
	 * cache entry whose {@code destroy()} throws) does not strand the others, and the
	 * first failure is rethrown with any later ones attached as suppressed.</p>
	 *
	 * <p>The release holds {@link #renderLock}, so it waits for a {@link #sum} running on a
	 * render-ahead thread to finish, and marks the manager destroyed before the lock is
	 * released (even when a release fails), so a render that starts afterwards refuses to
	 * run.</p>
	 */
	@Override
	public void destroy() {
		Destroyable.super.destroy();

		synchronized (renderLock) {
			destroyed = true;

			BatchedPatternLayerRenderer renderer = batchedLayerRenderer;
			Try.runAll(List.of(
					noteAudioCache::clear,
					this::releaseAutomationParameterData,
					() -> {
						if (renderer != null) {
							renderer.destroy();
						}
					}));
		}
	}

	/**
	 * Destroys the manager-owned automation parameter collections tracked in
	 * {@link #automationParameterData} and empties the tracking list. Each collection is
	 * allocated by {@link #layer} and shared only by the elements of the layer that
	 * created it, so once those layers are removed nothing else references it and it can
	 * be freed. Idempotent: a repeated call finds an empty list.
	 */
	private void releaseAutomationParameterData() {
		automationParameterData.forEach(PackedCollection::destroy);
		automationParameterData.clear();
	}

	/**
	 * Per-pattern batched dispatch site. Lazily constructed on first access from
	 * {@link #getBatchedLayerRenderer()} so the bucket cache only materialises
	 * when {@link #enableBatched} routes through it.
	 */
	private volatile BatchedPatternLayerRenderer batchedLayerRenderer;

	/**
	 * Creates a {@code PatternLayerManager} from a flat list of choices.
	 *
	 * @param choices    the available note audio choices
	 * @param chromosome the projected chromosome for parameter generation
	 * @param channel    the channel index
	 * @param measures   the pattern duration in measures
	 * @param melodic    whether the pattern is melodic
	 */
	public PatternLayerManager(List<NoteAudioChoice> choices,
							   ProjectedChromosome chromosome,
							   int channel, double measures, boolean melodic) {
		this(NoteAudioChoice.choices(choices, false), NoteAudioChoice.choices(choices, true),
				chromosome, channel, measures, melodic);
	}

	/**
	 * Creates a {@code PatternLayerManager} with separate suppliers for percussive and melodic choices.
	 *
	 * @param percChoices    supplier of percussive note audio choices
	 * @param melodicChoices supplier of melodic note audio choices
	 * @param chromosome     the projected chromosome for parameter generation
	 * @param channel        the channel index
	 * @param measures       the pattern duration in measures
	 * @param melodic        whether the pattern is melodic
	 */
	public PatternLayerManager(Supplier<List<NoteAudioChoice>> percChoices,
							   Supplier<List<NoteAudioChoice>> melodicChoices,
							   ProjectedChromosome chromosome,
							   int channel, double measures, boolean melodic) {
		this.channel = channel;
		this.duration = measures;
		this.scale = 1.0;
		this.scaleTraversalStrategy = ScaleTraversalStrategy.CHORD;
		this.scaleTraversalDepth = 1;
		this.minLayerScale = 0.0625;
		this.seedBiasAdjustment = 1.0;
		setMelodic(melodic);

		this.percChoices = percChoices;
		this.melodicChoices = melodicChoices;
		this.roots = new ArrayList<>();
		this.layerParams = new ArrayList<>();
		init(chromosome);
	}

	/**
	 * Initializes the chromosomes and element factory from the given projected chromosome.
	 *
	 * @param chromosome the projected chromosome
	 */
	public void init(ProjectedChromosome chromosome) {
		noteSelection = ParameterFunction.random();
		activeSelection = ParameterizedPositionFunction.random();
		elementFactory = new PatternElementFactory();

		layerChoiceChromosome = chromosome(IntStream.range(0, MAX_LAYERS)
				.mapToObj(i -> chromosome.addGene(3))
				.collect(Collectors.toList()));
		envelopeAutomationChromosome = chromosome(IntStream.range(0, MAX_LAYERS)
				.mapToObj(i -> chromosome.addGene(AUTOMATION_GENE_LENGTH))
				.collect(Collectors.toList()));
		automationParamEvaluables.clear();
	}

	/** Returns the destination buffer map, keyed by channel info. */
	public Map<ChannelInfo, PackedCollection> getDestination() { return destination; }

	/**
	 * Returns the per-pattern {@link BatchedPatternLayerRenderer}, lazily
	 * constructing it on first call. Used by {@link PatternFeatures#render} to
	 * route through the batched dispatch when {@link #enableBatched} is set.
	 *
	 * <p>The renderer is constructed with the FIR order from
	 * {@link MultiOrderFilterEnvelopeProcessor#filterOrder} and the sample rate from
	 * {@link OutputLine#sampleRate} (the user-configured rate set at application
	 * startup). Per-note source and row lengths are sized per dispatch to the render
	 * window and the notes present. The per-pattern instance owns its kernel cache so
	 * compiled batched kernels are shared across ticks of the same shape.</p>
	 *
	 * @return the per-pattern batched renderer
	 */
	@Override
	public BatchedPatternLayerRenderer getBatchedLayerRenderer() {
		BatchedPatternLayerRenderer renderer = batchedLayerRenderer;
		if (renderer == null) {
			synchronized (this) {
				renderer = batchedLayerRenderer;
				if (renderer == null) {
					renderer = new BatchedPatternLayerRenderer(
							OutputLine.sampleRate, MultiOrderFilterEnvelopeProcessor.filterOrder);
					batchedLayerRenderer = renderer;
				}
			}
		}
		return renderer;
	}

	/**
	 * Updates the destination buffer map from the given audio scene context.
	 *
	 * @param context the audio scene context containing channels and destination buffer
	 */
	public void updateDestination(AudioSceneContext context) {
		if (context.getChannels() == null) return;

		if (destination == null) {
			destination = new HashMap<>();
		}

		context.getChannels().forEach(c -> {
			if (c.matches(channel)) {
				destination.put(
						new ChannelInfo(c.getVoicing(), c.getAudioChannel()),
						context.getDestination());
			}
		});
	}

	/** Returns the active note audio choices based on this pattern's melodic mode. */
	public List<NoteAudioChoice> getChoices() {
		return melodic ? melodicChoices.get() : percChoices.get();
	}

	/**
	 * Returns a stream of note audio choices filtered by channel and scale traversal depth.
	 *
	 * @return stream of applicable note audio choices
	 */
	public Stream<NoteAudioChoice> choices() {
		return getChoices().stream()
				.filter(c -> c.getChannels() == null || c.getChannels().contains(channel))
				.filter(c -> scaleTraversalDepth <= c.getMaxScaleTraversalDepth());
	}

	/** Returns the channel index for this pattern. */
	public int getChannel() { return channel; }
	/** Sets the channel index for this pattern. */
	public void setChannel(int channel) { this.channel = channel; }

	/** Sets the pattern duration in measures. */
	public void setDuration(double measures) { duration = measures; }
	/** Returns the pattern duration in measures. */
	public double getDuration() { return duration; }

	/** Returns the scale traversal depth for melodic patterns. */
	public int getScaleTraversalDepth() { return scaleTraversalDepth; }
	/** Sets the scale traversal depth for melodic patterns. */
	public void setScaleTraversalDepth(int scaleTraversalDepth) { this.scaleTraversalDepth = scaleTraversalDepth; }

	/** Returns the minimum layer scale in measures. */
	public double getMinLayerScale() { return minLayerScale; }
	/** Sets the minimum layer scale in measures. */
	public void setMinLayerScale(double minLayerScale) { this.minLayerScale = minLayerScale; }

	/** Sets whether this pattern is melodic. */
	public void setMelodic(boolean melodic) {
		this.melodic = melodic;
	}

	/** Returns whether this pattern is melodic. */
	public boolean isMelodic() { return melodic; }

	/** Returns the scale traversal strategy (CHORD or SEQUENCE). */
	public ScaleTraversalStrategy getScaleTraversalStrategy() {
		return scaleTraversalStrategy;
	}

	/** Sets the scale traversal strategy (CHORD or SEQUENCE). */
	public void setScaleTraversalStrategy(ScaleTraversalStrategy scaleTraversalStrategy) {
		this.scaleTraversalStrategy = scaleTraversalStrategy;
	}

	/** Returns the seed bias adjustment factor. */
	public double getSeedBiasAdjustment() {
		return seedBiasAdjustment;
	}

	/** Sets the seed bias adjustment factor. */
	public void setSeedBiasAdjustment(double seedBiasAdjustment) {
		this.seedBiasAdjustment = seedBiasAdjustment;
	}

	/** Returns the pattern element factory. */
	public PatternElementFactory getElementFactory() {
		return elementFactory;
	}

	/** Sets the pattern element factory. */
	public void setElementFactory(PatternElementFactory elementFactory) {
		this.elementFactory = elementFactory;
	}

	/**
	 * Selects a seed {@link PatternLayerSeeds} for the given parameter set.
	 *
	 * @param params the parameter set
	 * @return the selected seeds, or null if no valid seed choices exist
	 */
	public PatternLayerSeeds getSeeds(ParameterSet params) {
		List<PatternLayerSeeds> options = choices()
				.filter(NoteAudioChoice::isSeed)
				.filter(NoteAudioChoice::hasValidNotes)
				.map(choice -> choice.seeds(params, seedBiasAdjustment))
				.toList();

		if (options.isEmpty()) return null;

		double c = noteSelection.apply(params);
		if (c < 0) c = c + 1.0;
		return options.get((int) (options.size() * c));
	}

	/**
	 * Returns all pattern elements in {@code [start, end)}, grouped by note audio choice.
	 *
	 * @param start inclusive start position in measures
	 * @param end   exclusive end position in measures
	 * @return map from choice to elements within the range, iterated in the order each
	 *         choice is first reached by the layer traversal (stable across JVM runs, unlike
	 *         the identity-hash order of {@link NoteAudioChoice} keys)
	 */
	public Map<NoteAudioChoice, List<PatternElement>> getAllElementsByChoice(double start, double end) {
		Map<NoteAudioChoice, List<PatternElement>> result = new LinkedHashMap<>();
		roots.forEach(l -> l.putAllElementsByChoice(result, start, end));
		return result;
	}

	/**
	 * Returns a flat list of all pattern elements in {@code [start, end)}.
	 *
	 * @param start inclusive start position in measures
	 * @param end   exclusive end position in measures
	 * @return list of elements within the range
	 */
	public List<PatternElement> getAllElements(double start, double end) {
		return roots.stream()
				.map(l -> l.getAllElements(start, end))
				.flatMap(List::stream)
				.collect(Collectors.toList());
	}

	/**
	 * Converts all elements in this pattern's layer hierarchy to MIDI events.
	 *
	 * <p>Iterates over all elements grouped by {@link NoteAudioChoice},
	 * delegating to {@link PatternElement#toMidiEvents} for each element.
	 * Melodic patterns produce pitched MIDI events (instrument 0 by default);
	 * percussive patterns produce drum events (instrument 128).</p>
	 *
	 * @param context the audio scene context for timing and scale resolution
	 * @return list of MIDI note events from all elements, sorted by onset
	 */
	public List<MidiNoteEvent> toMidiEvents(AudioSceneContext context) {
		return toMidiEvents(context, 0.0);
	}

	/**
	 * Converts all elements in this pattern's layer hierarchy to MIDI events,
	 * offset by the given number of measures.
	 *
	 * @param context the audio scene context for timing and scale resolution
	 * @param offset  the pattern offset in measures (for repetitions)
	 * @return list of MIDI note events from all elements, sorted by onset
	 */
	public List<MidiNoteEvent> toMidiEvents(AudioSceneContext context, double offset) {
		int instrument = melodic ? 0 : MidiNoteEvent.DRUM_INSTRUMENT;

		List<MidiNoteEvent> events = getAllElements(0.0, duration).stream()
				.flatMap(element -> element.toMidiEvents(context, melodic, offset, instrument).stream())
				.sorted()
				.collect(Collectors.toList());

		return events;
	}

	/**
	 * Returns a {@link Settings} snapshot of this manager's current configuration.
	 *
	 * @return the current settings
	 */
	public Settings getSettings() {
		Settings settings = new Settings();
		settings.setChannel(channel);
		settings.setDuration(duration);
		settings.setScaleTraversalStrategy(scaleTraversalStrategy);
		settings.setScaleTraversalDepth(scaleTraversalDepth);
		settings.setMinLayerScale(minLayerScale);
		settings.setMelodic(melodic);
		settings.setFactorySelection(noteSelection);
		settings.setActiveSelection(activeSelection);
		settings.setElementFactory(elementFactory);
		settings.setLayerCount(layerCount);
		return settings;
	}

	/**
	 * Applies a {@link Settings} snapshot to this manager.
	 *
	 * @param settings the settings to apply
	 */
	public void setSettings(Settings settings) {
		channel = settings.getChannel();
		duration = settings.getDuration();
		scaleTraversalStrategy = settings.getScaleTraversalStrategy();
		scaleTraversalDepth = settings.getScaleTraversalDepth();
		minLayerScale = settings.getMinLayerScale();
		melodic = settings.isMelodic();

		if (settings.getFactorySelection() != null)
			noteSelection = settings.getFactorySelection();

		if (settings.getActiveSelection() != null)
			activeSelection = settings.getActiveSelection();

		if (settings.getElementFactory() != null)
			elementFactory = settings.getElementFactory();

		setLayerCount(settings.getLayerCount());
	}

	/** Decrements the scale (doubles it), moving to a coarser granularity. */
	protected void decrement() { scale *= 2; }
	/** Increments the scale (halves it), moving to a finer granularity. */
	protected void increment() {
		scale /= 2;
	}

	/** Returns the number of root pattern layers. */
	public int rootCount() { return roots.size(); }

	/**
	 * Returns the maximum depth of the layer hierarchy across all roots.
	 *
	 * @return the layer hierarchy depth, or 0 if there are no roots
	 */
	public int depth() {
		if (rootCount() <= 0) return 0;
		return roots.stream()
				.map(PatternLayer::depth)
				.max(Integer::compareTo).orElse(0);
	}

	/** Returns the current number of active layers. */
	public int getLayerCount() {
		return layerCount;
	}

	/**
	 * Sets the number of active layers, refreshing the pattern if the count changes.
	 *
	 * @param count the new layer count
	 * @throws IllegalArgumentException if count is negative
	 */
	public void setLayerCount(int count) {
		if (count < 0) throw new IllegalArgumentException(count + " is not a valid number of layers");
		if (count == getLayerCount()) return;

		this.layerCount = count;
		refresh();
	}

	/**
	 * Adds a layer using the given gene for parameter extraction.
	 *
	 * @param gene the gene providing layer parameters
	 */
	public void layer(Gene<PackedCollection> gene) {
		layer(ParameterSet.fromGene(gene));
	}

	/**
	 * Adds a layer using the given parameter set.
	 *
	 * <p>The per-layer automation parameter collection is allocated independently
	 * (via {@code new PackedCollection}) rather than through
	 * {@link PackedCollection#factory()}. It is shared by every element of the layer
	 * for the layer's lifetime, so it is long-lived and outlives any render stage.
	 * When a {@link Heap} is active, {@code factory()} would return an alias into the
	 * heap's backing store, which the tracked {@link #releaseAutomationParameterData()}
	 * {@code destroy()} call cannot free (it reports an attempt to destroy an alias).
	 * Standard allocation keeps the deterministic per-layer release effective
	 * regardless of whether a heap is active when the layer is built.</p>
	 *
	 * <p>Holds {@link #renderLock}, like every other mutation of the hierarchy, so a
	 * {@link #sum} running on a render-ahead thread never observes a layer half-attached.
	 * The lock is reentrant, so this nests inside {@link #refresh()}.</p>
	 *
	 * @param params the parameter set for this layer
	 */
	protected void layer(ParameterSet params) {
		synchronized (renderLock) {
			PackedCollection automationParams = new PackedCollection(AUTOMATION_GENE_LENGTH);
			automationParameterData.add(automationParams);
			automationParamEvaluables.computeIfAbsent(depth(), d -> {
				Gene<PackedCollection> automationGene = envelopeAutomationChromosome.valueAt(d);
				return concat(shape(AUTOMATION_GENE_LENGTH),
						IntStream.range(0, AUTOMATION_GENE_LENGTH)
								.mapToObj(i -> automationGene.valueAt(i).getResultant(null))
								.toArray(Producer[]::new)).get();
			}).into(automationParams).evaluate();

			if (rootCount() <= 0) {
				PatternLayerSeeds seeds = getSeeds(params);

				if (seeds != null) {
					seeds.generator(getElementFactory(), 0, duration,
								scaleTraversalStrategy, scaleTraversalDepth, minLayerScale)
							.forEach(roots::add);

					scale = seeds.getScale(duration, minLayerScale);
				}

				if (rootCount() <= 0) {
					roots.add(new PatternLayer());
				}

				roots.forEach(layer -> layer.setAutomationParameters(automationParams));
			} else {
				if (enableLogging) {
					log(roots.size() +
							" roots (scale = " + scale + ", duration = " + duration + ")");
				}

				roots.forEach(layer -> {
					NoteAudioChoice choice = scale >= minLayerScale ? choose(scale, params) : null;
					PatternLayer next;

					if (choice != null) {
						next = choice.apply(getElementFactory(), layer.getAllElements(0, 2 * duration), scale,
									scaleTraversalStrategy, scaleTraversalDepth, params);
						next.trim(2 * duration);
					} else {
						next = new PatternLayer();
					}

					next.setAutomationParameters(automationParams);

					if (enableLogging) {
						log(layer.getAllElements(0, duration).size() +
											" elements --> " + next.getElements().size() + " elements");
					}

					layer.getTail().setChild(next);
				});
			}

			layerParams.add(params);
			increment();
		}
	}

	/**
	 * Removes the most recently added layer from the hierarchy, releasing the
	 * manager-owned automation parameter collection that layer referenced.
	 *
	 * <p>Each {@link #layer} call allocates one collection shared only by the elements
	 * of the layer it creates, and detaching that layer removes the last reference to
	 * it, so it is destroyed here rather than left tracked until teardown. The release
	 * keeps {@link #automationParameterData} aligned with the active layers across
	 * every detachment path, not only {@link #clear()} and {@link #destroy()}.</p>
	 *
	 * <p>Detaching a layer also drops the {@link PatternElement} instances that the
	 * render caches are keyed by, so {@link #releaseRenderCaches()} is invoked here as
	 * well. Without it a direct {@code removeLayer()} after rendering would strand the
	 * melodic gather's offset arguments (and, under persistent caching, the note audio)
	 * until an epoch advance or teardown, unlike {@link #clear()} and
	 * {@link #setExplicitElements}.</p>
	 *
	 * <p>The render-cache release runs first, before any layer state is mutated and before
	 * the automation collection is destroyed, so a failure there leaves the layer hierarchy
	 * consistent with {@link #layerParams} and still referencing live automation data rather
	 * than freed memory.</p>
	 *
	 * <p>Holds {@link #renderLock}, so the detachment waits for a {@link #sum} running on a
	 * render-ahead thread instead of freeing state that render is still reading.</p>
	 */
	public void removeLayer() {
		synchronized (renderLock) {
			releaseRenderCaches();
			layerParams.remove(layerParams.size() - 1);
			decrement();
			releaseLastAutomationParameterData();

			if (depth() <= 0) return;
			if (depth() <= 1) {
				roots.clear();
				return;
			}

			roots.forEach(layer -> layer.getLastParent().setChild(null));
		}
	}

	/**
	 * Destroys and removes the most recently tracked automation parameter collection,
	 * if any. The deepest layer's collection is the last appended, so a
	 * {@link #removeLayer()} releases exactly the collection that layer referenced.
	 * Guarded against an empty list so a detachment with no tracked collection (for
	 * example after {@link #setExplicitElements}) is a no-op rather than a fault.
	 */
	private void releaseLastAutomationParameterData() {
		if (automationParameterData.isEmpty()) return;
		automationParameterData.remove(automationParameterData.size() - 1).destroy();
	}

	/**
	 * Removes all layers from the hierarchy, releasing the manager-owned automation
	 * parameter collections those layers referenced so they do not leak across a
	 * {@link #refresh()}. Holds {@link #renderLock} for the whole detachment, so a
	 * concurrent {@link #sum} sees either the complete hierarchy or none of it.
	 */
	public void clear() {
		synchronized (renderLock) {
			while (depth() > 0) removeLayer();
			releaseAutomationParameterData();
			releaseRenderCaches();
		}
	}

	/**
	 * Releases the render caches keyed by this manager's current {@link PatternElement}
	 * instances, so detaching the layer hierarchy does not strand them.
	 *
	 * <p>Both the per-manager {@link #noteAudioCache} and the batched renderer's memoized
	 * melodic gather cache are keyed by the pattern elements. A {@link #removeLayer()},
	 * {@link #refresh()} or {@link #setExplicitElements} drops those elements without
	 * advancing the global {@link #cacheEpoch}, so the entries from the detached hierarchy
	 * would otherwise never be hit again and would accumulate (one native offset-argument
	 * allocation per gathered note, plus a cached audio copy per note) until an epoch advance
	 * or teardown. Clearing them here bounds the retention to the live hierarchy. Idempotent:
	 * a repeated call finds empty caches, and the renderer may not have been materialised
	 * yet.</p>
	 *
	 * <p>Holds {@link #renderLock}, so the release waits for any {@link #sum} running on a
	 * render-ahead thread rather than clearing (and destroying audio in) maps that render
	 * is still reading.</p>
	 */
	private void releaseRenderCaches() {
		synchronized (renderLock) {
			noteAudioCache.clear();

			BatchedPatternLayerRenderer renderer = batchedLayerRenderer;
			if (renderer != null) {
				renderer.clearGatherCache();
			}
		}
	}

	/**
	 * Replaces this manager's layer content with a single root layer holding the
	 * supplied elements, bound to the given audio choice.
	 *
	 * <p>This installs <em>externally generated</em> pattern content — e.g.
	 * elements produced by {@code MidiToPatternConverter} from an ML model — so
	 * it can be rendered through the normal pattern pipeline
	 * ({@link #sum}/{@link #getAllElementsByChoice}) without the genome-driven
	 * generation in {@link #layer}/{@link #refresh}.  It is intended for one-shot
	 * render scenes; callers should not subsequently invoke {@link #refresh} or
	 * {@link #setLayerCount} on this manager, as the layer hierarchy is no longer
	 * derived from the genome parameters.</p>
	 *
	 * @param choice   the audio choice supplying the rendered samples; must be a
	 *                 choice valid for this channel
	 * @param elements the pattern elements to install (copied defensively)
	 */
	public void setExplicitElements(NoteAudioChoice choice, List<PatternElement> elements) {
		synchronized (renderLock) {
			releaseRenderCaches();
			releaseAutomationParameterData();
			roots.clear();
			layerParams.clear();
			roots.add(new PatternLayer(choice, new ArrayList<>(elements)));
			layerParams.add(new ParameterSet());
			layerCount = 1;
		}
	}

	/**
	 * Refreshes the pattern by clearing and regenerating all layers. The rebuild holds
	 * {@link #renderLock}, so a concurrent {@link #sum} sees either the previous or the
	 * regenerated hierarchy, never a partially rebuilt one.
	 */
	public void refresh() {
		synchronized (renderLock) {
			clear();
			if (layerParams.size() != depth())
				throw new IllegalStateException("Layer count mismatch (" + layerParams.size() +
												" != " + layerChoiceChromosome.length() + ")");

			IntStream.range(0, layerCount).forEach(i -> layer(layerChoiceChromosome.valueAt(i)));
		}
	}

	/**
	 * Chooses a note audio choice for the given scale and parameters.
	 *
	 * @param scale  the current layer scale in measures
	 * @param params the parameter set
	 * @return the selected choice, or null if no valid choices exist
	 */
	public NoteAudioChoice choose(double scale, ParameterSet params) {
		List<NoteAudioChoice> options = choices()
				.filter(c -> scale >= c.getMinScale())
				.filter(c -> scale <= c.getMaxScale())
				.filter(NoteAudioChoice::hasValidNotes)
				.collect(Collectors.toList());

		if (options.isEmpty()) return null;

		double c = noteSelection.apply(params);
		if (c < 0) c = c + 1.0;
		return options.get((int) (options.size() * c));
	}

	/**
	 * Renders pattern elements for a frame range into the destination buffer.
	 *
	 * <p>Delegates to the shared {@link #sumInternal} implementation, rendering
	 * only the pattern repetitions that overlap with the specified frame range.
	 * Uses the {@link NoteAudioCache} to avoid re-evaluating notes that span
	 * multiple buffers.</p>
	 *
	 * <p>When caching is not persistent and the rendered range reaches the end of
	 * the arrangement, the note-audio cache is released after the render: a later
	 * pass restarts at frame 0 (which clears the cache) and a one-shot render never
	 * asks for these frames again, so the final window's entries — standalone copies
	 * already summed into the destination and referenced by nothing else — are freed
	 * now rather than left reachable until the next frame-0 clear or teardown. This
	 * bounds the native memory a completed render retains in a renderer shared across
	 * arrangements, matching the per-tick eviction done mid-render. {@link #isCachePersistent() Persistent caching}
	 * deliberately keeps the audio for looped reuse and is left untouched.</p>
	 *
	 * @param context Supplier for AudioSceneContext with destination buffer
	 * @param voicing Target voicing (MAIN or WET)
	 * @param audioChannel Target stereo channel (LEFT or RIGHT)
	 * @param startFrame Supplier for the starting frame (absolute position)
	 * @param frameCount Number of frames to render
	 * @return Operation that renders elements within the frame range. Running it throws
	 *         {@link IllegalStateException} if the manager was {@link #destroy() destroyed}
	 *         after the operation was built, so a render-ahead tick that reaches a manager
	 *         torn down by {@link PatternSystemManager#clear()} refuses to run rather than
	 *         dereferencing released memory.
	 *
	 * @see PatternFeatures#render
	 */
	public Supplier<Runnable> sum(Supplier<AudioSceneContext> context,
								  ChannelInfo.Voicing voicing,
								  ChannelInfo.StereoChannel audioChannel,
								  IntSupplier startFrame,
								  int frameCount) {
		return OperationWithInfo.of(
				new OperationMetadata("PatternLayerManager.sum",
						"PatternLayerManager.sum"),
				() -> () -> {
					synchronized (renderLock) {
						if (destroyed) {
							throw new IllegalStateException("Pattern render operation is stale"
									+ " because its manager was destroyed after it was built");
						}

						int frame = startFrame.getAsInt();
						AudioSceneContext ctx = context.get();

						int currentEpoch = cacheEpoch.get();
						if (observedCacheEpoch != currentEpoch) {
							// Arrangement switched: discard audio rendered for the previous
							// genome so the new arrangement renders fresh.
							observedCacheEpoch = currentEpoch;
							noteAudioCache.clear();
						} else if (!cachePersistent) {
							if (frame == 0) {
								noteAudioCache.clear();
							} else {
								noteAudioCache.evictBefore(frame);
							}
						}
						sumInternal(ctx, voicing, audioChannel, frame, frameCount, noteAudioCache);

						// Release the final window's note audio once a non-persistent render
						// reaches the arrangement end (see method javadoc).
						if (!cachePersistent && frame + frameCount >= ctx.getFrames()) {
							noteAudioCache.clear();
						}
					}
				});
	}

	/**
	 * Shared rendering implementation for both full and frame-range modes.
	 *
	 * <p>Converts the frame range to a measure range, determines which pattern
	 * repetitions overlap, checks section activity for each, and calls the unified
	 * {@link PatternFeatures#render} for each choice's elements.</p>
	 *
	 * <p>Only whole repetitions are rendered, except for a pattern longer than the
	 * arrangement: its first repetition is rendered up to the arrangement's end.</p>
	 *
	 * <p>This method runs once per buffer tick on a streaming render, so values that are
	 * fixed for the whole call are hoisted out of the repetition and choice loops rather
	 * than rebuilt on every iteration (and so on every tick): the {@link ChannelInfo}
	 * destination key and the target {@link PackedCollection} destination are computed once,
	 * and each choice's {@link NoteAudioContext} — which depends only on the choice, not the
	 * repetition — is built once per choice and reused across every overlapping repetition
	 * instead of reconstructed (together with its {@code getValidPatternNotes()} gather) each
	 * time. This changes no rendered output; it only removes redundant per-repetition work.</p>
	 *
	 * @param ctx the audio scene context
	 * @param voicing target voicing
	 * @param audioChannel target stereo channel
	 * @param startFrame starting frame (0 for full render)
	 * @param frameCount number of frames (total frames for full render)
	 * @param cache optional note audio cache (null for full render)
	 */
	private void sumInternal(AudioSceneContext ctx,
							 ChannelInfo.Voicing voicing,
							 ChannelInfo.StereoChannel audioChannel,
							 int startFrame, int frameCount,
							 NoteAudioCache cache) {
		Map<NoteAudioChoice, List<PatternElement>> elements = getAllElementsByChoice(0.0, duration);
		if (elements.isEmpty()) {
			if (!roots.isEmpty() && enableWarnings)
				warn("No pattern elements (channel " + channel + ")");
			return;
		}

		// A pattern longer than the arrangement has no whole repetition in it: the
		// part of its first repetition that the arrangement has room for is rendered
		boolean longer = duration > ctx.getMeasures();
		int totalRepetitions = longer ? 1 : (int) (ctx.getMeasures() / duration);

		if (!longer && ctx.getMeasures() / duration - totalRepetitions > 0.0001) {
			warn("Pattern duration does not divide measures; there will be gaps");
		}

		// Convert frame range to measure range to determine overlapping repetitions
		double framesPerMeasure = (double) ctx.getFrames() / ctx.getMeasures();
		double startMeasure = startFrame / framesPerMeasure;
		double endMeasure = (startFrame + frameCount) / framesPerMeasure;

		int firstRepetition = Math.max(0, (int) Math.floor(startMeasure / duration));
		int lastRepetition = Math.min(totalRepetitions, (int) Math.ceil(endMeasure / duration));

		// Disable caching only when frameCount covers the entire arrangement
		// (all notes rendered in one call — caching wastes memory). When a Heap is
		// active the cache is still used: renderPerNote copies each evaluated note
		// result into a standalone PackedCollection before caching, so the cached copy
		// survives the per-buffer Heap.stage() pop that frees the evaluation intermediates.
		NoteAudioCache effectiveCache = (frameCount < ctx.getFrames()) ? cache : null;

		// Per-render invariants hoisted out of the repetition/choice loops (see method javadoc).
		ChannelInfo renderChannel = new ChannelInfo(voicing, audioChannel);
		PackedCollection renderDestination = ctx.getDestination();
		Map<NoteAudioChoice, NoteAudioContext> audioContexts = new HashMap<>();
		DoubleUnaryOperator nextNotePositions = nextNotePositions();

		IntStream.range(firstRepetition, lastRepetition).forEach(rep -> {
			double repStart = rep * duration;

			// Check if this repetition overlaps with frame range
			int repStartFrame = ctx.frameForPosition(repStart);
			int repEndFrame = ctx.frameForPosition(repStart + duration);
			if (repEndFrame <= startFrame || repStartFrame >= startFrame + frameCount) return;

			// Check section activity
			ChannelSection section = ctx.getSection(repStart);
			if (section == null) {
				if (enableWarnings) warn("No ChannelSection at measure " + repStart);
			} else {
				double active = activeSelection.apply(
						layerParams.get(layerParams.size() - 1),
						section.getPosition()) + ctx.getActivityBias();
				if (active < 0) return;
			}

			// Render each choice's elements for this repetition
			elements.keySet().forEach(choice -> {
				if (destination.get(renderChannel) != renderDestination) {
					throw new IllegalArgumentException("Destination buffer mismatch");
				}

				NoteAudioContext audioContext = audioContexts.computeIfAbsent(choice,
						c -> new NoteAudioContext(voicing, audioChannel,
								c.getValidPatternNotes(), nextNotePositions));

				render(ctx, audioContext, elements.get(choice), melodic,
						repStart, startFrame, frameCount, effectiveCache);
			});
		});
	}

	/**
	 * Returns the position of the next note after the given position.
	 *
	 * @param position the current position in measures
	 * @return the position of the next note, or the pattern duration if none found
	 */
	public double nextNotePosition(double position) {
		return getAllElements(position, duration).stream()
				.map(PatternElement::getPositions)
				.flatMap(List::stream)
				.filter(p -> p > position)
				.mapToDouble(p -> p)
				.min().orElse(duration);
	}

	/**
	 * Returns a lookup that answers {@link #nextNotePosition(double)} for the elements as they
	 * are now, without walking the layer hierarchy on every query.
	 *
	 * <p>{@link #nextNotePosition(double)} collects every element and every repetition of it
	 * each time it is called, and a streaming render calls it once per note per buffer, so
	 * that walk dominated the render-ahead thread. The lookup collects every onset into a
	 * sorted set once and resolves each query with a logarithmic lookup. The answer is the same: the first onset after
	 * {@code position} that is still before the pattern {@link #getDuration() duration}
	 * belongs to an element that is present in {@code [position, duration)}, so it is the
	 * minimum. When there is no such onset, the only elements present are those with an
	 * onset exactly at {@code position}; that case, which is rare, is answered by
	 * {@link #nextNotePosition(double)} itself.</p>
	 *
	 * <p>The lookup reflects the elements at the time it is created, so it is meant for a
	 * single render pass, during which the elements do not change.</p>
	 *
	 * @return the next-note-position lookup over a snapshot of the current elements
	 */
	public DoubleUnaryOperator nextNotePositions() {
		NavigableSet<Double> onsets = getAllElements(Double.NEGATIVE_INFINITY, duration).stream()
				.map(PatternElement::getPositions)
				.flatMap(List::stream)
				.collect(Collectors.toCollection(TreeSet::new));

		return position -> {
			if (!(position < duration)) return duration;

			Double next = onsets.higher(position);
			if (next != null && next < duration) return next;
			if (!onsets.contains(position)) return duration;
			return nextNotePosition(position);
		};
	}

	/**
	 * Serializable snapshot of a {@link PatternLayerManager}'s configuration.
	 */
	public static class Settings {
		/** The channel index for this pattern. */
		private int channel;
		/** The pattern duration in measures. */
		private double duration;
		/** The scale traversal strategy. */
		private ScaleTraversalStrategy scaleTraversalStrategy;
		/** The scale traversal depth. */
		private int scaleTraversalDepth;
		/** The minimum layer scale in measures. */
		private double minLayerScale;
		/** Whether this pattern is melodic. */
		private boolean melodic;
		/** The number of active layers. */
		private int layerCount;

		/** The parameter function for note/factory selection. */
		private ParameterFunction factorySelection;
		/** The position function for section activity selection. */
		private ParameterizedPositionFunction activeSelection;
		/** The element factory configuration. */
		private PatternElementFactory elementFactory;

		/** Returns the channel index. */
		public int getChannel() { return channel; }
		/** Sets the channel index. */
		public void setChannel(int channel) { this.channel = channel; }

		/** Returns the pattern duration in measures. */
		public double getDuration() { return duration; }
		/** Sets the pattern duration in measures. */
		public void setDuration(double duration) { this.duration = duration; }

		/** Returns the scale traversal strategy. */
		public ScaleTraversalStrategy getScaleTraversalStrategy() { return scaleTraversalStrategy; }
		/** Sets the scale traversal strategy. */
		public void setScaleTraversalStrategy(ScaleTraversalStrategy scaleTraversalStrategy) { this.scaleTraversalStrategy = scaleTraversalStrategy; }

		/** Returns the scale traversal depth. */
		public int getScaleTraversalDepth() { return scaleTraversalDepth; }
		/** Sets the scale traversal depth. */
		public void setScaleTraversalDepth(int scaleTraversalDepth) { this.scaleTraversalDepth = scaleTraversalDepth; }

		/** Returns the minimum layer scale in measures. */
		public double getMinLayerScale() { return minLayerScale; }
		/** Sets the minimum layer scale in measures. */
		public void setMinLayerScale(double minLayerScale) { this.minLayerScale = minLayerScale; }

		/** Returns whether this pattern is melodic. */
		public boolean isMelodic() { return melodic; }
		/** Sets whether this pattern is melodic. */
		public void setMelodic(boolean melodic) { this.melodic = melodic; }

		/** Returns the factory selection parameter function. */
		public ParameterFunction getFactorySelection() { return factorySelection; }
		/** Sets the factory selection parameter function. */
		public void setFactorySelection(ParameterFunction factorySelection) { this.factorySelection = factorySelection; }

		/** Returns the active selection position function. */
		public ParameterizedPositionFunction getActiveSelection() { return activeSelection; }
		/** Sets the active selection position function. */
		public void setActiveSelection(ParameterizedPositionFunction activeSelection) { this.activeSelection = activeSelection; }

		/** Returns the element factory. */
		public PatternElementFactory getElementFactory() { return elementFactory; }
		/** Sets the element factory. */
		public void setElementFactory(PatternElementFactory elementFactory) { this.elementFactory = elementFactory; }

		/**
		 * Sets the layer count from a list of parameter sets (for legacy deserialization).
		 *
		 * @param layers the list of layer parameter sets
		 */
		public void setLayers(List<ParameterSet> layers) {
			if (layers != null) {
				this.layerCount = layers.size();
			}
		}

		/** Sets the number of active layers. */
		public void setLayerCount(int layerCount) { this.layerCount = layerCount; }
		/** Returns the number of active layers. */
		public int getLayerCount() { return layerCount; }
	}
}
