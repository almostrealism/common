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

package org.almostrealism.studio.persistence.test;

import org.almostrealism.audio.AnalysisKind;
import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.WaveFeatureCleanup;
import org.almostrealism.audio.analysis.KeyEstimator;
import org.almostrealism.audio.analysis.TempoEstimator;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.InstrumentClassification;
import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.studio.persistence.test.support.LogSpectrumFeatureProvider;
import org.almostrealism.studio.persistence.test.support.SineWaveFiles;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Proves that a correction a person makes while an analysis job holds a stale copy of the
 * record is never replaced by that job's write ({@link AudioLibrary#update}), that a removed
 * correction's cleared estimator version is not resurrected by the job (even when the correction
 * was set and removed again while it ran), that a record removed while a job runs stays removed,
 * that a correction completing a record makes it visible at once, that record listeners hear about
 * every written record (including {@link AudioLibrary#include} and {@link AudioLibrary#persist}),
 * that a cleanup counts only the records it actually cleaned, and that
 * {@link AudioLibrary#staleAnalysisKinds()} names exactly the analysis kinds a pass is for.
 *
 * <p>The interleaving is deterministic: the job's tempo estimator blocks until the test has
 * made its correction, so the job is known to hold a copy read before the correction.</p>
 */
public class AudioLibraryUpdateTest extends TestSuiteBase {

	/** Sample rate of the library's audio, in Hz. */
	private static final int SAMPLE_RATE = 44100;

	/** Duration of the sample, in seconds. */
	private static final double SAMPLE_DURATION = 0.25;

	/** Feature frames per sample. */
	private static final int FEATURE_FRAMES = 16;

	/** Feature width of the model. */
	private static final int BINS = 32;

	/** Identifier of the feature model. */
	private static final String MODEL = "feature-model";

	/** A key a person assigns. */
	private static final MusicalKey USER_KEY =
			MusicalKey.userSet(WesternChromaticSystem.INSTANCE, 9, WesternScales.minorShape());

	/** A tempo a person assigns. */
	private static final Tempo USER_TEMPO = Tempo.userSet(98.0);

	/** A type a person assigns. */
	private static final InstrumentClassification USER_TYPE = InstrumentClassification.userSet("bass");

	/** The key the key stub reports. */
	private static final MusicalKey COMPUTED_KEY =
			new MusicalKey(WesternChromaticSystem.INSTANCE, 0, WesternScales.majorShape(), 0.9);

	/** Temporary directory holding the samples and the store. */
	private Path tempDir;

	/** Directory of the library's sample files. */
	private Path samplesDir;

	/** The store under test; it records every record it decodes. */
	private TrackingStore store;

	/** A library with no store, made by a test that needs one; stopped after the test. */
	private AudioLibrary memory;

	/** The library under test. */
	private AudioLibrary library;

	/** Errors reported by analysis jobs. */
	private final List<Exception> errors = Collections.synchronizedList(new ArrayList<>());

	/**
	 * Creates one sample and analyses it once with features only, so the record exists with
	 * no key or tempo.
	 *
	 * @throws Exception if the library fails
	 */
	@Before
	public void setUp() throws Exception {
		tempDir = Files.createTempDirectory("audio-library-update-test");
		samplesDir = Files.createDirectories(tempDir.resolve("samples"));
		SineWaveFiles.generate(samplesDir, 1, SAMPLE_RATE, SAMPLE_DURATION);

		store = new TrackingStore(Files.createDirectories(tempDir.resolve("store")).toFile());
		library = new AudioLibrary(new FileWaveDataProviderNode(samplesDir.toFile()), SAMPLE_RATE, store);
		library.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(
				FEATURE_FRAMES, BINS, SAMPLE_RATE, SAMPLE_DURATION, MODEL));
		library.setErrorListener(errors::add);
		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());
	}

	/**
	 * Stops the library and closes the store.
	 *
	 * @throws IOException if the store cannot be closed
	 */
	@After
	public void tearDown() throws IOException {
		if (library != null) library.stop();
		if (memory != null) memory.stop();
		if (store != null) store.close();
	}

	/** Returns the identifier of the one record. */
	private String identifier() {
		List<String> ids = new ArrayList<>(store.allIdentifiers());
		Assert.assertEquals(1, ids.size());
		return ids.get(0);
	}

	/**
	 * A key, tempo, type and rank set while the job that estimates key and tempo holds a copy read
	 * before the correction all survive that job's write.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void correctionDuringAnalysisSurvivesTheJobsWrite() throws Exception {
		String id = identifier();
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		library.getWaveDetailsFactory().setKeyEstimator(new StubKeyEstimator("key-a"));
		library.getWaveDetailsFactory().setTempoEstimator(tempo);

		CompletableFuture<Void> pass = library.refresh();
		Assert.assertTrue("the analysis job did not start", tempo.started.await(60, TimeUnit.SECONDS));

		WaveDetails written = library.update(id, details -> {
			details.setKeyOverride(USER_KEY);
			details.setTempoOverride(USER_TEMPO);
			details.setInstrumentOverride(USER_TYPE);
			details.setRank(7.0);
		});
		Assert.assertNotNull(written);

		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());

		WaveDetails stored = store.get(id);
		Assert.assertEquals("the key correction was lost", USER_KEY, stored.getKey());
		Assert.assertEquals("the tempo correction was lost", USER_TEMPO, stored.getTempo());
		Assert.assertEquals("the type correction was lost", USER_TYPE, stored.getInstrument());
		Assert.assertEquals("the rank was lost", 7.0, stored.getRank(), 0.0);
		Assert.assertEquals("the job's estimate is kept under the correction",
				COMPUTED_KEY, stored.getComputedKey());
	}

	/**
	 * Without a store, the analysis job and a correction share the library's one instance of the
	 * record; a key, tempo and rank set while the job holds it still survive the job's write, next
	 * to the job's estimate.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void correctionDuringAnalysisSurvivesWithoutAStore() throws Exception {
		String id = identifier();
		memoryLibrary();

		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		memory.getWaveDetailsFactory().setKeyEstimator(new StubKeyEstimator("key-a"));
		memory.getWaveDetailsFactory().setTempoEstimator(tempo);
		CompletableFuture<Void> pass = memory.refresh();
		Assert.assertTrue(tempo.started.await(60, TimeUnit.SECONDS));

		memory.update(id, details -> {
			details.setKeyOverride(USER_KEY);
			details.setTempoOverride(USER_TEMPO);
			details.setRank(7.0);
		});
		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());

		WaveDetails current = memory.get(id);
		Assert.assertEquals("the key correction was lost", USER_KEY, current.getKey());
		Assert.assertEquals("the tempo correction was lost", USER_TEMPO, current.getTempo());
		Assert.assertEquals("the rank was lost", 7.0, current.getRank(), 0.0);
		Assert.assertEquals("the job's estimate was lost", COMPUTED_KEY, current.getComputedKey());
	}

	/**
	 * Without a store, a tempo correction set and removed again while the tempo estimator runs on
	 * the shared instance discards that estimate: the estimator does not write back its version over
	 * the removal, so the next pass estimates the tempo as the removal asked.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void correctionSetAndRemovedDuringEstimationWithoutAStoreIsReEstimated() throws Exception {
		String id = identifier();
		memoryLibrary();

		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		memory.getWaveDetailsFactory().setTempoEstimator(tempo);
		CompletableFuture<Void> pass = memory.refresh();
		Assert.assertTrue(tempo.started.await(60, TimeUnit.SECONDS));

		memory.update(id, details -> details.setTempoOverride(USER_TEMPO));
		memory.update(id, details -> details.setTempoOverride(null));
		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());

		Assert.assertEquals("the estimator wrote its version back over the removal",
				"", memory.get(id).getTempoEstimatorVersion());
		Assert.assertFalse("a record owing a tempo estimate is complete", memory.getAllIdentifiers().contains(id));

		BlockingTempoEstimator again = new BlockingTempoEstimator("tempo-a", 0);
		memory.getWaveDetailsFactory().setTempoEstimator(again);
		memory.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals("the tempo was not re-estimated", 0, again.started.getCount());
		Assert.assertEquals("tempo-a", memory.get(id).getTempoEstimatorVersion());
	}

	/**
	 * Without a store, a record included while a job analyses the cached instance replaces that
	 * instance; the job's write then merges the person-owned fields of the record now cached rather
	 * than overwriting it with its stale instance.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void analysisWithoutAStoreMergesTheCurrentCachedRecord() throws Exception {
		String id = identifier();
		memoryLibrary();

		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		memory.getWaveDetailsFactory().setTempoEstimator(tempo);
		CompletableFuture<Void> pass = memory.refresh();
		Assert.assertTrue(tempo.started.await(60, TimeUnit.SECONDS));

		WaveDetails replacement = new WaveDetails(id);
		replacement.setKeyOverride(USER_KEY);
		replacement.setInstrumentOverrideNone();
		replacement.setRank(5.0);
		memory.include(replacement);
		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());

		WaveDetails current = memory.get(id);
		Assert.assertEquals("the included record's correction was lost", USER_KEY, current.getKey());
		Assert.assertTrue("the included record's none correction was lost", current.isInstrumentOverrideNone());
		Assert.assertEquals("the included record's rank was lost", 5.0, current.getRank(), 0.0);
		Assert.assertEquals("tempo-a", current.getTempoEstimatorVersion());
	}

	/**
	 * A removal that lands right after an analysis job's write — here made by a record listener
	 * during that write, under the record's lock, which is the earliest any removal can run — leaves
	 * the record out of the completeness and persistence indexes: the job updates them with its
	 * write, not after it, so it cannot publish the removed identifier again.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void removalAfterAJobsWriteIsNotRepublished() throws Exception {
		String id = identifier();
		library.getWaveDetailsFactory().setKeyEstimator(new StubKeyEstimator("key-a"));
		AtomicInteger writesHeard = new AtomicInteger();
		library.addRecordListener(written -> {
			if (writesHeard.getAndIncrement() == 0) library.remove(id);
		});

		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());
		Assert.assertEquals("the job did not write", 1, writesHeard.get());
		Assert.assertNull(store.get(id));
		Assert.assertFalse("the job republished a removed record", library.getAllIdentifiers().contains(id));
		Assert.assertFalse(library.getPersistentIdentifiers().contains(id));
	}

	/**
	 * A cleanup releases every record the store decodes for it: the scan copy and the second copy the
	 * atomic update reads, both when the update writes (stale data removed) and when it does not
	 * (the record was cleaned elsewhere after the scan read it, so the update's re-check finds
	 * nothing stale).
	 */
	@Test(timeout = 180000)
	public void cleanupReleasesEveryRecordItDecodes() {
		String id = identifier();
		addOldModelFeatures(id);
		WaveFeatureCleanup first = WaveFeatureCleanup.report(library, MODEL);
		Assert.assertNotNull("the record has no frequency data to release", store.get(id).getFreqData());

		store.decoded.clear();
		Assert.assertEquals(1, first.remove());
		assertAllReleased("a cleanup that wrote");

		addOldModelFeatures(id);
		WaveFeatureCleanup second = WaveFeatureCleanup.report(library, MODEL);
		store.decoded.clear();
		store.afterNextGet = () -> store.cleanDirectly(id);
		Assert.assertEquals("a record cleaned after the scan was counted", 0, second.remove());
		Assert.assertNull("the store hook did not run", store.afterNextGet);
		assertAllReleased("a cleanup that wrote nothing");
	}

	/**
	 * A record marked persistent while a job that did not ask for persistence holds a copy read
	 * before the mark stays persistent after the job's write, in the store and in the index.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void persistentFlagSetDuringAnalysisSurvivesTheJobsWrite() throws Exception {
		String id = identifier();
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		CompletableFuture<WaveDetails> job = startNonPersistentJob(library, id, tempo);

		library.update(id, details -> details.setPersistent(true));
		tempo.release.countDown();
		Assert.assertNotNull(job.get(120, TimeUnit.SECONDS));
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());

		Assert.assertTrue("the job wrote its stale flag over the mark", store.get(id).isPersistent());
		Assert.assertTrue(library.getPersistentIdentifiers().contains(id));
	}

	/**
	 * Clearing a record's persistent flag, through {@link AudioLibrary#update} or
	 * {@link AudioLibrary#include}, takes its identifier out of the persistence index.
	 */
	@Test(timeout = 180000)
	public void clearingThePersistentFlagLeavesTheIndex() {
		String id = identifier();
		library.update(id, details -> details.setPersistent(true));
		Assert.assertTrue(library.getPersistentIdentifiers().contains(id));
		library.update(id, details -> details.setPersistent(false));
		Assert.assertFalse("update left a cleared record in the index", library.getPersistentIdentifiers().contains(id));

		WaveDetails included = store.get(id);
		included.setPersistent(true);
		library.include(included);
		Assert.assertTrue(library.getPersistentIdentifiers().contains(id));
		included.setPersistent(false);
		library.include(included);
		Assert.assertFalse("include left a cleared record in the index", library.getPersistentIdentifiers().contains(id));
	}

	/**
	 * In a store-backed library, a job whose write a removal rejects releases the snapshot it
	 * analysed: no decoded record keeps its frequency data or audio.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void jobRejectedByARemovalReleasesItsRecord() throws Exception {
		String id = identifier();
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		store.decoded.clear();
		CompletableFuture<WaveDetails> job = startNonPersistentJob(library, id, tempo);
		Assert.assertFalse("the job decoded no record", store.decoded.isEmpty());

		library.remove(id);
		tempo.release.countDown();
		Assert.assertNull("a rejected job returned a record", job.handle((d, e) -> d).get(120, TimeUnit.SECONDS));
		Assert.assertNull(store.get(id));
		for (WaveDetails decoded : store.decoded) {
			Assert.assertNull("the rejected record kept its frequency data", decoded.getFreqData());
			Assert.assertNull("the rejected record kept its audio", decoded.getData());
		}
	}

	/**
	 * Without a store, a job whose write a removal rejects analysed the library's shared instance,
	 * which others may hold, so that instance is not released.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void jobRejectedByARemovalKeepsASharedRecord() throws Exception {
		String id = identifier();
		memoryLibrary();
		WaveDetails shared = memory.get(id);
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		CompletableFuture<WaveDetails> job = startNonPersistentJob(memory, id, tempo);

		memory.remove(id);
		tempo.release.countDown();
		Assert.assertNull(job.handle((d, e) -> d).get(120, TimeUnit.SECONDS));
		Assert.assertNotNull("the shared record was released", shared.getFreqData());
	}

	/**
	 * Configures the given blocking tempo estimator, makes the record incomplete and not persistent,
	 * and starts a job for the sample file that does not ask for persistence, returning once the job
	 * holds its copy of the record and waits in the estimator.
	 *
	 * @param lib   the library
	 * @param id    the record's identifier
	 * @param tempo the estimator the job blocks in
	 * @return the job's result
	 * @throws Exception if the job does not start
	 */
	private CompletableFuture<WaveDetails> startNonPersistentJob(AudioLibrary lib, String id,
																 BlockingTempoEstimator tempo) throws Exception {
		lib.getWaveDetailsFactory().setTempoEstimator(tempo);
		WaveDetails written = lib.update(id, details -> details.setPersistent(false));
		if (lib.getStore() != null) written.releaseAllData();
		Assert.assertFalse("the record is still complete", lib.getAllIdentifiers().contains(id));

		CompletableFuture<WaveDetails> job = lib.getDetailsForFile(sampleFile(), true);
		Assert.assertTrue("the analysis job did not start", tempo.started.await(60, TimeUnit.SECONDS));
		return job;
	}

	/**
	 * Returns the path of the one sample file.
	 *
	 * @return the sample file's path
	 * @throws IOException if the samples directory cannot be listed
	 */
	private String sampleFile() throws IOException {
		try (Stream<Path> files = Files.list(samplesDir)) {
			return files.findFirst().orElseThrow().toString();
		}
	}

	/**
	 * In a store-backed library, a job whose store write throws (an unchecked I/O failure) releases
	 * the snapshot it analysed, just as a job whose write a removal rejects does: no decoded record
	 * keeps its frequency data or audio.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void jobWhoseWriteFailsReleasesItsRecord() throws Exception {
		String id = identifier();
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		store.decoded.clear();
		CompletableFuture<WaveDetails> job = startNonPersistentJob(library, id, tempo);
		Assert.assertFalse("the job decoded no record", store.decoded.isEmpty());

		store.failNextPut = true;
		tempo.release.countDown();
		Assert.assertNull("a failed job returned a record", job.handle((d, e) -> d).get(120, TimeUnit.SECONDS));
		Assert.assertFalse("the store write did not fail", store.failNextPut);
		for (WaveDetails decoded : store.decoded) {
			Assert.assertNull("the failed job's record kept its frequency data", decoded.getFreqData());
			Assert.assertNull("the failed job's record kept its audio", decoded.getData());
		}
	}

	/**
	 * In a store-backed library, a job whose re-analysis of the stored record throws (here the tempo
	 * estimator fails) releases the snapshot it was analysing: no decoded record keeps its frequency
	 * data or audio, even though the job never reached its write.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void jobWhoseAnalysisFailsReleasesItsRecord() throws Exception {
		String id = identifier();
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		tempo.fail = true;
		store.decoded.clear();
		CompletableFuture<WaveDetails> job = startNonPersistentJob(library, id, tempo);
		Assert.assertFalse("the job decoded no record", store.decoded.isEmpty());

		tempo.release.countDown();
		Assert.assertNull("a failed job returned a record", job.handle((d, e) -> d).get(120, TimeUnit.SECONDS));
		Assert.assertFalse("the analysis did not fail", errors.isEmpty());
		for (WaveDetails decoded : store.decoded) {
			Assert.assertNull("the failed analysis kept its frequency data", decoded.getFreqData());
			Assert.assertNull("the failed analysis kept its audio", decoded.getData());
		}
	}

	/**
	 * A store write that fails while replacing a complete record with an incomplete one leaves the
	 * stored record unchanged, so its identifier stays in the completeness index rather than
	 * dropping out of {@link AudioLibrary#getAllIdentifiers()} and {@link AudioLibrary#allDetails()}.
	 */
	@Test(timeout = 180000)
	public void failedWriteKeepsAnUnchangedCompleteRecordIndexed() {
		String id = identifier();
		Assert.assertTrue(library.getAllIdentifiers().contains(id));

		store.failNextPut = true;
		try {
			library.update(id, details -> details.removeOtherModelFeatures("other-model"));
			Assert.fail("the store write did not fail");
		} catch (UncheckedIOException expected) {
			// the simulated disk failure
		}

		WaveDetails stored = store.get(id);
		Assert.assertTrue("the failed write changed the stored record", library.isComplete(stored));
		stored.releaseAllData();
		Assert.assertTrue("a failed write dropped an unchanged complete record from the index",
				library.getAllIdentifiers().contains(id));
	}

	/**
	 * Without a store, a persistent flag cleared right after an analysis job's write that asked for
	 * persistence — here by a record listener during that write, under the record's lock, the earliest
	 * a concurrent update can run — stays cleared: the job does not set the flag on the shared record
	 * again after its write, which would leave the record persistent but out of the persistence index.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void persistentFlagClearedAfterAJobsWriteStaysClearedWithoutAStore() throws Exception {
		String id = identifier();
		memoryLibrary();
		memory.getWaveDetailsFactory().setTempoEstimator(new BlockingTempoEstimator("tempo-a", 0));
		memory.update(id, details -> details.setPersistent(false));
		Assert.assertFalse("the record is still complete", memory.getAllIdentifiers().contains(id));

		AtomicInteger writesHeard = new AtomicInteger();
		memory.addRecordListener(written -> {
			if (writesHeard.getAndIncrement() == 0) memory.update(id, details -> details.setPersistent(false));
		});

		Assert.assertNotNull(memory.getDetailsForFileAwait(sampleFile(), true));
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());
		Assert.assertTrue("the job did not write", writesHeard.get() >= 1);

		Assert.assertFalse("the job set a cleared persistent flag again", memory.get(id).isPersistent());
		Assert.assertFalse(memory.getPersistentIdentifiers().contains(id));
	}

	/**
	 * Asking for persistence of a record that needs no analysis (complete, but not in the
	 * completeness index) writes the flag: it is in the store, and still there after reopening it.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void persistenceOfACompleteRecordSurvivesReopening() throws Exception {
		String id = identifier();
		library.getWaveDetailsFactory().setTempoEstimator(new BlockingTempoEstimator("tempo-a", 0));
		library.update(id, details -> details.setPersistent(false)).releaseAllData();
		Assert.assertFalse("the record is still indexed as complete", library.getAllIdentifiers().contains(id));

		// The record holds every analysis the factory now computes, so the job only publishes it
		library.getWaveDetailsFactory().setTempoEstimator(null);
		WaveDetails details = library.getDetailsForFileAwait(sampleFile(), true);
		Assert.assertNotNull(details);
		Assert.assertTrue(library.getPersistentIdentifiers().contains(id));
		Assert.assertTrue("the record needing no analysis was not published", library.getAllIdentifiers().contains(id));

		library.stop();
		library = null;
		store.close();
		store = new TrackingStore(tempDir.resolve("store").toFile());
		Assert.assertTrue("the persistent flag was lost on reopening", store.get(id).isPersistent());
		Assert.assertTrue("the returned record is not persistent", details.isPersistent());
	}

	/**
	 * A record included while a job holds a copy of the record it replaces, with the same correction
	 * revision and no correction but a cleared key estimator version, keeps that cleared version: the
	 * replacement starts a new record history, so the job's equal revision does not let it write its
	 * older version back, and the next pass estimates the key.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void replacementIncludedDuringAnalysisKeepsItsClearedVersion() throws Exception {
		String id = identifier();
		StubKeyEstimator key = new StubKeyEstimator("key-a");
		library.getWaveDetailsFactory().setKeyEstimator(key);
		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals(1, key.calls.get());

		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		library.getWaveDetailsFactory().setTempoEstimator(tempo);
		CompletableFuture<Void> pass = library.refresh();
		Assert.assertTrue(tempo.started.await(60, TimeUnit.SECONDS));
		Assert.assertEquals("a current key is not estimated", 1, key.calls.get());

		WaveDetails replacement = store.get(id);
		replacement.setKeyEstimatorVersion("");
		Assert.assertEquals(0, replacement.getKeyCorrectionRevision());
		Assert.assertFalse(replacement.isKeyUserSet());
		library.include(replacement);
		replacement.releaseAllData();

		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);
		Assert.assertEquals("analysis must not fail: " + errors, 0, errors.size());

		Assert.assertEquals("the job wrote its version back over the replacement's",
				"", store.get(id).getKeyEstimatorVersion());
		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals("the key was not re-estimated", 2, key.calls.get());
	}

	/**
	 * Asserts that the store decoded at least the scan and update copies since it was last cleared,
	 * and that every one of them has released its audio and frequency tensors.
	 *
	 * @param when describes the cleanup, for the message
	 */
	private void assertAllReleased(String when) {
		Assert.assertTrue(when + " decoded no update copy", store.decoded.size() >= 2);
		for (WaveDetails decoded : store.decoded) {
			Assert.assertNull(when + " kept a decoded record's frequency data", decoded.getFreqData());
			Assert.assertNull(when + " kept a decoded record's audio", decoded.getData());
		}
	}

	/**
	 * Creates {@link #memory}, a library over the same samples with no store, and analyses it once
	 * with features only.
	 *
	 * @throws Exception if the library fails
	 */
	private void memoryLibrary() throws Exception {
		memory = new AudioLibrary(new FileWaveDataProviderNode(samplesDir.toFile()), SAMPLE_RATE);
		memory.getWaveDetailsFactory().setFeatureProvider(new LogSpectrumFeatureProvider(
				FEATURE_FRAMES, BINS, SAMPLE_RATE, SAMPLE_DURATION, MODEL));
		memory.setErrorListener(errors::add);
		memory.refresh().get(120, TimeUnit.SECONDS);
	}

	/**
	 * A user-none correction made while the job runs also survives: the stored record still says
	 * no key, and the estimate does not come back.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void userNoneDuringAnalysisSurvivesTheJobsWrite() throws Exception {
		String id = identifier();
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		library.getWaveDetailsFactory().setKeyEstimator(new StubKeyEstimator("key-a"));
		library.getWaveDetailsFactory().setTempoEstimator(tempo);

		CompletableFuture<Void> pass = library.refresh();
		Assert.assertTrue(tempo.started.await(60, TimeUnit.SECONDS));
		library.update(id, WaveDetails::setKeyOverrideNone);
		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);

		WaveDetails stored = store.get(id);
		Assert.assertTrue("the user-none correction was lost", stored.isKeyOverrideNone());
		Assert.assertNull(stored.getKey());
	}

	/**
	 * Removing a correction while a job that started with it is running clears the key estimator
	 * version for good: the job skipped the user-set key and still holds the old version, which must
	 * not be written back, so the next pass estimates the key.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void removedCorrectionIsReEstimatedAfterAnInterleavedJob() throws Exception {
		String id = identifier();
		library.update(id, details -> {
			details.setKeyOverride(USER_KEY);
			details.setKeyEstimatorVersion("key-a");
		});

		StubKeyEstimator key = new StubKeyEstimator("key-a");
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		library.getWaveDetailsFactory().setKeyEstimator(key);
		library.getWaveDetailsFactory().setTempoEstimator(tempo);

		CompletableFuture<Void> pass = library.refresh();
		Assert.assertTrue(tempo.started.await(60, TimeUnit.SECONDS));
		Assert.assertEquals("a user-set key is not estimated", 0, key.calls.get());

		library.update(id, details -> details.setKeyOverride(null));
		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);

		WaveDetails stored = store.get(id);
		Assert.assertFalse(stored.isKeyUserSet());
		Assert.assertEquals("the job wrote back the version of a removed correction",
				"", stored.getKeyEstimatorVersion());

		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals("the key was not re-estimated", 1, key.calls.get());
		Assert.assertEquals(COMPUTED_KEY, store.get(id).getKey());
	}

	/**
	 * A correction set and removed again while a job that skipped the key (its estimate was
	 * current) is running still clears the key estimator version: both copies end without a
	 * correction, but the correction revision tells the job its old version is stale, so the next
	 * pass estimates the key as the removal asked.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void correctionSetAndRemovedDuringAnalysisIsReEstimated() throws Exception {
		String id = identifier();
		StubKeyEstimator key = new StubKeyEstimator("key-a");
		library.getWaveDetailsFactory().setKeyEstimator(key);
		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals(1, key.calls.get());

		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		library.getWaveDetailsFactory().setTempoEstimator(tempo);
		CompletableFuture<Void> pass = library.refresh();
		Assert.assertTrue(tempo.started.await(60, TimeUnit.SECONDS));
		Assert.assertEquals("a current key is not estimated", 1, key.calls.get());

		library.update(id, details -> details.setKeyOverride(USER_KEY));
		library.update(id, details -> details.setKeyOverride(null));
		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);

		Assert.assertEquals("the job wrote back the version of a removed correction",
				"", store.get(id).getKeyEstimatorVersion());
		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals("the key was not re-estimated", 2, key.calls.get());
	}

	/**
	 * A record removed while its analysis job runs is not recreated by that job's write, and a
	 * later pass analyses the still-present file as a new record.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void removalDuringAnalysisIsNotUndone() throws Exception {
		String id = identifier();
		List<WaveDetails> heard = Collections.synchronizedList(new ArrayList<>());
		library.addRecordListener(heard::add);

		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		library.getWaveDetailsFactory().setTempoEstimator(tempo);
		CompletableFuture<Void> pass = library.refresh();
		Assert.assertTrue(tempo.started.await(60, TimeUnit.SECONDS));

		library.remove(id);
		tempo.release.countDown();
		pass.get(120, TimeUnit.SECONDS);

		Assert.assertNull("the job recreated the removed record", store.get(id));
		Assert.assertFalse(library.getAllIdentifiers().contains(id));
		Assert.assertTrue("a dropped write was reported", heard.isEmpty());

		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertNotNull("a pass after the removal did not add the record", store.get(id));
		Assert.assertTrue(library.getAllIdentifiers().contains(id));
	}

	/**
	 * A record {@linkplain AudioLibrary#cleanup cleaned up} while its analysis job runs is not put back
	 * by that job's write: the cleanup removes it under the record's lock and leaves a removal tombstone,
	 * as {@link AudioLibrary#remove} does. The job blocks estimating the tempo of a record that is not
	 * persistent; a person then states the tempo, which completes the record (so it is in the complete
	 * set the cleanup reads), and the record's file leaves the library, so the cleanup selects it.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void cleanupDuringAnalysisIsNotUndone() throws Exception {
		String id = identifier();
		Path file = Path.of(sampleFile());
		BlockingTempoEstimator tempo = new BlockingTempoEstimator("tempo-a");
		CompletableFuture<WaveDetails> job = startNonPersistentJob(library, id, tempo);

		library.update(id, details -> details.setTempoOverride(USER_TEMPO)).releaseAllData();
		Assert.assertTrue("the corrected record is not complete", library.getAllIdentifiers().contains(id));
		Assert.assertFalse(library.getPersistentIdentifiers().contains(id));

		Files.move(file, tempDir.resolve(file.getFileName()));
		library.cleanup(null);
		Assert.assertFalse("the cleanup did not select the record", library.getAllIdentifiers().contains(id));

		tempo.release.countDown();
		Assert.assertNull("a job cleaned up during analysis returned a record",
				job.handle((d, e) -> d).get(120, TimeUnit.SECONDS));
		Assert.assertFalse("the job put a cleaned-up record back", library.getAllIdentifiers().contains(id));
	}

	/**
	 * A correction that makes an incomplete record complete (a key a person states, where the key
	 * estimate was owed) puts it back in the complete set with the same write.
	 */
	@Test(timeout = 180000)
	public void correctionCompletingARecordMakesItVisible() {
		String id = identifier();
		library.getWaveDetailsFactory().setKeyEstimator(new StubKeyEstimator("key-a"));
		library.update(id, details -> { });
		Assert.assertFalse("a record owing a key estimate is complete", library.getAllIdentifiers().contains(id));

		library.update(id, details -> details.setKeyOverride(USER_KEY));
		Assert.assertTrue("the completed record is not visible", library.getAllIdentifiers().contains(id));
		Assert.assertEquals(List.of(id), library.allDetails().map(WaveDetails::getIdentifier).toList());
	}

	/** {@link AudioLibrary#include} and {@link AudioLibrary#persist} are reported to record listeners. */
	@Test(timeout = 180000)
	public void includeAndPersistAreReported() {
		WaveDetails details = store.get(identifier());
		List<WaveDetails> heard = Collections.synchronizedList(new ArrayList<>());
		library.addRecordListener(heard::add);

		library.include(details);
		library.persist(details);
		Assert.assertEquals(List.of(details, details), heard);
	}

	/**
	 * A cleanup counts only the records it cleaned: one removed since the scan, or already cleaned
	 * by another cleanup made from an earlier scan, is neither written nor counted.
	 */
	@Test(timeout = 180000)
	public void cleanupCountsOnlyRecordsItCleaned() {
		String id = identifier();
		addOldModelFeatures(id);
		WaveFeatureCleanup first = WaveFeatureCleanup.report(library, MODEL);
		WaveFeatureCleanup second = WaveFeatureCleanup.report(library, MODEL);
		Assert.assertEquals(1, first.itemCount());
		Assert.assertEquals(1, second.itemCount());

		List<WaveDetails> heard = Collections.synchronizedList(new ArrayList<>());
		library.addRecordListener(heard::add);
		Assert.assertEquals(1, first.remove());
		Assert.assertEquals("an already-cleaned record was counted", 0, second.remove());
		Assert.assertEquals("an unchanged record was written", 1, heard.size());
		Assert.assertEquals(List.of(MODEL), List.copyOf(store.get(id).getFeatureModelIdentifiers()));

		addOldModelFeatures(id);
		WaveFeatureCleanup third = WaveFeatureCleanup.report(library, MODEL);
		Assert.assertEquals(1, third.itemCount());
		library.remove(id);
		Assert.assertEquals("a removed record was counted", 0, third.remove());
		Assert.assertNull("the cleanup recreated the removed record", store.get(id));
	}

	/**
	 * Gives the record a feature set of a model other than the current one.
	 *
	 * @param id the record's identifier
	 */
	private void addOldModelFeatures(String id) {
		library.update(id, details -> details.putFeatures(
				new WaveFeatures("old-model", 1.0, 1, 2, 2, new PackedCollection(2, 2))));
	}

	/**
	 * Record listeners hear about each record an analysis job writes and each update, and the
	 * update's change is visible in what they receive.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void recordListenersHearJobsAndUpdates() throws Exception {
		String id = identifier();
		List<WaveDetails> heard = Collections.synchronizedList(new ArrayList<>());
		library.addRecordListener(heard::add);

		library.getWaveDetailsFactory().setKeyEstimator(new StubKeyEstimator("key-a"));
		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertEquals("the job's write was not reported", 1, heard.size());
		Assert.assertEquals(COMPUTED_KEY, heard.get(0).getComputedKey());

		library.update(id, details -> details.setTempoOverride(USER_TEMPO));
		Assert.assertEquals(2, heard.size());
		Assert.assertEquals(USER_TEMPO, heard.get(1).getTempo());

		Assert.assertNull("an unknown identifier is not written", library.update("missing", d -> { }));
		Assert.assertEquals(2, heard.size());
	}

	/**
	 * Configuring the key and tempo estimators over a store validated for features alone makes only
	 * key and tempo stale; once the pass drains nothing is.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void staleAnalysisKindsNamesOnlyKeyAndTempo() throws Exception {
		Assert.assertTrue(library.staleAnalysisKinds().isEmpty());
		Assert.assertFalse(library.isReanalysisNeeded());

		library.getWaveDetailsFactory().setKeyEstimator(new StubKeyEstimator("key-a"));
		library.getWaveDetailsFactory().setTempoEstimator(new BlockingTempoEstimator("tempo-a", 0));
		Assert.assertEquals(EnumSet.of(AnalysisKind.KEY, AnalysisKind.TEMPO), library.staleAnalysisKinds());
		Assert.assertTrue(library.isReanalysisNeeded());

		library.refresh().get(120, TimeUnit.SECONDS);
		Assert.assertTrue(library.staleAnalysisKinds().isEmpty());
	}

	/** A protobuf store that records every record it decodes, so a test can check they are released. */
	private static final class TrackingStore extends ProtobufWaveDetailsStore {
		/** Every record {@link #get} returned since the test last cleared it. */
		private final List<WaveDetails> decoded = Collections.synchronizedList(new ArrayList<>());

		/**
		 * Creates a store in the given directory.
		 *
		 * @param dir the store's directory
		 */
		TrackingStore(File dir) {
			super(dir);
		}

		/** Run once, after the next record is decoded; cleared before it runs. */
		private volatile Runnable afterNextGet;

		/** When set, the next write throws as a failed disk write would; cleared as it throws. */
		private volatile boolean failNextPut;

		@Override
		public void put(String identifier, WaveDetails details) {
			failIfAsked();
			super.put(identifier, details);
		}

		@Override
		public void put(String identifier, WaveDetails details, PackedCollection embeddingVector) {
			failIfAsked();
			super.put(identifier, details, embeddingVector);
		}

		/** Throws an unchecked I/O failure, once, when {@link #failNextPut} is set. */
		private void failIfAsked() {
			if (!failNextPut) return;
			failNextPut = false;
			throw new UncheckedIOException(new IOException("simulated write failure"));
		}

		@Override
		public WaveDetails get(String identifier) {
			WaveDetails details = super.get(identifier);
			if (details != null) decoded.add(details);

			Runnable hook = afterNextGet;
			afterNextGet = null;
			if (hook != null) hook.run();
			return details;
		}

		/**
		 * Removes the record's other-model features by writing the store directly, without decoding
		 * through {@link #get} (so the copy is not tracked) and without the library.
		 *
		 * @param identifier the record's identifier
		 */
		void cleanDirectly(String identifier) {
			WaveDetails details = super.get(identifier);
			details.removeOtherModelFeatures(MODEL);
			put(identifier, details);
		}
	}

	/** A key estimator that reports a settable version and a fixed key, counting its calls. */
	private static final class StubKeyEstimator extends KeyEstimator {
		/** The version this estimator reports. */
		private final String version;

		/** Number of estimates made. */
		private final AtomicInteger calls = new AtomicInteger();

		/**
		 * Creates a stub reporting the given version.
		 *
		 * @param version the version to report
		 */
		StubKeyEstimator(String version) {
			super(SAMPLE_RATE);
			this.version = version;
		}

		@Override
		public String getVersion() { return version; }

		@Override
		public MusicalKey estimate(WaveData data) {
			calls.incrementAndGet();
			return COMPUTED_KEY;
		}
	}

	/**
	 * A tempo estimator that signals when it starts and then waits until released, so the test
	 * can act while the analysis job holds its copy of the record. It reports no tempo.
	 */
	private static final class BlockingTempoEstimator extends TempoEstimator {
		/** The version this estimator reports. */
		private final String version;

		/** Counted down when an estimate starts. */
		private final CountDownLatch started = new CountDownLatch(1);

		/** Counted down by the test to let the estimate finish. */
		private final CountDownLatch release;

		/** When set, an estimate throws once released, as a failing analysis would. */
		private volatile boolean fail;

		/**
		 * Creates an estimator that blocks until released.
		 *
		 * @param version the version to report
		 */
		BlockingTempoEstimator(String version) {
			this(version, 1);
		}

		/**
		 * Creates an estimator that blocks until released the given number of times.
		 *
		 * @param version  the version to report
		 * @param releases how many releases an estimate waits for; 0 never blocks
		 */
		BlockingTempoEstimator(String version, int releases) {
			super(SAMPLE_RATE);
			this.version = version;
			this.release = new CountDownLatch(releases);
		}

		@Override
		public String getVersion() { return version; }

		@Override
		public Tempo estimate(WaveData data) {
			started.countDown();
			try {
				release.await(60, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}

			if (fail) throw new IllegalStateException("simulated analysis failure");
			return null;
		}
	}
}
