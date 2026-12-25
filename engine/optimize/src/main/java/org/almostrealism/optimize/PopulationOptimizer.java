/*
 * Copyright 2021 Michael Murray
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

package org.almostrealism.optimize;

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Generated;
import org.almostrealism.CodeFeatures;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.heredity.Genome;
import org.almostrealism.heredity.GenomeBreeder;
import org.almostrealism.io.Console;
import org.almostrealism.time.Temporal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Evolutionary optimizer that evolves a population of genomes through fitness-based selection and breeding.
 * <p>
 * {@code PopulationOptimizer} implements a genetic algorithm framework for evolving populations
 * of genomes. Each generation, organisms are evaluated for fitness, sorted by score, and the
 * best performers are bred to create offspring for the next generation.
 * </p>
 *
 * <h2>Evolutionary Process</h2>
 * <p>
 * The evolutionary loop consists of:
 * </p>
 * <ol>
 *   <li>Fitness evaluation - All genomes are evaluated using {@link HealthComputation}</li>
 *   <li>Selection - Genomes are sorted by fitness score</li>
 *   <li>Breeding - Top performers are combined using {@link GenomeBreeder}</li>
 *   <li>Population refresh - Low performers are replaced with fresh random genomes</li>
 * </ol>
 *
 * <h2>Configuration</h2>
 * <p>
 * Key static configuration parameters:
 * </p>
 * <ul>
 *   <li>{@link #popSize} - Target population size (default: 100)</li>
 *   <li>{@link #maxChildren} - Maximum offspring per generation (default: 110% of popSize)</li>
 *   <li>{@link #THREADS} - Parallel fitness evaluation threads (default: 1)</li>
 *   <li>{@link #enableBreeding} - Whether to breed genomes (default: true)</li>
 *   <li>{@link #lowestHealth} - Minimum fitness threshold for survival (default: 0.0)</li>
 * </ul>
 *
 * <h2>Offspring Potential</h2>
 * <p>
 * Each parent pair has probabilistic chances of producing multiple offspring:
 * </p>
 * <ul>
 *   <li>First offspring - Always produced</li>
 *   <li>Second offspring - Probability: {@link #secondaryOffspringPotential} (default: 25%)</li>
 *   <li>Third offspring - Probability: {@link #tertiaryOffspringPotential} (default: 25%)</li>
 *   <li>Fourth offspring - Probability: {@link #quaternaryOffspringPotential} (default: 25%)</li>
 * </ul>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * // Create optimizer with required components
 * PopulationOptimizer<Gene, Organism, NeuralNetwork, HealthScore> optimizer =
 *     new PopulationOptimizer<>(
 *         () -> new AccuracyHealthComputation(),  // Fitness evaluator
 *         genomes -> new NetworkPopulation(genomes),  // Population constructor
 *         () -> new CrossoverBreeder(),           // Breeding strategy
 *         () -> () -> randomGenome()              // Random genome generator
 *     );
 *
 * // Configure
 * PopulationOptimizer.popSize = 200;
 * PopulationOptimizer.THREADS = 8;
 *
 * // Set initial population
 * optimizer.setPopulation(initialPopulation);
 *
 * // Set listeners
 * optimizer.setHealthListener((signature, score) ->
 *     log("Genome " + signature + ": " + score.getScore())
 * );
 *
 * // Run evolution for multiple generations
 * for (int gen = 0; gen < 50; gen++) {
 *     optimizer.iterate();
 *     log("Generation " + gen +
 *         ": avg=" + optimizer.getAverageScore() +
 *         ", max=" + optimizer.getMaxScore());
 * }
 * }</pre>
 *
 * @param <G> the gene type stored in genomes
 * @param <T> unused type parameter (for compatibility)
 * @param <O> the organism type produced when genomes are enabled
 * @param <S> the health score type returned by fitness evaluations
 *
 * @see Population
 * @see HealthComputation
 * @see GenomeBreeder
 * @see Genome
 *
 * @author Michael Murray
 */
public class PopulationOptimizer<G, T, O extends Temporal, S extends HealthScore> implements Generated<Supplier<Genome<G>>, PopulationOptimizer>, CodeFeatures {
	/** Number of parallel threads for fitness evaluation (default: 1). */
	public static int THREADS = 1;

	/** Enables verbose logging of evolutionary progress. */
	public static boolean enableVerbose = false;

	/** Enables detailed genome display in logs. */
	public static boolean enableDisplayGenomes = false;

	/** Enables breeding between genomes; set to false to skip breeding phase. */
	public static boolean enableBreeding = true;

	/** Optional target genome index for focused evaluation (testing purposes). */
	public static OptionalInt targetGenome = OptionalInt.empty();

	/** Target population size (default: 100). */
	public static int popSize = 100;

	/** Maximum number of offspring per generation (default: 110% of popSize). */
	public static int maxChildren = (int) (popSize * 1.10);

	/** Probability of producing a second offspring from a parent pair (default: 0.25). */
	public static double secondaryOffspringPotential = 0.25;

	/** Probability of producing a third offspring from a parent pair (default: 0.25). */
	public static double tertiaryOffspringPotential = 0.25;

	/** Probability of producing a fourth offspring from a parent pair (default: 0.25). */
	public static double quaternaryOffspringPotential = 0.25;

	/** Minimum fitness score required for a genome to survive to the next generation (default: 0.0). */
	public static double lowestHealth = 0.0;

	/** The current population of genomes being evolved. */
	private Population<G, O> population;

	/**
	 * Number of top-ranked genomes carried unchanged into the next generation
	 * (elitism). Defaults to {@code 0}, which disables elitism and reproduces the
	 * purely generational behavior. This is a property of the optimizer instance,
	 * not a static global: each optimizer is configured independently by whoever
	 * builds it.
	 */
	private int eliteCount = 0;

	/**
	 * The size {@link #iterate()} keeps the population at, for this optimizer only;
	 * {@code 0} (the default) means the shared {@link #popSize}.
	 */
	private int targetPopulationSize = 0;

	/** Function that constructs a new population from a list of genomes. */
	private Function<List<Genome<G>>, Population> children;

	/** Supplier for creating new genome generator instances. */
	private final Supplier<Supplier<Genome<G>>> generatorSupplier;

	/** The current genome generator; lazily created from {@link #generatorSupplier}. */
	private Supplier<Genome<G>> generator;

	/** Supplier for creating health computation instances. */
	private final Supplier<HealthComputation<O, S>> healthSupplier;

	/** The active health computation used for fitness evaluation. */
	private HealthComputation<O, S> health;

	/** Supplier for creating genome breeder instances used in the breeding phase. */
	private final Supplier<GenomeBreeder<G>> breeder;

	/** Optional listener called with genome signature and score after each evaluation. */
	private BiConsumer<String, S> healthListener;

	/** Optional listener called with a genome's signature as its evaluation begins. */
	private Consumer<String> evaluationListener;

	/** Optional listener called when a fitness evaluation throws an exception. */
	private Consumer<Exception> errorListener;

	/** Aggregator that collects fitness scores for the current generation's statistics. */
	private HealthScoring scoring;

	/**
	 * Creates a population optimizer without an initial population.
	 * <p>
	 * Use {@link #setPopulation(Population)} to set the initial population before calling
	 * {@link #iterate()}.
	 * </p>
	 *
	 * @param h         supplier for health computation instances
	 * @param children  function to create a new population from a list of genomes
	 * @param breeder   supplier for genome breeder instances
	 * @param generator supplier for random genome generators
	 */
	public PopulationOptimizer(Supplier<HealthComputation<O, S>> h,
							   Function<List<Genome<G>>, Population> children,
							   Supplier<GenomeBreeder<G>> breeder, Supplier<Supplier<Genome<G>>> generator) {
		this(null, h, children, breeder, generator);
	}

	/**
	 * Creates a population optimizer with an initial population.
	 *
	 * @param p         the initial population; may be null (set later via {@link #setPopulation(Population)})
	 * @param h         supplier for health computation instances
	 * @param children  function to create a new population from a list of genomes
	 * @param breeder   supplier for genome breeder instances
	 * @param generator supplier for random genome generators
	 */
	public PopulationOptimizer(Population<G, O> p, Supplier<HealthComputation<O, S>> h,
							   Function<List<Genome<G>>, Population> children,
							   Supplier<GenomeBreeder<G>> breeder, Supplier<Supplier<Genome<G>>> generator) {
		this.population = p;
		this.healthSupplier = h;
		this.children = children;
		this.breeder = breeder;
		this.generatorSupplier = generator;
	}

	/**
	 * Sets the population to be evolved.
	 *
	 * @param population the population of genomes
	 */
	public void setPopulation(Population<G, O> population) { this.population = population; }

	/**
	 * Returns the current population.
	 *
	 * @return the population of genomes
	 */
	public Population<G, O> getPopulation() { return this.population; }

	/**
	 * Returns the number of top-ranked genomes carried unchanged into the next
	 * generation.
	 *
	 * @return the elite count; {@code 0} disables elitism
	 */
	public int getEliteCount() { return eliteCount; }

	/**
	 * Sets the number of top-ranked genomes to carry unchanged into the next
	 * generation (elitism).
	 * <p>
	 * The elites are the leading genomes of the population as breeding begins. After
	 * any prior {@link #iterate()} - and for a population loaded already in health
	 * order - the population is in descending health order at that point, so those
	 * leading {@code eliteCount} genomes are the best scoring. A freshly initialized
	 * population that has never been evaluated is instead in its initial order; its
	 * leading genomes are then carried as they stand, which sidelines nothing because
	 * no genome has a score yet. Those genome objects are carried into the next
	 * generation unchanged - keeping their identity, so a consumer tracking a genome
	 * (and the record and score it holds) across generations can recognize them - and
	 * the remaining slots are filled with children and fresh genomes exactly as
	 * without elitism. This guarantees the best genomes, once evaluated, are never
	 * discarded by a generation.
	 * </p>
	 * <p>
	 * The count is clamped at use to what the generation can actually carry: no
	 * more than the population holds and no more than the
	 * {@link #getTargetPopulationSize() target size}. A count that
	 * exceeds the population leaves no room for children or fresh genomes, so the
	 * whole next generation is the carried elites. A count of {@code 0} disables
	 * elitism. Elitism does not skip fitness evaluation: {@link #iterate()} still
	 * evaluates the whole next generation, so a carried genome is re-scored (to the
	 * same value for a deterministic health computation) - the guarantee is genome
	 * survival, not avoided computation.
	 * </p>
	 *
	 * @param eliteCount the number of elites to carry; must not be negative
	 * @throws IllegalArgumentException if {@code eliteCount} is negative
	 */
	public void setEliteCount(int eliteCount) {
		if (eliteCount < 0) {
			throw new IllegalArgumentException("eliteCount must not be negative (was " + eliteCount + ")");
		}

		this.eliteCount = eliteCount;
	}

	/**
	 * Returns the size {@link #iterate()} keeps the population at: the size set with
	 * {@link #setTargetPopulationSize(int)}, or the shared {@link #popSize} when none was set.
	 *
	 * @return the target population size
	 */
	public int getTargetPopulationSize() {
		return targetPopulationSize > 0 ? targetPopulationSize : popSize;
	}

	/**
	 * Sets the size {@link #iterate()} keeps this optimizer's population at, in place of the
	 * shared {@link #popSize}. Each generation is bred up to this size and any shortfall is
	 * filled with fresh genomes, so a population neither dwindles (breeding yields fewer
	 * children than parents) nor grows to the shared default. A caller evolving a population
	 * whose size a person chose passes that size here.
	 *
	 * @param size the size to keep the population at; {@code 0} restores the shared {@link #popSize}
	 * @throws IllegalArgumentException if {@code size} is negative
	 */
	public void setTargetPopulationSize(int size) {
		if (size < 0) {
			throw new IllegalArgumentException("size must not be negative (was " + size + ")");
		}

		this.targetPopulationSize = size;
	}

	/**
	 * Resets the health computation, releasing any associated resources.
	 * <p>
	 * This should be called when changing fitness evaluation strategies
	 * or when resources need to be freed.
	 * </p>
	 */
	public void resetHealth() {
		if (health instanceof Destroyable) {
			((Destroyable) health).destroy();
		}

		health = null;
	}

	/**
	 * Returns the health computation instance, creating one if necessary.
	 *
	 * @return the health computation used for fitness evaluation
	 */
	public HealthComputation<O, S> getHealthComputation() {
		if (health == null) health = healthSupplier.get();
		return health;
	}

	/**
	 * Sets the function used to create new populations from genome lists.
	 *
	 * @param pop the population construction function
	 */
	public void setChildrenFunction(Function<List<Genome<G>>, Population> pop) { this.children = pop; }

	/**
	 * Returns the function used to create new populations from genome lists.
	 *
	 * @return the population construction function
	 */
	public Function<List<Genome<G>>, Population> getChildrenFunction() { return children; }

	/**
	 * Returns the health listener called after each fitness evaluation.
	 *
	 * @return the health listener, or null if not set
	 */
	public BiConsumer<String, S> getHealthListener() { return healthListener; }

	/**
	 * Sets a listener to be notified after each genome's fitness is evaluated.
	 * <p>
	 * The listener receives the genome's signature string and its health score.
	 * </p>
	 *
	 * @param healthListener callback for fitness evaluation results
	 */
	public void setHealthListener(BiConsumer<String, S> healthListener) { this.healthListener = healthListener; }

	/**
	 * Returns the listener called as each fitness evaluation begins.
	 *
	 * @return the evaluation listener, or null if not set
	 */
	public Consumer<String> getEvaluationListener() { return evaluationListener; }

	/**
	 * Sets a listener to be notified as each genome's fitness evaluation begins,
	 * receiving that genome's signature.
	 * <p>
	 * This is the counterpart of {@link #setHealthListener}, which reports the
	 * same evaluation once it has finished. Evaluations run one at a time, so
	 * between the two calls the named genome is the one being evaluated. The
	 * listener runs on the thread performing the evaluation, and is called with
	 * {@code null} once a generation's evaluations are done.
	 * </p>
	 *
	 * @param evaluationListener callback for evaluations starting
	 */
	public void setEvaluationListener(Consumer<String> evaluationListener) {
		this.evaluationListener = evaluationListener;
	}

	/**
	 * Returns the error listener for handling evaluation failures.
	 *
	 * @return the error listener, or null if not set
	 */
	public Consumer<Exception> getErrorListener() { return errorListener; }

	/**
	 * Sets the error listener for handling fitness evaluation failures.
	 *
	 * @param errorListener callback for handling exceptions
	 */
	public void setErrorListener(Consumer<Exception> errorListener) { this.errorListener = errorListener; }

	/**
	 * Resets the random genome generator.
	 * <p>
	 * A new generator will be obtained from the supplier on next use.
	 * </p>
	 */
	public void resetGenerator() {
		generator = null;
	}

	/**
	 * Returns the random genome generator, creating one if necessary.
	 *
	 * @return the genome generator
	 */
	@Override
	public Supplier<Genome<G>> getGenerator() {
		if (generator == null && generatorSupplier != null)
			generator = generatorSupplier.get();
		return generator;
	}

	/**
	 * Returns the average fitness score from the last generation.
	 *
	 * @return the average fitness score, or 0.0 if no evaluation has occurred
	 */
	public double getAverageScore() { return scoring == null ? 0.0 : scoring.getAverageScore(); }

	/**
	 * Returns the maximum fitness score from the last generation.
	 *
	 * @return the maximum fitness score, or 0.0 if no evaluation has occurred
	 */
	public double getMaxScore() { return scoring == null ? 0.0 : scoring.getMaxScore(); }

	/**
	 * Performs one evolutionary iteration (generation).
	 * <p>
	 * This method executes the complete evolutionary cycle:
	 * </p>
	 * <ol>
	 *   <li>If breeding is enabled, carries the top {@link #getEliteCount() elite}
	 *       genomes unchanged, then creates offspring from the current population</li>
	 *   <li>Fills remaining population slots, up to the
	 *       {@link #getTargetPopulationSize() target size}, with fresh random genomes</li>
	 *   <li>Evaluates fitness of all genomes</li>
	 *   <li>Sorts population by fitness score</li>
	 * </ol>
	 * <p>
	 * After iteration completes, statistics are available via {@link #getAverageScore()}
	 * and {@link #getMaxScore()}.
	 * </p>
	 * <h3>Elitism</h3>
	 * <p>
	 * When {@link #getEliteCount()} is positive, the first that-many genomes of the
	 * current population are carried into the next generation unchanged, keeping their
	 * genome identity. Whenever the population has already been evaluated - after any
	 * prior call to this method, or when loaded already in health order - it is in
	 * descending health order at this point, so those leading genomes are the best
	 * scoring; on a freshly initialized population that has never been evaluated they
	 * are simply its leading members by initial order, carried as they stand (no
	 * genome has a score yet, so none is sidelined). Children then fill the slots
	 * after the elites (rather than, as without elitism, replacing the whole
	 * population) and fresh genomes fill any remainder up to the
	 * {@link #getTargetPopulationSize() target size}. This
	 * guarantees the best genomes, once evaluated, are never discarded by a
	 * generation. A bred child whose signature matches a carried elite is a clone and
	 * is dropped by {@link #breed}, so an elite is never duplicated by a child (which
	 * would otherwise be evaluated twice); any freed slot is taken by a fresh genome.
	 * With an elite count of {@code 0} the behavior is purely generational: the
	 * population is replaced entirely by children and fresh genomes.
	 * </p>
	 * <p>
	 * Elitism preserves genomes, not evaluations: step 3 re-evaluates the whole next
	 * generation, including the carried elites. A carried genome is therefore
	 * re-scored each generation (to the same value for a deterministic health
	 * computation). This is inherent to the design - fitness scores are held in the
	 * per-generation evaluation, not on the genomes - so the health computation is
	 * the authority on every member's current score every generation.
	 * </p>
	 */
	public void iterate() {
		long start = System.currentTimeMillis();

		// Sort the population
		List<Genome<G>> sorted = population.getGenomes();

		if (enableBreeding) {
			int targetSize = getTargetPopulationSize();
			int eliteN = Math.max(0, Math.min(eliteCount, Math.min(sorted.size(), targetSize)));

			// Seed the breeding list with the elites so breed() dedups children against
			// them too (see iterate() javadoc); breedLimit then bounds the whole list.
			List<Genome<G>> genomes = new ArrayList<>(sorted.subList(0, eliteN));
			int breedLimit = eliteN > 0 ? Math.min(eliteN + maxChildren, targetSize) : Math.min(maxChildren, targetSize);

			// Mate in order of health
			Iterator<Genome<G>> itr = sorted.iterator();

			Genome g1;
			Genome g2 = sorted.isEmpty() ? null : itr.next();

			w:
			while (itr.hasNext()) {
				g1 = g2;
				g2 = itr.next();
				if (genomes.size() >= breedLimit) break;

				// Combine chromosomes to produce new offspring
				breed(genomes, g1, g2);

				if (StrictMath.random() < secondaryOffspringPotential && genomes.size() < breedLimit) {
					// Combine chromosomes to produce a second offspring
					breed(genomes, g1, g2);
				} else {
					continue w;
				}

				if (StrictMath.random() < tertiaryOffspringPotential && genomes.size() < breedLimit) {
					// Combine chromosomes to produce a third offspring
					breed(genomes, g1, g2);
				} else {
					continue w;
				}

				if (StrictMath.random() < quaternaryOffspringPotential && genomes.size() < breedLimit) {
					// Combine chromosomes to produce a fourth offspring
					breed(genomes, g1, g2);
				} else {
					continue w;
				}
			}

			console().println("Generating new population with " + eliteN
					+ " elites and " + (genomes.size() - eliteN) + " children");

			this.population.getGenomes().clear();

			// Elites lead the list, children follow; breeding was bounded to the free slots.
			this.population.getGenomes().addAll(genomes);

			int add = targetSize - this.population.getGenomes().size();
			Supplier<Genome<G>> fresh = add > 0 ? getGenerator() : null;

			if (fresh != null) {
				log("Adding an additional " + add + " members");

				IntStream.range(0, add)
						.mapToObj(i -> fresh.get())
						.forEach(this.population.getGenomes()::add);
			}

			breedingComplete();

			long sec = (System.currentTimeMillis() - start) / 1000;
			if (enableVerbose)
				log("Breeding completed after " + sec + " seconds");
		}

		// Sort the population
		orderByHealth(population);
	}

	/**
	 * Called after breeding phase completes.
	 * <p>
	 * Subclasses can override this method to perform additional processing
	 * after the breeding phase but before fitness evaluation.
	 * </p>
	 */
	public void breedingComplete() { }

	/**
	 * Creates an offspring from two parent genomes and adds it to the genome list.
	 * <p>
	 * The offspring is created using the configured {@link GenomeBreeder}. Duplicate
	 * genomes (matching signature) are not added to prevent clones in the population.
	 * </p>
	 *
	 * @param genomes the list to add the offspring to
	 * @param g1      the first parent genome
	 * @param g2      the second parent genome
	 */
	public void breed(List<Genome<G>> genomes, Genome g1, Genome g2) {
		Genome<G> g = breeder.get().combine(g1, g2);
		String sig = g.signature();

		for (int i = 0; i < genomes.size(); i++) {
			if (Objects.equals(genomes.get(i).signature(), sig))
				return;
		}

		genomes.add(g);
	}

	/**
	 * Evaluates the fitness of all genomes in the population and sorts them by score.
	 * <p>
	 * Fitness evaluations are submitted to a thread pool of size {@link #THREADS}.
	 * After all evaluations complete, genomes are sorted in descending order of fitness.
	 * Genomes with fitness below {@link #lowestHealth} are removed.
	 * </p>
	 * <h3>Failure reporting</h3>
	 * <p>
	 * Every submitted evaluation is awaited, so a genome whose evaluation fails neither
	 * aborts the cycle before the genomes after it are evaluated nor leaves an evaluation
	 * running after this method returns; each genome is disabled by its own
	 * {@link HealthCallable} as it finishes, whether it succeeded or failed, so no genome
	 * is left active. When any genome failed, the cycle reports it by throwing a
	 * {@link PopulationEvaluationException} carrying the number that failed, the number
	 * evaluated, and the first failure as its cause, rather than finishing with those
	 * networks silently unscored. The population is sorted only when every genome
	 * succeeded.
	 * </p>
	 * <p>
	 * If the calling thread is interrupted while waiting, the outstanding evaluations are
	 * cancelled and the running one is awaited so its genome is disabled; the population
	 * is left unsorted, the interrupt flag is restored, and a
	 * {@link CancellationException} is thrown.
	 * </p>
	 * <p>
	 * An evaluation that fails with an {@link Error}, such as an {@link OutOfMemoryError},
	 * is not aggregated with ordinary failures: the remaining evaluations are cancelled and the
	 * running one is awaited, as for an interrupt, and the {@link Error} itself is rethrown,
	 * so a fatal condition ends the cycle instead of being retried on the next genome.
	 * </p>
	 *
	 * @param pop the population whose genomes will be evaluated and sorted
	 * @throws PopulationEvaluationException if any genome's evaluation failed
	 * @throws CancellationException if the wait for the evaluations was interrupted
	 */
	private synchronized void orderByHealth(Population<G, O> pop) {
		if (THREADS > 1) throw new UnsupportedOperationException();

		ExecutorService s = Executors.newFixedThreadPool(THREADS);
		ExecutorCompletionService<S> executor = new ExecutorCompletionService<>(s);

		try {
			final HashMap<Genome, Double> healthTable = new HashMap<>();
			HealthComputation<O, S> computation = getHealthComputation();

			scoring = new HealthScoring(pop.size());

			console().print("Calculating health");
			if (enableVerbose) {
				console().println("...");
			} else {
				console().print(".");
			}

			int count = pop.size();

			for (int i = 0; i < count; i++) {
				int fi = i;

				HealthCallable<O, S> call = new HealthCallable<>(() -> {
					if (evaluationListener != null)
						evaluationListener.accept(pop.getGenomes().get(targetGenome.orElse(fi)).signature());

					return pop.enableGenome(targetGenome.orElse(fi));
				}, computation, scoring, h -> {
					healthTable.put(pop.getGenomes().get(targetGenome.orElse(fi)), h.getScore());

					if (healthListener != null)
						healthListener.accept(pop.getGenomes().get(targetGenome.orElse(fi)).signature(), h);

					if (enableVerbose) {
						console().println();
						console().println("Health of Network " + fi + " is " + percent(h.getScore()));
					} else {
						console().print(".");
					}
				}, pop::disableGenome);
				call.setHeap(Heap.getDefault());
				call.setErrorListener(errorListener);

				executor.submit(call);
			}

			int failed = 0;
			Throwable firstCause = null;

			// Await every evaluation (not just up to the first failure); each genome
			// is disabled by its own HealthCallable as it finishes.
			for (int i = 0; i < count; i++) {
				try {
					executor.take().get();
				} catch (InterruptedException e) {
					console().warn("Health evaluation interrupted: " + e.getMessage());
					cancelAndAwait(s);

					Thread.currentThread().interrupt();
					CancellationException cancelled = new CancellationException(
							"Health evaluation interrupted after " + i + " of " + count + " genome(s)");
					cancelled.initCause(e);
					throw cancelled;
				} catch (ExecutionException e) {
					Throwable cause = e.getCause() != null ? e.getCause() : e;
					if (cause instanceof Error) {
						cancelAndAwait(s);
						throw (Error) cause;
					}

					failed++;
					if (firstCause == null) firstCause = cause;
					console().warn("Health evaluation failed: "
							+ (cause.getMessage() == null ? cause : cause.getMessage()));
				}
			}

			if (failed > 0) {
				throw new PopulationEvaluationException(failed, count, firstCause);
			}

			if (!enableVerbose) console().println();

			console().println("Average health for this round is " +
					percent(scoring.getAverageScore()) + ", max " + percent(scoring.getMaxScore()));
			TreeSet<Genome<G>> sorted = new TreeSet<>((g1, g2) -> {
				double h1 = healthTable.get(g1);
				double h2 = healthTable.get(g2);

				int i = (int) ((h2 - h1) * 10000000);

				if (i == 0) {
					if (h1 > h2) {
						return -1;
					} else {
						return 1;
					}
				}

				return i;
			});

			for (int i = 0; i < pop.size(); i++) {
				Genome g = pop.getGenomes().get(i);
				if (healthTable.get(g) >= lowestHealth) sorted.add(g);
			}

			pop.getGenomes().clear();
			pop.getGenomes().addAll(sorted);
		} finally {
			if (evaluationListener != null) evaluationListener.accept(null);
			s.shutdown();
		}
	}

	/**
	 * Cancels the evaluations still queued on {@code service} and waits for the one running to
	 * finish, so its cleanup disables its genome before the caller returns. An interrupt that
	 * arrives during the wait does not cut it short; it is restored on the calling thread once
	 * the wait is over.
	 *
	 * @param service the executor running the evaluations
	 */
	private static void cancelAndAwait(ExecutorService service) {
		service.shutdownNow();
		boolean interrupted = false;
		while (!service.isTerminated()) {
			try {
				service.awaitTermination(1, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				interrupted = true;
			}
		}

		if (interrupted) Thread.currentThread().interrupt();
	}

	@Override
	public Console console() { return HealthCallable.console; }

	/**
	 * Formats a decimal value as a percentage string.
	 *
	 * @param d the decimal value to format (e.g., 0.85 for 85%)
	 * @return the formatted percentage string (e.g., "85.00%")
	 */
	public static String percent(double d) {
		int cents = (int) (d * 100);
		int decimal = (int) (((d * 100) - cents) * 100);
		if (decimal < 0) decimal = -decimal;
		String decimalString = String.valueOf(decimal);
		if (decimalString.length() < 2) decimalString = "0" + decimalString;
		return cents + "." + decimalString + "%";
	}
}
