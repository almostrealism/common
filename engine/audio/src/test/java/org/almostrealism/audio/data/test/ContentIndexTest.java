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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.ContentGroup;
import org.almostrealism.audio.data.ContentIndex;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/**
 * Verifies that {@link ContentIndex#put(String, File)} indexes a single file as
 * it is added, so a content lookup finds it before the whole index is rebuilt,
 * while keeping the generation counter meaningful — it advances only when an
 * entry is actually added.
 */
public class ContentIndexTest extends TestSuiteBase {

	/**
	 * Indexing one file makes it resolvable immediately, even when nothing was
	 * indexed before, and advances the generation so a derivation can tell the
	 * index moved on.
	 */
	@Test(timeout = 60000)
	public void putIndexesASingleFileAndAdvancesGeneration() throws IOException {
		ContentIndex index = new ContentIndex();
		Assert.assertFalse(index.isPresent());

		File file = newFile();
		long before = index.getGeneration();
		index.put("id-a", file);

		Assert.assertTrue(index.isPresent());
		Assert.assertEquals(file, index.fileFor("id-a"));
		Assert.assertEquals(before + 1, index.getGeneration());
		Assert.assertEquals(1, index.size());
	}

	/**
	 * Indexing an identifier that is already present keeps the file it already
	 * names and does not advance the generation, so a derivation is not told the
	 * index moved on when it did not.
	 */
	@Test(timeout = 60000)
	public void putDoesNotReplaceOrAdvanceForAnIndexedIdentifier() throws IOException {
		ContentIndex index = new ContentIndex();
		File first = newFile();
		File second = newFile();

		index.put("id-a", first);
		long after = index.getGeneration();

		index.put("id-a", second);

		Assert.assertEquals(first, index.fileFor("id-a"));
		Assert.assertEquals(after, index.getGeneration());
	}

	/**
	 * A blank identifier, an absent file, or a null argument indexes nothing and
	 * leaves the generation untouched.
	 */
	@Test(timeout = 60000)
	public void putIgnoresUnindexableInput() throws IOException {
		ContentIndex index = new ContentIndex();
		long before = index.getGeneration();

		index.put("   ", newFile());
		index.put("id-missing", new File("/does/not/exist.wav"));
		index.put(null, newFile());
		index.put("id-null-file", null);

		Assert.assertFalse(index.isPresent());
		Assert.assertEquals(before, index.getGeneration());
	}

	/**
	 * When the file an identifier already names has gone — deleted, or the same
	 * content moved to a new path — a later {@link ContentIndex#put} replaces the
	 * stale mapping with the current file and advances the generation, so the
	 * promised immediate lookup keeps working instead of resolving to nothing.
	 */
	@Test(timeout = 60000)
	public void putReplacesAStaleEntryWhoseFileIsGone() throws IOException {
		ContentIndex index = new ContentIndex();
		File first = newFile();
		index.put("id-a", first);
		long after = index.getGeneration();

		Assert.assertTrue(first.delete());
		Assert.assertNull(index.fileFor("id-a"));

		File second = newFile();
		index.put("id-a", second);

		Assert.assertEquals(second, index.fileFor("id-a"));
		Assert.assertEquals(after + 1, index.getGeneration());
		Assert.assertEquals(1, index.size());
	}

	/**
	 * When a file is re-indexed under a new identifier — its content changed, so it
	 * now names different content — the prior identifier that still pointed at that
	 * same path is dropped, so a content lookup never resolves to a file whose
	 * content no longer matches. The generation advances and only the current
	 * mapping survives.
	 */
	@Test(timeout = 60000)
	public void putDropsAPriorIdentifierForTheSameFile() throws IOException {
		ContentIndex index = new ContentIndex();
		File file = newFile();

		index.put("id-old", file);
		long after = index.getGeneration();

		index.put("id-new", file);

		Assert.assertNull(index.fileFor("id-old"));
		Assert.assertEquals(file, index.fileFor("id-new"));
		Assert.assertEquals(1, index.size());
		Assert.assertEquals(after + 1, index.getGeneration());
	}

	/**
	 * A file added after a wholesale {@link ContentIndex#replace} joins the
	 * existing entries rather than discarding them.
	 */
	@Test(timeout = 60000)
	public void putAddsToAnExistingIndex() throws IOException {
		ContentIndex index = new ContentIndex();
		File existing = newFile();
		index.replace(Map.of("id-a", existing));

		File added = newFile();
		index.put("id-b", added);

		Assert.assertEquals(existing, index.fileFor("id-a"));
		Assert.assertEquals(added, index.fileFor("id-b"));
		Assert.assertEquals(2, index.size());
	}

	/**
	 * Two byte-identical files recorded through a builder form one group holding both
	 * paths, and the identifier still resolves to the first of them.
	 */
	@Test(timeout = 60000)
	public void identicalFilesUnderDifferentNamesFormOneGroup() throws IOException {
		File first = newFile("same");
		File second = newFile("same");
		File other = newFile("other");

		ContentIndex index = new ContentIndex();
		ContentIndex.Builder builder = index.builder();
		String identifier = builder.record(new FileWaveDataProvider(first));
		Assert.assertEquals(identifier, builder.record(new FileWaveDataProvider(second)));
		builder.record(new FileWaveDataProvider(other));
		Assert.assertEquals(2, builder.install());

		List<ContentGroup> groups = index.duplicateGroups();
		Assert.assertEquals(1, groups.size());
		Assert.assertEquals(identifier, groups.get(0).identifier());
		Assert.assertEquals(sortedByPath(first, second), groups.get(0).files());
		Assert.assertEquals(first, index.fileFor(identifier));
		Assert.assertEquals(List.of(first, second), index.filesFor(identifier));
	}

	/**
	 * An identifier recorded for one file only is in no group, while
	 * {@link ContentIndex#filesFor} still returns that file.
	 */
	@Test(timeout = 60000)
	public void uniqueFileAppearsInNoGroup() throws IOException {
		File unique = newFile("unique");

		ContentIndex index = new ContentIndex();
		ContentIndex.Builder builder = index.builder();
		String identifier = builder.record(new FileWaveDataProvider(unique));
		builder.install();

		Assert.assertTrue(index.duplicateGroups().isEmpty());
		Assert.assertEquals(List.of(unique), index.filesFor(identifier));
		Assert.assertTrue(index.filesFor("unknown").isEmpty());
	}

	/**
	 * A file put into the index while a walk is under way is still found once that walk is
	 * installed, and a file indexed before the walk that the walk did not find is not.
	 */
	@Test(timeout = 60000)
	public void installKeepsAFilePutDuringTheWalk() throws IOException {
		File gone = newFile("gone");
		File walked = newFile("walked");
		File added = newFile("added");

		ContentIndex index = new ContentIndex();
		index.put("id-gone", gone);
		ContentIndex.Builder builder = index.builder();
		String identifier = builder.record(new FileWaveDataProvider(walked));
		index.put("id-added", added);

		Assert.assertEquals(2, builder.install());
		Assert.assertEquals(added, index.fileFor("id-added"));
		Assert.assertEquals(walked, index.fileFor(identifier));
		Assert.assertNull(index.fileFor("id-gone"));
	}

	/** Only an installed walk makes the index complete, and clearing it undoes that. */
	@Test(timeout = 60000)
	public void onlyAnInstalledWalkIsComplete() throws IOException {
		ContentIndex index = new ContentIndex();
		index.put("id-a", newFile());
		Assert.assertFalse(index.isComplete());

		index.builder().install();
		Assert.assertTrue(index.isComplete());
		index.put("id-b", newFile());
		Assert.assertTrue(index.isComplete());

		index.clear();
		Assert.assertFalse(index.isComplete());
	}

	/** Before anything is indexed there are no groups and no files. */
	@Test(timeout = 60000)
	public void emptyIndexReportsNoGroups() {
		ContentIndex index = new ContentIndex();
		Assert.assertTrue(index.duplicateGroups().isEmpty());
		Assert.assertTrue(index.filesFor("id-a").isEmpty());
	}

	/**
	 * Putting a second file for an indexed identifier creates a group, without changing
	 * what the identifier resolves to and without advancing the generation.
	 */
	@Test(timeout = 60000)
	public void putAddsACopyToAnExistingGroup() throws IOException {
		ContentIndex index = new ContentIndex();
		File first = newFile();
		File copy = newFile();

		index.put("id-a", first);
		long after = index.getGeneration();
		index.put("id-a", copy);

		Assert.assertEquals(first, index.fileFor("id-a"));
		Assert.assertEquals(after, index.getGeneration());
		Assert.assertEquals(List.of(new ContentGroup("id-a", sortedByPath(first, copy))),
				index.duplicateGroups());

		index.put("id-a", copy);
		Assert.assertEquals(List.of(first, copy), index.filesFor("id-a"));
	}

	/**
	 * Deleting one of two members on disk removes the group with no call to the
	 * index; deleting one of three leaves a group of the other two.
	 */
	@Test(timeout = 60000)
	public void deletedMemberLeavesTheGroup() throws IOException {
		ContentIndex index = new ContentIndex();
		File pairA = newFile();
		File pairB = newFile();
		index.put("id-pair", pairA);
		index.put("id-pair", pairB);

		File tripleA = newFile();
		File tripleB = newFile();
		File tripleC = newFile();
		index.put("id-triple", tripleA);
		index.put("id-triple", tripleB);
		index.put("id-triple", tripleC);
		Assert.assertEquals(2, index.duplicateGroups().size());

		Assert.assertTrue(pairB.delete());
		Assert.assertTrue(tripleA.delete());

		List<ContentGroup> groups = index.duplicateGroups();
		Assert.assertEquals(1, groups.size());
		Assert.assertEquals(new ContentGroup("id-triple", sortedByPath(tripleB, tripleC)), groups.get(0));
		Assert.assertEquals(List.of(pairA), index.filesFor("id-pair"));
	}

	/**
	 * Forgetting the file an identifier resolves to makes it resolve to the next copy
	 * and advances the generation; forgetting another copy does not advance it, and
	 * forgetting the last copy drops the identifier.
	 */
	@Test(timeout = 60000)
	public void forgetPromotesTheNextPrimary() throws IOException {
		ContentIndex index = new ContentIndex();
		File first = newFile();
		File second = newFile();
		File third = newFile();
		index.put("id-a", first);
		index.put("id-a", second);
		index.put("id-a", third);

		long before = index.getGeneration();
		index.forget(first);
		Assert.assertEquals(second, index.fileFor("id-a"));
		Assert.assertEquals(before + 1, index.getGeneration());
		Assert.assertEquals(List.of(second, third), index.filesFor("id-a"));

		index.forget(third);
		Assert.assertEquals(second, index.fileFor("id-a"));
		Assert.assertEquals(before + 1, index.getGeneration());
		Assert.assertTrue(index.duplicateGroups().isEmpty());

		index.forget(second);
		Assert.assertNull(index.fileFor("id-a"));
		Assert.assertEquals(0, index.size());
		Assert.assertEquals(before + 2, index.getGeneration());
	}

	/**
	 * A file re-put under a new identifier — its content changed — leaves the group of
	 * its old identifier, and the old identifier resolves to the copy that remains.
	 */
	@Test(timeout = 60000)
	public void movedContentLeavesItsOldGroup() throws IOException {
		ContentIndex index = new ContentIndex();
		File first = newFile();
		File second = newFile();
		index.put("id-old", first);
		index.put("id-old", second);

		long before = index.getGeneration();
		index.put("id-new", first);

		Assert.assertTrue(index.duplicateGroups().isEmpty());
		Assert.assertEquals(List.of(second), index.filesFor("id-old"));
		Assert.assertEquals(second, index.fileFor("id-old"));
		Assert.assertEquals(first, index.fileFor("id-new"));
		Assert.assertEquals(before + 1, index.getGeneration());
	}

	/**
	 * When the file an identifier resolves to is deleted on disk without the index
	 * being told, a lookup returns the next recorded copy that still exists, in
	 * recording order, and returns {@code null} only once no copy is left. Each
	 * lookup that returns something other than the previous lookup of the same
	 * identifier advances the generation once (the first lookup has nothing to
	 * differ from), so a derivation keyed on the generation is worked out again; a
	 * lookup of an unknown identifier changes nothing.
	 */
	@Test(timeout = 60000)
	public void deletedPrimaryResolvesToTheNextExistingCopy() throws IOException {
		ContentIndex index = new ContentIndex();
		File first = newFile();
		File second = newFile();
		File third = newFile();
		index.put("id-a", first);
		index.put("id-a", second);
		index.put("id-a", third);
		long before = index.getGeneration();

		Assert.assertTrue(first.delete());
		Assert.assertEquals(second, index.fileFor("id-a"));

		Assert.assertTrue(second.delete());
		Assert.assertEquals(third, index.fileFor("id-a"));

		Assert.assertTrue(third.delete());
		Assert.assertNull(index.fileFor("id-a"));
		Assert.assertNull(index.fileFor("id-unknown"));
		Assert.assertEquals(before + 2, index.getGeneration());
	}

	/**
	 * Looking up an identifier that is not indexed, repeatedly, never advances the
	 * generation, and neither does reading the generation when nothing on disk has
	 * changed since the lookups.
	 */
	@Test(timeout = 60000)
	public void stableLookupsDoNotAdvanceTheGeneration() throws IOException {
		ContentIndex index = new ContentIndex();
		File file = newFile();
		index.put("id-a", file);

		long before = index.getGeneration();
		for (int i = 0; i < 3; i++) {
			Assert.assertNull(index.fileFor("id-missing"));
			Assert.assertEquals(file, index.fileFor("id-a"));
			Assert.assertEquals(before, index.getGeneration());
		}
	}

	/**
	 * Looking up an identifier that has no recorded path, on an index that has
	 * nothing yet and on one that does, returns {@code null} and leaves the
	 * generation where it was. Recording that identifier afterwards advances the
	 * generation exactly once and the lookup finds it.
	 */
	@Test(timeout = 60000)
	public void unknownIdentifierLookupsAreNotTracked() throws IOException {
		ContentIndex index = new ContentIndex();
		long empty = index.getGeneration();
		Assert.assertNull(index.fileFor("id-new"));
		Assert.assertEquals(empty, index.getGeneration());

		File existing = newFile();
		index.put("id-a", existing);
		long before = index.getGeneration();
		for (int i = 0; i < 100; i++) {
			Assert.assertNull(index.fileFor("id-unknown-" + i));
		}
		Assert.assertNull(index.fileFor("id-new"));
		Assert.assertEquals(before, index.getGeneration());

		File added = newFile();
		index.put("id-new", added);
		Assert.assertEquals(before + 1, index.getGeneration());
		Assert.assertEquals(added, index.fileFor("id-new"));
		Assert.assertEquals(before + 1, index.getGeneration());
	}

	/**
	 * An identifier whose recorded files are all gone is still tracked when looked
	 * up, even though the lookup returns {@code null}: restoring the file advances
	 * the generation at the next read.
	 */
	@Test(timeout = 60000)
	public void recordedIdentifierWithNoExistingFileIsStillTracked() throws IOException {
		ContentIndex index = new ContentIndex();
		File file = newFile();
		index.put("id-a", file);
		Assert.assertTrue(file.delete());

		Assert.assertNull(index.fileFor("id-a"));
		long gone = index.getGeneration();
		Assert.assertEquals(gone, index.getGeneration());

		Assert.assertTrue(file.createNewFile());
		Assert.assertEquals(gone + 1, index.getGeneration());
		Assert.assertEquals(file, index.fileFor("id-a"));
	}

	/**
	 * A change to the entries forgets the lookups remembered before it: a file
	 * deleted after the entries were replaced does not advance the generation
	 * through a lookup made before the replacement, and the first lookup after
	 * it does not advance the generation either.
	 */
	@Test(timeout = 60000)
	public void replacingEntriesForgetsEarlierLookups() throws IOException {
		ContentIndex index = new ContentIndex();
		File file = newFile();
		index.put("id-a", file);
		Assert.assertEquals(file, index.fileFor("id-a"));

		long before = index.getGeneration();
		index.replace(Map.of("id-a", file));
		long replaced = index.getGeneration();
		Assert.assertEquals(before + 1, replaced);

		Assert.assertTrue(file.delete());
		Assert.assertEquals(replaced, index.getGeneration());
		Assert.assertNull(index.fileFor("id-a"));
		Assert.assertEquals(replaced, index.getGeneration());
	}

	/**
	 * A file deleted on disk after a lookup resolved to it advances the generation
	 * the next time the generation is read, before anything looks the identifier up
	 * again, so a value derived from that lookup and keyed on the generation is not
	 * kept. Reading the generation again without a further change does not advance
	 * it, and the recorded copies are left as they were.
	 */
	@Test(timeout = 60000)
	public void deletingAResolvedFileAdvancesTheGeneration() throws IOException {
		ContentIndex index = new ContentIndex();
		File first = newFile();
		File second = newFile();
		index.put("id-a", first);
		index.put("id-a", second);

		Assert.assertEquals(first, index.fileFor("id-a"));
		long derived = index.getGeneration();
		Assert.assertEquals(derived, index.getGeneration());

		Assert.assertTrue(first.delete());
		long after = index.getGeneration();
		Assert.assertEquals(derived + 1, after);
		Assert.assertEquals(second, index.fileFor("id-a"));
		Assert.assertEquals(after, index.getGeneration());

		Assert.assertTrue(first.createNewFile());
		Assert.assertEquals("a restored file is resolved again, and that is a change too",
				after + 1, index.getGeneration());
		Assert.assertEquals(first, index.fileFor("id-a"));
		Assert.assertEquals(List.of(first, second), index.filesFor("id-a"));
	}

	/**
	 * Readers of the generation that race each other after a resolved file is
	 * deleted all see it advanced: none of them can find the new answer already
	 * remembered by another reader and still report the generation from before
	 * the deletion.
	 */
	@Test(timeout = 60000)
	public void concurrentReadersAllSeeADeletionAdvanceTheGeneration() throws Exception {
		for (int round = 0; round < 50; round++) {
			ContentIndex index = new ContentIndex();
			File first = newFile();
			File second = newFile();
			index.put("id-a", first);
			index.put("id-a", second);
			Assert.assertEquals(first, index.fileFor("id-a"));
			long derived = index.getGeneration();

			Assert.assertTrue(first.delete());
			int readers = 8;
			CyclicBarrier start = new CyclicBarrier(readers);
			ExecutorService executor = Executors.newFixedThreadPool(readers);
			try {
				List<Future<Long>> seen = new ArrayList<>();
				for (int i = 0; i < readers; i++) {
					seen.add(executor.submit(() -> {
						start.await();
						return index.getGeneration();
					}));
				}

				for (Future<Long> generation : seen) {
					Assert.assertEquals(derived + 1, generation.get().longValue());
				}
			} finally {
				executor.shutdownNow();
			}
		}
	}

	/**
	 * Two spellings of the same file, neither of them canonical, are one file: the
	 * second is not recorded as a copy of the first, so no duplicate group of one
	 * file is reported, and forgetting the file under either spelling forgets it.
	 */
	@Test(timeout = 60000)
	public void twoNonCanonicalSpellingsAreOneFile() throws IOException {
		File dir = Files.createTempDirectory("content-index-spellings").toFile();
		File viaA = spelling(dir, "a");
		File viaB = spelling(dir, "b");
		Files.writeString(new File(dir, "x.wav").toPath(), "x");
		Assert.assertNotEquals(viaA, viaB);
		Assert.assertEquals(viaA.getCanonicalFile(), viaB.getCanonicalFile());

		ContentIndex index = new ContentIndex();
		index.put("id-x", viaA);
		index.put("id-x", viaB);

		Assert.assertEquals(List.of(viaA), index.filesFor("id-x"));
		Assert.assertTrue(index.duplicateGroups().isEmpty());

		index.forget(viaB);
		Assert.assertNull(index.fileFor("id-x"));
		Assert.assertEquals(0, index.size());
	}

	/**
	 * A builder follows the same identity rule as a single put: two providers whose keys
	 * spell one file differently record it once, and the spelling recorded is recognised
	 * when the file is later forgotten under another.
	 */
	@Test(timeout = 60000)
	public void recordingTwoSpellingsRecordsOneFile() throws IOException {
		File dir = Files.createTempDirectory("content-index-recorded").toFile();
		File viaA = spelling(dir, "a");
		File viaB = spelling(dir, "b");
		Files.writeString(new File(dir, "x.wav").toPath(), "x");

		ContentIndex index = new ContentIndex();
		ContentIndex.Builder builder = index.builder();
		String identifier = builder.record(new FileWaveDataProvider(viaA));
		Assert.assertEquals(identifier, builder.record(new FileWaveDataProvider(viaB)));
		Assert.assertEquals(1, builder.install());

		Assert.assertEquals(List.of(viaA), index.filesFor(identifier));
		Assert.assertTrue(index.duplicateGroups().isEmpty());

		index.forget(viaB);
		Assert.assertEquals(0, index.size());
	}

	/**
	 * Forgetting the copy an identifier resolves to because the file recorded before it
	 * is gone from disk is a change like forgetting the first one: the generation
	 * advances, with or without an earlier lookup, and an identifier left with no
	 * existing copy is dropped.
	 */
	@Test(timeout = 60000)
	public void forgettingTheCopyInUseAdvancesTheGeneration() throws IOException {
		for (boolean lookup : new boolean[] { true, false }) {
			ContentIndex index = new ContentIndex();
			File first = newFile();
			File second = newFile();
			index.put("id-a", first);
			index.put("id-a", second);

			Assert.assertTrue(first.delete());
			if (lookup) Assert.assertEquals(second, index.fileFor("id-a"));

			long before = index.getGeneration();
			index.forget(second);
			Assert.assertEquals(before + 1, index.getGeneration());
			Assert.assertNull(index.fileFor("id-a"));
			Assert.assertEquals(0, index.size());
		}
	}

	/**
	 * Putting a further copy of content whose first file is gone, but which still
	 * resolves to a later copy, changes neither what it resolves to nor the generation.
	 */
	@Test(timeout = 60000)
	public void putKeepsTheCopyInUseWhenTheFirstFileIsGone() throws IOException {
		ContentIndex index = new ContentIndex();
		File first = newFile();
		File second = newFile();
		File third = newFile();
		index.put("id-a", first);
		index.put("id-a", second);
		Assert.assertTrue(first.delete());
		Assert.assertEquals(second, index.fileFor("id-a"));

		long before = index.getGeneration();
		index.put("id-a", third);
		Assert.assertEquals(second, index.fileFor("id-a"));
		Assert.assertEquals(before, index.getGeneration());
		Assert.assertEquals(List.of(second, third), index.filesFor("id-a"));
	}

	/**
	 * A file re-indexed under a new identifier through another non-canonical
	 * spelling leaves its old identifier, as it does when spelled the same way.
	 */
	@Test(timeout = 60000)
	public void respellingUnderANewIdentifierLeavesTheOldOne() throws IOException {
		File dir = Files.createTempDirectory("content-index-respelled").toFile();
		File viaA = spelling(dir, "a");
		File viaB = spelling(dir, "b");
		Files.writeString(new File(dir, "x.wav").toPath(), "x");

		ContentIndex index = new ContentIndex();
		index.put("id-old", viaA);
		index.put("id-new", viaB);

		Assert.assertNull(index.fileFor("id-old"));
		Assert.assertEquals(viaB, index.fileFor("id-new"));
		Assert.assertEquals(1, index.size());
	}

	/**
	 * Returns a spelling of {@code dir/x.wav} that goes through the subdirectory
	 * {@code via} and back, creating the subdirectory so the spelling resolves.
	 */
	private static File spelling(File dir, String via) {
		Assert.assertTrue(new File(dir, via).mkdirs());
		return new File(dir, via + File.separator + ".." + File.separator + "x.wav");
	}

	/**
	 * {@link ContentIndex.Builder#recordPending} records every provider, returns content
	 * that is not yet analysed once however many paths hold it, skips analysed content,
	 * and always returns an unreadable file without consulting the predicate, even one
	 * that would reject {@code null}.
	 */
	@Test(timeout = 60000)
	public void recordPendingQueuesEachPendingItemOnceAndEveryUnreadableFile() throws IOException {
		File first = newFile("pending");
		File copy = newFile("pending");
		File done = newFile("done");
		File missingA = newFile();
		File missingB = newFile();
		Assert.assertTrue(missingA.delete());
		Assert.assertTrue(missingB.delete());

		FileWaveDataProvider pendingFirst = new FileWaveDataProvider(first);
		FileWaveDataProvider pendingCopy = new FileWaveDataProvider(copy);
		FileWaveDataProvider analysed = new FileWaveDataProvider(done);
		FileWaveDataProvider unreadableA = new FileWaveDataProvider(missingA);
		FileWaveDataProvider unreadableB = new FileWaveDataProvider(missingB);
		String doneId = analysed.getIdentifier();
		Assert.assertNotNull(doneId);
		Assert.assertNull(unreadableA.getIdentifier());

		ContentIndex index = new ContentIndex();
		ContentIndex.Builder builder = index.builder();
		List<FileWaveDataProvider> pending = builder.recordPending(
				Stream.of(pendingFirst, unreadableA, pendingCopy, analysed, unreadableB),
				id -> {
					Assert.assertNotNull("the predicate must never be given null", id);
					return id.equals(doneId);
				});

		Assert.assertEquals(List.of(pendingFirst, unreadableA, unreadableB), pending);
		Assert.assertTrue(builder.contains(pendingFirst.getIdentifier()));
		Assert.assertTrue(builder.contains(doneId));
		Assert.assertEquals(2, builder.install());
		Assert.assertEquals(List.of(first, copy), index.filesFor(pendingFirst.getIdentifier()));
	}

	/** {@link ContentIndex.Builder#recordPending} of no providers returns nothing and records nothing. */
	@Test(timeout = 60000)
	public void recordPendingOfNoProvidersIsEmpty() {
		ContentIndex index = new ContentIndex();
		ContentIndex.Builder builder = index.builder();
		Assert.assertTrue(builder.recordPending(Stream.<FileWaveDataProvider>empty(), id -> false).isEmpty());
		Assert.assertEquals(0, builder.install());
	}

	/** Returns the given files ordered by path, the order groups list their members in. */
	private static List<File> sortedByPath(File... files) {
		return Stream.of(files).sorted(Comparator.comparing(File::getPath)).toList();
	}

	/** Creates a temporary file that exists, so it can be indexed. */
	private static File newFile() throws IOException {
		File file = File.createTempFile("content-index-test", ".wav");
		file.deleteOnExit();
		return file;
	}

	/** Creates a temporary file holding the given content. */
	private static File newFile(String content) throws IOException {
		File file = newFile();
		Files.writeString(file.toPath(), content);
		return file;
	}
}
