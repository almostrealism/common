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

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsStore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Unit tests for {@link CompleteIdentifierSet}, covering the once-per-model
 * revalidation contract and the thread-safe iteration that lets the analysis
 * worker add identifiers while {@link AudioLibrary#refresh()} scans the set.
 */
public class CompleteIdentifierSetTest extends TestSuiteBase {

	/** A null model is a no-op: nothing is removed and the set is left untouched. */
	@Test(timeout = 60000)
	public void revalidateNullModelIsNoOp() {
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.add("a");
		set.add("b");

		List<String> removed = set.revalidate(null, id -> false);

		Assert.assertTrue("null model removes nothing", removed.isEmpty());
		Assert.assertEquals("set is untouched", 2, set.size());
	}

	/** Revalidation drops items failing the completeness test and returns exactly those. */
	@Test(timeout = 60000)
	public void revalidateRemovesIncompleteItems() {
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.add("keep");
		set.add("drop");

		List<String> removed = set.revalidate("m1", id -> id.equals("keep"));

		Assert.assertEquals("only the incomplete id is removed", List.of("drop"), removed);
		Assert.assertTrue("complete id is kept", set.contains("keep"));
		Assert.assertFalse("incomplete id is gone", set.contains("drop"));
		Assert.assertEquals(1, set.size());
	}

	/** The costly scan runs once per model: a repeat of the same model is a no-op. */
	@Test(timeout = 60000)
	public void revalidateRunsOncePerModel() {
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.add("x");
		set.add("y");

		List<String> first = set.revalidate("m1", id -> id.equals("x"));
		Assert.assertEquals(List.of("y"), first);

		// Same model again: no re-scan even though "x" would now be judged incomplete.
		AtomicBoolean checked = new AtomicBoolean(false);
		List<String> second = set.revalidate("m1", id -> {
			checked.set(true);
			return false;
		});

		Assert.assertTrue("repeat of the same model removes nothing", second.isEmpty());
		Assert.assertFalse("the completeness predicate is not even consulted", checked.get());
		Assert.assertTrue("the surviving id is still present", set.contains("x"));
	}

	/**
	 * {@link CompleteIdentifierSet#unkept} returns exactly the identifiers the
	 * predicate rejects and leaves the set and its validated model unchanged,
	 * so the caller removes each one itself.
	 */
	@Test(timeout = 60000)
	public void unkeptReportsRejectedIdentifiersWithoutRemovingThem() {
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.add("keep");
		set.add("drop-1");
		set.add("drop-2");
		Assert.assertTrue(set.revalidate("m1", id -> true).isEmpty());

		List<String> rejected = set.unkept(id -> id.equals("keep"));

		Assert.assertEquals(Set.of("drop-1", "drop-2"), Set.copyOf(rejected));
		Assert.assertEquals("the set is not changed", 3, set.size());
		Assert.assertTrue(set.contains("drop-1"));
		Assert.assertTrue("the validated model is not changed",
				set.revalidate("m1", id -> false).isEmpty());
	}

	/** {@link CompleteIdentifierSet#unkept} on an empty set, or with nothing rejected, is empty. */
	@Test(timeout = 60000)
	public void unkeptIsEmptyWhenNothingIsRejected() {
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		Assert.assertTrue(set.unkept(id -> false).isEmpty());

		set.add("a");
		Assert.assertTrue(set.unkept(id -> true).isEmpty());
		Assert.assertEquals(List.of("a"), set.unkept(id -> false));
	}

	/** A change to a genuinely new model re-runs the scan against that model. */
	@Test(timeout = 60000)
	public void revalidateRescansForNewModel() {
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.add("x");

		Assert.assertTrue(set.revalidate("m1", id -> true).isEmpty());

		List<String> removed = set.revalidate("m2", id -> false);
		Assert.assertEquals("the new model finds x incomplete", List.of("x"), removed);
		Assert.assertTrue("x is removed", set.isEmpty());
	}

	/**
	 * Regression test for the concurrency fix: the worker thread adds identifiers
	 * (as it finishes computing features) while a refresh iterates the set. A
	 * plain {@link java.util.HashSet} would throw
	 * {@link java.util.ConcurrentModificationException} here; the concurrent
	 * backing set must not.
	 */
	@Test(timeout = 60000)
	public void concurrentAddDuringIterationDoesNotThrow() throws InterruptedException {
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		for (int i = 0; i < 1000; i++) set.add("seed-" + i);

		AtomicBoolean stop = new AtomicBoolean(false);
		AtomicReference<Throwable> failure = new AtomicReference<>();

		// Churn a bounded key space (disjoint from the seeds) with concurrent
		// adds and removes so the set is structurally modified throughout the
		// iteration below without growing without bound.
		Thread adder = new Thread(() -> {
			int i = 0;
			while (!stop.get()) {
				String key = "churn-" + (i % 2000);
				if ((i & 1) == 0) set.add(key);
				else set.remove(key);
				i++;
			}
		});
		adder.start();

		try {
			// Iterate the set the way refresh() does, repeatedly, while the
			// adder mutates it. The weakly consistent iterator must never throw.
			for (int pass = 0; pass < 2000; pass++) {
				int counted = 0;
				for (String id : set) {
					if (id != null) counted++;
				}
				Assert.assertTrue("iteration still sees the seeded ids", counted >= 1000);
			}
		} catch (Throwable t) {
			failure.set(t);
		} finally {
			stop.set(true);
			adder.join(10000);
		}

		Assert.assertNull("iteration under concurrent add must not throw", failure.get());
	}

	/**
	 * Regression test for the once-per-model contract under overlapping refreshes:
	 * when two threads revalidate the same new model concurrently, exactly one scan
	 * must win and return the stale identifiers, so {@link AudioLibrary#refresh()}
	 * never enqueues the same recomputation work twice. Without the atomic
	 * check/scan/publish both callers would observe the old model and both return
	 * the stale list.
	 */
	@Test(timeout = 60000)
	public void concurrentRevalidateScansOncePerModel() throws InterruptedException {
		for (int trial = 0; trial < 200; trial++) {
			CompleteIdentifierSet set = new CompleteIdentifierSet();
			set.add("stale");

			AtomicInteger scans = new AtomicInteger();
			AtomicInteger nonEmptyResults = new AtomicInteger();
			CountDownLatch ready = new CountDownLatch(2);
			CountDownLatch go = new CountDownLatch(1);
			AtomicReference<Throwable> failure = new AtomicReference<>();

			Runnable revalidate = () -> {
				try {
					ready.countDown();
					go.await();
					List<String> removed = set.revalidate("m1", id -> {
						scans.incrementAndGet();
						return false;
					});
					if (!removed.isEmpty()) {
						Assert.assertEquals(List.of("stale"), removed);
						nonEmptyResults.incrementAndGet();
					}
				} catch (Throwable t) {
					failure.set(t);
				}
			};

			Thread a = new Thread(revalidate);
			Thread b = new Thread(revalidate);
			a.start();
			b.start();
			ready.await();
			go.countDown();
			a.join(10000);
			b.join(10000);

			Assert.assertNull("concurrent revalidate must not throw", failure.get());
			Assert.assertEquals("the scan runs exactly once across overlapping calls",
					1, scans.get());
			Assert.assertEquals("only one call returns the stale identifiers",
					1, nonEmptyResults.get());
			Assert.assertFalse("the stale id is removed", set.contains("stale"));
		}
	}

	/**
	 * {@link CompleteIdentifierSet#restore} seeds the stored identifiers together
	 * with the model they were validated against, so a reopen under that same
	 * model skips the costly scan — the completeness predicate is never consulted.
	 */
	@Test(timeout = 60000)
	public void restoreUnderValidatedModelSkipsTheScan() {
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.restore(List.of("a", "b"), "model-a");

		Assert.assertTrue("stored ids are seeded", set.contains("a"));
		Assert.assertEquals(2, set.size());

		AtomicBoolean checked = new AtomicBoolean(false);
		List<String> removed = set.revalidate("model-a", id -> {
			checked.set(true);
			return false;
		});

		Assert.assertTrue("a reopen under the validated model removes nothing", removed.isEmpty());
		Assert.assertFalse("the completeness predicate is not consulted — no store scan", checked.get());
		Assert.assertEquals("both items are retained", 2, set.size());
	}

	/**
	 * A set restored with no validated model (a store written before the model
	 * was recorded) is scanned on the first revalidation, as before.
	 */
	@Test(timeout = 60000)
	public void restoreWithNoValidatedModelStillScans() {
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.restore(List.of("a", "b"), null);

		AtomicBoolean checked = new AtomicBoolean(false);
		List<String> removed = set.revalidate("model-a", id -> {
			checked.set(true);
			return id.equals("a");
		});

		Assert.assertTrue("a store with no recorded model is scanned", checked.get());
		Assert.assertEquals("the incomplete item is removed", List.of("b"), removed);
	}

	/**
	 * {@link CompleteIdentifierSet#covers} vouches for identifiers only under the
	 * model the set was last checked against, and only when it holds every one.
	 */
	@Test(timeout = 60000)
	public void coversOnlyUnderTheCheckedModelAndOnlyHeldIdentifiers() {
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.restore(List.of("a", "b"), null);
		Assert.assertFalse("an unchecked set vouches for nothing", set.covers("model-a", List.of("a")));
		Assert.assertFalse("a null model never matches", set.covers(null, List.of("a")));

		set.revalidate("model-a", id -> true);
		Assert.assertTrue("every held id is vouched for", set.covers("model-a", List.of("a", "b")));
		Assert.assertTrue("an empty store is trivially covered", set.covers("model-a", List.of()));
		Assert.assertFalse("an id the set does not hold is not vouched for",
				set.covers("model-a", List.of("a", "b", "c")));
		Assert.assertFalse("a different model is not vouched for", set.covers("model-b", List.of("a")));

		set.revalidate("model-b", id -> true);
		Assert.assertFalse("once revalidated for a newer model, the old model is no longer vouched for",
				set.covers("model-a", List.of("a")));
		Assert.assertTrue(set.covers("model-b", List.of("a", "b")));
	}

	/** The type behaves as a {@link Set}: add/remove/contains/size all delegate correctly. */
	@Test(timeout = 60000)
	public void behavesAsASet() {
		Set<String> set = new CompleteIdentifierSet();
		Assert.assertTrue(set.add("a"));
		Assert.assertFalse("duplicate add returns false", set.add("a"));
		Assert.assertTrue(set.contains("a"));
		Assert.assertEquals(1, set.size());
		Assert.assertTrue(set.remove("a"));
		Assert.assertFalse(set.contains("a"));
		Assert.assertTrue(set.isEmpty());
	}

	/**
	 * A {@code null} identifier is tolerated, never stored, and never reported as
	 * contained. The backing {@link java.util.concurrent.ConcurrentHashMap} key
	 * set rejects {@code null}, so without this guard the membership methods would
	 * throw {@link NullPointerException} when a provider yields {@code null} for a
	 * missing or unreadable file — the regression the original failing
	 * {@code AudioLibraryCacheTest} cases exposed.
	 */
	@Test(timeout = 60000)
	public void nullIdentifierIsToleratedNotStored() {
		CompleteIdentifierSet set = new CompleteIdentifierSet();

		Assert.assertFalse("add(null) stores nothing", set.add(null));
		Assert.assertFalse("null is never contained", set.contains(null));
		Assert.assertFalse("remove(null) removes nothing", set.remove(null));
		Assert.assertTrue("the set is unchanged by null operations", set.isEmpty());
	}

	/**
	 * When a write fails and reading whether the stored record is complete fails too, the write's
	 * failure is the one thrown, carrying the read's failure as a suppressed exception, and the
	 * identifier stays removed because the record left in place is not known to be complete.
	 */
	@Test(timeout = 60000)
	public void failedCompletenessReadIsSuppressedByTheWriteFailure() {
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.add("x");

		IllegalStateException writeFailure = new IllegalStateException("write failed");
		IllegalArgumentException readFailure = new IllegalArgumentException("read failed");

		try {
			set.write("x", false, () -> { throw writeFailure; }, () -> { throw readFailure; });
			Assert.fail("the write's failure was swallowed");
		} catch (RuntimeException thrown) {
			Assert.assertSame("the read's failure replaced the write's", writeFailure, thrown);
			Assert.assertArrayEquals(new Throwable[] { readFailure }, thrown.getSuppressed());
		}

		Assert.assertFalse("an identifier whose record is not known to be complete was kept", set.contains("x"));
	}

	/**
	 * {@link CompleteIdentifierSet#restore(WaveDetailsStore)} seeds every stored identifier
	 * under the combined key of the four analysis versions the store was validated against,
	 * so a reopen with all four unchanged skips the scan, and a change to any one of them
	 * (here the tempo estimator) scans again.
	 */
	@Test(timeout = 60000)
	public void restoreFromStoreSeedsUnderTheCombinedAnalysisKey() {
		ValidationStore store = new ValidationStore(Set.of("a", "b"),
				new String[] { "model", "tags", "key", "tempo" });
		String key = TagValidationKeys.validationKey("model", "tags", "key", "tempo");

		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.restore(store);

		Assert.assertEquals("every stored id is seeded", Set.of("a", "b"), Set.copyOf(set));
		Assert.assertTrue("the seeded ids are vouched for under the combined key",
				set.covers(key, List.of("a", "b")));
		Assert.assertFalse("they are not vouched for under the two-field key",
				set.covers(TagValidationKeys.validationKey("model", "tags"), List.of("a")));

		AtomicBoolean checked = new AtomicBoolean(false);
		Assert.assertTrue(set.revalidate(key, id -> {
			checked.set(true);
			return false;
		}).isEmpty());
		Assert.assertFalse("an unchanged combination is not scanned", checked.get());

		List<String> removed = set.revalidate(TagValidationKeys.validationKey("model", "tags", "key", "tempo2"),
				id -> id.equals("a"));
		Assert.assertEquals("a changed tempo version is scanned", List.of("b"), removed);
	}

	/**
	 * A store that never recorded a validation seeds its identifiers under no key, so the
	 * first revalidation scans them.
	 */
	@Test(timeout = 60000)
	public void restoreFromUnvalidatedStoreStillScans() {
		ValidationStore store = new ValidationStore(Set.of("a"), new String[] { null, null, null, null });
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.restore(store);

		Assert.assertTrue(set.contains("a"));
		Assert.assertFalse(set.covers("model", List.of("a")));
		Assert.assertEquals(List.of("a"), set.revalidate("model", id -> false));
	}

	/**
	 * {@link CompleteIdentifierSet#recordValidated} hands the store all four analysis
	 * versions, and a completeness test that vouches only for identifiers this set holds
	 * under the key it was revalidated with.
	 */
	@Test(timeout = 60000)
	public void recordValidatedPassesTheVersionsAndACoverageTest() {
		String key = TagValidationKeys.validationKey("model", "tags", "key", "tempo");
		CompleteIdentifierSet set = new CompleteIdentifierSet();
		set.add("a");
		set.add("b");
		set.revalidate(key, id -> true);

		ValidationStore store = new ValidationStore(Set.of("a", "b"), new String[4]);
		set.recordValidated(store, "model", "tags", "key", "tempo", key);

		Assert.assertArrayEquals(new String[] { "model", "tags", "key", "tempo" }, store.recorded);
		Assert.assertTrue("held ids are complete", store.complete.test(Set.of("a", "b")));
		Assert.assertTrue("an empty store is complete", store.complete.test(Set.of()));
		Assert.assertFalse("an id the set does not hold is not complete", store.complete.test(Set.of("a", "c")));

		set.recordValidated(store, "model", "tags", "key", "tempo2",
				TagValidationKeys.validationKey("model", "tags", "key", "tempo2"));
		Assert.assertEquals("tempo2", store.recorded[3]);
		Assert.assertFalse("a key the set was not revalidated under vouches for nothing",
				store.complete.test(Set.of("a")));
	}

	/**
	 * A {@link WaveDetailsStore} holding only identifiers and validation markers: it reports
	 * the given analysis versions and records what {@code setValidatedModel} is called with.
	 */
	private static final class ValidationStore implements WaveDetailsStore {
		/** The identifiers this store reports as stored. */
		private final Set<String> identifiers;
		/** The analysis versions this store reports it was validated against. */
		private final String[] validated;
		/** The four versions of the latest {@code setValidatedModel} call, or {@code null}. */
		private String[] recorded;
		/** The completeness test of the latest {@code setValidatedModel} call, or {@code null}. */
		private Predicate<Set<String>> complete;

		/**
		 * @param identifiers the identifiers the store holds
		 * @param validated   the four analysis versions the store reports
		 */
		ValidationStore(Set<String> identifiers, String[] validated) {
			this.identifiers = identifiers;
			this.validated = validated;
		}

		@Override public String[] getValidatedAnalysisVersions() { return validated.clone(); }

		@Override
		public void setValidatedModel(String modelIdentifier, String tagVersion, String keyVersion,
									  String tempoVersion, Predicate<Set<String>> complete) {
			this.recorded = new String[] { modelIdentifier, tagVersion, keyVersion, tempoVersion };
			this.complete = complete;
		}

		@Override public Set<String> allIdentifiers() { return identifiers; }
		@Override public int size() { return identifiers.size(); }
		@Override public boolean containsKey(String identifier) { return identifiers.contains(identifier); }
		@Override public WaveDetails get(String identifier) { return null; }
		@Override public void put(String identifier, WaveDetails details) { throw new UnsupportedOperationException(); }

		@Override
		public void put(String identifier, WaveDetails details, PackedCollection embeddingVector) {
			throw new UnsupportedOperationException();
		}

		@Override public void delete(String identifier) { throw new UnsupportedOperationException(); }
		@Override public List<NeighborResult> searchNeighbors(PackedCollection queryVector, int topK) { return List.of(); }
		@Override public boolean hasEmbedding(String identifier) { return false; }

		@Override
		public void insertEmbedding(String identifier, PackedCollection embeddingVector) {
			throw new UnsupportedOperationException();
		}

		@Override public int indexedEmbeddingCount() { return 0; }
		@Override public void flush() { }
		@Override public void close() { }
	}
}
