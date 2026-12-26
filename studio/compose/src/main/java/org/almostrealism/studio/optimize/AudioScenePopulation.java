/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.studio.optimize;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.CodeFeatures;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.audio.WaveOutput;
import org.almostrealism.studio.health.MultiChannelAudioOutput;
import org.almostrealism.studio.health.StableDurationHealthComputation;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.heredity.Genome;
import org.almostrealism.heredity.ProjectedGenome;
import org.almostrealism.heredity.TemporalCellular;
import org.almostrealism.music.pattern.BatchedPatternLayerRenderer;
import org.almostrealism.music.pattern.PatternLayerManager;
import org.almostrealism.io.Console;
import org.almostrealism.optimize.HealthCallable;
import org.almostrealism.optimize.Population;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Population implementation that manages a collection of genomes for evolutionary optimization
 * of an {@link AudioScene}. Each genome encodes scene parameters; enabling a genome assigns
 * those parameters to the scene for audio rendering and health evaluation.
 *
 * <p>Audio generation is performed via {@link #generate}, which iterates over all genomes
 * and produces per-genome WAV output files. Population state is persisted and restored as
 * JSON using {@link #store(OutputStream)} and {@link #read(InputStream)}.</p>
 */
public class AudioScenePopulation implements Population<PackedCollection, TemporalCellular>, Destroyable, CodeFeatures {
	/**
	 * When {@code true}, an explicit {@link System#gc()} request is made at the
	 * start of {@link #enableGenome(int)}. Defaults to {@code true}.
	 *
	 * <p>Long-lived drivers that evaluate many genomes back-to-back (the optimizer's
	 * health loop and the {@link #generate(int, int, java.util.function.Supplier,
	 * java.util.function.Consumer) generate} loop used for previews) accumulate
	 * heap state across renders that {@link AudioScene#destroy()} alone does not
	 * collect. Without this hint, eventually a major GC fires <em>during</em> a
	 * render and inflates per-tick latency 5×–10×; the GC hint at the per-genome
	 * boundary forces that work into an idle moment instead.</p>
	 *
	 * <p>The hint is placed on {@link #enableGenome(int)} rather than
	 * {@link #disableGenome()} because the latter is also used during
	 * {@link #init(Genome, MultiChannelAudioOutput, List, int)} and
	 * {@link #validateGenome(Genome) validation}; firing GC there would interrupt
	 * setup paths that have nothing to clean up yet.</p>
	 */
	public static boolean gcBeforeGenome = true;


	/** The audio scene whose parameters are governed by the genomes in this population. */
	private final AudioScene<?> scene;

	/** The current list of genomes constituting this population. */
	private List<Genome<PackedCollection>> pop;

	/** The genome that is currently applied to the scene, or {@code null} if none is active. */
	private Genome currentGenome;

	/** The compiled temporal cell pipeline produced during initialization for audio rendering. */
	private TemporalCellular temporal;

	/** File path of the most recently generated audio output for the active genome. */
	private String outputPath;

	/** File handle to the most recently generated audio output; may be {@code null}. */
	private File outputFile;

	/**
	 * Creates a population for the given scene with an empty genome list.
	 *
	 * @param scene the audio scene this population will optimize
	 */
	public AudioScenePopulation(AudioScene<?> scene) {
		this(scene, new ArrayList<>());
	}

	/**
	 * Creates a population for the given scene with a pre-existing list of genomes.
	 *
	 * @param scene      the audio scene this population will optimize
	 * @param population the initial genome list
	 */
	public AudioScenePopulation(AudioScene<?> scene, List<Genome<PackedCollection>> population) {
		this.scene = scene;
		this.pop = population;
	}

	/**
	 * Initializes the temporal cell pipeline using the specified template genome and audio output.
	 * All channels are included in the rendering pipeline.
	 *
	 * @param templateGenome the genome used to configure the scene during initialization
	 * @param output         the multi-channel audio output that receives rendered audio
	 */
	public void init(Genome<PackedCollection> templateGenome,
					 MultiChannelAudioOutput output) {
		init(templateGenome, output, null, AudioScene.DEFAULT_REALTIME_BUFFER_SIZE);
	}

	/**
	 * Initializes the temporal cell pipeline using the specified template genome, audio output,
	 * and an optional list of channel indices to include in rendering. Uses the default
	 * realtime buffer size.
	 *
	 * @param templateGenome the genome used to configure the scene during initialization
	 * @param output         the multi-channel audio output that receives rendered audio
	 * @param channels       the channel indices to include, or {@code null} for all channels
	 */
	public void init(Genome<PackedCollection> templateGenome,
					 MultiChannelAudioOutput output, List<Integer> channels) {
		init(templateGenome, output, channels, AudioScene.DEFAULT_REALTIME_BUFFER_SIZE);
	}

	/**
	 * Initializes the temporal cell pipeline using the specified template genome, audio output,
	 * an optional list of channel indices, and an explicit per-tick buffer size. Each call to
	 * {@code temporal.tick().get().run()} will advance exactly {@code bufferSize} frames, so
	 * downstream consumers (e.g. {@code StableDurationHealthComputation}) must use this same
	 * value as their iteration size.
	 *
	 * <p>A runner retained from an earlier {@code init(...)} call is destroyed before the
	 * template genome is enabled, so its frame buffer, compiled model, and render stream are
	 * released rather than left reachable only through the garbage collector. It is retired
	 * before {@link #enableGenome(Genome)} — not merely before the rebuild — because enabling
	 * the genome refreshes the scene (clearing pattern caches and automation data), and the
	 * old runner's render-ahead producer must be stopped by its {@code destroy()} before that
	 * refresh can run concurrently with a producer still reading those caches. It must be
	 * retired rather than kept as a fallback because building the replacement rebuilds the
	 * scene's single active cell graph ({@link AudioScene#getCells} and
	 * {@link AudioScene#prepareRenderBuffers} destroy the previous {@code activeCells}),
	 * so the old runner's captured cells cannot survive the rebuild regardless. The field
	 * is cleared before the rebuild, so a construction failure leaves the population with
	 * no runner (rather than a runner whose cells have already been destroyed underneath
	 * it) and a subsequent {@code init(...)} starts clean.</p>
	 *
	 * @param templateGenome the genome used to configure the scene during initialization
	 * @param output         the multi-channel audio output that receives rendered audio
	 * @param channels       the channel indices to include, or {@code null} for all channels
	 * @param bufferSize     number of frames advanced per tick of the realtime runner
	 */
	public void init(Genome<PackedCollection> templateGenome,
					 MultiChannelAudioOutput output, List<Integer> channels, int bufferSize) {
		if (temporal != null) {
			TemporalCellular previous = temporal;
			temporal = null;
			previous.destroy();
		}

		enableGenome(templateGenome);

		try {
			this.temporal = scene.runnerRealTime(output, channels, bufferSize);
		} finally {
			disableGenome();
		}
	}

	/**
	 * Returns the audio scene associated with this population.
	 *
	 * @return the managed {@link AudioScene}
	 */
	public AudioScene<?> getScene() {
		return scene;
	}

	@Override
	public List<Genome<PackedCollection>> getGenomes() { return pop; }

	/**
	 * Replaces the genome list for this population.
	 *
	 * @param pop the new list of genomes
	 */
	public void setGenomes(List<Genome<PackedCollection>> pop) { this.pop = pop; }

	@Override
	public TemporalCellular enableGenome(int index) {
		if (gcBeforeGenome) {
			System.gc();
		}
		enableGenome(getGenomes().get(index));
		temporal.reset();
		return temporal;
	}

	/**
	 * Enables the given genome as the active genome for the current evaluation,
	 * verifying that no other genome is already active.
	 *
	 * <p>The active-genome latch is recorded only after the scene has accepted
	 * the genome. A failed assignment (an incompatible genome, or a failure
	 * inside the scene's parameter refresh) therefore leaves this population
	 * ready for the next genome — previously the latch was set first, so one
	 * failed genome caused every later {@code enableGenome} in an optimizer
	 * batch to throw the already-active {@link IllegalStateException},
	 * flooding the log with latch errors that hid the one real failure.</p>
	 *
	 * <p>After a successful assignment the pattern cache epoch is advanced
	 * ({@link PatternLayerManager#invalidateCaches()}) so the previous genome's
	 * gathered note audio is released. This population swaps genomes repeatedly
	 * on a reused runner, so without the epoch advance each genome's cache
	 * entries stay pinned and device memory accumulates across the loop until
	 * the memory provider's cap is reached. The invalidation lives here — at the
	 * driver — rather than inside {@code AudioScene.assignGenome}, because the
	 * epoch is global to the JVM and most scene assignments must not flush the
	 * caches of every other scene in the process.</p>
	 *
	 * @param newGenome the genome to activate
	 * @throws IllegalStateException if a genome is already active
	 */
	private void enableGenome(Genome newGenome) {
		if (currentGenome != null) {
			throw new IllegalStateException(
					"A genome is already active; disableGenome must run before" +
					" another genome can be enabled");
		}

		scene.assignGenome((ProjectedGenome) newGenome);

		// TODO  Only required because PatternLayerManager caches are JVM-global;
		// TODO  a per-scene cache would make this step unnecessary here.
		PatternLayerManager.invalidateCaches();

		currentGenome = newGenome;
	}

	/**
	 * Ends the evaluation of the active genome: clears the active-genome latch, resets the
	 * runner (which stops its render-ahead producer) and releases the compiled batched pattern
	 * renderers the evaluation built.
	 *
	 * <p>A batched renderer is compiled for each render-window shape a render meets (note-count
	 * bucket, source length, window width), and holds its bound input buffers and its compiled
	 * dispatches, whose working memory is hundreds of megabytes on a device backend. The shapes
	 * follow from the arrangement, so every genome brings shapes the earlier ones did not, and
	 * the renderers are otherwise kept until the last scene in the process is destroyed. Scoring
	 * genome after genome on one reused runner therefore accumulated the renderers of every genome
	 * in the cycle, about a gigabyte or two per genome, until the memory provider's cap was
	 * reached. Releasing them here, once the producer has stopped, returns each genome's renderer
	 * memory when its evaluation ends; the next genome compiles the shapes it uses.</p>
	 *
	 * <p>Like the cache epoch advanced in {@link #enableGenome(Genome)}, the renderer cache is
	 * global to the process, which is why the release is made here, by the driver that knows a
	 * genome's evaluation has ended. A render of another scene that is under way is not
	 * disturbed: a renderer is released only between its dispatches, and a dispatch of that
	 * shape, including one that looked the released renderer up just before the release,
	 * compiles a new cached renderer. That other render does pay to recompile its shapes after
	 * each genome.</p>
	 */
	@Override
	public void disableGenome() {
		boolean evaluated = currentGenome != null;
		this.currentGenome = null;

		try {
			if (temporal != null) {
				temporal.reset();
			}
		} finally {
			// Only an evaluation that ended built renderers; this is also called with no genome active
			if (evaluated) BatchedPatternLayerRenderer.clearCompiledRenderers();
		}
	}

	/**
	 * Attempts to apply the given genome to the scene to verify compatibility. Returns
	 * {@code true} if the genome is valid for the current scene configuration.
	 *
	 * @param genome the genome to validate; may be {@code null}
	 * @return {@code true} if the genome can be applied without error, {@code false} otherwise
	 */
	public boolean validateGenome(Genome genome) {
		if (genome == null) return false;

		try {
			enableGenome(genome);
			return true;
		} catch (Exception e) {
			warn("Genome incompatible with current scene (" + e.getClass().getSimpleName() + ")");
			return false;
		} finally {
			disableGenome();
		}
	}

	@Override
	public int size() { return getGenomes().size(); }

	/**
	 * Builds a {@link Runnable} that iterates over all genomes in this population, generates
	 * audio output for a single channel and frame count, and reports results via the
	 * {@code output} consumer.
	 *
	 * @param channel      the audio channel index to generate audio for
	 * @param frames       the number of audio frames to generate per genome
	 * @param destinations supplier of output file path strings, or {@code null} for no file output
	 * @param output       consumer that receives a {@link GenerationResult} for each completed genome
	 * @return a {@link Runnable} that performs the generation when executed
	 *
	 * @see #generate(List, int, Supplier, Consumer)
	 */
	public Runnable generate(int channel, int frames, Supplier<String> destinations,
							 Consumer<GenerationResult> output) {
		return generate(List.of(channel), frames, destinations, output);
	}

	/**
	 * Builds a {@link Runnable} that iterates over all genomes in this population, generates
	 * audio output for the specified channels and frame count, and reports results via the
	 * {@code output} consumer.
	 *
	 * <p>The {@code channels} argument selects which scene channels are rendered through the
	 * real-time mixdown: a single-element list exercises the single-channel mixdown path, while
	 * {@code null} renders all channels through the full multi-channel path. This mirrors the
	 * channel selection accepted by {@link #init(Genome, MultiChannelAudioOutput, List, int)}
	 * and {@link AudioScene#runnerRealTime(MultiChannelAudioOutput, List, int)}.</p>
	 *
	 * <p>Genomes are rendered one after another on the thread that runs the returned
	 * {@link Runnable}. For each genome whose audio was written to a destination,
	 * {@code output} is called on that thread after the audio has been written and the
	 * genome disabled, and <em>before</em> the next genome is enabled. A consumer may
	 * therefore read the population's state for the result's genome (for example
	 * {@link GenerationResult#getGenome()}) knowing that no later genome has been
	 * assigned yet; callers rely on this order.</p>
	 *
	 * @param channels     the channel indices to render, or {@code null} for all channels
	 * @param frames       the number of audio frames to generate per genome
	 * @param destinations supplier of output file path strings, or {@code null} for no file output
	 * @param output       consumer that receives a {@link GenerationResult} for each completed genome
	 * @return a {@link Runnable} that performs the generation when executed
	 */
	public Runnable generate(List<Integer> channels, int frames, Supplier<String> destinations,
							 Consumer<GenerationResult> output) {
		return () -> {
			WaveOutput out = new WaveOutput(() ->
					Optional.ofNullable(destinations).map(s -> {
						outputPath = s.get();
						outputFile = new File(outputPath);
						return outputFile;
					}).orElse(null), 24, true);

			init(getGenomes().get(0), new MultiChannelAudioOutput(out), channels);

			int bufferSize = AudioScene.DEFAULT_REALTIME_BUFFER_SIZE;
			int bufferCount = (frames + bufferSize - 1) / bufferSize;
			Runnable setup = null;
			Runnable tick = null;

			for (int i = 0; i < getGenomes().size(); i++) {
				TemporalCellular cells = null;
				long start = System.currentTimeMillis();

				try {
					outputPath = null;
					cells = enableGenome(i);

					if (tick == null) {
						setup = cells.setup().get();
						tick = cells.tick().get();
					}

					log("Starting generation for genome " + i + " of " + getGenomes().size());
					setup.run();
					for (int b = 0; b < bufferCount; b++) {
						tick.run();
					}
				} finally {
					long generationTime = System.currentTimeMillis() - start;
					StableDurationHealthComputation.recordGenerationTime(frames, generationTime);

					out.write().get().run();

					out.reset();
					if (cells != null) cells.reset();

					disableGenome();

					if (outputPath != null)
						output.accept(new GenerationResult(outputPath, getGenomes().get(i), generationTime));
				}
			}
		};
	}


	/**
	 * Serializes all genomes in this population to the given output stream as JSON.
	 *
	 * @param s the output stream to write to
	 * @throws IOException if an I/O error occurs during serialization
	 */
	public void store(OutputStream s) throws IOException{
		store(getGenomes(), s);
	}

	@Override
	public void destroy() {
		Destroyable.super.destroy();
		if (temporal != null) temporal.destroy();
		temporal = null;
	}

	@Override
	public Console console() { return HealthCallable.console; }

	/**
	 * Immutable record of the result produced for a single genome during an audio generation run.
	 * It is delivered by {@link #generate(List, int, Supplier, Consumer)} before the next genome
	 * of the run is enabled.
	 */
	public static class GenerationResult {
		/** File system path where the generated audio was written. */
		private final String outputPath;

		/** The genome that was active when this audio was generated. */
		private final Genome<PackedCollection> genome;

		/** Wall-clock time in milliseconds taken to generate audio for this genome. */
		private final long generationTime;

		/**
		 * Creates a new generation result.
		 *
		 * @param outputPath     path to the generated audio file
		 * @param genome         the genome used during generation
		 * @param generationTime elapsed time in milliseconds for this genome's generation
		 */
		public GenerationResult(String outputPath, Genome<PackedCollection> genome, long generationTime) {
			this.outputPath = outputPath;
			this.genome = genome;
			this.generationTime = generationTime;
		}

		/**
		 * Returns the path to the generated audio output file.
		 *
		 * @return the output file path
		 */
		public String getOutputPath() {
			return outputPath;
		}

		/**
		 * Returns the genome that produced this result.
		 *
		 * @return the generating genome
		 */
		public Genome<PackedCollection> getGenome() {
			return genome;
		}

		/**
		 * Returns the wall-clock time taken to generate audio for this genome in milliseconds.
		 *
		 * @return generation time in milliseconds
		 */
		public long getGenerationTime() {
			return generationTime;
		}
	}

	/**
	 * Serializes the given list of genomes to the provided output stream as JSON.
	 *
	 * @param <G>     the gene value type
	 * @param genomes the genomes to serialize
	 * @param s       the output stream to write to
	 * @throws IOException if an I/O error occurs during serialization
	 */
	public static <G> void store(List<Genome<G>> genomes, OutputStream s) throws IOException {
		List<double[]> parameters = genomes.stream()
				.map(genome -> ((ProjectedGenome) genome).getParameters().toArray())
				.collect(Collectors.toList());

		new ObjectMapper().writeValue(s, parameters);
	}

	/**
	 * Deserializes a list of {@link Genome} instances from the given JSON input stream. Each
	 * entry is the {@code double[]} parameter array of a {@link ProjectedGenome}, from which the
	 * genome is reconstructed.
	 *
	 * @param in the input stream containing serialized genome JSON
	 * @return the deserialized list of genomes
	 * @throws IOException if an I/O error occurs during deserialization
	 */
	public static List<Genome<PackedCollection>> read(InputStream in) throws IOException {
		double[][] parameters = new ObjectMapper().readValue(in, double[][].class);

		return Arrays.stream(parameters)
				.map(params -> (Genome<PackedCollection>) new ProjectedGenome(PackedCollection.of(params)))
				.collect(Collectors.toList());
	}
}
