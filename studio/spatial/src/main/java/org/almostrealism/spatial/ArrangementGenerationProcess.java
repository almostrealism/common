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

package org.almostrealism.spatial;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.io.Console;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.heredity.Genome;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.optimize.PopulationEvaluationException;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.health.AudioHealthScore;
import org.almostrealism.studio.notes.SceneAudioNode;
import org.almostrealism.studio.optimize.AudioSceneOptimizer;
import org.almostrealism.studio.optimize.AudioScenePopulation;
import org.almostrealism.studio.persistence.MigrationClassLoader;

import java.beans.XMLDecoder;
import java.beans.XMLEncoder;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The arrangement generation process: runs {@link AudioSceneOptimizer} cycles over a
 * scene, attaches each delivered {@link AudioHealthScore} to its {@link GenomicNetwork}
 * record, and persists the records between runs. The process depends on no UI toolkit,
 * so an interactive client and a headless harness or test execute the identical flow,
 * observing score delivery, record attachment, and the persistence round trip.
 *
 * <p>Presentation concerns remain with the caller through the listener surface:
 * score attachment, per-cycle progress, completion, and errors are reported via the
 * configured callbacks, and record display names are produced by the configured
 * naming function.</p>
 */
public class ArrangementGenerationProcess implements ConsoleFeatures, Destroyable {

	/**
	 * How far the current optimization cycle has got: how many health
	 * evaluations it has delivered, out of how many it will deliver.
	 *
	 * <p>Both numbers describe the cycle in progress, not the run: a cycle
	 * evaluates the whole population, so a new cycle starts over at zero.</p>
	 *
	 * @param completed evaluations delivered so far this cycle
	 * @param total     evaluations the cycle will deliver in all
	 */
	public record Progress(int completed, int total) {
		/** Returns the evaluations this cycle has yet to deliver. */
		public int remaining() { return Math.max(0, total - completed); }

		/**
		 * Returns progress as a fraction of the cycle, or {@code 0.0} before
		 * the size of the cycle is known.
		 *
		 * <p>Capped at one. {@link #completed()} and {@link #total()} are left
		 * as they are, so a count that has outrun its total stays visible to
		 * anyone reading the numbers even though the fraction cannot show
		 * it.</p>
		 */
		public double fraction() {
			return total <= 0 ? 0.0 : Math.min(1.0, completed / (double) total);
		}

		/** Returns whether the size of the cycle is known yet. */
		public boolean isKnown() { return total > 0; }
	}

	/**
	 * Default number of top-scoring networks carried unchanged into the next
	 * optimization cycle.
	 *
	 * <p>One is the smallest positive elite count, and it is what the reported
	 * defect needs: a cycle used to be able to discard the best-scoring network
	 * entirely, replacing it with a far weaker newcomer. Carrying one elite
	 * guarantees the single best network always survives a cycle, which also makes
	 * a {@link #retainBest(int) trim-to-best} durable rather than undone by the
	 * next cycle. In the small populations these runs use (on the order of ten
	 * networks) one is deliberately conservative: it protects the best result while
	 * leaving the rest of the population free for breeding and fresh exploration. A
	 * caller wanting more protection raises it with {@link #setEliteCount(int)}.</p>
	 */
	public static final int DEFAULT_ELITE_COUNT = 1;

	/** Destination for persisted population records. */
	private final String networksFile;

	/**
	 * The population records, one per genome, carrying scores once delivered.
	 *
	 * <p>Guarded by {@link #recordLock}. The list is rebuilt on the thread
	 * running the evaluations and read by whatever thread is displaying it, so
	 * it is never handed out: {@link #getNetworks()} returns a snapshot. Every
	 * rebuild is a single action under the lock, so a reader sees the records
	 * as they were before it or as they are after it, never midway through.</p>
	 */
	private final List<GenomicNetwork> networks;

	/** Guards {@link #networks} against the reader and the writer overlapping. */
	private final Object recordLock = new Object();

	/**
	 * The record whose audio is being rendered right now, or {@code null}
	 * between evaluations.
	 */
	private volatile GenomicNetwork rendering;

	/** The cloned scene the current run renders with. */
	private AudioScene<?> localScene;

	/** The optimizer for the current run. */
	private AudioSceneOptimizer optimizer;

	/** Number of completed optimization cycles. */
	private int iterationCount;

	/**
	 * Number of top-scoring networks carried unchanged into the next optimization
	 * cycle. Applied to the optimizer in {@link #prepare}. Defaults to
	 * {@link #DEFAULT_ELITE_COUNT}.
	 */
	private int eliteCount = DEFAULT_ELITE_COUNT;

	/** Health evaluations delivered so far in the current cycle. */
	private volatile int completedThisCycle;

	/** Produces display names for records (used for their audio nodes). */
	private Function<GenomicNetwork, String> networkNaming;

	/** Receives wave detail metadata from each health evaluation, or {@code null}. */
	private Consumer<WaveDetails> waveDetailsProcessor;

	/** Notified after a delivered score is attached to its record, or {@code null}. */
	private BiConsumer<GenomicNetwork, AudioHealthScore> scoreListener;

	/** Receives evaluation errors, or {@code null} to log them here. */
	private Consumer<Exception> errorListener;

	/** Invoked at the start of each optimization cycle, or {@code null}. */
	private Runnable cycleListener;

	/** Invoked when each optimization cycle completes, or {@code null}. */
	private Runnable completionListener;

	/** Notified when rendering moves to another record, or {@code null}. */
	private Consumer<GenomicNetwork> renderListener;

	/**
	 * Creates a process persisting population records to the given file.
	 *
	 * @param networksFile destination for persisted records
	 */
	public ArrangementGenerationProcess(String networksFile) {
		this.networksFile = networksFile;
		this.networks = new ArrayList<>();
		this.networkNaming = n -> "Network " + n.getIndex();
	}

	/** Sets the display-name function used when creating record audio nodes. */
	public void setNetworkNaming(Function<GenomicNetwork, String> networkNaming) {
		this.networkNaming = networkNaming;
	}

	/** Sets the consumer of wave detail metadata produced during health evaluation. */
	public void setWaveDetailsProcessor(Consumer<WaveDetails> waveDetailsProcessor) {
		this.waveDetailsProcessor = waveDetailsProcessor;
	}

	/** Sets the listener notified after each delivered score attaches to its record. */
	public void setScoreListener(BiConsumer<GenomicNetwork, AudioHealthScore> scoreListener) {
		this.scoreListener = scoreListener;
	}

	/** Sets the receiver of evaluation errors. */
	public void setErrorListener(Consumer<Exception> errorListener) {
		this.errorListener = errorListener;
	}

	/** Sets the callback invoked at the start of each optimization cycle. */
	public void setCycleListener(Runnable cycleListener) {
		this.cycleListener = cycleListener;
	}

	/** Sets the callback invoked when each optimization cycle completes. */
	public void setCompletionListener(Runnable completionListener) {
		this.completionListener = completionListener;
	}

	/**
	 * Sets the listener notified when rendering moves to another record, with
	 * the record now being rendered, or {@code null} when a cycle has finished
	 * and nothing is being rendered.
	 */
	public void setRenderListener(Consumer<GenomicNetwork> renderListener) {
		this.renderListener = renderListener;
	}

	/**
	 * Returns the records as they stand, as an immutable snapshot.
	 *
	 * <p>The records themselves are shared - a score delivered later attaches
	 * to the record a caller is already holding - but the list is not. The
	 * process rebuilds its list whenever it falls out of step with the
	 * population, so a caller keeping the returned list would be reading a set
	 * of records that is no longer being written to. Ask again rather than
	 * remembering the answer.</p>
	 *
	 * @return the records at the moment of the call
	 */
	public List<GenomicNetwork> getNetworks() {
		synchronized (recordLock) {
			return List.copyOf(networks);
		}
	}

	/**
	 * Returns the record whose audio is being rendered right now, or
	 * {@code null} when nothing is.
	 *
	 * <p>Evaluations run one at a time, so at most one record is ever being
	 * rendered. During a cycle this is non-null; it returns to {@code null}
	 * when the cycle finishes.</p>
	 *
	 * @return the record being rendered, or {@code null}
	 */
	public GenomicNetwork getRendering() { return rendering; }

	/**
	 * Returns how far the current cycle has got.
	 *
	 * <p>Read this rather than counting scored records. The two are not the
	 * same number: a delivered score attaches to every record carrying its
	 * signature, and the record list is replaced outright whenever it falls out
	 * of step with the population, so a caller holding an earlier list would be
	 * counting something no longer being written to.</p>
	 *
	 * @return the progress of the cycle in progress
	 */
	public Progress getProgress() {
		return new Progress(completedThisCycle, cycleSize());
	}

	/**
	 * Returns how many health evaluations a cycle delivers, which is one per
	 * member of the population being optimized.
	 *
	 * <p>Falls back to the number of records before a run has been prepared,
	 * when there is no population to ask, and reports zero when neither is
	 * known rather than inventing a total.</p>
	 *
	 * @return the number of evaluations in a cycle
	 */
	private int cycleSize() {
		if (optimizer != null && optimizer.getPopulation() != null) {
			return optimizer.getPopulation().size();
		}

		synchronized (recordLock) {
			return networks.size();
		}
	}

	/**
	 * Replaces the population records, for callers that manage the record list
	 * directly (trimming, reordering).
	 *
	 * <p>The records are copied in. The caller's list stays its own, and may be
	 * the snapshot {@link #getNetworks()} returned, so this is safe to call with
	 * a list derived from the process's own records.</p>
	 *
	 * @param networks the records to adopt
	 */
	public void setNetworks(List<GenomicNetwork> networks) {
		replaceRecords(new ArrayList<>(networks));
	}

	/**
	 * Reduces the population to the {@code count} highest-scoring records, removing
	 * the rest. A caller trimming a population this way keeps its best members rather
	 * than whichever happen to come first in the list.
	 *
	 * <p>Records rank by their {@link GenomicNetwork#getHealthScore() health score}
	 * (its {@link AudioHealthScore#getScore() score}), highest first. A record with no
	 * score yet ranks below every scored one, so unscored records are dropped before
	 * any scored record is. Records of equal rank are kept in the order they occupy
	 * now, so a record earlier in the current list outranks a later one carrying the
	 * same score (and both unscored records tie by position).</p>
	 *
	 * <p>The kept records stay in their existing relative order: this trims the
	 * population, it does not reorder it into score order. The change is applied
	 * through {@link #setNetworks(List)} and so, like any other in-memory
	 * replacement of the population, does not itself persist: a caller that wants
	 * the trimmed population written to disk saves it with {@link #saveNetworks()}
	 * afterwards, exactly as after any other replacement.</p>
	 *
	 * <p>The read, the ranking, and the replacement happen as one action under the
	 * record lock, so a concurrent replacement of the whole list - a
	 * {@link #refreshNetworks()} or another {@link #setNetworks(List)} - cannot slip
	 * between the snapshot and the write and be overwritten by a trim of a now-stale
	 * list. The lock guards the record list, not the records: it does not make an
	 * in-flight score attachment atomic with the trim. A score that an evaluation is
	 * in the middle of delivering attaches to its record object whether or not the
	 * trim keeps that record, and an unscored record ranks last, so a trim racing a
	 * delivery can drop the very record the score is about to land on. Trimming is
	 * therefore a between-evaluations operation - which is also when the record list
	 * is stable, since {@link #refreshNetworks()} rebuilds it once per cycle - not one
	 * to call against a population an active run is still scoring.</p>
	 *
	 * @param count how many of the best-scoring records to keep; at or above the
	 *              current population size this leaves the population unchanged, and
	 *              zero empties it
	 * @throws IllegalArgumentException if {@code count} is negative
	 */
	public void retainBest(int count) {
		if (count < 0) {
			throw new IllegalArgumentException("count must not be negative (was " + count + ")");
		}

		synchronized (recordLock) {
			List<GenomicNetwork> snapshot = getNetworks();
			if (count >= snapshot.size()) return;

			List<Integer> ranked = new ArrayList<>();
			for (int i = 0; i < snapshot.size(); i++) ranked.add(i);

			// Rank by score descending - an unscored record sits at negative infinity, so
			// below every scored one - and break ties by current position, earliest first.
			ranked.sort(Comparator.comparingDouble((Integer i) -> snapshot.get(i).getScoreValue())
					.reversed().thenComparingInt(i -> i));

			Set<Integer> keep = new HashSet<>(ranked.subList(0, count));

			List<GenomicNetwork> retained = new ArrayList<>();
			for (int i = 0; i < snapshot.size(); i++) {
				if (keep.contains(i)) retained.add(snapshot.get(i));
			}

			setNetworks(retained);
		}
	}

	/**
	 * Adopts a new set of records as one action, so a reader never sees the
	 * list part-way through being rebuilt.
	 *
	 * @param replacement the records to adopt, already detached from any caller
	 */
	private void replaceRecords(List<GenomicNetwork> replacement) {
		synchronized (recordLock) {
			networks.clear();
			networks.addAll(replacement);
		}
	}

	/**
	 * Returns the number of top-scoring networks carried unchanged into the next
	 * optimization cycle.
	 *
	 * @return the elite count
	 */
	public int getEliteCount() { return eliteCount; }

	/**
	 * Sets the number of top-scoring networks carried unchanged into the next
	 * optimization cycle. Takes effect on the next {@link #prepare}.
	 *
	 * @param eliteCount the elite count; must not be negative
	 * @throws IllegalArgumentException if {@code eliteCount} is negative
	 */
	public void setEliteCount(int eliteCount) {
		if (eliteCount < 0) {
			throw new IllegalArgumentException("eliteCount must not be negative (was " + eliteCount + ")");
		}

		this.eliteCount = eliteCount;
	}

	/** Returns the optimizer for the current run, or {@code null} before {@link #prepare}. */
	public AudioSceneOptimizer getOptimizer() { return optimizer; }

	/** Returns the cloned scene for the current run, or {@code null} before {@link #prepare}. */
	public AudioScene<?> getLocalScene() { return localScene; }

	/** Returns the number of completed optimization cycles. */
	public int getIterationCount() { return iterationCount; }

	/**
	 * Persists the current records, then builds an optimizer over a clone of the
	 * given scene and wires score delivery, error, and cycle callbacks. The
	 * optimizer carries {@link #getEliteCount()} top-scoring networks unchanged into
	 * each cycle, so the best networks are not discarded by a cycle, and keeps the
	 * population at the size it has now (the number of saved records with a genome)
	 * through every cycle of the run: breeding yields fewer children than parents, so
	 * without a target the population would dwindle cycle by cycle, and the shared
	 * default target ({@link org.almostrealism.optimize.PopulationOptimizer#popSize}) is
	 * far larger than the populations these runs evolve. The optimizer is
	 * available from {@link #getOptimizer()} for configuration before {@link #run()}.
	 *
	 * <p>Finally calls {@code optimizer.init()} to wire the master output file
	 * and the per-channel stem files on the health computation. Without this
	 * step every rendered arrangement reports no stems, because the stem
	 * {@link org.almostrealism.audio.WaveOutput}s resolve to a null file and
	 * never record a path for the health score to carry. The standalone runner
	 * ({@link AudioSceneOptimizer#run}) calls this immediately after
	 * {@link AudioSceneOptimizer#build} for the same reason.</p>
	 *
	 * <p>A run left from an earlier {@code prepare} is released first
	 * ({@link #releaseRun()}), so preparing a fresh run does not leave the
	 * previous run's optimizer — and the reused realtime runner, compiled
	 * models, and render buffers it holds — reachable only through the garbage
	 * collector. Those buffers are pinned by the compiled operations that refer
	 * to them, so the collector cannot reclaim them; each prepared-but-abandoned
	 * run would otherwise hold its full device footprint until {@link #destroy()},
	 * and a client running one cycle after another would accumulate a run's worth
	 * of device memory per cycle until the memory provider's cap is reached.</p>
	 *
	 * @param scene  the scene to optimize (cloned; the original is untouched)
	 * @param cycles the number of optimization cycles for {@link #run()}
	 * @throws IOException if the records cannot be persisted
	 */
	public void prepare(AudioScene<?> scene, int cycles) throws IOException {
		int populationSize = saveNetworks();

		releaseRun();

		localScene = scene.clone();
		optimizer = AudioSceneOptimizer.build(localScene, cycles);
		optimizer.setEliteCount(eliteCount);
		optimizer.setTargetPopulationSize(populationSize);
		if (waveDetailsProcessor != null)
			optimizer.setWaveDetailsProcessor(waveDetailsProcessor);
		optimizer.setHealthListener(this::attachScore);
		optimizer.setEvaluationListener(signature -> {
			if (signature == null) {
				endRender();
			} else {
				beginRender(signature);
			}
		});
		if (errorListener != null) optimizer.setErrorListener(errorListener);
		optimizer.setCycleListener(() -> {
			completedThisCycle = 0;
			if (cycleListener != null) cycleListener.run();
		});
		optimizer.setPopulationReadyListener(this::refreshNetworks);
		optimizer.setCompletionListener(() -> {
			iterationCount++;
			if (completionListener != null) completionListener.run();
		});

		optimizer.init();
	}

	/**
	 * Runs the prepared optimizer, then persists and reloads the records so the
	 * process ends in the same state a fresh session would load.
	 *
	 * <p>Before persisting, the records are brought into the order of the optimizer's
	 * final population, which the last cycle left in descending health order. The
	 * records were last rebuilt before that cycle scored anything, so they still hold
	 * the pre-scoring order (carried elites first, then children); persisting them in
	 * that order would overwrite the health-ordered population file, and the next run
	 * would carry whichever genome came first rather than the best one.</p>
	 *
	 * <p>A cycle that finishes with some genomes left unscored reports it with a
	 * {@link PopulationEvaluationException}. The scores the other genomes received are
	 * persisted all the same, before that exception is rethrown, so the networks the
	 * cycle did score are kept rather than lost with the failure.</p>
	 *
	 * @throws IOException if the records cannot be persisted
	 * @throws PopulationEvaluationException once the records are persisted, when the
	 *         last cycle run could not score every genome
	 */
	public void run() throws IOException {
		PopulationEvaluationException unscored = null;

		try {
			optimizer.run();
		} catch (PopulationEvaluationException e) {
			unscored = e;
		}

		refreshNetworks();
		saveNetworks();
		loadNetworks();

		if (unscored != null) throw unscored;
	}

	/**
	 * Convenience for {@link #prepare} followed by {@link #run()}.
	 *
	 * @param scene  the scene to optimize
	 * @param cycles the number of optimization cycles
	 * @throws IOException if the records cannot be persisted
	 */
	public void iterate(AudioScene<?> scene, int cycles) throws IOException {
		prepare(scene, cycles);
		run();
	}

	/**
	 * Attaches a delivered health score to the record whose genome carries the
	 * given signature. Delivery is logged before anything else so a failure in
	 * attachment can never make the delivery itself invisible; records without
	 * a genome are skipped rather than treated as fatal, and a score matching
	 * no record is reported.
	 *
	 * @param signature the delivered genome signature
	 * @param score     the delivered health score
	 */
	protected void attachScore(String signature, AudioHealthScore score) {
		completedThisCycle++;

		log("scoreStems=" + (score.getStems() == null ?
				"null" : score.getStems().size()) + " signature=" + signature
				+ " completed=" + completedThisCycle + "/" + cycleSize());

		GenomicNetwork matched = null;

		for (GenomicNetwork g : recordsFor(signature)) {
			g.setHealthScore(score);

			SceneAudioNode node = new SceneAudioNode(g.getKey(),
					networkNaming.apply(g), localScene, null);
			node.setRange(0, localScene.getTotalMeasures());
			g.setSceneAudioNode(node);

			matched = g;
		}

		if (matched == null) {
			warn("No record found for generated health score " + signature);
		}

		if (scoreListener != null) scoreListener.accept(matched, score);
	}

	/**
	 * Records that the genome carrying the given signature is now being
	 * rendered, and notifies the render listener.
	 *
	 * <p>The records are already in step with the population by this point: they
	 * are rebuilt once per cycle at the population-ready hook, before the first
	 * render. A signature with no record here therefore names no genome in the
	 * current population, and is reported rather than silently rebuilding.</p>
	 *
	 * @param signature the signature of the genome being rendered
	 */
	protected void beginRender(String signature) {
		GenomicNetwork record = recordsFor(signature).stream()
				.findFirst().orElse(null);

		if (record == null) {
			warn("No record found for rendering genome " + signature);
		}

		rendering = record;
		if (renderListener != null) renderListener.accept(record);
	}

	/**
	 * Marks rendering as finished, so nothing is reported as in progress
	 * between cycles.
	 */
	protected void endRender() {
		rendering = null;
		if (renderListener != null) renderListener.accept(null);
	}

	/**
	 * Returns the records carrying the given genome signature.
	 *
	 * <p>The records are brought into step with the population once per cycle, by
	 * {@link #refreshNetworks()} at the population-ready hook, before any score
	 * or render of the cycle. This method therefore only reads: it never rebuilds,
	 * so a score already delivered this cycle is never discarded to answer a later
	 * one. A signature that matches no record is one that truly names no genome in
	 * the current population, which is what the callers report.</p>
	 *
	 * @param signature the genome signature to look for
	 * @return the records carrying it, empty if none does
	 */
	private List<GenomicNetwork> recordsFor(String signature) {
		return getNetworks().stream()
				.filter(g -> g.getGenome() != null &&
						Objects.equals(g.getGenome().signature(), signature))
				.collect(Collectors.toList());
	}

	/**
	 * Rebuilds the records from the optimizer's current population, one record per
	 * genome, keeping the record a carried-over genome already has - and its score -
	 * and creating a fresh record for every genome new to this cycle.
	 *
	 * <p>Called once at the start of each cycle, through the optimizer's
	 * population-ready hook, once the population the cycle will evaluate is final
	 * (after breeding, or after loading when breeding is disabled) and before its
	 * first score or render. Because the records then already match the population
	 * being scored, no rebuild happens mid-cycle, so every score the cycle delivers
	 * attaches to a record and survives to the end of the cycle. {@link #run()} calls
	 * it once more after the last cycle, so the records take the health order the
	 * cycle left the population in before they are persisted. Without a population
	 * (an optimizer that has not yet read or bred one) the records are left as they
	 * are.</p>
	 *
	 * <p>A genome the optimizer carries over unchanged (an
	 * {@link org.almostrealism.optimize.PopulationOptimizer#getEliteCount() elite})
	 * keeps the record it already had, matched by genome signature, so its delivered
	 * score is not discarded only to be recomputed: the record a caller is already
	 * holding stays scored across the rebuild. Records are matched by signature and
	 * each existing record is reused at most once, so a population carrying two
	 * genomes of the same signature reuses one existing record and builds the other
	 * fresh. A record whose genome is no longer in the population is dropped, and the
	 * scores dropped this way are the previous cycle's genomes that did not survive
	 * it.</p>
	 */
	public void refreshNetworks() {
		if (optimizer == null) return;

		AudioScenePopulation population = (AudioScenePopulation) optimizer.getPopulation();
		if (population == null) return;

		synchronized (recordLock) {
			Map<String, Deque<GenomicNetwork>> existing = new HashMap<>();
			for (GenomicNetwork record : networks) {
				if (record.getGenome() != null) {
					existing.computeIfAbsent(record.getGenome().signature(),
							s -> new ArrayDeque<>()).add(record);
				}
			}

			List<GenomicNetwork> rebuilt = new ArrayList<>();
			for (Genome<PackedCollection> genome : population.getGenomes()) {
				Deque<GenomicNetwork> matches = existing.get(genome.signature());
				GenomicNetwork record = matches == null ? null : matches.poll();

				if (record == null) {
					record = new GenomicNetwork(rebuilt.size(), genome);
				} else {
					record.setIndex(rebuilt.size());
					record.setGenome(genome);
				}

				rebuilt.add(record);
			}

			networks.clear();
			networks.addAll(rebuilt);
		}
	}

	/**
	 * Loads the persisted records, replacing the current list. A missing file
	 * yields an empty list; a failure to decode is reported rather than being
	 * silently indistinguishable from a fresh start.
	 */
	public void loadNetworks() {
		if (!new File(networksFile).exists()) {
			replaceRecords(new ArrayList<>());
			return;
		}

		try (FileInputStream in = new FileInputStream(networksFile);
			 InputStream migrated = MigrationClassLoader.migrateStream(in);
			 XMLDecoder dec = new XMLDecoder(migrated)) {
			List<GenomicNetwork> loaded = (List<GenomicNetwork>) dec.readObject();
			replaceRecords(loaded);

			log("loadedNetworks=" + loaded.size() +
					" scoredNetworks=" + loaded.stream()
							.filter(g -> g.getHealthScore() != null).count() +
					" stemNetworks=" + loaded.stream()
							.filter(g -> g.getHealthScore() != null &&
									g.getHealthScore().getStems() != null &&
									!g.getHealthScore().getStems().isEmpty()).count());
		} catch (Exception e) {
			warn("Unable to load population records from " + networksFile, e);
			replaceRecords(new ArrayList<>());
		}
	}

	/**
	 * Persists the current records, and mirrors their genomes into the shared
	 * population file that {@link AudioSceneOptimizer} reads its population from,
	 * so the next run evaluates the genomes these records describe.
	 *
	 * @return how many genomes were written to the population file, which is the size of
	 *         the population the next run starts from
	 * @throws IOException if the records cannot be written
	 */
	public int saveNetworks() throws IOException {
		List<GenomicNetwork> saved = getNetworks();

		try (FileOutputStream out = new FileOutputStream(networksFile);
			 XMLEncoder enc = new XMLEncoder(out)) {
			enc.writeObject(new ArrayList<>(saved));
		}

		List<Genome<PackedCollection>> genomes = saved.stream()
				.map(GenomicNetwork::getGenome)
				.filter(Objects::nonNull)
				.collect(Collectors.toList());
		AudioScenePopulation.store(genomes, new FileOutputStream(AudioSceneOptimizer.POPULATION_FILE));
		return genomes.size();
	}

	@Override
	public void destroy() {
		releaseRun();
	}

	/**
	 * Releases the resources of the current run: the optimizer (and the population,
	 * reused realtime runner, compiled models, and render buffers it owns) and the
	 * cloned scene. Both are released and cleared, so this is safe to call before
	 * every run is prepared and again at teardown, and is a no-op when no run is
	 * held.
	 *
	 * <p>The release is explicit rather than left to the garbage collector because
	 * the compiled operations of a run pin the device buffers they refer to, which
	 * keeps the collector from reclaiming an abandoned run's memory.</p>
	 */
	private void releaseRun() {
		AudioSceneOptimizer released = optimizer;
		AudioScene<?> scene = localScene;
		optimizer = null;
		localScene = null;

		try {
			if (released != null) released.destroy();
		} finally {
			if (scene != null) scene.destroy();
		}
	}

	@Override
	public Console console() { return CellFeatures.console; }
}
