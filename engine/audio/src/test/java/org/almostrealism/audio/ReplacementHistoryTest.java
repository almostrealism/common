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

package org.almostrealism.audio;

import org.almostrealism.audio.data.ValueOption;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * Proves that an analysis job's write keeps the estimates it made only while they are still
 * current when the record it read was {@linkplain RecordWrites#replace replaced} meanwhile: a
 * correction set and removed in the replacement's history asks for a re-estimation that the job's
 * earlier estimate must not mask, and so does a correction removed from the replaced record after the
 * job read it, while an unchanged replacement keeps the job's fresh estimate. A record inserted with no
 * record stored before it, after the job began, keeps its own cleared version too. Each case runs for the
 * key and for the tempo.
 */
public class ReplacementHistoryTest extends TestSuiteBase {
	/** The record identifier used throughout. */
	private static final String ID = "record";

	/** The estimator version the job writes. */
	private static final String VERSION = "estimator-a";

	/**
	 * One estimated attribute of a record, reached through the record's accessors.
	 *
	 * @param name     names the attribute in failure messages
	 * @param estimate writes an estimate with {@link #VERSION} given the revision read before estimating
	 * @param correct  sets a correction ({@code true}: none) or removes it ({@code false})
	 * @param version  reads the estimator version
	 * @param revision reads the correction revision
	 */
	private record Attribute(String name, BiPredicate<WaveDetails, Integer> estimate,
							 BiPredicate<WaveDetails, Boolean> correct,
							 Function<WaveDetails, String> version, ToIntFunction<WaveDetails> revision) { }

	/** The key. */
	private static final Attribute KEY = new Attribute("key",
			(d, r) -> d.setEstimatedKey(null, VERSION, r),
			(d, set) -> d.setKeyCorrection(set ? ValueOption.none() : null),
			WaveDetails::getKeyEstimatorVersion, WaveDetails::getKeyCorrectionRevision);

	/** The tempo. */
	private static final Attribute TEMPO = new Attribute("tempo",
			(d, r) -> d.setEstimatedTempo(null, VERSION, r),
			(d, set) -> d.setTempoCorrection(set ? ValueOption.none() : null),
			WaveDetails::getTempoEstimatorVersion, WaveDetails::getTempoCorrectionRevision);

	/** The coordinator under test. */
	private final RecordWrites writes = new RecordWrites();

	/**
	 * The key a job estimated before a replacement was included and had a correction set and removed
	 * is estimated again: the replacement's cleared version is kept.
	 */
	@Test(timeout = 60000)
	public void keyInvalidatedInAReplacementAfterTheEstimateIsReEstimated() {
		assertInvalidationAfterTheEstimateIsKept(KEY);
	}

	/** {@link #keyInvalidatedInAReplacementAfterTheEstimateIsReEstimated} for the tempo. */
	@Test(timeout = 60000)
	public void tempoInvalidatedInAReplacementAfterTheEstimateIsReEstimated() {
		assertInvalidationAfterTheEstimateIsKept(TEMPO);
	}

	/** A key a job estimated is kept when the replacement's correction did not change. */
	@Test(timeout = 60000)
	public void keyEstimateIsKeptOverAnUnchangedReplacement() {
		assertFreshEstimateIsKept(KEY);
	}

	/** {@link #keyEstimateIsKeptOverAnUnchangedReplacement} for the tempo. */
	@Test(timeout = 60000)
	public void tempoEstimateIsKeptOverAnUnchangedReplacement() {
		assertFreshEstimateIsKept(TEMPO);
	}

	/**
	 * A key estimate written back to the very record it was made on (a library with no store) is no
	 * longer fresh, so a later job holding that record does not keep it over a replacement's cleared
	 * version.
	 */
	@Test(timeout = 60000)
	public void keyEstimateWrittenToTheSameInstanceIsNoLongerFresh() {
		assertSameInstanceWriteEndsFreshness(KEY);
	}

	/** {@link #keyEstimateWrittenToTheSameInstanceIsNoLongerFresh} for the tempo. */
	@Test(timeout = 60000)
	public void tempoEstimateWrittenToTheSameInstanceIsNoLongerFresh() {
		assertSameInstanceWriteEndsFreshness(TEMPO);
	}

	/**
	 * The key a job estimated is estimated again when a person set and removed the key correction of the
	 * record the job read before that record was replaced: the removal asked for a re-estimation, and the
	 * replacement keeps asking for it.
	 */
	@Test(timeout = 60000)
	public void keyInvalidatedBeforeAReplacementIsReEstimated() {
		assertInvalidationBeforeTheReplacementIsKept(KEY);
	}

	/** {@link #keyInvalidatedBeforeAReplacementIsReEstimated} for the tempo. */
	@Test(timeout = 60000)
	public void tempoInvalidatedBeforeAReplacementIsReEstimated() {
		assertInvalidationBeforeTheReplacementIsKept(TEMPO);
	}

	/**
	 * The key a job estimated is estimated again when, after the job began, a record whose key correction
	 * was set and removed (clearing its version) is inserted while no record was stored: its revisions
	 * restart from zero, equal to the job's, and must not let the job's estimate mask the cleared version.
	 */
	@Test(timeout = 60000)
	public void keyInvalidatedBeforeAnInsertionIsReEstimated() {
		assertInvalidationBeforeTheInsertionIsKept(KEY);
	}

	/** {@link #keyInvalidatedBeforeAnInsertionIsReEstimated} for the tempo. */
	@Test(timeout = 60000)
	public void tempoInvalidatedBeforeAnInsertionIsReEstimated() {
		assertInvalidationBeforeTheInsertionIsKept(TEMPO);
	}

	/**
	 * Merging a record with itself (a library with no store) never rolls back a correction a person makes
	 * at the same moment: each correction's revision is still in place after it, however the merges
	 * interleave with the corrections.
	 *
	 * @throws Exception if the merging thread fails
	 */
	@Test(timeout = 120000)
	public void selfMergeDoesNotRollBackAConcurrentCorrection() throws Exception {
		for (Attribute attribute : List.of(KEY, TEMPO)) {
			WaveDetails shared = new WaveDetails(ID);
			AtomicBoolean done = new AtomicBoolean();
			Thread merger = new Thread(() -> {
				while (!done.get()) shared.copyUserFieldsFrom(shared, true);
			});
			merger.start();

			try {
				for (int i = 0; i < 20000; i++) {
					Assert.assertTrue(attribute.correct().test(shared, i % 2 == 0));
					Assert.assertEquals("a self-merge rolled back the " + attribute.name() + " correction",
							i + 1, attribute.revision().applyAsInt(shared));
				}
			} finally {
				done.set(true);
				merger.join();
			}
		}
	}

	/**
	 * A job estimates the attribute on its copy of the stored record. A person then sets and removes the
	 * stored record's correction, which clears its version, and a record built elsewhere (never estimated)
	 * replaces it before the job writes. The job's write must keep the cleared version, and its revision
	 * must be the replaced record's, not the one the replacement was built with.
	 *
	 * @param attribute the attribute under test
	 */
	private void assertInvalidationBeforeTheReplacementIsKept(Attribute attribute) {
		WaveDetails original = new WaveDetails(ID);
		long ticket = writes.begin();
		WaveDetails job = estimatedCopy(attribute);

		Assert.assertTrue(attribute.correct().test(original, true));
		Assert.assertTrue(attribute.correct().test(original, false));
		WaveDetails replacement = replacementWithPastCorrection(attribute);
		replace(replacement, original);
		Assert.assertEquals("the replacement does not continue the replaced record's revision",
				2, attribute.revision().applyAsInt(replacement));

		Assert.assertTrue(writes.writeAnalysed(job, ticket, id -> replacement, d -> { }, d -> { }));
		writes.end(ticket);

		Assert.assertEquals("the job's " + attribute.name() + " estimate masked a correction removed before the replacement",
				"", attribute.version().apply(job));
		Assert.assertEquals(2, attribute.revision().applyAsInt(job));
	}

	/**
	 * A job begins while no record is stored and estimates the attribute on its own new copy. A record
	 * built elsewhere, whose correction was set and removed (so its version is cleared), is then inserted
	 * with no record to replace, which restarts its revision at zero, the job's own. The job's write must
	 * keep the cleared version. A job that begins after the insertion and estimates afresh is unaffected:
	 * its estimate is kept, and the insertion marker is retired once no older job is outstanding.
	 *
	 * @param attribute the attribute under test
	 */
	private void assertInvalidationBeforeTheInsertionIsKept(Attribute attribute) {
		long ticket = writes.begin();
		WaveDetails job = estimatedCopy(attribute);

		WaveDetails inserted = replacementWithPastCorrection(attribute);
		replace(inserted, null);
		Assert.assertEquals("an insertion with no stored record restarts the revision",
				0, attribute.revision().applyAsInt(inserted));
		Assert.assertEquals("", attribute.version().apply(inserted));

		Assert.assertTrue(writes.writeAnalysed(job, ticket, id -> inserted, d -> { }, d -> { }));
		writes.end(ticket);

		Assert.assertEquals("the job's " + attribute.name() + " estimate masked a correction removed before the insertion",
				"", attribute.version().apply(job));
		Assert.assertEquals("the insertion marker outlived every older job", 0, writes.insertionMarkerCount());

		long later = writes.begin();
		WaveDetails laterJob = estimatedCopy(attribute);
		Assert.assertTrue(writes.writeAnalysed(laterJob, later, id -> inserted, d -> { }, d -> { }));
		writes.end(later);
		Assert.assertEquals("an estimate begun after the insertion was dropped",
				VERSION, attribute.version().apply(laterJob));
	}

	/**
	 * A first job estimates the attribute on the shared record and writes it back to itself. A second
	 * job then holds the same record, makes no estimate of its own, and writes it over a replacement
	 * that was never estimated. The replacement's cleared version must be kept, because the first
	 * job's estimate was already merged by its own write.
	 *
	 * @param attribute the attribute under test
	 */
	private void assertSameInstanceWriteEndsFreshness(Attribute attribute) {
		long first = writes.begin();
		WaveDetails shared = estimatedCopy(attribute);
		Assert.assertTrue(writes.writeAnalysed(shared, first, id -> shared, d -> { }, d -> { }));
		writes.end(first);
		Assert.assertEquals("the first job's estimate was not written", VERSION, attribute.version().apply(shared));

		long second = writes.begin();
		WaveDetails replacement = new WaveDetails(ID);
		replace(replacement, shared);
		Assert.assertTrue(writes.writeAnalysed(shared, second, id -> replacement, d -> { }, d -> { }));
		writes.end(second);

		Assert.assertEquals("an estimate already merged by its own write masked the replacement's cleared "
				+ attribute.name() + " version", "", attribute.version().apply(shared));
		Assert.assertEquals(0, attribute.revision().applyAsInt(shared));
	}

	/**
	 * A job estimates the attribute on its copy; a replacement (whose own history had a correction
	 * set and removed) is then included, and its correction is set and removed again before the job
	 * writes. The job's write must keep the replacement's cleared version.
	 *
	 * @param attribute the attribute under test
	 */
	private void assertInvalidationAfterTheEstimateIsKept(Attribute attribute) {
		long ticket = writes.begin();
		WaveDetails job = estimatedCopy(attribute);

		WaveDetails replacement = replacementWithPastCorrection(attribute);
		replace(replacement, new WaveDetails(ID));
		Assert.assertTrue(attribute.correct().test(replacement, true));
		Assert.assertTrue(attribute.correct().test(replacement, false));
		Assert.assertEquals("", attribute.version().apply(replacement));

		Assert.assertTrue(writes.writeAnalysed(job, ticket, id -> replacement, d -> { }, d -> { }));
		writes.end(ticket);

		Assert.assertEquals("the job's " + attribute.name() + " estimate masked the replacement's removed correction",
				"", attribute.version().apply(job));
		Assert.assertEquals(attribute.revision().applyAsInt(replacement), attribute.revision().applyAsInt(job));
	}

	/**
	 * A job estimates the attribute on its copy; a replacement whose correction does not change after
	 * it is included arrives before the job writes. The job's fresh estimate is current and is kept.
	 *
	 * @param attribute the attribute under test
	 */
	private void assertFreshEstimateIsKept(Attribute attribute) {
		long ticket = writes.begin();
		WaveDetails job = estimatedCopy(attribute);

		WaveDetails replacement = replacementWithPastCorrection(attribute);
		replace(replacement, new WaveDetails(ID));
		Assert.assertEquals("a new history continues the replaced record's revision, not the replacement's own",
				0, attribute.revision().applyAsInt(replacement));

		Assert.assertTrue(writes.writeAnalysed(job, ticket, id -> replacement, d -> { }, d -> { }));
		writes.end(ticket);

		Assert.assertEquals("the job's fresh " + attribute.name() + " estimate was dropped",
				VERSION, attribute.version().apply(job));
	}

	/**
	 * Includes {@code replacement} over {@code replaced} ({@link RecordWrites#replace}).
	 *
	 * @param replacement the replacing record
	 * @param replaced    the stored record it replaces
	 */
	private void replace(WaveDetails replacement, WaveDetails replaced) {
		writes.replace(replacement, id -> replaced, d -> { }, d -> { });
	}

	/**
	 * Returns a job's copy of the original record on which the attribute was freshly estimated.
	 *
	 * @param attribute the attribute to estimate
	 * @return the job's copy
	 */
	private static WaveDetails estimatedCopy(Attribute attribute) {
		WaveDetails job = new WaveDetails(ID);
		Assert.assertTrue(attribute.estimate().test(job, attribute.revision().applyAsInt(job)));
		Assert.assertEquals(VERSION, attribute.version().apply(job));
		return job;
	}

	/**
	 * Returns a separately built record for the same identifier whose correction was set and removed
	 * twice in the history it was built in, so its revision is not {@code 0} before it is included.
	 *
	 * @param attribute the attribute whose correction changed
	 * @return the replacement
	 */
	private static WaveDetails replacementWithPastCorrection(Attribute attribute) {
		WaveDetails replacement = new WaveDetails(ID);
		for (int i = 0; i < 2; i++) {
			Assert.assertTrue(attribute.correct().test(replacement, true));
			Assert.assertTrue(attribute.correct().test(replacement, false));
		}

		Assert.assertEquals(4, attribute.revision().applyAsInt(replacement));
		return replacement;
	}
}
