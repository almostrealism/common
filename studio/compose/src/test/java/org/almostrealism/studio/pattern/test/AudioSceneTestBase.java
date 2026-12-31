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

package org.almostrealism.studio.pattern.test;

import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.jni.NativeCompiler;
import org.almostrealism.hardware.metal.MetalProgram;
import org.almostrealism.heredity.TemporalCellular;
import org.almostrealism.io.TimingMetric;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.AudioSceneLoader;
import org.almostrealism.studio.AudioSceneRealtimeRunner;
import org.almostrealism.studio.arrange.MixdownManager;
import org.almostrealism.studio.health.MultiChannelAudioOutput;
import io.almostrealism.error.Try;
import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.WaveOutput;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.music.arrange.AudioSceneContext;
import org.almostrealism.music.data.ChannelInfo;
import org.almostrealism.music.data.ParameterFunction;
import org.almostrealism.music.notes.FileNoteSource;
import org.almostrealism.music.notes.NoteAudioChoice;
import org.almostrealism.music.pattern.PatternElement;
import org.almostrealism.music.pattern.PatternLayerManager;
import org.almostrealism.audio.tone.DefaultKeyboardTuning;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGBFeatures;
import org.almostrealism.heredity.Genome;
import org.almostrealism.heredity.ProjectedGenome;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.LongFunction;

/**
 * Shared test infrastructure for AudioScene tests.
 *
 * <p>Provides factory methods for creating deterministic test scenes with
 * programmatic {@link NoteAudioChoice NoteAudioChoices} backed by
 * {@link FileNoteSource}. This base class is used by both baseline
 * and real-time correctness tests to ensure identical scene configurations.</p>
 *
 * @see AudioSceneBaselineTest
 * @see AudioSceneRealTimeCorrectnessTest
 */
public abstract class AudioSceneTestBase extends TestSuiteBase implements CellFeatures, RGBFeatures, AudioTestFeatures {

	/**
	 * Curated sample library location, overridable via {@code AR_RINGS_LIBRARY}. Defaults to
	 * the absolute curated-library path (the same directory that holds {@link #PATTERN_FACTORY}).
	 * Kept absolute so no repo-root symlink to an out-of-repo location is required; when the
	 * library is absent {@link #getSamplesDir()} returns {@code null} and synthetic fallback
	 * samples are used. A test that needs the real library calls {@link #requireSampleLibrary()}
	 * or {@link #requireCuratedLibrary()} instead.
	 */
	protected static final String SAMPLES_PATH =
			SystemUtils.getProperty("AR_RINGS_LIBRARY", "/Users/Shared/Music/Samples");

	/**
	 * Returns the Samples directory if it exists, or {@code null} if it
	 * does not. When the directory is absent, {@link #addChoices} will
	 * generate synthetic fallback samples automatically.
	 *
	 * @return the Samples directory, or {@code null}
	 */
	protected File getSamplesDir() {
		File dir = new File(SAMPLES_PATH);
		return dir.exists() ? dir : null;
	}

	/**
	 * Returns the curated sample library, failing or skipping the test when the library is not
	 * present on this host, as decided by {@link #requireResource(String, String, boolean)}.
	 * <p>
	 * The real-sample media tests once skipped silently — logging a message and returning — when
	 * the library was absent, which a runner that never mounts {@link #SAMPLES_PATH} reports as a pass.
	 * A new runner without the library let tests that should have failed pass this way. Every GPU
	 * runner, and every runner that declares {@code AR_RINGS_LIBRARY}, is expected to carry the library
	 * and run the real workload, so a miss there fails. The only host allowed to skip is one with no
	 * GPU at all that did not declare the library (the CPU-only native Linux lane).
	 * <p>
	 * A library directory that exists but is empty always fails: that is a mount point whose content
	 * never arrived (a bind-mount of a missing host path, or a sync that did not run), not a host that
	 * was never meant to have the library.
	 * <p>
	 * A test that needs the real library must call this (or {@link #requireCuratedLibrary()}) rather
	 * than check {@link #getSamplesDir()} itself.
	 *
	 * @return the curated sample library directory
	 */
	protected File requireSampleLibrary() {
		return requireResourceDirectory("curated sample library", "AR_RINGS_LIBRARY", new File(SAMPLES_PATH));
	}

	/**
	 * Returns the curated sample library, as {@link #requireSampleLibrary()} does, and additionally
	 * requires the curated {@link #PATTERN_FACTORY} beside it, under the same policy.
	 *
	 * @return the curated sample library directory (its {@link #PATTERN_FACTORY} is guaranteed to exist)
	 */
	protected File requireCuratedLibrary() {
		File library = requireSampleLibrary();
		requireResource("curated pattern factory " + new File(PATTERN_FACTORY).getAbsolutePath(),
				"AR_RINGS_PATTERNS", new File(PATTERN_FACTORY).isFile());
		return library;
	}

	/**
	 * Returns whether a Metal data context is available. Render tests scale their
	 * durations and skip Metal-specific measurements off-Metal: OpenCL is not a
	 * primary backend and runs the mixdown several times slower, so CL-only
	 * environments (the {@code test-media-cl} job) get shorter smoke renders
	 * rather than the full Metal-length evaluation renders.
	 *
	 * @return whether a Metal data context is available
	 */
	protected boolean isMetalAvailable() {
		return Hardware.getLocalHardware()
				.getDataContext(false, true, ComputeRequirement.MTL) != null;
	}

	/** Curated pattern factory; the real arrangement that decides which samples play where. */
	protected static final String PATTERN_FACTORY =
			SystemUtils.getProperty("AR_RINGS_PATTERNS", "/Users/Shared/Music/pattern-factory.json");

	/**
	 * Persisted scene settings making the real-scene arrangement reproducible across JVM runs.
	 * Loading with a {@code null} settings file falls back to
	 * {@code PatternSystemManager.Settings.defaultSettings}, which draws fresh random selection
	 * functions ({@code ParameterFunction.random()}) for every pattern — a different arrangement
	 * every run. The first run writes the constructed settings here; later runs load them, so the
	 * same genome seed reproduces the identical arrangement and render. A fresh checkout (every CI
	 * job) has no such file, so {@link #loadCuratedScene} also reseeds the draw with
	 * {@link #ARRANGEMENT_SEED}, making the first-run settings the same on every host.
	 */
	protected static final String SCENE_SETTINGS =
			SystemUtils.getProperty("AR_RINGS_SETTINGS", "results/pdsl-cutover/scene-settings.json");

	/**
	 * Seed for the randomly initialized selection functions drawn while a scene is
	 * constructed ({@link ParameterFunction#random()}: default pattern settings, element
	 * factories, envelopes, note audio choices). Reseeding with this value before every
	 * scene construction makes each {@link #createBaselineScene(File, int)} call produce
	 * the identical arrangement, so a genome seed found by {@link #findWorkingGenomeSeed}
	 * on one baseline scene applies unchanged to the next, and the same test performs the
	 * same work in every JVM run.
	 */
	protected static final long ARRANGEMENT_SEED = 1_000_003L;

	/** Sample rate used for all tests. */
	protected static final int SAMPLE_RATE = OutputLine.sampleRate;

	/** Maximum number of genome seeds to try before giving up. */
	protected static final int MAX_GENOME_ATTEMPTS = 20;

	/** Maximum number of freshly-arranged scenes to render before giving up on a non-silent result. */
	protected static final int MAX_RENDER_ATTEMPTS = 8;

	/** Duration in seconds for rendered audio in tests. */
	protected static final double RENDER_SECONDS = 4.0;

	/** Minimum peak amplitude below which a rendered signal is considered silent. */
	protected static final double SILENCE_THRESHOLD = 1e-4;

	/**
	 * Every scene this test created through {@link #createBaselineScene(File, int)} or
	 * {@link #loadCuratedScene(File, File, double, int)}.
	 */
	private final List<AudioScene<?>> createdScenes = new ArrayList<>();

	/**
	 * Destroys every scene this test created. A test that already destroyed one of
	 * its scenes is unaffected, because {@link AudioScene#destroy()} is idempotent.
	 */
	@After
	public void destroyCreatedScenes() {
		createdScenes.forEach(AudioScene::destroy);
		createdScenes.clear();
	}

	/**
	 * Restores an unseeded {@link ParameterFunction} source. Scene construction here seeds
	 * that process-global source with {@link #ARRANGEMENT_SEED}; clearing it keeps a later
	 * test class in the same JVM from inheriting this test's fixed draws.
	 */
	@After
	public void clearArrangementSeed() {
		ParameterFunction.clearRandomSeed();
	}

	/**
	 * Creates a baseline AudioScene with the default source count (6 channels).
	 *
	 * @param samplesDir directory containing sample WAV files
	 * @return configured AudioScene ready for genome assignment
	 *
	 * @see #createBaselineScene(File, int)
	 */
	protected AudioScene<?> createBaselineScene(File samplesDir) {
		return createBaselineScene(samplesDir, AudioScene.DEFAULT_SOURCE_COUNT);
	}

	/**
	 * Creates a baseline AudioScene with programmatic NoteAudioChoices.
	 *
	 * <p>Mirrors the structure of
	 * {@link org.almostrealism.studio.optimize.AudioSceneOptimizer#createScene()}
	 * but uses {@link FileNoteSource} instead of TreeNoteSource for portability.</p>
	 *
	 * <p>The {@code sourceCount} parameter controls how many channels are created.
	 * Offline rendering tests should use a small count (e.g., 2) because the full
	 * arrangement is rendered for every channel/voicing/stereo combination during
	 * setup. Real-time tests can use the default (6) because they render only small
	 * buffers per tick.</p>
	 *
	 * <p>The arrangement is drawn from {@link #ARRANGEMENT_SEED}, so every call with the
	 * same arguments builds the identical scene.</p>
	 *
	 * <p>The scene belongs to this test and is destroyed when the test finishes.</p>
	 *
	 * @param samplesDir  directory containing sample WAV files
	 * @param sourceCount number of source channels to create
	 * @return configured AudioScene ready for genome assignment
	 *
	 * @see #createBaselineScene(File, int, long)
	 */
	protected AudioScene<?> createBaselineScene(File samplesDir, int sourceCount) {
		return createBaselineScene(samplesDir, sourceCount, ARRANGEMENT_SEED);
	}

	/**
	 * Creates a baseline AudioScene, as {@link #createBaselineScene(File, int)} does, whose
	 * arrangement is drawn from {@code arrangementSeed}. Every call with the same arguments
	 * builds the identical scene, so this is a valid {@link #renderUntilAudible} factory:
	 * {@code seed -> createBaselineScene(dir, count, seed)}.
	 *
	 * @param samplesDir      directory containing sample WAV files
	 * @param sourceCount     number of source channels to create
	 * @param arrangementSeed seed for the selection functions drawn while the scene is built
	 * @return configured AudioScene ready for genome assignment
	 */
	protected AudioScene<?> createBaselineScene(File samplesDir, int sourceCount, long arrangementSeed) {
		int delayLayers = AudioScene.DEFAULT_DELAY_LAYERS;

		ParameterFunction.setRandomSeed(arrangementSeed);

		AudioScene<?> scene = new AudioScene<>(120.0, sourceCount, delayLayers, SAMPLE_RATE);
		createdScenes.add(scene);
		scene.setTuning(new DefaultKeyboardTuning());

		addChoices(scene, samplesDir);

		AudioSceneLoader.Settings settings = AudioSceneLoader.Settings.defaultSettings(
				sourceCount,
				AudioScene.DEFAULT_PATTERNS_PER_CHANNEL,
				AudioScene.DEFAULT_ACTIVE_PATTERNS,
				AudioScene.DEFAULT_LAYERS,
				AudioScene.DEFAULT_LAYER_SCALE,
				AudioScene.DEFAULT_DURATION);
		scene.setSettings(settings);

		scene.setPatternActivityBias(1.0);
		scene.setTotalMeasures(16);

		return scene;
	}

	/**
	 * Loads a fresh scene from the real curated arrangement (recursive library + pattern
	 * factory), mirroring {@link org.almostrealism.studio.optimize.AudioSceneOptimizer#createScene()}
	 * but with explicit paths so it does not depend on the working directory. Settings are
	 * persisted to {@link #SCENE_SETTINGS} on first load so every later run (and every later
	 * session) reconstructs the identical arrangement.
	 *
	 * <p>The scene belongs to this test and is destroyed when the test finishes.</p>
	 *
	 * @param library        the recursive sample library root
	 * @param patternFactory the curated pattern factory JSON
	 * @param bpm            tempo for the scene
	 * @param totalMeasures  total measures in the arrangement
	 * @return a freshly loaded scene
	 * @throws IOException if the scene cannot be loaded
	 *
	 * @see #loadCuratedScene(File, File, double, int, long)
	 */
	protected AudioScene<?> loadCuratedScene(File library, File patternFactory,
											 double bpm, int totalMeasures) throws IOException {
		return loadCuratedScene(library, patternFactory, bpm, totalMeasures, ARRANGEMENT_SEED);
	}

	/**
	 * Loads a fresh curated scene, as {@link #loadCuratedScene(File, File, double, int)} does,
	 * drawing its random selection functions from {@code arrangementSeed}.
	 *
	 * @param library         the recursive sample library root
	 * @param patternFactory  the curated pattern factory JSON
	 * @param bpm             tempo for the scene
	 * @param totalMeasures   total measures in the arrangement
	 * @param arrangementSeed seed for the selection functions drawn while the scene is loaded
	 * @return a freshly loaded scene
	 * @throws IOException if the scene cannot be loaded
	 */
	protected AudioScene<?> loadCuratedScene(File library, File patternFactory, double bpm,
											 int totalMeasures, long arrangementSeed) throws IOException {
		File settings = new File(SCENE_SETTINGS);
		ParameterFunction.setRandomSeed(arrangementSeed);
		AudioScene<?> scene = AudioScene.load(
				settings.exists() ? settings.getAbsolutePath() : null,
				patternFactory.getAbsolutePath(),
				library.getAbsolutePath(), bpm, SAMPLE_RATE);
		createdScenes.add(scene);
		scene.setTotalMeasures(totalMeasures);

		if (!settings.exists()) {
			// First run: persist the randomly-drawn settings so every later run (and every
			// later session) reconstructs this exact arrangement. See SCENE_SETTINGS.
			settings.getParentFile().mkdirs();
			scene.saveSettings(settings);
			log("Persisted scene settings for reproducibility: " + settings.getAbsolutePath());
		}

		return scene;
	}

	/**
	 * Applies a genome to the scene using a deterministic random seed.
	 *
	 * <p>{@link org.almostrealism.heredity.ProjectedGenome#random()} uses
	 * {@link PackedCollection#randFill()} which is not seeded. To get
	 * deterministic behavior, we create a genome with values derived
	 * from a known seed.</p>
	 *
	 * @param scene the AudioScene
	 * @param seed the seed for generating deterministic genome parameters
	 */
	protected void applyGenome(AudioScene<?> scene, long seed) {
		scene.assignGenome(fixedGenome(scene, seed));
	}

	/**
	 * Builds a deterministic {@link ProjectedGenome} for the scene from a fixed seed, without
	 * assigning it. The genome's parameter vector matches the shape of the scene's genome and
	 * is filled from a seeded {@link Random}, so the same seed reproduces the identical genome
	 * across runs and across population instances. Use this when a genome must be reused (e.g.
	 * rendered through several channel configurations) rather than regenerated.
	 *
	 * @param scene the AudioScene whose genome shape determines the parameter vector length
	 * @param seed  the seed for generating deterministic genome parameters
	 * @return a deterministic genome ready for {@link AudioScene#assignGenome(ProjectedGenome)}
	 *         or inclusion in an {@code AudioScenePopulation}
	 */
	protected ProjectedGenome fixedGenome(AudioScene<?> scene, long seed) {
		Random random = new Random(seed);

		PackedCollection genomeParams = scene.getGenome().getParameters();
		PackedCollection seededParams = new PackedCollection(genomeParams.getShape());
		rand(seededParams.getShape(), random)
				.into(seededParams.traverseEach()).evaluate();

		return new ProjectedGenome(seededParams);
	}

	/**
	 * Adds {@link NoteAudioChoice NoteAudioChoices} backed by {@link FileNoteSource}
	 * for all 6 channels.
	 *
	 * <p>Channel mapping follows the default convention:</p>
	 * <ul>
	 *   <li>Channels 0, 1: Non-melodic (percussion)</li>
	 *   <li>Channels 2, 3, 4: Melodic (pitched instruments)</li>
	 *   <li>Channel 5: Non-melodic (atmosphere/effects)</li>
	 * </ul>
	 *
	 * <p>When a sample file does not exist on disk, a synthetic fallback
	 * is generated at runtime via {@link AudioTestFeatures#getNamedTestWavFile}.
	 * Percussive channels receive noise-burst sounds with exponential decay,
	 * while melodic channels receive sine waves at the frequency implied by
	 * the root {@link WesternChromatic} key. This allows the full test
	 * pipeline to run in CI without requiring real audio samples.</p>
	 *
	 * @param scene the AudioScene to add choices to
	 * @param samplesDir directory containing sample WAV files (may be {@code null}
	 *                   or non-existent, in which case all samples are synthesized)
	 */
	protected void addChoices(AudioScene<?> scene, File samplesDir) {
		String dir = samplesDir == null ? null : samplesDir.getAbsolutePath();

		NoteAudioChoice percs = NoteAudioChoice.fromSource(
				"Percs",
				new FileNoteSource(resolveSample(dir, "Perc TAT 1.wav", 200, true), WesternChromatic.C1),
				0, 9, false);
		percs.getSources().add(new FileNoteSource(resolveSample(dir, "Perc TAT 2.wav", 250, true), WesternChromatic.C1));
		percs.getSources().add(new FileNoteSource(resolveSample(dir, "Perc TAT 3.wav", 300, true), WesternChromatic.C1));

		NoteAudioChoice snares = NoteAudioChoice.fromSource(
				"Snares",
				new FileNoteSource(resolveSample(dir, "PMMC_Snares_Lush.wav", 180, true), WesternChromatic.C1),
				1, 9, false);
		snares.getSources().add(new FileNoteSource(resolveSample(dir, "PMMC_Snares_Pop_Vibe.wav", 220, true), WesternChromatic.C1));
		snares.getSources().add(new FileNoteSource(resolveSample(dir, "PMMC_Snares_Tiger.wav", 260, true), WesternChromatic.C1));
		snares.getSources().add(new FileNoteSource(resolveSample(dir, "PMMC_Snares_Tight.wav", 320, true), WesternChromatic.C1));

		NoteAudioChoice bass = NoteAudioChoice.fromSource(
				"Bass",
				new FileNoteSource(resolveSample(dir, "DX Punch S612 C0.wav", 27.5, false), WesternChromatic.A0),
				2, 9, true);
		bass.getSources().add(new FileNoteSource(resolveSample(dir, "DX Punch S612 C1.wav", 32.7, false), WesternChromatic.C1));

		NoteAudioChoice harmony = NoteAudioChoice.fromSource(
				"Harmony",
				new FileNoteSource(resolveSample(dir, "Synth Guitar S612 C0.wav", 27.5, false), WesternChromatic.A0),
				3, 9, true);
		harmony.getSources().add(new FileNoteSource(resolveSample(dir, "Synth Guitar S612 C1.wav", 32.7, false), WesternChromatic.C1));
		harmony.getSources().add(new FileNoteSource(resolveSample(dir, "Synth Guitar S612 C2.wav", 65.4, false), WesternChromatic.C2));
		harmony.getSources().add(new FileNoteSource(resolveSample(dir, "Synth Guitar S612 C3.wav", 130.8, false), WesternChromatic.C3));

		NoteAudioChoice lead = NoteAudioChoice.fromSource(
				"Lead",
				new FileNoteSource(resolveSample(dir, "DX Punch S612 C2.wav", 65.4, false), WesternChromatic.C2),
				4, 9, true);
		lead.getSources().add(new FileNoteSource(resolveSample(dir, "DX Punch S612 C3.wav", 130.8, false), WesternChromatic.C3));
		lead.getSources().add(new FileNoteSource(resolveSample(dir, "DX Punch S612 C4.wav", 261.6, false), WesternChromatic.C4));
		lead.getSources().add(new FileNoteSource(resolveSample(dir, "DX Punch S612 C5.wav", 523.3, false), WesternChromatic.C5));

		NoteAudioChoice accents = NoteAudioChoice.fromSource(
				"Accents",
				new FileNoteSource(resolveSample(dir, "Snare Eclipse 1.wav", 350, true), WesternChromatic.C1),
				5, 9, false);
		accents.getSources().add(new FileNoteSource(resolveSample(dir, "Snare Eclipse 2.wav", 400, true), WesternChromatic.C1));
		accents.getSources().add(new FileNoteSource(resolveSample(dir, "Snare TripTrap 5.wav", 280, true), WesternChromatic.C1));

		scene.getPatternManager().getChoices().addAll(
				List.of(percs, snares, bass, harmony, lead, accents));
	}

	/**
	 * Resolves a sample file path, falling back to a synthetic WAV if the
	 * file does not exist on disk. The fallback is generated via
	 * {@link AudioTestFeatures#getNamedTestWavFile} and cached by name
	 * for the lifetime of the JVM.
	 *
	 * @param dir        base directory for real samples (may be {@code null})
	 * @param filename   sample file name (e.g. "Perc TAT 1.wav")
	 * @param frequency  frequency hint for synthetic fallback generation
	 * @param percussive whether the fallback should be percussive or melodic
	 * @return absolute path to either the real or synthetic WAV file
	 */
	private String resolveSample(String dir, String filename,
								 double frequency, boolean percussive) {
		if (dir != null) {
			File real = new File(dir, filename);
			if (real.exists()) {
				return real.getAbsolutePath();
			}
		}

		return getNamedTestWavPath(filename, frequency, 2.0, percussive);
	}

	/**
	 * Counts total pattern elements across all patterns in the scene.
	 *
	 * @param scene the AudioScene to count elements in
	 * @return total number of pattern elements
	 */
	protected int countElements(AudioScene<?> scene) {
		int total = 0;
		for (PatternLayerManager plm : scene.getPatternManager().getPatterns()) {
			List<PatternElement> elements =
					plm.getAllElements(0.0, plm.getDuration());
			total += elements.size();
		}
		return total;
	}

	/**
	 * Counts pattern elements on a single channel, so a test can verify the selected channel
	 * actually carries content for a given genome before rendering it.
	 *
	 * @param scene   the AudioScene to count elements in
	 * @param channel the channel index to restrict the count to
	 * @return the number of pattern elements on {@code channel}
	 */
	protected int countElements(AudioScene<?> scene, int channel) {
		int total = 0;
		for (PatternLayerManager plm : scene.getPatternManager().getPatterns()) {
			if (plm.getChannel() != channel) continue;
			total += plm.getAllElements(0.0, plm.getDuration()).size();
		}
		return total;
	}

	/**
	 * Counts the notes a channel's patterns emit for the currently assigned genome — the same
	 * element-to-note expansion the renderer dispatches — so a non-zero count means the channel
	 * will actually produce audio rather than merely carry pattern elements.
	 *
	 * <p>A {@link PatternElement} is not itself a note: it expands to zero or more notes via
	 * {@link org.almostrealism.music.pattern.ScaleTraversalStrategy}, driven by the element's repeat
	 * count and scale positions (which the genome sets). {@code BatchedPatternLayerRenderer.render}
	 * dispatches exactly those expanded notes ({@code PatternElement.getNoteDestinations}); when the
	 * expansion is empty it dispatches nothing (neither batched nor per-note fallback) and the render
	 * is silent. {@link PatternLayerManager#toMidiEvents(AudioSceneContext)} mirrors that same
	 * traversal, so its count predicts a non-silent render where {@link #countElements(AudioScene, int)}
	 * — which counts unexpanded elements — does not.</p>
	 *
	 * <p>The expansion is evaluated under the <em>per-channel</em> context ({@link AudioScene#getContext(ChannelInfo)}),
	 * because a note's scale keys — and so whether the element expands to any note at all — depend on
	 * the channel's scale, which the renderer resolves per channel. This is still only a pre-filter, not
	 * a guarantee: it does not resolve note audio, so a positive count can still render silent (hence
	 * {@link #renderUntilAudible}); using the channel context nonetheless makes it a far better predictor
	 * than the whole-scene context.</p>
	 *
	 * @param scene   the AudioScene whose currently assigned genome determines note emission
	 * @param channel the channel index to restrict the count to
	 * @return the number of notes emitted on {@code channel} for the current genome
	 */
	protected int countNotes(AudioScene<?> scene, int channel) {
		ChannelInfo channelInfo =
				new ChannelInfo(channel, ChannelInfo.Voicing.MAIN, ChannelInfo.StereoChannel.LEFT);
		AudioSceneContext context = scene.getContext(channelInfo);
		int total = 0;
		for (PatternLayerManager plm : scene.getPatternManager().getPatterns()) {
			if (plm.getChannel() != channel) continue;
			total += plm.toMidiEvents(context).size();
		}
		return total;
	}

	/**
	 * Searches for a working genome seed without rendering audio.
	 * Returns the seed that produces the most pattern elements.
	 *
	 * @param scene the AudioScene to test (will be modified by assignGenome)
	 * @param samplesDir directory containing sample WAV files
	 * @return the seed that produced the most elements, or -1 if none found
	 */
	protected long findWorkingGenomeSeed(AudioScene<?> scene, File samplesDir) {
		long bestSeed = -1;
		int bestElements = 0;

		for (int attempt = 0; attempt < MAX_GENOME_ATTEMPTS; attempt++) {
			long seed = 42 + attempt;
			applyGenome(scene, seed);

			int totalElements = countElements(scene);
			if (totalElements > bestElements) {
				bestElements = totalElements;
				bestSeed = seed;
			}
		}

		if (bestSeed >= 0) {
			log("Best seed: " + bestSeed + " with " + bestElements + " elements");
		}

		return bestSeed;
	}

	/**
	 * Finds a deterministic genome seed whose projection makes every one of the given channels emit
	 * at least one note, leaving that genome assigned to the scene. Because {@link AudioScene#assignGenome}
	 * refreshes the pattern parameters, a channel's note emission depends on the genome, so this raises
	 * the chance a render of the returned scene is non-silent for those channels.
	 *
	 * <p>This counts {@link #countNotes(AudioScene, int) note emission}, not
	 * {@link #countElements(AudioScene, int) element presence}: a pattern element expands to zero or
	 * more notes through the scale-traversal strategy, and an arrangement can leave a channel carrying
	 * elements that expand to no notes. Note that this count is only a cheap pre-filter, not a
	 * guarantee — it expands notes under the whole-scene context, whereas the renderer dispatches under
	 * a per-channel context plus voicing, so a positive count here can still render silent. The actual
	 * non-silence guarantee is provided by {@link #renderUntilAudible}, which rebuilds the random
	 * arrangement and re-renders until the output is audible.</p>
	 *
	 * <p>The scene's arrangement, drawn at construction, is part of what determines a channel's
	 * content, so a seed found here applies to another scene only if that scene was drawn from the
	 * same {@link ParameterFunction#setRandomSeed(long) arrangement seed} — true of every
	 * {@link #createBaselineScene(File, int)} scene, but not of scenes from different
	 * {@link #renderUntilAudible} attempts.</p>
	 *
	 * @param scene    the scene to search; left with a note-emitting genome assigned on success
	 * @param channels the channels that must each emit at least one note
	 * @return the seed making all channels emit notes, or {@code -1} if none was found within
	 *         {@link #MAX_GENOME_ATTEMPTS} attempts
	 */
	protected long findGenomeSeedForChannels(AudioScene<?> scene, List<Integer> channels) {
		for (int attempt = 0; attempt < MAX_GENOME_ATTEMPTS; attempt++) {
			long seed = 42 + attempt;
			applyGenome(scene, seed);

			boolean allPopulated = true;
			for (int channel : channels) {
				if (countNotes(scene, channel) == 0) {
					allPopulated = false;
					break;
				}
			}

			if (allPopulated) return seed;
		}

		return -1;
	}

	/**
	 * Renders a scene that has been prepared with a note-emitting genome, returning a result whose
	 * audio can be peak-checked.
	 *
	 * @param <T> the render result type
	 */
	@FunctionalInterface
	protected interface SceneRenderer<T> {
		/**
		 * Renders {@code scene} with {@code genome} assigned.
		 *
		 * @param scene  the prepared scene, with the requested channels pre-filtered for note emission
		 * @param genome the deterministic genome to render
		 * @return the render result
		 * @throws Exception if the render fails
		 */
		T render(AudioScene<?> scene, Genome<PackedCollection> genome) throws Exception;
	}

	/**
	 * Extracts the peak amplitude of a render result, used to decide whether a render was audible.
	 *
	 * @param <T> the render result type
	 */
	@FunctionalInterface
	protected interface PeakExtractor<T> {
		/**
		 * Returns the peak absolute amplitude of the given render result.
		 *
		 * @param result the render result
		 * @return the peak absolute amplitude in {@code [0, 1]}
		 * @throws Exception if the result's audio cannot be read
		 */
		double peak(T result) throws Exception;
	}

	/**
	 * Renders freshly-arranged scenes until one produces audible output, returning that render's result.
	 *
	 * <p>The real production arrangement is drawn randomly at construction ({@code ParameterFunction.random()}
	 * per pattern), so a given arrangement can legitimately expand to no audible notes on the requested
	 * channels: note emission depends on the per-channel scale and voicing resolved only at render time,
	 * which no pre-render count fully predicts (see {@link #findGenomeSeedForChannels}). Rather than gamble
	 * on a single arrangement, this rebuilds the arrangement (a fresh {@code sceneFactory} scene) and
	 * re-renders up to {@link #MAX_RENDER_ATTEMPTS} times, returning the first render whose peak exceeds
	 * {@link #SILENCE_THRESHOLD}. Attempt {@code n} passes {@code ARRANGEMENT_SEED + n} to the factory,
	 * with {@link ParameterFunction} already reseeded to it, so the attempts differ from one another but
	 * the sequence, and therefore which attempt succeeds, is the same in every run. A factory that reseeds
	 * itself must reseed with the seed it is given, or every attempt would draw the same arrangement.
	 * Cold kernel compilation is amortized across attempts by the cross-instance
	 * instruction cache, so a retry is cheaper than the first render. Each attempt's scene is destroyed
	 * before the next; the returned result references a written WAV file that outlives it.</p>
	 *
	 * @param sceneFactory     builds a fresh scene each attempt, drawing its arrangement from the given seed
	 * @param totalMeasures    arrangement length to render
	 * @param requiredChannels channels that must carry notes (a cheap pre-filter before rendering)
	 * @param renderer         renders a prepared scene, returning the result
	 * @param peakOf           extracts the peak amplitude of a render result
	 * @param <T>              the render result type
	 * @return the first render result whose peak exceeds {@link #SILENCE_THRESHOLD}
	 * @throws Exception if a render or peak extraction fails, or if no arrangement was audible
	 */
	protected <T> T renderUntilAudible(LongFunction<AudioScene<?>> sceneFactory, int totalMeasures,
									   List<Integer> requiredChannels, SceneRenderer<T> renderer,
									   PeakExtractor<T> peakOf) throws Exception {
		double lastPeak = 0.0;

		for (int attempt = 1; attempt <= MAX_RENDER_ATTEMPTS; attempt++) {
			long arrangementSeed = ARRANGEMENT_SEED + attempt;
			ParameterFunction.setRandomSeed(arrangementSeed);
			AudioScene<?> scene = sceneFactory.apply(arrangementSeed);
			try {
				scene.setTotalMeasures(totalMeasures);

				long seed = findGenomeSeedForChannels(scene, requiredChannels);
				if (seed < 0) {
					log("render attempt " + attempt + " of " + MAX_RENDER_ATTEMPTS
							+ ": no genome seed emitted notes on channels " + requiredChannels
							+ "; rebuilding arrangement");
					continue;
				}

				T result = renderer.render(scene, fixedGenome(scene, seed));
				double peak = peakOf.peak(result);
				if (peak > SILENCE_THRESHOLD) {
					return result;
				}

				lastPeak = peak;
				log("render attempt " + attempt + " of " + MAX_RENDER_ATTEMPTS + " was silent (peak="
						+ peak + "); rebuilding arrangement");
			} finally {
				scene.destroy();
			}
		}

		throw new AssertionError("no randomly-arranged scene produced audible output on channels "
				+ requiredChannels + " within " + MAX_RENDER_ATTEMPTS + " attempts (last peak=" + lastPeak + ")");
	}

	/**
	 * Builds the scene's real-time PDSL runner and attributes its one-time construction cost
	 * ({@code runnerBuildMs}). Logs the total build wall time, the wall time of each construction
	 * step recorded in {@link AudioSceneRealtimeRunner#buildTime}, and the number and total time
	 * of the Metal ({@link MetalProgram#compileTime}) and native C ({@link NativeCompiler#compileTime})
	 * kernel compilations that happened during the build. Small operations run on the CPU backend,
	 * so their kernels are compiled by the native C compiler rather than by Metal. Asserts that
	 * the build ran the PDSL path, recording exactly {@link AudioSceneRealtimeRunner#buildStepCount(String)} entries per
	 * step (the per-side steps run once for each stereo side), and that the steps
	 * account for no more than the measured total.
	 *
	 * @param label      identifies this build in the log ({@code scene=<label>})
	 * @param scene      the scene to build a runner for ({@link MixdownManager#enablePdslMixdown} set)
	 * @param output     the output the runner streams to
	 * @param bufferSize frames per buffer
	 * @return the constructed runner (not yet set up)
	 */
	protected TemporalCellular buildAttributedRunner(String label, AudioScene<?> scene,
													 MultiChannelAudioOutput output, int bufferSize) {
		TimingMetric steps = AudioSceneRealtimeRunner.buildTime;
		Map<String, Double> stepsBefore = new HashMap<>(steps.getEntries());
		Map<String, Integer> countsBefore = new HashMap<>(steps.getCounts());
		long compilesBefore = MetalProgram.compileTime.getCount();
		double compileSecondsBefore = MetalProgram.compileTime.getTotal();
		long jniCompilesBefore = NativeCompiler.compileTime.getCount();
		double jniCompileSecondsBefore = NativeCompiler.compileTime.getTotal();

		long start = System.nanoTime();
		TemporalCellular runner = scene.runnerRealTime(output, null, bufferSize);
		double buildMs = (System.nanoTime() - start) / 1e6;

		StringBuilder breakdown = new StringBuilder();
		double stepSumMs = 0;
		for (String step : List.of(AudioSceneRealtimeRunner.BUILD_PREPARE_RENDER_BUFFERS,
				AudioSceneRealtimeRunner.BUILD_RENDER_OPS, AudioSceneRealtimeRunner.BUILD_PARSE_PDSL,
				AudioSceneRealtimeRunner.BUILD_ARGS, AudioSceneRealtimeRunner.BUILD_LAYER,
				AudioSceneRealtimeRunner.BUILD_MODEL_COMPILE, AudioSceneRealtimeRunner.BUILD_FIRST_FORWARD)) {
			int expected = AudioSceneRealtimeRunner.buildStepCount(step);
			Assert.assertEquals("Build step " + step + " should be recorded " + expected
							+ " time(s) per runner build",
					countsBefore.getOrDefault(step, 0) + expected,
					(int) steps.getCounts().getOrDefault(step, 0));
			double stepMs = 1000 * (steps.getEntries().get(step) - stepsBefore.getOrDefault(step, 0.0));
			stepSumMs += stepMs;
			breakdown.append(' ').append(step).append("Ms=").append(String.format("%.2f", stepMs));
		}

		Assert.assertTrue("Build steps (" + stepSumMs + " ms) exceed the measured build ("
				+ buildMs + " ms)", stepSumMs <= buildMs);

		log("scene=" + label + " runnerBuildMs=" + String.format("%.2f", buildMs)
				+ " stepSumMs=" + String.format("%.2f", stepSumMs) + breakdown
				+ " mtlCompiles=" + (MetalProgram.compileTime.getCount() - compilesBefore)
				+ " mtlCompileMs=" + String.format("%.2f",
						1000 * (MetalProgram.compileTime.getTotal() - compileSecondsBefore))
				+ " jniCompiles=" + (NativeCompiler.compileTime.getCount() - jniCompilesBefore)
				+ " jniCompileMs=" + String.format("%.2f",
						1000 * (NativeCompiler.compileTime.getTotal() - jniCompileSecondsBefore)));
		return runner;
	}

	/**
	 * Generates a spectrogram image from a WAV file and saves it as a PNG.
	 *
	 * <p>Uses hardware-accelerated spectrogram generation via {@link #spectrogramImage}.</p>
	 *
	 * @param wavPath    path to the WAV file
	 * @param outputPath path to save the spectrogram PNG
	 */
	protected void generateSpectrogram(String wavPath, String outputPath) {
		try {
			WaveData waveData = WaveData.load(new File(wavPath));

			try (PackedCollection spectrum = waveData.fft(0, true)) {
				CollectionProducer spectrogram = spectrogramImage(cp(spectrum));

				int bins = shape(spectrogram).length(0);
				int timeSlices = shape(spectrogram).length(1);

				saveRgb(outputPath, spectrogram).get().run();
				log("Generated spectrogram: " + outputPath + " (" + bins + "x" + timeSlices + ")");
			} finally {
				waveData.destroy();
			}
		} catch (Exception e) {
			log("Failed to generate spectrogram for " + wavPath + ": " + e.getMessage());
		}
	}

	/**
	 * Returns the peak absolute sample over channel 0 of a rendered WAV — the shared
	 * non-silence gate for render tests (a fast render of silence is not progress).
	 *
	 * @param wavPath path to the rendered WAV
	 * @return the peak absolute sample value in [0, 1]
	 * @throws IOException if the WAV cannot be read
	 */
	protected double peakAmplitude(String wavPath) throws IOException {
		WaveData data = WaveData.load(new File(wavPath));
		try {
			PackedCollection channel = data.getChannelData(0);
			double peak = 0.0;
			int n = channel.getShape().getTotalSize();
			for (int i = 0; i < n; i++) {
				double v = Math.abs(channel.valueAt(i));
				if (v > peak) peak = v;
			}
			return peak;
		} finally {
			data.destroy();
		}
	}

	/**
	 * Loads a WAV file and returns its first-channel samples as a {@code double[]}.
	 *
	 * @param file the WAV file to read
	 * @return the mono sample values
	 * @throws IOException if the file cannot be read
	 */
	protected double[] readWavSamples(File file) throws IOException {
		WaveData wav = WaveData.load(file);
		try {
			PackedCollection data = wav.getData();
			int n = data.getMemLength();
			double[] samples = new double[n];
			for (int i = 0; i < n; i++) {
				samples[i] = data.toDouble(i);
			}
			return samples;
		} finally {
			wav.destroy();
		}
	}

	/**
	 * Computes the root-mean-square of one sample range, skipping non-finite values.
	 *
	 * @param samples the samples
	 * @param start   inclusive start index
	 * @param end     exclusive end index
	 * @return the RMS of the range
	 */
	protected double windowRms(double[] samples, int start, int end) {
		double energy = 0.0;
		for (int i = start; i < end; i++) {
			if (Double.isFinite(samples[i])) energy += samples[i] * samples[i];
		}
		return Math.sqrt(energy / Math.max(1, end - start));
	}

	/**
	 * Logs a windowed RMS comparison of two renders so level parity can be verified over time.
	 * A single whole-file RMS can hide a divergence that grows across the duration (e.g. as
	 * automation sweeps), so the renders are split into aligned windows and the per-window RMS
	 * of each plus their ratio is logged, followed by the whole-file ratio.
	 *
	 * @param label    label for the log lines
	 * @param expected samples from the reference render (denominator of the ratio)
	 * @param actual   samples from the comparison render (numerator of the ratio)
	 */
	protected void reportWindowedParity(String label, double[] expected, double[] actual) {
		int n = Math.min(expected.length, actual.length);
		int window = Math.max(1, n / 8);
		for (int start = 0; start < n; start += window) {
			int end = Math.min(n, start + window);
			double ea = windowRms(expected, start, end);
			double aa = windowRms(actual, start, end);
			log(String.format("parity %s window=%d-%d expected=%.4f actual=%.4f ratio=%.3f",
					label, start, end, ea, aa, ea > 0 ? aa / ea : Double.NaN));
		}
		double eAll = windowRms(expected, 0, n);
		double aAll = windowRms(actual, 0, n);
		log(String.format("parity %s overall expected=%.4f actual=%.4f ratio=%.3f",
				label, eAll, aAll, eAll > 0 ? aAll / eAll : Double.NaN));
	}

	/**
	 * Logs the peak amplitude, RMS, and non-finite count of a rendered signal.
	 *
	 * @param label   the variant label
	 * @param samples the rendered samples
	 */
	protected void reportLevels(String label, double[] samples) {
		double peak = 0.0;
		double energy = 0.0;
		int nonFinite = 0;
		for (double sample : samples) {
			if (!Double.isFinite(sample)) {
				nonFinite++;
				continue;
			}
			peak = Math.max(peak, Math.abs(sample));
			energy += sample * sample;
		}
		double rms = Math.sqrt(energy / Math.max(1, samples.length));
		log(String.format("levels stage=%s peak=%.4f rms=%.4f nonFinite=%d",
				label, peak, rms, nonFinite));
	}

	/**
	 * Asserts that the given samples are all finite and that the peak amplitude exceeds
	 * {@link #SILENCE_THRESHOLD}.
	 *
	 * @param label   path label for assertion messages
	 * @param samples the rendered samples
	 */
	protected void assertFiniteNonSilent(String label, double[] samples) {
		Assert.assertTrue(label + " produced no samples", samples.length > 0);

		double peak = 0.0;
		for (double sample : samples) {
			Assert.assertTrue(label + " produced a non-finite sample", Double.isFinite(sample));
			peak = Math.max(peak, Math.abs(sample));
		}

		log(label + " path: samples=" + samples.length + " peak=" + peak);
		Assert.assertTrue(label + " output is silent (peak=" + peak + ")",
				peak > SILENCE_THRESHOLD);
	}

	/**
	 * Builds a real-time runner over the scene (respecting {@link MixdownManager#enablePdslMixdown}),
	 * ticks it for {@code frames} frames, writes the WAV, and reads the samples back.
	 *
	 * @param scene      the scene to render
	 * @param channels   channel indices, or {@code null} for all channels
	 * @param frames     number of frames to render
	 * @param bufferSize frames per buffer
	 * @param outFile    destination WAV file
	 * @return the rendered samples
	 * @throws IOException if the WAV cannot be read back
	 */
	protected double[] renderAndRead(AudioScene<?> scene, List<Integer> channels, int frames,
								   int bufferSize, File outFile) throws IOException {
		renderToWav(scene, channels, frames, bufferSize, outFile);
		return readWavSamples(outFile);
	}

	/**
	 * Builds a real-time runner over the scene (respecting {@link MixdownManager#enablePdslMixdown}),
	 * ticks it for {@code frames} frames and writes a stereo WAV. The runner and the output are
	 * destroyed before returning, so every render releases the device memory it allocated rather
	 * than leaving it to accumulate across the renders of a test class.
	 *
	 * @param scene      the scene to render
	 * @param channels   channel indices, or {@code null} for all channels
	 * @param frames     number of frames to render
	 * @param bufferSize frames per buffer
	 * @param outFile    destination WAV file
	 */
	protected void renderToWav(AudioScene<?> scene, List<Integer> channels, int frames,
							 int bufferSize, File outFile) {
		WaveOutput out = new WaveOutput(() -> outFile, 24, true);
		TemporalCellular runner = null;
		try {
			MultiChannelAudioOutput output = new MultiChannelAudioOutput(out);
			runner = scene.runnerRealTime(output, channels, bufferSize);

			int bufferCount = (frames + bufferSize - 1) / bufferSize;
			Runnable setup = runner.setup().get();
			Runnable tick = runner.tick().get();
			setup.run();
			for (int b = 0; b < bufferCount; b++) {
				tick.run();
			}
			out.write().get().run();
		} finally {
			List<Runnable> releases = new ArrayList<>();
			releases.add(out::reset);
			if (runner != null) {
				releases.add(runner::reset);
				releases.add(runner::destroy);
			}
			releases.add(out::destroy);
			Try.runAll(releases);
		}
	}
}
