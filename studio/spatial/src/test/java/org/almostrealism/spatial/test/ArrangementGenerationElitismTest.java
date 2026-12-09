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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.heredity.Genome;
import org.almostrealism.heredity.ProjectedGenome;
import org.almostrealism.optimize.PopulationEvaluationException;
import org.almostrealism.optimize.PopulationOptimizer;
import org.almostrealism.spatial.ArrangementGenerationProcess;
import org.almostrealism.spatial.GenomicNetwork;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.generative.GenerationManager;
import org.almostrealism.studio.health.AudioHealthScore;
import org.almostrealism.studio.health.HealthComputationAdapter;
import org.almostrealism.studio.optimize.AudioSceneOptimizer;
import org.almostrealism.studio.optimize.AudioScenePopulation;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Covers how {@link ArrangementGenerationProcess} carries the best networks across
 * optimization cycles: the elite count it configures on the optimizer, and the way a
 * carried-over genome keeps its record and score when the records are rebuilt.
 *
 * <p>Kept separate from {@link ArrangementGenerationProcessTest} so these additions
 * run in their own forked JVM. Preparing a process constructs the health
 * computation's full-duration wave buffers, which are large direct allocations
 * freed only by the garbage collector; sharing a JVM with the rendering tests would
 * add that pressure to an already memory-heavy class. The one test here that
 * prepares a process first shrinks the standard duration so it allocates little, and
 * never renders.</p>
 */
public class ArrangementGenerationElitismTest extends TestSuiteBase {

	/**
	 * Builds a health score carrying the given output path. The path need not name an
	 * existing file: the record attaches the score and derives its key from the path
	 * without reading audio from disk.
	 *
	 * @param output the output file path the score reports
	 * @return a health score reporting that output
	 */
	private AudioHealthScore score(String output) {
		return new AudioHealthScore(44_100, 0.5, output, List.of(), List.of());
	}

	/** A check run against a process that has been prepared but never renders. */
	private interface PreparedCheck {
		/**
		 * Runs the check.
		 *
		 * @param process   the prepared process
		 * @param optimizer the optimizer the process prepared
		 */
		void run(ArrangementGenerationProcess process, AudioSceneOptimizer optimizer);
	}

	/**
	 * Prepares a process over a small scene, with the health computation's standard
	 * duration shrunk so preparation (which never renders here) allocates little, runs
	 * the given check against it, and restores the duration and destroys the process
	 * afterwards.
	 *
	 * @param networksPath the records file the process persists to
	 * @param check        the check to run against the prepared process
	 * @throws Exception if the process cannot be prepared
	 */
	private void withPreparedProcess(String networksPath, PreparedCheck check) throws Exception {
		new File("results").mkdirs();
		File networksFile = new File(networksPath);
		networksFile.delete();
		new File(AudioSceneOptimizer.POPULATION_FILE).delete();

		AudioScene<?> scene = new AudioScene<>(120.0, 2, 2, OutputLine.sampleRate);
		scene.getGenerationManager().setSettings(new GenerationManager.Settings());

		ArrangementGenerationProcess process =
				new ArrangementGenerationProcess(networksFile.getPath());

		// The health computation's wave buffers are sized to the standard duration;
		// shrink it so preparing this process (which never renders) allocates little.
		int standardDuration = HealthComputationAdapter.standardDurationSeconds;

		try {
			HealthComputationAdapter.setStandardDuration(2);
			process.prepare(scene, 1);
			check.run(process, process.getOptimizer());
		} finally {
			HealthComputationAdapter.setStandardDuration(standardDuration);
			process.destroy();
		}
	}

	/**
	 * A carried-over genome - the optimizer's elite, the same genome object in the
	 * next population - keeps the record it already had, and its score, when the
	 * records are rebuilt at the breeding-complete hook. Without re-delivering any
	 * score, the elite's record must still be its original object carrying its
	 * original score, while a genome new to the population starts with a fresh,
	 * unscored record. Driven through the optimizer's real breeding-complete hook,
	 * without rendering audio.
	 *
	 * @throws Exception if the process cannot be prepared
	 */
	@Test(timeout = 120_000)
	public void carriedOverGenomeKeepsItsRecordAndScore() throws Exception {
		withPreparedProcess("results/process-elite-records.xml", (process, optimizer) -> {
			Assert.assertEquals("prepare must apply the default elite count to the optimizer,"
							+ " so the best networks are carried across cycles",
					ArrangementGenerationProcess.DEFAULT_ELITE_COUNT, optimizer.getEliteCount());

			ProjectedGenome elite = new ProjectedGenome(PackedCollection.of(0.10, 0.20, 0.30));
			ProjectedGenome newcomer = new ProjectedGenome(PackedCollection.of(0.70, 0.80, 0.90));

			GenomicNetwork eliteRecord = new GenomicNetwork(0, elite);
			AudioHealthScore eliteScore = score("results/elite.wav");
			eliteRecord.setHealthScore(eliteScore);
			process.setNetworks(List.of(eliteRecord));

			// The elite genome object is carried unchanged into the next population.
			optimizer.setPopulation(new AudioScenePopulation(process.getLocalScene(),
					new ArrayList<>(List.of(elite, newcomer))));

			// Rebuilds the records for the new population.
			optimizer.breedingComplete();

			List<GenomicNetwork> records = process.getNetworks();
			Assert.assertEquals("Both population genomes must have a record",
					2, records.size());

			GenomicNetwork carried = records.stream()
					.filter(g -> g.getGenome() == elite)
					.findFirst().orElse(null);
			Assert.assertNotNull("The carried-over genome lost its record in the rebuild",
					carried);
			Assert.assertSame("The carried-over genome must keep its existing record object",
					eliteRecord, carried);
			Assert.assertSame("The carried-over record must keep its score without re-delivery",
					eliteScore, carried.getHealthScore());

			GenomicNetwork fresh = records.stream()
					.filter(g -> g.getGenome() == newcomer)
					.findFirst().orElse(null);
			Assert.assertNotNull("The newcomer must have a record", fresh);
			Assert.assertNull("The newcomer must start unscored", fresh.getHealthScore());
		});
	}

	/**
	 * Records are matched by genome signature rather than object identity, and each
	 * existing record is reused at most once. The population holds two distinct genome
	 * objects that both carry the signature of the one existing record (as happens
	 * when persistence round-trips a genome into a new object, and a bred child
	 * repeats it), placed after an unrelated newcomer. Exactly one of them must take
	 * over the existing record - with its score, its genome replaced by the population's
	 * object and its index moved to the genome's new position - while the other gets a
	 * fresh, unscored record of its own.
	 *
	 * @throws Exception if the process cannot be prepared
	 */
	@Test(timeout = 120_000)
	public void signatureMatchedRecordIsReusedAtMostOnce() throws Exception {
		withPreparedProcess("results/process-elite-signatures.xml", (process, optimizer) -> {
			ProjectedGenome original = new ProjectedGenome(PackedCollection.of(0.15, 0.25, 0.35));
			ProjectedGenome firstCopy = new ProjectedGenome(PackedCollection.of(0.15, 0.25, 0.35));
			ProjectedGenome secondCopy = new ProjectedGenome(PackedCollection.of(0.15, 0.25, 0.35));
			ProjectedGenome newcomer = new ProjectedGenome(PackedCollection.of(0.60, 0.50, 0.40));
			Assert.assertEquals("The copies must share the original's signature",
					original.signature(), firstCopy.signature());

			GenomicNetwork existingRecord = new GenomicNetwork(0, original);
			AudioHealthScore existingScore = score("results/signature.wav");
			existingRecord.setHealthScore(existingScore);
			process.setNetworks(List.of(existingRecord));

			optimizer.setPopulation(new AudioScenePopulation(process.getLocalScene(),
					new ArrayList<>(List.of(newcomer, firstCopy, secondCopy))));
			optimizer.breedingComplete();

			List<GenomicNetwork> records = process.getNetworks();
			Assert.assertEquals("Every population genome must have exactly one record",
					3, records.size());

			for (int i = 0; i < records.size(); i++) {
				Assert.assertEquals("Records must be indexed by population position",
						i, records.get(i).getIndex());
			}

			Assert.assertSame("The newcomer must lead the records, as it leads the population",
					newcomer, records.get(0).getGenome());
			Assert.assertNull("The newcomer must start unscored", records.get(0).getHealthScore());

			GenomicNetwork reused = records.get(1);
			Assert.assertSame("The first genome matching the signature must reuse the existing record",
					existingRecord, reused);
			Assert.assertSame("The reused record must hold the population's genome object",
					firstCopy, reused.getGenome());
			Assert.assertSame("The reused record must keep its score",
					existingScore, reused.getHealthScore());

			GenomicNetwork duplicate = records.get(2);
			Assert.assertNotSame("An existing record must not be reused twice",
					existingRecord, duplicate);
			Assert.assertSame("The second matching genome must get its own record",
					secondCopy, duplicate.getGenome());
			Assert.assertNull("The second matching genome's record must start unscored",
					duplicate.getHealthScore());
		});
	}

	/**
	 * A population of two, with one elite and one child, ends the cycle with records for
	 * the elite and for a genuinely new child. The non-elite parent's record must not
	 * survive under its old genome id.
	 *
	 * <p>This reproduces the reported Arrange list defect. The non-elite parent was bred
	 * from the elite in an earlier cycle, so every parameter lies within the breeding scale
	 * of the elite's. The default breeder used to move each parameter by up to the whole
	 * distance, so the child of that pair came out as an exact copy of the non-elite
	 * parent. The copy had the parent's signature, so the record rebuild reused the parent's
	 * record: the list kept the parent's row, id, duration and score every cycle, and the
	 * population never moved on. The child is bred here by the optimizer's own breeder and
	 * the records are rebuilt through the real breeding-complete hook. No audio is
	 * rendered.</p>
	 *
	 * @throws Exception if the process cannot be prepared
	 */
	@Test(timeout = 120_000)
	public void populationOfTwoRecordsTheBredChildNotTheReplacedParent() throws Exception {
		withPreparedProcess("results/process-elite-pair.xml", (process, optimizer) -> {
			ProjectedGenome elite = new ProjectedGenome(PackedCollection.of(0.400, 0.450, 0.500, 0.550));
			// Bred from the elite earlier: within the smallest breeding scale of it everywhere.
			ProjectedGenome parent = new ProjectedGenome(PackedCollection.of(0.404, 0.446, 0.503, 0.552));

			GenomicNetwork eliteRecord = new GenomicNetwork(0, elite);
			eliteRecord.setHealthScore(score("results/pair-elite.wav"));
			GenomicNetwork parentRecord = new GenomicNetwork(1, parent);
			parentRecord.setHealthScore(score("results/pair-parent.wav"));
			process.setNetworks(List.of(eliteRecord, parentRecord));

			// One elite, then one child bred from the pair, as PopulationOptimizer.iterate()
			// assembles the next population.
			List<Genome<PackedCollection>> next = new ArrayList<>(List.of(elite));
			optimizer.breed(next, elite, parent);
			Assert.assertEquals("The pair must breed one child beside the elite", 2, next.size());

			optimizer.setPopulation(new AudioScenePopulation(process.getLocalScene(), next));
			optimizer.breedingComplete();

			List<GenomicNetwork> records = process.getNetworks();
			Assert.assertEquals("The records must hold exactly the population's genomes",
					next.size(), records.size());

			for (int i = 0; i < next.size(); i++) {
				Assert.assertEquals("Record " + i + " must carry the population's genome " + i,
						next.get(i).signature(), records.get(i).getGenome().signature());
			}

			Assert.assertSame("The elite must keep its record", eliteRecord, records.get(0));
			Assert.assertNotEquals("The bred child is a copy of the non-elite parent it replaced",
					parent.signature(), records.get(1).getGenome().signature());
			Assert.assertNotSame("The replaced parent's record must not stand in for the child",
					parentRecord, records.get(1));
			Assert.assertNull("The child's record must start unscored, not with the parent's score",
					records.get(1).getHealthScore());
		});
	}

	/**
	 * A run persists its records in the optimizer's final, health-ordered population
	 * order rather than the pre-scoring order the records were last rebuilt in. The
	 * records start in pre-scoring order - the carried elite first, a stronger child
	 * after it - while the optimizer's population holds the health order a scored
	 * cycle leaves (the child first). After {@link ArrangementGenerationProcess#run()}
	 * both the reloaded records and the population file the next run reads from must
	 * lead with the child, so the next run's elite is the best genome, not the old
	 * one. The run is configured for zero cycles, so it renders nothing.
	 *
	 * @throws Exception if the process cannot be prepared or run
	 */
	@Test(timeout = 120_000)
	public void runPersistsRecordsInHealthOrder() throws Exception {
		withPreparedProcess("results/process-elite-order.xml", (process, optimizer) -> {
			ProjectedGenome oldElite = new ProjectedGenome(PackedCollection.of(0.11, 0.21, 0.31));
			ProjectedGenome strongChild = new ProjectedGenome(PackedCollection.of(0.61, 0.51, 0.41));

			GenomicNetwork eliteRecord = new GenomicNetwork(0, oldElite);
			eliteRecord.setHealthScore(score("results/old-elite.wav"));
			GenomicNetwork childRecord = new GenomicNetwork(1, strongChild);
			childRecord.setHealthScore(score("results/strong-child.wav"));
			process.setNetworks(List.of(eliteRecord, childRecord));

			// The health order a scored cycle leaves the population in.
			optimizer.setPopulation(new AudioScenePopulation(process.getLocalScene(),
					new ArrayList<>(List.of(strongChild, oldElite))));
			optimizer.setIterationsPerRun(0);

			try {
				process.run();

				List<GenomicNetwork> records = process.getNetworks();
				Assert.assertEquals("Both genomes must keep a record", 2, records.size());
				Assert.assertEquals("The best genome must lead the persisted records",
						strongChild.signature(), records.get(0).getGenome().signature());
				Assert.assertEquals("The weaker genome must follow it",
						oldElite.signature(), records.get(1).getGenome().signature());

				List<Genome<PackedCollection>> persisted;
				try (FileInputStream in = new FileInputStream(AudioSceneOptimizer.POPULATION_FILE)) {
					persisted = AudioScenePopulation.read(in);
				}

				Assert.assertEquals("The population file must hold both genomes", 2, persisted.size());
				Assert.assertEquals("The population file the next run reads must lead with the best genome",
						strongChild.signature(), persisted.get(0).signature());
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		});
	}

	/**
	 * A run whose cycle leaves some genomes unscored still persists the records, with
	 * the score the cycle did deliver, before reporting the failure.
	 *
	 * <p>The cycle is a real one: the optimizer reads and breeds a population of two,
	 * rebuilds the records at its population-ready hook, and evaluates both genomes in
	 * {@code orderByHealth}. Each evaluation fails at the optimizer's evaluation hook,
	 * before anything renders, so the cycle ends in the optimizer's own
	 * {@link PopulationEvaluationException}. Before the first genome's evaluation fails,
	 * its score is delivered through the optimizer's real health listener, as a
	 * completed render would deliver it, so the cycle ends with one genome scored and
	 * one not. The run must rethrow that exception, and a fresh process reading the
	 * records file must find both genomes' records, the first one carrying its score
	 * and the other one unscored.</p>
	 *
	 * @throws Exception if the process cannot be prepared or run
	 */
	@Test(timeout = 120_000)
	public void runPersistsScoredRecordsWhenACycleLeavesGenomesUnscored() throws Exception {
		String networksPath = "results/process-elite-unscored.xml";
		int populationSize = PopulationOptimizer.popSize;

		try {
			PopulationOptimizer.popSize = 2;

			withPreparedProcess(networksPath, (process, optimizer) -> {
				// An initialized population, so reading the empty population file only
				// generates genomes rather than building the scene's cells.
				optimizer.setPopulation(new AudioScenePopulation(process.getLocalScene(),
						new ArrayList<>()));
				optimizer.setIterationsPerRun(1);

				AtomicReference<String> scoredSignature = new AtomicReference<>();
				Consumer<String> evaluation = optimizer.getEvaluationListener();
				optimizer.setEvaluationListener(signature -> {
					evaluation.accept(signature);
					if (signature == null) return;

					if (scoredSignature.compareAndSet(null, signature)) {
						optimizer.getHealthListener().accept(signature, score("results/scored.wav"));
					}

					throw new IllegalStateException("Evaluation of " + signature + " failed");
				});

				PopulationEvaluationException failure = null;

				try {
					process.run();
				} catch (PopulationEvaluationException e) {
					failure = e;
				} catch (IOException e) {
					throw new RuntimeException(e);
				}

				Assert.assertNotNull("A cycle that left genomes unscored must still be reported",
						failure);
				Assert.assertEquals("Both genomes of the cycle must have been evaluated",
						2, failure.getEvaluatedCount());
				Assert.assertNotNull("One genome must have delivered a score", scoredSignature.get());

				ArrangementGenerationProcess reloaded = new ArrangementGenerationProcess(networksPath);
				reloaded.loadNetworks();
				List<GenomicNetwork> records = reloaded.getNetworks();
				Assert.assertEquals("Every genome of the cycle must have a persisted record",
						2, records.size());

				List<GenomicNetwork> scored = records.stream()
						.filter(r -> scoredSignature.get().equals(r.getGenome().signature()))
						.collect(Collectors.toList());
				Assert.assertEquals("The scored genome must have exactly one record", 1, scored.size());
				Assert.assertNotNull("The scored genome's record must keep its score",
						scored.get(0).getHealthScore());

				GenomicNetwork unscored = records.stream()
						.filter(r -> r != scored.get(0))
						.findFirst().orElseThrow();
				Assert.assertNull("The genome left unscored must not carry a score",
						unscored.getHealthScore());
			});
		} finally {
			PopulationOptimizer.popSize = populationSize;
		}
	}

	/**
	 * Rebuilding the records against an optimizer that holds no population leaves the
	 * records exactly as they are, rather than failing or emptying them.
	 *
	 * @throws Exception if the process cannot be prepared
	 */
	@Test(timeout = 120_000)
	public void refreshWithoutPopulationKeepsRecords() throws Exception {
		withPreparedProcess("results/process-elite-nopop.xml", (process, optimizer) -> {
			GenomicNetwork record = new GenomicNetwork(0,
					new ProjectedGenome(PackedCollection.of(0.12, 0.22, 0.32)));
			process.setNetworks(List.of(record));

			optimizer.setPopulation(null);
			process.refreshNetworks();

			List<GenomicNetwork> records = process.getNetworks();
			Assert.assertEquals("The records must be left unchanged", 1, records.size());
			Assert.assertSame("The existing record must be kept", record, records.get(0));
		});
	}

	/**
	 * The process defaults to a small positive elite count, accepts a reconfigured
	 * one, and rejects a negative one. This exercises the configuration surface
	 * without preparing a run, so it allocates nothing.
	 */
	@Test(timeout = 60_000)
	public void eliteCountConfiguration() {
		ArrangementGenerationProcess process =
				new ArrangementGenerationProcess("results/process-elite-config.xml");

		Assert.assertTrue("The default elite count must be positive",
				process.getEliteCount() > 0);
		Assert.assertEquals("The default elite count must match the documented default",
				ArrangementGenerationProcess.DEFAULT_ELITE_COUNT, process.getEliteCount());

		process.setEliteCount(3);
		Assert.assertEquals("A reconfigured elite count must be reported",
				3, process.getEliteCount());

		try {
			process.setEliteCount(-1);
			Assert.fail("A negative elite count must throw IllegalArgumentException");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}
}
