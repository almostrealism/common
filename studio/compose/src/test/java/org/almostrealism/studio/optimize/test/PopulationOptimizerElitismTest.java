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

package org.almostrealism.studio.optimize.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.heredity.Genome;
import org.almostrealism.heredity.GenomeBreeder;
import org.almostrealism.heredity.ProjectedGenome;
import org.almostrealism.optimize.HealthComputation;
import org.almostrealism.optimize.HealthScore;
import org.almostrealism.optimize.Population;
import org.almostrealism.optimize.PopulationEvaluationException;
import org.almostrealism.optimize.PopulationOptimizer;
import org.almostrealism.time.Temporal;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * Exercises {@link PopulationOptimizer} elitism directly, with a lightweight
 * in-memory population and a deterministic health computation, so the carry-over
 * guarantee is verified without rendering audio.
 *
 * <p>Each genome's fitness is its first parameter, so a genome built with a high
 * first parameter is a high scorer. Children bred here always score {@code 0}, so
 * after a generation is re-evaluated the carried elites rank above every child and
 * the test can assert both their survival (by genome identity) and that the best
 * score is retained.</p>
 *
 * <p>This test lives in the compose module rather than beside
 * {@link PopulationOptimizer} because the optimize module declares no test
 * dependencies (no JUnit, no {@link TestSuiteBase}); compose is the nearest module
 * that both provides the test harness and depends on the optimizer.</p>
 */
public class PopulationOptimizerElitismTest extends TestSuiteBase {

	/** A trivial organism carrying the fitness its genome encodes. */
	private static class ScoredOrganism implements Temporal {
		/** The fitness this organism reports. */
		private final double score;

		/**
		 * Creates an organism reporting the given fitness.
		 *
		 * @param score the fitness
		 */
		private ScoredOrganism(double score) { this.score = score; }

		/**
		 * {@inheritDoc}
		 *
		 * <p>Does nothing: this organism is only a fitness carrier.</p>
		 */
		@Override
		public Supplier<Runnable> tick() { return () -> () -> { }; }
	}

	/** Health computation that reports the target organism's carried fitness. */
	private static class ScoredHealth implements HealthComputation<ScoredOrganism, HealthScore> {
		/** The organism currently being evaluated. */
		private ScoredOrganism target;

		/**
		 * {@inheritDoc}
		 */
		@Override
		public void setTarget(ScoredOrganism target) { this.target = target; }

		/**
		 * {@inheritDoc}
		 *
		 * <p>Returns the target organism's carried fitness.</p>
		 */
		@Override
		public HealthScore computeHealth() {
			double value = target.score;
			return () -> value;
		}
	}

	/** Population whose genomes each carry their fitness as their first parameter. */
	private static class ScoredPopulation implements Population<PackedCollection, ScoredOrganism> {
		/** The genomes of this population, mutated in place by the optimizer. */
		private final List<Genome<PackedCollection>> genomes;

		/**
		 * Creates a population over the given genomes.
		 *
		 * @param genomes the genomes; must be mutable
		 */
		private ScoredPopulation(List<Genome<PackedCollection>> genomes) {
			this.genomes = genomes;
		}

		/**
		 * {@inheritDoc}
		 */
		@Override
		public List<Genome<PackedCollection>> getGenomes() { return genomes; }

		/**
		 * {@inheritDoc}
		 */
		@Override
		public int size() { return genomes.size(); }

		/**
		 * {@inheritDoc}
		 *
		 * <p>Builds an organism carrying the genome's fitness.</p>
		 */
		@Override
		public ScoredOrganism enableGenome(int index) {
			return new ScoredOrganism(scoreOf(genomes.get(index)));
		}

		/**
		 * {@inheritDoc}
		 *
		 * <p>Does nothing: no resources are held per genome.</p>
		 */
		@Override
		public void disableGenome() { }
	}

	/**
	 * Population that fails {@link #enableGenome(int)} for a chosen set of genome
	 * indices and records how its genomes were enabled and disabled, so a test can
	 * assert that a cycle attempts every genome, disables each one, and leaves none
	 * active even when some fail.
	 */
	private static class FailingPopulation implements Population<PackedCollection, ScoredOrganism> {
		/** The genomes of this population. */
		private final List<Genome<PackedCollection>> genomes;

		/** The indices whose {@link #enableGenome(int)} throws. */
		private final Set<Integer> failing;

		/** The genome indices that were enabled, in order. */
		private final List<Integer> enabled = new ArrayList<>();

		/** Enables minus disables; must be zero between evaluations and at the end. */
		private int active;

		/** The greatest {@link #active} reached, which must never exceed one. */
		private int maxActive;

		/**
		 * Creates a population over the given genomes, failing the given indices.
		 *
		 * @param genomes the genomes
		 * @param failing the indices whose activation throws
		 */
		private FailingPopulation(List<Genome<PackedCollection>> genomes, Set<Integer> failing) {
			this.genomes = genomes;
			this.failing = failing;
		}

		@Override
		public List<Genome<PackedCollection>> getGenomes() { return genomes; }

		@Override
		public int size() { return genomes.size(); }

		/**
		 * {@inheritDoc}
		 *
		 * <p>Records the enable and throws for a failing index, exactly as a scene whose
		 * parameter refresh fails would; a non-failing index returns a scored organism.</p>
		 */
		@Override
		public ScoredOrganism enableGenome(int index) {
			enabled.add(index);
			active++;
			maxActive = Math.max(maxActive, active);

			if (failing.contains(index)) {
				throw new IllegalStateException("Genome " + index + " cannot be enabled");
			}

			return new ScoredOrganism(scoreOf(genomes.get(index)));
		}

		/**
		 * {@inheritDoc}
		 *
		 * <p>Records the disable; the optimizer runs this for every genome, failed or not.</p>
		 */
		@Override
		public void disableGenome() { active--; }
	}

	/**
	 * Population whose first genome interrupts the thread running the cycle and then
	 * keeps working for a while, so a test can assert that an interrupted cycle waits
	 * for the running evaluation to finish (and disable its genome) and never starts
	 * the genomes queued after it.
	 */
	private static class InterruptingPopulation extends FailingPopulation {
		/** The thread running the optimizer cycle, interrupted by the first genome. */
		private final Thread cycleThread;

		/**
		 * Creates a population over the given genomes that interrupts the given thread.
		 *
		 * @param genomes     the genomes
		 * @param cycleThread the thread running the cycle
		 */
		private InterruptingPopulation(List<Genome<PackedCollection>> genomes, Thread cycleThread) {
			super(genomes, Set.of());
			this.cycleThread = cycleThread;
		}

		/**
		 * {@inheritDoc}
		 *
		 * <p>For genome {@code 0}, interrupts the cycle thread and then keeps working for
		 * half a second, ignoring the cancellation interrupt it receives, so the cycle
		 * must wait for it rather than return while it is still active.</p>
		 */
		@Override
		public ScoredOrganism enableGenome(int index) {
			ScoredOrganism organism = super.enableGenome(index);
			if (index != 0) return organism;

			cycleThread.interrupt();
			long end = System.currentTimeMillis() + 500;
			while (System.currentTimeMillis() < end) {
				LockSupport.parkNanos((end - System.currentTimeMillis()) * 1_000_000L);
			}

			return organism;
		}
	}

	/** A fatal failure, standing in for an {@link OutOfMemoryError} during an evaluation. */
	private static class FatalEvaluationError extends Error {
		/**
		 * Creates the error.
		 *
		 * @param message the detail message
		 */
		private FatalEvaluationError(String message) { super(message); }
	}

	/**
	 * Population whose activation of one chosen genome fails with a {@link FatalEvaluationError},
	 * so a test can assert that a fatal failure ends the cycle rather than being aggregated
	 * with ordinary failures while the remaining genomes are evaluated.
	 *
	 * <p>A genome after the fatal one, if the worker starts it before the cycle reacts, waits up
	 * to ten seconds for the cancellation interrupt and records whether it arrived, so the test
	 * can tell a cycle that cancels its outstanding evaluations from one that lets them run.</p>
	 */
	private static class FatalPopulation extends FailingPopulation {
		/** The index whose activation fails fatally. */
		private final int fatal;

		/** Whether a genome after the fatal one was started and then interrupted. */
		private volatile boolean laterInterrupted;

		/**
		 * Creates a population over the given genomes that fails fatally at the given index.
		 *
		 * @param genomes the genomes
		 * @param fatal   the index whose activation throws an {@link Error}
		 */
		private FatalPopulation(List<Genome<PackedCollection>> genomes, int fatal) {
			super(genomes, Set.of());
			this.fatal = fatal;
		}

		/**
		 * {@inheritDoc}
		 *
		 * <p>Records the enable and throws a {@link FatalEvaluationError} for the fatal index; a
		 * later index waits for the cancellation interrupt (see the class javadoc).</p>
		 */
		@Override
		public ScoredOrganism enableGenome(int index) {
			ScoredOrganism organism = super.enableGenome(index);
			if (index == fatal) throw new FatalEvaluationError("Genome " + index + " failed fatally");

			if (index > fatal) {
				long end = System.currentTimeMillis() + 10_000;
				while (System.currentTimeMillis() < end) {
					if (Thread.interrupted()) {
						laterInterrupted = true;
						break;
					}

					LockSupport.parkNanos(10_000_000L);
				}
			}

			return organism;
		}
	}

	/**
	 * Returns a genome's fitness: its first parameter.
	 *
	 * @param genome the genome to score
	 * @return the first parameter of the genome
	 */
	private static double scoreOf(Genome<PackedCollection> genome) {
		return ((ProjectedGenome) genome).getParameters().toDouble(0);
	}

	/**
	 * Builds a three-parameter genome. The first parameter is the genome's fitness
	 * (see {@link #scoreOf}); the others distinguish otherwise-equal genomes.
	 *
	 * @param first  the first parameter, which is the genome's fitness
	 * @param second the second parameter
	 * @param third  the third parameter
	 * @return a genome carrying those parameters
	 */
	private static ProjectedGenome genome(double first, double second, double third) {
		return new ProjectedGenome(PackedCollection.of(first, second, third));
	}

	/**
	 * Builds an optimizer over the given genomes whose children always score zero
	 * (so they never displace a carried elite once re-evaluated) and whose fresh
	 * genomes are likewise zero-scoring but distinct. The organism and health
	 * computation are initialized so {@link PopulationOptimizer#iterate()} can
	 * evaluate the population.
	 *
	 * @param eliteCount the elite count to configure
	 * @param genomes    the initial population, best scorer first
	 * @return the configured optimizer, population already set
	 */
	private PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore>
			optimizer(int eliteCount, List<Genome<PackedCollection>> genomes) {
		AtomicInteger unique = new AtomicInteger();

		Supplier<GenomeBreeder<PackedCollection>> breeder = () ->
				(GenomeBreeder<PackedCollection>) (g1, g2) ->
						genome(0.0, unique.incrementAndGet(), 0.0);
		Supplier<Supplier<Genome<PackedCollection>>> generator = () ->
				() -> genome(0.0, -unique.incrementAndGet(), 0.0);

		PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
				new PopulationOptimizer<>(new ScoredPopulation(genomes), ScoredHealth::new,
						ScoredPopulation::new, breeder, generator);
		optimizer.setEliteCount(eliteCount);

		// Initialize the health computation and generator iterate() reads from its fields.
		optimizer.getHealthComputation();
		optimizer.getGenerator();
		return optimizer;
	}

	/**
	 * Returns whether the population holds the given genome object (by identity).
	 *
	 * @param optimizer the optimizer whose population to search
	 * @param genome    the genome object to look for
	 * @return whether the population holds that exact object
	 */
	private static boolean contains(PopulationOptimizer<PackedCollection, PackedCollection, ?, ?> optimizer,
									Genome<PackedCollection> genome) {
		for (Genome<PackedCollection> g : optimizer.getPopulation().getGenomes()) {
			if (g == genome) return true;
		}

		return false;
	}

	/**
	 * With elitism the top K genomes of the previous generation remain in the
	 * population after a breeding iteration, by genome identity, and the best score
	 * is retained.
	 */
	@Test(timeout = 60_000)
	public void topEliteGenomesSurviveBreeding() {
		int popSize = PopulationOptimizer.popSize;
		int maxChildren = PopulationOptimizer.maxChildren;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 4;
			PopulationOptimizer.maxChildren = 4;
			PopulationOptimizer.enableBreeding = true;

			ProjectedGenome best = genome(0.90, 0.1, 0.1);
			ProjectedGenome second = genome(0.80, 0.1, 0.1);
			ProjectedGenome third = genome(0.70, 0.1, 0.1);
			ProjectedGenome fourth = genome(0.60, 0.1, 0.1);

			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					optimizer(2, new ArrayList<>(List.of(best, second, third, fourth)));

			optimizer.iterate();

			Assert.assertTrue("The best genome of the previous generation was discarded",
					contains(optimizer, best));
			Assert.assertTrue("The second-best genome of the previous generation was discarded",
					contains(optimizer, second));
			Assert.assertEquals("The population must keep its target size",
					4, optimizer.getPopulation().size());
			Assert.assertEquals("The best score must be retained after breeding",
					0.90, optimizer.getMaxScore(), 1e-6);
		} finally {
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.maxChildren = maxChildren;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * When the elite count exceeds the number of genomes available - which is also
	 * the case when fewer than K genomes have a qualifying score, since the
	 * population carries only its scored survivors into the next generation - every
	 * available genome is carried and nothing is invented or duplicated to reach K.
	 */
	@Test(timeout = 60_000)
	public void eliteCountClampedToPopulationSize() {
		int popSize = PopulationOptimizer.popSize;
		int maxChildren = PopulationOptimizer.maxChildren;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 6;
			PopulationOptimizer.maxChildren = 6;
			PopulationOptimizer.enableBreeding = true;

			ProjectedGenome best = genome(0.90, 0.1, 0.1);
			ProjectedGenome second = genome(0.80, 0.1, 0.1);

			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					optimizer(5, new ArrayList<>(List.of(best, second)));

			optimizer.iterate();

			Assert.assertTrue("The only scorers must both be carried over",
					contains(optimizer, best) && contains(optimizer, second));

			long carried = optimizer.getPopulation().getGenomes().stream()
					.filter(g -> g == best || g == second).count();
			Assert.assertEquals("An elite must not be carried more than once", 2, carried);
			Assert.assertEquals("The population is filled to its target size by"
							+ " children and fresh genomes, not by extra elites",
					6, optimizer.getPopulation().size());
		} finally {
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.maxChildren = maxChildren;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * With breeding disabled, {@link PopulationOptimizer#iterate()} never reaches the
	 * breeding phase where elites are carried, so elitism is inactive: the loaded
	 * population is simply evaluated and re-ordered, with every genome preserved.
	 */
	@Test(timeout = 60_000)
	public void breedingDisabledLeavesElitismInactive() {
		int popSize = PopulationOptimizer.popSize;
		int maxChildren = PopulationOptimizer.maxChildren;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 3;
			PopulationOptimizer.maxChildren = 3;
			PopulationOptimizer.enableBreeding = false;

			ProjectedGenome a = genome(0.30, 0.1, 0.1);
			ProjectedGenome b = genome(0.90, 0.1, 0.1);
			ProjectedGenome c = genome(0.60, 0.1, 0.1);

			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					optimizer(2, new ArrayList<>(List.of(a, b, c)));

			optimizer.iterate();

			Assert.assertEquals("No genome may be added or dropped when breeding is disabled",
					3, optimizer.getPopulation().size());
			Assert.assertTrue("Every loaded genome must survive an iteration with breeding disabled",
					contains(optimizer, a) && contains(optimizer, b) && contains(optimizer, c));
			Assert.assertEquals("The best score must still be reported",
					0.90, optimizer.getMaxScore(), 1e-6);
		} finally {
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.maxChildren = maxChildren;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * An elite count of zero reproduces the purely generational behavior: the whole
	 * population is replaced, so no genome of the previous generation survives by
	 * identity.
	 */
	@Test(timeout = 60_000)
	public void zeroEliteCountReplacesWholePopulation() {
		int popSize = PopulationOptimizer.popSize;
		int maxChildren = PopulationOptimizer.maxChildren;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 4;
			PopulationOptimizer.maxChildren = 4;
			PopulationOptimizer.enableBreeding = true;

			ProjectedGenome best = genome(0.90, 0.1, 0.1);
			ProjectedGenome second = genome(0.80, 0.1, 0.1);
			ProjectedGenome third = genome(0.70, 0.1, 0.1);
			ProjectedGenome fourth = genome(0.60, 0.1, 0.1);

			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					optimizer(0, new ArrayList<>(List.of(best, second, third, fourth)));

			optimizer.iterate();

			Assert.assertFalse("No previous genome may survive without elitism",
					contains(optimizer, best) || contains(optimizer, second)
							|| contains(optimizer, third) || contains(optimizer, fourth));
		} finally {
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.maxChildren = maxChildren;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * When the elite count fills the whole population, no slots remain for children, so
	 * breeding must not run at all: constructing children only to discard them wastes the
	 * per-child computation {@link org.almostrealism.heredity.GenomeBreeder#combine} performs.
	 * The next generation is exactly the carried elites.
	 */
	@Test(timeout = 60_000)
	public void fullElitismBreedsNoChildren() {
		int popSize = PopulationOptimizer.popSize;
		int maxChildren = PopulationOptimizer.maxChildren;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 4;
			PopulationOptimizer.maxChildren = 4;
			PopulationOptimizer.enableBreeding = true;

			ProjectedGenome best = genome(0.90, 0.1, 0.1);
			ProjectedGenome second = genome(0.80, 0.1, 0.1);
			ProjectedGenome third = genome(0.70, 0.1, 0.1);
			ProjectedGenome fourth = genome(0.60, 0.1, 0.1);

			AtomicInteger breedCount = new AtomicInteger();
			Supplier<GenomeBreeder<PackedCollection>> breeder = () ->
					(GenomeBreeder<PackedCollection>) (g1, g2) -> {
						breedCount.incrementAndGet();
						return genome(0.0, 1.0, 0.0);
					};
			Supplier<Supplier<Genome<PackedCollection>>> generator = () ->
					() -> genome(0.0, -1.0, 0.0);

			List<Genome<PackedCollection>> genomes =
					new ArrayList<>(List.of(best, second, third, fourth));
			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					new PopulationOptimizer<>(new ScoredPopulation(genomes), ScoredHealth::new,
							ScoredPopulation::new, breeder, generator);
			optimizer.setEliteCount(4);
			optimizer.getHealthComputation();
			optimizer.getGenerator();

			optimizer.iterate();

			Assert.assertEquals("No child may be bred when elites fill the population",
					0, breedCount.get());
			Assert.assertEquals("The whole population must be the carried elites",
					4, optimizer.getPopulation().size());
			Assert.assertTrue("Every elite must be carried over",
					contains(optimizer, best) && contains(optimizer, second)
							&& contains(optimizer, third) && contains(optimizer, fourth));
		} finally {
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.maxChildren = maxChildren;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * A bred child whose signature matches a carried elite is a clone and must not be
	 * added to the next generation: elitism carries the elite, and {@link PopulationOptimizer#breed}
	 * dedups children against the carried elites as well as against each other, so the
	 * population never holds two genomes of that signature (which would be evaluated
	 * twice and attach one delivered score to two records). The freed slot is taken by
	 * a fresh genome, so the population still reaches its target size.
	 */
	@Test(timeout = 60_000)
	public void childMatchingEliteSignatureIsNotDuplicated() {
		int popSize = PopulationOptimizer.popSize;
		int maxChildren = PopulationOptimizer.maxChildren;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 4;
			PopulationOptimizer.maxChildren = 4;
			PopulationOptimizer.enableBreeding = true;

			ProjectedGenome best = genome(0.90, 0.1, 0.1);
			ProjectedGenome second = genome(0.80, 0.1, 0.1);

			// Every bred child is a distinct object carrying the best elite's exact
			// parameters, so it shares the elite's signature.
			Supplier<GenomeBreeder<PackedCollection>> breeder = () ->
					(GenomeBreeder<PackedCollection>) (g1, g2) -> genome(0.90, 0.1, 0.1);
			AtomicInteger unique = new AtomicInteger();
			Supplier<Supplier<Genome<PackedCollection>>> generator = () ->
					() -> genome(0.0, -unique.incrementAndGet(), 0.0);

			List<Genome<PackedCollection>> genomes =
					new ArrayList<>(List.of(best, second));
			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					new PopulationOptimizer<>(new ScoredPopulation(genomes), ScoredHealth::new,
							ScoredPopulation::new, breeder, generator);
			optimizer.setEliteCount(1);
			optimizer.getHealthComputation();
			optimizer.getGenerator();

			optimizer.iterate();

			Assert.assertTrue("The carried elite must survive by identity",
					contains(optimizer, best));

			String eliteSignature = best.signature();
			long sharing = optimizer.getPopulation().getGenomes().stream()
					.filter(g -> eliteSignature.equals(g.signature())).count();
			Assert.assertEquals("A child must not duplicate the carried elite's signature",
					1, sharing);
			Assert.assertEquals("The population must still be filled to its target size",
					4, optimizer.getPopulation().size());
		} finally {
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.maxChildren = maxChildren;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * When some genomes fail to evaluate, the cycle still attempts every genome,
	 * disables each one, and reports the failure to its caller: it throws a
	 * {@link org.almostrealism.optimize.PopulationEvaluationException} carrying the
	 * number that failed, the number evaluated, and the first failure as its cause,
	 * rather than ending quietly with networks unscored. No genome is left active, so
	 * the genomes after a failure are still evaluated on a clean latch.
	 */
	@Test(timeout = 60_000)
	public void failedGenomesAreReportedAndLeaveNoneActive() {
		int popSize = PopulationOptimizer.popSize;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 4;
			PopulationOptimizer.enableBreeding = false;

			List<Genome<PackedCollection>> genomes = new ArrayList<>(List.of(
					genome(0.90, 0.1, 0.1), genome(0.80, 0.1, 0.1),
					genome(0.70, 0.1, 0.1), genome(0.60, 0.1, 0.1)));
			// Genome 1 and 3 fail to activate; 0 and 2 succeed.
			FailingPopulation population =
					new FailingPopulation(genomes, new HashSet<>(List.of(1, 3)));

			Supplier<GenomeBreeder<PackedCollection>> breeder = () ->
					(GenomeBreeder<PackedCollection>) (g1, g2) -> genome(0.0, 1.0, 0.0);
			Supplier<Supplier<Genome<PackedCollection>>> generator = () ->
					() -> genome(0.0, -1.0, 0.0);

			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					new PopulationOptimizer<>(population, ScoredHealth::new,
							ScoredPopulation::new, breeder, generator);
			optimizer.getHealthComputation();

			List<Exception> reported = new ArrayList<>();
			optimizer.setErrorListener(reported::add);

			try {
				optimizer.iterate();
				Assert.fail("A cycle with failed genomes must report the failure by throwing");
			} catch (PopulationEvaluationException e) {
				Assert.assertEquals("Two of the four genomes failed", 2, e.getFailedCount());
				Assert.assertEquals("All four genomes were evaluated", 4, e.getEvaluatedCount());
				Assert.assertNotNull("The first failure must be carried as the cause", e.getCause());
				Assert.assertTrue("The cause must be the first genome's failure",
						e.getCause() instanceof IllegalStateException);
			}

			Assert.assertEquals("Every genome, including those after a failure, must be evaluated",
					List.of(0, 1, 2, 3), population.enabled);
			Assert.assertEquals("Every genome must be disabled, so none is left active",
					0, population.active);
			Assert.assertTrue("At most one genome may be active at a time (was " + population.maxActive + ")",
					population.maxActive <= 1);
			Assert.assertEquals("The per-genome error listener must see both failures",
					2, reported.size());
		} finally {
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * An evaluation that fails with an {@link Error} ends the cycle: the {@link Error} itself
	 * is rethrown rather than wrapped in a {@link PopulationEvaluationException}, the evaluation
	 * already running when the cycle reacts is interrupted and awaited, the genomes still queued
	 * are never started, and every started genome, including the failing one, is disabled.
	 */
	@Test(timeout = 60_000)
	public void fatalErrorAbortsCycleAfterAwaitingEvaluations() {
		int popSize = PopulationOptimizer.popSize;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 4;
			PopulationOptimizer.enableBreeding = false;

			List<Genome<PackedCollection>> genomes = new ArrayList<>(List.of(
					genome(0.90, 0.1, 0.1), genome(0.80, 0.1, 0.1),
					genome(0.70, 0.1, 0.1), genome(0.60, 0.1, 0.1)));
			FatalPopulation fatal = new FatalPopulation(genomes, 1);
			FailingPopulation population = fatal;

			Supplier<GenomeBreeder<PackedCollection>> breeder = () ->
					(GenomeBreeder<PackedCollection>) (g1, g2) -> genome(0.0, 1.0, 0.0);
			Supplier<Supplier<Genome<PackedCollection>>> generator = () ->
					() -> genome(0.0, -1.0, 0.0);

			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					new PopulationOptimizer<>(population, ScoredHealth::new,
							ScoredPopulation::new, breeder, generator);
			optimizer.getHealthComputation();

			try {
				optimizer.iterate();
				Assert.fail("A cycle with a fatal evaluation failure must throw");
			} catch (FatalEvaluationError e) {
				Assert.assertEquals("Genome 1 failed fatally", e.getMessage());
			}

			Assert.assertFalse("The genomes queued behind the outstanding one must be cancelled",
					population.enabled.contains(3));
			Assert.assertEquals("Genomes 0 and 1 are evaluated first",
					List.of(0, 1), population.enabled.subList(0, 2));
			if (population.enabled.contains(2)) {
				Assert.assertTrue("A genome started after the fatal one must be cancelled by interrupt",
						fatal.laterInterrupted);
			}
			Assert.assertEquals("Every started genome, including the failing one, must be disabled",
					0, population.active);
			Assert.assertFalse("The fatal failure must not interrupt the calling thread",
					Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * When the thread running a cycle is interrupted while it waits for evaluations,
	 * the cycle cancels the genomes not yet started, waits for the running one so its
	 * genome is disabled, leaves the population unsorted, restores the interrupt flag,
	 * and throws a {@link CancellationException} rather than sorting partial results.
	 */
	@Test(timeout = 60_000)
	public void interruptedCycleCancelsAndAwaitsEvaluations() {
		int popSize = PopulationOptimizer.popSize;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 4;
			PopulationOptimizer.enableBreeding = false;

			List<Genome<PackedCollection>> genomes = new ArrayList<>(List.of(
					genome(0.60, 0.1, 0.1), genome(0.70, 0.1, 0.1),
					genome(0.80, 0.1, 0.1), genome(0.90, 0.1, 0.1)));
			List<Genome<PackedCollection>> original = new ArrayList<>(genomes);
			FailingPopulation population =
					new InterruptingPopulation(genomes, Thread.currentThread());

			Supplier<GenomeBreeder<PackedCollection>> breeder = () ->
					(GenomeBreeder<PackedCollection>) (g1, g2) -> genome(0.0, 1.0, 0.0);
			Supplier<Supplier<Genome<PackedCollection>>> generator = () ->
					() -> genome(0.0, -1.0, 0.0);

			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					new PopulationOptimizer<>(population, ScoredHealth::new,
							ScoredPopulation::new, breeder, generator);
			optimizer.getHealthComputation();

			try {
				optimizer.iterate();
				Assert.fail("An interrupted cycle must report the interruption by throwing");
			} catch (CancellationException e) {
				Assert.assertTrue("The interruption must be carried as the cause",
						e.getCause() instanceof InterruptedException);
			}

			Assert.assertTrue("The interrupt flag must be restored", Thread.interrupted());
			Assert.assertEquals("Genomes queued after the interruption must not be started",
					List.of(0), population.enabled);
			Assert.assertEquals("The running genome must be disabled before the cycle returns",
					0, population.active);
			Assert.assertEquals("An interrupted cycle must not reorder the population",
					original, population.getGenomes());
		} finally {
			Thread.interrupted();
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * Resetting the genome generator between iterations, as
	 * {@code AudioPopulationOptimizer.run} does when isolated contexts are enabled, must
	 * not stop {@link PopulationOptimizer#iterate()} from topping the population up to
	 * {@link PopulationOptimizer#popSize} with fresh genomes: the generator is recreated
	 * from its supplier on demand.
	 */
	@Test(timeout = 60_000)
	public void generatorResetStillTopsUpPopulation() {
		int popSize = PopulationOptimizer.popSize;
		int maxChildren = PopulationOptimizer.maxChildren;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 6;
			PopulationOptimizer.maxChildren = 1;
			PopulationOptimizer.enableBreeding = true;

			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					optimizer(0, new ArrayList<>(List.of(
							genome(0.90, 0.1, 0.1), genome(0.80, 0.1, 0.1),
							genome(0.70, 0.1, 0.1), genome(0.60, 0.1, 0.1))));

			for (int i = 0; i < 3; i++) {
				optimizer.resetGenerator();
				optimizer.iterate();

				Assert.assertEquals("Iteration " + i + " must top the population up to its"
								+ " configured size after the generator was reset",
						6, optimizer.getPopulation().size());
			}
		} finally {
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.maxChildren = maxChildren;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * Resetting the health computation between iterations, which
	 * {@code AudioPopulationOptimizer.run} does alongside the generator reset, must not
	 * leave {@link PopulationOptimizer#iterate()} evaluating with no health computation:
	 * a new one is obtained from its supplier on demand and every genome is scored.
	 */
	@Test(timeout = 60_000)
	public void healthResetStillEvaluatesPopulation() {
		int popSize = PopulationOptimizer.popSize;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 3;
			PopulationOptimizer.enableBreeding = false;

			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					optimizer(0, new ArrayList<>(List.of(
							genome(0.30, 0.1, 0.1), genome(0.90, 0.1, 0.1), genome(0.60, 0.1, 0.1))));

			for (int i = 0; i < 2; i++) {
				optimizer.resetHealth();
				optimizer.iterate();

				Assert.assertEquals("Iteration " + i + " must score every genome after the"
								+ " health computation was reset",
						0.90, optimizer.getMaxScore(), 1e-6);
				Assert.assertEquals("Iteration " + i + " must keep every genome",
						3, optimizer.getPopulation().size());
			}
		} finally {
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/** A negative elite count is rejected. */
	@Test(timeout = 60_000)
	public void negativeEliteCountRejected() {
		PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
				optimizer(0, new ArrayList<>(List.of(genome(0.5, 0.1, 0.1))));

		try {
			optimizer.setEliteCount(-1);
			Assert.fail("A negative elite count must throw IllegalArgumentException");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * A run of several cycles in one go, as a person starts with "run three cycles":
	 * the best network of any cycle must still be there at the end, and the population
	 * must keep the size it started with rather than dwindle (each pair breeds about one
	 * child) or grow to the shared default {@link PopulationOptimizer#popSize}.
	 *
	 * <p>Children score what the cycle gives them: the first cycle breeds the best
	 * network of the run (0.9), and the later cycles breed weaker ones, so a run that
	 * dropped the top network would end below the best score it reached. Fresh genomes
	 * score zero. The shared {@code popSize} is left at a value far above the
	 * population, as it is in the application, so only the per-optimizer target can
	 * hold the size steady.</p>
	 */
	@Test(timeout = 60_000)
	public void multiCycleRunKeepsTheBestNetworkAndThePopulationSize() {
		int popSize = PopulationOptimizer.popSize;
		int maxChildren = PopulationOptimizer.maxChildren;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.popSize = 100;
			PopulationOptimizer.maxChildren = 110;
			PopulationOptimizer.enableBreeding = true;

			List<Genome<PackedCollection>> start = new ArrayList<>();
			for (double score : new double[] { 0.6, 0.5, 0.4, 0.3, 0.2, 0.1, 0.05 }) {
				start.add(genome(score, start.size(), 0.0));
			}

			double[] childScores = { 0.9, 0.7, 0.3 };
			AtomicInteger cycle = new AtomicInteger();
			AtomicInteger unique = new AtomicInteger();
			Supplier<GenomeBreeder<PackedCollection>> breeder = () ->
					(GenomeBreeder<PackedCollection>) (g1, g2) ->
							genome(childScores[cycle.get()], unique.incrementAndGet(), 1.0);
			Supplier<Supplier<Genome<PackedCollection>>> generator = () ->
					() -> genome(0.0, -unique.incrementAndGet(), 2.0);

			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					new PopulationOptimizer<>(new ScoredPopulation(new ArrayList<>(start)), ScoredHealth::new,
							ScoredPopulation::new, breeder, generator);
			optimizer.setEliteCount(1);
			optimizer.setTargetPopulationSize(start.size());
			optimizer.getHealthComputation();
			optimizer.getGenerator();

			double bestSeen = 0.0;
			for (int i = 0; i < childScores.length; i++) {
				cycle.set(i);
				optimizer.iterate();
				bestSeen = Math.max(bestSeen, optimizer.getMaxScore());

				Assert.assertEquals("cycle " + (i + 1) + " kept the population's size",
						start.size(), optimizer.getPopulation().size());
				Assert.assertEquals("cycle " + (i + 1) + " kept the best network of the run",
						bestSeen, optimizer.getMaxScore(), 1e-6);
			}

			Assert.assertEquals("the run ends with the best network it reached", 0.9, bestSeen, 1e-6);
		} finally {
			PopulationOptimizer.popSize = popSize;
			PopulationOptimizer.maxChildren = maxChildren;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * Without elites the target size still bounds a generation: a population larger than
	 * its target breeds more children than fit, and only as many as the target are kept.
	 */
	@Test(timeout = 60_000)
	public void targetSizeBoundsChildrenWithoutElites() {
		int maxChildren = PopulationOptimizer.maxChildren;
		boolean breeding = PopulationOptimizer.enableBreeding;

		try {
			PopulationOptimizer.maxChildren = 110;
			PopulationOptimizer.enableBreeding = true;

			List<Genome<PackedCollection>> start = new ArrayList<>();
			for (int i = 0; i < 10; i++) {
				start.add(genome(0.9 - 0.05 * i, i, 0.0));
			}

			AtomicInteger unique = new AtomicInteger();
			Supplier<GenomeBreeder<PackedCollection>> breeder = () ->
					(GenomeBreeder<PackedCollection>) (g1, g2) ->
							genome(0.5, unique.incrementAndGet(), 1.0);
			Supplier<Supplier<Genome<PackedCollection>>> generator = () ->
					() -> genome(0.0, -unique.incrementAndGet(), 2.0);

			PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
					new PopulationOptimizer<>(new ScoredPopulation(new ArrayList<>(start)), ScoredHealth::new,
							ScoredPopulation::new, breeder, generator);
			optimizer.setEliteCount(0);
			optimizer.setTargetPopulationSize(4);
			optimizer.iterate();

			Assert.assertEquals("children are bounded by the target size",
					4, optimizer.getPopulation().size());
		} finally {
			PopulationOptimizer.maxChildren = maxChildren;
			PopulationOptimizer.enableBreeding = breeding;
		}
	}

	/**
	 * The target size is the shared {@link PopulationOptimizer#popSize} until one is set,
	 * a size of zero restores that default, and a negative size is refused without
	 * changing the target.
	 */
	@Test(timeout = 60_000)
	public void targetSizeDefaultsToTheSharedSizeAndRejectsNegatives() {
		PopulationOptimizer<PackedCollection, PackedCollection, ScoredOrganism, HealthScore> optimizer =
				optimizer(0, new ArrayList<>(List.of(genome(0.5, 0.1, 0.1))));
		Assert.assertEquals(PopulationOptimizer.popSize, optimizer.getTargetPopulationSize());

		optimizer.setTargetPopulationSize(PopulationOptimizer.popSize + 1);
		Assert.assertEquals(PopulationOptimizer.popSize + 1, optimizer.getTargetPopulationSize());

		try {
			optimizer.setTargetPopulationSize(-1);
			Assert.fail("A negative target size must be refused");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals("a refused size changes nothing",
					PopulationOptimizer.popSize + 1, optimizer.getTargetPopulationSize());
		}

		optimizer.setTargetPopulationSize(0);
		Assert.assertEquals("zero restores the shared size",
				PopulationOptimizer.popSize, optimizer.getTargetPopulationSize());
	}
}
